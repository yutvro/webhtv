package com.fongmi.android.tv.setting;

import com.fongmi.android.tv.download.FileDownloadEngine;
import com.fongmi.android.tv.download.OfflineDownloadManager;
import com.github.catvod.utils.Prefers;

/** 离线下载设置（最小可用版：默认值即可，后续 UI 再接）。 */
public class DownloadSetting {

    public static final int MIN_CONCURRENT = 1;
    public static final int MAX_CONCURRENT = 3;

    /** 仅 WiFi 下载。默认关：电视多为有线/ WiFi 均可，误开会导致有线用户下不了。 */
    public static boolean isWifiOnly() {
        return Prefers.getBoolean("download_wifi_only", false);
    }

    public static void putWifiOnly(boolean wifiOnly) {
        Prefers.put("download_wifi_only", wifiOnly);
    }

    public static int getMaxConcurrent() {
        return Math.clamp(Prefers.getInt("download_max_concurrent", 2), MIN_CONCURRENT, MAX_CONCURRENT);
    }

    public static void putMaxConcurrent(int count) {
        int value = Math.clamp(count, MIN_CONCURRENT, MAX_CONCURRENT);
        Prefers.put("download_max_concurrent", value);
        // 并发数立刻对两个引擎生效：文件引擎 pump 补位，Media3 调整并行上限。
        FileDownloadEngine.onMaxConcurrentChanged();
        OfflineDownloadManager.setMaxParallelDownloads(value);
    }

    /** 下载完成后是否自动删除失败/取消的残留。默认开。 */
    public static boolean isAutoCleanup() {
        return Prefers.getBoolean("download_auto_cleanup", true);
    }

    public static void putAutoCleanup(boolean autoCleanup) {
        Prefers.put("download_auto_cleanup", autoCleanup);
    }
}
