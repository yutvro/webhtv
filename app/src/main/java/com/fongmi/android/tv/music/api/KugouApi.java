package com.fongmi.android.tv.music.api;

import android.text.TextUtils;
import android.util.Base64;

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
 * 酷狗音乐公开元数据接口（形状参考 LX musicSdk 的 kg 层，防御解析）。
 * 播放地址由洛雪音源解析，这里只提供搜索 / 歌单 / 榜单 / 歌词。
 * 约定：track.id 与 track.hash 都填歌曲 hash，lyrics(songId) 收到的就是 hash；
 * 榜单 id 用 "rank:{id}"、歌单 id 用 "special:{id}" 前缀区分，playlistTracks 据此分流。
 */
public final class KugouApi implements MusicApi {

    private static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";

    @Override
    public List<MusicTrack> search(String keyword) throws IOException {
        String url = "http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword=" + encode(keyword)
                + "&page=1&pagesize=50&showtype=1";
        JsonObject root = getJson(url);
        return tracks(array(object(root, "data"), "info"));
    }

    @Override
    public List<MusicPlaylist> playlists() throws IOException {
        String url = "http://mobilecdn.kugou.com/api/v3/category/special?version=9108&plat=0&showtype=2"
                + "&parentid=0&apiver=6&area_code=1&withsong=0";
        JsonObject root = getJson(url);
        List<MusicPlaylist> list = new ArrayList<>();
        for (JsonElement element : array(object(root, "data"), "info")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            String id = first(item, "specialid", "id");
            MusicPlaylist playlist = new MusicPlaylist();
            playlist.id = id.isEmpty() ? "" : "special:" + id;
            playlist.name = first(item, "specialname", "name");
            playlist.cover = cover(first(item, "imgurl", "img", "pic"));
            playlist.description = first(item, "intro", "desc");
            playlist.trackCount = number(item, "songcount");
            if (playlist.trackCount == 0) playlist.trackCount = number(item, "count");
            if (!playlist.id.isEmpty() && !playlist.name.isEmpty()) list.add(playlist);
        }
        if (list.isEmpty()) throw new IOException("酷狗歌单加载失败");
        return list;
    }

    @Override
    public List<MusicChart> charts() throws IOException {
        String url = "http://mobilecdn.kugou.com/api/v3/rank/list?version=9108&plat=0&showtype=2"
                + "&parentid=0&apiver=6&area_code=1&withsong=0";
        JsonObject root = getJson(url);
        List<MusicChart> list = new ArrayList<>();
        for (JsonElement element : array(object(root, "data"), "info")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            String id = first(item, "rankid", "id");
            MusicChart chart = new MusicChart();
            chart.id = id.isEmpty() ? "" : "rank:" + id;
            chart.name = first(item, "rankname", "name");
            chart.cover = cover(first(item, "imgurl", "img", "pic"));
            chart.description = first(item, "intro", "desc");
            chart.trackCount = number(item, "songcount");
            if (!chart.id.isEmpty() && !chart.name.isEmpty()) list.add(chart);
        }
        if (list.isEmpty()) throw new IOException("酷狗榜单加载失败");
        return list;
    }

