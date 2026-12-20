package com.fongmi.android.tv.player.exo;

import java.util.List;

/**
 * Latest EXO ad splice points (filtered-timeline positions where ad segments
 * were removed), published by {@link ExoAdPlaylistDataSource} and read by the
 * EXO engine for the splice seek-over. Single active playback is assumed;
 * the engine clears this on every start.
 */
public final class ExoAdSpliceRegistry {

    private static volatile List<Long> splicePointsMs = List.of();

    private ExoAdSpliceRegistry() {
    }

    static void publish(List<Long> points) {
        if (points != null && !points.isEmpty()) splicePointsMs = List.copyOf(points);
    }

    public static List<Long> splicePointsMs() {
        return splicePointsMs;
    }

    public static void clear() {
        splicePointsMs = List.of();
    }
}
