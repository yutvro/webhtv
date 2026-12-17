package com.fongmi.android.tv.download;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.offline.DownloadManager;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.download.DownloadEligibility.Probed;
import com.fongmi.android.tv.setting.DownloadSetting;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Util;
import com.github.catvod.net.OkHttp;
import com.fongmi.android.tv.utils.Task;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 离线下载静态门面，供 UI / 路由层调用。
 *
 * <p>HLS/MP4 走本地文件引擎（{@link FileDownloadEngine}，分片落盘 + 本地 m3u8，进度直接写 Room）；
 * DASH 走 Media3 缓存路线，靠 {@link ProgressListener} 单向同步（Media3 -&gt; Room）。
 * 暂停/继续/删除按类型分发，删除两边都清。</p>
 *
 * <p>注意：Room 的 {@link Download} 状态常量和 Media3
 * {@code androidx.media3.exoplayer.offline.Download} 的状态常量名字有重合但值不同
 *（例如 Room DOWNLOADING=1，Media3 DOWNLOADING=2），ProgressListener 里一律用 Media3 的
 * 全限定常量，不要混用。</p>
 */
@OptIn(markerClass = UnstableApi.class)
public final class DownloadCenter {

    /** 暂停用的 stopReason，和 OfflineDownloadManager.STOP_REASON_PAUSED 同值。 */
    public static final int STOP_REASON_PAUSED = 1;

    /**
     * resolvedUrl -&gt; 请求头的运行期表。Media3 的 DownloadRequest 不带 headers，
     * 下载请求真正发出去时由 {@link OfflineDownloadManager} 的 OkHttp 拦截器按 URL 查这张表补头。
     * 持久化在 {@link Download#headersJson}；App 重启后由 {@link #ensureHeadersRestored()} 从 Room 恢复。
     */
    private static final ConcurrentHashMap<String, Map<String, String>> HEADERS = new ConcurrentHashMap<>();
    private static final AtomicBoolean HEADERS_RESTORED = new AtomicBoolean(false);

    private DownloadCenter() {
    }

    public static Download find(String historyKey, String episodeUrl) {
        return Download.find(historyKey, episodeUrl);
    }

    public static Download findDone(String historyKey, String episodeUrl) {
        return Download.findDone(historyKey, episodeUrl);
    }

    /** 按集链接单独查已完成记录，historyKey（含 cid）对不上时的离线播放兜底。 */
    public static Download findDoneByEpisodeUrl(String episodeUrl) {
        return Download.findDoneByEpisodeUrl(episodeUrl);
    }

    /**
     * 同一剧（historyKey）全部已下载完成的记录，按集数顺序排好（离线连播拼选集列表用）。
     * 集数从 episodeName 提取（第2集 / EP02 等），提取不到的排在后面并按创建时间；
     * 集数相同也按创建时间。查询失败返回空表，调用方退回单集播放。
     */
    public static List<Download> findDoneByHistoryKey(String historyKey) {
        if (TextUtils.isEmpty(historyKey)) return Collections.emptyList();
        List<Download> items;
        try {
            items = AppDatabase.get().getDownloadDao().findDoneByHistoryKey(historyKey);
        } catch (Exception e) {
            return Collections.emptyList();
        }
        if (items == null || items.isEmpty()) return Collections.emptyList();
        List<Download> sorted = new ArrayList<>(items);
        sorted.sort(Comparator
                .comparingInt((Download item) -> {
                    int number = Util.getNumber(item.getEpisodeName() == null ? "" : item.getEpisodeName());
                    return number < 0 ? Integer.MAX_VALUE : number;
                })
                .thenComparingLong(Download::getCreateTime)
                .thenComparing(item -> item.getEpisodeName() == null ? "" : item.getEpisodeName()));
        return sorted;
    }

    // ------------------------- 离线匹配（详情页播放走本地） -------------------------

    /**
     * 这一集的本地文件（local.m3u8 / 单文件），不存在返回 null。记录里的 localPath
     * 可能已失效（存储路径变化 /sdcard 与 /storage/emulated/0 互换、文件被删），
     * 按 downloadId 在下载目录里重定位：{@code <id>/local.m3u8} 或 {@code <id>.<ext>}。
     */
    @Nullable
    public static File localFile(Download download) {
        if (download == null) return null;
        String localPath = download.getLocalPath();
        if (!TextUtils.isEmpty(localPath)) {
            File recorded = new File(localPath.startsWith("file://") ? localPath.substring("file://".length()) : localPath);
            if (recorded.isFile()) return recorded;
        }
        if (!FileDownloadEngine.isSafeDownloadId(download.getId())) return null;
        File root = FileDownloadEngine.downloadRoot();
        File playlist = new File(new File(root, download.getId()), "local.m3u8");
        if (playlist.isFile()) return playlist;
        File[] files = root.listFiles((dir, name) -> name.startsWith(download.getId() + ".")
                && !name.endsWith(".part") && !name.endsWith(".meta.json") && !name.endsWith(".tmp"));
        if (files != null) for (File file : files) if (file.isFile() && file.length() > 0) return file;
        return null;
    }

    /**
     * 记录是否真能离线播：已完成且本地文件在；DASH/旧缓存没有 localPath，
     * 靠 resolvedUrl 命中下载缓存，也算可播。localPath 有值但文件已不在
     * （被误删/存储变化）不算——这种记录播下去只会走在线直链或报错，
     * 应让调用方走正常在线解析/重新下载，而不是假装离线。
     */
    public static boolean isOfflinePlayable(Download download) {
        if (download == null || !download.isDone()) return false;
        if (localFile(download) != null) return true;
        return TextUtils.isEmpty(download.getLocalPath()) && !TextUtils.isEmpty(download.getResolvedUrl());
    }

