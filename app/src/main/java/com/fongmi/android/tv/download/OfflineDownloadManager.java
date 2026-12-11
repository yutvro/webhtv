package com.fongmi.android.tv.download;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.database.DatabaseProvider;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.offline.DefaultDownloadIndex;
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory;
import androidx.media3.exoplayer.offline.DownloadManager;
import androidx.media3.exoplayer.offline.DownloadRequest;
import androidx.media3.exoplayer.offline.DownloaderFactory;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.player.exo.MediaSourceFactory;
import com.fongmi.android.tv.setting.DownloadSetting;
import com.github.catvod.net.OkHttp;
import com.fongmi.android.tv.utils.Task;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Media3 下载管理器单例。
 *
 * <p>关键设计：</p>
 * <ul>
 *   <li>缓存：复用 {@link MediaSourceFactory#getCache()} 的同一个 {@code SimpleCache}，
 *   离线播放时 Exo 的 {@code CacheDataSource} 才能直接命中下载内容；不要另外建缓存目录。</li>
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
            // 不要把缓存实例写死：webhtv 的播放缓存会按容量释放重建
            //（MediaSourceFactory.releaseCacheSession / rebuildCacheLocked），写死后下载管理器
            // 仍引用已释放的旧缓存，一用就抛异常，全部下载 0 字节失败。每次创建数据源时
            // 现取最新的缓存实例，缓存重建后下载自动用新实例。缓存出错时忽略缓存走网络
            //（与播放侧一致），避免缓存问题直接导致下载失败。
            // 注意：DefaultDownloaderFactory 要求 CacheDataSource.Factory，不能用
            // DataSource.Factory 的 lambda；用匿名子类重写三个 create 方法刷新缓存。
            CacheDataSource.Factory cacheDataSourceFactory = new CacheDataSource.Factory() {
                @Override
                public CacheDataSource createDataSource() {
                    refreshCache();
                    return super.createDataSource();
                }

                @Override
                public CacheDataSource createDataSourceForDownloading() {
                    refreshCache();
                    return super.createDataSourceForDownloading();
                }

                @Override
                public CacheDataSource createDataSourceForRemovingDownload() {
                    refreshCache();
                    return super.createDataSourceForRemovingDownload();
                }

                private void refreshCache() {
                    Cache currentCache = MediaSourceFactory.getCache();
                    if (currentCache != null) setCache(currentCache);
                }
            };
            cacheDataSourceFactory.setUpstreamDataSourceFactory(upstreamFactory);
            cacheDataSourceFactory.setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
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
        OfflineDownloadService.addDownload(App.get(), buildRequest(item));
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
        if (DownloadEligibility.isHls(resolvedUrl, mimeType)) {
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
