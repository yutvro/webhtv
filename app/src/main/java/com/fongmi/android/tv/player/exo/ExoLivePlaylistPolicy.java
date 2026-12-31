package com.fongmi.android.tv.player.exo;

import java.util.Locale;

/**
 * Normalizes short-window live HLS media playlists whose declared
 * {@code EXT-X-TARGETDURATION} is inflated far beyond the actual segment
 * durations.
 *
 * <p>Media3 derives both the playlist reload cadence and (when the
 * MediaItem carries no explicit target offset, as on TV) the target live
 * offset from that tag: reloads happen roughly every target duration and
 * the target offset falls back to {@code 3 x target duration}. A source
 * declaring 14s over 2-6s segments in a 50s window therefore reloads only
 * every 7-16s and starts at a 42s target offset, i.e. at the oldest edge
 * of the window ({@code defaultPosition} 0-8s). Playback then walks to
 * the window tail while refreshes arrive in batches, stalls there with
 * ~100ms buffered, and the next refresh slides the window forward in one
 * jump so the window-relative position drops by whole segment multiples.
 * That drop is a coordinate shift, not a seek, but the stall at the tail
 * is real.
 *
 * <p>The rewrite is deliberately narrow:
 * <ul>
 *   <li>Only plain live media playlists: segments present, no
 *       {@code ENDLIST}, no master {@code STREAM-INF}, no playlist type,
 *       and no low-latency tags ({@code SERVER-CONTROL} / {@code PART} /
 *       {@code PRELOAD-HINT}), whose hold-back values already define the
 *       live edge and must not be second-guessed.</li>
 *   <li>Only short windows (12-120s). A long DVR window tolerates a
 *       playlist-derived offset; a short one does not.</li>
 *   <li>{@code TARGETDURATION} is lowered only when it exceeds the
 *       longest segment by more than a second, and never below that
 *       segment's ceiling, so the tag stays spec-valid
 *       ({@code TARGETDURATION >= every EXTINF}, rounded up).</li>
 *   <li>An {@code EXT-X-START} with a negative time offset pins the
 *       default position / target offset to roughly 45% of the window
 *       (clamped to 6-24s), away from both the oldest edge (expiry /
 *       behind-live-window) and the live tail (refresh-batch stall).
 *       An existing start offset already inside that band is kept.</li>
 * </ul>
 *
 * <p>Segment URIs, sequence numbers, program-date-time and every other
 * tag are passed through untouched, so a refresh can never move the
 * absolute playhead; it only changes where a fresh start or a
 * behind-live-window recovery lands and how often the playlist is
 * reloaded.
 */
final class ExoLivePlaylistPolicy {

    static final double MIN_WINDOW_SECONDS = 12.0;
    static final double MAX_WINDOW_SECONDS = 120.0;
    static final double MIN_LAG_SECONDS = 6.0;
    static final double MAX_LAG_SECONDS = 24.0;

    record Result(String text, boolean changed, double windowSeconds,
                  int declaredTargetDuration, int targetDuration,
                  double lagSeconds) {
    }

    private ExoLivePlaylistPolicy() {
    }

