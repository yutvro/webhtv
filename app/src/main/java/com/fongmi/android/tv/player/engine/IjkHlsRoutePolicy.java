package com.fongmi.android.tv.player.engine;

import java.util.Locale;

/**
 * Pure routing decision for IJK HLS playback.
 *
 * <p>Token live playlists are often served as {@code playlist.m3u?id=..&tk=..}
 * and many IPTV endpoints hide the playlist behind a redirecting script URL
 * such as {@code live.php?id=CCTV1}. Neither contains "m3u8", so the old
 * contains-check sent them straight to the native demuxer: playlist refresh
 * and segment fetches then bypassed the OkHttp proxy stack (full headers,
 * source UA, redirect handling, manifest sniffing) that EXO/MPV use on the
 * same source, which stalls or never starts on TV. Route those shapes
 * through the HLS proxy as well; the proxy sniffs the final body and streams
 * non-playlists through, so a script endpoint redirecting to a progressive
 * file still plays.
 */
final class IjkHlsRoutePolicy {

    private IjkHlsRoutePolicy() {
    }

    /** Whether this HTTP(S) URL should go through the HLS proxy. */
    static boolean shouldProxyHls(String uri) {
        if (uri == null) return false;
        String lower = uri.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        String path = pathOf(lower);
        if ("/mpv/index.m3u8".equals(path) || "/mpv/item".equals(path)) {
            return false;
        }
        return isHlsPath(lower, path) || isOpaquePlaylistEndpoint(lower);
    }

    /**
     * Whether the URL shape alone marks a live candidate, used for
     * live-only timeouts/watchdogs before any manifest has been
     * observed. Beyond HLS/realtime shapes this covers direct
     * live transports: the logged 4K channels that crashed / sat
     * audio-only were direct HTTP with no mime and no playlist
     * shape, so liveCandidate=false left them with no prepare
     * watchdog, no stall watchdog and no live buffer floor. A
     * .ts/.flv path, a /live/ path segment or a live.* host is
     * that shape; ordinary progressive files (.mp4/.mkv) are not
     * candidates. This never routes through the HLS proxy.
     */
    static boolean isLiveCandidate(String uri) {
        if (uri == null) return false;
        String lower = uri.toLowerCase(Locale.US);
        if (shouldProxyHls(uri)
                || lower.startsWith("rtsp://") || lower.startsWith("rtsps://")
                || lower.startsWith("rtmp://") || lower.startsWith("rtmps://")
                || lower.startsWith("rtp://") || lower.startsWith("udp://")) {
            return true;
        }
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        String path = pathOf(lower);
        if (path.endsWith(".ts") || path.endsWith(".m2ts")
                || path.endsWith(".flv")) {
            return true;
        }
        if (path.contains("/live/") || path.endsWith("/live")) {
            return true;
        }
        String host = hostOf(lower);
        return host.startsWith("live.") || host.contains(".live.");
    }

    private static String hostOf(String lower) {
        int scheme = lower.indexOf("://");
        if (scheme < 0) return "";
        int start = scheme + 3;
        int end = lower.length();
        for (int i = start; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c == '/' || c == ':' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        String host = lower.substring(start, end);
        int at = host.lastIndexOf('@');
        return at >= 0 ? host.substring(at + 1) : host;
    }

    /** HTTP(S) live candidate, where FFmpeg http options apply. */
    static boolean isHttpLiveCandidate(String uri) {
        return shouldProxyHls(uri);
    }

    private static boolean isHlsPath(String lower, String path) {
        return path.endsWith(".m3u8") || path.endsWith(".m3u")
                || lower.contains("m3u8") || lower.contains("mpegurl");
    }

    /**
     * Script/no-extension path with a query: a playlist candidate whose real
     * playlist only appears after a redirect. Known progressive extensions
     * (.mp4, .mkv, .ts, ...) never match because only script extensions or
     * no extension qualify.
     */
    private static boolean isOpaquePlaylistEndpoint(String lower) {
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

    private static String pathOf(String lower) {
        int end = lower.length();
        int query = lower.indexOf('?');
        int fragment = lower.indexOf('#');
        if (query >= 0) end = Math.min(end, query);
        if (fragment >= 0) end = Math.min(end, fragment);
        String withoutQuery = lower.substring(0, end);
        int scheme = withoutQuery.indexOf("://");
        int slash = scheme >= 0
                ? withoutQuery.indexOf('/', scheme + 3) : -1;
        return slash >= 0 ? withoutQuery.substring(slash) : "/";
    }
}