    /**
     * 详情页当前集对应的已下载记录（跨线路/换源/集名写法不同也要命中，但不能误匹配）。
     *
     * <p>旧逻辑只有 historyKey+episodeUrl 精确匹配和 episodeUrl 单独匹配：换线路后
     * episodeUrl 变了、cid 变了、集名「第01集/第1集/01」写法不同，都会 miss，
     * 已下载集在详情页就走在线了。这里按可信度分层打分，只认能离线播的记录：</p>
     * <ul>
     *   <li>100：episodeUrl 相同且同剧（site@@@vodId 相同或剧名相同）；</li>
     *   <li>90：同剧（site@@@vodId 相同，忽略 cid）且集号相同（跨线路主路径）；</li>
     *   <li>80：episodeUrl 相同且剧名/剧 id 不冲突；</li>
     *   <li>70：同站 + 剧名相同 + 集号相同（vodId 变了）；</li>
     *   <li>60：剧名相同 + 集号相同（换源），但同名多剧并列最高分时视为歧义不匹配。</li>
     * </ul>
     * 集号两边都能提取且不同的一律排除（防 episodeUrl 复用串集）；无集号的电影
     * 要求集名相同或两边都是「正片/HD」类通用名。同剧同集重复下载（多线路各下一份）
     * 并列时取本地文件在的最新一份。preferredId 是从下载列表点开的那条，
     * 与当前集对得上（集链接相同，或同剧同集号）时直接用它。
     */
    @Nullable
    public static Download findDoneForEpisode(String historyKey, String vodName, String episodeName, String episodeUrl, @Nullable String preferredId) {
        List<Download> candidates = new ArrayList<>();
        for (Download item : Download.getAll()) if (isOfflinePlayable(item)) candidates.add(item);
        if (candidates.isEmpty()) return null;
        int episodeNumber = episodeNumber(episodeName);
        if (!TextUtils.isEmpty(preferredId)) {
            for (Download item : candidates) {
                if (!preferredId.equals(item.getId())) continue;
                boolean urlSame = !TextUtils.isEmpty(episodeUrl) && episodeUrl.equals(item.getEpisodeUrl());
                boolean sameEpisode = episodeNumber >= 0 && episodeNumber == episodeNumber(item.getEpisodeName());
                boolean sameSeries = sameSiteVod(historyKey, item.getHistoryKey()) || sameVodName(vodName, item.getVodName());
                if (urlSame || (sameEpisode && sameSeries)) return item;
                break;
            }
        }
        Download best = null;
        int bestScore = 0;
        List<Download> tied = new ArrayList<>();
        for (Download item : candidates) {
            int score = matchScore(historyKey, vodName, episodeName, episodeNumber, episodeUrl, item);
            if (score <= 0) continue;
            if (score > bestScore) {
                bestScore = score;
                best = item;
                tied.clear();
                tied.add(item);
            } else if (score == bestScore) {
                tied.add(item);
            }
        }
        if (best == null) return null;
        if (tied.size() > 1 && bestScore < 90) {
            // 换源层并列：可能是同名不同剧（翻拍/同名），宁可走在线也不误播别的剧。
            Set<String> series = new HashSet<>();
            for (Download item : tied) series.add(siteVod(item.getHistoryKey()) + "|" + normalizeName(item.getVodName()));
            if (series.size() > 1) return null;
        }
        // 同剧同集多份（多线路重复下载）：取本地文件在的最新一份。
        Download chosen = best;
        for (Download item : tied) {
            boolean itemLocal = localFile(item) != null;
            boolean chosenLocal = localFile(chosen) != null;
            if (itemLocal != chosenLocal ? itemLocal : item.getCreateTime() > chosen.getCreateTime()) chosen = item;
        }
        return chosen;
    }

    private static int matchScore(String historyKey, String vodName, String episodeName, int episodeNumber, String episodeUrl, Download item) {
        int itemNumber = episodeNumber(item.getEpisodeName());
        // 集号明确冲突：不是同一集，episodeUrl 相同也不认（链接复用/占位链接串集）。
        if (episodeNumber >= 0 && itemNumber >= 0 && episodeNumber != itemNumber) return 0;
        boolean urlSame = !TextUtils.isEmpty(episodeUrl) && episodeUrl.equals(item.getEpisodeUrl());
        boolean sameSeries = sameSiteVod(historyKey, item.getHistoryKey());
        boolean nameSame = sameVodName(vodName, item.getVodName());
        boolean episodeSame = (episodeNumber >= 0 && episodeNumber == itemNumber)
                || sameEpisodeName(episodeName, item.getEpisodeName());
        if (urlSame && (sameSeries || nameSame)) return 100;
        if (sameSeries && episodeSame) return 90;
        if (urlSame && !nameConflict(vodName, item.getVodName()) && !seriesConflict(historyKey, item.getHistoryKey())) return 80;
        if (!episodeSame || !nameSame) return 0;
        String site = historyPart(historyKey, 0);
        if (!site.isEmpty() && site.equals(historyPart(item.getHistoryKey(), 0))) return 70;
        return 60;
    }

    /** 当前集是否已下载完成（跨线路也算），下载按钮/批量入队防重复下载用。 */
    public static boolean isDownloadedForEpisode(String historyKey, String vodName, String episodeName, String episodeUrl) {
        return findDoneForEpisode(historyKey, vodName, episodeName, episodeUrl, null) != null;
    }

    /**
     * 同剧全部可离线播的已下载集（离线直达播放拼选集列表用），按集号升序。
     * historyKey 有效时按 site@@@vodId 归组（忽略 cid）；恢复记录 historyKey 为空时
     * 按剧名归组，剧名是占位标题（已恢复的下载）则只给它自己，防把所有恢复记录拼成一剧。
     * 同集多份（多线路重复下载）只留本地文件在的最新一份。
     */
    public static List<Download> findDoneSiblings(Download download) {
        List<Download> result = new ArrayList<>();
        if (download == null) return result;
        boolean placeholderName = isPlaceholderVodName(download.getVodName());
        Map<String, Download> byEpisode = new LinkedHashMap<>();
        for (Download item : Download.getAll()) {
            if (!isOfflinePlayable(item)) continue;
            boolean sibling = item.getId().equals(download.getId())
                    || sameSiteVod(download.getHistoryKey(), item.getHistoryKey())
                    || (!placeholderName && sameVodName(download.getVodName(), item.getVodName())
                    && (TextUtils.isEmpty(siteVod(download.getHistoryKey())) || TextUtils.isEmpty(siteVod(item.getHistoryKey()))
                    || historyPart(download.getHistoryKey(), 0).equals(historyPart(item.getHistoryKey(), 0))));
            if (!sibling) continue;
            int number = episodeNumber(item.getEpisodeName());
            String key = number >= 0 ? "n" + number : "id" + item.getId();
            Download existing = byEpisode.get(key);
            if (existing == null || item.getId().equals(download.getId())
                    || (!existing.getId().equals(download.getId())
                    && ((localFile(item) != null && localFile(existing) == null)
                    || item.getCreateTime() > existing.getCreateTime()))) {
                byEpisode.put(key, item);
            }
        }
        result.addAll(byEpisode.values());
        result.sort(Comparator
                .comparingInt((Download item) -> episodeNumber(item.getEpisodeName()) < 0 ? 1 : 0)
                .thenComparingInt(item -> episodeNumber(item.getEpisodeName()))
                .thenComparingLong(Download::getCreateTime));
        return result;
    }

    /**
     * 离线直达播放用的 History 身份：historyKey 有效时用它的 site/vodId；
     * 为空/残缺（恢复记录）时绝不能用空 key——所有这种下载会共用同一条
     * {@code @@@ @@@cid} History，播放位置互相串。改用 download 专属身份：
     * 有真实剧名按剧名归组（同剧各集一条），占位剧名按 downloadId 一集一条。
     * 返回 {siteKey, vodId}。
     */
    public static String[] offlineHistoryIdentity(Download download) {
        String site = historyPart(download == null ? null : download.getHistoryKey(), 0);
        String vodId = historyPart(download == null ? null : download.getHistoryKey(), 1);
        if (!site.isEmpty() && !vodId.isEmpty()) return new String[]{site, vodId};
        if (download != null && !isPlaceholderVodName(download.getVodName())) {
            return new String[]{"download", "dl-" + com.github.catvod.utils.Util.md5(normalizeName(download.getVodName()))};
        }
        return new String[]{"download", download == null ? "unknown" : download.getId()};
    }

