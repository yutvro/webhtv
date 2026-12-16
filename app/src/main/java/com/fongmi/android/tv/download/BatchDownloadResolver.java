package com.fongmi.android.tv.download;

import android.content.Context;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.download.DownloadEligibility.Probed;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.player.ParseJob;
import com.fongmi.android.tv.utils.Task;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 批量下载的串行解析队列（应用级单例，不绑 Activity 生命周期）。
 *
 * <p>每集都要现解析直链：后台线程调 {@code SiteApi.playerContent}，解析型源再在主线程跑一次
 * {@link ParseJob}（WebView 嗅探必须在主线程，且一次只能一个，所以全程串行，禁止并行）。
 * 每集解析成功后立即入队（签名直链有时效，不要等全部解析完再批量入队）；解析失败先短暂延时
 * 重试一次，仍失败把该集记录标记 FAILED 并写原因，继续下一集，最后回调汇总。</p>
 *
 * <p>点下批量时先给每集建占位记录（QUEUED、resolvedUrl 为空），下载页立刻能看到全部集数，
 * 不会只看到解析成功的那几集像“停了”。上一批没跑完时新一批排队等候、自动接着跑，
 * 不再直接丢弃；同一集已在解析队列里时防重跳过，不重复排队。</p>
 *
 * <p>webhtv 适配：webhtv 的 {@code SiteApi.playerContent} 没有 5.9.3 的 boolean builtin 重载
 * （四参版是 int playerType），所以这里直接调三参版；Result 也没有 isUseParse()，用
 * shouldUseParse()。</p>
 */
public final class BatchDownloadResolver {

    /** ParseJob 自带超时（Constant.TIMEOUT_PARSE_DEF），这里再兜底一个更长的等待上限，避免队列卡死。 */
    private static final long PARSE_WAIT_SECONDS = 180;

    /** 解析失败重试前的延时，给解析服务限流留一点恢复时间。 */
    private static final long RETRY_DELAY_MS = 1500;

    private static final Object LOCK = new Object();
    private static final ArrayDeque<Batch> QUEUE = new ArrayDeque<>();
    /** 正在解析队列中（排队或解析中）的 downloadId，防同一集重复排队。 */
    private static final Set<String> PENDING = new HashSet<>();
    private static boolean running;

    public interface Callback {

        /** 在主线程回调：added 为已入队（含已下载 / 已在队中）的集数，failed 为解析失败的集数。 */
        void onFinished(int added, int failed);
    }

    private BatchDownloadResolver() {
    }

    public static boolean isRunning() {
        synchronized (LOCK) {
            return running || !QUEUE.isEmpty();
        }
    }

    /** 一集的工作项：占位记录归属与解析前状态决定失败时怎么写回。 */
    private static final class Item {
        final Episode episode;
        final String downloadId;
        /** 本批新建的占位记录（失败要标记 FAILED；解析中被用户删掉则不再复活）。 */
        final boolean ownPlaceholder;
        /** 解析前就是 FAILED/CANCELLED（重试路径，失败保持 FAILED 并更新原因）。 */
        final boolean wasFailed;
        /** 已下载/真在下载/已在解析队列：不解析，直接算已加入。 */
        final boolean skip;
        /** 入队时本就是暂停（用户手动批量点了它，允许恢复）；解析中途才被暂停则不要复活。 */
        final boolean wasPaused;

        Item(Episode episode, String downloadId, boolean ownPlaceholder, boolean wasFailed, boolean skip) {
            this(episode, downloadId, ownPlaceholder, wasFailed, skip, false);
        }

        Item(Episode episode, String downloadId, boolean ownPlaceholder, boolean wasFailed, boolean skip, boolean wasPaused) {
            this.episode = episode;
            this.downloadId = downloadId;
            this.ownPlaceholder = ownPlaceholder;
            this.wasFailed = wasFailed;
            this.skip = skip;
            this.wasPaused = wasPaused;
        }
    }

    private static final class Batch {
        final Context context;
        final History history;
        final String siteKey;
        final String flagName;
        final List<Item> items;
        final Callback callback;

