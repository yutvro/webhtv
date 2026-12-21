package androidx.media3.mpvplayer;

final class MpvStartupBufferPolicy {

    static final String CACHE_PAUSE = "yes";
    static final String CACHE_PAUSE_INITIAL = "no";

    // Live streams cannot refill from ahead of the live edge, so waiting for
    // the full VOD rebuffer watermark only adds a long frozen pause after
    // every underrun. Cap the live cache-pause wait at one second of cache;
    // cache-pause-initial is already "no", so startup itself never waits.
    static final int LIVE_CACHE_PAUSE_WAIT_MAX_MS = 1_000;

    // Live edge cannot supply a VOD-sized forward cache: cache-secs=20 makes
    // the demuxer chase segments that do not exist yet, so playback shows a
    // first frame, stalls at the edge and dies on network-timeout. Cap the
    // live forward cache/readahead to a couple of segments instead.
    static final int LIVE_CACHE_SECONDS_MAX = 6;
    static final int LIVE_READAHEAD_SECONDS_MAX = 2;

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

    /** Forward cache seconds for this file; live only ever lowers it. */
    static int cacheSeconds(boolean live, int configuredCacheSeconds) {
        int configured = Math.max(0, configuredCacheSeconds);
        return live ? Math.min(configured, LIVE_CACHE_SECONDS_MAX) : configured;
    }

    /** Demuxer readahead seconds for this file; live only ever lowers it. */
    static int readaheadSeconds(boolean live, int configuredReadaheadSeconds) {
        int configured = Math.max(0, configuredReadaheadSeconds);
        return live ? Math.min(configured, LIVE_READAHEAD_SECONDS_MAX) : configured;
    }

    /**
     * Whether an HLS media playlist is live: segment entries present, no
     * ENDLIST, and not explicitly PLAYLIST-TYPE:VOD. Master playlists (no
     * EXTINF) return false so variant playlists still go through the proxy
     * and the nested media playlist makes the live call. EVENT playlists
     * count as live (still growing, no ENDLIST yet).
     */
    static boolean isLiveMediaPlaylist(String text) {
        if (text == null) return false;
        String upper = text.toUpperCase(java.util.Locale.US);
        if (upper.contains("#EXT-X-ENDLIST")) return false;
        if (upper.contains("#EXT-X-PLAYLIST-TYPE:VOD")
                || upper.contains("#EXT-X-PLAYLIST-TYPE: VOD")) return false;
        return upper.contains("#EXTINF")
                || upper.contains("#EXT-X-PART")
                || upper.contains("#EXT-X-TARGETDURATION");
    }
}