    /** 集名是否同一集：第01集/第1集/01/EP01 集号相同即同一集；无集号时集名归一化相同或都是通用名。 */
    public static boolean sameEpisodeName(String a, String b) {
        int numberA = episodeNumber(a);
        int numberB = episodeNumber(b);
        if (numberA >= 0 && numberB >= 0) return numberA == numberB;
        String nameA = normalizeName(a);
        String nameB = normalizeName(b);
        if (!nameA.isEmpty() && nameA.equals(nameB)) return true;
        return isGenericEpisodeName(nameA) && isGenericEpisodeName(nameB);
    }

    private static boolean isGenericEpisodeName(String normalized) {
        return normalized.isEmpty() || normalized.equals("正片") || normalized.equals("hd")
                || normalized.equals("高清") || normalized.equals("超清") || normalized.equals("完整版")
                || normalized.equals("播放") || normalized.equals("tc") || normalized.equals("ts");
    }

    private static boolean isPlaceholderVodName(String vodName) {
        String name = normalizeName(vodName);
        return name.isEmpty() || name.equals(normalizeName("已恢复的下载")) || name.equals(normalizeName("未知剧集"));
    }

    private static boolean sameVodName(String a, String b) {
        if (isPlaceholderVodName(a) || isPlaceholderVodName(b)) return false;
        return normalizeName(a).equals(normalizeName(b));
    }

    private static boolean nameConflict(String a, String b) {
        return !isPlaceholderVodName(a) && !isPlaceholderVodName(b) && !normalizeName(a).equals(normalizeName(b));
    }

    private static boolean seriesConflict(String historyKeyA, String historyKeyB) {
        String a = siteVod(historyKeyA);
        String b = siteVod(historyKeyB);
        return !a.isEmpty() && !b.isEmpty() && !a.equals(b);
    }

    private static boolean sameSiteVod(String historyKeyA, String historyKeyB) {
        String a = siteVod(historyKeyA);
        return !a.isEmpty() && a.equals(siteVod(historyKeyB));
    }

    /** historyKey 的 site@@@vodId 部分（忽略 cid），任一段为空返回空串。 */
    private static String siteVod(String historyKey) {
        String site = historyPart(historyKey, 0);
        String vodId = historyPart(historyKey, 1);
        return site.isEmpty() || vodId.isEmpty() ? "" : site + AppDatabase.SYMBOL + vodId;
    }

    private static String historyPart(String historyKey, int index) {
        if (TextUtils.isEmpty(historyKey)) return "";
        String[] parts = historyKey.split(AppDatabase.SYMBOL, -1);
        return index < parts.length && parts[index] != null ? parts[index].trim() : "";
    }

    /** 剧名/集名归一化：全角转半角、去空白与常见标点、小写，让写法差异不挡匹配。 */
    static String normalizeName(String name) {
        if (name == null) return "";
        StringBuilder out = new StringBuilder();
        for (char c : name.toCharArray()) {
            if (c >= '！' && c <= '～') c = (char) (c - '！' + '!');
            if (Character.isWhitespace(c) || "·・-_—:：,，.。!！?？《》〈〉【】[]()（）「」『』\"'“”‘’|/\\".indexOf(c) >= 0) continue;
            out.append(Character.toLowerCase(c));
        }
        return out.toString().toLowerCase(Locale.US);
    }

    /**
     * 离线播放要恢复到 Result.format 的清单 mime（DASH / HLS），非清单返回 null。
     * 清单地址可能不带扩展名（哔哩本地代理 MPD），Exo 靠 format 选 DashMediaSource /
     * HlsMediaSource，只靠地址推断会误判成 progressive。
     */
    @Nullable
    public static String offlineFormat(Download download) {
        if (download == null) return null;
        if (DownloadEligibility.isDash(download.getResolvedUrl(), download.getMimeType())) return "application/dash+xml";
        if (DownloadEligibility.isHls(download.getResolvedUrl(), download.getMimeType())) return "application/vnd.apple.mpegurl";
        return null;
    }

    public static boolean isDownloaded(String historyKey, String episodeUrl) {
        return Download.isDownloaded(historyKey, episodeUrl);
    }

    public static boolean isDownloading(String historyKey, String episodeUrl) {
        Download item = find(historyKey, episodeUrl);
        if (item == null) return false;
        if (FileDownloadEngine.isActive(item.getId())) return true;
        // Room 可能滞后（listener 还没同步），再以 Media3 索引为准兜底。
        androidx.media3.exoplayer.offline.Download media3 = OfflineDownloadManager.getDownload(item.getId());
        if (media3 != null && (media3.state == androidx.media3.exoplayer.offline.Download.STATE_QUEUED
                || media3.state == androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING)) return true;
        // DASH 入队是异步 service 转发，索引里还没出现时按排队状态算在下载。
        // 其余排队状态不算：等解析的占位、已受理重新解析的失败集、引擎队列丢失的
        // 排队孤儿都必须能被重新入队，不能被自己的 QUEUED 状态拦下假装在下载。
        return item.isActive() && isDash(item) && !BatchDownloadResolver.isPending(item.getId());
    }

    public static DownloadEligibility.Result canDownload(String resolvedUrl, String format, boolean hasDrm, boolean isLive) {
        return DownloadEligibility.check(resolvedUrl, format, hasDrm, isLive);
    }

    public static String downloadId(String historyKey, String episodeUrl) {
        return Download.downloadId(historyKey, episodeUrl);
    }

    public static List<Download> getAll() {
        return Download.getAll();
    }

    /**
     * 入队下载。调用方必须是解析成功后的 VOD（非直播、非 DRM）——本方法签名里没有 hasDrm / isLive，
     * 这里只能对 resolvedUrl 和 format 做校验，直播 / DRM 由路由层在调本方法前拦住。
     */
    public static void enqueue(Context context, History history, Episode episode, String resolvedUrl, Map<String, String> headers, String format) {
        enqueue(context, history, episode, resolvedUrl, headers, format, null);
    }

    /** 同上，额外带线路名（失败重试重新解析直链时要用）。 */
    public static void enqueue(Context context, History history, Episode episode, String resolvedUrl, Map<String, String> headers, String format, @Nullable String flagName) {
        enqueueInternal(context, history, episode, resolvedUrl, headers, format, null, flagName, true, true, true, false);
    }

    /**
     * 探测后的入队：resolvedUrl 已由 {@link #probe(String, Map)} 判定为可下载，不再走快路径
     * 的扩展名 / format 校验；探测到的 mime 会持久化到 {@link Download#mimeType}，
     * App 重启后续传时 {@link OfflineDownloadManager} 仍能用它建正确的 DownloadRequest。
     */
    public static void enqueue(Context context, History history, Episode episode, String resolvedUrl, Map<String, String> headers, String format, @Nullable String probedMimeType, @Nullable String flagName) {
        enqueueInternal(context, history, episode, resolvedUrl, headers, format, probedMimeType, flagName, false, true, true, false);
    }

