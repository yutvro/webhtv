package com.fongmi.android.tv.player.exo;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.C;

import org.junit.Test;

public class ExoLiveLoadControlTest {

    @Test
    public void dynamicWindowIsLiveEvenWithoutTargetOffset() {
        // TV live: the MediaItem target offset is deliberately unset so
        // the playlist fills it in, and the load-control parameters then
        // report TIME_UNSET for a dynamic live window. Detection must
        // not depend on the target offset alone.
        assertTrue(ExoLiveLoadControl.isLiveSignals(
                C.TIME_UNSET, true, true, 50_000L, false));
        assertTrue(ExoLiveLoadControl.isLiveSignals(
                C.TIME_UNSET, false, true, 50_000L, false));
    }

    @Test
    public void explicitTargetOffsetAndHintAreLive() {
        assertTrue(ExoLiveLoadControl.isLiveSignals(
                12_000_000L, false, false, 3_600_000L, false));
        assertTrue(ExoLiveLoadControl.isLiveSignals(
                C.TIME_UNSET, false, false, 3_600_000L, true));
    }

    @Test
    public void shortStaticWindowIsLive() {
        // ~10s ENDLIST playlist re-fetched on every ENDED cycle.
        assertTrue(ExoLiveLoadControl.isLiveSignals(
                C.TIME_UNSET, false, false, 10_095L, false));
        assertTrue(ExoLiveLoadControl.isLiveSignals(
                C.TIME_UNSET, false, false,
                ExoLiveLoadControl.SHORT_WINDOW_MAX_MS, false));
    }

    @Test
    public void longStaticWindowIsVod() {
        assertFalse(ExoLiveLoadControl.isLiveSignals(
                C.TIME_UNSET, false, false, 3_600_000L, false));
        assertFalse(ExoLiveLoadControl.isLiveSignals(
                C.TIME_UNSET, false, false,
                ExoLiveLoadControl.SHORT_WINDOW_MAX_MS + 1, false));
        // Unknown duration before the manifest lands is not live.
        assertFalse(ExoLiveLoadControl.isLiveSignals(
                C.TIME_UNSET, false, false, C.TIME_UNSET, false));
        assertFalse(ExoLiveLoadControl.isLiveSignals(
                C.TIME_UNSET, false, false, 0L, false));
    }

    @Test
    public void inheritedNearEdgeLivePositionUsesDefault() {
        assertTrue(ExoUtil.shouldUseLiveDefaultPosition(true, 3_721L));
        assertTrue(ExoUtil.shouldUseLiveDefaultPosition(true, 0L));
        assertFalse(ExoUtil.shouldUseLiveDefaultPosition(true, 10_000L));
        assertFalse(ExoUtil.shouldUseLiveDefaultPosition(
                true, C.TIME_UNSET));
        // VOD resume is never dropped.
        assertFalse(ExoUtil.shouldUseLiveDefaultPosition(false, 3_721L));
    }
}
