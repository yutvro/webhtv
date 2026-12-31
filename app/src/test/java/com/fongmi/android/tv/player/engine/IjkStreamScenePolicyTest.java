package com.fongmi.android.tv.player.engine;

import androidx.media3.common.C;

import com.fongmi.android.tv.player.PlaybackAutoContext;
import com.fongmi.android.tv.player.PlaybackResourceClassifier;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class IjkStreamScenePolicyTest {

    @Test
    public void hlsEndListIsAuthoritativeVod() {
        IjkStreamScenePolicy.Decision decision = IjkStreamScenePolicy.resolve(
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n#EXT-X-ENDLIST\n", 100),
                120_000,
                Long.MAX_VALUE);

        assertTrue(decision.authoritative());
        assertTrue(decision.vod());
        assertFalse(decision.live());
        assertFalse(decision.dynamic());
        assertTrue(decision.seekable());
        assertEquals(IjkStreamScenePolicy.Reason.MANIFEST_VOD, decision.reason());
    }

    @Test
    public void regularHlsLiveUsesThreeTargetDurations() {
        IjkStreamScenePolicy.Decision decision = IjkStreamScenePolicy.resolve(
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n", 100),
                C.TIME_UNSET,
                200);

        assertTrue(decision.authoritative());
        assertTrue(decision.live());
        assertTrue(decision.dynamic());
        assertFalse(decision.vod());
        assertEquals(18_000, decision.targetOffsetMs());
    }

    @Test
    public void regularHlsLivePrefersDeclaredHoldBack() {
        IjkStreamScenePolicy.Decision decision = IjkStreamScenePolicy.resolve(
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:6\n"
                                + "#EXT-X-SERVER-CONTROL:HOLD-BACK=12\n"
                                + "#EXTINF:6,\na.ts\n",
                        100),
                C.TIME_UNSET,
                200);

        assertEquals(12_000, decision.targetOffsetMs());
    }

    @Test
    public void lowLatencyHlsPrefersPartHoldBack() {
        IjkStreamScenePolicy.Decision decision = IjkStreamScenePolicy.resolve(
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:2\n"
                                + "#EXT-X-SERVER-CONTROL:HOLD-BACK=6,PART-HOLD-BACK=1.2\n"
                                + "#EXT-X-PART-INF:PART-TARGET=0.333\n"
                                + "#EXT-X-PART:DURATION=0.333,URI=p.m4s\n",
                        100),
                C.TIME_UNSET,
                200);

        assertEquals(PlaybackAutoContext.StreamKind.LOW_LATENCY_LIVE,
                decision.streamKind());
        assertEquals(1_200, decision.targetOffsetMs());
        assertEquals(IjkStreamScenePolicy.Reason.MANIFEST_LOW_LATENCY_LIVE,
                decision.reason());
    }

    @Test
    public void lowLatencyHlsFallsBackToThreePartDurations() {
        IjkStreamScenePolicy.Decision decision = IjkStreamScenePolicy.resolve(
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:2\n"
                                + "#EXT-X-PART-INF:PART-TARGET=0.333\n"
                                + "#EXT-X-PART:DURATION=0.333,URI=p.m4s\n",
                        100),
                C.TIME_UNSET,
                200);

        assertEquals(999, decision.targetOffsetMs());
    }

    @Test
    public void segmentedUnknownWithoutCandidateNeverUsesDurationGuess() {
        PlaybackResourceClassifier.Classification hlsRequest =
                PlaybackResourceClassifier.classifyRequest(
                        "https://origin.invalid/live.m3u8", "hls", "hls");

        IjkStreamScenePolicy.Decision shortDuration =
                IjkStreamScenePolicy.resolve(hlsRequest, 10_000, 100);
        IjkStreamScenePolicy.Decision longDuration =
                IjkStreamScenePolicy.resolve(hlsRequest, 120_000, 100);

        for (IjkStreamScenePolicy.Decision decision
                : new IjkStreamScenePolicy.Decision[]{shortDuration, longDuration}) {
            assertTrue(decision.segmented());
            assertFalse(decision.authoritative());
            assertFalse(decision.live());
            assertFalse(decision.vod());
            assertFalse(decision.dynamic());
            assertEquals(PlaybackAutoContext.StreamKind.UNKNOWN,
                    decision.streamKind());
        }
        assertTrue(shortDuration.seekable());
        assertTrue(longDuration.seekable());
    }

    @Test
    public void hlsMasterDoesNotBecomeLiveFromUnknownDuration() {
        IjkStreamScenePolicy.Decision decision = IjkStreamScenePolicy.resolve(
                hls("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\na.m3u8\n", 100),
                C.TIME_UNSET,
                200);

        assertFalse(decision.live());
        assertFalse(decision.vod());
        assertFalse(decision.dynamic());
        assertEquals(IjkStreamScenePolicy.Reason.MANIFEST_NOT_MEDIA,
                decision.reason());
    }

    @Test
    public void dashStaticAndDynamicUseManifestFacts() {
        PlaybackResourceClassifier.Classification vod =
                PlaybackResourceClassifier.classifyDash(
                        "https://origin.invalid/vod.mpd", null,
                        "<MPD type='static'><Period/></MPD>", 100);
        PlaybackResourceClassifier.Classification live =
                PlaybackResourceClassifier.classifyDash(
                        "https://origin.invalid/live.mpd", null,
                        "<MPD type='dynamic'><Period/></MPD>", 100);

        assertTrue(IjkStreamScenePolicy.resolve(vod, 10_000, Long.MAX_VALUE).vod());
        IjkStreamScenePolicy.Decision liveDecision =
                IjkStreamScenePolicy.resolve(live, C.TIME_UNSET, 200);
        assertTrue(liveDecision.live());
        assertTrue(liveDecision.dynamic());
        assertEquals(C.TIME_UNSET, liveDecision.targetOffsetMs());
    }

    @Test
    public void staleDynamicManifestReturnsUnknownUntilRefreshed() {
        PlaybackResourceClassifier.Classification live =
                PlaybackResourceClassifier.classifyDash(
                        "https://origin.invalid/live.mpd", null,
                        "<MPD type='dynamic'><Period/></MPD>", 100);

        IjkStreamScenePolicy.Decision stale =
                IjkStreamScenePolicy.resolve(live, C.TIME_UNSET, 30_100);

        assertFalse(stale.authoritative());
        assertFalse(stale.live());
        assertFalse(stale.vod());
        assertEquals(IjkStreamScenePolicy.Reason.MANIFEST_STALE, stale.reason());
    }

    @Test
    public void candidateShortWindowRescuesSegmentedUnknownAsNonAuthoritativeLive() {
        PlaybackResourceClassifier.Classification hlsRequest =
                PlaybackResourceClassifier.classifyRequest(
                        "https://origin.invalid/live.m3u8", "hls", "hls");

        IjkStreamScenePolicy.Decision decision =
                IjkStreamScenePolicy.resolve(hlsRequest, 50_000, 100, true);

        assertTrue(decision.segmented());
        assertTrue(decision.live());
        assertFalse(decision.authoritative());
        assertFalse(decision.vod());
        assertTrue(decision.dynamic());
        assertEquals(PlaybackAutoContext.StreamKind.LIVE,
                decision.streamKind());
        assertEquals(
                IjkStreamScenePolicy.Reason.CANDIDATE_SHORT_WINDOW_LIVE,
                decision.reason());
        // Boundaries: 120s in, past it / unset / zero / no candidate out.
        assertTrue(IjkStreamScenePolicy.resolve(
                hlsRequest, 120_000, 100, true).live());
        assertFalse(IjkStreamScenePolicy.resolve(
                hlsRequest, 120_001, 100, true).live());
        assertFalse(IjkStreamScenePolicy.resolve(
                hlsRequest, C.TIME_UNSET, 100, true).live());
        assertFalse(IjkStreamScenePolicy.resolve(
                hlsRequest, 0, 100, true).live());
        assertFalse(IjkStreamScenePolicy.resolve(
                hlsRequest, 50_000, 100, false).live());
    }

    @Test
    public void candidateShortWindowRescuesStaleAndMasterButNeverAuthoritativeVod() {
        // Stale live manifest + short window: the stall stopped the
        // refresh, so the verdict must not self-destruct.
        PlaybackResourceClassifier.Classification live =
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n", 100);
        IjkStreamScenePolicy.Decision stale =
                IjkStreamScenePolicy.resolve(live, 50_000, Long.MAX_VALUE, true);
        assertTrue(stale.live());
        assertFalse(stale.authoritative());
        // A long stale window is the latch's job, not the fallback's.
        assertFalse(IjkStreamScenePolicy.resolve(
                live, 3_600_000, Long.MAX_VALUE, true).live());

        // Master only (media manifest never observed) + short window.
        PlaybackResourceClassifier.Classification master =
                hls("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\na.m3u8\n", 100);
        assertTrue(IjkStreamScenePolicy.resolve(
                master, 50_000, 200, true).live());

        // Authoritative VOD always wins over the candidate fallback.
        PlaybackResourceClassifier.Classification vod =
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n"
                        + "#EXT-X-ENDLIST\n", 100);
        IjkStreamScenePolicy.Decision vodDecision =
                IjkStreamScenePolicy.resolve(vod, 50_000, 200, true);
        assertTrue(vodDecision.vod());
        assertTrue(vodDecision.authoritative());
        assertFalse(vodDecision.live());
    }

    @Test
    public void liveLatchSurvivesStaleAndLegacyVodButNotAuthoritativeVod() {
        PlaybackResourceClassifier.Classification live =
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n", 100);
        IjkStreamScenePolicy.Decision stale =
                IjkStreamScenePolicy.resolve(live, C.TIME_UNSET, Long.MAX_VALUE);
        assertFalse(stale.live());
        assertTrue(IjkStreamScenePolicy.isLive(stale, true));
        assertFalse(IjkStreamScenePolicy.isLive(stale, false));

        // Legacy duration-guess VOD does not veto the latch.
        IjkStreamScenePolicy.Decision legacyVod = IjkStreamScenePolicy.resolve(
                PlaybackResourceClassifier.classifyRequest(
                        "https://origin.invalid/movie.mp4", "video/mp4", null),
                120_000, 100);
        assertTrue(legacyVod.vod());
        assertFalse(IjkStreamScenePolicy.isAuthoritativeVod(legacyVod));
        assertTrue(IjkStreamScenePolicy.isLive(legacyVod, true));

        // Authoritative VOD does.
        IjkStreamScenePolicy.Decision vod = IjkStreamScenePolicy.resolve(
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n"
                        + "#EXT-X-ENDLIST\n", 100),
                50_000, 200, true);
        assertTrue(IjkStreamScenePolicy.isAuthoritativeVod(vod));
        assertFalse(IjkStreamScenePolicy.isLive(vod, true));
        assertFalse(IjkStreamScenePolicy.isLive(null, true));
    }

    @Test
    public void nonSegmentedResourcesKeepLegacyDurationCompatibility() {
        PlaybackResourceClassifier.Classification progressive =
                PlaybackResourceClassifier.classifyRequest(
                        "https://origin.invalid/movie.mp4", "video/mp4", null);

        IjkStreamScenePolicy.Decision unknownDuration =
                IjkStreamScenePolicy.resolve(progressive, C.TIME_UNSET, 100);
        IjkStreamScenePolicy.Decision shortDuration =
                IjkStreamScenePolicy.resolve(progressive, 30_000, 100);
        IjkStreamScenePolicy.Decision exactBoundary =
                IjkStreamScenePolicy.resolve(progressive, 60_000, 100);
        IjkStreamScenePolicy.Decision longDuration =
                IjkStreamScenePolicy.resolve(progressive, 120_000, 100);

        assertTrue(unknownDuration.live());
        assertTrue(unknownDuration.dynamic());
        assertTrue(shortDuration.live());
        assertFalse(shortDuration.dynamic());
        assertFalse(exactBoundary.live());
        assertFalse(exactBoundary.vod());
        assertTrue(longDuration.vod());
        assertFalse(longDuration.live());
    }

    @Test
    public void timelineSnapshotContainsOnlySafeFactsAndRefreshIdentity() {
        IjkStreamScenePolicy.Decision first = IjkStreamScenePolicy.resolve(
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\na.ts\n", 100),
                C.TIME_UNSET,
                100);
        IjkStreamScenePolicy.Decision refresh = IjkStreamScenePolicy.resolve(
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\na.ts\n", 200),
                C.TIME_UNSET,
                200);

        assertNotNull(first.timelineSnapshot());
        assertEquals(100, first.timelineSnapshot().observedAtElapsedMs());
        assertNotEquals(first.timelineSnapshot(), refresh.timelineSnapshot());
        String safe = first.timelineSnapshot().toString();
        assertFalse(safe.contains("origin.invalid"));
        assertFalse(safe.contains("index.m3u8"));
    }

    @Test
    public void progressiveTimelineDoesNotInventManifestObject() {
        IjkStreamScenePolicy.Decision decision = IjkStreamScenePolicy.resolve(
                PlaybackResourceClassifier.classifyRequest(
                        "https://origin.invalid/movie.mp4", "video/mp4", null),
                120_000,
                100);

        assertNull(decision.timelineSnapshot());
    }


    @Test
    public void candidateShortWindowRescuesNonSegmentedLive() {
        // Direct TS/FLV live: protocol unknown, 90s sliding window
        // used to be legacy VOD and disarmed the guard.
        PlaybackResourceClassifier.Classification direct =
                PlaybackResourceClassifier.classifyRequest(
                        "http://origin.invalid/channel.ts", null, null);
        IjkStreamScenePolicy.Decision decision =
                IjkStreamScenePolicy.resolve(direct, 90_000, 100, true);
        assertTrue(decision.live());
        assertFalse(decision.authoritative());
        assertFalse(decision.segmented());
        assertEquals(
                IjkStreamScenePolicy.Reason.CANDIDATE_SHORT_WINDOW_LIVE,
                decision.reason());
        // Without the candidate shape it stays legacy VOD.
        assertTrue(IjkStreamScenePolicy.resolve(
                direct, 90_000, 100, false).vod());
        // Long candidate duration is not rescued.
        assertFalse(IjkStreamScenePolicy.resolve(
                direct, 3_600_000, 100, true).live());
    }

    @Test
    public void provisionalLiveCoversManifestGapOnlyWithHint() {
        // Channel switch: manifest not yet observed, scene unknown.
        IjkStreamScenePolicy.Decision unknown =
                IjkStreamScenePolicy.resolve(
                        PlaybackResourceClassifier.classifyRequest(
                                "https://origin.invalid/live/index.m3u8",
                                "application/vnd.apple.mpegurl", null),
                        C.TIME_UNSET, 100, true);
        assertTrue(IjkStreamScenePolicy.isProvisionalLive(
                unknown, true, true, false, 100));
        assertTrue(IjkStreamScenePolicy.isLive(unknown, false, true));
        // No hint (first entry / VOD browsing): not provisional.
        assertFalse(IjkStreamScenePolicy.isProvisionalLive(
                unknown, true, false, false, 100));
        // Manifest observed or window expired: not provisional.
        assertFalse(IjkStreamScenePolicy.isProvisionalLive(
                unknown, true, true, true, 100));
        assertFalse(IjkStreamScenePolicy.isProvisionalLive(
                unknown, true, true, false, 31_000));
        // Authoritative VOD vetoes provisional at once.
        IjkStreamScenePolicy.Decision vod = IjkStreamScenePolicy.resolve(
                hls("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n"
                        + "#EXT-X-ENDLIST\n", 100),
                50_000, 200, true);
        assertFalse(IjkStreamScenePolicy.isProvisionalLive(
                vod, true, true, false, 100));
        assertFalse(IjkStreamScenePolicy.isLive(vod, false, true));
    }

    private static PlaybackResourceClassifier.Classification hls(
            String text,
            long observedAtMs) {
        return PlaybackResourceClassifier.classifyHls(
                "https://proxy.invalid/index.m3u8",
                "https://origin.invalid/index.m3u8",
                text,
                observedAtMs);
    }
}
