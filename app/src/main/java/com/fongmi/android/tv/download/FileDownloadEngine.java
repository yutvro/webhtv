package com.fongmi.android.tv.download;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.setting.DownloadSetting;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * OK影视式本地文件下载引擎：HLS 分片并行落盘（完成顺序不定，本地清单仍按原清单顺序）+ 生成本地 m3u8，
 * MP4/渐进式 Range 断点续传落盘。
 * 下载完成后 {@link Download#localPath} 指向本地文件，离线播放直接播本地文件，不再走网络地址/缓存。
 *
 * <p>目录布局（Path.tv() = /sdcard/TV）：</p>
 * <ul>
 *   <li>HLS：{@code TV/Download/<downloadId>/local.m3u8} + 同目录 seg_00000.ts…（密钥 key_0.bin、
 *   init 段 init_0.mp4；独立音频轨时另有 audio.m3u8 + aud_*.ts，local.m3u8 为本地主清单）。</li>
 *   <li>MP4：{@code TV/Download/<downloadId>.mp4}（扩展名按 URL/mime 保留 mkv 等）。</li>
 * </ul>
 *
 * <p>DASH 不走本引擎，继续走 Media3 缓存路线（{@link OfflineDownloadManager}），由
 * {@link DownloadCenter} 按类型分发。进度直接写 Room（status/downloadedBytes/totalBytes/percent），
 * 列表页刷新读 Room 即可。并发与仅 WiFi 遵守 {@link DownloadSetting}。</p>
 */
public final class FileDownloadEngine {

    private static final Object LOCK = new Object();
    private static final Deque<String> QUEUE = new LinkedList<>();
    /** 自动重新解析后优先入队的集（原已在队首/下载中，换新直链后不能排到队尾等过期）。 */
    private static final Set<String> PRIORITY = new HashSet<>();
    private static final Set<String> ACTIVE = new HashSet<>();
    private static final Map<String, TaskState> STATES = new ConcurrentHashMap<>();
    /** HLS 分片进度登记（id -> {已下分片, 总分片}），下载列表显示「第N个，共M个」用；暂停保留，删除清除。 */
    private static final Map<String, int[]> SEGMENT_INFO = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "file-download-scheduler");
        thread.setDaemon(true);
        return thread;
    });
    private static boolean wifiRetryScheduled;
    private static boolean watchdogStarted;
    private static volatile OkHttpClient client;

    /** 单文件/分片传输自动重试次数（不含首次尝试），退避递增。 */
    private static final int MAX_TRANSFER_RETRIES = 3;
    private static final long[] RETRY_BACKOFF_MS = {2_000, 5_000, 10_000};
    /** 整集直链失效时自动重新解析的上限（内存计数，防死循环；手动继续/重新批量时清零）。 */
    private static final int MAX_AUTO_RERESOLVE = 2;
    private static final Map<String, Integer> AUTO_RERESOLVE_COUNTS = new ConcurrentHashMap<>();
    /** 整集瞬时错误（超时/5xx/限流）自动重试计数与退避；状态保持排队，不直接判失败。 */
    private static final int MAX_TRANSIENT_RETRIES = 3;
    private static final long[] TRANSIENT_RETRY_DELAY_MS = {30_000, 60_000, 120_000};
    private static final Map<String, Integer> TRANSIENT_RETRY_COUNTS = new ConcurrentHashMap<>();
    /**
     * 看门狗：下载中约 50 秒没有有效进展（累计收到 64KB 或完成一个分片）就取消当前连接走重试路径。
     * 只看“有没有字节”不够：服务器涓流发包时读超时永远不触发、速度显示 0.00B/s 却一直挂下载中。
     */
    private static final long STALL_TIMEOUT_MS = 50_000;
    private static final long WATCHDOG_INTERVAL_MS = 10_000;
    private static final long MEANINGFUL_BYTES = 64 * 1024;
    /** 读写缓冲：256KB 流式落盘，多连接合计也只有几 MB，不整段进内存。 */
    private static final int IO_BUFFER_BYTES = 256 * 1024;
    /** 单集 HLS 分片并发上限；实际值随集并发下调，见 {@link #segmentParallelism()}。 */
    private static final int MAX_SEGMENT_PARALLELISM = 6;
    /** 看门狗独立线程，不与 WiFi/重新解析共用 SCHEDULER，免得被别的调度任务堵住。 */
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "file-download-watchdog");
        thread.setDaemon(true);
        return thread;
    });

    private FileDownloadEngine() {
    }

    private static final class TaskState {
        volatile boolean paused;
        volatile boolean cancelled;
        /** 本集全部在途传输（并行分片各一条）；暂停/取消/首个分片失败时逐条取消。 */
        final Set<ConnState> transfers = ConcurrentHashMap.newKeySet();
    }

    /**
     * 一条传输（一个分片/文件/清单拉取，含其全部重试）的连接状态。
     * 看门狗按连接判停滞：只取消停滞的那条，不误杀同集其它并行连接。
     */
    private static final class ConnState {
        volatile Call call;
        /** 最后一次有有效进展的时间（uptimeMillis），看门狗据此判停滞。 */
        volatile long lastProgressMs = SystemClock.uptimeMillis();
        /** 自上次有效进展以来累计收到的字节，攒够 MEANINGFUL_BYTES 才刷新 lastProgressMs。 */
        long bytesSinceProgress;
        /** 当前连接是被看门狗取消的（区别于用户暂停/删除/同集分片失败），重试循环据此走重试而非停下。 */
        volatile boolean stalled;
        /** 上次传输中途查 WiFi 的时间（仅所属传输线程读写），节流用。 */
        long lastWifiCheckMs;
    }

    /** 同集已有分片最终失败（或停下等 WiFi），本分片被连带取消：不重试、不算自己的失败。 */
    private static final class AbortedException extends IOException {
        AbortedException() {
            super("同集其它分片已停止");
        }
    }

    /** 看门狗取消停滞连接后重试仍无进展：整集走自动重新解析换新直链。 */
    private static final class StallException extends IOException {
        StallException() {
            super("连接停滞无进展");
        }
    }

    /** HTTP 状态码异常：403/404/410 等要快速上抛走重新解析，不能和普通 IOException 混在一起。 */
    private static final class HttpException extends IOException {
        final int code;
        final long retryAfterMs;

        HttpException(int code, long retryAfterMs) {
            super("HTTP " + code);
            this.code = code;
            this.retryAfterMs = retryAfterMs;
        }
    }

    /** 暂停/取消信号，靠异常 unwind 当前传输。 */
    private static final class StoppedException extends IOException {
        final boolean paused;
        final boolean wifiWait;

        StoppedException(boolean paused) {
            this(paused, false);
        }

        StoppedException(boolean paused, boolean wifiWait) {
            super(paused ? "paused" : "cancelled");
            this.paused = paused;
            this.wifiWait = wifiWait;
        }
    }

    // ------------------------- 对外控制 -------------------------

    /** 入队（已在队列/下载中则不重复排，但仍 pump 一次防调度停滞）。状态由调用方先置 QUEUED 写 Room。 */
    public static void enqueue(Download item) {
        enqueue(item, false);
    }

    /** priority=true 用于自动重新解析换新直链：插到普通排队任务之前，紧跟已优先的任务。 */
    public static void enqueue(Download item, boolean priority) {
        enqueue(item, 0, priority);
    }

    private static void enqueue(Download item, int attempt, boolean priority) {
        if (item == null || TextUtils.isEmpty(item.getId())) return;
        // 同一集正在删除（文件异步删）时用户立刻重新下载：不能现在入队，
        // 否则删除线程会把新任务取消并删掉新文件。等墓碑摘掉再入队（最多等约 20 秒）。
        if (DownloadRecovery.isDeleting(item.getId())) {
            if (attempt >= 40) return;
            String id = item.getId();
            SCHEDULER.schedule(() -> {
                Download row = Download.find(id);
                if (row != null && row.isActive() && !TextUtils.isEmpty(row.getResolvedUrl()) && !isPaused(id)) {
                    enqueue(row, attempt + 1, priority);
                }
            }, 500, TimeUnit.MILLISECONDS);
            return;
        }
        // 批量占位记录直链还没解析出来，不能进引擎（会把占位误判成下载失败）。
        if (TextUtils.isEmpty(item.getResolvedUrl())) return;
        DownloadCenter.registerHeaders(item.getResolvedUrl(), DownloadCenter.parseHeaders(item.getHeadersJson()));
        synchronized (LOCK) {
            TaskState state = STATES.computeIfAbsent(item.getId(), id -> new TaskState());
            state.paused = false;
            state.cancelled = false;
            if (!ACTIVE.contains(item.getId())) {
                if (QUEUE.contains(item.getId())) {
                    // 已排队时点全部开始/单集开始不重复排；优先任务把位置提前到普通队列之前。
                    if (priority && !PRIORITY.contains(item.getId())) {
                        QUEUE.remove(item.getId());
                        insertPriorityLocked(item.getId());
                    }
                } else if (priority) {
                    insertPriorityLocked(item.getId());
                } else {
                    QUEUE.offer(item.getId());
                }
            }
        }
        ensureWatchdog();
        pump();
    }

    private static void insertPriorityLocked(String downloadId) {
        PRIORITY.add(downloadId);
        int index = 0;
        for (String queued : QUEUE) {
            if (!PRIORITY.contains(queued)) break;
            index++;
        }
        ((LinkedList<String>) QUEUE).add(index, downloadId);
    }

    /** 引擎里排队+下载中的集数（解析队列据此只提前解析有限集数，防直链排队过期）。 */
    static int pendingCount() {
        synchronized (LOCK) {
            return ACTIVE.size() + QUEUE.size();
        }
    }

    /** 并发设置变更后立刻 pump，调大并发不用等当前任务结束才生效。 */
    public static void onMaxConcurrentChanged() {
        pump();
    }

    /** 暂停：中断当前传输，已下分片/已下字节保留，状态置 PAUSED。 */
    public static void pause(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        TaskState state = STATES.computeIfAbsent(downloadId, id -> new TaskState());
        state.paused = true;
        cancelAllCalls(state);
        synchronized (LOCK) {
            QUEUE.remove(downloadId);
            PRIORITY.remove(downloadId);
        }
        updateRoom(downloadId, item -> {
            if (item.isActive()) item.setStatus(Download.PAUSED);
        });
        FileDownloadService.refresh(App.get());
    }

    /** 继续：清暂停标记重新入队，从断点续传。 */
    public static void resume(Download item) {
        if (item == null) return;
        Download fresh = Download.find(item.getId());
        Download target = fresh != null ? fresh : item;
        if (target.isDone()) return;
        updateRoom(target.getId(), row -> {
            if (!row.isDone()) {
                row.setStatus(Download.QUEUED);
                row.setFailureReason(null);
            }
        });
        enqueue(target);
    }

    /** 取消并删除本地文件（目录/单文件），Room 记录由调用方删。容错：文件不存在不报错。 */
    public static void cancelAndDelete(String downloadId, String localPath) {
        if (downloadId != null) SEGMENT_INFO.remove(downloadId);
        if (!isSafeDownloadId(downloadId)) {
            // id 不合法（空/含路径分隔符/..）时绝不碰文件系统，只摘删除墓碑防泄漏。
            DownloadRecovery.unmarkDeleting(downloadId);
            return;
        }
        // 删除后立刻重新下载同一集：记录已重建，这次删除作废，不取消新下载、不删它的文件。
        if (Download.find(downloadId) != null) {
            DownloadRecovery.unmarkDeleting(downloadId);
            DownloadRecovery.writeMetaAsync(downloadId);
            return;
        }
        // 墓碑由 DownloadCenter.remove 在删 Room 行前打好，这里删完摘掉（引用计数一一对应）。
        TaskState state = STATES.computeIfAbsent(downloadId, id -> new TaskState());
        state.cancelled = true;
        // 删除期间已重新下载且用户点了暂停：保留暂停标记，别被删除流程冲掉后自动开下。
        if (Download.find(downloadId) == null) state.paused = false;
        cancelAllCalls(state);
        synchronized (LOCK) {
            QUEUE.remove(downloadId);
            PRIORITY.remove(downloadId);
        }
        // 等工作线程退出再删文件，避免边写边删；最多等 3 秒，超时也继续删（残留由下次删除清）。
        long deadline = SystemClock.uptimeMillis() + 3000;
        while (isActive(downloadId) && SystemClock.uptimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        // 真删文件：收集路径清相册索引；删不掉（工作线程刚退出/文件被占用）短暂重试。
        java.util.List<String> deletedPaths = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            if (Download.find(downloadId) != null) break; // 中途已重新下载，不再删它的文件
            deletedPaths = deleteFiles(downloadId, localPath);
            if (!new File(downloadRoot(), downloadId).exists()
                    && !hasDownloadFiles(downloadId)) break;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        DownloadRecovery.purgeMediaIndex(deletedPaths);
        // 删除期间用户已重新下载同一集：保留暂停标记状态对象，别把他的暂停弄丢；
        // 记录不存在才清状态。墓碑最后摘，延后入队的重试随后接手。
        Download recreated = Download.find(downloadId);
        TaskState current = STATES.get(downloadId);
        if (recreated == null || current == null || !current.paused) STATES.remove(downloadId);
        AUTO_RERESOLVE_COUNTS.remove(downloadId);
        TRANSIENT_RETRY_COUNTS.remove(downloadId);
        DownloadRecovery.unmarkDeleting(downloadId);
        if (recreated != null) DownloadRecovery.writeMetaAsync(downloadId);
        FileDownloadService.refresh(App.get());
    }

    /** App 启动恢复：Room 里未完成（排队/下载中）的非 DASH 记录重新入队续传。 */
    public static void restore() {
        // 启动时补 .nomedia 并清已有相册索引（下载目录不进系统相册）。
        DownloadRecovery.ensureNoMediaAsync();
        java.util.List<Download> items = new ArrayList<>(Download.getAll());
        // 恢复入队也按剧名+集数升序，重启后仍按 1、2、3…下，不按创建时间倒序。
        items.sort(java.util.Comparator
                .comparing((Download item) -> item.getVodName() == null ? "" : item.getVodName())
                .thenComparingInt(item -> DownloadCenter.episodeNumber(item.getEpisodeName()) < 0 ? 1 : 0)
                .thenComparingInt(item -> DownloadCenter.episodeNumber(item.getEpisodeName()))
                .thenComparingLong(Download::getCreateTime));
        for (Download item : items) {
            if (!item.isActive()) continue;
            if (TextUtils.isEmpty(item.getResolvedUrl())) continue; // 批量占位，等解析队列入队
            if (DownloadEligibility.isDash(item.getResolvedUrl(), item.getMimeType())) continue;
            updateRoom(item.getId(), row -> row.setStatus(Download.QUEUED));
            enqueue(item);
        }
    }

    public static boolean isActive(String downloadId) {
        synchronized (LOCK) {
            return ACTIVE.contains(downloadId) || QUEUE.contains(downloadId);
        }
    }

    /** 用户是否已暂停该任务（解析队列入队前检查，防暂停后被自动路径复活）。 */
    static boolean isPaused(String downloadId) {
        TaskState state = downloadId == null ? null : STATES.get(downloadId);
        return state != null && state.paused && !state.cancelled;
    }

    /** 手动继续/重新批量时清暂停标记，否则解析队列会把手动重试也当成用户暂停而拦下。 */
    public static void clearPaused(String downloadId) {
        TaskState state = downloadId == null ? null : STATES.get(downloadId);
        if (state != null && !state.cancelled) state.paused = false;
    }

    /** 手动继续/重新批量下载时清零自动重新解析计数，重新给足自动恢复机会。 */
    public static void clearAutoRetry(String downloadId) {
        if (downloadId != null) {
            AUTO_RERESOLVE_COUNTS.remove(downloadId);
            TRANSIENT_RETRY_COUNTS.remove(downloadId);
        }
    }

    /** DASH 等非本引擎任务自动重新解析计数（与本引擎共用上限，手动继续清零）。 */
    static boolean claimAutoReResolve(String downloadId) {
        int count = AUTO_RERESOLVE_COUNTS.getOrDefault(downloadId, 0);
        if (count >= MAX_AUTO_RERESOLVE) return false;
        AUTO_RERESOLVE_COUNTS.put(downloadId, count + 1);
        return true;
    }

    /** 取消本集全部在途连接（暂停/删除/同集首个分片失败时）。 */
    private static void cancelAllCalls(TaskState state) {
        for (ConnState conn : state.transfers) {
            Call call = conn.call;
            if (call != null) call.cancel();
        }
    }

    private static void touch(ConnState conn) {
        synchronized (conn) {
            conn.bytesSinceProgress = 0;
            conn.lastProgressMs = SystemClock.uptimeMillis();
        }
    }

    /** 收到字节：攒够 64KB 才算有效进展，涓流发包骗不过看门狗。 */
    private static void onBytesReceived(ConnState conn, int count) {
        synchronized (conn) {
            conn.bytesSinceProgress += count;
            if (conn.bytesSinceProgress >= MEANINGFUL_BYTES) {
                conn.bytesSinceProgress = 0;
                conn.lastProgressMs = SystemClock.uptimeMillis();
            }
        }
    }

    /** 看门狗只启动一次：定期扫 ACTIVE 任务的每条连接，长时间无进展就只取消那条，传输重试接手恢复。 */
    private static void ensureWatchdog() {
        synchronized (LOCK) {
            if (watchdogStarted) return;
            watchdogStarted = true;
        }
        WATCHDOG.scheduleWithFixedDelay(FileDownloadEngine::checkStalled,
                WATCHDOG_INTERVAL_MS, WATCHDOG_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private static void checkStalled() {
        try {
            long now = SystemClock.uptimeMillis();
            List<String> active;
            synchronized (LOCK) {
                active = new ArrayList<>(ACTIVE);
            }
            for (String id : active) {
                TaskState state = STATES.get(id);
                if (state == null || state.paused || state.cancelled) continue;
                for (ConnState conn : state.transfers) {
                    Call call = conn.call;
                    if (call == null) continue;
                    if (now - conn.lastProgressMs < STALL_TIMEOUT_MS) continue;
                    // 先刷新时间戳给重试+退避留宽限，避免看门狗反复取消刚恢复的连接。
                    // 只取消这一条停滞连接，同集其它并行分片继续下。
                    conn.stalled = true;
                    touch(conn);
                    android.util.Log.w("FileDownloadEngine", "watchdog cancel stalled connection: " + id);
                    call.cancel();
                }
            }
        } catch (Exception ignored) {
            // 看门狗自身不能挂，下一轮继续扫。
        }
    }

    /** HLS 分片进度 {已下, 总数}；非 HLS/未知返回 null。 */
    public static int[] segmentInfo(String downloadId) {
        int[] info = downloadId == null ? null : SEGMENT_INFO.get(downloadId);
        return info == null ? null : info.clone();
    }

    /** 供前台通知取一条正在下载的记录（标题/百分比）；没有返回 null。 */
    static Download firstActiveItem() {
        String id = null;
        synchronized (LOCK) {
            if (!ACTIVE.isEmpty()) id = ACTIVE.iterator().next();
            else if (!QUEUE.isEmpty()) id = QUEUE.peek();
        }
        return id == null ? null : Download.find(id);
    }

    static boolean hasWork() {
        synchronized (LOCK) {
            return !ACTIVE.isEmpty() || !QUEUE.isEmpty();
        }
    }

    // ------------------------- 队列调度 -------------------------

    private static void pump() {
        List<String> toStart = new ArrayList<>();
        synchronized (LOCK) {
            while (!QUEUE.isEmpty() && ACTIVE.size() < DownloadSetting.getMaxConcurrent()) {
                if (DownloadSetting.isWifiOnly() && !isWifiConnected(App.get())) {
                    scheduleWifiRetryLocked();
                    break;
                }
                String id = QUEUE.poll();
                PRIORITY.remove(id);
                ACTIVE.add(id);
                toStart.add(id);
            }
        }
        for (String id : toStart) {
            Thread thread = new Thread(() -> runTask(id), "file-download-" + id.substring(0, Math.min(8, id.length())));
            thread.setDaemon(true);
            try {
                thread.start();
            } catch (Throwable e) {
                // 线程起不来不能让 ACTIVE 永久占位（其余任务永远排队、状态挂下载中）：
                // 释放占位并稍后重新入队。
                synchronized (LOCK) {
                    ACTIVE.remove(id);
                }
                SCHEDULER.schedule(() -> {
                    Download row = Download.find(id);
                    if (row != null && row.isActive()) enqueue(row);
                }, 15, TimeUnit.SECONDS);
            }
        }
        if (!toStart.isEmpty()) FileDownloadService.start(App.get());
    }

    private static void scheduleWifiRetryLocked() {
        if (wifiRetryScheduled) return;
        wifiRetryScheduled = true;
        SCHEDULER.schedule(() -> {
            synchronized (LOCK) {
                wifiRetryScheduled = false;
            }
            pump();
        }, 15, TimeUnit.SECONDS);
    }

    private static void runTask(String downloadId) {
        TaskState state = STATES.computeIfAbsent(downloadId, id -> new TaskState());
        boolean autoRetry = false;
        String autoReason = null;
        long transientRetryDelayMs = 0;
        long startBytes = -1;
        int startPercent = -1;
        try {
            Download item = Download.find(downloadId);
            // 记录刚入队时可能还没落库，稍等重试，别直接丢弃任务（否则永远等待下载）。
            for (int i = 0; item == null && i < 20; i++) {
                Thread.sleep(100);
                item = Download.find(downloadId);
            }
            if (item == null || item.isDone()) return;
            if (TextUtils.isEmpty(item.getResolvedUrl())) return; // 占位记录，等解析出直链再入队
            if (state.cancelled) return;
            if (state.paused) {
                updateRoom(downloadId, row -> row.setStatus(Download.PAUSED));
                return;
            }
            startBytes = item.getDownloadedBytes();
            startPercent = item.getPercent();
            updateRoom(downloadId, row -> {
                if (!row.isDone() && !row.isPaused()) {
                    row.setStatus(Download.DOWNLOADING);
                    row.setFailureReason(null);
                }
            });
            FileDownloadService.refresh(App.get());
            if (DownloadEligibility.isHls(item.getResolvedUrl(), item.getMimeType())) {
                downloadHls(item, state);
            } else {
                downloadProgressive(item, state);
            }
            AUTO_RERESOLVE_COUNTS.remove(downloadId);
            TRANSIENT_RETRY_COUNTS.remove(downloadId);
        } catch (StoppedException e) {
            if (e.wifiWait && !state.cancelled && !state.paused) {
                // 仅 WiFi 且不在 WiFi：回排队，15 秒后自动重试（连上 WiFi 即续传）。
                updateRoom(downloadId, row -> {
                    if (!row.isDone() && !row.isPaused()) row.setStatus(Download.QUEUED);
                });
                SCHEDULER.schedule(() -> {
                    Download row = Download.find(downloadId);
                    if (row != null && row.isActive() && !isPaused(downloadId)) enqueue(row);
                }, 15, TimeUnit.SECONDS);
            } else if (e.paused && !state.cancelled && !state.paused) {
                // 暂停后立刻点了继续、旧 worker 还没退出：不能误置 PAUSED 卡住，稍后重新入队续传。
                SCHEDULER.schedule(() -> {
                    Download row = Download.find(downloadId);
                    if (row != null && row.isActive() && !isPaused(downloadId)) enqueue(row);
                }, 500, TimeUnit.MILLISECONDS);
            } else if (e.paused && !state.cancelled) {
                updateRoom(downloadId, row -> {
                    if (!row.isDone()) row.setStatus(Download.PAUSED);
                });
            }
        } catch (Exception e) {
            if (state.cancelled) {
                // 删除中，不写失败状态（记录马上被删）。
            } else if (state.paused) {
                updateRoom(downloadId, row -> {
                    if (!row.isDone()) row.setStatus(Download.PAUSED);
                });
            } else {
                android.util.Log.w("FileDownloadEngine", "download failed: " + downloadId, e);
                String reason = shortReason(e);
                // 本轮有实际进展（新分片/字节落盘）说明链路可用，计数清零：
                // 长剧分片地址中途过期多次、每次都推进一截时不能累计到上限判死。
                Download current = Download.find(downloadId);
                boolean progressed = current != null && ((startBytes >= 0
                        && current.getDownloadedBytes() > startBytes + MEANINGFUL_BYTES)
                        || (startPercent >= 0 && current.getPercent() > startPercent));
                if (progressed) {
                    AUTO_RERESOLVE_COUNTS.remove(downloadId);
                    TRANSIENT_RETRY_COUNTS.remove(downloadId);
                }
                int autoCount = AUTO_RERESOLVE_COUNTS.getOrDefault(downloadId, 0);
                int transientCount = TRANSIENT_RETRY_COUNTS.getOrDefault(downloadId, 0);
                if (!isReResolvable(e) && isTransient(e) && transientCount < MAX_TRANSIENT_RETRIES) {
                    // 超时/5xx/限流等瞬时错误：保持排队退避自动重试，不进错误页；
                    // 排队等来的集不能因为一时网络抖动就失败。重试仍失败才判 FAILED。
                    TRANSIENT_RETRY_COUNTS.put(downloadId, transientCount + 1);
                    transientRetryDelayMs = TRANSIENT_RETRY_DELAY_MS[Math.min(transientCount, TRANSIENT_RETRY_DELAY_MS.length - 1)];
                    updateRoom(downloadId, row -> {
                        if (row.isDone() || row.isPaused()) return;
                        row.setStatus(Download.QUEUED);
                        row.setFailureReason(reason + "，等待自动重试");
                    });
                } else if (isReResolvable(e) && autoCount < MAX_AUTO_RERESOLVE) {
                    // 签名直链/分片地址排队久了过期（403/404/410）或清单失效：
                    // 自动重新解析直链再入队续下已下分片，不用等用户手动点继续。
                    // 先标 FAILED（解析队列据此接管），真正触发放在 finally 移除
                    // ACTIVE 之后，避免解析队列把本任务当成还在下载而跳过。
                    AUTO_RERESOLVE_COUNTS.put(downloadId, autoCount + 1);
                    autoRetry = true;
                    autoReason = reason;
                    updateRoom(downloadId, row -> {
                        if (row.isDone() || row.isPaused()) return;
                        row.setStatus(Download.FAILED);
                        row.setFailureReason(reason + "，正在重新解析");
                    });
                } else {
                    String finalReason = isReResolvable(e) && autoCount >= MAX_AUTO_RERESOLVE
                            ? reason + "，自动重新解析已达上限" : reason;
                    updateRoom(downloadId, row -> {
                        if (row.isDone() || row.isPaused()) return;
                        row.setStatus(Download.FAILED);
                        row.setFailureReason(finalReason);
                    });
                }
            }
        } finally {
            synchronized (LOCK) {
                ACTIVE.remove(downloadId);
            }
            FileDownloadService.refresh(App.get());
            pump();
            if (transientRetryDelayMs > 0) {
                SCHEDULER.schedule(() -> {
                    if (state.cancelled || state.paused) return;
                    Download row = Download.find(downloadId);
                    if (row != null && row.isActive() && !isPaused(downloadId)) enqueue(row);
                }, transientRetryDelayMs, TimeUnit.MILLISECONDS);
            }
            if (autoRetry) {
                String reason = autoReason;
                SCHEDULER.schedule(() -> {
                    // 等待期间用户暂停/删除了就不要复活；记录状态由 DownloadCenter 再核一遍。
                    if (state.cancelled || state.paused) return;
                    DownloadCenter.autoReResolve(downloadId, reason);
                }, 2, TimeUnit.SECONDS);
            }
        }
    }

    /** 直链失效类失败：重新解析能拿到新地址；普通网络错误已在传输层重试，不走这里。 */
    private static boolean isReResolvable(Exception e) {
        if (e instanceof StallException) return true;
        if (e instanceof HttpException) {
            int code = ((HttpException) e).code;
            // 签名直链/分片过期各源返回码不一（400/401/403/404/405/409/410/416/451），
            // 都应换新直链而不是原地址判死；429/5xx 是瞬时错误走退避重试。
            return code == 400 || code == 401 || code == 403 || code == 404 || code == 405
                    || code == 409 || code == 410 || code == 416 || code == 451;
        }
        String message = e == null ? null : e.getMessage();
        return message != null && (message.contains("播放列表") || message.contains("服务器没有返回内容"));
    }

    /** 瞬时错误：退避后原地址重试有机会；本地落盘错误重试无用，直接判失败写明原因。 */
    private static boolean isTransient(Exception e) {
        if (e instanceof HttpException) {
            int code = ((HttpException) e).code;
            return code == 429 || code >= 500;
        }
        String message = e == null ? null : e.getMessage();
        if (message != null && (message.contains("无法保存") || message.contains("无法创建")
                || message.contains("无法生成") || message.contains("下载目录"))) return false;
        return e instanceof IOException;
    }

    // ------------------------- HLS -------------------------

    private static void downloadHls(Download item, TaskState state) throws IOException {
        DownloadRecovery.ensureNoMedia(downloadRoot());
        File dir = new File(downloadRoot(), item.getId());
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建下载目录");
        String playlistUrl = item.getResolvedUrl();
        String text = fetchText(item, state, playlistUrl);
        String finalUrl = LAST_FINAL_URL.get();
        if (!text.contains("#EXTM3U")) throw new IOException("不是有效的播放列表");

        String localMaster = null;
        if (text.contains("#EXT-X-STREAM-INF")) {
            Variant variant = pickVariant(text, finalUrl);
            if (variant == null) throw new IOException("播放列表里没有可下载的清晰度");
            // 独立音频轨（EXT-X-MEDIA TYPE=AUDIO）：一并下载，本地主清单指向本地音视频清单。
            String audioUri = findAudioRendition(text, variant.audioGroup);
            downloadMediaPlaylist(item, state, variant.uri, dir, "seg_", "local.m3u8");
            if (!TextUtils.isEmpty(audioUri)) {
                downloadMediaPlaylist(item, state, resolve(finalUrl, audioUri), dir, "aud_", "audio.m3u8");
                localMaster = buildLocalMaster(variant, true);
            }
        } else {
            downloadMediaPlaylist(item, state, finalUrl, dir, "seg_", "local.m3u8", text);
        }
        if (localMaster != null) {
            // 有独立音频轨时 local.m3u8 是主清单，视频清单改名 video.m3u8 后再写主清单。
            File videoPlaylist = new File(dir, "local.m3u8");
            File renamed = new File(dir, "video.m3u8");
            if (renamed.exists()) renamed.delete();
            if (!videoPlaylist.renameTo(renamed)) throw new IOException("无法生成本地播放列表");
            writeTextAtomic(new File(dir, "local.m3u8"), localMaster);
        }
        File local = new File(dir, "local.m3u8");
        long bytes = dirSize(dir);
        updateRoom(item.getId(), row -> {
            row.setStatus(Download.DONE);
            row.setLocalPath(local.getAbsolutePath());
            row.setDownloadedBytes(bytes);
            row.setTotalBytes(bytes);
            row.setPercent(100);
            row.setFailureReason(null);
        });
        DownloadRecovery.writeMetaAsync(item.getId());
    }

    private static void downloadMediaPlaylist(Download item, TaskState state, String url, File dir, String prefix, String localName) throws IOException {
        String text = fetchText(item, state, url);
        downloadMediaPlaylist(item, state, LAST_FINAL_URL.get(), dir, prefix, localName, text);
    }

    /**
     * 下载一个媒体清单的全部资源（分片/密钥/init 段）并生成本地清单。
     * 已存在的完整分片跳过（断点续传）；进度按分片数百分比 + 已下字节写 Room。
     */
    private static void downloadMediaPlaylist(Download item, TaskState state, String baseUrl, File dir, String prefix, String localName, String text) throws IOException {
        if (!text.contains("#EXTM3U")) throw new IOException("不是有效的播放列表");
        if (text.contains("#EXT-X-STREAM-INF")) {
            // variant 指向的还是主清单（嵌套）：再选一层最高码率。
            Variant variant = pickVariant(text, baseUrl);
            if (variant == null) throw new IOException("播放列表里没有可下载的清晰度");
            downloadMediaPlaylist(item, state, variant.uri, dir, prefix, localName);
            return;
        }
        String[] lines = text.split("\\r?\\n");
        // 先扫一遍收集要下载的资源：分片（非 # 行）、密钥、init 段。
        List<Segment> segments = new ArrayList<>();
        Map<String, String> keyFiles = new HashMap<>();
        Map<String, String> mapFiles = new HashMap<>();
        String pendingByteRange = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-KEY:")) {
                String uri = attr(line, "URI");
                if (!TextUtils.isEmpty(uri) && !keyFiles.containsKey(uri)) {
                    keyFiles.put(uri, prefix + "key_" + keyFiles.size() + ".bin");
                }
            } else if (line.startsWith("#EXT-X-MAP:")) {
                String uri = attr(line, "URI");
                if (!TextUtils.isEmpty(uri) && !mapFiles.containsKey(uri)) {
                    mapFiles.put(uri, prefix + "init_" + mapFiles.size() + extensionOf(uri, ".mp4"));
                }
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                pendingByteRange = line.substring("#EXT-X-BYTERANGE:".length()).trim();
            } else if (!line.startsWith("#")) {
                Segment segment = new Segment();
                segment.uri = line;
                segment.byteRange = pendingByteRange;
                segment.fileName = prefix + String.format(Locale.US, "%05d", segments.size()) + extensionOf(line, ".ts");
                segments.add(segment);
                pendingByteRange = null;
            }
        }
        if (segments.isEmpty()) throw new IOException("播放列表里没有分片");
        // data: 内嵌清单没有可解析相对路径的基地址：分片不是绝对地址就明确失败，不假下载。
        if (baseUrl != null && baseUrl.regionMatches(true, 0, "data:", 0, 5)) {
            for (Segment segment : segments) {
                String uri = segment.uri;
                if (!uri.startsWith("http://") && !uri.startsWith("https://")) {
                    throw new IOException("内嵌播放列表的分片是相对地址，无法下载");
                }
            }
        }

        Progress progress = new Progress(item.getId(), segments.size());
        // 密钥与 init 段先下（体积小，失败早暴露）。
        for (Map.Entry<String, String> entry : keyFiles.entrySet()) {
            File target = new File(dir, entry.getValue());
            downloadToFile(item, state, resolve(baseUrl, entry.getKey()), target, null, progress);
            progress.clearPartial(target.getAbsolutePath());
        }
        for (Map.Entry<String, String> entry : mapFiles.entrySet()) {
            File target = new File(dir, entry.getValue());
            downloadToFile(item, state, resolve(baseUrl, entry.getKey()), target, null, progress);
            progress.clearPartial(target.getAbsolutePath());
        }
        downloadSegments(item, state, baseUrl, dir, segments, progress);

        // 生成本地清单：只替换 URI（分片/密钥/init），其余标签原样保留；
        // BYTERANGE 已落成独立文件，标签去掉；无 ENDLIST（直播清单）补上。
        StringBuilder out = new StringBuilder();
        int segIndex = 0;
        boolean hasEndList = false;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-BYTERANGE:")) continue;
            if (line.startsWith("#EXT-X-KEY:")) {
                String uri = attr(line, "URI");
                if (!TextUtils.isEmpty(uri) && keyFiles.containsKey(uri)) {
                    line = replaceAttr(line, "URI", keyFiles.get(uri));
                }
                out.append(line).append('\n');
            } else if (line.startsWith("#EXT-X-MAP:")) {
                String uri = attr(line, "URI");
                if (!TextUtils.isEmpty(uri) && mapFiles.containsKey(uri)) {
                    line = replaceAttr(line, "URI", mapFiles.get(uri));
                }
                out.append(line).append('\n');
            } else if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-ENDLIST")) hasEndList = true;
                out.append(line).append('\n');
            } else {
                out.append(segments.get(segIndex++).fileName).append('\n');
            }
        }
        if (!hasEndList) out.append("#EXT-X-ENDLIST\n");
        checkStopped(state);
        writeTextAtomic(new File(dir, localName), out.toString());
        progress.finish();
    }

    /**
     * 单集分片并发：随集并发下调，总连接数封顶，避免把源打挂。
     * 集并发 1→6 条、2（默认）→4 条/集共 8 条、3→3 条/集共 9 条。
     * 独立音频轨与视频轨先后走同一路径，同样受益、不同时叠加。
     */
    private static int segmentParallelism() {
        int episodes = Math.max(1, DownloadSetting.getMaxConcurrent());
        return Math.max(2, Math.min(MAX_SEGMENT_PARALLELISM, 12 / (episodes + 1)));
    }

    /**
     * 并行下载一个清单的全部待下分片：按原清单顺序提交（完成顺序不定，本地清单生成不受影响），
     * 已存在的完整分片跳过续传。单个分片仍走原传输重试；某个分片重试耗尽最终失败（或停下等 WiFi）
     * 时连带取消同集其余在途分片并快速上抛，已下完的分片保留，重新解析/继续时跳过。
     */
    private static void downloadSegments(Download item, TaskState state, String baseUrl, File dir,
                                         List<Segment> segments, Progress progress) throws IOException {
        List<Segment> pending = new ArrayList<>();
        for (Segment segment : segments) {
            File target = new File(dir, segment.fileName);
            if (target.exists() && target.length() > 0) {
                progress.onSegmentDone(target.getAbsolutePath(), target.length());
            } else {
                pending.add(segment);
            }
        }
        if (pending.isEmpty()) return;
        checkStopped(state);
        checkWifi(state);

        int parallelism = Math.min(pending.size(), segmentParallelism());
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        ExecutorService pool = Executors.newFixedThreadPool(parallelism, runnable -> {
            Thread thread = new Thread(runnable, "file-download-segment");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<?>> futures = new ArrayList<>(pending.size());
            for (Segment segment : pending) {
                futures.add(pool.submit(() -> {
                    if (firstFailure.get() != null) return;
                    File target = new File(dir, segment.fileName);
                    try {
                        checkStopped(state);
                        checkWifi(state);
                        if (firstFailure.get() != null) return;
                        downloadToFile(item, state, resolve(baseUrl, segment.uri), target,
                                segment.byteRange, progress, firstFailure);
                        progress.onSegmentDone(target.getAbsolutePath(), target.length());
                    } catch (Throwable e) {
                        // 只认第一个最终失败；其余分片的连带取消（Aborted）不覆盖它。
                        // 暂停/取消由 state 标记在外层优先判定，这里同样连带停住其余分片。
                        if (firstFailure.compareAndSet(null, e)) cancelAllCalls(state);
                    }
                }));
            }
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    cancelAllCalls(state);
                    throw new IOException("下载被中断");
                } catch (java.util.concurrent.ExecutionException e) {
                    // worker 已捕获全部 Throwable，走到这里只可能是 Error。
                    if (firstFailure.compareAndSet(null, e.getCause())) cancelAllCalls(state);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        // 暂停/取消优先于分片失败：用户动作不能被误报成下载失败。
        checkStopped(state);
        Throwable failure = firstFailure.get();
        if (failure == null) return;
        if (failure instanceof IOException) throw (IOException) failure;
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
        throw new IOException("分片下载失败", failure);
    }

    private static final class Segment {
        String uri;
        String byteRange;
        String fileName;
    }

    private static final class Variant {
        String uri;
        String audioGroup;
        String streamInfLine;
        long bandwidth;
    }

    /** 主清单选最高码率 variant。 */
    private static Variant pickVariant(String text, String baseUrl) {
        String[] lines = text.split("\\r?\\n");
        Variant best = null;
        String pendingInf = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingInf = line;
            } else if (!line.isEmpty() && !line.startsWith("#") && pendingInf != null) {
                Variant variant = new Variant();
                variant.uri = resolve(baseUrl, line);
                variant.streamInfLine = pendingInf;
                variant.audioGroup = attr(pendingInf, "AUDIO");
                String bandwidth = attr(pendingInf, "BANDWIDTH");
                try {
                    variant.bandwidth = TextUtils.isEmpty(bandwidth) ? 0 : Long.parseLong(bandwidth.trim());
                } catch (NumberFormatException ignored) {
                    variant.bandwidth = 0;
                }
                if (best == null || variant.bandwidth > best.bandwidth) best = variant;
                pendingInf = null;
            }
        }
        return best;
    }

    /** 找 variant 的 AUDIO 组对应的 EXT-X-MEDIA 音频清单 URI，没有返回 null。 */
    private static String findAudioRendition(String text, String audioGroup) {
        if (TextUtils.isEmpty(audioGroup)) return null;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (!line.startsWith("#EXT-X-MEDIA:")) continue;
            if (!"AUDIO".equalsIgnoreCase(attr(line, "TYPE"))) continue;
            if (!audioGroup.equals(attr(line, "GROUP-ID"))) continue;
            String uri = attr(line, "URI");
            if (!TextUtils.isEmpty(uri)) return uri;
        }
        return null;
    }

    /** 本地主清单：只保留选中的 variant + 音频轨，URI 换成本地清单名。 */
    private static String buildLocalMaster(Variant variant, boolean hasAudio) {
        StringBuilder out = new StringBuilder();
        out.append("#EXTM3U\n#EXT-X-VERSION:6\n");
        if (hasAudio) {
            out.append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"\n");
        }
        String inf = variant.streamInfLine;
        if (hasAudio) inf = replaceAttr(inf, "AUDIO", "audio");
        out.append(inf).append('\n');
        out.append("video.m3u8\n");
        return out.toString();
    }

    // ------------------------- MP4 / 渐进式 -------------------------

    /**
     * 渐进式大文件保持单连接 Range 续传，不做多段并行 Range：
     * 现有续传以 target 本身长度为断点、没有分块完成位图的持久化记录，
     * 多段写同一文件后暂停/进程被杀会留下带空洞的全长文件，续传会被误认已下完而损坏；
     * 服务器不支持 Range 回 200 时多段也无法拼接。要做必须先有分块旁车记录并联动恢复/删除清理，
     * 风险高于收益。此处只靠大缓冲 + 连接复用提速（HLS 才是批量下载的主场景，分片并行已覆盖）。
     */
    private static void downloadProgressive(Download item, TaskState state) throws IOException {
        File root = downloadRoot();
        DownloadRecovery.ensureNoMedia(root);
        if (!root.exists() && !root.mkdirs()) throw new IOException("无法创建下载目录");
        String ext = extensionOf(item.getResolvedUrl(), null);
        if (ext == null) ext = extensionOfMime(item.getMimeType());
        File target = new File(root, item.getId() + ext);
        Progress progress = new Progress(item.getId(), 0);
        downloadToFile(item, state, item.getResolvedUrl(), target, null, progress);
        long bytes = target.length();
        updateRoom(item.getId(), row -> {
            row.setStatus(Download.DONE);
            row.setLocalPath(target.getAbsolutePath());
            row.setDownloadedBytes(bytes);
            row.setTotalBytes(bytes);
            row.setPercent(100);
            row.setFailureReason(null);
        });
        DownloadRecovery.writeMetaAsync(item.getId());
    }

    // ------------------------- 单文件传输 -------------------------

    /**
     * 下载单个文件到 target，支持断点续传：
     * 已有 .part（或 target 本身是渐进式大文件）时发 Range 续传，服务器不支持 Range（回 200）则重下。
     * byteRange 非空时是 HLS #EXT-X-BYTERANGE 分片，按指定范围下载成独立文件。
     */
    /**
     * 带自动重试的单文件传输：瞬时错误（IOException/超时/HTTP 429/5xx/看门狗取消停滞连接）
     * 退避重试 {@link #MAX_TRANSFER_RETRIES} 次，每次都按 .part/已下字节 Range 续传；
     * HTTP 403/404/410 等直链失效快速上抛，由整集自动重新解析接手，不在原地址死重试。
     * 退避等待中可被暂停/取消打断。
     */
    private static void downloadToFile(Download item, TaskState state, String url, File target, String byteRange, Progress progress) throws IOException {
        downloadToFile(item, state, url, target, byteRange, progress, null);
    }

    /**
     * @param abort 并行分片的同集失败信号（非并行路径传 null）：非空时本传输被连带取消，
     *              立即停下且不重试，抛 {@link AbortedException} 由外层忽略（只认首个失败）。
     */
    private static void downloadToFile(Download item, TaskState state, String url, File target, String byteRange,
                                       Progress progress, AtomicReference<Throwable> abort) throws IOException {
        ConnState conn = new ConnState();
        state.transfers.add(conn);
        try {
            IOException last = null;
            for (int attempt = 0; attempt <= MAX_TRANSFER_RETRIES; attempt++) {
                checkStopped(state);
                checkAborted(abort);
                if (attempt > 0) checkWifi(state);
                try {
                    downloadToFileOnce(item, state, conn, url, target, byteRange, progress, abort);
                    return;
                } catch (StoppedException | AbortedException e) {
                    throw e;
                } catch (IOException e) {
                    if (state.cancelled) throw new StoppedException(false);
                    if (state.paused) throw new StoppedException(true);
                    checkAborted(abort);
                    last = e;
                    boolean stalled = conn.stalled;
                    conn.stalled = false;
                    if (attempt >= MAX_TRANSFER_RETRIES || !(stalled || isRetryable(state, e))) {
                        if (stalled) throw new StallException();
                        throw e;
                    }
                    sleepBeforeRetry(state, conn, e, attempt, abort);
                }
            }
            throw last != null ? last : new IOException("下载失败");
        } finally {
            state.transfers.remove(conn);
        }
    }

    private static void checkAborted(AtomicReference<Throwable> abort) throws AbortedException {
        if (abort != null && abort.get() != null) throw new AbortedException();
    }

    private static void downloadToFileOnce(Download item, TaskState state, ConnState conn, String url, File target,
                                           String byteRange, Progress progress,
                                           AtomicReference<Throwable> abort) throws IOException {
        if (target.exists() && target.length() > 0 && byteRange == null && progress.isSegmentMode()) return;
        File part = new File(target.getParentFile(), target.getName() + ".part");
        long existing = part.exists() ? part.length() : 0;
        // 渐进式大文件直接续 target 本身（暂停后文件即断点），不另用 .part。
        boolean directToTarget = !progress.isSegmentMode() && byteRange == null;
        if (directToTarget && target.exists()) existing = target.length();

        Request.Builder builder = new Request.Builder().url(url);
        applyHeaders(builder, url, item);
        String rangeHeader = null;
        if (!TextUtils.isEmpty(byteRange)) {
            rangeHeader = byteRangeHeader(byteRange, existing);
        } else if (existing > 0) {
            rangeHeader = "bytes=" + existing + "-";
        }
        if (rangeHeader != null) builder.header("Range", rangeHeader);

        Call call = client().newCall(builder.build());
        conn.call = call;
        conn.lastWifiCheckMs = SystemClock.uptimeMillis();
        touch(conn);
        try (Response response = call.execute()) {
            if (response.code() == 416 && existing > 0) {
                // Range 超出文件大小：本地已有完整文件。
                if (!directToTarget && part.exists() && !part.renameTo(target)) throw new IOException("无法保存下载文件");
                // 分片模式只记本分片 partial（随后 onSegmentDone 汇总），不能走 onBytes 把整集百分比顶到 99。
                if (progress.isSegmentMode()) progress.onPartialBytes(target.getAbsolutePath(), existing);
                else progress.onBytes(existing, existing);
                return;
            }
            if (!response.isSuccessful()) throw new HttpException(response.code(), retryAfterMs(response));
            ResponseBody body = response.body();
            if (body == null) throw new IOException("服务器没有返回内容");
            boolean append = response.code() == 206 && existing > 0;
            long total = totalFromResponse(response, append ? existing : 0);
            File outFile = directToTarget ? target : part;
            long written = append ? existing : 0;
            // 删除已发生就不要再把文件建出来（删后残留/复活的来源之一）。
            checkStopped(state);
            checkAborted(abort);
            // BufferedOutputStream 合并小块写盘；暂停/取消时 close 会 flush，已收字节都落到 .part 供续传。
            try (InputStream in = body.byteStream();
                 BufferedOutputStream out = new BufferedOutputStream(
                         new FileOutputStream(outFile, append), IO_BUFFER_BYTES)) {
                byte[] buffer = new byte[IO_BUFFER_BYTES];
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    checkStopped(state);
                    checkAborted(abort);
                    // 仅 WiFi 时传输中途断 WiFi 也要停（并行分片靠首个失败连带取消其余），5 秒节流查一次。
                    long now = SystemClock.uptimeMillis();
                    if (now - conn.lastWifiCheckMs >= 5_000) {
                        conn.lastWifiCheckMs = now;
                        checkWifi(state);
                    }
                    if (n == 0) continue;
                    out.write(buffer, 0, n);
                    written += n;
                    onBytesReceived(conn, n);
                    if (progress.isSegmentMode()) progress.onPartialBytes(target.getAbsolutePath(), written);
                    else progress.onBytes(written, total);
                }
                out.flush();
            }
            if (written == 0) throw new IOException("服务器没有返回内容");
            if (total > 0 && written < total) throw new IOException("下载中断，请重试");
            checkStopped(state);
            if (!directToTarget) {
                if (target.exists()) target.delete();
                if (!part.renameTo(target)) throw new IOException("无法保存下载文件");
            }
        } catch (IOException e) {
            if (state.cancelled) throw new StoppedException(false);
            if (state.paused) throw new StoppedException(true);
            throw e;
        } finally {
            if (conn.call == call) conn.call = null;
        }
    }

    /** #EXT-X-BYTERANGE 的 "length[@offset]" 转 Range 头（续传时叠加已下字节）。 */
    private static String byteRangeHeader(String byteRange, long existing) {
        try {
            String[] parts = byteRange.split("@");
            long length = Long.parseLong(parts[0].trim());
            long offset = parts.length > 1 ? Long.parseLong(parts[1].trim()) : 0;
            long start = offset + existing;
            long end = offset + length - 1;
            if (start > end) return "bytes=" + end + "-" + end;
            return "bytes=" + start + "-" + end;
        } catch (Exception e) {
            return null;
        }
    }

    private static long totalFromResponse(Response response, long existing) {
        String contentRange = response.header("Content-Range");
        if (!TextUtils.isEmpty(contentRange)) {
            int slash = contentRange.lastIndexOf('/');
            if (slash >= 0) {
                try {
                    long total = Long.parseLong(contentRange.substring(slash + 1).trim());
                    if (total > 0) return total;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        long length = response.body() != null ? response.body().contentLength() : -1;
        return length > 0 ? existing + length : -1;
    }

    /** 拉取清单文本；重定向后的最终 URL 记在 lastFinalUrl，供相对分片解析。 */
    private static final ThreadLocal<String> LAST_FINAL_URL = new ThreadLocal<>();

    /** 清单拉取同样带传输重试；403/404/410 快速上抛走整集重新解析。 */
    private static String fetchText(Download item, TaskState state, String url) throws IOException {
        ConnState conn = new ConnState();
        state.transfers.add(conn);
        try {
            IOException last = null;
            for (int attempt = 0; attempt <= MAX_TRANSFER_RETRIES; attempt++) {
                checkStopped(state);
                if (attempt > 0) checkWifi(state);
                try {
                    return fetchTextOnce(item, state, conn, url);
                } catch (StoppedException e) {
                    throw e;
                } catch (IOException e) {
                    if (state.cancelled) throw new StoppedException(false);
                    if (state.paused) throw new StoppedException(true);
                    last = e;
                    boolean stalled = conn.stalled;
                    conn.stalled = false;
                    if (attempt >= MAX_TRANSFER_RETRIES || !(stalled || isRetryable(state, e))) {
                        if (stalled) throw new StallException();
                        throw e;
                    }
                    sleepBeforeRetry(state, conn, e, attempt, null);
                }
            }
            throw last != null ? last : new IOException("播放列表拉取失败");
        } finally {
            state.transfers.remove(conn);
        }
    }

    private static String fetchTextOnce(Download item, TaskState state, ConnState conn, String url) throws IOException {
        // data: 内嵌清单（爱奇艺解析返回 data:application/vnd.apple.mpegurl;base64,...）：
        // 直接解码，不发网络请求。分片须为绝对地址，相对分片在 downloadHls 处明确报错。
        if (url != null && url.regionMatches(true, 0, "data:", 0, 5)) {
            String text = com.fongmi.android.tv.player.DataManifest.decode(url);
            if (TextUtils.isEmpty(text)) throw new IOException("内嵌播放列表解码失败，无法下载");
            LAST_FINAL_URL.set(url);
            return text;
        }
        if (url == null || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            throw new IOException("播放列表地址不是可下载的网络地址");
        }
        Request.Builder builder = new Request.Builder().url(url);
        applyHeaders(builder, url, item);
        Call call = client().newCall(builder.build());
        conn.call = call;
        touch(conn);
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) throw new HttpException(response.code(), retryAfterMs(response));
            LAST_FINAL_URL.set(response.request().url().toString());
            ResponseBody body = response.body();
            if (body == null) throw new IOException("服务器没有返回内容");
            String text = body.string();
            touch(conn);
            if (TextUtils.isEmpty(text)) throw new IOException("服务器没有返回内容");
            return text;
        } catch (IOException e) {
            if (state.cancelled) throw new StoppedException(false);
            if (state.paused) throw new StoppedException(true);
            throw e;
        } finally {
            if (conn.call == call) conn.call = null;
        }
    }

    /** 瞬时错误才重试：看门狗取消、普通 IOException、HTTP 429/5xx；其余 4xx 是直链问题，重试原地址没用。 */
    private static boolean isRetryable(TaskState state, IOException e) {
        if (e instanceof HttpException) {
            int code = ((HttpException) e).code;
            return code == 429 || code >= 500;
        }
        String message = e.getMessage();
        // 本地落盘类错误重试也解决不了，快速失败写明原因。
        if (message != null && (message.contains("无法保存") || message.contains("无法创建")
                || message.contains("播放列表"))) return false;
        return true;
    }

    /** 退避等待（2s/5s/10s，429 尊重 Retry-After 上限 30s），分片睡眠以便暂停/取消/同集失败立即打断。 */
    private static void sleepBeforeRetry(TaskState state, ConnState conn, IOException e, int attempt,
                                         AtomicReference<Throwable> abort) throws IOException {
        // 退避加随机抖动：两集同时卡死时不要同一秒一起重试再撞服务器限流。
        long delay = RETRY_BACKOFF_MS[Math.min(attempt, RETRY_BACKOFF_MS.length - 1)]
                + java.util.concurrent.ThreadLocalRandom.current().nextInt(1000);
        if (e instanceof HttpException) delay = Math.max(delay, Math.min(((HttpException) e).retryAfterMs, 30_000));
        touch(conn);
        long deadline = SystemClock.uptimeMillis() + delay;
        while (SystemClock.uptimeMillis() < deadline) {
            checkStopped(state);
            checkAborted(abort);
            try {
                Thread.sleep(Math.min(100, Math.max(1, deadline - SystemClock.uptimeMillis())));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                checkStopped(state);
                checkAborted(abort);
                throw new IOException("下载被中断");
            }
        }
        checkStopped(state);
        checkAborted(abort);
        touch(conn);
    }

    private static long retryAfterMs(Response response) {
        String value = response.header("Retry-After");
        if (TextUtils.isEmpty(value)) return 0;
        try {
            return Math.max(0, Long.parseLong(value.trim())) * 1000;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /** 补请求头：复用 DownloadCenter 头表（精确/host/兜底匹配），没有则用记录自带 headers。 */
    private static void applyHeaders(Request.Builder builder, String url, Download item) {
        Map<String, String> headers = DownloadCenter.headersFor(url);
        if (headers == null || headers.isEmpty()) headers = DownloadCenter.parseHeaders(item.getHeadersJson());
        if (headers == null) return;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            if ("Range".equalsIgnoreCase(entry.getKey())) continue;
            builder.header(entry.getKey(), entry.getValue());
        }
    }

    private static OkHttpClient client() {
        OkHttpClient current = client;
        if (current == null) {
            synchronized (FileDownloadEngine.class) {
                if (client == null) {
                    // 借播放器 client 的拦截器/DNS/代理，但连接池与 dispatcher 独立：
                    // 共用池时播放侧的死连接/淘汰会波及下载，两集同时卡死也无从隔离。
                    // 池容纳并行分片的全部连接（总并发封顶 9，见 segmentParallelism），
                    // 分片下完连接回池、下一分片同 host 直接复用，省掉反复 TLS 握手。
                    Dispatcher dispatcher = new Dispatcher();
                    dispatcher.setMaxRequests(32);
                    dispatcher.setMaxRequestsPerHost(16);
                    client = OkHttp.player().newBuilder()
                            .dispatcher(dispatcher)
                            .connectionPool(new ConnectionPool(16, 5, TimeUnit.MINUTES))
                            .connectTimeout(15, TimeUnit.SECONDS)
                            .readTimeout(45, TimeUnit.SECONDS)
                            .writeTimeout(30, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(true)
                            .build();
                }
                current = client;
            }
        }
        return current;
    }

    // ------------------------- 进度 -------------------------

    /**
     * 进度写 Room（约 1 秒节流，终态立即写）。并行分片多线程调用，全部方法 synchronized：
     * HLS 按分片数算百分比、已下字节 = 已完成分片 + 各在途分片 partial 之和（速度统计据此汇总），
     * 总大小按已下分片均值估算；渐进式按字节算百分比。
     */
    private static final class Progress {
        private final String downloadId;
        private final int totalSegments;
        private int doneSegments;
        private long downloadedBytes;
        /** HLS 已完成分片字节；分片没下完时下载页速度/字节也要动，不能假装 0 速，见 partialByFile。 */
        private long completedBytes;
        /**
         * 各在途文件（分片/密钥/init）已下字节，按目标路径记账：重试续传时覆盖同一条目不重复计数，
         * 分片完成时移除并转入 completedBytes，两步在同一把锁内完成，汇总不重不漏。
         */
        private final Map<String, Long> partialByFile = new HashMap<>();
        private long lastWriteMs;

        Progress(String downloadId, int totalSegments) {
            this.downloadId = downloadId;
            this.totalSegments = totalSegments;
            if (totalSegments > 0) SEGMENT_INFO.put(downloadId, new int[]{0, totalSegments});
        }

        boolean isSegmentMode() {
            return totalSegments > 0;
        }

        synchronized void onSegmentDone(String key, long segmentBytes) {
            doneSegments++;
            if (totalSegments > 0) SEGMENT_INFO.put(downloadId, new int[]{doneSegments, totalSegments});
            completedBytes += segmentBytes;
            partialByFile.remove(key);
            downloadedBytes = completedBytes;
            write(false);
        }

        synchronized void onPartialBytes(String key, long written) {
            partialByFile.put(key, written);
            write(false);
        }

        /** 密钥/init 段下完后清掉其 partial（不计入分片字节，与顺序下载时一致）。 */
        synchronized void clearPartial(String key) {
            partialByFile.remove(key);
        }

        synchronized void onBytes(long written, long total) {
            downloadedBytes = written;
            int percent = total > 0 ? (int) Math.min(99, written * 100 / total) : -1;
            write(false, percent, total);
        }

        synchronized void finish() {
            write(true);
        }

        private void write(boolean force) {
            int percent = totalSegments > 0 ? (int) Math.min(99, doneSegments * 100L / totalSegments) : -1;
            long total = -1;
            if (totalSegments > 0 && doneSegments > 0) total = completedBytes * totalSegments / doneSegments;
            write(force, percent, total);
        }

        private void write(boolean force, int percent, long total) {
            long now = SystemClock.uptimeMillis();
            if (!force && now - lastWriteMs < 1000) return;
            lastWriteMs = now;
            long bytes = downloadedBytes;
            if (totalSegments > 0) {
                bytes = completedBytes;
                for (long partial : partialByFile.values()) bytes += partial;
            }
            long snapshotBytes = bytes;
            updateRoom(downloadId, row -> {
                // 暂停/失败后在途分片的进度回调不能把状态顶回下载中。
                if (row.isDone() || row.isPaused() || row.isFailed()) return;
                row.setStatus(Download.DOWNLOADING);
                row.setDownloadedBytes(snapshotBytes);
                if (total > 0) row.setTotalBytes(total);
                if (percent >= 0) row.setPercent(percent);
            });
            FileDownloadService.refresh(App.get());
        }
    }

    // ------------------------- 工具 -------------------------

    static File downloadRoot() {
        return new File(Path.tv(), "Download");
    }

    /**
     * downloadId 是否可安全拼进文件路径：必须是单个路径段（非空、不含 / \、
     * 不是 . 或 ..）。正常 id 是 md5；恢复记录 id 来自文件名也满足。
     * 不合法时删除/定位一律不碰文件系统，防空 id/前缀匹配把整个 Download 目录删掉。
     */
    static boolean isSafeDownloadId(String downloadId) {
        return !TextUtils.isEmpty(downloadId)
                && !downloadId.contains("/") && !downloadId.contains("\\")
                && !downloadId.equals(".") && !downloadId.equals("..")
                && downloadId.indexOf('\0') < 0;
    }

    /**
     * 删这一集的全部本地文件（HLS 目录、单文件、meta 旁车、.part），返回删前收集的
     * 路径供清相册索引。只删目标集自己的：{@code <root>/<id>} 目录与
     * {@code <root>/<id>.<ext>} 文件，全部按 canonical 路径核对父目录，
     * 绝不删 localPath 的父目录（旧逻辑 localPath 指向根目录下文件时父目录
     * 一旦与 root 非 canonical 相等，就会把整个 Download 目录递归删掉，
     * 其他剧记录还在、文件全没），也不按裸前缀匹配（必须带 {@code id + "."} 边界）。
     */
    private static java.util.List<String> deleteFiles(String downloadId, String localPath) {
        java.util.List<String> paths = new ArrayList<>();
        if (!isSafeDownloadId(downloadId)) return paths;
        try {
            File root = downloadRoot().getCanonicalFile();
            java.util.Set<File> targets = new java.util.LinkedHashSet<>();
            File dir = new File(root, downloadId).getCanonicalFile();
            if (root.equals(dir.getParentFile())) targets.add(dir);
            File[] files = root.listFiles((parent, name) -> name.startsWith(downloadId + "."));
            if (files != null) {
                for (File file : files) {
                    File canonical = file.getCanonicalFile();
                    if (root.equals(canonical.getParentFile())) targets.add(canonical);
                }
            }
            if (!TextUtils.isEmpty(localPath)) {
                String path = localPath.startsWith("file://") ? localPath.substring("file://".length()) : localPath;
                File local = new File(path).getCanonicalFile();
                // localPath 只认两种归属：自己 id 目录里的文件，或根目录下 id.<ext> 文件。
                // 指向别的集/别的目录/根目录本身时一律不删，防记录脏数据误删他人文件。
                boolean ownDirFile = dir.equals(local.getParentFile());
                boolean ownRootFile = root.equals(local.getParentFile()) && local.getName().startsWith(downloadId + ".");
                if (ownDirFile || ownRootFile) targets.add(local);
            }
            for (File target : targets) collectPaths(target, paths);
            for (File target : targets) deleteRecursively(root, target);
        } catch (Exception ignored) {
            // canonical 化失败时宁可不删文件，也不能冒险误删；残留由恢复扫描/下次删除处理。
        }
        return paths;
    }

    private static void collectPaths(File file, java.util.List<String> paths) {
        if (file == null || !file.exists()) return;
        paths.add(file.getAbsolutePath());
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) collectPaths(child, paths);
        }
    }

    private static boolean hasDownloadFiles(String downloadId) {
        File[] files = downloadRoot().listFiles((dir, name) -> name.startsWith(downloadId + "."));
        return files != null && files.length > 0;
    }

    /** 递归删除，但每层都核对 canonical 路径仍在下载根目录内且不是根目录本身。 */
    private static void deleteRecursively(File root, File file) {
        if (file == null || !file.exists()) return;
        try {
            File canonical = file.getCanonicalFile();
            String rootPath = root.getCanonicalPath();
            if (canonical.getPath().equals(rootPath)) return;
            if (!canonical.getPath().startsWith(rootPath + File.separator)) return;
            if (canonical.isDirectory()) {
                File[] children = canonical.listFiles();
                if (children != null) for (File child : children) deleteRecursively(root, child);
            }
            canonical.delete();
        } catch (Exception ignored) {
        }
    }

    private static long dirSize(File dir) {
        long size = 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        for (File file : files) size += file.isDirectory() ? dirSize(file) : file.length();
        return size;
    }

    private static void writeTextAtomic(File target, String text) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (target.exists()) target.delete();
        if (!tmp.renameTo(target)) throw new IOException("无法生成本地播放列表");
    }

    /** 相对 URI 按清单 URL 解析成绝对地址。 */
    private static String resolve(String baseUrl, String uri) {
        if (TextUtils.isEmpty(uri)) return uri;
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri;
        HttpUrl base = HttpUrl.parse(baseUrl);
        if (base == null) return uri;
        HttpUrl resolved = base.resolve(uri);
        return resolved != null ? resolved.toString() : uri;
    }

    private static final Pattern ATTR_PATTERN = Pattern.compile("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)");

    private static String attr(String line, String name) {
        Matcher matcher = ATTR_PATTERN.matcher(line);
        while (matcher.find()) {
            if (name.equalsIgnoreCase(matcher.group(1))) {
                String value = matcher.group(2);
                if (value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length() - 1);
                }
                return value;
            }
        }
        return null;
    }

    private static String replaceAttr(String line, String name, String value) {
        Matcher matcher = ATTR_PATTERN.matcher(line);
        StringBuffer out = new StringBuffer();
        boolean replaced = false;
        while (matcher.find()) {
            if (!replaced && name.equalsIgnoreCase(matcher.group(1))) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(name + "=\"" + value + "\""));
                replaced = true;
            }
        }
        matcher.appendTail(out);
        if (!replaced) out.append(',').append(name).append("=\"").append(value).append('"');
        return out.toString();
    }

    /** 从 URL 路径取扩展名（白名单内才保留），取不到返回 fallback。 */
    private static String extensionOf(String url, String fallback) {
        if (TextUtils.isEmpty(url)) return fallback;
        String path = url;
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot <= slash || dot == path.length() - 1) return fallback;
        String ext = path.substring(dot).toLowerCase(Locale.US);
        switch (ext) {
            case ".ts":
            case ".m4s":
            case ".mp4":
            case ".mkv":
            case ".mov":
            case ".flv":
            case ".webm":
            case ".aac":
            case ".mp3":
            case ".m4a":
                return ext;
            default:
                return fallback;
        }
    }

    private static String extensionOfMime(String mimeType) {
        if (TextUtils.isEmpty(mimeType)) return ".mp4";
        String lower = mimeType.toLowerCase(Locale.US);
        if (lower.contains("matroska")) return ".mkv";
        if (lower.contains("quicktime")) return ".mov";
        if (lower.contains("webm")) return ".webm";
        if (lower.contains("flv")) return ".flv";
        return ".mp4";
    }

    private static void checkStopped(TaskState state) throws StoppedException {
        if (state.cancelled) throw new StoppedException(false);
        if (state.paused) throw new StoppedException(true);
    }

    /** 仅 WiFi 开着且当前不在 WiFi：停下等 WiFi（状态回排队，调度器稍后重试）。 */
    private static void checkWifi(TaskState state) throws StoppedException {
        if (DownloadSetting.isWifiOnly() && !isWifiConnected(App.get())) {
            synchronized (LOCK) {
                scheduleWifiRetryLocked();
            }
            throw new StoppedException(true, true);
        }
    }

    static boolean isWifiConnected(Context context) {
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

    private interface RowUpdater {
        void update(Download row);
    }

    /** 读最新行再改再存，避免覆盖其它字段；Room 允许主线程查询，这里在工作线程直接写。 */
    private static void updateRoom(String downloadId, RowUpdater updater) {
        // 删除中旧任务的进度/状态不要写到同 id 的新记录上。
        if (DownloadRecovery.isDeleting(downloadId)) return;
        try {
            Download row = Download.find(downloadId);
            if (row == null) return;
            updater.update(row);
            row.save();
        } catch (Exception ignored) {
        }
    }

    /** 失败短原因（中文），风格与 DownloadCenter.ProgressListener 一致。 */
    private static String shortReason(Exception error) {
        if (error == null) return "未知错误";
        if (error instanceof StallException) return "连接停滞无进展";
        if (error instanceof HttpException) {
            int code = ((HttpException) error).code;
            if (code == 401 || code == 403 || code == 404 || code == 410) return "直链已失效（HTTP " + code + "）";
            if (code == 429) return "服务器限流（HTTP 429）";
            if (code >= 500) return "服务器错误（HTTP " + code + "）";
            return "服务器拒绝请求（HTTP " + code + "）";
        }
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        String name = cause.getClass().getSimpleName();
        if ("SocketTimeoutException".equals(name)) return "连接超时，已自动重试";
        if ("UnknownHostException".equals(name)) return "网络无法连接";
        if ("ConnectException".equals(name)) return "无法连接服务器，已自动重试";
        if ("SSLException".equals(name) || "SSLHandshakeException".equals(name)) return "安全连接失败";
        String message = error.getMessage();
        if (!TextUtils.isEmpty(message) && message.startsWith("HTTP ")) return "服务器拒绝请求（" + message + "）";
        if (!TextUtils.isEmpty(message) && isChinese(message)) return message;
        return DownloadCenter.ProgressListener.shortReason(error);
    }

    private static boolean isChinese(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\u4e00' && c <= '\u9fff') return true;
        }
        return false;
    }
}
