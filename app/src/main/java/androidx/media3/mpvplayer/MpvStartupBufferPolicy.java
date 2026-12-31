package androidx.media3.mpvplayer;

final class MpvStartupBufferPolicy {

    static final String CACHE_PAUSE = "yes";
    static final String CACHE_PAUSE_INITIAL = "no";

    // Live streams cannot refill from ahead of the live edge, so waiting for
    // the full VOD rebuffer watermark only adds a long frozen pause after
    // every underrun. Cap the live cache-pause wait at one second of cache;
    // cache-pause-initial is already "no", so startup itself never waits.
    static final int LIVE_CACHE_PAUSE_WAIT_MAX_MS = 1_000;

    // Live edge cannot supply a VOD-sized forward cache, but the old 6s
    // cache / 2s readahead cap was shallower than one slow segment: the
    // demuxer stopped reading ahead, playback drained to the edge, stalled,
    // recovered on a shallow buffer and repeated. These are ceilings,
    // not targets, and the two live paths reach them differently:
    // known-live loadfile options set cache-secs=15 and
    // demuxer-readahead-secs=10 explicitly, while live only recognised
    // after FILE_LOADED goes through cacheSeconds()/readaheadSeconds()
    // below, which only ever lower the configured values
    // (min(configured, ceiling)). With the current configured defaults
    // (cache target at least 15s, demuxer readahead
    // MpvPlayerConfig.DEFAULT_DEMUXER_READAHEAD_SECONDS = 1s) that path
    // therefore lands at 15s cache but stays at 1s readahead; it does
    // not get 10s readahead. Cache-pause stays off for live load
    // options, so startup still never waits to fill the cache and the
    // player simply uses whatever depth the edge has supplied.
    static final int LIVE_CACHE_SECONDS_MAX = 15;
    static final int LIVE_READAHEAD_SECONDS_MAX = 10;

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
    /**
     * HLS by path extension, covering ".m3u" playlists (e.g. token live
     * endpoints serving playlist.m3u?id=...&tk=...). The old contains("m3u8")
     * check missed those entirely: no proxy, no HLS load options and no
     * live cache caps, so the demuxer chased the live edge with VOD cache
     * settings and died on network-timeout after the first frame.
     */
    static boolean isHlsPath(String uri) {
        if (uri == null) return false;
        String lower = uri.toLowerCase(java.util.Locale.US);
        int end = lower.length();
        int query = lower.indexOf('?');
        int fragment = lower.indexOf('#');
        if (query >= 0) end = Math.min(end, query);
        if (fragment >= 0) end = Math.min(end, fragment);
        String path = lower.substring(0, end);
        return path.endsWith(".m3u8") || path.endsWith(".m3u")
                || lower.contains("m3u8") || lower.contains("mpegurl");
    }

    /**
     * Whether the URL carries an auth/token query. Such live endpoints bind
     * playback to the signed playlist request (and often to the fetching
     * stack: custom DNS, trust-all TLS, proxy selector, full headers).
     * EXO plays them through OkHttp; letting ffmpeg fetch playlist refreshes
     * and segments directly loses that stack and stalls after frame one.
     * Auth-query live therefore stays on the OkHttp proxy pass-through
     * (segments are streamed, never cached: write-through is VOD-only),
     * while plain live keeps the direct-segment path.
     */
    static boolean hasAuthQuery(String uri) {
        if (uri == null) return false;
        int query = uri.indexOf('?');
        if (query < 0 || query + 1 >= uri.length()) return false;
        String lower = uri.substring(query + 1).toLowerCase(java.util.Locale.US);
        for (String part : lower.split("&")) {
            int eq = part.indexOf('=');
            String name = eq >= 0 ? part.substring(0, eq) : part;
            switch (name) {
                case "id", "tk", "token", "auth", "key", "sign", "signature",
                     "expires", "expire", "exp", "session", "sid", "wssecret",
                     "wstime", "auth_key", "access_token" -> {
                    if (eq >= 0 && eq + 1 < part.length()) return true;
                }
                default -> {
                }
            }
        }
        return false;
    }

    /**
     * Opaque redirect endpoint that may serve an HLS playlist without any
     * HLS marker in the URL, e.g. http://host:88/live.php?id=CCTV1 (302 to
     * a signed .m3u8, UA-gated). isHlsPath misses it, so the demuxer fetched
     * it directly with VOD cache settings: first frame, then the live edge
     * stalls into network-timeout, and redirect/segment fetches lose the
     * OkHttp stack (full headers incl. the source UA) that EXO uses.
     * Script/no-extension paths with a query are playlist candidates; the
     * proxy sniffs the final body and streams non-playlists through, so a
     * php endpoint redirecting to a progressive file still plays.
     */
    static boolean isOpaquePlaylistEndpoint(String uri) {
        if (uri == null || isHlsPath(uri)) return false;
        String lower = uri.toLowerCase(java.util.Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
        int query = lower.indexOf('?');
        if (query < 0 || query + 1 >= lower.length()) return false;
        String path = lower.substring(0, query);
        int slash = path.lastIndexOf('/');
        String last = slash >= 0 ? path.substring(slash + 1) : path;
        if (last.isEmpty()) return false;
        int dot = last.lastIndexOf('.');
        if (dot < 0) return true;
        return switch (last.substring(dot + 1)) {
            case "php", "asp", "aspx", "jsp", "cgi", "py", "do", "action" -> true;
            default -> false;
        };
    }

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
