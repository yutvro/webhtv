package com.fongmi.android.tv.download;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.database.DatabaseProvider;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.offline.DefaultDownloadIndex;
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory;
import androidx.media3.exoplayer.offline.DownloadHelper;
import androidx.media3.exoplayer.offline.DownloadManager;
import androidx.media3.exoplayer.offline.DownloadRequest;
import androidx.media3.exoplayer.offline.DownloaderFactory;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.MappingTrackSelector;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.setting.DownloadSetting;
import com.github.catvod.net.OkHttp;
import com.fongmi.android.tv.utils.Task;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Media3 下载管理器单例。
 *
 * <p>关键设计：</p>
 * <ul>
 *   <li>缓存：下载专用独立缓存 {@link DownloadCache}（NoOpCacheEvictor，永不驱逐/重建），
 *   不再与在线播放共用 LRU 缓存——共用时已下载内容会被播放缓存驱逐，断网播不了。
 *   离线播放由 MediaSourceFactory 按 offline 标记读这个缓存。</li>
 *   <li>索引：{@link DefaultDownloadIndex} + {@code new StandaloneDatabaseProvider(context)}，
 *   下载状态持久化在 Media3 自己的索引库（默认 exoplayer.db），与 Room 的 Download 表是两份记录，
 *   由 {@link DownloadCenter.ProgressListener} 负责同步。</li>
 *   <li>请求头：{@link DownloadRequest} 本身不带 headers，真正的头表存在
 *   {@link DownloadCenter}（resolvedUrl -&gt; headers），这里只在 OkHttp 层按 URL 补头。
 *   catvod 的 {@code OkHttp.player()} 没有提供加拦截器的入口，但
 *   {@code OkHttpClient.newBuilder()} 会完整复制原 client 的配置（超时、DNS、代理、信任策略、
 *   已有拦截器），所以直接派生一个带拦截器的 client，不改 catvod 的 OkHttp。</li>
 *   <li>线程：DownloadManager 必须在创建它的线程访问。manager 只在 Service 的
 *   {@code getDownloadManager()} 里创建（主线程），所以 listener 回调也在主线程；
 *   本类的入队 / 暂停 / 继续 / 删除统一走 {@link OfflineDownloadService} 的静态 send* 方法
 *  （service 在主线程转发给 manager），只有 {@link #getDownload(String)} 读索引库、
 *   {@link #setMaxParallelDownloads(int)} 会做线程保护。</li>
 * </ul>
 */
@OptIn(markerClass = UnstableApi.class)
public final class OfflineDownloadManager {

    /** pause 时用的 stopReason；resume 时用 {@code Download.STOP_REASON_NONE}（0）。 */
    public static final int STOP_REASON_PAUSED = 1;

    private static volatile DownloadManager manager;
    private static int maxParallelDownloads = -1;

    private OfflineDownloadManager() {
    }

    /**
     * 取单例 DownloadManager，不存在则创建。实际只在 Service 的 getDownloadManager() 里创建（主线程），
     * 这里加 synchronized 是防并发重复创建。创建涉及磁盘 IO（打开索引库）。
     */
    public static synchronized DownloadManager getManager(Context context) {
        if (manager == null) {
            Context appContext = context.getApplicationContext();
            DatabaseProvider databaseProvider = new StandaloneDatabaseProvider(appContext);
            DefaultDownloadIndex downloadIndex = new DefaultDownloadIndex(databaseProvider);
            DataSource.Factory upstreamFactory = new OkHttpDataSource.Factory(createDownloadClient());
            // 下载专用独立缓存（见 DownloadCache）：永不驱逐/重建，不存在引用已释放缓存的问题。
            // 不加 FLAG_IGNORE_CACHE_ON_ERROR：缓存写失败必须让下载明确失败，
            // 否则会出现“下载完成但内容没存进去”的假下载。
            CacheDataSource.Factory cacheDataSourceFactory = new CacheDataSource.Factory().setCache(DownloadCache.get()).setUpstreamDataSourceFactory(upstreamFactory);
            DownloaderFactory downloaderFactory = new DefaultDownloaderFactory(cacheDataSourceFactory, Runnable::run);
            manager = new DownloadManager(appContext, downloadIndex, downloaderFactory);
            manager.setRequirements(DownloadManager.DEFAULT_REQUIREMENTS);
            manager.setMaxParallelDownloads(maxParallelDownloads > 0 ? maxParallelDownloads : DownloadSetting.getMaxConcurrent());
            // 进度同步到 Room，只注册一次。
            manager.addListener(new DownloadCenter.ProgressListener());
            // 预热请求头表：App 重启后，未完成的下载恢复时仍需要 headers。
            Task.executeSerial(DownloadCenter::ensureHeadersRestored);
        }
        return manager;
    }

    /**
     * 下载用的 OkHttpClient：复用播放器 client 的全部配置，只追加一个请求头拦截器。
     * 不改 catvod 的 OkHttp，见类注释。
     */
    private static OkHttpClient createDownloadClient() {
        return OkHttp.player().newBuilder().addInterceptor(new DownloadHeaderInterceptor()).build();
    }

    /**
     * 给下载请求补 headers。DownloadRequest 本身不带 headers，真正的头表在 DownloadCenter。
     * 精确匹配不到时按 host 匹配——HLS 的分片地址和 m3u8 地址不同，但通常同 host，
     * 不补头很多源的分片会 403。已有的请求头（如 Media3 的 Range）不覆盖。
     */
    private static final class DownloadHeaderInterceptor implements Interceptor {
        @Override
        public Response intercept(Chain chain) throws IOException {
            Request request = chain.request();
            Map<String, String> headers = DownloadCenter.headersFor(request.url().toString());
            if (headers == null || headers.isEmpty()) return chain.proceed(request);
            Request.Builder builder = request.newBuilder();
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (request.header(entry.getKey()) == null) builder.header(entry.getKey(), entry.getValue());
            }
            return chain.proceed(builder.build());
        }
    }

    /** 入队一个下载：先把 headers 登记到头表，再把 DownloadRequest 交给 DownloadService。 */
    public static void enqueue(Download item) {
        if (item == null || TextUtils.isEmpty(item.getResolvedUrl())) return;
        DownloadCenter.registerHeaders(item.getResolvedUrl(), DownloadCenter.parseHeaders(item.getHeadersJson()));
        if (DownloadEligibility.isDash(item.getResolvedUrl(), item.getMimeType())) {
            enqueueDash(item);
        } else {
            OfflineDownloadService.addDownload(App.get(), buildRequest(item));
        }
    }

    /** DASH 选轨 prepare 的超时：清单拉不到就回退普通入队，不能让下载卡死在选轨阶段。 */
    private static final long DASH_PREPARE_TIMEOUT_MS = 20_000;

    /**
     * DASH 入队前先选轨：不带 streamKeys 的请求会把清单里全部清晰度码率都下下来
     * （哔哩一集能膨胀数倍）。用 {@link DownloadHelper} 解析清单，只选最高码率的
     * 一条视频轨 + 一条音频轨，得到带 streamKeys 的请求再入队。
     *
     * <p>prepare 是异步回调（回调在主线程），enqueue 本身不阻塞；prepare 失败、
     * 超时、选轨异常或选不出轨时一律回退 {@link #buildRequest} 普通入队。
     * 数据源复用下载 client 的请求头拦截器（清单/分片同走补头逻辑）；
     * MediaItem 不设 customCacheKey，getDownloadRequest 透传 null，保持
     * 「清单按 resolvedUrl 索引、离线播放靠原样地址命中」的现有约束。</p>
     */
    private static void enqueueDash(Download item) {
        DownloadHelper helper;
        try {
            MediaItem mediaItem = new MediaItem.Builder()
                    .setUri(item.getResolvedUrl())
                    .setMimeType(MimeTypes.APPLICATION_MPD)
                    .build();
            DataSource.Factory dataSourceFactory = new OkHttpDataSource.Factory(createDownloadClient());
            helper = new DownloadHelper.Factory()
                    .setDataSourceFactory(dataSourceFactory)
                    .setRenderersFactory(new DefaultRenderersFactory(App.get()))
                    .create(mediaItem);
        } catch (Throwable e) {
            android.util.Log.w("OfflineDownloadManager", "dash helper create failed, fallback: " + item.getResolvedUrl(), e);
            OfflineDownloadService.addDownload(App.get(), buildRequest(item));
            return;
        }
        AtomicBoolean settled = new AtomicBoolean(false);
        Handler handler = new Handler(Looper.getMainLooper());
        Runnable timeout = () -> {
            if (!settled.compareAndSet(false, true)) return;
            android.util.Log.w("OfflineDownloadManager", "dash prepare timeout, fallback: " + item.getResolvedUrl());
            releaseQuietly(helper);
            OfflineDownloadService.addDownload(App.get(), buildRequest(item));
        };
        handler.postDelayed(timeout, DASH_PREPARE_TIMEOUT_MS);
        try {
            helper.prepare(new DownloadHelper.Callback() {
                @Override
                public void onPrepared(DownloadHelper prepared, boolean tracksInfoAvailable) {
                    if (!settled.compareAndSet(false, true)) return;
                    handler.removeCallbacks(timeout);
                    DownloadRequest request = null;
                    try {
                        if (tracksInfoAvailable) request = buildDashRequest(prepared, item);
                    } catch (Throwable e) {
                        android.util.Log.w("OfflineDownloadManager", "dash track select failed, fallback: " + item.getResolvedUrl(), e);
                    } finally {
                        releaseQuietly(prepared);
                    }
                    OfflineDownloadService.addDownload(App.get(), request != null ? request : buildRequest(item));
                }

                @Override
                public void onPrepareError(DownloadHelper prepared, IOException e) {
                    if (!settled.compareAndSet(false, true)) return;
                    handler.removeCallbacks(timeout);
                    android.util.Log.w("OfflineDownloadManager", "dash prepare failed, fallback: " + item.getResolvedUrl(), e);
                    releaseQuietly(prepared);
                    OfflineDownloadService.addDownload(App.get(), buildRequest(item));
                }
            });
        } catch (Throwable e) {
            if (settled.compareAndSet(false, true)) {
                handler.removeCallbacks(timeout);
                android.util.Log.w("OfflineDownloadManager", "dash prepare start failed, fallback: " + item.getResolvedUrl(), e);
                releaseQuietly(helper);
                OfflineDownloadService.addDownload(App.get(), buildRequest(item));
            }
        }
    }

    private static void releaseQuietly(DownloadHelper helper) {
        try {
            helper.release();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 从已 prepare 的 helper 里选轨并构建带 streamKeys 的请求：
     * 每 period 只留最高码率视频轨 + 最高码率音频轨（优先设备能解的轨，
     * 避免选了 AV1/HEVC 最高码率却离线播不了），其余类型全部禁用。
     * 选不出任何轨或 streamKeys 为空返回 null，调用方回退普通入队。
     */
    @Nullable
    private static DownloadRequest buildDashRequest(DownloadHelper helper, Download item) {
        int periodCount = helper.getPeriodCount();
        if (periodCount <= 0) return null;
        boolean anySelected = false;
        for (int periodIndex = 0; periodIndex < periodCount; periodIndex++) {
            MappingTrackSelector.MappedTrackInfo mapped = helper.getMappedTrackInfo(periodIndex);
            TrackSelectionOverride video = bestTrackOverride(mapped, C.TRACK_TYPE_VIDEO);
            TrackSelectionOverride audio = bestTrackOverride(mapped, C.TRACK_TYPE_AUDIO);
            if (video == null && audio == null) continue;
            TrackSelectionParameters.Builder builder = new TrackSelectionParameters.Builder();
            if (video != null) builder.setOverrideForType(video);
            else builder.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true);
            if (audio != null) builder.setOverrideForType(audio);
            else builder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true);
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);
            builder.setTrackTypeDisabled(C.TRACK_TYPE_IMAGE, true);
            builder.setTrackTypeDisabled(C.TRACK_TYPE_METADATA, true);
            builder.setTrackTypeDisabled(C.TRACK_TYPE_CAMERA_MOTION, true);
            helper.clearTrackSelections(periodIndex);
            helper.addTrackSelection(periodIndex, builder.build());
            anySelected = true;
        }
        if (!anySelected) return null;
        DownloadRequest request = helper.getDownloadRequest(item.getId(), buildRequestData(item));
        return request.streamKeys.isEmpty() ? null : request;
    }

    /** 某类型最高码率轨的 override：先在设备支持（FORMAT_HANDLED）的轨里选，没有再放宽到全部轨。 */
    @Nullable
    private static TrackSelectionOverride bestTrackOverride(MappingTrackSelector.MappedTrackInfo mapped, int trackType) {
        TrackGroup bestGroup = null;
        int bestIndex = -1;
        long bestScore = -1;
        boolean bestSupported = false;
        for (int rendererIndex = 0; rendererIndex < mapped.getRendererCount(); rendererIndex++) {
            if (mapped.getRendererType(rendererIndex) != trackType) continue;
            TrackGroupArray groups = mapped.getTrackGroups(rendererIndex);
            for (int groupIndex = 0; groupIndex < groups.length; groupIndex++) {
                TrackGroup group = groups.get(groupIndex);
                for (int trackIndex = 0; trackIndex < group.length; trackIndex++) {
                    boolean supported = mapped.getTrackSupport(rendererIndex, groupIndex, trackIndex) == C.FORMAT_HANDLED;
                    if (bestSupported && !supported) continue;
                    long score = trackScore(group.getFormat(trackIndex));
                    if ((supported && !bestSupported) || score > bestScore) {
                        bestGroup = group;
                        bestIndex = trackIndex;
                        bestScore = score;
                        bestSupported = supported;
                    }
                }
            }
        }
        return bestGroup == null ? null : new TrackSelectionOverride(bestGroup, bestIndex);
    }

    /** 码率优先（average/peak 取大者），清单没写码率时用分辨率估算，避免全是 -1 时乱选。 */
    private static long trackScore(Format format) {
        long bitrate = Math.max(format.averageBitrate, format.peakBitrate);
        if (bitrate > 0) return bitrate;
        if (format.width > 0 && format.height > 0) return (long) format.width * format.height;
        return 0;
    }

    /** 暂停：stopReason 置 1，下载进入 STATE_STOPPED，断点保留在缓存里。 */
    public static void pause(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        OfflineDownloadService.setStopReason(App.get(), downloadId, STOP_REASON_PAUSED);
    }

    /** 继续：stopReason 清零，下载从断点恢复。 */
    public static void resume(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        OfflineDownloadService.setStopReason(App.get(), downloadId, androidx.media3.exoplayer.offline.Download.STOP_REASON_NONE);
    }

    /** 从 Media3 移除：取消下载并删除已缓存的数据。 */
    public static void remove(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        OfflineDownloadService.removeDownload(App.get(), downloadId);
    }

    /**
     * 读 Media3 索引里的下载状态，manager 还没创建过返回 null（此时不可能有进行中的下载）。
     * 索引查询标了 @WorkerThread，这里是单行查询，UI 线程调用也可以接受。
     */
    @Nullable
    public static androidx.media3.exoplayer.offline.Download getDownload(String downloadId) {
        DownloadManager current = manager;
        if (current == null || TextUtils.isEmpty(downloadId)) return null;
        try {
            return current.getDownloadIndex().getDownload(downloadId);
        } catch (IOException e) {
            return null;
        }
    }

    /** 设置最大并行下载数（1~3，见 DownloadSetting），manager 已创建时在它的线程上应用。 */
    public static void setMaxParallelDownloads(int max) {
        maxParallelDownloads = Math.max(1, max);
        DownloadManager current = manager;
        if (current != null) {
            new Handler(current.getApplicationLooper()).post(() -> current.setMaxParallelDownloads(maxParallelDownloads));
        }
    }

    private static DownloadRequest buildRequest(Download item) {
        String resolvedUrl = item.getResolvedUrl();
        String mimeType = item.getMimeType();
        DownloadRequest.Builder builder = new DownloadRequest.Builder(item.getId(), Uri.parse(resolvedUrl));
        if (DownloadEligibility.isDash(resolvedUrl, mimeType)) {
            builder.setMimeType(MimeTypes.APPLICATION_MPD);
            // 同 HLS：customCacheKey 必须为 null，清单按 resolvedUrl、分片按各自 URI 索引；
            // 离线播放用同一 resolvedUrl 请求清单，才能命中下载缓存（哔哩代理清单地址
            // 带 player_ts 时间戳，靠 Room 里存的原样地址对齐，不要改写）。
        } else if (DownloadEligibility.isHls(resolvedUrl, mimeType)) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8);
            // 注意：DownloadRequest 文档要求 HLS / DASH / SmoothStreaming 的 customCacheKey 必须为 null，
            // 分片按各自 URI 索引；只有 progressive 下载才用 resolvedUrl 做缓存键。
        } else {
            // 探测到的 mime 优先（无扩展名的直链靠它）；否则沿用旧的 URL 扩展名推断。
            if (!TextUtils.isEmpty(mimeType) && mimeType.startsWith("video/")) builder.setMimeType(mimeType);
            else if (resolvedUrl.toLowerCase().contains(".mp4")) builder.setMimeType(MimeTypes.VIDEO_MP4);
            builder.setCustomCacheKey(resolvedUrl);
        }
        builder.setData(buildRequestData(item));
        return builder.build();
    }

    /** 随请求持久化在索引库里的剧集信息（通知标题、恢复展示用；不要放 headers，headers 走拦截器头表）。 */
    private static byte[] buildRequestData(Download item) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("vodName", item.getVodName());
        data.put("episodeName", item.getEpisodeName());
        data.put("episodeUrl", item.getEpisodeUrl());
        data.put("historyKey", item.getHistoryKey());
        return App.gson().toJson(data).getBytes(StandardCharsets.UTF_8);
    }

    /** 从 DownloadRequest.data 里还原标题（前台通知用），解析失败返回 null。 */
    @Nullable
    public static String requestTitle(byte[] data) {
        if (data == null || data.length == 0) return null;
        try {
            Map<String, String> map = App.gson().fromJson(new String(data, StandardCharsets.UTF_8), new TypeToken<Map<String, String>>() {
            }.getType());
            if (map == null) return null;
            String vodName = map.get("vodName");
            String episodeName = map.get("episodeName");
            if (TextUtils.isEmpty(vodName)) return TextUtils.isEmpty(episodeName) ? null : episodeName;
            return TextUtils.isEmpty(episodeName) ? vodName : vodName + " " + episodeName;
        } catch (Exception e) {
            return null;
        }
    }
}
