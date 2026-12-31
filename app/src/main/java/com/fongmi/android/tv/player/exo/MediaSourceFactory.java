package com.fongmi.android.tv.player.exo;

import static androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS;

import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PriorityTaskManager;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.ts.TsExtractor;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.download.DownloadCache;
import com.fongmi.android.tv.player.exo.ass.AssFontSet;
import com.fongmi.android.tv.player.exo.ass.ExoAssSession;
import com.fongmi.android.tv.player.cache.DiskCacheCapacityPolicy;
import com.fongmi.android.tv.setting.PlaybackPerformanceSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.utils.FileUtil;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;

import java.io.File;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

public class MediaSourceFactory implements MediaSource.Factory {

    /** 离线播放标记（MediaItem tag）：命中时改读下载专用缓存 {@link DownloadCache}。 */
    public static final String OFFLINE_TAG = "offline-download";

    private static final String CONCAT_SOURCE_SEPARATOR = "***";
    private static final String CONCAT_SOURCE_SEPARATOR_REGEX = "\\*\\*\\*";
    private static final String CONCAT_DURATION_SEPARATOR = "|||";
    private static final String CONCAT_DURATION_SEPARATOR_REGEX = "\\|\\|\\|";
    private static final PriorityTaskManager PLAYBACK_PRIORITY_MANAGER = new PriorityTaskManager();
    private static final CacheCapacityState CACHE_CAPACITY_STATE = new CacheCapacityState();

    // The shared player client allows 30s connect/read timeouts. For live
    // that delays error detection past the live window: a hung playlist
    // refresh or segment holds the loader for 30s before the load-error
    // retry can run, while a plain Media3 player (8s defaults) recovers
    // inside the window. EXO playback therefore uses a derivative client
    // (same pool, dispatcher, proxy, DNS and interceptors) with tighter
    // timeouts. Read timeout is inactivity between bytes, not a total
    // transfer budget, so slow-but-moving VOD transfers are unaffected;
    // an endpoint that takes over 15s to first byte now fails into the
    // retry policy instead of succeeding on the first attempt.
    private static final long CONNECT_TIMEOUT_MS = 10_000L;
    private static final long READ_TIMEOUT_MS = 15_000L;
    // Manifest/playlist requests get plain-Media3 timeouts (8s) instead:
    // a hung live playlist refresh otherwise holds the loader for the
    // 15s read timeout per attempt, and with the load-error policy's
    // retries a single refresh can outlive a short live window (50s
    // total, ~25s left from the default position). When the refresh
    // finally lands, the window has slid past the playhead, playback
    // falls behind the live window and recovery seeks back to the
    // default position — the window tail return loop. Failing a hung
    // refresh at 8s keeps recovery inside the window. Segments and
    // progressive media keep the looser timeouts above; only requests
    // {@link #bypassCache(Uri)} already classifies as manifest/live
    // playlist are tightened.
    private static final long MANIFEST_TIMEOUT_MS = 8_000L;
    private static volatile OkHttpClient playbackHttpClient;

    private static StandaloneDatabaseProvider databaseProvider;
    private static Cache cache;