    /**
     * 批量下载用的静默入队：调用方（{@link BatchDownloadResolver}）已做过可行性判定
     * （快路径或探测）和仅 WiFi 检查，这里不再弹任何提示、不再重复检查；
     * 返回 true 表示已入队，false 表示跳过（已下载 / 已在队中 / 已存在等）。
     */
    static boolean enqueueQuiet(Context context, History history, Episode episode, String resolvedUrl, Map<String, String> headers, String format, @Nullable String probedMimeType, @Nullable String flagName, boolean priority) {
        return enqueueInternal(context, history, episode, resolvedUrl, headers, format, probedMimeType, flagName, false, false, false, priority);
    }

    private static boolean enqueueInternal(Context context, History history, Episode episode, String resolvedUrl, Map<String, String> headers, String format, @Nullable String probedMimeType, @Nullable String flagName, boolean checkEligibility, boolean checkWifi, boolean notify, boolean priority) {
        if (history == null || episode == null) return false;
        if (checkEligibility) {
            DownloadEligibility.Result result = canDownload(resolvedUrl, format, false, false);
            if (result != DownloadEligibility.Result.SUPPORTED) {
                if (notify) Notify.show(unsupportedString(result));
                return false;
            }
        }
        String historyKey = history.getKey();
        String episodeUrl = episode.getUrl();
        Download existing = find(historyKey, episodeUrl);
        // 已下载判定跨线路：别的线路下过同一集（episodeUrl 不同）也算已下载，不重复下；
        // 已完成但本地文件已丢失的记录不算，允许重新下载把它补回来。
        if (isDownloadedForEpisode(historyKey, history.getVodName(), episode.getName(), episodeUrl)) {
            if (notify) Notify.show(R.string.download_exists);
            return false;
        }
        if (isDownloading(historyKey, episodeUrl)) {
            if (notify) Notify.show(R.string.download_downloading);
            return false;
        }
        if (checkWifi && DownloadSetting.isWifiOnly() && !isWifiConnected(context)) {
            if (notify) Notify.show(R.string.download_wifi_only);
            return false;
        }
        Download item = existing != null ? existing : new Download();
        item.setId(downloadId(historyKey, episodeUrl));
        item.setHistoryKey(historyKey);
        item.setVodName(history.getVodName());
        // 封面随记录存（下载页缩略图）：新封面非空才覆盖，旧记录已有封面不被空值冲掉。
        if (!TextUtils.isEmpty(history.getVodPic())) item.setVodPic(history.getVodPic());
        item.setEpisodeName(episode.getName());
        item.setEpisodeUrl(episodeUrl);
        item.setResolvedUrl(resolvedUrl);
        item.setHeadersJson(headers == null || headers.isEmpty() ? "" : App.gson().toJson(headers));
        // DASH 清单地址可能不带 .mpd（如本地代理 /proxy/mpd/...），把 mime 持久化下来，
        // 重启续传建 DownloadRequest、离线播放恢复 format 时都能认出是 DASH。
        item.setMimeType(TextUtils.isEmpty(probedMimeType) && DownloadEligibility.isDash(resolvedUrl, format) ? "application/dash+xml" : probedMimeType);
        if (!TextUtils.isEmpty(flagName)) item.setFlagName(flagName);
        item.setFailureReason(null);
        if (existing == null) {
            item.setLocalPath("");
            item.setTotalBytes(-1);
            item.setDownloadedBytes(0);
            item.setPercent(-1);
        }
        // 已有记录（失败重试/重新解析）保留已下分片与进度，本地文件引擎从断点续传。
        item.setStatus(Download.QUEUED);
        item.setCreateTime(System.currentTimeMillis());
        item.save(); // 同步落库：异步保存时引擎线程可能先查不到记录而丢弃任务，状态永远排队
        DownloadRecovery.writeMetaAsync(item.getId()); // meta 落盘，重装后靠它恢复标题/地址
        registerHeaders(item.getResolvedUrl(), headers);
        if (isDash(item)) {
            OfflineDownloadManager.enqueue(item);
        } else {
            // HLS/MP4 走本地文件引擎；清掉可能残留的旧 Media3 缓存下载记录，避免状态互相覆盖。
            OfflineDownloadManager.remove(item.getId());
            FileDownloadEngine.enqueue(item, priority);
        }
        if (notify) Notify.show(R.string.download_add);
        return true;
    }

    /**
     * 批量下载入口：只做一次仅 WiFi 检查，解析队列由 {@link BatchDownloadResolver}
     * 在后台串行跑，Activity 退出也不中断。上一批未跑完时本批排队等候自动接着跑，
     * 占位记录先建好、下载页可见。返回 false 表示未受理（无集 / 仅 WiFi 下无 WiFi），
     * 调用方据此决定要不要关对话框。
     */
    public static boolean enqueueBatch(Context context, History history, String siteKey, String flagName, List<Episode> episodes) {
        if (history == null || episodes == null || episodes.isEmpty()) return false;
        if (DownloadSetting.isWifiOnly() && !isWifiConnected(context)) {
            Notify.show(R.string.download_wifi_only);
            return false;
        }
        // 批量按集数 1、2、3…升序入队下载：详情页选集可能是倒序展示，
        // 不能按展示顺序下（旧行为下出 40→32 倒序）。无集号的保持原相对顺序排在后面。
        List<Episode> ordered = new ArrayList<>(episodes);
        ordered.sort(Comparator
                .comparingInt((Episode episode) -> episode == null || episodeNumber(episode.getName()) < 0 ? 1 : 0)
                .thenComparingInt(episode -> episode == null ? 0 : episodeNumber(episode.getName())));
        episodes = ordered;
        // 用户手动重新批量：自动重新解析计数清零，重新给足自动恢复机会。
        for (Episode episode : episodes) {
            if (episode == null) continue;
            String id = downloadId(history.getKey(), episode.getUrl());
            FileDownloadEngine.clearAutoRetry(id);
            FileDownloadEngine.clearPaused(id);
        }
        boolean started = BatchDownloadResolver.start(context.getApplicationContext(), history, siteKey, flagName, new ArrayList<>(episodes), (added, failed) -> {
            if (failed > 0) Notify.show(ResUtil.getString(R.string.download_batch_fail, added, failed));
            else if (added > 0) Notify.show(ResUtil.getString(R.string.download_batch_done, added));
        });
        if (started && episodes.size() > 1) Notify.show(ResUtil.getString(R.string.download_batch_start, episodes.size()));
        return started;
    }

    /**
     * 单集下载的探测分支：快路径返回 UNSUPPORTED_FORMAT 时调用（见 VideoActivity.onDownload）。
     * 先弹“正在检测格式…”，在后台用播放时的 headers 做 HEAD 探测，HEAD 无结论时再用
     * Range GET 嗅前 1KB；判定可下载则按探测到的 mime 入队，否则弹格式不支持。
     * 探测放 Task.execute（不要用 executeSerial，避免堵住 Room 写队列）。
     */
    public static void probeAndEnqueue(Context context, History history, Episode episode, String resolvedUrl, Map<String, String> headers, String format, @Nullable String flagName) {
        if (history == null || episode == null || TextUtils.isEmpty(resolvedUrl)) return;
        if (DownloadSetting.isWifiOnly() && !isWifiConnected(context)) {
            Notify.show(R.string.download_wifi_only);
            return;
        }
        Notify.show(R.string.download_probing);
        Task.execute(() -> {
            Probed probed = probe(resolvedUrl, headers);
            App.post(() -> {
                if (!probed.allowed) {
                    Notify.show(R.string.download_unsupported_format);
                    return;
                }
                enqueue(context, history, episode, resolvedUrl, headers, format, probed.mimeType, flagName);
            });
        });
    }

