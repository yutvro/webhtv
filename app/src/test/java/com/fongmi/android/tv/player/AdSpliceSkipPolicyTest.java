package com.fongmi.android.tv.player;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.List;

public class AdSpliceSkipPolicyTest {

    private static final List<Long> SPLICES = List.of(160_000L, 900_000L);
    private static final long DURATION = 3_600_000L;

    @Test
    public void seeksOverSpliceOnceWhilePlaying() {
        AdSpliceSkipPolicy policy = new AdSpliceSkipPolicy();
        assertEquals(-1, policy.poll(159_000, DURATION, true, SPLICES));
        assertEquals(160_250, policy.poll(159_950, DURATION, true, SPLICES));
        assertEquals(-1, policy.poll(160_100, DURATION, true, SPLICES));
        assertEquals(-1, policy.poll(500_000, DURATION, true, SPLICES));
        assertEquals(900_250, policy.poll(900_100, DURATION, true, SPLICES));
    }

    @Test
    public void pausedOrAlreadyPastNeverSeeks() {
        AdSpliceSkipPolicy policy = new AdSpliceSkipPolicy();
        assertEquals(-1, policy.poll(159_950, DURATION, false, SPLICES));
        // Resumed/seeked well past the splice: do not yank playback back.
        assertEquals(-1, policy.poll(165_000, DURATION, true, SPLICES));
    }

    @Test
    public void seekingBackRearmsSplice() {
        AdSpliceSkipPolicy policy = new AdSpliceSkipPolicy();
        assertEquals(160_250, policy.poll(160_000, DURATION, true, SPLICES));
        assertEquals(-1, policy.poll(120_000, DURATION, true, SPLICES));
        assertEquals(160_250, policy.poll(159_980, DURATION, true, SPLICES));
    }

    @Test
    public void headSpliceAndNewPlaylistReset() {
        AdSpliceSkipPolicy policy = new AdSpliceSkipPolicy();
        assertEquals(250, policy.poll(0, DURATION, true, List.of(0L)));
        assertEquals(-1, policy.poll(100, DURATION, true, List.of(0L)));
        // A different splice list (next episode) starts fresh.
        assertEquals(250, policy.poll(0, DURATION, true, List.of(0L, 60_000L)));
        assertEquals(-1, policy.poll(0, DURATION, true, List.of()));
    }

    @Test
    public void spliceNearEndDoesNotSeekPastDuration() {
        AdSpliceSkipPolicy policy = new AdSpliceSkipPolicy();
        assertEquals(-1, policy.poll(3_599_900, DURATION, true, List.of(3_599_900L)));
    }
}
