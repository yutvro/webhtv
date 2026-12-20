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
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * EXO playlist interception point for ad removal. Media playlists (sniffed by
 * the {@code #EXTM3U} header, VOD only) are buffered whole, run through the
 * vendored detector plus {@link HlsAdHeuristicFilter}, and served filtered;
 * the splice points are published for the boundary seek-over. Everything
 * else — segments, master/live playlists, oversized or unparseable bodies,
 * ranged reads — is passed through byte for byte. Sits above the cache, so
 * cached playlists stay original and filtering reapplies on every read.
 */
final class ExoAdPlaylistDataSource implements DataSource {

    private static final int MAX_PLAYLIST_BYTES = 8 * 1024 * 1024;
    private static final byte[] HEADER = "#EXTM3U".getBytes(StandardCharsets.US_ASCII);

    private final DataSource upstream;
    private final BooleanSupplier adblockEnabled;
    @Nullable private byte[] buffered;
    private int bufferedOffset;
    private boolean streaming;

    ExoAdPlaylistDataSource(DataSource upstream, BooleanSupplier adblockEnabled) {
        this.upstream = upstream;
        this.adblockEnabled = adblockEnabled;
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
        if (!adblockEnabled.getAsBoolean()
                || (dataSpec != null && dataSpec.position > 0)) {
            streaming = true;
            return length;
        }
        byte[] prefix = readUpTo(HEADER.length + 3);
        if (!isPlaylistHeader(prefix)) {
            buffered = prefix;
            streaming = true;
            return length;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(prefix, 0, prefix.length);
        byte[] chunk = new byte[16 * 1024];
        while (body.size() <= MAX_PLAYLIST_BYTES) {
            int read = upstream.read(chunk, 0, chunk.length);
            if (read == C.RESULT_END_OF_INPUT) {
                byte[] original = body.toByteArray();
                buffered = filterPlaylist(original, dataSpec == null ? null : dataSpec.uri);
                return buffered.length;
            }
            if (read > 0) body.write(chunk, 0, read);
            else break;
        }
        // Oversized: serve what was spooled, then stream the rest untouched.
        buffered = body.toByteArray();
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

        Factory(DataSource.Factory upstreamFactory, BooleanSupplier adblockEnabled) {
            this.upstreamFactory = upstreamFactory;
            this.adblockEnabled = adblockEnabled;
        }

        @Override
        public DataSource createDataSource() {
            return new ExoAdPlaylistDataSource(upstreamFactory.createDataSource(), adblockEnabled);
        }
    }
}
