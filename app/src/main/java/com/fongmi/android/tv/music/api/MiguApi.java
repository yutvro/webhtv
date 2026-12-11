package com.fongmi.android.tv.music.api;

import android.text.TextUtils;

import com.fongmi.android.tv.music.bean.MusicAlbum;
import com.fongmi.android.tv.music.bean.MusicArtist;
import com.fongmi.android.tv.music.bean.MusicChart;
import com.fongmi.android.tv.music.bean.MusicLyric;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.github.catvod.net.OkHttp;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Request;
import okhttp3.Response;

/**
 * 咪咕音乐公开元数据接口（形状参考 LX musicSdk 的 mg 层，防御解析）。
 * 播放地址由洛雪音源解析，这里只提供搜索 / 歌词；歌单 / 榜单没有可靠公开端点，
 * 直接抛中文异常提示用搜索，不编造数据。
 * 约定：track.id 与 track.copyrightId 都填 copyrightId，lyrics(songId) 收到的就是 copyrightId。
 */
public final class MiguApi implements MusicApi {

    private static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";

    @Override
    public List<MusicTrack> search(String keyword) throws IOException {
        String url = "https://m.music.migu.cn/migu/remoting/scr_search_tag?rows=50&type=2&keyword="
                + encode(keyword) + "&pgc=1";
        JsonObject root = getJson(url, "https://m.music.migu.cn/");
        List<MusicTrack> list = new ArrayList<>();
        for (JsonElement element : array(root, "musics")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicTrack track = new MusicTrack();
            track.source = "mg";
            track.copyrightId = first(item, "copyrightId", "copyrightid");
            track.id = !track.copyrightId.isEmpty() ? track.copyrightId : string(item, "id");
            track.name = first(item, "songName", "name");
            track.singer = first(item, "singerName", "singer");
            track.album = first(item, "albumName", "album");
            track.albumId = first(item, "albumId", "albumid");
            track.durationMs = durationMs(item);
            String cover = first(item, "cover", "pic", "img");
            if (cover.startsWith("http")) track.cover = cover;
            if (!track.id.isEmpty() && !track.name.isEmpty()) list.add(track);
        }
        return list;
    }

    @Override
    public List<MusicPlaylist> playlists() throws IOException {
        throw new IOException("咪咕暂不支持歌单，请用搜索");
    }

    @Override
    public List<MusicChart> charts() throws IOException {
        throw new IOException("咪咕暂不支持榜单，请用搜索");
    }

    @Override
    public List<MusicArtist> artists() throws IOException {
        throw new IOException("咪咕暂不支持歌手，请用搜索");
    }

    @Override
    public List<MusicTrack> artistTracks(String artistId) throws IOException {
        throw new IOException("咪咕暂不支持歌手，请用搜索");
    }

    @Override
    public List<MusicAlbum> newAlbums() throws IOException {
        throw new IOException("咪咕暂不支持新碟，请用搜索");
    }

    @Override
    public List<MusicTrack> albumTracks(String albumId) throws IOException {
        throw new IOException("咪咕暂不支持新碟，请用搜索");
    }

    @Override
    public List<MusicTrack> playlistTracks(String playlistId) throws IOException {
        throw new IOException("咪咕暂不支持歌单，请用搜索");
    }

    @Override
    public List<MusicLyric> lyrics(String songId) throws IOException {
        // songId 即 copyrightId（见类注释）。
        String url = "https://music.migu.cn/v3/api/music/audioPlayer/getLyric?copyrightId=" + encode(songId);
        JsonObject root = getJson(url, "https://music.migu.cn/");
        String text = string(root, "lyric");
        if (text.isEmpty()) {
            JsonObject data = object(root, "data");
            text = string(data, "lyric");
        }
        List<MusicLyric> list = parseLrc(text);
        if (list.isEmpty()) throw new IOException("咪咕歌词加载失败");
        return list;
    }

    /** duration 可能是秒数，也可能是 "mm:ss" 字符串，两种都认。 */
    private static long durationMs(JsonObject item) {
        String raw = string(item, "duration").trim();
        if (raw.contains(":")) {
            String[] parts = raw.split(":");
            try {
                long seconds = 0;
                for (String part : parts) seconds = seconds * 60 + Long.parseLong(part.trim());
                return seconds * 1000;
            } catch (Exception e) {
                return 0;
            }
        }
        return number(item, "duration") * 1000;
    }

    private JsonObject getJson(String url, String referer) throws IOException {
        Request.Builder builder = new Request.Builder().url(url).header("User-Agent", UA);
        if (!TextUtils.isEmpty(referer)) builder.header("Referer", referer);
        try (Response response = OkHttp.client(20000).newCall(builder.build()).execute()) {
            String text = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) throw new IOException("咪咕接口请求失败（" + response.code() + "）");
            try {
                JsonElement root = JsonParser.parseString(text);
                if (!root.isJsonObject()) throw new IOException("咪咕接口数据无法解析");
                return root.getAsJsonObject();
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("咪咕接口数据无法解析", e);
            }
        }
    }

    private List<MusicLyric> parseLrc(String text) {
        List<MusicLyric> list = new ArrayList<>();
        if (TextUtils.isEmpty(text)) return list;
        Pattern pattern = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
        for (String line : text.split("\\r?\\n")) {
            Matcher matcher = pattern.matcher(line);
            List<Long> times = new ArrayList<>();
            int end = 0;
            while (matcher.find()) {
                long minutes = Long.parseLong(matcher.group(1));
                long seconds = Long.parseLong(matcher.group(2));
                String fraction = matcher.group(3);
                long millis = 0;
                if (fraction != null) millis = Long.parseLong((fraction + "000").substring(0, 3));
                times.add((minutes * 60 + seconds) * 1000 + millis);
                end = matcher.end();
            }
            String lyric = line.substring(end).trim();
            if (times.isEmpty() || lyric.isEmpty()) continue;
            for (long time : times) list.add(new MusicLyric(time, lyric));
        }
        list.sort(Comparator.comparingLong(item -> item.timeMs));
        return list;
    }

    private static JsonObject asObject(JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static JsonObject object(JsonObject parent, String key) {
        return parent == null ? null : asObject(parent.get(key));
    }

    /** 字段缺失 / 类型不符时返回空数组（不返回 null），调用方直接迭代不会 NPE。 */
    private static JsonArray array(JsonObject parent, String key) {
        if (parent == null) return new JsonArray();
        JsonElement element = parent.get(key);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : new JsonArray();
    }

    private static String first(JsonObject object, String... keys) {
        for (String key : keys) {
            String value = string(object, key);
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    private static String string(JsonObject object, String key) {
        return object == null ? "" : value(object.get(key));
    }

    private static String value(JsonElement element) {
        if (element == null || element.isJsonNull()) return "";
        try {
            return element.getAsString();
        } catch (Exception e) {
            return "";
        }
    }

    private static long number(JsonObject object, String key) {
        if (object == null) return 0;
        JsonElement element = object.get(key);
        try {
            return element == null || element.isJsonNull() ? 0 : element.getAsLong();
        } catch (Exception e) {
            try {
                return Math.round(Double.parseDouble(element.getAsString()));
            } catch (Exception ignored) {
                return 0;
            }
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}
