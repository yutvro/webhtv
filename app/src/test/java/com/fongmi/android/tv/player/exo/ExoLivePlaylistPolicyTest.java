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

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    @Test
    public void inflatedTargetDurationIsLoweredToFloorAndStartPinnedMidWindow() {
        // 50s window, 2s segments, declared 14s: Media3 would reload
        // every ~14s and derive a 42s target offset (oldest edge). The
        // floor is max(segment ceiling 2, declared/2 = 7, 4) = 7, not
        // the bare segment ceiling.
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(livePlaylist(14, 2.0, 25));
        assertTrue(result.changed());
        assertEquals(14, result.declaredTargetDuration());
        assertEquals(7, result.targetDuration());
        assertEquals(50.0, result.windowSeconds(), 0.001);
        assertEquals(22.5, result.lagSeconds(), 0.001);
        assertTrue(result.text().contains("#EXT-X-TARGETDURATION:7\n"));
        assertTrue(result.text().contains(
                "#EXT-X-START:TIME-OFFSET=-22.500,PRECISE=NO\n"));
        assertTrue(result.text().contains("#EXT-X-MEDIA-SEQUENCE:100\n"));
        assertTrue(result.text().contains("seg124.ts\n"));
        // Injected directly after the header TARGETDURATION, i.e. before
        // the first segment.
        assertTrue(result.text().indexOf("#EXT-X-START:")
                < result.text().indexOf("#EXTINF:"));
    }

    @Test
    public void targetDurationFloorIsMaxOfCeilingHalfDeclaredAndFour() {
        // Ceiling wins: declared 10 over 6s segments -> max(6, 5, 4) = 6.
        assertEquals(6, ExoLivePlaylistPolicy.normalize(
                livePlaylist(10, 6.0, 8)).targetDuration());
        // Absolute floor wins: declared 6 over 2s segments -> max(2, 3, 4) = 4.
        assertEquals(4, ExoLivePlaylistPolicy.normalize(
                livePlaylist(6, 2.0, 25)).targetDuration());
        // Half-declared rounds up: declared 15 -> max(2, 8, 4) = 8.
        assertEquals(8, ExoLivePlaylistPolicy.normalize(
                livePlaylist(15, 2.0, 25)).targetDuration());
        // Floor reaching the declared value means no rewrite at all:
        // declared 4 over 1s segments -> floor 4, untouched.
        String text = livePlaylist(4, 1.0, 25);
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(text);
        assertFalse(result.changed());
        assertEquals(text, result.text());
    }

    @Test
    public void honestTargetDurationIsCompletelyUntouched() {
        // No TARGETDURATION rewrite and no EXT-X-START injection, even
        // when an existing start offset sits at the window edge.
        String honest = livePlaylist(6, 6.0, 8);
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(honest);
        assertFalse(result.changed());
        assertEquals(honest, result.text());
        String edgeStart = honest.replace(
                "#EXT-X-MEDIA-SEQUENCE:100\n",
                "#EXT-X-START:TIME-OFFSET=-42.000,PRECISE=NO\n"
                        + "#EXT-X-MEDIA-SEQUENCE:100\n");
        result = ExoLivePlaylistPolicy.normalize(edgeStart);
        assertFalse(result.changed());
        assertEquals(edgeStart, result.text());
    }

    @Test
    public void usableExistingStartOffsetIsKeptWhenTargetDurationInflated() {
        String text = livePlaylist(14, 2.0, 25).replace(
                "#EXT-X-MEDIA-SEQUENCE:100\n",
                "#EXT-X-START:TIME-OFFSET=-18.000,PRECISE=NO\n"
                        + "#EXT-X-MEDIA-SEQUENCE:100\n");
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(text);
        assertTrue(result.changed());
        assertEquals(7, result.targetDuration());
        assertEquals(18.0, result.lagSeconds(), 0.001);
        assertEquals(1, countOccurrences(result.text(), "#EXT-X-START:"));
        assertTrue(result.text().contains("TIME-OFFSET=-18.000"));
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
        assertEquals(1, countOccurrences(result.text(), "#EXT-X-START:"));
        assertFalse(result.text().contains("TIME-OFFSET=-42.000"));
        assertTrue(result.text().contains("TIME-OFFSET=-22.500"));
    }

    @Test
    public void duplicateStartTagsAreReducedToAtMostOne() {
        // Two usable: the first is kept, the second dropped.
        String twoUsable = livePlaylist(14, 2.0, 25).replace(
                "#EXT-X-MEDIA-SEQUENCE:100\n",
                "#EXT-X-START:TIME-OFFSET=-18.000,PRECISE=NO\n"
                        + "#EXT-X-START:TIME-OFFSET=-20.000,PRECISE=NO\n"
                        + "#EXT-X-MEDIA-SEQUENCE:100\n");
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(twoUsable);
        assertTrue(result.changed());
        assertEquals(1, countOccurrences(result.text(), "#EXT-X-START:"));
        assertTrue(result.text().contains("TIME-OFFSET=-18.000"));
        assertFalse(result.text().contains("TIME-OFFSET=-20.000"));
        // None usable: both dropped, exactly one injected.
        String noneUsable = livePlaylist(14, 2.0, 25).replace(
                "#EXT-X-MEDIA-SEQUENCE:100\n",
                "#EXT-X-START:TIME-OFFSET=-42.000,PRECISE=NO\n"
                        + "#EXT-X-START:TIME-OFFSET=-1.000,PRECISE=NO\n"
                        + "#EXT-X-MEDIA-SEQUENCE:100\n");
        result = ExoLivePlaylistPolicy.normalize(noneUsable);
        assertTrue(result.changed());
        assertEquals(1, countOccurrences(result.text(), "#EXT-X-START:"));
        assertTrue(result.text().contains("TIME-OFFSET=-22.500"));
    }

    @Test
    public void targetDurationAfterFirstSegmentIsUntouched() {
        // No header TARGETDURATION to anchor the injected start tag
        // before the first segment: leave the playlist alone entirely.
        String text = livePlaylist(14, 2.0, 25)
                .replace("#EXT-X-TARGETDURATION:14\n", "")
                .replace("seg100.ts\n",
                        "seg100.ts\n#EXT-X-TARGETDURATION:14\n");
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(text);
        assertFalse(result.changed());
        assertEquals(text, result.text());
    }

    @Test
    public void vodMasterLowLatencyAndLongWindowAreUntouched() {
        String vod = livePlaylist(14, 2.0, 25) + "#EXT-X-ENDLIST\n";
        assertFalse(ExoLivePlaylistPolicy.normalize(vod).changed());
        String master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n";
        assertFalse(ExoLivePlaylistPolicy.normalize(master).changed());
        String lowLatency = livePlaylist(14, 2.0, 25).replace(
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
    public void keyMapDiscontinuityAndEventStillNormalize() {
        // Encryption, init segments, discontinuity markers and a growing
        // EVENT window apply per segment wherever playback starts;
        // excluding them left those channels unnormalized.
        String base = livePlaylist(14, 2.0, 25);
        String[] included = {
                "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n",
                "#EXT-X-SESSION-KEY:METHOD=AES-128,URI=\"key.bin\"\n",
                "#EXT-X-MAP:URI=\"init.mp4\"\n",
                "#EXT-X-DISCONTINUITY\n",
                "#EXT-X-PLAYLIST-TYPE:EVENT\n",
                "#EXT-X-DISCONTINUITY-SEQUENCE:0\n",
        };
        for (String tag : included) {
            String text = base.replace("#EXT-X-MEDIA-SEQUENCE:100\n",
                    tag + "#EXT-X-MEDIA-SEQUENCE:100\n");
            ExoLivePlaylistPolicy.Result result =
                    ExoLivePlaylistPolicy.normalize(text);
            assertTrue(tag, result.changed());
            assertEquals(tag, 7, result.targetDuration());
            assertTrue(tag, result.text().contains(tag.trim()));
        }
    }

    @Test
    public void iFramesOnlySkipAndVodTypeAreUntouched() {
        String base = livePlaylist(14, 2.0, 25);
        String[] excluded = {
                "#EXT-X-I-FRAMES-ONLY\n",
                "#EXT-X-SKIP:SKIPPED-SEGMENTS=3\n",
                "#EXT-X-PLAYLIST-TYPE:VOD\n",
        };
        for (String tag : excluded) {
            String text = base.replace("#EXT-X-MEDIA-SEQUENCE:100\n",
                    tag + "#EXT-X-MEDIA-SEQUENCE:100\n");
            ExoLivePlaylistPolicy.Result result =
                    ExoLivePlaylistPolicy.normalize(text);
            assertFalse(tag, result.changed());
            assertEquals(tag, text, result.text());
        }
    }

    @Test
    public void twoSegmentShortWindowNormalizes() {
        // Observed 13s window starting at the oldest edge, never READY.
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(livePlaylist(14, 6.5, 2));
        assertTrue(result.changed());
        assertEquals(13.0, result.windowSeconds(), 0.001);
        assertEquals(7, result.targetDuration());
        assertEquals(6.5, result.lagSeconds(), 0.001);
    }

    @Test
    public void honestTargetDurationPinnedToEdgeOnlyGainsStart() {
        // 10s segments, 30s window, honest TD 10: implied lag 30s is
        // the whole window, so the default position is the oldest edge.
        // TD stays 10; only the start pin is added.
        ExoLivePlaylistPolicy.Result result =
                ExoLivePlaylistPolicy.normalize(livePlaylist(10, 10.0, 3));
        assertTrue(result.changed());
        assertEquals(10, result.declaredTargetDuration());
        assertEquals(10, result.targetDuration());
        assertEquals(13.5, result.lagSeconds(), 0.001);
        assertTrue(result.text().contains("#EXT-X-TARGETDURATION:10\n"));
        assertTrue(result.text().contains(
                "#EXT-X-START:TIME-OFFSET=-13.500,PRECISE=NO\n"));
        // Same honest TD with a usable start already present: untouched.
        String pinned = livePlaylist(10, 10.0, 3).replace(
                "#EXT-X-MEDIA-SEQUENCE:100\n",
                "#EXT-X-START:TIME-OFFSET=-13.500,PRECISE=NO\n"
                        + "#EXT-X-MEDIA-SEQUENCE:100\n");
        result = ExoLivePlaylistPolicy.normalize(pinned);
        assertFalse(result.changed());
        assertEquals(pinned, result.text());
    }

    @Test
    public void desiredLagStaysAwayFromBothEdges() {
        assertEquals(6.5, ExoLivePlaylistPolicy.desiredLagSeconds(13.0), 0.001);
        assertEquals(22.5, ExoLivePlaylistPolicy.desiredLagSeconds(50.0), 0.001);
        assertEquals(24.0, ExoLivePlaylistPolicy.desiredLagSeconds(120.0), 0.001);
    }
}
