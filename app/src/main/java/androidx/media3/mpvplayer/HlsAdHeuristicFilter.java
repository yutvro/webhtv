package androidx.media3.mpvplayer;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Second, conservative ad-segment filter applied after the vendored media3
 * detector ({@code HlsAdsParser}). It only removes a block of segments when
 * several independent signals agree (discontinuity-bounded, short, foreign
 * host/path, ad/gambling naming, anomalous segment durations). A single
 * signal never removes anything: missing an ad is preferred over deleting
 * programme content. Pure logic, no Android dependencies.
 */
public final class HlsAdHeuristicFilter {

    private static final int REMOVE_SCORE = 4;
    private static final double MAX_BLOCK_SECONDS = 120.0;
    private static final double SHORT_BLOCK_SECONDS = 75.0;
    private static final double MAX_REMOVED_FRACTION = 0.20;
    private static final double MIN_KEPT_SECONDS = 120.0;
    private static final int MIN_KEPT_SEGMENTS = 10;
    private static final double MIN_MAJORITY_SHARE = 0.55;
    private static final int MAX_SPLICES = 64;

    private static final Pattern AD_TOKEN = Pattern.compile(
            "(^|[/_\\-.=&?])(ads?|gg|guanggao|advert|commercial|preroll|midroll|postroll)(\\d*)([/_\\-.=&?]|$)");
    private static final Pattern HOST_AD_TOKEN = Pattern.compile(
            "(^|[.\\-])(ads?|gg|casino|gambling|bet)([.\\-]|$)");
    private static final String[] GAMBLING_WORDS = {
            "澳门", "新葡京", "葡京", "赌场", "赌博", "博彩", "棋牌", "威尼斯人",
            "金沙娱乐", "永利皇宫", "开元棋牌", "乐鱼体育", "九游会", "casino",
            "gambling", "bet365", "aomen", "macau"
    };

    private HlsAdHeuristicFilter() {
    }

    /** Returns the playlist with heuristic ad blocks removed, or {@code text} unchanged. */
    public static String filter(String text, String playlistUrl) {
        if (text == null) return null;
        Playlist playlist = Playlist.parse(text);
        if (playlist == null) return text;
        List<Segment> segments = playlist.segments;
        if (segments.size() < MIN_KEPT_SEGMENTS + 1) return text;

        String playlistHost = hostOf(playlistUrl);
        for (Segment segment : segments) segment.resolve(playlistHost);

        String majorityHost = majority(segments, true);
        String majorityDir = majority(segments, false);
        double hostShare = share(segments, majorityHost, true);
        double dirShare = share(segments, majorityDir, false);
        double medianDuration = medianDuration(segments);
        double totalSeconds = 0;
        for (Segment segment : segments) totalSeconds += segment.duration;

        Set<Integer> removed = new HashSet<>();
        double removedSeconds = 0;
        for (Block block : blocks(segments)) {
            if (block.seconds > MAX_BLOCK_SECONDS) continue;
            if (block.hasKeyOrMap) continue;
            int score = 0;
            if (block.discontinuityBounded) score += 1;
            if (block.seconds <= SHORT_BLOCK_SECONDS) score += 1;
            boolean foreignHost = majorityHost != null && hostShare >= MIN_MAJORITY_SHARE
                    && block.host != null && !block.host.equals(majorityHost);
            if (foreignHost) score += 2;
            boolean foreignPath = !foreignHost && majorityDir != null
                    && dirShare >= MIN_MAJORITY_SHARE && block.dir != null
                    && !block.dir.equals(majorityDir);
            if (foreignPath) score += 1;
            if (block.adNaming || block.gamblingNaming) score += 2;
            double avg = block.seconds / Math.max(1, block.end - block.start);
            if (medianDuration > 0 && (avg < medianDuration * 0.6 || avg > medianDuration * 1.7)) {
                score += 1;
            }
            if (score < REMOVE_SCORE) continue;
            // A block that is most of the playlist is the programme, whatever it looks like.
            if (removedSeconds + block.seconds > totalSeconds * MAX_REMOVED_FRACTION) continue;
            for (int i = block.start; i < block.end; i++) removed.add(i);
            removedSeconds += block.seconds;
        }
        if (removed.isEmpty()) return text;
        if (segments.size() - removed.size() < MIN_KEPT_SEGMENTS) return text;
        if (totalSeconds - removedSeconds < MIN_KEPT_SECONDS) return text;
        return playlist.render(removed);
    }

