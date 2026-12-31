package com.fongmi.android.tv.player.engine;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class IjkHlsRoutePolicyTest {

    @Test
    public void tokenM3uAndM3u8PlaylistsUseProxy() {
        assertTrue(IjkHlsRoutePolicy.shouldProxyHls(
                "http://host:88/playlist.m3u?id=CCTV1&tk=abc"));
        assertTrue(IjkHlsRoutePolicy.shouldProxyHls(
                "https://host/live/index.m3u8?token=abc"));
        assertTrue(IjkHlsRoutePolicy.shouldProxyHls(
                "http://host/live.m3u"));
    }

    @Test
    public void opaqueRedirectEndpointsUseProxy() {
        assertTrue(IjkHlsRoutePolicy.shouldProxyHls(
                "http://host:88/live.php?id=CCTV1"));
        assertTrue(IjkHlsRoutePolicy.shouldProxyHls(
                "https://host/play?id=42"));
    }

    @Test
    public void progressiveAndLocalUrlsStayDirect() {
        assertFalse(IjkHlsRoutePolicy.shouldProxyHls(
                "https://host/movie.mp4?token=abc"));
        assertFalse(IjkHlsRoutePolicy.shouldProxyHls(
                "https://host/movie.mkv"));
        assertFalse(IjkHlsRoutePolicy.shouldProxyHls(
                "https://host/live.ts?id=1"));
        assertFalse(IjkHlsRoutePolicy.shouldProxyHls(
                "file:///storage/movie.m3u8"));
        assertFalse(IjkHlsRoutePolicy.shouldProxyHls(null));
        assertFalse(IjkHlsRoutePolicy.shouldProxyHls(
                "http://127.0.0.1:9978/mpv/index.m3u8?s=1"));
    }

    @Test
    public void liveCandidateCoversRealtimeSchemesOnly() {
        assertTrue(IjkHlsRoutePolicy.isLiveCandidate(
                "rtsp://host/live"));
        assertTrue(IjkHlsRoutePolicy.isLiveCandidate(
                "http://host/live.php?id=CCTV1"));
        assertFalse(IjkHlsRoutePolicy.isLiveCandidate(
                "https://host/movie.mp4"));
        assertFalse(IjkHlsRoutePolicy.isHttpLiveCandidate(
                "rtsp://host/live"));
    }

    @Test
    public void directLiveTransportsAreCandidatesButNotProxied() {
        assertTrue(IjkHlsRoutePolicy.isLiveCandidate(
                "http://192.168.1.2:8080/channel.ts"));
        assertTrue(IjkHlsRoutePolicy.isLiveCandidate(
                "https://host/live/channel1"));
        assertTrue(IjkHlsRoutePolicy.isLiveCandidate(
                "https://live.example.com/channel1.flv"));
        assertFalse(IjkHlsRoutePolicy.shouldProxyHls(
                "http://192.168.1.2:8080/channel.ts"));
        assertFalse(IjkHlsRoutePolicy.isLiveCandidate(
                "https://host/movie.mp4"));
        assertFalse(IjkHlsRoutePolicy.isLiveCandidate(
                "file:///storage/live/movie.ts"));
    }
}