    /**
     * 探测一个直链是否可下载：先 HEAD 读 Content-Type / Content-Disposition，
     * 头信息无结论（或 HEAD 被拒）时再发 Range: bytes=0-1023 的 GET 嗅前 1KB。
     * 两次都拿不到结论时放行（mime 为 null），Media3 下不了时会干净地进入 FAILED。
     * 注意：Range GET 只读前 1024 字节就关闭，服务器忽略 Range 时也不会把整文件下回来。
     */
    static Probed probe(String resolvedUrl, Map<String, String> headers) {
        try {
            okhttp3.OkHttpClient client = OkHttp.player().newBuilder().build();
            try (Response head = client.newCall(buildProbeRequest(resolvedUrl, headers, false)).execute()) {
                if (head.isSuccessful()) {
                    Probed probed = DownloadEligibility.checkProbed(head.header("Content-Type"), filenameFromDisposition(head.header("Content-Disposition")), null);
                    if (probed.conclusive) return probed;
                }
            } catch (IOException ignored) {
                // HEAD 被拒或失败，改走 Range GET。
            }
            try (Response response = client.newCall(buildProbeRequest(resolvedUrl, headers, true)).execute()) {
                if (!response.isSuccessful() && response.code() != 206) return Probed.inconclusive();
                byte[] firstBytes = readFirstBytes(response);
                return DownloadEligibility.checkProbed(response.header("Content-Type"), filenameFromDisposition(response.header("Content-Disposition")), firstBytes);
            } catch (IOException ignored) {
                return Probed.inconclusive();
            }
        } catch (Exception e) {
            return Probed.inconclusive();
        }
    }

