package com.fongmi.android.tv.download;

import android.content.Context;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.download.DownloadEligibility.Probed;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.player.ParseJob;
import com.fongmi.android.tv.utils.Task;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 批量下载的串行解析队列（应用级单例，不绑 Activity 生命周期）。
 *
 * <p>每集都要现解析直链：后台线程调 {@code SiteApi.playerContent}，解析型源再在主线程跑一次
 * {@link ParseJob}（WebView 嗅探必须在主线程，且一次只能一个，所以全程串行，禁止并行）。
 * 每集解析成功后立即入队（签名直链有时效，不要等全部解析完再批量入队）；失败的集记数后继续
 * 下一集，最后回调汇总（已加入 N 集，M 集解析失败）。</p>
 *
 * <p>同一时间只跑一个批量任务：详情页关掉、切到别的剧再点全部下载时，第二次 start 直接返回 false。</p>
 *
 * <p>webhtv 适配：webhtv 的 {@code SiteApi.playerContent} 没有 5.9.3 的 boolean builtin 重载
 * （四参版是 int playerType），所以这里直接调三参版；Result 也没有 isUseParse()，用
 * shouldUseParse()。</p>
 */
public final class BatchDownloadResolver {

    /** ParseJob 自带超时（Constant.TIMEOUT_PARSE_DEF），这里再兜底一个更长的等待上限，避免队列卡死。 */
    private static final long PARSE_WAIT_SECONDS = 180;

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    public interface Callback {

        /** 在主线程回调：added 为已入队（含已下载 / 已在队中）的集数，failed 为解析失败的集数。 */
        void onFinished(int added, int failed);
    }

    private BatchDownloadResolver() {
    }

    public static boolean isRunning() {
        return RUNNING.get();
    }

    /**
     * 启动一个批量任务。episodes 里的集按传入顺序串行解析；context 只取 applicationContext，
     * 任务跑完前 Activity 退出也不中断。
     */
    public static boolean start(Context context, History history, String siteKey, String flagName, List<Episode> episodes, Callback callback) {
        if (history == null || episodes == null || episodes.isEmpty()) return false;
        if (!RUNNING.compareAndSet(false, true)) return false;
        Context appContext = context.getApplicationContext();
        Task.execute(() -> {
            int added = 0;
            int failed = 0;
            try {
                for (Episode episode : episodes) {
                    if (resolveAndEnqueue(appContext, history, siteKey, flagName, episode)) added++;
                    else failed++;
                }
            } finally {
                RUNNING.set(false);
            }
            int done = added;
            int fail = failed;
            App.post(() -> {
                if (callback != null) callback.onFinished(done, fail);
            });
        });
        return true;
    }

    /** 解析一集并入队：已下载 / 已在队中算成功；解析失败或格式不支持算失败。 */
    private static boolean resolveAndEnqueue(Context context, History history, String siteKey, String flagName, Episode episode) {
        String historyKey = history.getKey();
        if (DownloadCenter.isDownloaded(historyKey, episode.getUrl()) || DownloadCenter.isDownloading(historyKey, episode.getUrl())) return true;
        Result result;
        try {
            result = SiteApi.playerContent(siteKey, flagName, episode.getUrl());
        } catch (Exception e) {
            return false;
        }
        if (result == null || TextUtils.isEmpty(result.getRealUrl())) return false;
        boolean hasDrm = result.getDrm() != null;
        if (hasDrm) return false;
        String format = result.getFormat();
        // DASH（哔哩等）爬虫给的已经是可播清单（本地代理 MPD），不要再送 ParseJob 解析——
        // 解析服务处理不了 MPD，必然失败并被记成“解析失败”。直接按清单入队，
        // DashDownloader 会下清单 + 音视频分片。
        if (DownloadEligibility.isDash(result.getRealUrl(), format)) {
            String resolvedUrl = result.getUrl().v();
            if (TextUtils.isEmpty(resolvedUrl)) resolvedUrl = result.getRealUrl();
            return enqueueResolved(context, history, flagName, episode, resolvedUrl, result.getHeader(), format);
        }
        if (result.needParse() || result.shouldUseParse()) {
            Resolved resolved = parseWithJob(result);
            if (resolved == null) {
                // 解析失败时沿用播放器的兜底：爬虫给的已经是直链就直接用它。
                if (DownloadEligibility.check(result.getRealUrl(), format, false, false) == DownloadEligibility.Result.SUPPORTED) {
                    return enqueueResolved(context, history, flagName, episode, result.getRealUrl(), result.getHeader(), format);
                }
                return false;
            }
            return enqueueResolved(context, history, flagName, episode, resolved.url, resolved.headers, format);
        }
        String resolvedUrl = result.getUrl().v();
        if (TextUtils.isEmpty(resolvedUrl)) resolvedUrl = result.getRealUrl();
        return enqueueResolved(context, history, flagName, episode, resolvedUrl, result.getHeader(), format);
    }

    /** 快路径支持的直接入队；UNSUPPORTED_FORMAT 时走探测分支；其余结果算失败。 */
    private static boolean enqueueResolved(Context context, History history, String flagName, Episode episode, String resolvedUrl, Map<String, String> headers, String format) {
        DownloadEligibility.Result eligible = DownloadCenter.canDownload(resolvedUrl, format, false, false);
        if (eligible == DownloadEligibility.Result.SUPPORTED) {
            return DownloadCenter.enqueueQuiet(context, history, episode, resolvedUrl, headers, format, null, flagName);
        }
        if (eligible == DownloadEligibility.Result.UNSUPPORTED_FORMAT) {
            Probed probed = DownloadCenter.probe(resolvedUrl, headers);
            if (!probed.allowed) return false;
            return DownloadCenter.enqueueQuiet(context, history, episode, resolvedUrl, headers, format, probed.mimeType, flagName);
        }
        return false;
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
     * 这里只负责串行等待（一个 CountDownLatch 等一集）。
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
