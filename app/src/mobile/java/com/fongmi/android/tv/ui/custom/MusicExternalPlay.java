package com.fongmi.android.tv.ui.custom;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.music.MusicUnified;
import com.fongmi.android.tv.setting.AdultFilter;
import com.fongmi.android.tv.utils.Notify;
import com.github.catvod.net.OkHttp;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 仅试听/未匹配卡的「外部播放·需VPN」（手机，聚合搜索与歌手页共用）：
 * 国内源匹配不上全曲时，只打开官方入口去播整首——点按出选择，YouTube 与
 * Spotify 免费版优先（Lin 无 Spotify Premium，不按 Premium 设计），
 * Apple Music 官方页保留为第三项；长按直达 YouTube 搜索。
 * Spotify：有 Apple trackId 时后台解析出 open.spotify.com/track/&lt;id&gt;
 * 单曲直达链接，用浏览器打开查看/播放（不走 Spotify app 的 spotify:
 * URI，Lin 实测该方式打不开而浏览器单曲页正常），弹窗内另有
 * 「复制 Spotify 链接」；解析失败/超时回退 Spotify 搜索页（浏览器）
 * 并提示，无 trackId 同样回退搜索。解析来源是内部实现，用户界面不出现。
 * 只做打开查看/播放与复制链接，不在 app 内抽取流媒体/下载链，不做任何下载。
 * 限制如实标注：YouTube/Spotify 需 VPN，YouTube 结果可能是
 * MV/现场版需用户自己确认，Spotify 免费版可能有广告/随机播放；
 * Apple 需对应 app/网络。成人屏蔽开启时明确成人词条目不打开
 * （与搜索过滤同口径，防屏蔽后切回时旧卡残留入口）。
 */
public final class MusicExternalPlay {

    private static final int TARGET_YOUTUBE = 0;
    private static final int TARGET_SPOTIFY = 1;
    private static final int TARGET_APPLE = 2;
    private static final int TARGET_SPOTIFY_COPY = 3;

    /** 解析整单超时（含连接/重定向/读体）：解析不出就回退搜索页，不让用户干等。 */
    private static final long RESOLVE_TIMEOUT_MS = 10000;
    /** 响应体上限：只为找一条 track 链接，超限截断后按已读部分解析，防大页面吃内存。 */
    private static final int MAX_PAGE_BYTES = 4 * 1024 * 1024;
    private static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";

    /**
     * Spotify track id 提取（页面结构无法在此真机验证，多模式容错）：
     * 普通 open.spotify.com/track/、spotify:track:，以及分隔符被转义的
     * JSON 形式（\/、\u002F、\u003A）与 URL 编码形式（%2F、%3A）。
     * id 严格 22 位字母数字且后面不能再跟字母数字/-/_，防把更长的
     * 随机串截成假 id。多条链接取文档中最靠前的一条（主链接通常在前，
     * 同一首歌在页面里重复出现也是同一 id）。
     */
    private static final Pattern[] SPOTIFY_PATTERNS = {
            Pattern.compile("open\\.spotify\\.com(?:/|\\\\/|%2F|\\\\u002F)track"
                    + "(?:/|\\\\/|%2F|\\\\u002F)([A-Za-z0-9]{22})(?![A-Za-z0-9_-])",
                    Pattern.CASE_INSENSITIVE),
            Pattern.compile("spotify(?::|%3A|\\\\u003A)track"
                    + "(?::|%3A|\\\\u003A)([A-Za-z0-9]{22})(?![A-Za-z0-9_-])",
                    Pattern.CASE_INSENSITIVE)
    };