    private static Request buildProbeRequest(String resolvedUrl, Map<String, String> headers, boolean range) {
        Request.Builder builder = new Request.Builder().url(resolvedUrl);
        if (range) builder.header("Range", "bytes=0-1023");
        else builder.head();
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                // 不覆盖探测自己加的 Range 头。
                if (range && "Range".equalsIgnoreCase(entry.getKey())) continue;
                builder.header(entry.getKey(), entry.getValue());
            }
        }
        return builder.build();
    }

    /** 最多读 1024 字节，读完即关；body 为空返回空数组。 */
    private static byte[] readFirstBytes(Response response) {
        if (response.body() == null) return new byte[0];
        try (InputStream in = response.body().byteStream()) {
            byte[] buffer = new byte[1024];
            int read = 0;
            while (read < buffer.length) {
                int n = in.read(buffer, read, buffer.length - read);
                if (n < 0) break;
                read += n;
            }
            if (read == buffer.length) return buffer;
            byte[] result = new byte[read];
            System.arraycopy(buffer, 0, result, 0, read);
            return result;
        } catch (IOException e) {
            return new byte[0];
        }
    }

    /** 从 Content-Disposition 里取 filename（支持 filename= / filename="…" / filename*=UTF-8''…）。 */
    @Nullable
    private static String filenameFromDisposition(@Nullable String disposition) {
        if (TextUtils.isEmpty(disposition)) return null;
        try {
            int star = indexOfIgnoreCase(disposition, "filename*=");
            if (star >= 0) {
                String value = disposition.substring(star + "filename*=".length()).trim();
                int charsetEnd = value.indexOf("''");
                if (charsetEnd >= 0) value = value.substring(charsetEnd + 2);
                return stripQuotes(URLDecoder.decode(value, StandardCharsets.UTF_8.name()));
            }
            int plain = indexOfIgnoreCase(disposition, "filename=");
            if (plain >= 0) {
                String value = disposition.substring(plain + "filename=".length()).trim();
                int end = value.indexOf(';');
                if (end >= 0) value = value.substring(0, end).trim();
                return stripQuotes(value);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static int indexOfIgnoreCase(String text, String keyword) {
        return text.toLowerCase().indexOf(keyword.toLowerCase());
    }

    private static String stripQuotes(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) return value.substring(1, value.length() - 1);
        return value;
    }

    /** 是否 DASH（走 Media3 缓存路线）；其余 HLS/MP4 走本地文件引擎。 */
    static boolean isDash(Download item) {
        return item != null && DownloadEligibility.isDash(item.getResolvedUrl(), item.getMimeType());
    }

    /**
     * 暂停单集：排队（含等解析的占位）/下载中才暂停，状态同步置 PAUSED。
     * 旧逻辑暂停后又异步 executeSerial 置 PAUSED，用户紧接着点全部开始时
     * 异步任务后跑、把已恢复的排队集又打回暂停，看起来全部开始没作用。
     */
    public static void pause(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        Download item = Download.find(downloadId);
        if (item == null || !item.isActive()) return;
        BatchDownloadResolver.onPaused(downloadId);
        if (isDash(item)) {
            OfflineDownloadManager.pause(downloadId);
            Download row = Download.find(downloadId);
            if (row != null && row.isActive()) {
                row.setStatus(Download.PAUSED);
                row.save();
            }
        } else {
            FileDownloadEngine.pause(downloadId);
        }
    }

    /** 全部暂停（调用方按页签给范围）：只暂停排队/下载中，已暂停/失败/完成不动。 */
    public static int pauseAll(List<Download> items) {
        if (items == null) return 0;
        int count = 0;
        Set<String> seen = new HashSet<>();
        for (Download item : items) {
            if (item == null || !seen.add(item.getId())) continue;
            Download fresh = Download.find(item.getId());
            if (fresh != null && fresh.isActive()) {
                pause(fresh.getId());
                count++;
            }
        }
        return count;
    }

    /**
     * 继续单集：已暂停/排队/下载中直接确保入队（排队孤儿重新入队、DASH 索引丢失重建请求）；
     * 失败/取消/直链为空（占位）/已完成但文件丢失走重新解析，受理即显示排队。
     */
    public static void resume(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        Download item = Download.find(downloadId);
        if (item == null || (item.isDone() && isOfflinePlayable(item))) return;
        FileDownloadEngine.clearAutoRetry(downloadId);
        FileDownloadEngine.clearPaused(downloadId);
        if (needsResolve(item)) retryGrouped(Collections.singletonList(item), true);
        else directResume(item);
    }

    /**
     * 全部开始（调用方按页签给范围、按剧+集数升序）：暂停/排队/下载中按序直接入队，
     * 失败/取消/占位按剧分组走一次解析队列（不再一集一个批次+一集一个提示），
     * 解析队列即时解析、轮到自动下载。已完成可播的跳过。
     */
    public static int startAll(List<Download> items) {
        if (items == null) return 0;
        int count = 0;
        Set<String> seen = new HashSet<>();
        List<Download> toResolve = new ArrayList<>();
        for (Download item : items) {
            if (item == null || !seen.add(item.getId())) continue;
            Download fresh = Download.find(item.getId());
            if (fresh == null || (fresh.isDone() && isOfflinePlayable(fresh))) continue;
            FileDownloadEngine.clearAutoRetry(fresh.getId());
            FileDownloadEngine.clearPaused(fresh.getId());
            if (needsResolve(fresh)) toResolve.add(fresh);
            else directResume(fresh);
            count++;
        }
        if (!toResolve.isEmpty()) {
            retryGrouped(toResolve, false);
            Notify.show(R.string.download_retry_resolving);
        }
        return count;
    }

    /**
     * 打开下载页时恢复排队孤儿：等解析的占位（App 被杀后解析队列已丢）重新进解析队列，
     * DASH 排队/下载中但 Media3 索引里没有/被停住的重新入队。已暂停/失败不自动复活。
     */
    public static void restoreQueued() {
        List<Download> placeholders = new ArrayList<>();
        for (Download item : getAll()) {
            if (!item.isActive()) continue;
            if (TextUtils.isEmpty(item.getResolvedUrl())) {
                if (!BatchDownloadResolver.isPending(item.getId())) placeholders.add(item);
            } else if (isDash(item)) {
                androidx.media3.exoplayer.offline.Download media3 = OfflineDownloadManager.getDownload(item.getId());
                if (media3 == null) OfflineDownloadManager.enqueue(item);
                else if (media3.state == androidx.media3.exoplayer.offline.Download.STATE_STOPPED
                        && media3.stopReason == androidx.media3.exoplayer.offline.Download.STOP_REASON_NONE) {
                    OfflineDownloadManager.resume(item.getId());
                }
            }
        }
        if (!placeholders.isEmpty()) retryGrouped(placeholders, false);
    }

    private static boolean needsResolve(Download item) {
        return item.isFailed() || item.getStatus() == Download.CANCELLED
                || TextUtils.isEmpty(item.getResolvedUrl())
                || (item.isDone() && !isOfflinePlayable(item));
    }

    /** 直接续传：同步置排队再入队，单集与全部开始共用同一条路径、同一状态变化。 */
    private static void directResume(Download item) {
        Download row = Download.find(item.getId());
        if (row == null || row.isDone()) return;
        if (row.getStatus() != Download.DOWNLOADING) {
            row.setStatus(Download.QUEUED);
            row.setFailureReason(null);
            row.save();
        }
        registerHeaders(row.getResolvedUrl(), parseHeaders(row.getHeadersJson()));
        if (isDash(row)) {
            // 只清 stopReason 时索引里没有这条下载就是空操作、永远排队；没有就重建请求。
            if (OfflineDownloadManager.getDownload(row.getId()) == null) OfflineDownloadManager.enqueue(row);
            else OfflineDownloadManager.resume(row.getId());
        } else {
            FileDownloadEngine.resume(row);
        }
    }

    /**
     * 失败/占位集重新解析：按 historyKey+线路分组，一组一个解析批次、组内保持传入集序。
     * 解析队列受理时即把状态置排队（见 BatchDownloadResolver.prepare），界面立刻有反应；
     * 历史已删时有旧直链就用旧直链直接入队，没有直链才保持失败并写明原因。
     */
    private static void retryGrouped(List<Download> items, boolean notify) {
        Map<String, List<Download>> groups = new LinkedHashMap<>();
        for (Download item : items) {
            String key = (item.getHistoryKey() == null ? "" : item.getHistoryKey())
                    + "|" + (item.getFlagName() == null ? "" : item.getFlagName());
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(item);
        }
        for (List<Download> group : groups.values()) {
            Download first = group.get(0);
            History history = TextUtils.isEmpty(first.getHistoryKey()) ? null : History.find(first.getHistoryKey());
            if (history == null) {
                for (Download item : group) fallbackResume(item, notify);
                continue;
            }
            String flagName = !TextUtils.isEmpty(first.getFlagName()) ? first.getFlagName() : history.getVodFlag();
            List<Episode> episodes = new ArrayList<>();
            for (Download item : group) {
                if (!TextUtils.isEmpty(item.getEpisodeUrl())) {
                    episodes.add(Episode.create(item.getEpisodeName(), item.getEpisodeUrl()));
                } else {
                    fallbackResume(item, notify);
                }
            }
            if (episodes.isEmpty()) continue;
            boolean started = BatchDownloadResolver.start(App.get(), history, history.getSiteKey(), flagName, episodes,
                    notify ? (added, failed) -> {
                        if (failed > 0) Notify.show(R.string.download_retry_fail);
                    } : null);
            if (!started) {
                for (Download item : group) fallbackResume(item, notify);
            } else if (notify) {
                Notify.show(R.string.download_retry_resolving);
            }
        }
    }

    private static void fallbackResume(Download item, boolean notify) {
        Download row = Download.find(item.getId());
        if (row == null) return;
        if (TextUtils.isEmpty(row.getResolvedUrl())) {
            row.setStatus(Download.FAILED);
            row.setFailureReason("解析失败");
            row.save();
            if (notify) Notify.show(R.string.download_retry_fail);
            return;
        }
        directResume(row);
    }

    /**
     * 整集自动重新解析（引擎直链失效/停滞时调用）：静默走单集解析队列换新直链再入队，
     * 已下分片保留续传。记录已被删/已完成/已暂停/已被用户手动恢复（非 FAILED）时不复活；
     * 无法重新解析（历史已删）或解析失败时标 FAILED 并写清原因。不弹提示，避免整批刷屏。
     */
    static boolean autoReResolve(String downloadId, String reason) {
        if (TextUtils.isEmpty(downloadId)) return false;
        Download item = Download.find(downloadId);
        if (item == null || item.isDone() || item.isPaused() || item.isActive()) return false;
        if (FileDownloadEngine.isPaused(downloadId)) return false;
        History history = TextUtils.isEmpty(item.getHistoryKey()) ? null : History.find(item.getHistoryKey());
        if (history == null || TextUtils.isEmpty(item.getEpisodeUrl())) {
            item.setStatus(Download.FAILED);
            item.setFailureReason(reason);
            item.save();
            return false;
        }
        String flagName = !TextUtils.isEmpty(item.getFlagName()) ? item.getFlagName() : history.getVodFlag();
        Episode episode = Episode.create(item.getEpisodeName(), item.getEpisodeUrl());
        boolean started = BatchDownloadResolver.start(App.get(), history, history.getSiteKey(), flagName,
                Collections.singletonList(episode), (added, failed) -> {
                    if (failed <= 0) return;
                    Download row = Download.find(downloadId);
                    if (row != null && row.isFailed()) {
                        row.setFailureReason(reason + "，重新解析失败");
                        row.save();
                    }
                }, true);
        if (!started) {
            Download row = Download.find(downloadId);
            if (row != null && row.isFailed()) {
                row.setFailureReason(reason);
                row.save();
            }
        }
        return started;
    }

    /**
     * 删除下载。默认（isAutoCleanup 开）从 Media3 移除（删缓存）并删 Room 行；
     * isAutoCleanup 关时只删 Room 行、保留 Media3 索引和已缓存的数据（之后重新入队可直接复用缓存），
     * 这是因为 Media3 的 removeDownload 删缓存是整体行为、没有“只删索引不删缓存”的接口。
     */
    public static void remove(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        // 先打删除墓碑再删 Room 行：文件删除是异步的，期间恢复扫描看到残留文件
        // 不能把已删记录复活，meta 补写也不能把目录/旁车文件再建出来。
        DownloadRecovery.markDeleting(downloadId);
        DownloadPositions.remove(downloadId);
        FileDownloadEngine.clearAutoRetry(downloadId);
        Download item = Download.find(downloadId);
        if (item != null) unregisterHeaders(item.getResolvedUrl());
        // Room 行同步删（已 allowMainThreadQueries）：异步删时用户删完立刻重新下载，
        // 会撞上还没删掉的旧记录被拦下，随后旧行被删、下载页什么都没有。
        if (item != null) item.delete();
        // 两边都清（容错）：本地文件目录/单文件 + Media3 缓存记录（旧缓存下载/DASH）。
        // 删文件可能等工作线程退出，放后台线程避免卡 UI。
        String localPath = item != null ? item.getLocalPath() : null;
        Task.execute(() -> FileDownloadEngine.cancelAndDelete(downloadId, localPath));
        OfflineDownloadManager.remove(downloadId);
    }

    public static void remove(Download item) {
        if (item == null) return;
        remove(item.getId());
    }

    // ------------------------- 请求头表（供 OfflineDownloadManager 的拦截器用） -------------------------

    static void registerHeaders(String resolvedUrl, Map<String, String> headers) {
        if (TextUtils.isEmpty(resolvedUrl) || headers == null || headers.isEmpty()) return;
        HEADERS.put(resolvedUrl, new LinkedHashMap<>(headers));
    }

    static void unregisterHeaders(String resolvedUrl) {
        if (!TextUtils.isEmpty(resolvedUrl)) HEADERS.remove(resolvedUrl);
    }

    /** 查某条请求 URL 该补的 headers：先精确匹配，再按 host 匹配（HLS 分片地址和 m3u8 不同 URL、同 host）。 */
    @Nullable
    static Map<String, String> headersFor(String url) {
        if (TextUtils.isEmpty(url)) return null;
        Map<String, String> headers = findHeaders(url);
        if (headers != null) return headers;
        ensureHeadersRestored();
        return findHeaders(url);
    }

    @Nullable
    private static Map<String, String> findHeaders(String url) {
        Map<String, String> exact = HEADERS.get(url);
        if (exact != null && !exact.isEmpty()) return exact;
        for (Map.Entry<String, Map<String, String>> entry : HEADERS.entrySet()) {
            if (!entry.getValue().isEmpty() && sameHost(entry.getKey(), url)) return entry.getValue();
        }
        // DASH（哔哩等）清单在本地代理（127.0.0.1），分片在 CDN 域名上，host 对不上；
        // 分片请求也要带清单那份 headers（Referer / UA），否则 CDN 直接 403。
        // 播放侧是把 headers 套到该次播放的全部请求上，这里对应地把本地代理清单的
        // headers 兜底给对不上 host 的请求。Referer/UA 不是凭据，误套到别的下载也无害。
        if (!isLocalProxyUrl(url)) {
            for (Map.Entry<String, Map<String, String>> entry : HEADERS.entrySet()) {
                if (!entry.getValue().isEmpty() && isLocalProxyUrl(entry.getKey())) return entry.getValue();
            }
        }
        // HLS 同理：清单和分片经常不在同一 host（CDN 分片域名），只按 host 匹配时
        // 分片拿不到 Referer/UA 会 403，表现为下了一部分就失败。最后兜底：任一已登记
        // 的 headers 都套上（默认同时只下 1 个，误套无害，理由同上）。
        for (Map.Entry<String, Map<String, String>> entry : HEADERS.entrySet()) {
            if (!entry.getValue().isEmpty()) return entry.getValue();
        }
        return null;
    }

    private static boolean isLocalProxyUrl(String url) {
        try {
            HttpUrl parsed = HttpUrl.parse(url);
            if (parsed == null) return false;
            String host = parsed.host();
            return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean sameHost(String a, String b) {
        try {
            HttpUrl urlA = HttpUrl.parse(a);
            HttpUrl urlB = HttpUrl.parse(b);
            if (urlA == null || urlB == null) return false;
            return urlA.host().equals(urlB.host()) && urlA.port() == urlB.port();
        } catch (Exception e) {
            return false;
        }
    }

    /** 把 Room 里所有带 headersJson 的记录恢复到头表（只恢复一次；App 重启后续传用）。 */
    static void ensureHeadersRestored() {
        if (!HEADERS_RESTORED.compareAndSet(false, true)) return;
        for (Download item : Download.getAll()) {
            registerHeaders(item.getResolvedUrl(), parseHeaders(item.getHeadersJson()));
        }
    }

    /** 解析 Download.headersJson，非法 / 为空返回空表。 */
    public static Map<String, String> parseHeaders(String headersJson) {
        if (TextUtils.isEmpty(headersJson)) return new java.util.HashMap<>();
        try {
            Map<String, String> map = App.gson().fromJson(headersJson, new TypeToken<Map<String, String>>() {
            }.getType());
            return map == null ? new java.util.HashMap<>() : new java.util.HashMap<>(map);
        } catch (Exception e) {
            return new java.util.HashMap<>();
        }
    }

    /**
     * 从集名提取集序号：第12集/EP12/12/第十二集；提不出返回 -1。
     * 批量入队排序、下载页分组内升序、重启恢复入队顺序共用这一份。
     */
    public static int episodeNumber(String name) {
        if (name == null) return -1;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*(\\d+)\\s*[集话期回]").matcher(name);
        if (m.find()) return parseIntSafe(m.group(1));
        m = java.util.regex.Pattern.compile("(?i)(?:EP|E)\\s*(\\d+)").matcher(name);
        if (m.find()) return parseIntSafe(m.group(1));
        m = java.util.regex.Pattern.compile("第\\s*([零一二三四五六七八九十百]+)\\s*[集话期回]").matcher(name);
        if (m.find()) return chineseNumber(m.group(1));
        // 纯数字集名（01 / 1）：整名就是集号。
        m = java.util.regex.Pattern.compile("^\\s*0*(\\d+)\\s*$").matcher(name);
        if (m.find()) return parseIntSafe(m.group(1));
        // 兜底取第一个数字，但跳过年份样的四位数（2024-01 取 1 不取 2024，
        // 否则不同年份同集/同年份不同集都会串）。只有一个四位数时仍用它排序。
        m = java.util.regex.Pattern.compile("\\d+").matcher(name);
        int first = -1;
        while (m.find()) {
            int value = parseIntSafe(m.group());
            if (first < 0) first = value;
            if (m.group().length() == 4 && value >= 1900 && value <= 2099) continue;
            return value;
        }
        return first;
    }

    private static int parseIntSafe(String text) {
        try {
            long value = Long.parseLong(text);
            return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 中文数字（一~九百九十九）转整数，解析不了返回 -1。 */
    private static int chineseNumber(String text) {
        int result = 0, digit = 0;
        for (char c : text.toCharArray()) {
            int value = "零一二三四五六七八九".indexOf(c);
            if (value >= 0) {
                digit = value;
            } else if (c == '十') {
                result += (digit == 0 ? 1 : digit) * 10;
                digit = 0;
            } else if (c == '百') {
                result += (digit == 0 ? 1 : digit) * 100;
                digit = 0;
            } else {
                return -1;
            }
        }
        return result + digit;
    }

    // ------------------------- 内部 -------------------------

    private static int unsupportedString(DownloadEligibility.Result result) {
        switch (result) {
            case LIVE:
                return R.string.download_unsupported_live;
            case DRM:
                return R.string.download_unsupported_drm;
            case UNSUPPORTED_FORMAT:
                return R.string.download_unsupported_format;
            case EMPTY_URL:
            case UNSUPPORTED_SCHEME:
            default:
                return R.string.download_unsupported;
        }
    }

    /** 仅 WiFi 开关用：当前是否连着 WiFi。注意有线（以太网）不算 WiFi，开了开关的电视有线用户会下不了。 */
    private static boolean isWifiConnected(Context context) {
        if (context == null) return false;
        try {
            ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager == null) return false;
            Network network = manager.getActiveNetwork();
            if (network == null) return false;
            NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
            return capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Media3 -&gt; Room 进度同步。回调跑在创建 DownloadManager 的线程（主线程），
     * Room 写一律走 Task.executeSerial。
     * 进行中的进度 1 秒最多同步一次（onDownloadChanged 下发很频繁），终态（完成 / 失败）立即同步。
     */
    @OptIn(markerClass = UnstableApi.class)
    public static final class ProgressListener implements DownloadManager.Listener {

        private static final long SYNC_THROTTLE_MS = 1000;

        private final ConcurrentHashMap<String, Long> lastSyncMs = new ConcurrentHashMap<>();

        @Override
        public void onDownloadChanged(DownloadManager manager, androidx.media3.exoplayer.offline.Download download, @Nullable Exception finalException) {
            // 失败时把 Media3 的原因记到 logcat 并存进 Room（界面展示），
            // 否则界面只看到“下载失败”、看不到为什么失败。
            if (download.state == androidx.media3.exoplayer.offline.Download.STATE_FAILED && finalException != null) {
                android.util.Log.w("DownloadCenter", "download failed: " + download.request.id + " url=" + download.request.uri, finalException);
            }
            syncDownload(download, finalException);
        }

        @Override
        public void onDownloadRemoved(DownloadManager manager, androidx.media3.exoplayer.offline.Download download) {
            // Room 行由 DownloadCenter.remove() 同步删，这里不再异步删：
            // 异步回调可能在用户删完立刻重新下载后才跑，把同 id 的新记录误删。
            // enqueueInternal 清旧 Media3 记录时也会触发这里，同样不能删刚入队的行。
        }

        private void syncDownload(androidx.media3.exoplayer.offline.Download download, @Nullable Exception finalException) {
            String id = download.request.id;
            boolean terminal = download.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED
                    || download.state == androidx.media3.exoplayer.offline.Download.STATE_FAILED;
            if (!terminal) {
                long now = SystemClock.uptimeMillis();
                Long last = lastSyncMs.get(id);
                if (last != null && now - last < SYNC_THROTTLE_MS) return;
                lastSyncMs.put(id, now);
            } else {
                lastSyncMs.remove(id);
            }
            Task.executeSerial(() -> {
                Download item = Download.find(id);
                if (item == null) return;
                // 同 id 记录已被删后重建（直链不同）：旧 Media3 状态不要覆盖新记录。
                if (download.request.uri != null
                        && !download.request.uri.toString().equals(item.getResolvedUrl())) return;
                // 本地文件引擎正在下的条目状态以引擎写 Room 为准，Media3 残留记录不要覆盖。
                if (FileDownloadEngine.isActive(id)) return;
                // 非 DASH 以 Room/文件引擎为准，旧 Media3 残留状态不能把暂停/排队打回失败等。
                if (!isDash(item)) return;
                // 用户暂停意图优先：service 还没应用 stopReason 时的回调不能把暂停顶回排队/下载中。
                if (item.isPaused()
                        && download.state != androidx.media3.exoplayer.offline.Download.STATE_COMPLETED) return;
                // 已进重新解析队列（状态已置排队）时旧请求的失败回调不能再打回失败。
                if (BatchDownloadResolver.isPending(id)
                        && download.state == androidx.media3.exoplayer.offline.Download.STATE_FAILED) return;
                item.setDownloadedBytes(download.getBytesDownloaded());
                item.setTotalBytes(download.contentLength);
                switch (download.state) {
                    case androidx.media3.exoplayer.offline.Download.STATE_QUEUED:
                        item.setStatus(Download.QUEUED);
                        break;
                    case androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING:
                        item.setStatus(Download.DOWNLOADING);
                        item.setFailureReason(null);
                        break;
                    case androidx.media3.exoplayer.offline.Download.STATE_STOPPED:
                        // stopReason != 0 是我们主动 pause 的，否则视为排队等待。
                        item.setStatus(download.stopReason != androidx.media3.exoplayer.offline.Download.STOP_REASON_NONE ? Download.PAUSED : Download.QUEUED);
                        break;
                    case androidx.media3.exoplayer.offline.Download.STATE_COMPLETED:
                        item.setStatus(Download.DONE);
                        item.setFailureReason(null);
                        if (item.getTotalBytes() > 0) item.setDownloadedBytes(item.getTotalBytes());
                        break;
                    case androidx.media3.exoplayer.offline.Download.STATE_FAILED:
                        item.setStatus(Download.FAILED);
                        item.setFailureReason(shortReason(finalException));
                        break;
                    default:
                        // STATE_REMOVING / STATE_RESTARTING：不动，等 remove / 重建。
                        return;
                }
                item.save();
                // DASH 排队久了清单/分片地址过期同样自动重新解析（计数与文件引擎共用上限），
                // 不让排队等待的集直接进错误页等手动重试。
                if (download.state == androidx.media3.exoplayer.offline.Download.STATE_FAILED
                        && !FileDownloadEngine.isPaused(id)
                        && FileDownloadEngine.claimAutoReResolve(id)) {
                    autoReResolve(id, shortReason(finalException));
                }
            });
        }

        /** 把失败异常压成一行短原因给界面看（如 HTTP 403、连接超时），完整堆栈在 logcat。 */
        static String shortReason(@Nullable Exception error) {
            if (error == null) return "未知错误";
            Throwable cause = error;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            String name = cause.getClass().getSimpleName();
            String message = cause.getMessage();
            if ("InvalidResponseCodeException".equals(name)) {
                // Media3 的 message 形如 "Response code: 403"，提取状态码即可。
                if (message != null) {
                    java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(\\d{3})").matcher(message);
                    if (matcher.find()) return "HTTP " + matcher.group(1);
                }
                return "服务器拒绝请求";
            }
            if ("UnknownHostException".equals(name)) return "网络无法连接";
            if ("SocketTimeoutException".equals(name) || "ConnectException".equals(name)) return "连接超时";
            if ("SSLException".equals(name) || "SSLHandshakeException".equals(name)) return "安全连接失败";
            String text = TextUtils.isEmpty(message) ? name : name + "：" + message;
            return text.length() > 80 ? text.substring(0, 80) + "…" : text;
        }
    }
}
