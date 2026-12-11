package com.fongmi.android.tv.download;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.NoOpCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;

import com.fongmi.android.tv.App;
import com.github.catvod.utils.Path;

import java.io.File;

/**
 * 下载专用缓存，与在线播放缓存完全独立。
 *
 * <p>此前下载和播放共用同一个 SimpleCache：播放缓存是 LRU（128 MB–2 GB）且会按容量
 * 释放重建，已下载内容会被驱逐或随重建失效，表现为列表显示“已下载”、断网却播不了。
 * 这里单独建一个 {@link NoOpCacheEvictor} 缓存（永不驱逐、永不重建），下载写入、
 * 离线播放读取都走它；删除下载时由 DownloadManager 移除对应数据。
 * 索引表按缓存目录 UID 区分，与播放缓存共用同一个数据库文件互不干扰。</p>
 */
@OptIn(markerClass = UnstableApi.class)
public final class DownloadCache {

    private static Cache cache;

    private DownloadCache() {
    }

    public static synchronized Cache get() {
        if (cache == null) {
            File dir = Path.cache("exo-download");
            if (!dir.exists()) dir.mkdirs();
            cache = new SimpleCache(dir, new NoOpCacheEvictor(), new StandaloneDatabaseProvider(App.get()));
        }
        return cache;
    }
}
