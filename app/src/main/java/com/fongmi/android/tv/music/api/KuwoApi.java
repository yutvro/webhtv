package com.fongmi.android.tv.music.api;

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

import okhttp3.Request;
import okhttp3.Response;

/**
 * 酷我音乐公开元数据接口（形状参考 LX musicSdk 的 kw 层，防御解析）。
 * 播放地址由洛雪音源解析，这里只提供搜索 / 歌单 / 榜单 / 歌词。
 * 榜单 id 用 "bang:{id}" 前缀与歌单 id 区分，playlistTracks 据此分流。
 */
public final class KuwoApi implements MusicApi {

    private static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";
    /** 酷我固定榜单（bang id -> 榜名），歌曲走 kbangserver 按 id 取。 */
    private static final String[][] BANGS = {
            {"93", "飙升榜"}, {"17", "新歌榜"}, {"16", "热歌榜"},
            {"158", "抖音热歌榜"}, {"64", "华语榜"}, {"104", "粤语榜"},
    };

    @Override
    public List<MusicTrack> search(String keyword) throws IOException {
        String url = "http://search.kuwo.cn/r.s?client=kt&all=" + encode(keyword)
                + "&pn=0&rn=50&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1"
                + "&newver=1&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1";
        JsonObject root = getJson(url);
        return tracks(array(root, "abslist"));
    }

    @Override
    public List<MusicPlaylist> playlists() throws IOException {
        String url = "http://wapi.kuwo.cn/api/pc/classify/playlist/getRcmPlayList"
                + "?loginUid=0&loginSid=0&appUid=76039576&pn=1&rn=36&order=hot";
        JsonObject root = getJson(url);
        JsonObject data = object(root, "data");
        List<MusicPlaylist> list = new ArrayList<>();
        for (JsonElement element : array(data, "data")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicPlaylist playlist = new MusicPlaylist();
            playlist.id = first(item, "id", "pid");
            playlist.name = string(item, "name");
            playlist.cover = first(item, "img", "pic");
            playlist.description = first(item, "info", "desc");
            playlist.trackCount = number(item, "total");
            if (playlist.trackCount == 0) playlist.trackCount = number(item, "songnum");
            if (!playlist.id.isEmpty() && !playlist.name.isEmpty()) list.add(playlist);
        }
        if (list.isEmpty()) throw new IOException("酷我歌单加载失败");
        return list;
    }

    @Override
    public List<MusicChart> charts() {
        List<MusicChart> list = new ArrayList<>();
        for (String[] bang : BANGS) {
            MusicChart chart = new MusicChart();
            chart.id = "bang:" + bang[0];
            chart.name = bang[1];
            list.add(chart);
        }
        return list;
    }

    @Override
    public List<MusicTrack> playlistTracks(String playlistId) throws IOException {
        String id = playlistId == null ? "" : playlistId.trim();
        String url;
        if (id.startsWith("bang:")) {
            url = "http://kbangserver.kuwo.cn/ksong.s?from=pc&fmt=json&pn=0&rn=100&type=bang&data=content&id="
                    + encode(id.substring(5)) + "&show_copyright_off=0&pcmp4=1&isbang=1";
        } else {
            url = "http://nplserver.kuwo.cn/pl.svc?op=getlistinfo&pid=" + encode(id)
                    + "&pn=0&rn=300&encode=utf8&keyset=pl2012&identity=kuwo&pcmp4=1&vipver=MUSIC_9.0.5.0_W1&newver=1";
        }
        JsonObject root = getJson(url);
        List<MusicTrack> tracks = tracks(array(root, "musiclist"));
        if (tracks.isEmpty()) throw new IOException("酷我歌单里没有可加载的歌曲");
        return tracks;
    }

    @Override
    public List<MusicLyric> lyrics(String songId) throws IOException {
        JsonObject root = getJson("http://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=" + encode(songId));
        JsonObject data = object(root, "data");
        List<MusicLyric> list = new ArrayList<>();
        for (JsonElement element : array(data, "lrclist")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            String text = string(item, "lineLyric").trim();
            if (text.isEmpty()) continue;
            list.add(new MusicLyric(secondsToMs(string(item, "time")), text));
        }
        list.sort(Comparator.comparingLong(item -> item.timeMs));
        if (list.isEmpty()) throw new IOException("酷我歌词加载失败");
        return list;
    }

    /** 搜索结果是大写字段（MUSICRID/NAME…），歌单 / 榜单是小写（id/name…），两种都认。 */
    private List<MusicTrack> tracks(JsonArray array) {
        List<MusicTrack> list = new ArrayList<>();
        for (JsonElement element : array) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicTrack track = new MusicTrack();
            track.source = "kw";
            String rid = first(item, "MUSICRID", "id", "musicrid");
            track.id = rid.startsWith("MUSIC_") ? rid.substring(6) : rid;
            track.name = first(item, "NAME", "name");
            track.singer = first(item, "ARTIST", "artist");
            track.album = first(item, "ALBUM", "album");
            track.albumId = first(item, "ALBUMID", "albumid", "albumId");
            track.durationMs = number(item, "DURATION") * 1000;
            if (track.durationMs == 0) track.durationMs = number(item, "duration") * 1000;
            String picShort = first(item, "web_albumpic_short", "albumpic_short");
            if (!picShort.isEmpty()) track.cover = "https://img1.kuwo.cn/star/albumcover/" + picShort;
            else {
                String pic = first(item, "pic", "web_albumpic", "albumpic");
                if (pic.startsWith("http")) track.cover = pic;
            }
            if (!track.id.isEmpty() && !track.name.isEmpty()) list.add(track);
        }
        return list;
    }

    private JsonObject getJson(String url) throws IOException {
        Request request = new Request.Builder().url(url).header("User-Agent", UA).build();
        try (Response response = OkHttp.client(20000).newCall(request).execute()) {
            String text = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) throw new IOException("酷我接口请求失败（" + response.code() + "）");
            try {
                JsonElement root = JsonParser.parseString(text);
                if (!root.isJsonObject()) throw new IOException("酷我接口数据无法解析");
                return root.getAsJsonObject();
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("酷我接口数据无法解析", e);
            }
        }
    }

    private static long secondsToMs(String seconds) {
        try {
            return Math.round(Double.parseDouble(seconds.trim()) * 1000);
        } catch (Exception e) {
            return 0;
        }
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
