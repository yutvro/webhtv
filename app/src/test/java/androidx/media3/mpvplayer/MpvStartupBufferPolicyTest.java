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
    public void unknownDurationIsLiveAndKnownDurationIsVod() {
        assertTrue(MpvStartupBufferPolicy.isLiveForCachePause(false, false, -1));
        assertTrue(MpvStartupBufferPolicy.isLiveForCachePause(false, false, 0));
        assertFalse(MpvStartupBufferPolicy.isLiveForCachePause(false, false, 45_000));
    }
}