    /**
     * Positions in the filtered timeline where removed blocks used to sit
     * (the splice points). Empty when the filtered playlist is not an exact
     * subsequence of the original or segment identities repeat ambiguously.
     */
    public static List<Long> splicePointsMs(String original, String filtered) {
        if (original == null || filtered == null || original.equals(filtered)) return List.of();
        Playlist source = Playlist.parse(original);
        Playlist kept = Playlist.parse(filtered);
        if (source == null || kept == null || kept.segments.isEmpty()
                || kept.segments.size() >= source.segments.size()) return List.of();
        Set<String> identities = new HashSet<>();
        for (Segment segment : source.segments) {
            if (!identities.add(segment.identity())) return List.of();
        }
        List<Long> splices = new ArrayList<>();
        int cursor = 0;
        double keptSeconds = 0;
        for (Segment segment : kept.segments) {
            boolean gap = false;
            while (cursor < source.segments.size()
                    && !source.segments.get(cursor).identity().equals(segment.identity())) {
                cursor++;
                gap = true;
            }
            if (cursor >= source.segments.size()) return List.of();
            if (gap) splices.add(Math.round(keptSeconds * 1000.0));
            cursor++;
            keptSeconds += segment.duration;
        }
        if (cursor < source.segments.size()) {
            splices.add(Math.round(keptSeconds * 1000.0));
        }
        List<Long> result = new ArrayList<>();
        for (Long splice : splices) {
            if (result.isEmpty() || !result.get(result.size() - 1).equals(splice)) result.add(splice);
        }
        return result.size() > MAX_SPLICES ? List.of() : List.copyOf(result);
    }

    private static List<Block> blocks(List<Segment> segments) {
        List<Block> blocks = new ArrayList<>();
        int start = 0;
        for (int i = 1; i <= segments.size(); i++) {
            boolean boundary = i == segments.size()
                    || segments.get(i).discontinuityBefore
                    || !sameHost(segments.get(i - 1), segments.get(i));
            if (!boundary) continue;
            blocks.add(new Block(segments, start, i));
            start = i;
        }
        return blocks;
    }

    private static boolean sameHost(Segment a, Segment b) {
        return a.host == null ? b.host == null : a.host.equals(b.host);
    }

    private static String majority(List<Segment> segments, boolean host) {
        Map<String, Integer> counts = new HashMap<>();
        String best = null;
        int bestCount = 0;
        for (Segment segment : segments) {
            String value = host ? segment.host : segment.dir;
            if (value == null) continue;
            int count = counts.merge(value, 1, Integer::sum);
            if (count > bestCount) {
                bestCount = count;
                best = value;
            }
        }
        return best;
    }

    private static double share(List<Segment> segments, String value, boolean host) {
        if (value == null || segments.isEmpty()) return 0;
        int count = 0;
        for (Segment segment : segments) {
            if (value.equals(host ? segment.host : segment.dir)) count++;
        }
        return (double) count / segments.size();
    }

    private static double medianDuration(List<Segment> segments) {
        List<Double> durations = new ArrayList<>();
        for (Segment segment : segments) durations.add(segment.duration);
        durations.sort(Double::compareTo);
        return durations.isEmpty() ? 0 : durations.get(durations.size() / 2);
    }

