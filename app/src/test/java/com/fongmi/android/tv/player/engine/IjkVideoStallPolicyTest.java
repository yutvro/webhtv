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
        // Authoritative live always reopens, whatever the duration.
        assertTrue(IjkVideoStallPolicy.isShortLiveWindow(
                true, false, true, 50_000));
        assertTrue(IjkVideoStallPolicy.isShortLiveWindow(
                true, false, false, -1));
        // Unclassified candidate inside a short window reopens.
        assertTrue(IjkVideoStallPolicy.isShortLiveWindow(
                false, false, true, 50_000));
        // Authoritative VOD (ENDLIST) never reopens.
        assertFalse(IjkVideoStallPolicy.isShortLiveWindow(
                false, true, true, 50_000));
        assertFalse(IjkVideoStallPolicy.isShortLiveWindow(
                true, true, true, 50_000));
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
}
