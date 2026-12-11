package com.fongmi.android.tv.music.api;

import android.text.TextUtils;
import android.util.Base64;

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
 * QQ音乐公开元数据接口（形状参考 LX musicSdk 的 tx 层，防御解析）。
 * 播放地址由洛雪音源解析，这里只提供搜索 / 歌单 / 榜单 / 歌词。
 * track.id 填歌曲 mid；榜单 id 用 "top:{id}"、歌单 id 用 "diss:{id}" 前缀区分。
 */
public final class QQApi implements MusicApi {

    private static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";
    private static final String REFERER = "https://y.qq.com/";

    @Override
    public List<MusicTrack> search(String keyword) throws IOException {
        String url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?ct=24&qqmusic_ver=1298&new_json=1"
                + "&remoteplace=txt.yqq.song&t=0&aggr=1&cr=1&catZhida=1&lossless=0&flag_qc=0&p=1&n=50&w=" + encode(keyword)
                + "&g_tk=5381&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8&notice=0"
                + "&platform=yqq.json&needNewCode=0";
        JsonObject root = getJson(url, REFERER);
        JsonObject song = object(object(root, "data"), "song");
        return tracks(array(song, "list"));
    }

    @Override
    public List<MusicPlaylist> playlists() throws IOException {
        String url = "https://c.y.qq.com/splcloud/fcgi-bin/fcg_get_diss_by_tag.fcg?picmid=1&rnd=0.5&g_tk=5381"
                + "&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json"
                + "&needNewCode=0&categoryId=10000000&sortId=5&sin=0&ein=35";
        JsonObject root = getJson(url, REFERER);
        List<MusicPlaylist> list = new ArrayList<>();
        for (JsonElement element : array(object(root, "data"), "list")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            String id = first(item, "dissid", "id");
            MusicPlaylist playlist = new MusicPlaylist();
            playlist.id = id.isEmpty() ? "" : "diss:" + id;
            playlist.name = first(item, "dissname", "name", "title");
            playlist.cover = first(item, "imgurl", "pic", "cover");
            playlist.description = first(item, "introduction", "desc");
            playlist.trackCount = number(item, "song_count");
            if (playlist.trackCount == 0) playlist.trackCount = number(item, "songnum");
            if (!playlist.id.isEmpty() && !playlist.name.isEmpty()) list.add(playlist);
        }
        if (list.isEmpty()) throw new IOException("QQ音乐歌单加载失败");
        return list;
    }

    @Override
    public List<MusicChart> charts() throws IOException {
        String url = "https://c.y.qq.com/v8/fcg-bin/fcg_myqq_toplist.fcg?g_tk=5381&uin=0&format=json"
                + "&inCharset=utf-8&outCharset=utf-8&notice=0&platform=h5&needNewCode=1";
        JsonObject root = getJson(url, REFERER);
        List<MusicChart> list = new ArrayList<>();
        for (JsonElement element : array(object(root, "data"), "topList")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            String id = string(item, "id");
            MusicChart chart = new MusicChart();
            chart.id = id.isEmpty() ? "" : "top:" + id;
            chart.name = first(item, "topTitle", "name", "title");
            chart.cover = first(item, "picUrl", "pic", "cover");
            chart.description = first(item, "intro", "desc");
            if (!chart.id.isEmpty() && !chart.name.isEmpty()) list.add(chart);
        }
        if (list.isEmpty()) throw new IOException("QQ音乐榜单加载失败");
        return list;
    }

    @Override
    public List<MusicArtist> artists() throws IOException {
        String url = "https://c.y.qq.com/v8/fcg-bin/v8.fcg?channel=singer&page=list&key=all_all_all"
                + "&pagesize=60&pagenum=1&g_tk=5381&loginUin=0&hostUin=0&format=json&inCharset=utf8"
                + "&outCharset=utf-8&notice=0&platform=yqq.json&needNewCode=0";
        JsonObject root = getJson(url, REFERER);
        List<MusicArtist> list = new ArrayList<>();
        for (JsonElement element : array(object(root, "data"), "list")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicArtist artist = new MusicArtist();
            artist.id = first(item, "Fsinger_mid", "singer_mid", "mid");
            artist.name = first(item, "Fsinger_name", "singer_name", "name");
            if (!artist.id.isEmpty()) {
                artist.cover = "https://y.gtimg.cn/music/photo_new/T001R300x300M000" + artist.id + ".jpg";
            }
            if (!artist.id.isEmpty() && !artist.name.isEmpty()) list.add(artist);
        }
        if (list.isEmpty()) throw new IOException("QQ音乐歌手加载失败");
        return list;
    }