    private static String hostOf(String url) {
        if (url == null) return null;
        try {
            String host = new URI(url.trim()).getHost();
            return host == null ? null : host.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    private static String decode(String value) {
        if (value == null || !value.contains("%")) return value == null ? "" : value;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            byte[] encoded = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            bytes.write(encoded, 0, encoded.length);
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    private static final class Block {
        final int start;
        final int end;
        final double seconds;
        final String host;
        final String dir;
        final boolean discontinuityBounded;
        final boolean hasKeyOrMap;
        final boolean adNaming;
        final boolean gamblingNaming;

        Block(List<Segment> segments, int start, int end) {
            this.start = start;
            this.end = end;
            double total = 0;
            boolean keyOrMap = false;
            boolean ad = false;
            boolean gambling = false;
            String blockDir = segments.get(start).dir;
            boolean uniformDir = true;
            for (int i = start; i < end; i++) {
                Segment segment = segments.get(i);
                total += segment.duration;
                keyOrMap |= segment.hasKeyOrMap;
                ad |= segment.adNaming;
                gambling |= segment.gamblingNaming;
                if (blockDir == null ? segment.dir != null : !blockDir.equals(segment.dir)) {
                    uniformDir = false;
                }
            }
            seconds = total;
            host = segments.get(start).host;
            dir = uniformDir ? blockDir : null;
            hasKeyOrMap = keyOrMap;
            adNaming = ad;
            gamblingNaming = gambling;
            boolean before = start == 0 || segments.get(start).discontinuityBefore;
            boolean after = end == segments.size() || segments.get(end).discontinuityBefore;
            discontinuityBounded = before && after;
        }
    }

    private static final class Segment {
        final String uri;
        final double duration;
        final List<String> tags;
        final boolean discontinuityBefore;
        final boolean hasKeyOrMap;
        String host;
        String dir;
        boolean adNaming;
        boolean gamblingNaming;

        Segment(String uri, double duration, List<String> tags) {
            this.uri = uri;
            this.duration = duration;
            this.tags = tags;
            boolean discontinuity = false;
            boolean keyOrMap = false;
            for (String tag : tags) {
                if (tag.equals("#EXT-X-DISCONTINUITY")) discontinuity = true;
                if (tag.startsWith("#EXT-X-KEY") || tag.startsWith("#EXT-X-MAP")) keyOrMap = true;
            }
            discontinuityBefore = discontinuity;
            hasKeyOrMap = keyOrMap;
        }

        String identity() {
            StringBuilder identity = new StringBuilder(uri).append('|').append(duration);
            for (String tag : tags) {
                if (tag.startsWith("#EXT-X-BYTERANGE")) identity.append('|').append(tag);
            }
            return identity.toString();
        }

        void resolve(String playlistHost) {
            String decoded = decode(uri);
            String lower = decoded.toLowerCase(Locale.ROOT);
            host = hostOf(uri);
            if (host == null && !uri.contains("://")) host = playlistHost;
            String path = lower;
            int scheme = path.indexOf("://");
            if (scheme >= 0) {
                int slash = path.indexOf('/', scheme + 3);
                path = slash >= 0 ? path.substring(slash) : "/";
            }
            int query = path.indexOf('?');
            if (query >= 0) path = path.substring(0, query);
            int lastSlash = path.lastIndexOf('/');
            dir = lastSlash >= 0 ? path.substring(0, lastSlash + 1) : "";
            // Naming is judged on the path (and host), never the query string:
            // tracking parameters such as ?ad=1 must not flag programme segments.
            adNaming = AD_TOKEN.matcher(path).find()
                    || (host != null && HOST_AD_TOKEN.matcher(host).find());
            gamblingNaming = false;
            for (String word : GAMBLING_WORDS) {
                if (path.contains(word) || (host != null && host.contains(word))) {
                    gamblingNaming = true;
                    break;
                }
            }
        }
    }

    private static final class Playlist {
        final List<String> header;
        final List<Segment> segments;
        final List<String> footer;

        private Playlist(List<String> header, List<Segment> segments, List<String> footer) {
            this.header = header;
            this.segments = segments;
            this.footer = footer;
        }

        static Playlist parse(String text) {
            if (text == null) return null;
            String content = text.strip();
            if (content.startsWith("\uFEFF")) content = content.substring(1);
            if (!content.startsWith("#EXTM3U")) return null;
            if (!content.contains("#EXT-X-ENDLIST")) return null;
            List<String> header = new ArrayList<>();
            List<Segment> segments = new ArrayList<>();
            List<String> pendingTags = new ArrayList<>();
            double duration = -1;
            boolean ended = false;
            for (String raw : content.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("#EXT-X-STREAM-INF") || line.startsWith("#EXT-X-PART")
                        || line.startsWith("#EXT-X-SKIP") || line.equals("#EXT-X-I-FRAMES-ONLY")) {
                    return null;
                }
                if (line.equals("#EXT-X-ENDLIST")) {
                    ended = true;
                    pendingTags.add(line);
                } else if (line.startsWith("#EXTINF:")) {
                    if (ended || duration >= 0) return null;
                    int comma = line.indexOf(',');
                    try {
                        duration = Double.parseDouble(
                                line.substring(8, comma < 0 ? line.length() : comma).trim());
                    } catch (NumberFormatException e) {
                        return null;
                    }
                    if (!(duration > 0) || duration > 3600) return null;
                    pendingTags.add(line);
                } else if (line.startsWith("#")) {
                    pendingTags.add(line);
                } else {
                    if (ended || duration < 0) return null;
                    segments.add(new Segment(line, duration, List.copyOf(pendingTags)));
                    pendingTags.clear();
                    duration = -1;
                }
            }
            if (!ended || duration >= 0 || segments.isEmpty()) return null;
            // Tags before the first segment's EXTINF belong to the header, except a
            // leading discontinuity/key/map which stays with the first segment.
            Segment first = segments.get(0);
            List<String> firstTags = new ArrayList<>();
            for (String tag : first.tags) {
                if (tag.startsWith("#EXTINF:") || tag.equals("#EXT-X-DISCONTINUITY")
                        || tag.startsWith("#EXT-X-KEY") || tag.startsWith("#EXT-X-MAP")
                        || tag.startsWith("#EXT-X-BYTERANGE")) {
                    firstTags.add(tag);
                } else {
                    header.add(tag);
                }
            }
            segments.set(0, new Segment(first.uri, first.duration, firstTags));
            return new Playlist(header, segments, pendingTags);
        }

        String render(Set<Integer> removed) {
            StringBuilder out = new StringBuilder();
            for (String line : header) out.append(line).append('\n');
            for (int i = 0; i < segments.size(); i++) {
                if (removed.contains(i)) continue;
                Segment segment = segments.get(i);
                for (String tag : segment.tags) out.append(tag).append('\n');
                out.append(segment.uri).append('\n');
            }
            for (String line : footer) out.append(line).append('\n');
            return out.toString();
        }
    }
}