    @Override
    public List<MusicArtist> artists() throws IOException {
        // m.kugou.com 经典歌手列表（88 为华语男歌手分类），形状防御解析。
        JsonObject root = getJson("https://m.kugou.com/singer/list/88?json=true");
        JsonArray array = array(object(object(root, "singers"), "list"), "info");
        if (array.isEmpty()) array = array(object(root, "data"), "info");
        if (array.isEmpty()) array = array(root, "info");
        List<MusicArtist> list = new ArrayList<>();
        for (JsonElement element : array) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicArtist artist = new MusicArtist();
            artist.id = first(item, "singerid", "singerId", "id");
            artist.name = first(item, "singername", "singerName", "name");
            artist.cover = cover(first(item, "imgurl", "img", "pic"));
            if (!artist.id.isEmpty() && !artist.name.isEmpty()) list.add(artist);
        }
        if (list.isEmpty()) throw new IOException("酷狗歌手加载失败");
        return list;
    }

    @Override
    public List<MusicTrack> artistTracks(String artistId) throws IOException {
        JsonObject root = getJson("https://m.kugou.com/singer/info/" + encode(artistId) + "?json=true");
        JsonObject info = object(root, "info");
        String singer = first(info, "singername", "singerName", "name");
        String singerCover = cover(first(info, "imgurl", "img", "pic"));
        JsonArray array = array(object(root, "songs"), "list");
        if (array.isEmpty()) array = array(object(root, "data"), "info");
        List<MusicTrack> list = new ArrayList<>();
        for (JsonElement element : array) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicTrack track = new MusicTrack();
            track.source = "kg";
            track.hash = first(item, "hash", "Hash", "filehash");
            track.id = track.hash;
            track.name = first(item, "songname", "name");
            track.singer = first(item, "singername", "author_name");
            if (track.name.isEmpty()) {
                // filename 形如「歌手 - 歌名」，拆出歌名；拆不出就整串当歌名。
                String filename = string(item, "filename");
                int split = filename.indexOf(" - ");
                if (split > 0) {
                    if (track.singer.isEmpty()) track.singer = filename.substring(0, split).trim();
                    track.name = filename.substring(split + 3).trim();
                } else {
                    track.name = filename;
                }
            }
            if (track.singer.isEmpty()) track.singer = singer;
            track.album = first(item, "album_name", "albumname", "album");
            track.albumId = first(item, "album_id", "albumid", "albumId");
            track.durationMs = number(item, "duration") * 1000;
            track.cover = cover(first(item, "imgurl", "album_img", "img", "pic"));
            if (track.cover.isEmpty()) track.cover = singerCover;
            if (!track.id.isEmpty() && !track.name.isEmpty()) list.add(track);
        }
        if (list.isEmpty()) throw new IOException("酷狗歌手歌曲加载失败");
        return list;
    }

    // 新碟：酷狗没有可靠的公开新碟端点，保留接口默认抛错（界面显示中文提示）。

    @Override
    public List<MusicTrack> playlistTracks(String playlistId) throws IOException {
        String id = playlistId == null ? "" : playlistId.trim();
        String url;
        if (id.startsWith("rank:")) {
            url = "http://mobilecdn.kugou.com/api/v3/rank/song?version=9108&ranktype=1&plat=0&pagesize=100"
                    + "&area_code=1&page=1&rankid=" + encode(id.substring(5)) + "&with_res_tag=0";
        } else {
            String specialId = id.startsWith("special:") ? id.substring(8) : id;
            url = "http://mobilecdn.kugou.com/api/v3/special/song?version=9108&plat=0&pagesize=100"
                    + "&area_code=1&page=1&specialid=" + encode(specialId);
        }
        JsonObject root = getJson(url);
        List<MusicTrack> tracks = tracks(array(object(root, "data"), "info"));
        if (tracks.isEmpty()) throw new IOException("酷狗歌单里没有可加载的歌曲");
        return tracks;
    }

    @Override
    public List<MusicLyric> lyrics(String songId) throws IOException {
        // songId 即歌曲 hash（见类注释）。先走 lyrics.kugou.com 按 hash 搜候选再下载 LRC，
        // 拿不到再退回 m.kugou.com 的 krc.php 纯文本接口。
        String hash = songId == null ? "" : songId.trim();
        IOException last = null;
        try {
            List<MusicLyric> list = lyricsByHash(hash);
            if (!list.isEmpty()) return list;
        } catch (IOException e) {
            last = e;
        }
        try {
            String text = getText("http://m.kugou.com/app/i/krc.php?cmd=100&keyword=&hash=" + encode(hash) + "&timelength=0");
            List<MusicLyric> list = parseLrc(text);
            if (!list.isEmpty()) return list;
        } catch (IOException e) {
            last = e;
        }
        throw last != null ? last : new IOException("酷狗歌词加载失败");
    }

    private List<MusicLyric> lyricsByHash(String hash) throws IOException {
        JsonObject root = getJson("http://lyrics.kugou.com/search?ver=1&man=yes&client=mobi&hash=" + encode(hash));
        JsonArray candidates = array(root, "candidates");
        if (candidates.isEmpty()) return new ArrayList<>();
        JsonObject candidate = asObject(candidates.get(0));
        if (candidate == null) return new ArrayList<>();
        String id = string(candidate, "id");
        String accessKey = string(candidate, "accesskey");
        if (id.isEmpty() || accessKey.isEmpty()) return new ArrayList<>();
        JsonObject download = getJson("http://lyrics.kugou.com/download?ver=1&client=pc&id=" + encode(id)
                + "&accesskey=" + encode(accessKey) + "&fmt=lrc&charset=utf8");
        String content = string(download, "content");
        if (content.isEmpty()) return new ArrayList<>();
        String text;
        try {
            text = new String(Base64.decode(content, Base64.DEFAULT), StandardCharsets.UTF_8);
        } catch (Exception e) {
            text = content;
        }
        return parseLrc(text);
    }

    private List<MusicTrack> tracks(JsonArray array) {
        List<MusicTrack> list = new ArrayList<>();
        for (JsonElement element : array) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicTrack track = new MusicTrack();
            track.source = "kg";
            track.hash = first(item, "hash", "Hash", "filehash");
            track.id = track.hash;
            track.name = first(item, "songname", "filename", "name");
            track.singer = first(item, "singername", "author_name", "singer");
            track.album = first(item, "album_name", "albumname", "album");
            track.albumId = first(item, "album_id", "albumid", "albumId");
            track.durationMs = number(item, "duration") * 1000;
            track.cover = cover(first(item, "imgurl", "album_img", "img", "pic"));
            if (!track.id.isEmpty() && !track.name.isEmpty()) list.add(track);
        }
        return list;
    }

    /** 酷狗封面 URL 里带 {size} 占位符，替换成具体尺寸。 */
    private static String cover(String url) {
        return url == null ? "" : url.replace("{size}", "400");
    }

    private JsonObject getJson(String url) throws IOException {
        String text = getText(url);
        try {
            JsonElement root = JsonParser.parseString(text);
            if (!root.isJsonObject()) throw new IOException("酷狗接口数据无法解析");
            return root.getAsJsonObject();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("酷狗接口数据无法解析", e);
        }
    }

    private String getText(String url) throws IOException {
        Request request = new Request.Builder().url(url).header("User-Agent", UA).build();
        try (Response response = OkHttp.client(20000).newCall(request).execute()) {
            String text = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) throw new IOException("酷狗接口请求失败（" + response.code() + "）");
            return text;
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
