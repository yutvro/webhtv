package com.fongmi.android.tv.player.exo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ExoLivePlaylistPolicyTest {

    private static String livePlaylist(int targetDuration, double segment,
                                       int count) {
        StringBuilder builder = new StringBuilder();
        builder.append("#EXTM3U\n");
        builder.append("#EXT-X-VERSION:3\n");
        builder.append("#EXT-X-TARGETDURATION:").append(targetDuration).append('\n');
        builder.append("#EXT-X-MEDIA-SEQUENCE:100\n");
        for (int i = 0; i < count; i++) {
            builder.append("#EXTINF:").append(segment).append(",\n");
            builder.append("seg").append(100 + i).append(".ts\n");
        }
        return builder.toString();
    }

    @Test
    public void inflatedTargetDurationIsLoweredAndStartPinnedMidWindow() {
        // 50s window, 2s segments, declared 14s: Media3 would reload
        // every ~14s and derive a 42s target offset (oldest edge).
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(livePlaylist(14, 2.0, 25));
        assertTrue(result.changed());
        assertEquals(14, result.declaredTargetDuration());
        assertEquals(2, result.targetDuration());
        assertEquals(50.0, result.windowSeconds(), 0.001);
        assertEquals(22.5, result.lagSeconds(), 0.001);
        assertTrue(result.text().contains("#EXT-X-TARGETDURATION:2\n"));
        assertTrue(result.text().contains(
                "#EXT-X-START:TIME-OFFSET=-22.500,PRECISE=NO\n"));
        assertTrue(result.text().contains("#EXT-X-MEDIA-SEQUENCE:100\n"));
        assertTrue(result.text().contains("seg124.ts\n"));
    }

    @Test
    public void honestTargetDurationOnlyGetsStartOffset() {
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(livePlaylist(6, 6.0, 8));
        assertTrue(result.changed());
        assertEquals(6, result.targetDuration());
        assertEquals(21.6, result.lagSeconds(), 0.001);
    }

    @Test
    public void usableExistingStartOffsetIsKept() {
        String text = livePlaylist(6, 6.0, 8).replace(
                "#EXT-X-MEDIA-SEQUENCE:100\n",
                "#EXT-X-START:TIME-OFFSET=-18.000,PRECISE=NO\n"
                        + "#EXT-X-MEDIA-SEQUENCE:100\n");
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(text);
        assertFalse(result.changed());
        assertEquals(text, result.text());
    }

    @Test
    public void edgeExistingStartOffsetIsReplaced() {
        String text = livePlaylist(14, 2.0, 25).replace(
                "#EXT-X-MEDIA-SEQUENCE:100\n",
                "#EXT-X-START:TIME-OFFSET=-42.000,PRECISE=NO\n"
                        + "#EXT-X-MEDIA-SEQUENCE:100\n");
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(text);
        assertTrue(result.changed());
        assertFalse(result.text().contains("TIME-OFFSET=-42.000"));
        assertTrue(result.text().contains("TIME-OFFSET=-22.500"));
    }

    @Test
    public void vodMasterLowLatencyAndLongWindowAreUntouched() {
        String vod = livePlaylist(14, 2.0, 25) + "#EXT-X-ENDLIST\n";
        assertFalse(ExoLivePlaylistPolicy.normalize(vod).changed());
        String master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n";
        assertFalse(ExoLivePlaylistPolicy.normalize(master).changed());
        String lowLatency = livePlaylist(4, 4.0, 10).replace(
                "#EXT-X-MEDIA-SEQUENCE:100\n",
                "#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,PART-HOLD-BACK=1.0\n"
                        + "#EXT-X-MEDIA-SEQUENCE:100\n");
        assertFalse(ExoLivePlaylistPolicy.normalize(lowLatency).changed());
        assertFalse(ExoLivePlaylistPolicy.normalize(
                livePlaylist(14, 2.0, 100)).changed());
        assertFalse(ExoLivePlaylistPolicy.normalize(
                livePlaylist(14, 2.0, 4)).changed());
    }

    @Test
    public void desiredLagStaysAwayFromBothEdges() {
        assertEquals(6.5, ExoLivePlaylistPolicy.desiredLagSeconds(13.0), 0.001);
        assertEquals(22.5, ExoLivePlaylistPolicy.desiredLagSeconds(50.0), 0.001);
        assertEquals(24.0, ExoLivePlaylistPolicy.desiredLagSeconds(120.0), 0.001);
    }
}
