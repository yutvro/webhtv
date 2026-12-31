package com.fongmi.android.tv.player.exo;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.hls.playlist.HlsAdsParser;
import androidx.media3.mpvplayer.HlsAdHeuristicFilter;

import com.github.catvod.crawler.SpiderDebug;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * EXO playlist interception point for ad removal. VOD media playlists
 * (sniffed by the {@code #EXTM3U} header) are buffered whole, run through the
 * vendored detector plus {@link HlsAdHeuristicFilter}, and served filtered;
 * the splice points are published for the boundary seek-over.
 *
 * <p>Master playlists are never filtered and live playlists are never
 * ad-filtered, so neither must pay the VOD whole-body buffering on every
 * refresh: only the head is spooled
 * (header tags live before the first segment) and classified there —
 * {@code PLAYLIST-TYPE:EVENT}, low-latency tags ({@code SERVER-CONTROL} /
 * {@code PART} / {@code PRELOAD-HINT}), a sliding {@code MEDIA-SEQUENCE > 0},
 * or a master {@code STREAM-INF} pass the remainder through streaming as
 * soon as they are seen. Absence of {@code EXT-X-ENDLIST} cannot be judged
 * from the head (it sits at the tail), so an ambiguous head (typical first
 * live load with sequence 0, or plain VOD) falls back to two memories: the
 * session live hint ({@link ExoLiveSignal}, from manifest classification)
 * and a known-live URI memory recorded whenever a complete playlist read
 * turns out to have no {@code ENDLIST}. That makes every refresh after the
 * first stream, while explicit VOD markers in the head
 * ({@code PLAYLIST-TYPE:VOD} / {@code ENDLIST}) always win over both
 * memories and keep VOD ad filtering intact. Everything else — segments,
 * oversized or unparseable bodies, ranged reads — is passed through byte
 * for byte. Sits above the cache, so cached playlists stay original and
 * filtering reapplies on every read.
 *
 * <p>One live exception: a short-window live media playlist is buffered
 * whole (bounded by {@link #MAX_LIVE_PLAYLIST_BYTES}) and run through
 * {@link ExoLivePlaylistPolicy}, which lowers an inflated
 * {@code TARGETDURATION} (never below its floor) and pins an
 * {@code EXT-X-START} lag away from both window edges; an honest target
 * duration is left byte-for-byte untouched. Without that, a
 * 14s target duration over a 50s window makes Media3 reload in batches
 * and start at the oldest edge, so playback stalls at the window tail
 * and the next refresh slides the window in one jump. This normalization
 * is independent of the ad-block switch: it is a live-window fix, not
 * filtering, and must also apply when ad blocking is off.
 */
final class ExoAdPlaylistDataSource implements DataSource {

    private static final int MAX_PLAYLIST_BYTES = 8 * 1024 * 1024;
    /** Live normalization cap: real live playlists are a few KB; anything
     * larger is passed through untouched rather than spooled per refresh. */
    private static final int MAX_LIVE_PLAYLIST_BYTES = 256 * 1024;
    /** Head spool cap: header tags deciding live/VOD/master sit far below this. */
    private static final int HEAD_BYTES = 64 * 1024;
    private static final byte[] HEADER = "#EXTM3U".getBytes(StandardCharsets.US_ASCII);
    private static final long KNOWN_LIVE_TTL_MS = 30 * 60 * 1000L;
    private static final int KNOWN_LIVE_MAX = 128;
    private static final ConcurrentHashMap<String, Long> KNOWN_LIVE = new ConcurrentHashMap<>();

    enum Head {
        LIVE,
        VOD,
        MASTER,
        AMBIGUOUS
    }

    private final DataSource upstream;
    private final BooleanSupplier adblockEnabled;
    private final Supplier<ExoLiveSignal.Kind> liveHint;
    @Nullable private byte[] buffered;
    private int bufferedOffset;
    private boolean streaming;

    ExoAdPlaylistDataSource(DataSource upstream, BooleanSupplier adblockEnabled,
            Supplier<ExoLiveSignal.Kind> liveHint) {
        this.upstream = upstream;
        this.adblockEnabled = adblockEnabled;
        this.liveHint = liveHint;
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        buffered = null;
        bufferedOffset = 0;
        streaming = false;
        long length = upstream.open(dataSpec);
        if (dataSpec != null && dataSpec.position > 0) {
            streaming = true;
            return length;
        }
        byte[] prefix = readUpTo(HEADER.length + 3);
        if (!isPlaylistHeader(prefix)) {
            buffered = prefix;
            streaming = true;
            return length;
        }
        Uri uri = dataSpec == null ? null : dataSpec.uri;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(prefix, 0, prefix.length);
        byte[] chunk = new byte[16 * 1024];
        boolean bufferWhole = false;
        boolean bufferLive = false;
        while (body.size() <= MAX_PLAYLIST_BYTES) {
            int read = upstream.read(chunk, 0, chunk.length);
            if (read == C.RESULT_END_OF_INPUT) {
                byte[] original = body.toByteArray();
                rememberPlaylistKind(original, uri);
                buffered = finishPlaylist(original, uri);
                return buffered.length;
            }
            if (read <= 0) break;
            body.write(chunk, 0, read);
            if (bufferLive) {
                if (body.size() > MAX_LIVE_PLAYLIST_BYTES) {
                    return passThrough(body, length);
                }
                continue;
            }
            if (bufferWhole) {
                if (!adblockEnabled.getAsBoolean()
                        && body.size() > MAX_LIVE_PLAYLIST_BYTES) {
                    return passThrough(body, length);
                }
                continue;
            }
            String head = new String(body.toByteArray(), StandardCharsets.UTF_8);
            Head kind = classifyHead(head);
            if (kind == Head.MASTER) {
                return passThrough(body, length);
            }
            if (kind == Head.LIVE) {
                markKnownLive(uri);
                bufferLive = true;
                continue;
            }
            if (kind == Head.VOD) {
                if (!adblockEnabled.getAsBoolean()) {
                    return passThrough(body, length);
                }
                bufferWhole = true;
                continue;
            }
            // Ambiguous head: ENDLIST (or its absence) is at the tail, so
            // only the session hint / known-live memory may break the tie,
            // and only once the header is complete enough that an explicit
            // VOD marker would already have been seen.
            ExoLiveSignal.Kind hint = liveHint.get();
            boolean hintLive = ExoLiveSignal.isLive(hint);
            boolean rememberedLive = hint != ExoLiveSignal.Kind.VOD && isKnownLive(uri);
            if ((hintLive || rememberedLive)
                    && (headerComplete(head) || mediaHeaderSeen(head)
                    || body.size() >= HEAD_BYTES)) {
                markKnownLive(uri);
                bufferLive = true;
                continue;
            }
            if (body.size() > MAX_LIVE_PLAYLIST_BYTES
                    && !adblockEnabled.getAsBoolean()) {
                // Ambiguous and already larger than any live playlist we
                // would normalize: with ad blocking off there is nothing
                // left to decide, so stop spooling a probable VOD body.
                return passThrough(body, length);
            }
            if (headerComplete(head) || body.size() >= HEAD_BYTES) {
                bufferWhole = true;
            }
        }
        // Oversized: serve what was spooled, then stream the rest untouched.
        buffered = body.toByteArray();
        streaming = true;
        return length;
    }

    private long passThrough(ByteArrayOutputStream head, long length) {
        buffered = head.toByteArray();
        streaming = true;
        return length;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (buffered != null && bufferedOffset < buffered.length) {
            int count = Math.min(length, buffered.length - bufferedOffset);
            System.arraycopy(buffered, bufferedOffset, buffer, offset, count);
            bufferedOffset += count;
            return count;
        }
        if (!streaming) return C.RESULT_END_OF_INPUT;
        return upstream.read(buffer, offset, length);
    }

    @Nullable
    @Override
    public Uri getUri() {
        return upstream.getUri();
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return upstream.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
        buffered = null;
        bufferedOffset = 0;
        streaming = false;
        upstream.close();
    }

    private byte[] readUpTo(int count) throws IOException {
        byte[] prefix = new byte[count];
        int total = 0;
        while (total < count) {
            int read = upstream.read(prefix, total, count - total);
            if (read == C.RESULT_END_OF_INPUT) break;
            if (read > 0) total += read;
            else break;
        }
        if (total == count) return prefix;
        byte[] trimmed = new byte[total];
        System.arraycopy(prefix, 0, trimmed, 0, total);
        return trimmed;
    }

    private static boolean isPlaylistHeader(byte[] prefix) {
        int start = prefix.length >= 3
                && (prefix[0] & 0xFF) == 0xEF && (prefix[1] & 0xFF) == 0xBB
                && (prefix[2] & 0xFF) == 0xBF ? 3 : 0;
        if (prefix.length - start < HEADER.length) return false;
        for (int i = 0; i < HEADER.length; i++) {
            if (prefix[start + i] != HEADER[i]) return false;
        }
        return true;
    }

    /**
     * Classify a possibly partial playlist head. Explicit VOD markers win
     * over live markers (a finished EVENT / low-latency VOD still gets ad
     * filtering); a partial last line simply matches nothing yet and is
     * re-scanned after the next chunk.
     */
    static Head classifyHead(String head) {
        if (head == null || head.isEmpty()) return Head.AMBIGUOUS;
        String upper = head.toUpperCase(Locale.US);
        if (upper.contains("#EXT-X-ENDLIST")) return Head.VOD;
        String playlistType = tagValue(upper, "#EXT-X-PLAYLIST-TYPE:");
        if ("VOD".equals(playlistType)) return Head.VOD;
        if ("EVENT".equals(playlistType)) return Head.LIVE;
        if (upper.contains("#EXT-X-STREAM-INF")
                || upper.contains("#EXT-X-I-FRAME-STREAM-INF")) {
            return Head.MASTER;
        }
        if (upper.contains("#EXT-X-SERVER-CONTROL")
                || upper.contains("#EXT-X-PART-INF")
                || upper.contains("#EXT-X-PART:")
                || upper.contains("#EXT-X-PRELOAD-HINT")) {
            return Head.LIVE;
        }
        String sequence = tagValue(upper, "#EXT-X-MEDIA-SEQUENCE:");
        if (sequence != null) {
            try {
                if (Long.parseLong(sequence) > 0) return Head.LIVE;
            } catch (NumberFormatException ignored) {
                // Partial line at the chunk boundary; rescan next chunk.
            }
        }
        return Head.AMBIGUOUS;
    }

    /** Header tags precede the first segment, so EXTINF ends the header. */
    static boolean headerComplete(String head) {
        return head != null && head.toUpperCase(Locale.US).contains("#EXTINF");
    }

    static boolean mediaHeaderSeen(String head) {
        if (head == null) return false;
        String upper = head.toUpperCase(Locale.US);
        return upper.contains("#EXT-X-TARGETDURATION")
                || upper.contains("#EXT-X-MEDIA-SEQUENCE");
    }

    @Nullable
    private static String tagValue(String upperHead, String tag) {
        int start = upperHead.indexOf(tag);
        if (start < 0) return null;
        int valueStart = start + tag.length();
        int end = valueStart;
        while (end < upperHead.length()) {
            char c = upperHead.charAt(end);
            if (c == '\n' || c == '\r') break;
            end++;
        }
        if (end == upperHead.length()) return null;
        return upperHead.substring(valueStart, end).trim();
    }

    private static void rememberPlaylistKind(byte[] original, @Nullable Uri uri) {
        if (uri == null) return;
        // Byte-level tag search: this runs before finishPlaylist on every
        // whole-body read, so it must not build a String of a body that
        // may be far over the live-normalization cap.
        if (containsAsciiIgnoreCase(original, "#EXT-X-ENDLIST")) {
            KNOWN_LIVE.remove(uri.toString());
        } else if ((containsAsciiIgnoreCase(original, "#EXTINF")
                || containsAsciiIgnoreCase(original, "#EXT-X-TARGETDURATION"))
                && !containsAsciiIgnoreCase(original, "#EXT-X-STREAM-INF")) {
            markKnownLive(uri);
        }
    }

    /** Case-insensitive ASCII substring search; {@code needle} is uppercase. */
    private static boolean containsAsciiIgnoreCase(byte[] haystack, String needle) {
        int limit = haystack.length - needle.length();
        for (int i = 0; i <= limit; i++) {
            int j = 0;
            while (j < needle.length()) {
                int c = haystack[i + j] & 0xFF;
                if (c >= 'a' && c <= 'z') c -= 'a' - 'A';
                if (c != needle.charAt(j)) break;
                j++;
            }
            if (j == needle.length()) return true;
        }
        return false;
    }

    static void markKnownLive(@Nullable Uri uri) {
        if (uri == null) return;
        long now = System.currentTimeMillis();
        boolean newlyKnown = !KNOWN_LIVE.containsKey(uri.toString());
        KNOWN_LIVE.put(uri.toString(), now);
        // A live playlist must never be served from the disk cache on a
        // later refresh: the preload helper may have written the
        // first-entry copy before live-ness was known, and that stale
        // span pins playback to an old live window. Evict once, when the
        // URI is first learned live; reads bypass the cache from then on.
        if (newlyKnown) MediaSourceFactory.evictCachedPlaylist(uri);
        if (KNOWN_LIVE.size() > KNOWN_LIVE_MAX) {
            String oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, Long> entry : KNOWN_LIVE.entrySet()) {
                if (entry.getValue() < oldestAt) {
                    oldestAt = entry.getValue();
                    oldest = entry.getKey();
                }
            }
            if (oldest != null) KNOWN_LIVE.remove(oldest);
        }
    }

    static boolean isKnownLive(@Nullable Uri uri) {
        if (uri == null) return false;
        Long markedAt = KNOWN_LIVE.get(uri.toString());
        if (markedAt == null) return false;
        if (System.currentTimeMillis() - markedAt > KNOWN_LIVE_TTL_MS) {
            KNOWN_LIVE.remove(uri.toString(), markedAt);
            return false;
        }
        return true;
    }

    /**
     * Whole-body playlist decision at end of input: live media playlists
     * are normalized for the short-window reload/edge problem, VOD media
     * playlists are ad-filtered only when ad blocking is on, and anything
     * else is served byte for byte.
     */
    private byte[] finishPlaylist(byte[] original, @Nullable Uri uri) {
        try {
            // Length gate first: a body over the live cap is never turned
            // into a String just to discover it cannot be normalized.
            // (It may still be a VOD playlist for ad filtering below,
            // which builds its own String under the larger spool cap.)
            if (original.length <= MAX_LIVE_PLAYLIST_BYTES) {
                String text = new String(original, StandardCharsets.UTF_8);
                String upper = text.toUpperCase(Locale.US);
                boolean liveMedia = upper.contains("#EXTINF")
                        && !upper.contains("#EXT-X-ENDLIST")
                        && !upper.contains("#EXT-X-STREAM-INF")
                        && !upper.contains("#EXT-X-I-FRAME-STREAM-INF");
                if (liveMedia) {
                    ExoLivePlaylistPolicy.Result result =
                            ExoLivePlaylistPolicy.normalize(text);
                    if (!result.changed()) return original;
                    if (SpiderDebug.isEnabled()) {
                        SpiderDebug.log("exo-live-playlist",
                                "normalized windowSec=%.1f targetDuration=%d->%d lagSec=%.1f",
                                result.windowSeconds(),
                                result.declaredTargetDuration(),
                                result.targetDuration(),
                                result.lagSeconds());
                    }
                    return result.text().getBytes(StandardCharsets.UTF_8);
                }
            }
            if (!adblockEnabled.getAsBoolean()) return original;
            return filterPlaylist(original, uri);
        } catch (Throwable e) {
            // Normalization/filtering must never take playback down with
            // it: on any failure serve the playlist exactly as fetched.
            try {
                if (SpiderDebug.isEnabled()) {
                    SpiderDebug.log("exo-live-playlist",
                            "ignored errorType=%s",
                            e.getClass().getSimpleName());
                }
            } catch (Throwable ignored) {
                // Logging must not mask the original-bytes fallback.
            }
            return original;
        }
    }

    private static byte[] filterPlaylist(byte[] original, @Nullable Uri uri) {
        try {
            String text = new String(original, StandardCharsets.UTF_8);
            if (!text.contains("#EXTINF:") || !text.contains("#EXT-X-ENDLIST")) return original;
            String filtered;
            try {
                filtered = HlsAdsParser.process(text);
            } catch (Throwable e) {
                filtered = text;
            }
            filtered = HlsAdHeuristicFilter.filter(filtered, uri == null ? null : uri.toString());
            if (filtered.equals(text)) return original;
            List<Long> splices = HlsAdHeuristicFilter.splicePointsMs(text, filtered);
            ExoAdSpliceRegistry.publish(splices);
            if (SpiderDebug.isEnabled()) {
                SpiderDebug.log("exo-adblock", "filtered bytes=%d->%d splices=%s",
                        original.length, filtered.length(), splices);
            }
            return filtered.getBytes(StandardCharsets.UTF_8);
        } catch (Throwable e) {
            if (SpiderDebug.isEnabled()) {
                SpiderDebug.log("exo-adblock", "ignored errorType=%s", e.getClass().getSimpleName());
            }
            return original;
        }
    }

    static final class Factory implements DataSource.Factory {
        private final DataSource.Factory upstreamFactory;
        private final BooleanSupplier adblockEnabled;
        private final Supplier<ExoLiveSignal.Kind> liveHint;

        Factory(DataSource.Factory upstreamFactory, BooleanSupplier adblockEnabled,
                Supplier<ExoLiveSignal.Kind> liveHint) {
            this.upstreamFactory = upstreamFactory;
            this.adblockEnabled = adblockEnabled;
            this.liveHint = liveHint;
        }

        @Override
        public DataSource createDataSource() {
            return new ExoAdPlaylistDataSource(
                    upstreamFactory.createDataSource(), adblockEnabled, liveHint);
        }
    }
}