        Batch(Context context, History history, String siteKey, String flagName, List<Item> items, Callback callback) {
            this.context = context;
            this.history = history;
            this.siteKey = siteKey;
            this.flagName = flagName;
            this.items = items;
            this.callback = callback;
        }
    }

    /**
     * 启动一个批量任务。episodes 里的集按传入顺序串行解析；context 只取 applicationContext，
     * 任务跑完前 Activity 退出也不中断。上一批未跑完时本批排队等候，返回 true 表示已受理
     *（占位记录已建好，下载页可见）；只有参数无效才返回 false。
     */
    public static boolean start(Context context, History history, String siteKey, String flagName, List<Episode> episodes, Callback callback) {
        if (history == null || episodes == null || episodes.isEmpty()) return false;
        Context appContext = context.getApplicationContext();
        List<Item> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Episode episode : episodes) {
            if (episode == null || TextUtils.isEmpty(episode.getUrl())) continue;
            String downloadId = DownloadCenter.downloadId(history.getKey(), episode.getUrl());
            if (!seen.add(downloadId)) {
                items.add(new Item(episode, downloadId, false, false, true));
                continue;
            }
            items.add(prepare(history, flagName, episode, downloadId));
        }
        if (items.isEmpty()) return false;
        Batch batch = new Batch(appContext, history, siteKey, flagName, items, callback);
        synchronized (LOCK) {
            QUEUE.offer(batch);
        }
        pump();
        return true;
    }

    /**
     * 建占位记录并判定这一集怎么处理。已下载/真在下载（有直链的活跃记录）跳过解析；
     * 已有 FAILED 记录保持 FAILED（重试路径，下载页一直可见，成功入队后变排队）；
     * 没有记录时新建 QUEUED 占位（resolvedUrl 为空），下载页立刻可见。
     */
    private static Item prepare(History history, String flagName, Episode episode, String downloadId) {
        synchronized (LOCK) {
            if (PENDING.contains(downloadId)) return new Item(episode, downloadId, false, false, true);
            Download existing = DownloadCenter.find(history.getKey(), episode.getUrl());
            // 跨线路已下载同一集也跳过，不重复下；已完成但文件丢失的走重试补回。
            if (DownloadCenter.isDownloadedForEpisode(history.getKey(), history.getVodName(), episode.getName(), episode.getUrl())) {
                return new Item(episode, downloadId, false, false, true);
            }
            if (existing != null && existing.isActive() && !TextUtils.isEmpty(existing.getResolvedUrl())) {
                return new Item(episode, downloadId, false, false, true);
            }
            if (existing != null && existing.isActive() && TextUtils.isEmpty(existing.getResolvedUrl())) {
                // 上一批留下的占位但不在解析队列（如 App 重启后）：本批接管它。
                PENDING.add(downloadId);
                return new Item(episode, downloadId, true, false, false);
            }
            // 已有记录（旧版本无封面）顺手补封面，下载页立刻有缩略图。
            if (existing != null && TextUtils.isEmpty(existing.getVodPic()) && !TextUtils.isEmpty(history.getVodPic())) {
                existing.setVodPic(history.getVodPic());
                existing.save();
            }
            boolean wasFailed = existing != null && (existing.isFailed() || existing.getStatus() == Download.CANCELLED
                    || (existing.isDone() && !DownloadCenter.isOfflinePlayable(existing)));
            boolean wasPaused = existing != null && existing.isPaused();
            if (existing == null) {
                Download placeholder = new Download();
                placeholder.setId(downloadId);
                placeholder.setHistoryKey(history.getKey());
                placeholder.setVodName(history.getVodName());
                // 占位记录也存封面，解析还没轮到时下载页就能显示缩略图。
                if (!TextUtils.isEmpty(history.getVodPic())) placeholder.setVodPic(history.getVodPic());
                placeholder.setEpisodeName(episode.getName());
                placeholder.setEpisodeUrl(episode.getUrl());
                placeholder.setResolvedUrl("");
                placeholder.setHeadersJson("");
                placeholder.setLocalPath("");
                placeholder.setTotalBytes(-1);
                placeholder.setDownloadedBytes(0);
                placeholder.setPercent(-1);
                placeholder.setStatus(Download.QUEUED);
                placeholder.setCreateTime(System.currentTimeMillis());
                if (!TextUtils.isEmpty(flagName)) placeholder.setFlagName(flagName);
                placeholder.save();
            }
            PENDING.add(downloadId);
            return new Item(episode, downloadId, existing == null, wasFailed, false, wasPaused);
        }
    }

    private static void pump() {
        Batch batch;
        synchronized (LOCK) {
            if (running) return;
            batch = QUEUE.poll();
            if (batch == null) return;
            running = true;
        }
        Task.execute(() -> runBatch(batch));
    }

    private static void runBatch(Batch batch) {
        int added = 0;
        int failed = 0;
        try {
            for (Item item : batch.items) {
                try {
                    if (item.skip || resolveAndEnqueue(batch, item)) added++;
                    else failed++;
                } finally {
                    if (!item.skip) {
                        synchronized (LOCK) {
                            PENDING.remove(item.downloadId);
                        }
                    }
                }
            }
        } finally {
            synchronized (LOCK) {
                running = false;
            }
            int done = added;
            int fail = failed;
            App.post(() -> {
                if (batch.callback != null) batch.callback.onFinished(done, fail);
            });
            pump();
        }
    }

    private enum Outcome {SUCCESS, RETRYABLE, FAILED}

    /** 解析中途被用户删除/暂停：不要再解析或入队复活它（入队时本就暂停的手动批量除外）。 */
    private static boolean stoppedByUser(Item item) {
        Download row = Download.find(item.downloadId);
        if (row == null) return true;
        if (item.wasPaused) return false;
        return row.isPaused() || FileDownloadEngine.isPaused(item.downloadId);
    }

    /** 解析一集并入队：解析失败延时重试一次；最终失败把占位/失败记录标记 FAILED。 */
    private static boolean resolveAndEnqueue(Batch batch, Item item) {
        if (stoppedByUser(item)) return false;
        Outcome outcome = resolveOnce(batch, item);
        if (outcome == Outcome.RETRYABLE) {
            try {
                Thread.sleep(RETRY_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // 重试前再确认：被用户删掉/暂停就别再解析复活它。
            if (stoppedByUser(item)) return false;
            outcome = resolveOnce(batch, item);
        }
        if (outcome == Outcome.SUCCESS) return true;
        markFailed(item, outcome == Outcome.RETRYABLE ? "解析失败" : "格式不支持或解析失败");
        return false;
    }

    private static Outcome resolveOnce(Batch batch, Item item) {
        History history = batch.history;
        Episode episode = item.episode;
        String historyKey = history.getKey();
        // 占位记录本身是 QUEUED，isDownloading 已对空直链占位放行，不会被自己拦。
        if (DownloadCenter.isDownloadedForEpisode(historyKey, history.getVodName(), episode.getName(), episode.getUrl())
                || DownloadCenter.isDownloading(historyKey, episode.getUrl())) return Outcome.SUCCESS;
        Result result;
        try {
            result = SiteApi.playerContent(batch.siteKey, batch.flagName, episode.getUrl());
        } catch (Exception e) {
            return Outcome.RETRYABLE;
        }
        if (result == null || TextUtils.isEmpty(result.getRealUrl())) return Outcome.RETRYABLE;
        if (result.getDrm() != null) return Outcome.FAILED;
        String format = result.getFormat();
        // DASH（哔哩等）爬虫给的已经是可播清单（本地代理 MPD），不要再送 ParseJob 解析——
        // 解析服务处理不了 MPD，必然失败并被记成“解析失败”。直接按清单入队，
        // DashDownloader 会下清单 + 音视频分片。
        if (DownloadEligibility.isDash(result.getRealUrl(), format)) {
            String resolvedUrl = result.getUrl().v();
            if (TextUtils.isEmpty(resolvedUrl)) resolvedUrl = result.getRealUrl();
            return enqueueResolved(batch, item, resolvedUrl, result.getHeader(), format)
                    ? Outcome.SUCCESS : Outcome.FAILED;
        }
        if (result.needParse() || result.shouldUseParse()) {
            Resolved resolved = parseWithJob(result);
            if (resolved == null) {
                // 解析失败时沿用播放器的兜底：爬虫给的已经是直链就直接用它。
                if (DownloadEligibility.check(result.getRealUrl(), format, false, false) == DownloadEligibility.Result.SUPPORTED) {
                    return enqueueResolved(batch, item, result.getRealUrl(), result.getHeader(), format)
                            ? Outcome.SUCCESS : Outcome.FAILED;
                }
                return Outcome.RETRYABLE;
            }
            return enqueueResolved(batch, item, resolved.url, resolved.headers, format)
                    ? Outcome.SUCCESS : Outcome.FAILED;
        }
        String resolvedUrl = result.getUrl().v();
        if (TextUtils.isEmpty(resolvedUrl)) resolvedUrl = result.getRealUrl();
        return enqueueResolved(batch, item, resolvedUrl, result.getHeader(), format)
                ? Outcome.SUCCESS : Outcome.FAILED;
    }

    /** 快路径支持的直接入队；UNSUPPORTED_FORMAT 时走探测分支；其余结果算失败。 */
    private static boolean enqueueResolved(Batch batch, Item item, String resolvedUrl, Map<String, String> headers, String format) {
        // 解析期间被用户删掉/暂停：不要把已删/已暂停的集又下回来（enqueueInternal 会重建记录）。
        if (stoppedByUser(item)) return false;
        DownloadEligibility.Result eligible = DownloadCenter.canDownload(resolvedUrl, format, false, false);
        if (eligible == DownloadEligibility.Result.SUPPORTED) {
            return DownloadCenter.enqueueQuiet(batch.context, batch.history, item.episode, resolvedUrl, headers, format, null, batch.flagName);
        }
        if (eligible == DownloadEligibility.Result.UNSUPPORTED_FORMAT) {
            Probed probed = DownloadCenter.probe(resolvedUrl, headers);
            if (!probed.allowed) return false;
            return DownloadCenter.enqueueQuiet(batch.context, batch.history, item.episode, resolvedUrl, headers, format, probed.mimeType, batch.flagName);
        }
        return false;
    }

    /** 最终失败写回：占位/原失败记录标 FAILED+原因；暂停中的记录不改状态；记录已被删则不复活。 */
    private static void markFailed(Item item, String reason) {
        if (!item.ownPlaceholder && !item.wasFailed) return;
        Download row = Download.find(item.downloadId);
        if (row == null || (row.isDone() && DownloadCenter.isOfflinePlayable(row))) return;
        if (!item.wasPaused && (row.isPaused() || FileDownloadEngine.isPaused(item.downloadId))) return;
        if (row.isActive() && !TextUtils.isEmpty(row.getResolvedUrl())) return;
        row.setStatus(Download.FAILED);
        row.setFailureReason(reason);
        row.save();
    }

    /** 一集的解析结果（直链 + 请求头）。 */
    private static final class Resolved {

        final String url;
        final Map<String, String> headers;

        Resolved(String url, Map<String, String> headers) {
            this.url = url;
            this.headers = headers;
        }
    }

    /**
     * 在后台线程调 ParseJob 并等它在主线程回调。ParseJob 内部会把 WebView 解析 post 到主线程，
     * 这里只负责串行等待（一个 CountDownLatch 等一集）。finally 的 stop 在后台线程调用，
     * ParseJob.stop 已做线程安全+幂等，不会再因 WebView 线程检查崩溃。
     */
    private static Resolved parseWithJob(Result result) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Resolved> resolved = new AtomicReference<>();
        ParseJob job = ParseJob.create(new ParseCallback() {
            @Override
            public void onParseSuccess(Map<String, String> headers, String url, String from) {
                if (!TextUtils.isEmpty(url)) resolved.set(new Resolved(url, headers));
                latch.countDown();
            }

            @Override
            public void onParseError() {
                latch.countDown();
            }
        });
        job.start(result, result.shouldUseParse());
        try {
            latch.await(PARSE_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            job.stop();
        }
        return resolved.get();
    }
}