    /**
     * 解析成功缓存：Apple trackId → Spotify track id，仅内存、进程内有效，
     * 不持久化（错配不落盘，重启即清；量小不值得加存储与失效逻辑）。
     * 失败不缓存，下次点击重新解析，避免一次网络失败永久回退。
     */
    private static final Map<String, String> SPOTIFY_CACHE = new ConcurrentHashMap<>();
    /** 正在解析的 Apple trackId：快速连点（打开/复制都算）只发一次请求、只交付一次。 */
    private static final Set<String> RESOLVING = ConcurrentHashMap.newKeySet();
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "spotify-link");
        thread.setDaemon(true);
        return thread;
    });

    private MusicExternalPlay() {
    }

    /** 点按「外部播放·需VPN」：出选择框，YouTube/Spotify 免费版在前，Apple 在后。 */
    public static void showChooser(Activity activity, MusicUnified.UnifiedTrack track) {
        if (activity == null || track == null || activity.isFinishing()
                || activity.isDestroyed() || blocked(track)) return;
        String appleId = appleTrackId(track);
        List<String> labels = new ArrayList<>();
        List<Integer> targets = new ArrayList<>();
        labels.add("YouTube 搜索（需VPN，可能是 MV/现场版）");
        targets.add(TARGET_YOUTUBE);
        labels.add(!appleId.isEmpty()
                ? "Spotify 单曲直达（需VPN，可能有广告/随机播放）"
                : "Spotify 免费版搜索（需VPN，可能有广告/随机播放）");
        targets.add(TARGET_SPOTIFY);
        if (!appleId.isEmpty()) {
            labels.add("复制 Spotify 链接（需VPN解析单曲链接）");
            targets.add(TARGET_SPOTIFY_COPY);
        }
        if (hasAppleUrl(track)) {
            labels.add("Apple Music 官方页（需对应 app/网络）");
            targets.add(TARGET_APPLE);
        }
        new MaterialAlertDialogBuilder(activity)
                .setTitle("外部播放·需VPN")
                .setItems(labels.toArray(new String[0]),
                        (dialog, which) -> open(activity, track, targets.get(which)))
                .show();
    }

    /** 长按「外部播放·需VPN」：直达 YouTube 搜索（优先 YouTube app，无则浏览器）。 */
    public static void openYouTube(Activity activity, MusicUnified.UnifiedTrack track) {
        if (activity == null || track == null || activity.isFinishing()
                || activity.isDestroyed() || blocked(track)) return;
        open(activity, track, TARGET_YOUTUBE);
    }

    private static boolean blocked(MusicUnified.UnifiedTrack track) {
        if (AdultFilter.isEnabled()
                && AdultFilter.matchesExplicit(track.name, track.singer, track.album)) {
            Notify.show("该歌曲已被成人内容屏蔽");
            return true;
        }
        return false;
    }

    /**
     * Apple trackId（纯数字）：优先从 appleId（apple:区:trackId，AppleMusicApi
     * 解析 trackId 时拼入）取末段，取不到再从商店页地址的 i 参数解析；
     * 都没有/非数字返回空，调用方回退 Spotify 搜索。MusicTrack 无独立
     * trackId 字段，不为此加序列化字段，id 里已有现成的。
     */
    private static String appleTrackId(MusicUnified.UnifiedTrack track) {
        String appleId = track.appleId == null ? "" : track.appleId.trim();
        int colon = appleId.lastIndexOf(':');
        if (colon >= 0 && colon + 1 < appleId.length()) {
            String id = appleId.substring(colon + 1);
            if (isDigits(id)) return id;
        }
        if (hasAppleUrl(track)) {
            String id = Uri.parse(track.appleTrackUrl).getQueryParameter("i");
            if (id != null && isDigits(id.trim())) return id.trim();
        }
        return "";
    }

    private static boolean isDigits(String text) {
        if (text.isEmpty()) return false;
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) return false;
        }
        return true;
    }

    private static boolean hasAppleUrl(MusicUnified.UnifiedTrack track) {
        if (TextUtils.isEmpty(track.appleTrackUrl)) return false;
        Uri uri = Uri.parse(track.appleTrackUrl);
        String host = uri.getHost();
        return "https".equals(uri.getScheme())
                && ("music.apple.com".equals(host) || "itunes.apple.com".equals(host));
    }

    private static void open(Activity activity, MusicUnified.UnifiedTrack track, int target) {
        if (target == TARGET_APPLE) {
            if (hasAppleUrl(track)) openUrl(activity, track.appleTrackUrl, false);
            return;
        }
        if (target == TARGET_SPOTIFY_COPY) {
            resolveSpotify(activity, track, true);
            return;
        }
        if (target == TARGET_SPOTIFY && !appleTrackId(track).isEmpty()) {
            resolveSpotify(activity, track, false);
            return;
        }
        String keyword = searchKeyword(track);
        if (keyword.isEmpty()) {
            Notify.show("歌曲信息不完整，无法打开外部播放");
            return;
        }
        if (target == TARGET_YOUTUBE) {
            openUrl(activity, "https://www.youtube.com/results?search_query="
                    + Uri.encode(keyword), true);
        } else {
            openSpotifySearch(activity, track);
        }
    }

    private static String searchKeyword(MusicUnified.UnifiedTrack track) {
        return ((TextUtils.isEmpty(track.name) ? "" : track.name)
                + (TextUtils.isEmpty(track.singer) ? "" : " " + track.singer)).trim();
    }

    /** Spotify 搜索页：浏览器打开（与单曲直达同一打开方式）。 */
    private static void openSpotifySearch(Activity activity, MusicUnified.UnifiedTrack track) {
        String keyword = searchKeyword(track);
        if (keyword.isEmpty()) {
            Notify.show("歌曲信息不完整，无法打开 Spotify 搜索");
            return;
        }
        openUrl(activity, "https://open.spotify.com/search/" + Uri.encode(keyword), false);
    }

    /**
     * 解析 Spotify 单曲直达链接（打开或复制）：命中缓存直接交付；
     * 未命中后台请求解析页面提取，回调切主线程交付。
     * 迟到回调只认弱引用且页面已 finishing/destroyed 直接丢弃，
     * 不在已销毁页面上弹窗/打开；同一首歌解析中重复点击只提示不重发。
     */
    private static void resolveSpotify(Activity activity, MusicUnified.UnifiedTrack track,
                                       boolean copyOnly) {
        if (blocked(track)) return;
        String appleId = appleTrackId(track);
        if (appleId.isEmpty()) {
            // 复制项只在有 id 时出现，这里是兜底：不复制搜索链接冒充单曲链接。
            Notify.show("无 Apple 歌曲编号，无法解析 Spotify 单曲链接");
            return;
        }
        String cached = SPOTIFY_CACHE.get(appleId);
        if (cached != null && !cached.isEmpty()) {
            deliverSpotify(activity, cached, copyOnly);
            return;
        }
        if (!RESOLVING.add(appleId)) {
            Notify.show("正在解析 Spotify 单曲链接，请稍候");
            return;
        }
        Notify.show("正在解析 Spotify 单曲链接…");
        WeakReference<Activity> reference = new WeakReference<>(activity);
        EXECUTOR.execute(() -> {
            String spotifyId = "";
            try {
                spotifyId = fetchSpotifyTrackId(appleId);
            } catch (Throwable ignored) {
                // 超时/断网/页面异常统一走失败回退，不把异常抛给用户看；
                // 捕获 Throwable 保 RESOLVING 标记必被回调清掉，不卡住后续点击。
            }
            if (!spotifyId.isEmpty()) {
                if (SPOTIFY_CACHE.size() > 256) SPOTIFY_CACHE.clear();
                SPOTIFY_CACHE.put(appleId, spotifyId);
            }
            String result = spotifyId;
            App.post(() -> {
                RESOLVING.remove(appleId);
                Activity current = reference.get();
                if (current == null || current.isFinishing() || current.isDestroyed()) return;
                if (blocked(track)) return;
                if (result.isEmpty()) {
                    onResolveFailed(current, track, copyOnly);
                } else {
                    deliverSpotify(current, result, copyOnly);
                }
            });
        });
    }

    /**
     * 解析失败：打开回退 Spotify 搜索页（浏览器），不打扰地让用户还能
     * 自己点到这首歌；复制则不复制任何链接，避免复制错。
     */
    private static void onResolveFailed(Activity activity, MusicUnified.UnifiedTrack track,
                                        boolean copyOnly) {
        if (copyOnly) {
            Notify.show("Spotify 链接解析失败，未复制链接，请检查 VPN 后重试");
            return;
        }
        Notify.show("Spotify 单曲链接解析失败，已打开 Spotify 搜索页，请检查 VPN");
        openSpotifySearch(activity, track);
    }

    /** 交付直达链接：复制到剪贴板，或用浏览器打开 https 单曲链接。 */
    private static void deliverSpotify(Activity activity, String spotifyId, boolean copyOnly) {
        String url = "https://open.spotify.com/track/" + spotifyId;
        if (copyOnly) {
            ClipboardManager manager = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager == null) {
                Notify.show("复制失败，未找到剪贴板服务");
                return;
            }
            manager.setPrimaryClip(ClipData.newPlainText("Spotify 链接", url));
            Notify.show("已复制 Spotify 链接");
            return;
        }
        // Lin 实测 spotify:track: app URI 打不开、浏览器单曲页正常：
        // 直接 ACTION_VIEW https 链接交浏览器，不指定 Spotify 包名。
        openUrl(activity, url, false);
    }

    /**
     * 后台线程请求 song.link/i/&lt;appleId&gt; 并提取 Spotify track id；
     * 失败/超时/页面无链接返回空。appleId 已校验纯数字，域名固定 song.link。
     * song.link 可达性（需 VPN）与页面结构无法在此验证，靠真机确认。
     */
    private static String fetchSpotifyTrackId(String appleId) throws Exception {
        Request request = new Request.Builder()
                .url("https://song.link/i/" + Uri.encode(appleId))
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml")
                .build();
        // 同 AppleMusicApi 先例：callTimeout 封整单（含连接/重定向/读体）。
        OkHttpClient client = OkHttp.client().newBuilder()
                .callTimeout(RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) return "";
            // 重定向后的最终地址也参与匹配（万一直接跳到 Spotify 链接）。
            StringBuilder text = new StringBuilder(response.request().url().toString());
            ResponseBody body = response.body();
            if (body != null) {
                try (InputStream input = body.byteStream()) {
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        int room = MAX_PAGE_BYTES - output.size();
                        if (room <= 0) break;
                        output.write(buffer, 0, Math.min(read, room));
                        if (read > room) break;
                    }
                    text.append('\n').append(new String(output.toByteArray(), StandardCharsets.UTF_8));
                }
            }
            return extractSpotifyTrackId(text.toString());
        }
    }

    /** 多模式提取，多条取文档中最靠前的一条；无匹配返回空。 */
    private static String extractSpotifyTrackId(String text) {
        if (text == null || text.isEmpty()) return "";
        String best = "";
        int bestIndex = Integer.MAX_VALUE;
        for (Pattern pattern : SPOTIFY_PATTERNS) {
            Matcher matcher = pattern.matcher(text);
            if (matcher.find() && matcher.start() < bestIndex) {
                bestIndex = matcher.start();
                best = matcher.group(1);
            }
        }
        return best;
    }

    /**
     * YouTube 优先 app 打开（指定包名），装不了/没装回退浏览器；其余
     * https 链接交浏览器打开（CATEGORY_BROWSABLE，不指定包名）。
     * 无浏览器/被系统拦截时提示，不崩。
     */
    private static void openUrl(Activity activity, String url, boolean youtubeAppFirst) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addCategory(Intent.CATEGORY_BROWSABLE);
        if (youtubeAppFirst) {
            try {
                activity.startActivity(new Intent(intent)
                        .setPackage("com.google.android.youtube"));
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) {
                // 没装 YouTube app：回退浏览器打开同一搜索页。
            }
        }
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            Notify.show("未找到可打开链接的浏览器");
        }
    }
}
