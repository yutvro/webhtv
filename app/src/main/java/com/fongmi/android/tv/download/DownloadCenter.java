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

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
        // 批量下载的占位记录（排队中但直链还没解析出来）不算真在下载，
        // 否则解析成功入队时会被自己的占位记录拦下。
        if (item.isActive() && !TextUtils.isEmpty(item.getResolvedUrl())) return true;
        if (FileDownloadEngine.isActive(item.getId())) return true;
        // Room 可能滞后（listener 还没同步），再以 Media3 索引为准兜底。
        androidx.media3.exoplayer.offline.Download media3 = OfflineDownloadManager.getDownload(item.getId());
        return media3 != null && (media3.state == androidx.media3.exoplayer.offline.Download.STATE_QUEUED
                || media3.state == androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING);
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
        enqueueInternal(context, history, episode, resolvedUrl, headers, format, null, flagName, true, true, true);
    }

    /**
     * 探测后的入队：resolvedUrl 已由 {@link #probe(String, Map)} 判定为可下载，不再走快路径
     * 的扩展名 / format 校验；探测到的 mime 会持久化到 {@link Download#mimeType}，
     * App 重启后续传时 {@link OfflineDownloadManager} 仍能用它建正确的 DownloadRequest。
     */
    public static void enqueue(Context context, History history, Episode episode, String resolvedUrl, Map<String, String> headers, String format, @Nullable String probedMimeType, @Nullable String flagName) {
        enqueueInternal(context, history, episode, resolvedUrl, headers, format, probedMimeType, flagName, false, true, true);
    }

    /**
     * 批量下载用的静默入队：调用方（{@link BatchDownloadResolver}）已做过可行性判定
     * （快路径或探测）和仅 WiFi 检查，这里不再弹任何提示、不再重复检查；
     * 返回 true 表示已入队，false 表示跳过（已下载 / 已在队中 / 已存在等）。
     */
    static boolean enqueueQuiet(Context context, History history, Episode episode, String resolvedUrl, Map<String, String> headers, String format, @Nullable String probedMimeType, @Nullable String flagName) {
        return enqueueInternal(context, history, episode, resolvedUrl, headers, format, probedMimeType, flagName, false, false, false);
    }

    private static boolean enqueueInternal(Context context, History history, Episode episode, String resolvedUrl, Map<String, String> headers, String format, @Nullable String probedMimeType, @Nullable String flagName, boolean checkEligibility, boolean checkWifi, boolean notify) {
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
        if (existing != null && existing.isDone()) {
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
            FileDownloadEngine.enqueue(item);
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

    /** 暂停：按类型分发（DASH 走 Media3 stopReason，本地文件引擎中断传输保留断点），Room 置 PAUSED。 */
    public static void pause(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        Download item = Download.find(downloadId);
        if (isDash(item)) OfflineDownloadManager.pause(downloadId);
        else FileDownloadEngine.pause(downloadId);
        Task.executeSerial(() -> {
            Download row = Download.find(downloadId);
            if (row != null && row.isActive()) {
                row.setStatus(Download.PAUSED);
                row.save();
            }
        });
    }

    /**
     * 继续：PAUSED 的清 stopReason 从断点恢复；FAILED / CANCELLED 是终态，清 stopReason 没用。
     * 失败重试优先重新解析一遍直链再入队——签名直链（夸克 / HLS 分片 token 等）过期后
     * 拿旧地址重试只会再失败一次；重新解析走批量解析队列（串行、含 ParseJob 兜底），
     * 解析成功后 enqueueInternal 会更新 resolvedUrl 并置排队中。解析队列忙 / 历史已删时
     * 退回旧行为：旧地址直接重新入队（Media3 按缓存断点续传）。
     */
    public static void resume(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        Download item = Download.find(downloadId);
        if (item == null) return;
        if (item.isDone()) return;
        FileDownloadEngine.clearAutoRetry(downloadId);
        FileDownloadEngine.clearPaused(downloadId);
        if (item.isFailed() || item.getStatus() == Download.CANCELLED
                || TextUtils.isEmpty(item.getResolvedUrl())) {
            // 直链为空的是批量占位（或解析中断留下的孤儿），没有地址可续传，重新解析。
            retryFailed(item);
            return;
        }
        if (isDash(item)) {
            OfflineDownloadManager.resume(downloadId);
            Task.executeSerial(() -> {
                Download row = Download.find(downloadId);
                if (row != null && row.isPaused()) {
                    row.setStatus(Download.QUEUED);
                    row.save();
                }
            });
        } else {
            FileDownloadEngine.resume(item);
        }
    }

    private static void retryFailed(Download item) {
        History history = TextUtils.isEmpty(item.getHistoryKey()) ? null : History.find(item.getHistoryKey());
        if (history != null && !TextUtils.isEmpty(item.getEpisodeUrl())) {
            String flagName = !TextUtils.isEmpty(item.getFlagName()) ? item.getFlagName() : history.getVodFlag();
            Episode episode = Episode.create(item.getEpisodeName(), item.getEpisodeUrl());
            // 解析完成前状态保持 FAILED（下载页可见），入队成功后自动变排队中；
            // 解析队列忙时本批排队等候，不再丢弃。
            boolean started = BatchDownloadResolver.start(App.get(), history, history.getSiteKey(), flagName, Collections.singletonList(episode), (added, failed) -> {
                if (failed > 0) Notify.show(R.string.download_retry_fail);
            });
            if (started) {
                Notify.show(R.string.download_retry_resolving);
                return;
            }
        }
        if (TextUtils.isEmpty(item.getResolvedUrl())) {
            // 没有直链又没法重新解析（历史已删）：保持失败并写明原因，不要假装排队。
            item.setStatus(Download.FAILED);
            item.setFailureReason("解析失败");
            item.save();
            Notify.show(R.string.download_retry_fail);
            return;
        }
        item.setStatus(Download.QUEUED);
        item.setFailureReason(null);
        item.setCreateTime(System.currentTimeMillis());
        item.save(); // 同步落库：异步保存时引擎线程可能先查不到记录而丢弃任务，状态永远排队
        DownloadRecovery.writeMetaAsync(item.getId());
        registerHeaders(item.getResolvedUrl(), parseHeaders(item.getHeadersJson()));
        if (isDash(item)) OfflineDownloadManager.enqueue(item);
        else FileDownloadEngine.enqueue(item);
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
                });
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
        m = java.util.regex.Pattern.compile("\\d+").matcher(name);
        if (m.find()) return parseIntSafe(m.group());
        return -1;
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
