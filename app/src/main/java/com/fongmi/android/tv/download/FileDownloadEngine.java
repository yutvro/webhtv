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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * OK影视式本地文件下载引擎：HLS 分片逐个落盘 + 生成本地 m3u8，MP4/渐进式 Range 断点续传落盘。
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
    private static final Deque<String> QUEUE = new ArrayDeque<>();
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
    private static volatile OkHttpClient client;

    private FileDownloadEngine() {
    }

    private static final class TaskState {
        volatile boolean paused;
        volatile boolean cancelled;
        volatile Call call;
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

    /** 入队（已在队列/下载中则忽略）。状态由调用方先置 QUEUED 写 Room。 */
    public static void enqueue(Download item) {
        if (item == null || TextUtils.isEmpty(item.getId())) return;
        // 批量占位记录直链还没解析出来，不能进引擎（会把占位误判成下载失败）。
        if (TextUtils.isEmpty(item.getResolvedUrl())) return;
        DownloadCenter.registerHeaders(item.getResolvedUrl(), DownloadCenter.parseHeaders(item.getHeadersJson()));
        synchronized (LOCK) {
            TaskState state = STATES.computeIfAbsent(item.getId(), id -> new TaskState());
            state.paused = false;
            state.cancelled = false;
            if (ACTIVE.contains(item.getId()) || QUEUE.contains(item.getId())) return;
            QUEUE.offer(item.getId());
        }
        pump();
    }

    /** 暂停：中断当前传输，已下分片/已下字节保留，状态置 PAUSED。 */
    public static void pause(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        TaskState state = STATES.computeIfAbsent(downloadId, id -> new TaskState());
        state.paused = true;
        Call call = state.call;
        if (call != null) call.cancel();
        synchronized (LOCK) {
            QUEUE.remove(downloadId);
        }
        updateRoom(downloadId, item -> {
            if (item.isActive()) item.setStatus(Download.PAUSED);
        });
        FileDownloadService.refresh(App.get());
    }

    /** 继续：清暂停标记重新入队，从断点续传。 */
    public static void resume(Download item) {
        if (item == null) return;
        updateRoom(item.getId(), row -> {
            row.setStatus(Download.QUEUED);
            row.setFailureReason(null);
        });
        enqueue(item);
    }

    /** 取消并删除本地文件（目录/单文件），Room 记录由调用方删。容错：文件不存在不报错。 */
    public static void cancelAndDelete(String downloadId, String localPath) {
        if (downloadId != null) SEGMENT_INFO.remove(downloadId);
        if (TextUtils.isEmpty(downloadId)) return;
        TaskState state = STATES.computeIfAbsent(downloadId, id -> new TaskState());
        state.cancelled = true;
        state.paused = false;
        Call call = state.call;
        if (call != null) call.cancel();
        synchronized (LOCK) {
            QUEUE.remove(downloadId);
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
        deleteFiles(downloadId, localPath);
        STATES.remove(downloadId);
        FileDownloadService.refresh(App.get());
    }

    /** App 启动恢复：Room 里未完成（排队/下载中）的非 DASH 记录重新入队续传。 */
    public static void restore() {
        for (Download item : Download.getAll()) {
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
                ACTIVE.add(id);
                toStart.add(id);
            }
        }
        for (String id : toStart) {
            Thread thread = new Thread(() -> runTask(id), "file-download-" + id.substring(0, Math.min(8, id.length())));
            thread.setDaemon(true);
            thread.start();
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
            updateRoom(downloadId, row -> {
                row.setStatus(Download.DOWNLOADING);
                row.setFailureReason(null);
            });
            FileDownloadService.refresh(App.get());
            if (DownloadEligibility.isHls(item.getResolvedUrl(), item.getMimeType())) {
                downloadHls(item, state);
            } else {
                downloadProgressive(item, state);
            }
        } catch (StoppedException e) {
            if (e.wifiWait && !state.cancelled && !state.paused) {
                // 仅 WiFi 且不在 WiFi：回排队，15 秒后自动重试（连上 WiFi 即续传）。
                updateRoom(downloadId, row -> {
                    if (!row.isDone()) row.setStatus(Download.QUEUED);
                });
                SCHEDULER.schedule(() -> {
                    Download row = Download.find(downloadId);
                    if (row != null && row.isActive()) enqueue(row);
                }, 15, TimeUnit.SECONDS);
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
                updateRoom(downloadId, row -> {
                    row.setStatus(Download.FAILED);
                    row.setFailureReason(reason);
                });
            }
        } finally {
            state.call = null;
            synchronized (LOCK) {
                ACTIVE.remove(downloadId);
            }
            FileDownloadService.refresh(App.get());
            pump();
        }
    }

    // ------------------------- HLS -------------------------

    private static void downloadHls(Download item, TaskState state) throws IOException {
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
            downloadToFile(item, state, resolve(baseUrl, entry.getKey()), new File(dir, entry.getValue()), null, progress);
        }
        for (Map.Entry<String, String> entry : mapFiles.entrySet()) {
            downloadToFile(item, state, resolve(baseUrl, entry.getKey()), new File(dir, entry.getValue()), null, progress);
        }
        for (Segment segment : segments) {
            checkStopped(state);
            checkWifi(state);
            File target = new File(dir, segment.fileName);
            if (target.exists() && target.length() > 0) {
                progress.onSegmentDone(target.length());
                continue;
            }
            downloadToFile(item, state, resolve(baseUrl, segment.uri), target, segment.byteRange, progress);
            progress.onSegmentDone(target.length());
        }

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
        writeTextAtomic(new File(dir, localName), out.toString());
        progress.finish();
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

    private static void downloadProgressive(Download item, TaskState state) throws IOException {
        File root = downloadRoot();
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
    private static void downloadToFile(Download item, TaskState state, String url, File target, String byteRange, Progress progress) throws IOException {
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
        state.call = call;
        try (Response response = call.execute()) {
            if (response.code() == 416 && existing > 0) {
                // Range 超出文件大小：本地已有完整文件。
                if (!directToTarget && part.exists() && !part.renameTo(target)) throw new IOException("无法保存下载文件");
                progress.onBytes(existing, existing);
                return;
            }
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
            ResponseBody body = response.body();
            if (body == null) throw new IOException("服务器没有返回内容");
            boolean append = response.code() == 206 && existing > 0;
            long total = totalFromResponse(response, append ? existing : 0);
            File outFile = directToTarget ? target : part;
            long written = append ? existing : 0;
            try (InputStream in = body.byteStream();
                 FileOutputStream out = new FileOutputStream(outFile, append)) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    checkStopped(state);
                    out.write(buffer, 0, n);
                    written += n;
                    if (!progress.isSegmentMode()) progress.onBytes(written, total);
                }
                out.flush();
            }
            if (total > 0 && written < total) throw new IOException("下载中断，请重试");
            if (!directToTarget) {
                if (target.exists()) target.delete();
                if (!part.renameTo(target)) throw new IOException("无法保存下载文件");
            }
        } catch (IOException e) {
            if (state.cancelled) throw new StoppedException(false);
            if (state.paused) throw new StoppedException(true);
            throw e;
        } finally {
            if (state.call == call) state.call = null;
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

    private static String fetchText(Download item, TaskState state, String url) throws IOException {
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
        state.call = call;
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
            LAST_FINAL_URL.set(response.request().url().toString());
            ResponseBody body = response.body();
            if (body == null) throw new IOException("服务器没有返回内容");
            return body.string();
        } catch (IOException e) {
            if (state.cancelled) throw new StoppedException(false);
            if (state.paused) throw new StoppedException(true);
            throw e;
        } finally {
            if (state.call == call) state.call = null;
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
                    client = OkHttp.player().newBuilder()
                            .connectTimeout(30, TimeUnit.SECONDS)
                            .readTimeout(60, TimeUnit.SECONDS)
                            .build();
                }
                current = client;
            }
        }
        return current;
    }

    // ------------------------- 进度 -------------------------

    /**
     * 进度写 Room（约 1 秒节流，终态立即写）。
     * HLS 按分片数算百分比、累计已下字节，总大小按已下分片均值估算；
     * 渐进式按字节算百分比。
     */
    private static final class Progress {
        private final String downloadId;
        private final int totalSegments;
        private int doneSegments;
        private long downloadedBytes;
        private long lastWriteMs;

        Progress(String downloadId, int totalSegments) {
            this.downloadId = downloadId;
            this.totalSegments = totalSegments;
            if (totalSegments > 0) SEGMENT_INFO.put(downloadId, new int[]{0, totalSegments});
        }

        boolean isSegmentMode() {
            return totalSegments > 0;
        }

        void onSegmentDone(long segmentBytes) {
            doneSegments++;
            if (totalSegments > 0) SEGMENT_INFO.put(downloadId, new int[]{doneSegments, totalSegments});
            downloadedBytes += segmentBytes;
            write(false);
        }

        void onBytes(long written, long total) {
            downloadedBytes = written;
            int percent = total > 0 ? (int) Math.min(99, written * 100 / total) : -1;
            write(false, percent, total);
        }

        void finish() {
            write(true);
        }

        private void write(boolean force) {
            int percent = totalSegments > 0 ? (int) Math.min(99, doneSegments * 100L / totalSegments) : -1;
            long total = -1;
            if (totalSegments > 0 && doneSegments > 0) total = downloadedBytes * totalSegments / doneSegments;
            write(force, percent, total);
        }

        private void write(boolean force, int percent, long total) {
            long now = SystemClock.uptimeMillis();
            if (!force && now - lastWriteMs < 1000) return;
            lastWriteMs = now;
            long bytes = downloadedBytes;
            updateRoom(downloadId, row -> {
                if (row.isDone()) return;
                row.setStatus(Download.DOWNLOADING);
                row.setDownloadedBytes(bytes);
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

    private static void deleteFiles(String downloadId, String localPath) {
        deleteRecursively(new File(downloadRoot(), downloadId));
        File root = downloadRoot();
        File[] files = root.listFiles((dir, name) -> name.startsWith(downloadId + "."));
        if (files != null) for (File file : files) deleteRecursively(file);
        if (!TextUtils.isEmpty(localPath)) {
            File local = new File(localPath);
            // 只删 Download 目录内的文件，防误删。
            if (local.getAbsolutePath().startsWith(root.getAbsolutePath())) {
                deleteRecursively(local);
                File parent = local.getParentFile();
                if (parent != null && !parent.equals(root)) deleteRecursively(parent);
            }
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursively(child);
        }
        file.delete();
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
