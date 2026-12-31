package com.fongmi.android.tv.player.engine;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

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
}
