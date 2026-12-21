package androidx.media3.mpvplayer;

final class MpvStartupBufferPolicy {

    static final String CACHE_PAUSE = "yes";
    static final String CACHE_PAUSE_INITIAL = "no";

    // Live streams cannot refill from ahead of the live edge, so waiting for
    // the full VOD rebuffer watermark only adds a long frozen pause after
    // every underrun. Cap the live cache-pause wait at one second of cache;
    // cache-pause-initial is already "no", so startup itself never waits.
    static final int LIVE_CACHE_PAUSE_WAIT_MAX_MS = 1_000;

    private MpvStartupBufferPolicy() {
    }

    static boolean shouldApplyPerformanceOverlay(boolean performanceOptionsPriority) {
        return performanceOptionsPriority;
    }

    /**
     * Whether the loaded file counts as live for the cache-pause wait cap.
     * An explicit classification wins; otherwise an unknown duration is the
     * live signal (the same one the player timeline uses for isDynamic),
     * while any known duration keeps the configured VOD wait untouched.
     */
    static boolean isLiveForCachePause(boolean classifiedLive,
                                       boolean classifiedVod,
                                       long durationMs) {
        if (classifiedVod) return false;
        if (classifiedLive) return true;
        return durationMs <= 0;
    }

    /** Cache-pause wait for this file; live only ever lowers the wait. */
    static int cachePauseWaitMs(boolean live, int configuredRebufferMs) {
        int configured = Math.max(0, configuredRebufferMs);
        return live ? Math.min(configured, LIVE_CACHE_PAUSE_WAIT_MAX_MS) : configured;
    }
}
