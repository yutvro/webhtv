package androidx.media3.mpvplayer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MpvStartupBufferPolicyTest {

    @Test
    public void startupDoesNotWaitForRebufferWatermark() {
        assertEquals("yes", MpvStartupBufferPolicy.CACHE_PAUSE);
        assertEquals("no", MpvStartupBufferPolicy.CACHE_PAUSE_INITIAL);
    }

    @Test
    public void performancePriorityReappliesStartupPolicyAfterConfigLoad() {
        assertTrue(MpvStartupBufferPolicy.shouldApplyPerformanceOverlay(true));
    }

    @Test
    public void configPriorityLeavesPostInitValueToMpvConf() {
        assertFalse(MpvStartupBufferPolicy.shouldApplyPerformanceOverlay(false));
    }

    @Test
    public void liveCachePauseWaitIsCappedAtOneSecond() {
        assertEquals(1_000, MpvStartupBufferPolicy.cachePauseWaitMs(true, 2_000));
        assertEquals(1_000, MpvStartupBufferPolicy.cachePauseWaitMs(true, 15_000));
    }

    @Test
    public void liveCapNeverRaisesTheConfiguredWait() {
        assertEquals(1_000, MpvStartupBufferPolicy.cachePauseWaitMs(true, 1_000));
        assertEquals(500, MpvStartupBufferPolicy.cachePauseWaitMs(true, 500));
        assertEquals(0, MpvStartupBufferPolicy.cachePauseWaitMs(true, 0));
    }

    @Test
    public void vodCachePauseWaitIsUnchanged() {
        assertEquals(2_000, MpvStartupBufferPolicy.cachePauseWaitMs(false, 2_000));
        assertEquals(15_000, MpvStartupBufferPolicy.cachePauseWaitMs(false, 15_000));
    }

    @Test
    public void explicitClassificationWinsOverDuration() {
        assertTrue(MpvStartupBufferPolicy.isLiveForCachePause(true, false, 3_600_000));
        assertFalse(MpvStartupBufferPolicy.isLiveForCachePause(false, true, -1));
    }

    @Test
    public void liveForwardCacheUsesLiveTargetOnEveryPath() {
        // Higher configured values are capped, lower ones (the 1s
        // readahead default that left demuxer cache under ~1s in the
        // 2026-12-31 device log) are raised to the live target.
        assertEquals(15, MpvStartupBufferPolicy.cacheSeconds(true, 20));
        assertEquals(15, MpvStartupBufferPolicy.cacheSeconds(true, 3));
        assertEquals(20, MpvStartupBufferPolicy.cacheSeconds(false, 20));
        assertEquals(10, MpvStartupBufferPolicy.readaheadSeconds(true, 30));
        assertEquals(10, MpvStartupBufferPolicy.readaheadSeconds(true, 1));
        assertEquals(1, MpvStartupBufferPolicy.readaheadSeconds(false, 1));
    }

    @Test
    public void liveMediaPlaylistDetection() {
        assertTrue(MpvStartupBufferPolicy.isLiveMediaPlaylist(
                "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:100\n#EXTINF:6,\na.ts\n"));
        assertTrue(MpvStartupBufferPolicy.isLiveMediaPlaylist(
                "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXTINF:6,\na.ts\n"));
        assertFalse(MpvStartupBufferPolicy.isLiveMediaPlaylist(
                "#EXTM3U\n#EXTINF:6,\na.ts\n#EXT-X-ENDLIST\n"));
        assertFalse(MpvStartupBufferPolicy.isLiveMediaPlaylist(
                "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:6,\na.ts\n"));
        // Master playlist: no segments, variant playlists stay proxied.
        assertFalse(MpvStartupBufferPolicy.isLiveMediaPlaylist(
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nvariant.m3u8\n"));
        assertFalse(MpvStartupBufferPolicy.isLiveMediaPlaylist(null));
    }

    @Test
    public void hlsPathCoversM3uTokenPlaylists() {
        assertTrue(MpvStartupBufferPolicy.isHlsPath("https://example.com/playlist.m3u?id=abc&tk=def"));
        assertTrue(MpvStartupBufferPolicy.isHlsPath("https://example.com/live/index.m3u8"));
        assertTrue(MpvStartupBufferPolicy.isHlsPath("https://example.com/live.m3u"));
        assertFalse(MpvStartupBufferPolicy.isHlsPath("https://example.com/movie.mp4?id=abc"));
        assertFalse(MpvStartupBufferPolicy.isHlsPath(null));
    }

    @Test
    public void authQueryDetection() {
        assertTrue(MpvStartupBufferPolicy.hasAuthQuery("https://example.com/playlist.m3u?id=abc&tk=def"));
        assertTrue(MpvStartupBufferPolicy.hasAuthQuery("https://example.com/a.m3u8?token=xyz"));
        assertFalse(MpvStartupBufferPolicy.hasAuthQuery("https://example.com/a.m3u8"));
        assertFalse(MpvStartupBufferPolicy.hasAuthQuery("https://example.com/a.m3u8?quality=hd"));
        assertFalse(MpvStartupBufferPolicy.hasAuthQuery("https://example.com/a.m3u8?tk="));
        assertFalse(MpvStartupBufferPolicy.hasAuthQuery(null));
    }

    @Test
    public void opaquePlaylistEndpointDetection() {
        assertTrue(MpvStartupBufferPolicy.isOpaquePlaylistEndpoint(
                "http://203.0.113.10:88/live.php?id=CCTV1"));
        assertTrue(MpvStartupBufferPolicy.isOpaquePlaylistEndpoint(
                "https://example.com/live?id=CCTV1"));
        assertTrue(MpvStartupBufferPolicy.isOpaquePlaylistEndpoint(
                "https://example.com/play.jsp?channel=1"));
        // Already HLS / progressive / no query: not opaque candidates.
        assertFalse(MpvStartupBufferPolicy.isOpaquePlaylistEndpoint(
                "https://example.com/playlist.m3u?id=abc&tk=def"));
        assertFalse(MpvStartupBufferPolicy.isOpaquePlaylistEndpoint(
                "https://example.com/movie.mp4?id=abc"));
        assertFalse(MpvStartupBufferPolicy.isOpaquePlaylistEndpoint(
                "https://example.com/live.php"));
        assertFalse(MpvStartupBufferPolicy.isOpaquePlaylistEndpoint(
                "rtsp://example.com/live.php?id=1"));
        assertFalse(MpvStartupBufferPolicy.isOpaquePlaylistEndpoint(null));
    }

    @Test
    public void unknownDurationIsLiveAndKnownDurationIsVod() {
        assertTrue(MpvStartupBufferPolicy.isLiveForCachePause(false, false, -1));
        assertTrue(MpvStartupBufferPolicy.isLiveForCachePause(false, false, 0));
        assertFalse(MpvStartupBufferPolicy.isLiveForCachePause(false, false, 45_000));
    }
}