    static Result normalize(String text) {
        if (text == null || text.isEmpty()) return unchanged(text);
        String upper = text.toUpperCase(Locale.US);
        if (!upper.contains("#EXTINF")) return unchanged(text);
        if (upper.contains("#EXT-X-ENDLIST")
                || upper.contains("#EXT-X-STREAM-INF")
                || upper.contains("#EXT-X-I-FRAME-STREAM-INF")
                || upper.contains("#EXT-X-PLAYLIST-TYPE")
                || upper.contains("#EXT-X-SERVER-CONTROL")
                || upper.contains("#EXT-X-PART-INF")
                || upper.contains("#EXT-X-PART:")
                || upper.contains("#EXT-X-PRELOAD-HINT")) {
            return unchanged(text);
        }
        double windowSeconds = 0.0;
        double maxSegmentSeconds = 0.0;
        int segmentCount = 0;
        int declaredTargetDuration = -1;
        Double existingLagSeconds = null;
        for (String rawLine : text.split("\\r?\\n", -1)) {
            String line = rawLine.trim();
            String upperLine = line.toUpperCase(Locale.US);
            if (upperLine.startsWith("#EXTINF:")) {
                Double duration = parseLeadingDouble(
                        line.substring("#EXTINF:".length()));
                if (duration == null || duration <= 0.0) return unchanged(text);
                windowSeconds += duration;
                maxSegmentSeconds = Math.max(maxSegmentSeconds, duration);
                segmentCount++;
            } else if (upperLine.startsWith("#EXT-X-TARGETDURATION:")) {
                Integer value = parseLeadingInt(
                        line.substring("#EXT-X-TARGETDURATION:".length()));
                if (value != null) declaredTargetDuration = value;
            } else if (upperLine.startsWith("#EXT-X-START:")) {
                existingLagSeconds = parseStartLagSeconds(line, windowSeconds);
            }
        }
        if (segmentCount < 3
                || windowSeconds < MIN_WINDOW_SECONDS
                || windowSeconds > MAX_WINDOW_SECONDS
                || declaredTargetDuration <= 0) {
            return unchanged(text);
        }
        // EXT-X-START may precede the segments, in which case its lag was
        // computed against a zero window above; recompute against the
        // full window when the offset was relative to the end.
        if (existingLagSeconds != null && existingLagSeconds < 0.0) {
            existingLagSeconds = -existingLagSeconds;
        }
        int normalizedTargetDuration = declaredTargetDuration;
        int segmentCeiling = Math.max(1, (int) Math.ceil(maxSegmentSeconds));
        if (declaredTargetDuration > segmentCeiling + 1) {
            normalizedTargetDuration = segmentCeiling;
        }
        double lagSeconds = desiredLagSeconds(windowSeconds);
        boolean startUsable = existingLagSeconds != null
                && existingLagSeconds >= MIN_LAG_SECONDS
                && existingLagSeconds <= windowSeconds * 0.65;
        boolean targetChanged = normalizedTargetDuration != declaredTargetDuration;
        if (!targetChanged && startUsable) return unchanged(text);
        String newline = text.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = text.split("\\r?\\n", -1);
        StringBuilder out = new StringBuilder(text.length() + 64);
        boolean startWritten = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String upperLine = line.trim().toUpperCase(Locale.US);
            if (upperLine.startsWith("#EXT-X-TARGETDURATION:")) {
                out.append("#EXT-X-TARGETDURATION:")
                        .append(normalizedTargetDuration);
                if (!startUsable && !startWritten) {
                    out.append(newline).append(startTag(lagSeconds));
                    startWritten = true;
                }
            } else if (upperLine.startsWith("#EXT-X-START:") && !startUsable) {
                if (!startWritten) {
                    out.append(startTag(lagSeconds));
                    startWritten = true;
                } else {
                    continue;
                }
            } else {
                out.append(line);
            }
            if (i < lines.length - 1) out.append(newline);
        }
        if (!startUsable && !startWritten) {
            // No TARGETDURATION line was rewritten in place (it was parsed
            // above, so this is only a defensive path): prepend after the
            // #EXTM3U header rather than dropping the start offset.
            String body = out.toString();
            int headerEnd = body.indexOf('\n');
            if (headerEnd < 0) return unchanged(text);
            body = body.substring(0, headerEnd + 1)
                    + startTag(lagSeconds) + newline
                    + body.substring(headerEnd + 1);
            return new Result(body, true, windowSeconds,
                    declaredTargetDuration, normalizedTargetDuration,
                    lagSeconds);
        }
        return new Result(out.toString(), true, windowSeconds,
                declaredTargetDuration, normalizedTargetDuration,
                startUsable ? existingLagSeconds : lagSeconds);
    }

    static double desiredLagSeconds(double windowSeconds) {
        if (windowSeconds < 20.0) return windowSeconds / 2.0;
        return Math.max(MIN_LAG_SECONDS,
                Math.min(MAX_LAG_SECONDS, windowSeconds * 0.45));
    }

    private static String startTag(double lagSeconds) {
        return String.format(Locale.US,
                "#EXT-X-START:TIME-OFFSET=-%.3f,PRECISE=NO", lagSeconds);
    }

    /**
     * Lag implied by an existing {@code EXT-X-START}: a negative offset is
     * measured back from the window end (returned as its absolute value,
     * negated once more by the caller when the window was not yet known),
     * a positive offset from the window start.
     */
    private static Double parseStartLagSeconds(String line, double windowSoFar) {
        String upper = line.toUpperCase(Locale.US);
        int index = upper.indexOf("TIME-OFFSET=");
        if (index < 0) return null;
        Double offset = parseLeadingDouble(
                line.substring(index + "TIME-OFFSET=".length()));
        if (offset == null) return null;
        if (offset < 0.0) return offset;
        return windowSoFar > 0.0 ? windowSoFar - offset : null;
    }

    private static Double parseLeadingDouble(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        int end = 0;
        while (end < trimmed.length()) {
            char c = trimmed.charAt(end);
            if ((c >= '0' && c <= '9') || c == '.' || c == '-'
                    || c == '+' || c == 'e' || c == 'E') {
                end++;
            } else {
                break;
            }
        }
        if (end == 0) return null;
        try {
            return Double.parseDouble(trimmed.substring(0, end));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Integer parseLeadingInt(String value) {
        Double parsed = parseLeadingDouble(value);
        return parsed == null ? null : parsed.intValue();
    }

    private static Result unchanged(String text) {
        return new Result(text, false, 0.0, -1, -1, 0.0);
    }
}
