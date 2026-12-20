package androidx.media3.mpvplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class HlsAdHeuristicFilterTest {

    private static String playlist(String... blocks) {
        StringBuilder out = new StringBuilder(
                "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n");
        for (String block : blocks) out.append(block);
        out.append("#EXT-X-ENDLIST\n");
        return out.toString();
    }

    private static String segments(String uriPrefix, int start, int count, double duration) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) {
            out.append("#EXTINF:").append(duration).append(",\n")
                    .append(uriPrefix).append(start + i).append(".ts\n");
        }
        return out.toString();
    }

    private static String programme(int start, int count) {
        return segments("https://cdn.example.com/movie/seg", start, count, 4.0);
    }

    @Test
    public void sameHostContinuousProgrammeIsKept() {
        String text = playlist(programme(0, 60));
        assertSame(text, HlsAdHeuristicFilter.filter(text, "https://cdn.example.com/movie/index.m3u8"));
    }

    @Test
    public void foreignShortDiscontinuityBlockIsRemoved() {
        String ad = "#EXT-X-DISCONTINUITY\n"
                + segments("https://other.example.net/x/part", 0, 4, 3.333);
        String text = playlist(programme(0, 40), ad,
                "#EXT-X-DISCONTINUITY\n" + programme(40, 40));
        String filtered = HlsAdHeuristicFilter.filter(text, "https://cdn.example.com/movie/index.m3u8");
        assertFalse(filtered.contains("other.example.net"));
        assertTrue(filtered.contains("seg39.ts"));
        assertTrue(filtered.contains("seg40.ts"));
        // 40 programme segments * 4s: splice at 160s in the filtered timeline.
        assertEquals(List.of(160_000L), HlsAdHeuristicFilter.splicePointsMs(text, filtered));
    }

    @Test
    public void gamblingNamedForeignBlockIsRemoved() {
        String ad = "#EXT-X-DISCONTINUITY\n"
                + segments("https://promo.example.org/澳门新葡京/ad", 0, 3, 5.0);
        String text = playlist(ad, "#EXT-X-DISCONTINUITY\n" + programme(0, 80));
        String filtered = HlsAdHeuristicFilter.filter(text, "https://cdn.example.com/movie/index.m3u8");
        assertFalse(filtered.contains("promo.example.org"));
        assertEquals(List.of(0L), HlsAdHeuristicFilter.splicePointsMs(text, filtered));
    }

    @Test
    public void singleSignalNeverRemoves() {
        // Ad naming only: same host, same directory family, no discontinuity, long block.
        String named = segments("https://cdn.example.com/movie/ad", 0, 30, 4.0);
        String text = playlist(programme(0, 40), named, programme(40, 40));
        assertSame(text, HlsAdHeuristicFilter.filter(text, "https://cdn.example.com/movie/index.m3u8"));

        // Foreign host only: long block without discontinuity (CDN mirror).
        String mirror = segments("https://mirror.example.net/movie/seg", 0, 40, 4.0);
        String mirrored = playlist(programme(0, 40), mirror, programme(40, 40));
        assertSame(mirrored, HlsAdHeuristicFilter.filter(mirrored, "https://cdn.example.com/movie/index.m3u8"));

        // Discontinuity + short only: a programme bumper on the same host/path.
        String bumper = "#EXT-X-DISCONTINUITY\n" + programme(100, 3);
        String bumped = playlist(programme(0, 40), bumper,
                "#EXT-X-DISCONTINUITY\n" + programme(40, 40));
        assertSame(bumped, HlsAdHeuristicFilter.filter(bumped, "https://cdn.example.com/movie/index.m3u8"));
    }

    @Test
    public void longForeignBlockIsProgrammeNotAd() {
        String foreign = "#EXT-X-DISCONTINUITY\n"
                + segments("https://other.example.net/ads/ad", 0, 40, 4.0);
        String text = playlist(programme(0, 40), foreign,
                "#EXT-X-DISCONTINUITY\n" + programme(40, 40));
        assertSame(text, HlsAdHeuristicFilter.filter(text, "https://cdn.example.com/movie/index.m3u8"));
    }

    @Test
    public void sameHostAdDirectoryBlockIsRemoved() {
        String ad = "#EXT-X-DISCONTINUITY\n"
                + segments("https://cdn.example.com/ads/gg", 0, 4, 3.0);
        String text = playlist(programme(0, 40), ad,
                "#EXT-X-DISCONTINUITY\n" + programme(40, 40));
        String filtered = HlsAdHeuristicFilter.filter(text, "https://cdn.example.com/movie/index.m3u8");
        assertFalse(filtered.contains("/ads/"));
        assertEquals(List.of(160_000L), HlsAdHeuristicFilter.splicePointsMs(text, filtered));
    }

    @Test
    public void liveMasterAndShortPlaylistsAreUntouched() {
        String live = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n"
                + segments("https://other.example.net/ads/ad", 0, 4, 3.0);
        assertSame(live, HlsAdHeuristicFilter.filter(live, "https://cdn.example.com/live.m3u8"));
        String master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nlow.m3u8\n";
        assertSame(master, HlsAdHeuristicFilter.filter(master, "https://cdn.example.com/master.m3u8"));
    }

    @Test
    public void splicePointsRejectAmbiguousOrForeignFiltered() {
        String text = playlist(programme(0, 40));
        assertTrue(HlsAdHeuristicFilter.splicePointsMs(text, text).isEmpty());
        String foreign = playlist(segments("https://x.example.com/seg", 0, 10, 4.0));
        assertTrue(HlsAdHeuristicFilter.splicePointsMs(text, foreign).isEmpty());
    }
}
