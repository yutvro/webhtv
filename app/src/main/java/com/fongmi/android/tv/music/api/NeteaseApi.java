package com.fongmi.android.tv.music.api;

import android.text.TextUtils;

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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.FormBody;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 网易云公开 Web 接口客户端（从零实现，端点形状参考 LX 的 wy 元数据层）。
 * 只使用无需登录签名的旧版公开端点；接口若收紧，可能需要改用带签名的 weapi/eapi。
 */
public final class NeteaseApi implements MusicApi {

    private static final String BASE = "https://music.163.com";
    private static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";

    @Override
    public List<MusicTrack> search(String keyword) throws IOException {
        RequestBody body = new FormBody.Builder()
                .add("s", keyword)
                .add("type", "1")
                .add("offset", "0")
                .add("total", "true")
                .add("limit", "50")
                .build();
        JsonObject root = post("/api/search/get/web?csrf_token=", body);
        JsonObject result = object(root, "result");
        return tracks(array(result, "songs"));
    }

    @Override
    public List<MusicPlaylist> playlists() throws IOException {
        JsonObject root = get("/api/personalized/playlist?limit=36");
        List<MusicPlaylist> list = new ArrayList<>();
        for (JsonElement element : array(root, "result")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicPlaylist playlist = new MusicPlaylist();
            playlist.id = string(item, "id");
            playlist.name = string(item, "name");
            playlist.cover = first(item, "picUrl", "coverImgUrl");
            playlist.description = string(item, "copywriter");
            playlist.trackCount = number(item, "trackCount");
            if (!playlist.id.isEmpty()) list.add(playlist);
        }
        return list;
    }

    @Override
    public List<MusicChart> charts() throws IOException {
        JsonObject root = get("/api/toplist/detail");
        List<MusicChart> list = new ArrayList<>();
        for (JsonElement element : array(root, "list")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicChart chart = new MusicChart();
            chart.id = string(item, "id");
            chart.name = string(item, "name");
            chart.cover = first(item, "coverImgUrl", "picUrl");
            chart.description = string(item, "updateFrequency");
            chart.trackCount = number(item, "trackCount");
            if (!chart.id.isEmpty()) list.add(chart);
        }
        return list;
    }

    @Override
    public List<MusicTrack> playlistTracks(String playlistId) throws IOException {
        IOException last = null;
        for (String path : new String[]{"/api/playlist/detail?id=", "/api/v6/playlist/detail?id="}) {
            try {
                List<MusicTrack> tracks = fetchPlaylistTracks(path + encode(playlistId));
                if (!tracks.isEmpty()) return tracks;
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("歌单里没有可加载的歌曲");
    }

    private List<MusicTrack> fetchPlaylistTracks(String path) throws IOException {
        JsonObject root = get(path);
        JsonObject playlist = object(root, "result");
        if (playlist == null) playlist = object(root, "playlist");
        List<MusicTrack> tracks = tracks(array(playlist, "tracks"));
        if (tracks.size() >= 100) return tracks;
        Set<String> ids = new LinkedHashSet<>();
        for (MusicTrack track : tracks) ids.add(track.id);
        List<String> missing = new ArrayList<>();
        for (JsonElement element : array(playlist, "trackIds")) {
            JsonObject item = asObject(element);
            String id = item == null ? value(element) : string(item, "id");
            if (!id.isEmpty() && ids.add(id)) missing.add(id);
            if (missing.size() >= 300) break;
        }
        if (!missing.isEmpty()) tracks.addAll(songDetails(missing));
        return tracks;
    }

    @Override
    public List<MusicLyric> lyrics(String songId) throws IOException {
        JsonObject root = get("/api/song/lyric?id=" + encode(songId) + "&lv=-1&kv=-1&tv=-1");
        JsonObject lrc = object(root, "lrc");
        return parseLyrics(lrc == null ? "" : string(lrc, "lyric"));
    }

    private List<MusicLyric> parseLyrics(String text) {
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

    private List<MusicTrack> songDetails(List<String> ids) throws IOException {
        StringBuilder joined = new StringBuilder("[");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) joined.append(',');
            joined.append(ids.get(i));
        }
        joined.append(']');
        JsonObject root = get("/api/song/detail?ids=" + encode(joined.toString()));
        return tracks(array(root, "songs"));
    }

    private List<MusicTrack> tracks(JsonArray array) {
        List<MusicTrack> list = new ArrayList<>();
        if (array == null) return list;
        for (JsonElement element : array) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicTrack track = new MusicTrack();
            track.source = "wy";
            track.id = string(item, "id");
            track.name = string(item, "name");
            track.durationMs = number(item, "duration");
            if (track.durationMs == 0) track.durationMs = number(item, "dt");
            JsonArray artists = array(item, "artists");
            if (artists.isEmpty()) artists = array(item, "ar");
            track.singer = joinArtists(artists);
            JsonObject album = object(item, "album");
            if (album == null) album = object(item, "al");
            if (album != null) {
                track.album = string(album, "name");
                track.albumId = string(album, "id");
                track.cover = first(album, "picUrl", "blurPicUrl");
            }
            if (!track.id.isEmpty() && !track.name.isEmpty()) list.add(track);
        }
        return list;
    }

    private JsonObject get(String path) throws IOException {
        Request request = request(path).get().build();
        return execute(request);
    }

    private JsonObject post(String path, RequestBody body) throws IOException {
        Request request = request(path).post(body).build();
        return execute(request);
    }

    private Request.Builder request(String path) {
        return new Request.Builder()
                .url(BASE + path)
                .header("User-Agent", UA)
                .header("Referer", BASE + "/")
                .header("Cookie", "appver=8.10.05; os=android");
    }

    private JsonObject execute(Request request) throws IOException {
        try (Response response = OkHttp.client(20000).newCall(request).execute()) {
            String text = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) throw new IOException("网易云接口请求失败（" + response.code() + "）");
            try {
                JsonObject root = JsonParser.parseString(text).getAsJsonObject();
                int code = (int) number(root, "code");
                if (code != 0 && code != 200) throw new IOException("网易云接口返回异常（" + code + "）");
                return root;
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("网易云接口数据无法解析", e);
            }
        }
    }

    private static String joinArtists(JsonArray artists) {
        if (artists == null) return "";
        List<String> names = new ArrayList<>();
        for (JsonElement element : artists) {
            JsonObject artist = asObject(element);
            String name = artist == null ? value(element) : string(artist, "name");
            if (!TextUtils.isEmpty(name)) names.add(name);
        }
        return String.join(" / ", names);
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
            return element.toString();
        }
    }

    private static long number(JsonObject object, String key) {
        if (object == null) return 0;
        JsonElement element = object.get(key);
        try {
            return element == null || element.isJsonNull() ? 0 : element.getAsLong();
        } catch (Exception e) {
            try {
                return Long.parseLong(element.getAsString());
            } catch (Exception ignored) {
                return 0;
            }
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
