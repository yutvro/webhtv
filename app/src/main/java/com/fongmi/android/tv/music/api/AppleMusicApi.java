package com.fongmi.android.tv.music.api;

import android.text.TextUtils;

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
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Apple iTunes Search 公开接口（免费、无 key）：只取元数据，不提供播放/下载。
 * 聚合搜索的国外目录层：与国内源同名同歌手同时长匹配上的只挂 Apple 徽标，
 * 未匹配的只作补搜目标（补搜到国内源才上屏，转不了不显示，见 MusicUnified）。
 * 三区 country=US/HK/CN 并发由调用方调度；单区超时/失败抛 IOException，
 * 调用方静默降级，不拖垮国内源搜索。
 */
public final class AppleMusicApi {

    /** 三区代码，顺序即徽标展示序的基准（美区/港区/中国区）。 */
    public static final String[] COUNTRIES = {"US", "HK", "CN"};

    private static final int LIMIT = 25;
    /** 单区整单超时（callTimeout）：Apple 只是补充目录，8 秒未完直接放弃该区，不等它拖慢结果。 */
    private static final long TIMEOUT_MS = 8000;
    private static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";

    private AppleMusicApi() {
    }

    /** 区代码转徽标短名：US=Apple美区 / HK=Apple港区 / CN=Apple中国区。 */
    public static String labelOf(String country) {
        if ("HK".equals(country)) return "Apple港区";
        if ("CN".equals(country)) return "Apple中国区";
        return "Apple美区";
    }

    /**
     * 搜单个区（后台线程调用）：返回已填 source="apple"、sourceLabel 区徽标
     * 的 MusicTrack 元数据列表（相关性序），供匹配挂徽标/补搜目标用。
     */
    public static List<MusicTrack> search(String keyword, String country) throws IOException {
        String url = "https://itunes.apple.com/search?term=" + encode(keyword)
                + "&country=" + country + "&media=music&entity=song&limit=" + LIMIT;
        Request request = new Request.Builder().url(url).header("User-Agent", UA).build();
        // 同 GithubUpdateChecker 先例：callTimeout 封整单（含连接/读体），
        // 不是 connect/read/write 各 8 秒叠加，单区最长就等 8 秒。
        OkHttpClient client = OkHttp.client().newBuilder()
                .callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS).build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("Apple接口请求失败（" + response.code() + "）");
            String text = response.body() == null ? "" : response.body().string();
            JsonObject root;
            try {
                root = JsonParser.parseString(text).getAsJsonObject();
            } catch (Exception e) {
                throw new IOException("Apple接口数据无法解析", e);
            }
            List<MusicTrack> tracks = new ArrayList<>();
            for (JsonElement element : array(root, "results")) {
                JsonObject item = asObject(element);
                if (item == null) continue;
                String name = string(item, "trackName");
                String singer = string(item, "artistName");
                if (TextUtils.isEmpty(name)) continue;
                MusicTrack track = new MusicTrack();
                String trackId = string(item, "trackId");
                track.id = "apple:" + country + ":" + trackId;
                track.name = name;
                track.singer = singer;
                track.album = string(item, "collectionName");
                track.albumId = string(item, "collectionId");
                track.cover = largeArtwork(string(item, "artworkUrl100"));
                track.durationMs = number(item, "trackTimeMillis");
                track.source = "apple";
                track.sourceLabel = labelOf(country);
                // explicit 标记：曲目或专辑任一为 "explicit" 即算（"cleaned"/"notExplicit" 不算），
                // 成人屏蔽开启时由 MusicUnified.searchApple 丢弃，关闭时保留。
                track.explicit = "explicit".equalsIgnoreCase(string(item, "trackExplicitness"))
                        || "explicit".equalsIgnoreCase(string(item, "collectionExplicitness"));
                tracks.add(track);
            }
            return tracks;
        }
    }

    /** artworkUrl100 形如 .../100x100bb.jpg，放大到 600x600 供大封面卡；形状不符原样返回。 */
    private static String largeArtwork(String url) {
        if (TextUtils.isEmpty(url)) return "";
        return url.replace("100x100bb", "600x600bb").replace("100x100", "600x600");
    }

    private static JsonObject asObject(JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static JsonArray array(JsonObject parent, String key) {
        if (parent == null) return new JsonArray();
        JsonElement element = parent.get(key);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : new JsonArray();
    }

    private static String string(JsonObject object, String key) {
        if (object == null) return "";
        JsonElement element = object.get(key);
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
            return 0;
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}