    private static OkHttpClient playbackHttpClient() {
        OkHttpClient client = playbackHttpClient;
        if (client == null) {
            synchronized (MediaSourceFactory.class) {
                client = playbackHttpClient;
                if (client == null) {
                    client = OkHttp.player().newBuilder()
                            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            .writeTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            .addInterceptor(chain -> {
                                okhttp3.Request request = chain.request();
                                if (!bypassCache(Uri.parse(request.url().toString()))) {
                                    return chain.proceed(request);
                                }
                                // A live playlist refresh must not be
                                // answered from a CDN edge cache: a stale
                                // copy freezes the live window for tens
                                // of seconds, playback walks to its tail
                                // and stalls, then the window slides in
                                // one batch jump. Ask for revalidation
                                // unless the source set its own
                                // Cache-Control. Segments are untouched.
                                if (request.header("Cache-Control") == null) {
                                    request = request.newBuilder()
                                            .header("Cache-Control", "no-cache")
                                            .build();
                                }
                                return chain
                                        .withConnectTimeout((int) MANIFEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                                        .withReadTimeout((int) MANIFEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                                        .withWriteTimeout((int) MANIFEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                                        .proceed(request);
                            })
                            .build();
                    playbackHttpClient = client;
                }
            }
        }
        return client;
    }

    /** 缓存重建时通知：下载管理器持有 CacheDataSource.Factory，须跟进最新缓存实例。 */
    public interface CacheListener {
        void onCacheCreated(Cache cache);
    }

    private static final java.util.List<CacheListener> cacheListeners = new java.util.ArrayList<>();

    public static synchronized void addCacheListener(CacheListener listener) {
        if (listener != null && !cacheListeners.contains(listener)) cacheListeners.add(listener);
    }

    public static synchronized void removeCacheListener(CacheListener listener) {
        cacheListeners.remove(listener);
    }

    private static void notifyCacheCreated(Cache created) {
        java.util.List<CacheListener> snapshot;
        synchronized (MediaSourceFactory.class) {
            snapshot = new java.util.ArrayList<>(cacheListeners);
        }
        for (CacheListener listener : snapshot) {
            try {
                listener.onCacheCreated(created);
            } catch (Exception ignored) {
            }
        }
    }

    private final DefaultMediaSourceFactory defaultMediaSourceFactory;
    private OkHttpDataSource.Factory httpDataSourceFactory;
    private DataSource.Factory dataSourceFactory;
    private ExtractorsFactory extractorsFactory;
    @Nullable private final ExoDolbyVisionPlaybackState dolbyVisionPlaybackState;
    @Nullable private final ExoAssSession assSession;

    public MediaSourceFactory() {
        this(null);
    }

    MediaSourceFactory(
            @Nullable ExoDolbyVisionPlaybackState dolbyVisionPlaybackState) {
        this(dolbyVisionPlaybackState, null);
    }

    MediaSourceFactory(@Nullable ExoDolbyVisionPlaybackState dolbyVisionPlaybackState,
            @Nullable ExoAssSession assSession) {
        this.dolbyVisionPlaybackState = dolbyVisionPlaybackState;
        this.assSession = assSession;
        defaultMediaSourceFactory = new DefaultMediaSourceFactory(getDataSourceFactory(), getExtractorsFactory()).setLoadOnlySelectedTracks(PlaybackPerformanceSetting.isLoadOnlySelectedTracksEnabled()).setLoadErrorHandlingPolicy(new ExoLoadErrorHandlingPolicy());
    }

    static DataSource.Factory createUpstreamDataSourceFactory(Map<String, String> headers) {
        OkHttpDataSource.Factory factory = new OkHttpDataSource.Factory(playbackHttpClient());
        applyHeaders(factory, headers);
        DataSource.Factory upstream = new DefaultDataSource.Factory(App.get(), factory);
        DataSource.Factory recovered = new HttpEofRecoveryDataSource.Factory(upstream);
        return new PriorityTaskDataSource.Factory(recovered, PLAYBACK_PRIORITY_MANAGER, C.PRIORITY_PLAYBACK_PRELOAD, true);
    }

    public static synchronized Cache getCache() {
        if (cache != null) return cache;
        File dir = Path.exoCache();
        DiskCacheCapacityPolicy.Decision decision = resolveCapacity(dir, FileUtil.getDirectorySize(dir));
        long capacityBytes = initialCapacityBytes(decision);
        Cache created = new SimpleCache(dir, new LeastRecentlyUsedCacheEvictor(capacityBytes), getDatabaseProvider());
        trimExcessLocked(created, capacityBytes);
        cache = created;
        CACHE_CAPACITY_STATE.recordCreated(capacityBytes);
        if (SpiderDebug.isEnabled()) SpiderDebug.log("exo-cache", "created capacityBytes=%d policy=%s existingBytes=%d availableBytes=%d reserveBytes=%d", capacityBytes, decision.state(), decision.existingCacheBytes(), decision.availableStorageBytes(), decision.reserveBytes());
        notifyCacheCreated(created);
        return created;
    }

    public static synchronized void acquireCacheSession() {
        DiskCacheCapacityPolicy.Decision decision = refreshPendingCacheCapacity();
        if (isReliable(decision) && CACHE_CAPACITY_STATE.canReleasePending()) rebuildCacheLocked("next-player-session");
        CACHE_CAPACITY_STATE.acquireSession();
    }

    public static synchronized void releaseCacheSession() {
        CACHE_CAPACITY_STATE.releaseSession();
        DiskCacheCapacityPolicy.Decision decision = refreshPendingCacheCapacity();
        if (isReliable(decision) && CACHE_CAPACITY_STATE.canReleasePending()) rebuildCacheLocked("last-player-release");
    }

    private static StandaloneDatabaseProvider getDatabaseProvider() {
        if (databaseProvider == null) databaseProvider = new StandaloneDatabaseProvider(App.get());
        return databaseProvider;
    }

    private static DiskCacheCapacityPolicy.Decision resolveCapacity(File dir, long existingCacheBytes) {
        FileUtil.StorageSpace storage = FileUtil.getStorageSpace(dir);
        return DiskCacheCapacityPolicy.resolve(storage.available(), DiskCacheCapacityPolicy.clampPlaybackCacheBytes(PreloadSetting.getPreloadSizeBytes(PlayerSetting.EXO)), existingCacheBytes, storage.availableBytes(), storage.totalBytes());
    }

    private static long initialCapacityBytes(DiskCacheCapacityPolicy.Decision decision) {
        // 存储探测不可用时也不能把已有超限缓存当容量（否则永远不缩）：钳到配置上限。
        if (!isReliable(decision)) {
            long configured = decision.configuredCapacityBytes();
            return configured > 0 ? Math.min(decision.existingCacheBytes(), configured) : decision.existingCacheBytes();
        }
        return decision.effectiveCapacityBytes();
    }

    /**
     * 缓存实例创建时（本进程尚无读者/写者）把已有超限部分按最后访问时间 LRU 清掉。
     * 只靠 evictor 要等下次写入才驱逐，而预载在 reclaim 状态下会暂停写入，超限会一直留着。
     */
    private static void trimExcessLocked(Cache created, long capacityBytes) {
        try {
            long excess = created.getCacheSpace() - capacityBytes;
            if (excess <= 0) return;
            java.util.List<androidx.media3.datasource.cache.CacheSpan> spans = new java.util.ArrayList<>();
            for (String key : created.getKeys()) spans.addAll(created.getCachedSpans(key));
            spans.sort(java.util.Comparator.comparingLong(span -> span.lastTouchTimestamp));
            long removed = 0;
            for (androidx.media3.datasource.cache.CacheSpan span : spans) {
                if (removed >= excess) break;
                long length = Math.max(0, span.length);
                created.removeSpan(span);
                removed += length;
            }
            if (SpiderDebug.isEnabled()) SpiderDebug.log("exo-cache", "trim excessBytes=%d removedBytes=%d capacityBytes=%d", excess, removed, capacityBytes);
        } catch (Throwable e) {
            if (SpiderDebug.isEnabled()) SpiderDebug.log("exo-cache", "trim-failed error=%s", e.getClass().getSimpleName());
        }
    }

    static synchronized long getCacheCapacityBytes() {
        DiskCacheCapacityPolicy.Decision decision = refreshPendingCacheCapacity();
        return cache == null ? initialCapacityBytes(decision) : CACHE_CAPACITY_STATE.actualCapacityBytes();
    }

    static synchronized long getPendingCacheCapacityBytes() {
        refreshPendingCacheCapacity();
        return CACHE_CAPACITY_STATE.pendingCapacityBytes();
    }

    static synchronized ExoCacheWritePolicy.Decision getCacheWriteDecision() {
        DiskCacheCapacityPolicy.Decision capacity = refreshPendingCacheCapacity();
        long actualCapacityBytes = cache == null ? 0 : CACHE_CAPACITY_STATE.actualCapacityBytes();
        return ExoCacheWritePolicy.resolve(capacity, actualCapacityBytes);
    }

    private static DiskCacheCapacityPolicy.Decision refreshPendingCacheCapacity() {
        File dir = Path.exoCache();
        long existingCacheBytes = cache == null ? FileUtil.getDirectorySize(dir) : cache.getCacheSpace();
        DiskCacheCapacityPolicy.Decision decision = resolveCapacity(dir, existingCacheBytes);
        if (isReliable(decision)) CACHE_CAPACITY_STATE.report(decision.effectiveCapacityBytes());
        return decision;
    }

    private static boolean isReliable(DiskCacheCapacityPolicy.Decision decision) {
        return decision.state() != DiskCacheCapacityPolicy.State.UNAVAILABLE;
    }

    private static void rebuildCacheLocked(String reason) {
        if (!releaseCacheLocked(reason)) return;
        try {
            getCache();
        } catch (RuntimeException e) {
            if (SpiderDebug.isEnabled()) SpiderDebug.log("exo-cache", "rebuild-failed reason=%s error=%s", reason, e.getClass().getSimpleName());
        }
    }

    private static boolean releaseCacheLocked(String reason) {
        if (cache == null) return false;
        Cache releasing = cache;
        long actual = CACHE_CAPACITY_STATE.actualCapacityBytes();
        long pending = CACHE_CAPACITY_STATE.pendingCapacityBytes();
        try {
            releasing.release();
            cache = null;
            CACHE_CAPACITY_STATE.recordReleased();
            if (SpiderDebug.isEnabled()) SpiderDebug.log("exo-cache", "released reason=%s actualCapacityBytes=%d pendingCapacityBytes=%d activeSessions=%d", reason, actual, pending, CACHE_CAPACITY_STATE.activeSessions());
            return true;
        } catch (RuntimeException e) {
            if (SpiderDebug.isEnabled()) SpiderDebug.log("exo-cache", "release-failed reason=%s error=%s activeSessions=%d", reason, e.getClass().getSimpleName(), CACHE_CAPACITY_STATE.activeSessions());
            return false;
        }
    }

    static boolean isConcatenatingUrl(String url) {
        return url != null && url.contains(CONCAT_SOURCE_SEPARATOR) && url.contains(CONCAT_DURATION_SEPARATOR);
    }

    @NonNull
    @Override
    public MediaSource.Factory setDrmSessionManagerProvider(@NonNull DrmSessionManagerProvider drmSessionManagerProvider) {
        return this;
    }

    @NonNull
    @Override
    public MediaSource.Factory setLoadErrorHandlingPolicy(@NonNull LoadErrorHandlingPolicy loadErrorHandlingPolicy) {
        return this;
    }

    @NonNull
    @Override
    public @C.ContentType int[] getSupportedTypes() {
        return defaultMediaSourceFactory.getSupportedTypes();
    }

    @NonNull
    @Override
    public MediaSource createMediaSource(@NonNull MediaItem mediaItem) {
        applyHeaders(getHttpDataSourceFactory(), ExoUtil.extractHeaders(mediaItem));
        // 离线播放：读下载专用缓存（永不驱逐），不走在线播放的 LRU 缓存。
        // 上游保留网络：缓存里没有时在线能兜底播，断网则明确报错。
        if (mediaItem.localConfiguration != null && OFFLINE_TAG.equals(mediaItem.localConfiguration.tag)) {
            return new DefaultMediaSourceFactory(getOfflineDataSourceFactory(), Media3DiagnosticBridge.extractors(getExtractorsFactory(), mediaItem))
                    .setLoadOnlySelectedTracks(PlaybackPerformanceSetting.isLoadOnlySelectedTracksEnabled())
                    .setLoadErrorHandlingPolicy(new ExoLoadErrorHandlingPolicy())
                    .createMediaSource(mediaItem);
        }
        String url = mediaItem.requestMetadata.mediaUri != null ? mediaItem.requestMetadata.mediaUri.toString() : "";
        AssFontSet fonts = assSession == null ? null : assSession.beginMediaFonts();
        if (isConcatenatingUrl(url)) return createConcatenatingMediaSource(mediaItem, url);
        if (fonts != null || mediaItem.localConfiguration != null && mediaItem.localConfiguration.tag instanceof com.fongmi.android.tv.player.PlaybackDiagnosticCollector.Context) {
            // Bind the collection to this source's extractors. Old loaders cannot populate a new video.
            // Container ASS needs its attachments even when no external subtitle was configured.
            return new DefaultMediaSourceFactory(getDataSourceFactory(), Media3DiagnosticBridge.extractors(buildExtractorsFactory(fonts), mediaItem))
                    .setLoadOnlySelectedTracks(PlaybackPerformanceSetting.isLoadOnlySelectedTracksEnabled())
                    .setLoadErrorHandlingPolicy(new ExoLoadErrorHandlingPolicy())
                    .createMediaSource(mediaItem);
        }
        else return defaultMediaSourceFactory.createMediaSource(mediaItem);
    }

    private MediaSource createConcatenatingMediaSource(MediaItem mediaItem, String url) {
        ConcatenatingMediaSource2.Builder builder = new ConcatenatingMediaSource2.Builder();
        DefaultMediaSourceFactory sourceFactory = new DefaultMediaSourceFactory(getDataSourceFactory(),
                Media3DiagnosticBridge.extractors(getExtractorsFactory(), mediaItem))
                .setLoadOnlySelectedTracks(PlaybackPerformanceSetting.isLoadOnlySelectedTracksEnabled())
                .setLoadErrorHandlingPolicy(new ExoLoadErrorHandlingPolicy());
        for (String split : url.split(CONCAT_SOURCE_SEPARATOR_REGEX)) {
            String[] info = split.split(CONCAT_DURATION_SEPARATOR_REGEX);
            if (info.length >= 2) builder.add(sourceFactory.createMediaSource(mediaItem.buildUpon().setUri(UrlUtil.uri(info[0])).build()), Long.parseLong(info[1]));
        }
        return builder.build();
    }

    private ExtractorsFactory getExtractorsFactory() {
        if (extractorsFactory == null) extractorsFactory = buildExtractorsFactory(null);
        return extractorsFactory;
    }

    private ExtractorsFactory buildExtractorsFactory(@Nullable AssFontSet fonts) {
            ExtractorsFactory defaults = new DefaultExtractorsFactory()
                    .setTsExtractorFlags(FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
                    .setTsExtractorTimestampSearchBytes(
                            TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES * 10);
            ExtractorsFactory withApe = new ExtractorsFactory() {
                @Override
                public androidx.media3.extractor.Extractor[] createExtractors() {
                    return prependApe(defaults.createExtractors());
                }

                @Override
                public androidx.media3.extractor.Extractor[] createExtractors(
                        Uri uri, Map<String, List<String>> responseHeaders) {
                    return prependApe(defaults.createExtractors(uri, responseHeaders));
                }
            };
            return new DolbyVisionP81ExtractorsFactory(withApe, dolbyVisionPlaybackState, fonts);
    }

    private static androidx.media3.extractor.Extractor[] prependApe(
            androidx.media3.extractor.Extractor[] defaults) {
        androidx.media3.extractor.Extractor[] extractors =
                new androidx.media3.extractor.Extractor[defaults.length + 1];
        extractors[0] = new ApeExtractor();
        System.arraycopy(defaults, 0, extractors, 1, defaults.length);
        return extractors;
    }

    private DataSource.Factory getDataSourceFactory() {
        if (dataSourceFactory == null) {
            DataSource.Factory upstreamFactory = new DefaultDataSource.Factory(App.get(), getHttpDataSourceFactory());
            DataSource.Factory cacheDataSource = new LiveCacheBypassDataSource.Factory(
                    getCacheDataSource(upstreamFactory),
                    new HttpEofRecoveryDataSource.Factory(upstreamFactory));
            DataSource.Factory trackedDataSource = new PlaybackBytePositionDataSource.Factory(cacheDataSource);
            DataSource.Factory prioritized = new PriorityTaskDataSource.Factory(trackedDataSource, PLAYBACK_PRIORITY_MANAGER, C.PRIORITY_PLAYBACK, false);
            // Outermost so cached playlists stay original; filtering reapplies per read.
            dataSourceFactory = new ExoAdPlaylistDataSource.Factory(prioritized, Setting::isAdblock, ExoLiveSignal::current);
        }
        return dataSourceFactory;
    }

    private CacheDataSource.Factory getCacheDataSource(DataSource.Factory upstreamFactory) {
        return new CacheDataSource.Factory()
                .setCache(getCache())
                .setUpstreamDataSourceFactory(new HttpEofRecoveryDataSource.Factory(upstreamFactory))
                .setCacheWriteDataSinkFactory(null)
                .setEventListener(PlaybackCacheMetrics.listener())
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    }

    /** 离线播放数据源：下载专用缓存 + 网络上游（请求头已由 applyHeaders 写入 http 工厂）。 */
    private DataSource.Factory getOfflineDataSourceFactory() {
        return new CacheDataSource.Factory()
                .setCache(DownloadCache.get())
                .setUpstreamDataSourceFactory(new HttpEofRecoveryDataSource.Factory(new DefaultDataSource.Factory(App.get(), getHttpDataSourceFactory())))
                .setCacheWriteDataSinkFactory(null);
    }

    /**
     * Drop any cached copy of a playlist that turned out to be live. The
     * preload helper writes the first-entry playlist into the disk cache
     * before live-ness is known; without eviction a later refresh could
     * be served that stale span. No-op when the cache was never created.
     */
    static synchronized void evictCachedPlaylist(@Nullable Uri uri) {
        if (uri == null || cache == null) return;
        try {
            cache.removeResource(uri.toString());
        } catch (RuntimeException ignored) {
            // Cache eviction is best-effort; the bypass below still keeps
            // known-live playlist reads off the cache.
        }
    }

    /**
     * Whether a request must bypass the disk cache. Manifests and live
     * playlists change under a stable URI (token {@code .m3u} endpoints,
     * {@code live.php} redirects), so a cached span is stale by
     * definition: serving it on refresh pins playback to an old live
     * window and stalls at its edge. Segments and progressive media keep
     * the cache exactly as before.
     */
    static boolean bypassCache(@Nullable Uri uri) {
        if (uri == null) return false;
        if (ExoAdPlaylistDataSource.isKnownLive(uri)) return true;
        String path = uri.getPath();
        if (path == null) return false;
        String lower = path.toLowerCase(java.util.Locale.US);
        return lower.endsWith(".m3u8") || lower.endsWith(".m3u")
                || lower.endsWith(".mpd");
    }

    /**
     * Routes each open either through the disk cache or straight to the
     * network upstream, per {@link #bypassCache(Uri)}. The decision is
     * made at open time because known-live state is learned while
     * playing, after the factory chain is already built.
     */
    private static final class LiveCacheBypassDataSource implements DataSource {

        private final DataSource cached;
        private final DataSource direct;
        private DataSource active;

        LiveCacheBypassDataSource(DataSource cached, DataSource direct) {
            this.cached = cached;
            this.direct = direct;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            cached.addTransferListener(transferListener);
            direct.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            active = bypassCache(dataSpec == null ? null : dataSpec.uri)
                    ? direct : cached;
            return active.open(dataSpec);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            return active.read(buffer, offset, length);
        }

        @Nullable
        @Override
        public Uri getUri() {
            return active == null ? null : active.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return active == null ? Map.of() : active.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            if (active != null) active.close();
            active = null;
        }

        static final class Factory implements DataSource.Factory {

            private final DataSource.Factory cachedFactory;
            private final DataSource.Factory directFactory;

            Factory(DataSource.Factory cachedFactory,
                    DataSource.Factory directFactory) {
                this.cachedFactory = cachedFactory;
                this.directFactory = directFactory;
            }

            @Override
            public DataSource createDataSource() {
                return new LiveCacheBypassDataSource(
                        cachedFactory.createDataSource(),
                        directFactory.createDataSource());
            }
        }
    }

    private OkHttpDataSource.Factory getHttpDataSourceFactory() {
        if (httpDataSourceFactory == null) httpDataSourceFactory = new OkHttpDataSource.Factory(playbackHttpClient());
        return httpDataSourceFactory;
    }

    private static void applyHeaders(OkHttpDataSource.Factory factory, Map<String, String> headers) {
        Map<String, String> sanitized = sanitizeHeaders(headers);
        String userAgent = removeUserAgentHeader(sanitized);
        factory.setUserAgent(userAgent).setDefaultRequestProperties(sanitized);
    }

    static Map<String, String> sanitizeHeaders(Map<String, String> headers) {
        Map<String, String> sanitized = new LinkedHashMap<>();
        if (headers == null || headers.isEmpty()) return sanitized;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            String key = entry.getKey().trim();
            if (key.isEmpty()) continue;
            sanitized.put(key, entry.getValue().trim());
        }
        return sanitized;
    }

    static String removeUserAgentHeader(Map<String, String> headers) {
        String userAgent = null;
        Iterator<Map.Entry<String, String>> iterator = headers.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, String> entry = iterator.next();
            if (!"User-Agent".equalsIgnoreCase(entry.getKey())) continue;
            String value = entry.getValue().trim();
            if (!value.isEmpty()) userAgent = value;
            iterator.remove();
        }
        return userAgent;
    }
}
