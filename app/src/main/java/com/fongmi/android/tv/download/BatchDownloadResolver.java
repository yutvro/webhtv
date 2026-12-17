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
import com.fongmi.android.tv.setting.DownloadSetting;
import com.fongmi.android.tv.utils.Task;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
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
    /** 正在解析队列中（排队或解析中）的集，防同一集重复排队；保留 Item 以便暂停/重新开始改意图。 */
    private static final java.util.Map<String, Item> PENDING = new HashMap<>();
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

    static boolean isPending(String downloadId) {
        synchronized (LOCK) {
            return downloadId != null && PENDING.containsKey(downloadId);
        }
    }

    /** 用户暂停了还在解析队列里排队的集：轮到时跳过；再点开始时由 prepare 清除。 */
    static void onPaused(String downloadId) {
        synchronized (LOCK) {
            Item item = downloadId == null ? null : PENDING.get(downloadId);
            if (item != null) item.pausedByUser = true;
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
        /** 入队时本就是暂停（用户手动开始了它，允许恢复）；解析中途被暂停由 pausedByUser 标记。 */
        volatile boolean wasPaused;
        /** 解析排队期间用户点了暂停：轮到时跳过，不复活；用户再点开始时清除。 */
        volatile boolean pausedByUser;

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
        /** 自动重新解析（原已下载中/队首）：立刻解析且入队优先，不等解析队列容量。 */
        final boolean priority;

        Batch(Context context, History history, String siteKey, String flagName, List<Item> items, Callback callback, boolean priority) {
            this.context = context;
            this.history = history;
            this.siteKey = siteKey;
            this.flagName = flagName;
            this.items = items;
            this.callback = callback;
            this.priority = priority;
        }
    }

    /**
     * 启动一个批量任务。episodes 里的集按传入顺序串行解析；context 只取 applicationContext，
     * 任务跑完前 Activity 退出也不中断。上一批未跑完时本批排队等候，返回 true 表示已受理
     *（占位记录已建好，下载页可见）；只有参数无效才返回 false。
     */
    public static boolean start(Context context, History history, String siteKey, String flagName, List<Episode> episodes, Callback callback) {
        return start(context, history, siteKey, flagName, episodes, callback, false);
    }

    static boolean start(Context context, History history, String siteKey, String flagName, List<Episode> episodes, Callback callback, boolean priority) {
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
        Batch batch = new Batch(appContext, history, siteKey, flagName, items, callback, priority);
        synchronized (LOCK) {
            QUEUE.offer(batch);
        }
        pump();
        return true;
    }

    /**
     * 建占位记录并判定这一集怎么处理。已下载/真在下载跳过解析；
     * 已有 FAILED/PAUSED 记录受理即置 QUEUED（下载中页签排队，轮到即时解析入队）；
     * 没有记录时新建 QUEUED 占位（resolvedUrl 为空），下载页立刻可见。
     */
    private static Item prepare(History history, String flagName, Episode episode, String downloadId) {
        synchronized (LOCK) {
            Item pending = PENDING.get(downloadId);
            if (pending != null) {
                // 已在解析队列：这次 start 是用户重新点开始（或自动恢复）的意图，
                // 清掉之前的暂停标记并立刻显示排队，不能因为防重就把开始吞掉
                // （旧逻辑：暂停占位后点全部开始被防重跳过，原批次又因暂停跳过，永远暂停）。
                pending.pausedByUser = false;
                pending.wasPaused = true;
                Download row = Download.find(downloadId);
                if (row != null && (row.isPaused() || row.isFailed()
                        || row.getStatus() == Download.CANCELLED)) {
                    row.setStatus(Download.QUEUED);
                    row.setFailureReason(null);
                    row.save();
                }
                return new Item(episode, downloadId, false, false, true);
            }
            Download existing = DownloadCenter.find(history.getKey(), episode.getUrl());
            // 跨线路已下载同一集也跳过，不重复下；已完成但文件丢失的走重试补回。
            if (DownloadCenter.isDownloadedForEpisode(history.getKey(), history.getVodName(), episode.getName(), episode.getUrl())) {
                return new Item(episode, downloadId, false, false, true);
            }
            if (existing != null && DownloadCenter.isDownloading(history.getKey(), episode.getUrl())) {
                return new Item(episode, downloadId, false, false, true);
            }
            if (existing != null && existing.isActive() && TextUtils.isEmpty(existing.getResolvedUrl())) {
                // 上一批留下的占位但不在解析队列（如 App 重启后）：本批接管它。
                Item item = new Item(episode, downloadId, true, false, false);
                PENDING.put(downloadId, item);
                return item;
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
            } else {
                // 已受理进解析队列就立刻显示排队（下载中页签），不要等解析成功才动：
                // 失败集点全部开始后长时间还留在错误页，看起来像按钮没作用。
                existing.setStatus(Download.QUEUED);
                existing.setFailureReason(null);
                existing.save();
            }
            Item item = new Item(episode, downloadId, existing == null, wasFailed, false, wasPaused);
            PENDING.put(downloadId, item);
            return item;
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
                    if (!item.skip && !batch.priority) waitForCapacity(item);
                    if (item.skip || resolveAndEnqueue(batch, item)) added++;
                    else failed++;
                } finally {
                    if (!item.skip) {
                        synchronized (LOCK) {
                            if (PENDING.get(item.downloadId) == item) PENDING.remove(item.downloadId);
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

    /**
     * 即时解析：引擎里排队+下载中的集数达到并发+2 时先等，不提前把几十集直链
     * 全部解析出来排队过期。等待期间状态保持排队（占位/QUEUED），轮到自动解析入队；
     * 被用户暂停/删除则退出等待，由 stoppedByUser 跳过。自动重新解析走 priority 不等。
     */
    private static void waitForCapacity(Item item) {
        int lookahead = DownloadSetting.getMaxConcurrent() + 2;
        while (FileDownloadEngine.pendingCount() >= lookahead && !stoppedByUser(item)) {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            lookahead = DownloadSetting.getMaxConcurrent() + 2;
        }
    }

    private enum Outcome {SUCCESS, RETRYABLE, FAILED}

    /** 解析中途被用户删除/暂停：不要再解析或入队复活它（入队时本就暂停的手动批量除外）。 */
    private static boolean stoppedByUser(Item item) {
        Download row = Download.find(item.downloadId);
        if (row == null) return true;
        if (item.pausedByUser) return true;
        // wasPaused 只豁免入队前那次暂停；中途再暂停由 pausedByUser/状态变化捕获。
        if (item.wasPaused && row.isActive()) return false;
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
            return DownloadCenter.enqueueQuiet(batch.context, batch.history, item.episode, resolvedUrl, headers, format, null, batch.flagName, batch.priority);
        }
        if (eligible == DownloadEligibility.Result.UNSUPPORTED_FORMAT) {
            Probed probed = DownloadCenter.probe(resolvedUrl, headers);
            if (!probed.allowed) return false;
            return DownloadCenter.enqueueQuiet(batch.context, batch.history, item.episode, resolvedUrl, headers, format, probed.mimeType, batch.flagName, batch.priority);
        }
        return false;
    }

    /** 最终失败写回：占位/原失败记录标 FAILED+原因；暂停中的记录不改状态；记录已被删则不复活。 */
    private static void markFailed(Item item, String reason) {
        Download row = Download.find(item.downloadId);
        if (row == null || (row.isDone() && DownloadCenter.isOfflinePlayable(row))) return;
        if (item.pausedByUser || row.isPaused()) return;
        if (FileDownloadEngine.isActive(item.downloadId)) return;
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
