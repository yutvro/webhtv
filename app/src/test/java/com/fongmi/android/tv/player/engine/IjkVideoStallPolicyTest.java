package com.fongmi.android.tv.player.engine;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class IjkVideoStallPolicyTest {

    @Test
    public void renderingOutputIsHealthy() {
        assertEquals(IjkVideoStallPolicy.Verdict.HEALTHY,
                IjkVideoStallPolicy.classify(true, 25f, 0, 0));
        assertEquals(IjkVideoStallPolicy.Verdict.HEALTHY,
                IjkVideoStallPolicy.classify(true, 1f, 9_000, 9_000));
    }

    @Test
    public void stoppedOutputWithQueuedDataIsStallSuspect() {
        assertEquals(IjkVideoStallPolicy.Verdict.STALL_SUSPECT,
                IjkVideoStallPolicy.classify(true, 0f, 4_000, 200));
        assertEquals(IjkVideoStallPolicy.Verdict.STALL_SUSPECT,
                IjkVideoStallPolicy.classify(true, 0.2f, 0, 3_000));
    }

    @Test
    public void stoppedOutputWithEmptyQueuesIsNetworkSuspect() {
        assertEquals(IjkVideoStallPolicy.Verdict.NETWORK_SUSPECT,
                IjkVideoStallPolicy.classify(true, 0f, 0, 0));
        assertEquals(IjkVideoStallPolicy.Verdict.NETWORK_SUSPECT,
                IjkVideoStallPolicy.classify(true, 0f, 500, 500));
    }

    @Test
    public void ineligibleOrUnknownFpsNeverActs() {
        assertEquals(IjkVideoStallPolicy.Verdict.INELIGIBLE,
                IjkVideoStallPolicy.classify(false, 0f, 9_000, 9_000));
        assertEquals(IjkVideoStallPolicy.Verdict.INELIGIBLE,
                IjkVideoStallPolicy.classify(true, Float.NaN, 9_000, 9_000));
        assertEquals(IjkVideoStallPolicy.Verdict.INELIGIBLE,
                IjkVideoStallPolicy.classify(true, -1f, 9_000, 9_000));
    }

    @Test
    public void recoveryLadderIsBoundedPerEpisode() {
        assertEquals(IjkVideoStallPolicy.Action.REBIND_SURFACE,
                IjkVideoStallPolicy.nextAction(false, false, false, true));
        assertEquals(IjkVideoStallPolicy.Action.REOPEN_SAME_DECODE,
                IjkVideoStallPolicy.nextAction(true, false, false, true));
        assertEquals(IjkVideoStallPolicy.Action.REOPEN_SOFT_DECODE,
                IjkVideoStallPolicy.nextAction(true, true, false, true));
        assertEquals(IjkVideoStallPolicy.Action.EXHAUSTED,
                IjkVideoStallPolicy.nextAction(true, true, true, true));
        // Already soft: no soft-rebuild stage to spend.
        assertEquals(IjkVideoStallPolicy.Action.EXHAUSTED,
                IjkVideoStallPolicy.nextAction(true, true, false, false));
    }

    @Test
    public void shortLiveWindowReopensButVodNeverDoes() {
        // Effective live (scene or latched) always reopens,
        // whatever the duration.
        assertTrue(IjkVideoStallPolicy.isShortLiveWindow(
                true, false, true, 50_000));
        assertTrue(IjkVideoStallPolicy.isShortLiveWindow(
                true, false, false, -1));
        // Unclassified candidate inside a short window reopens.
        assertTrue(IjkVideoStallPolicy.isShortLiveWindow(
                false, false, true, 50_000));
        // Authoritative VOD (ENDLIST) never reopens, latch or not.
        assertFalse(IjkVideoStallPolicy.isShortLiveWindow(
                false, true, true, 50_000));
        assertFalse(IjkVideoStallPolicy.isShortLiveWindow(
                true, true, true, 50_000));
        // Legacy duration-guess VOD is not passed as a veto: a
        // candidate window past the legacy 60s threshold still
        // reopens inside the short-window ceiling.
        assertTrue(IjkVideoStallPolicy.isShortLiveWindow(
                false, false, true, 90_000));
        assertTrue(IjkVideoStallPolicy.isShortLiveWindow(
                false, false, true, 120_000));
        // Long or unknown unclassified durations do not reopen.
        assertFalse(IjkVideoStallPolicy.isShortLiveWindow(
                false, false, true, 3_600_000));
        assertFalse(IjkVideoStallPolicy.isShortLiveWindow(
                false, false, true, -1));
        assertFalse(IjkVideoStallPolicy.isShortLiveWindow(
                false, false, false, 50_000));
    }

    @Test
    public void nearTailOnlyInsideLastWindowSlice() {
        assertTrue(IjkVideoStallPolicy.isNearTail(49_000, 50_000));
        assertTrue(IjkVideoStallPolicy.isNearTail(35_000, 50_000));
        assertFalse(IjkVideoStallPolicy.isNearTail(34_999, 50_000));
        assertFalse(IjkVideoStallPolicy.isNearTail(0, -1));
    }

    @Test
    public void oversizeCeilingTrusts2kButNot4k() {
        assertFalse(IjkVideoStallPolicy.isOversize(1920, 1080));
        assertFalse(IjkVideoStallPolicy.isOversize(2560, 1440));
        assertTrue(IjkVideoStallPolicy.isOversize(3840, 2160));
        assertTrue(IjkVideoStallPolicy.isAbsurdSize(16384, 2160));
        assertFalse(IjkVideoStallPolicy.isAbsurdSize(3840, 2160));
    }

    @Test
    public void firstFrameLadderSkipsUselessRebind() {
        // Audio + size known: decoder wedged, rebind proven useless.
        assertEquals(IjkVideoStallPolicy.FirstFrameAction.SOFT_REBUILD,
                IjkVideoStallPolicy.nextFirstFrameAction(
                        true, true, false, true, true, false, false));
        // Nothing rendered yet: rebind still first.
        assertEquals(IjkVideoStallPolicy.FirstFrameAction.REBIND_SURFACE,
                IjkVideoStallPolicy.nextFirstFrameAction(
                        false, false, false, true, true, false, false));
        // Oversize on leanback/32-bit: soft not viable, fall back.
        assertEquals(IjkVideoStallPolicy.FirstFrameAction.ENGINE_FALLBACK,
                IjkVideoStallPolicy.nextFirstFrameAction(
                        true, true, true, true, false, false, false));
        // Oversize where soft is viable: one soft attempt.
        assertEquals(IjkVideoStallPolicy.FirstFrameAction.SOFT_REBUILD,
                IjkVideoStallPolicy.nextFirstFrameAction(
                        true, true, true, true, true, false, false));
        assertEquals(IjkVideoStallPolicy.FirstFrameAction.ENGINE_FALLBACK,
                IjkVideoStallPolicy.nextFirstFrameAction(
                        true, true, true, true, true, false, true));
        // Already soft: fallback, never rebuild soft again.
        assertEquals(IjkVideoStallPolicy.FirstFrameAction.ENGINE_FALLBACK,
                IjkVideoStallPolicy.nextFirstFrameAction(
                        true, true, false, false, true, true, true));
    }

    @Test
    public void firstFrameTimeoutsShortenWithAudioAndOversize() {
        assertEquals(4_000,
                IjkVideoStallPolicy.firstFrameTimeoutMs(false, false));
        assertEquals(2_500,
                IjkVideoStallPolicy.firstFrameTimeoutMs(true, false));
        assertEquals(2_500,
                IjkVideoStallPolicy.firstFrameTimeoutMs(false, false, true));
        assertEquals(3_000,
                IjkVideoStallPolicy.firstFrameTimeoutMs(true, true, true));
    }

    @Test
    public void pictureQueueCappedOnlyForOversize() {
        assertEquals(3, IjkVideoStallPolicy.cappedPictureQueue(8, true));
        assertEquals(8, IjkVideoStallPolicy.cappedPictureQueue(8, false));
        assertEquals(3, IjkVideoStallPolicy.cappedPictureQueue(3, true));
    }
}
