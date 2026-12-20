package com.fongmi.android.tv.player;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Decides when EXO/IJK playback should seek over the mixed-frame region at an
 * ad splice point (where ad segments were removed from the playlist). The
 * seek keeps the last programme frame on screen instead of showing the one
 * ad frame that can sit inside the retained segment at the boundary; no
 * black overlay is used. Pure logic, polled from the playback page.
 */
public final class AdSpliceSkipPolicy {

    /** Start the seek this far before the splice so the ad tail frame is not shown. */
    static final long PRE_MS = 100;
    /** Land this far after the splice, past the ad head frame inside the next segment. */
    static final long POST_MS = 250;
    /** A poll this late past the splice still seeks; later than that the frame already passed. */
    static final long LATE_MS = 150;
    /** Seeking back this far before a handled splice re-arms it. */
    static final long REARM_MS = 1_000;

    private List<Long> splices = List.of();
    private final Set<Long> handled = new HashSet<>();

    /**
     * Returns the seek target in ms, or -1 for no seek. Only seeks while
     * playing, once per splice pass, and never backwards or past the end.
     */
    public long poll(long positionMs, long durationMs, boolean playing, List<Long> splicePointsMs) {
        List<Long> current = splicePointsMs == null ? List.of() : splicePointsMs;
        if (!current.equals(splices)) {
            splices = List.copyOf(current);
            handled.clear();
        }
        if (splices.isEmpty() || positionMs < 0) return -1;
        for (Long splice : splices) {
            if (positionMs < splice - REARM_MS) handled.remove(splice);
        }
        if (!playing) return -1;
        for (Long splice : splices) {
            if (handled.contains(splice)) continue;
            if (positionMs < splice - PRE_MS || positionMs > splice + LATE_MS) continue;
            long target = splice + POST_MS;
            if (target <= positionMs) continue;
            if (durationMs > 0 && target >= durationMs - 500) {
                handled.add(splice);
                continue;
            }
            handled.add(splice);
            return target;
        }
        return -1;
    }

    public void reset() {
        splices = List.of();
        handled.clear();
    }
}
