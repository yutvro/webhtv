package com.fongmi.android.tv.utils;

import android.content.Intent;
import android.net.Uri;
import android.os.StatFs;
import android.text.TextUtils;

import androidx.core.content.FileProvider;

import com.bumptech.glide.Glide;
import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.loader.BaseLoader;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.service.PlaybackService;
import com.github.catvod.utils.Path;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URLConnection;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public class FileUtil {

    public static File getWall(int index) {
        return Path.files("wallpaper_" + index);
    }

    public static File getWallCache() {
        return Path.files("wallpaper_cache");
    }

    public static void openFile(File file) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setDataAndType(getShareUri(file), FileUtil.getMimeType(file.getName()));
        App.get().startActivity(intent);
    }

    public static void gzipCompress(File target) {
        byte[] buffer = new byte[16384];
        try (FileInputStream is = new FileInputStream(target); GZIPOutputStream os = new GZIPOutputStream(new FileOutputStream(target.getAbsolutePath() + ".gz"))) {
            int read;
            while ((read = is.read(buffer)) > 0) os.write(buffer, 0, read);
        } catch (IOException e) {
            e.printStackTrace();
        } finally {
            Path.clear(target);
        }
    }

    public static void gzipDecompress(File target, File path) {
        byte[] buffer = new byte[16384];
        try (GZIPInputStream is = new GZIPInputStream(new BufferedInputStream(new FileInputStream(target))); BufferedOutputStream os = new BufferedOutputStream(new FileOutputStream(path))) {
            int read;
            while ((read = is.read(buffer)) != -1) os.write(buffer, 0, read);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static void zipDecompress(File target, File path) {
        try (ZipFile zip = new ZipFile(target)) {
            Enumeration<?> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = (ZipEntry) entries.nextElement();
                File out = new File(path, entry.getName());
                if (entry.isDirectory()) out.mkdirs();
                else Path.copy(zip.getInputStream(entry), out);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    // 设置页“缓存”数字的统计口径 = 这里的可安全清理缓存 + 缓存根目录临时文件，
    // 与点“清理缓存”实际删掉的范围一致。不含下载文件（TV/Download 与 DASH 下载缓存
    // exo-download）、爬虫插件（jar/js/py，深度清理才删）和登录态/蜘蛛状态文件。
    private static final Set<String> SAFE_CACHE_DIRS = new LinkedHashSet<>(Arrays.asList(
            "exo", "mpv_hls", "mpv-demuxer-cache", "mpv_lut_shaders", "fontconfig",
            "image_manager_disk_cache", "epg", "lyrics", "karaoke_tracks",
            "webhome_ext", "webhome_raw", "jpa", "thunder", "login-state-learning",
            "exo-ass", "data-hls"
    ));
    // 无自身上限的缓存目录：启动时按最后修改时间 LRU 压回上限（字节）。
    // exo/mpv_hls 有各自的 LRU 上限（见 DiskCacheCapacityPolicy），不在这里按文件删，
    // 以免破坏 SimpleCache 索引/协调器状态；image_manager_disk_cache/webhome_raw
    // 分别由 Glide/OkHttp 的 DiskLruCache 自行限容。
    private static final String[] TRIM_DIRS = {
            "thunder", "jpa", "mpv-demuxer-cache", "webhome_ext", "karaoke_tracks",
            "login-state-learning", "epg", "lyrics", "fontconfig", "mpv_lut_shaders",
            "exo-ass", "data-hls"
    };
    private static final long[] TRIM_LIMITS = {
            512L * 1024 * 1024, 256L * 1024 * 1024, 512L * 1024 * 1024, 64L * 1024 * 1024,
            64L * 1024 * 1024, 64L * 1024 * 1024, 32L * 1024 * 1024, 32L * 1024 * 1024,
            32L * 1024 * 1024, 32L * 1024 * 1024, 32L * 1024 * 1024, 32L * 1024 * 1024
    };
    // 备份/同步过程在缓存根目录生成的中间临时包；进程被杀时会残留（单个可达 GB 级）。
    private static final String[] ORPHAN_TEMP_PREFIXES = {
            "webhtv-sync-", "webhtv-login-state-", "webhtv-mpv-sync-",
            "webhtv-git-restore-", "bak-"
    };
    private static final long ORPHAN_TEMP_MIN_AGE_MS = 5 * 60_000L;
    private static final long DEMUXER_MIN_AGE_MS = 60 * 60_000L;
    private static final Set<String> PLAYBACK_CACHE_DIRS = Set.of("exo", "mpv_hls", "mpv-demuxer-cache");
    private static final Set<String> PLUGIN_CACHE_DIRS = Set.of("jar", "js", "py");
    private static final Set<String> SAFE_TEMP_SUFFIXES = Set.of(".apk", ".zip", ".tmp", ".log");

    public static void clearCache(Callback callback) {
        clearCache(false, callback);
    }

    public static void clearCache(boolean includePlugins, Callback callback) {
        try {
            Glide.get(App.get()).clearMemory();
        } catch (Throwable ignored) {
        }
        Task.execute(() -> {
            clearSafeCache(Path.cache(), PlaybackService.isRunning(), includePlugins);
            if (includePlugins) {
                BaseLoader.get().clear();
            }
            App.post(callback::success);
        });
    }

    public static void clearSafeCache(File cacheRoot, boolean playbackRunning, boolean includePlugins) {
        if (cacheRoot == null || !cacheRoot.exists()) return;
        for (String dirName : SAFE_CACHE_DIRS) {
            if (playbackRunning && PLAYBACK_CACHE_DIRS.contains(dirName)) continue;
            if ("image_manager_disk_cache".equals(dirName)) {
                try {
                    Glide.get(App.get()).clearDiskCache();
                } catch (Throwable ignored) {
                }
            }
            Path.clear(new File(cacheRoot, dirName));
        }
        if (includePlugins) {
            for (String pluginDir : PLUGIN_CACHE_DIRS) {
                Path.clear(new File(cacheRoot, pluginDir));
            }
        }
        File[] children = cacheRoot.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child == null || !child.isFile()) continue;
            if (isSafeTempFile(child.getName())) Path.clear(child);
        }
    }

    /** 启动时后台修剪缓存：清孤儿临时包 + 无上限目录 LRU 压回上限。不碰下载文件。 */
    public static void trimCacheAsync() {
        Task.execute(() -> {
            try {
                trimCache(Path.cache(), System.currentTimeMillis());
            } catch (Throwable ignored) {
            }
        });
    }

    public static void trimCache(File cacheRoot, long nowMillis) {
        if (cacheRoot == null || !cacheRoot.exists()) return;
        File[] children = cacheRoot.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child == null || !child.isFile()) continue;
                if (nowMillis - child.lastModified() < ORPHAN_TEMP_MIN_AGE_MS) continue;
                if (isOrphanTemp(child.getName()) || "restore-legacy".equals(child.getName())) Path.clear(child);
            }
        }
        for (int i = 0; i < TRIM_DIRS.length; i++) {
            long minAge = "mpv-demuxer-cache".equals(TRIM_DIRS[i]) ? DEMUXER_MIN_AGE_MS : 0;
            trimDirLru(new File(cacheRoot, TRIM_DIRS[i]), TRIM_LIMITS[i], nowMillis, minAge);
        }
    }

    private static boolean isOrphanTemp(String name) {
        if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".zip")) return false;
        for (String prefix : ORPHAN_TEMP_PREFIXES) if (name.startsWith(prefix)) return true;
        return false;
    }

    /** 把目录压到 limit 以内：按最后修改时间从旧到新删文件（只删 minAgeMs 之前的文件）。 */
    static void trimDirLru(File dir, long limitBytes, long nowMillis, long minAgeMs) {
        if (dir == null || !dir.isDirectory() || limitBytes < 0) return;
        List<File> files = new ArrayList<>();
        collectFiles(dir, files);
        long total = 0;
        for (File file : files) total += Math.max(0, file.length());
        if (total <= limitBytes) return;
        files.sort(Comparator.comparingLong(File::lastModified).thenComparing(File::getName));
        for (File file : files) {
            if (total <= limitBytes) break;
            if (nowMillis - file.lastModified() < minAgeMs) continue;
            long length = Math.max(0, file.length());
            Path.clear(file);
            if (!file.exists()) total -= length;
        }
    }

    private static void collectFiles(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child == null) continue;
            if (child.isDirectory()) collectFiles(child, out);
            else if (child.isFile()) out.add(child);
        }
    }

    public static void getCacheSize(Callback callback) {
        Task.execute(() -> {
            String usage = byteCountToDisplaySize(getSafeCacheSize(Path.cache()));
            App.post(() -> callback.success(usage));
        });
    }

    public static long getSafeCacheSize(File cacheRoot) {
        if (cacheRoot == null || !cacheRoot.exists()) return 0;
        long total = 0;
        for (String dirName : SAFE_CACHE_DIRS) {
            total += getDirectorySize(new File(cacheRoot, dirName));
        }
        File[] children = cacheRoot.listFiles();
        if (children == null) return total;
        for (File child : children) {
            if (child != null && child.isFile() && isSafeTempFile(child.getName())) {
                total += child.length();
            }
        }
        return total;
    }

    private static boolean isSafeTempFile(String name) {
        if (name == null || name.isEmpty()) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String suffix : SAFE_TEMP_SUFFIXES) {
            if (lower.endsWith(suffix)) return true;
        }
        return false;
    }

    public static long getDirectorySize(File dir) {
        long size = 0;
        if (dir == null) return 0;
        if (dir.isDirectory()) {
            for (File file : Path.list(dir)) {
                long child = getDirectorySize(file);
                if (size > Long.MAX_VALUE - child) return Long.MAX_VALUE;
                size += child;
            }
        }
        else size = dir.length();
        return size;
    }

    public static long getAvailableStorageSpace(File file) {
        return getStorageSpace(file).availableBytes();
    }

    public static StorageSpace getStorageSpace(File file) {
        try {
            File target = existingPath(file);
            if (target == null) return StorageSpace.unavailable();
            StatFs stat = new StatFs(target.getAbsolutePath());
            return StorageSpace.of(stat.getAvailableBytes(), stat.getTotalBytes());
        } catch (Exception e) {
            return StorageSpace.unavailable();
        }
    }

    private static File existingPath(File file) {
        File target = file;
        while (target != null && !target.exists()) target = target.getParentFile();
        return target;
    }

    public record StorageSpace(boolean available, long availableBytes, long totalBytes) {

        public static StorageSpace of(long availableBytes, long totalBytes) {
            boolean valid = availableBytes >= 0 && totalBytes > 0 && availableBytes <= totalBytes;
            return valid ? new StorageSpace(true, availableBytes, totalBytes) : unavailable();
        }

        public static StorageSpace unavailable() {
            return new StorageSpace(false, 0, 0);
        }
    }

    public static Uri getShareUri(String path) {
        return getShareUri(new File(path.replace("file://", "")));
    }

    public static Uri getShareUri(File file) {
        return FileProvider.getUriForFile(App.get(), App.get().getPackageName() + ".provider", file);
    }

    private static String getMimeType(String fileName) {
        String mimeType = URLConnection.guessContentTypeFromName(fileName);
        return TextUtils.isEmpty(mimeType) ? "*/*" : mimeType;
    }

    public static String byteCountToDisplaySize(long size) {
        if (size <= 0) return ResUtil.getString(R.string.none);
        String[] units = new String[]{"bytes", "KB", "MB", "GB", "TB"};
        int digitGroups = (int) (Math.log10(size) / Math.log10(1024));
        return new DecimalFormat("#,##0.#").format(size / Math.pow(1024, digitGroups)) + " " + units[digitGroups];
    }
}