    @Override
    public List<MusicTrack> artistTracks(String artistId) throws IOException {
        String url = "https://c.y.qq.com/v8/fcg-bin/fcg_v8_singer_track_cp.fcg?g_tk=5381&loginUin=0&hostUin=0"
                + "&format=json&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json&needNewCode=0"
                + "&singermid=" + encode(artistId) + "&order=listen&begin=0&num=50&songstatus=1";
        JsonObject root = getJson(url, REFERER);
        // 每项是 {musicData: {...}} 包裹，也可能直接是歌曲对象。
        List<JsonElement> unwrapped = new ArrayList<>();
        for (JsonElement element : array(object(root, "data"), "list")) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            JsonObject song = object(item, "musicData");
            unwrapped.add(song != null ? song : item);
        }
        List<MusicTrack> tracks = tracks(unwrapped);
        if (tracks.isEmpty()) throw new IOException("QQ音乐歌手歌曲加载失败");
        return tracks;
    }

    @Override
    public List<MusicAlbum> newAlbums() throws IOException {
        String url = "https://c.y.qq.com/v8/fcg-bin/album_library?g_tk=5381&loginUin=0&hostUin=0&format=json"
                + "&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json&needNewCode=0&cmd=firstpage"
                + "&page=0&pagesize=50&sort=1&language=-1&genre=0&year=1&pay=0&type=-1&company=-1";
        JsonObject root = getJson(url, REFERER);
        JsonObject data = object(root, "data");
        JsonArray array = array(data, "albumlist");
        if (array.isEmpty()) array = array(data, "list");
        List<MusicAlbum> list = new ArrayList<>();
        for (JsonElement element : array) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicAlbum album = new MusicAlbum();
            album.id = first(item, "album_mid", "albummid", "mid");
            album.name = first(item, "album_name", "albumname", "name");
            album.artist = first(item, "singer_name", "singername", "singer");
            album.trackCount = number(item, "song_count");
            if (album.trackCount == 0) album.trackCount = number(item, "songnum");
            album.cover = first(item, "album_pic", "pic", "cover");
            if (album.cover.isEmpty() && !album.id.isEmpty()) {
                album.cover = "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + album.id + ".jpg";
            }
            if (!album.id.isEmpty() && !album.name.isEmpty()) list.add(album);
        }
        if (list.isEmpty()) throw new IOException("QQ音乐新碟加载失败");
        return list;
    }

    @Override
    public List<MusicTrack> albumTracks(String albumId) throws IOException {
        String url = "https://c.y.qq.com/v8/fcg-bin/fcg_v8_album_info_cp.fcg?albummid=" + encode(albumId)
                + "&g_tk=5381&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8&notice=0"
                + "&platform=yqq.json&needNewCode=0";
        JsonObject root = getJson(url, REFERER);
        JsonObject data = object(root, "data");
        List<MusicTrack> tracks = tracks(array(data, "list"));
        String albumName = first(data, "name", "albumname");
        for (MusicTrack track : tracks) {
            if (track.album.isEmpty()) track.album = albumName;
            if (track.albumId.isEmpty()) track.albumId = albumId == null ? "" : albumId;
            if (track.cover.isEmpty() && !track.albumId.isEmpty()) {
                track.cover = "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + track.albumId + ".jpg";
            }
        }
        if (tracks.isEmpty()) throw new IOException("QQ音乐专辑里没有可加载的歌曲");
        return tracks;
    }

    @Override
    public List<MusicTrack> playlistTracks(String playlistId) throws IOException {
        String id = playlistId == null ? "" : playlistId.trim();
        List<MusicTrack> tracks;
        if (id.startsWith("top:")) {
            String url = "https://c.y.qq.com/v8/fcg-bin/fcg_v8_toplist_cp.fcg?g_tk=5381&uin=0&format=json"
                    + "&inCharset=utf-8&outCharset=utf-8&notice=0&platform=h5&needNewCode=1&tpl=3&page=detail"
                    + "&type=top&topid=" + encode(id.substring(4));
            JsonObject root = getJson(url, REFERER);
            JsonArray songlist = array(root, "songlist");
            if (songlist.isEmpty()) songlist = array(object(root, "data"), "songlist");
            // 榜单歌曲每项是 {data: {...}} 或 {song: {...}} 包裹，也可能直接是歌曲对象。
            List<JsonElement> unwrapped = new ArrayList<>();
            for (JsonElement element : songlist) {
                JsonObject item = asObject(element);
                if (item == null) continue;
                JsonObject song = object(item, "song");
                if (song == null) song = object(item, "data");
                unwrapped.add(song != null ? song : item);
            }
            tracks = tracks(unwrapped);
        } else {
            String dissId = id.startsWith("diss:") ? id.substring(5) : id;
            String url = "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg?type=1&json=1&utf8=1"
                    + "&onlysong=0&new_format=1&disstid=" + encode(dissId)
                    + "&g_tk=5381&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8&notice=0"
                    + "&platform=yqq.json&needNewCode=0";
            JsonObject root = getJson(url, "https://y.qq.com/portal/player.html");
            JsonArray cdlist = array(root, "cdlist");
            JsonObject cd = cdlist.isEmpty() ? null : asObject(cdlist.get(0));
            tracks = tracks(array(cd, "songlist"));
        }
        if (tracks.isEmpty()) throw new IOException("QQ音乐歌单里没有可加载的歌曲");
        return tracks;
    }

    @Override
    public List<MusicLyric> lyrics(String songId) throws IOException {
        String url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=" + encode(songId)
                + "&g_tk=5381&format=json&inCharset=utf8&outCharset=utf-8&platform=yqq";
        JsonObject root = getJson(url, REFERER);
        String lyric = string(root, "lyric");
        if (lyric.isEmpty()) throw new IOException("QQ音乐歌词加载失败");
        String text;
        try {
            text = new String(Base64.decode(lyric, Base64.DEFAULT), StandardCharsets.UTF_8);
        } catch (Exception e) {
            text = lyric;
        }
        List<MusicLyric> list = parseLrc(text);
        if (list.isEmpty()) throw new IOException("QQ音乐歌词加载失败");
        return list;
    }

    /** 新版字段 {mid,name,album:{mid,name}} 与旧版 {songmid,songname,albummid,albumname} 都认。 */
    private List<MusicTrack> tracks(Iterable<JsonElement> elements) {
        List<MusicTrack> list = new ArrayList<>();
        for (JsonElement element : elements) {
            JsonObject item = asObject(element);
            if (item == null) continue;
            MusicTrack track = new MusicTrack();
            track.source = "tx";
            track.id = first(item, "mid", "songmid");
            track.name = first(item, "name", "songname", "title");
            track.singer = joinSingers(array(item, "singer"));
            JsonObject album = object(item, "album");
            track.album = album != null ? string(album, "name") : first(item, "albumname", "albumName");
            track.albumId = album != null ? string(album, "mid") : first(item, "albummid", "albumMid");
            track.durationMs = number(item, "interval") * 1000;
            if (!track.albumId.isEmpty()) {
                track.cover = "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + track.albumId + ".jpg";
            }
            if (!track.id.isEmpty() && !track.name.isEmpty()) list.add(track);
        }
        return list;
    }

    private static String joinSingers(JsonArray singers) {
        List<String> names = new ArrayList<>();
        for (JsonElement element : singers) {
            JsonObject singer = asObject(element);
            String name = singer == null ? value(element) : string(singer, "name");
            if (!TextUtils.isEmpty(name)) names.add(name);
        }
        return String.join(" / ", names);
    }

    private JsonObject getJson(String url, String referer) throws IOException {
        Request.Builder builder = new Request.Builder().url(url).header("User-Agent", UA);
        if (!TextUtils.isEmpty(referer)) builder.header("Referer", referer);
        try (Response response = OkHttp.client(20000).newCall(builder.build()).execute()) {
            String text = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) throw new IOException("QQ音乐接口请求失败（" + response.code() + "）");
            try {
                JsonElement root = JsonParser.parseString(unwrapJsonp(text));
                if (!root.isJsonObject()) throw new IOException("QQ音乐接口数据无法解析");
                return root.getAsJsonObject();
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("QQ音乐接口数据无法解析", e);
            }
        }
    }

    /** 个别端点可能返回 JSONP 包裹（callback({...})），剥掉外层再解析。 */
    private static String unwrapJsonp(String text) {
        String trimmed = text == null ? "" : text.trim();
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start > 0 && end > start) return trimmed.substring(start, end + 1);
        return trimmed;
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
