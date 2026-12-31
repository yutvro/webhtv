package com.fongmi.android.tv.player.exo;

import java.util.ArrayList;
import java.util.List;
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
 * <p>The rewrite is deliberately narrow (stop-bleed after the first
 * version's coverage proved too wide):
 * <ul>
 *   <li>Only plain live media playlists: segments present, no
 *       {@code ENDLIST}, no master {@code STREAM-INF}, no
 *       {@code PLAYLIST-TYPE:VOD}, no low-latency tags
 *       ({@code SERVER-CONTROL} / {@code PART} / {@code PRELOAD-HINT}),
 *       whose hold-back values already define the live edge, and no
 *       {@code I-FRAMES-ONLY} / {@code SKIP} tags, whose segment list is
 *       not the playable window this policy measures.
 *       {@code KEY} / {@code SESSION-KEY} / {@code MAP} /
 *       {@code DISCONTINUITY} / {@code PLAYLIST-TYPE:EVENT} do not
 *       exclude: encryption, init segments and discontinuity markers
 *       apply per segment wherever playback starts, and excluding them
 *       left exactly the encrypted/discontinuous IPTV channels this
 *       fixes unnormalized. ({@code DISCONTINUITY-SEQUENCE} is a
 *       different, harmless header tag and does not exclude either.)</li>
 *   <li>Only short windows (12-120s, at least two segments — a 13s
 *       two-segment window was observed starting at the oldest edge and
 *       never reaching READY). A long DVR window tolerates a
 *       playlist-derived offset; a short one does not.</li>
 *   <li>Only when {@code TARGETDURATION} is actually inflated (more than
 *       a second above the longest segment), or when an honest target
 *       duration still pins the default position to the oldest edge
 *       (implied lag {@code 3 x TARGETDURATION} beyond 65% of the
 *       window, e.g. 10s segments in a 30s window). The honest case
 *       keeps its target duration and only gains the start pin. Every
 *       other honest playlist is byte-for-byte untouched.</li>
 *   <li>The lowered target duration keeps a floor of
 *       {@code max(segment ceiling, declared / 2 rounded up, 4)}: still
 *       spec-valid ({@code TARGETDURATION >= every EXTINF}, rounded up),
 *       but never so low that Media3's stuck/reload heuristics, which
 *       scale with the target duration, misfire on ordinary jitter.</li>
 *   <li>An {@code EXT-X-START} with a negative time offset pins the
 *       default position / target offset to roughly 45% of the window
 *       (clamped to 6-24s), away from both the oldest edge (expiry /
 *       behind-live-window) and the live tail (refresh-batch stall).
 *       It is injected only directly after a {@code TARGETDURATION} line
 *       that sits before the first segment; if the target duration is
 *       not in the header, the playlist is left untouched. An existing
 *       start offset already inside the band is kept, and duplicate
 *       {@code EXT-X-START} tags are reduced to at most one.</li>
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
    /** Absolute floor for a lowered target duration, in seconds. */
    static final int MIN_TARGET_DURATION = 4;

    record Result(String text, boolean changed, double windowSeconds,
                  int declaredTargetDuration, int targetDuration,
                  double lagSeconds) {
    }

    private ExoLivePlaylistPolicy() {
    }

    static Result normalize(String text) {
        if (text == null || text.isEmpty()) return unchanged(text);
        String[] lines = text.split("\\r?\\n", -1);
        double windowSeconds = 0.0;
        double maxSegmentSeconds = 0.0;
        int segmentCount = 0;
        int declaredTargetDuration = -1;
        boolean targetDurationBeforeFirstSegment = false;
        List<Double> startOffsets = new ArrayList<>();
        for (String rawLine : lines) {
            String line = rawLine.trim();
            String upperLine = line.toUpperCase(Locale.US);
            if (isExcludedTag(upperLine)) return unchanged(text);
            if (upperLine.startsWith("#EXTINF:")) {
                Double duration = parseLeadingDouble(
                        line.substring("#EXTINF:".length()));
                if (duration == null || duration <= 0.0) return unchanged(text);
                windowSeconds += duration;
                maxSegmentSeconds = Math.max(maxSegmentSeconds, duration);
                segmentCount++;
            } else if (upperLine.startsWith("#EXT-X-TARGETDURATION:")) {
                if (declaredTargetDuration <= 0) {
                    Integer value = parseLeadingInt(
                            line.substring("#EXT-X-TARGETDURATION:".length()));
                    if (value != null) {
                        declaredTargetDuration = value;
                        targetDurationBeforeFirstSegment = segmentCount == 0;
                    }
                }
            } else if (upperLine.startsWith("#EXT-X-START:")) {
                startOffsets.add(parseStartOffset(line));
            }
        }
        if (segmentCount < 2
                || windowSeconds < MIN_WINDOW_SECONDS
                || windowSeconds > MAX_WINDOW_SECONDS
                || declaredTargetDuration <= 0
                || !targetDurationBeforeFirstSegment) {
            return unchanged(text);
        }
        int segmentCeiling = Math.max(1, (int) Math.ceil(maxSegmentSeconds));
        boolean inflated = declaredTargetDuration > segmentCeiling + 1;
        // Media3's playlist-derived target offset is 3 x TARGETDURATION;
        // beyond 65% of the window the default position sits in the
        // oldest third and the tail-stall cycle applies even when the
        // target duration itself is honest.
        boolean edgePinned = declaredTargetDuration * 3.0
                > windowSeconds * 0.65;
        if (!inflated && !edgePinned) {
            return unchanged(text);
        }
        int normalizedTargetDuration = inflated
                ? Math.max(segmentCeiling,
                        Math.max((declaredTargetDuration + 1) / 2,
                                MIN_TARGET_DURATION))
                : declaredTargetDuration;
        if (normalizedTargetDuration > declaredTargetDuration
                || (normalizedTargetDuration == declaredTargetDuration
                        && !edgePinned)) {
            // The floor reached the declared value and the default
            // position is not edge-pinned: nothing to fix.
            return unchanged(text);
        }
        double lagSeconds = desiredLagSeconds(windowSeconds);
        // First existing start offset already inside the usable band is
        // kept; every other EXT-X-START is dropped so at most one remains.
        int keptStartIndex = -1;
        double keptLagSeconds = 0.0;
        for (int i = 0; i < startOffsets.size(); i++) {
            Double offset = startOffsets.get(i);
            if (offset == null) continue;
            double lag = offset < 0.0 ? -offset : windowSeconds - offset;
            if (lag >= MIN_LAG_SECONDS && lag <= windowSeconds * 0.65) {
                keptStartIndex = i;
                keptLagSeconds = lag;
                break;
            }
        }
        boolean injectStart = keptStartIndex < 0;
        if (!injectStart
                && normalizedTargetDuration == declaredTargetDuration) {
            // Already pinned by a usable start offset and the target
            // duration needs no lowering: leave the bytes alone.
            return unchanged(text);
        }
        String newline = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> out = new ArrayList<>(lines.length + 1);
        boolean startInjected = false;
        int startIndex = -1;
        for (String rawLine : lines) {
            String upperLine = rawLine.trim().toUpperCase(Locale.US);
            if (upperLine.startsWith("#EXT-X-TARGETDURATION:")) {
                out.add("#EXT-X-TARGETDURATION:" + normalizedTargetDuration);
                // The first target-duration line is in the header (checked
                // above), so the injected start tag lands before the
                // first segment and nowhere else.
                if (injectStart && !startInjected) {
                    out.add(startTag(lagSeconds));
                    startInjected = true;
                }
            } else if (upperLine.startsWith("#EXT-X-START:")) {
                startIndex++;
                if (startIndex == keptStartIndex) out.add(rawLine);
            } else {
                out.add(rawLine);
            }
        }
        if (injectStart && !startInjected) return unchanged(text);
        return new Result(String.join(newline, out), true, windowSeconds,
                declaredTargetDuration, normalizedTargetDuration,
                injectStart ? lagSeconds : keptLagSeconds);
    }

    /**
     * Tags that take a playlist out of scope entirely. Matched per line
     * (not as substrings) so a segment URI cannot trip the check, and
     * {@code #EXT-X-DISCONTINUITY} does not match the distinct
     * {@code #EXT-X-DISCONTINUITY-SEQUENCE} header tag.
     */
    private static boolean isExcludedTag(String upperLine) {
        return upperLine.startsWith("#EXT-X-ENDLIST")
                || upperLine.startsWith("#EXT-X-STREAM-INF")
                || upperLine.startsWith("#EXT-X-I-FRAME-STREAM-INF")
                // EVENT is a growing live window and normalizes like any
                // other; only a declared VOD playlist is out of scope.
                || (upperLine.startsWith("#EXT-X-PLAYLIST-TYPE:")
                        && upperLine.substring(
                                upperLine.indexOf(':') + 1)
                                .trim().equals("VOD"))
                || upperLine.startsWith("#EXT-X-SERVER-CONTROL")
                || upperLine.startsWith("#EXT-X-PART-INF")
                || upperLine.startsWith("#EXT-X-PART:")
                || upperLine.startsWith("#EXT-X-PRELOAD-HINT")
                || upperLine.startsWith("#EXT-X-I-FRAMES-ONLY")
                || upperLine.startsWith("#EXT-X-SKIP:");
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
     * Raw {@code TIME-OFFSET} of an existing {@code EXT-X-START}, or
     * {@code null} when absent/unparseable. The caller converts it to a
     * lag once the full window is known: a negative offset is measured
     * back from the window end, a positive one from the window start.
     */
    private static Double parseStartOffset(String line) {
        String upper = line.toUpperCase(Locale.US);
        int index = upper.indexOf("TIME-OFFSET=");
        if (index < 0) return null;
        return parseLeadingDouble(
                line.substring(index + "TIME-OFFSET=".length()));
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
