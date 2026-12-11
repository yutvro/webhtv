package com.fongmi.android.tv.download;

import android.app.Notification;
import android.content.Context;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.offline.DownloadManager;
import androidx.media3.exoplayer.offline.DownloadNotificationHelper;
import androidx.media3.exoplayer.offline.DownloadRequest;
import androidx.media3.exoplayer.offline.DownloadService;
import androidx.media3.exoplayer.scheduler.Requirements;
import androidx.media3.exoplayer.scheduler.Scheduler;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.ResUtil;

import java.util.List;

/**
 * 后台下载服务：包住 {@link OfflineDownloadManager} 的单例，让下载在 App 退到后台后继续跑。
 *
 * <p>签名按 Media3 1.8.0 核对过：</p>
 * <ul>
 *   <li>构造：{@code DownloadService(int, long, String, int, int)}，5 参构造会在 Android 8+ 自动建
 *   NotificationChannel（channelId "download"，名字用 R.string.download_notification_channel，
 *   描述传 0 即无描述），与官方 DemoDownloadService 的写法一致。</li>
 *   <li>抽象方法：{@code getDownloadManager()}、{@code getScheduler()}、
 *   {@code getForegroundNotification(List<Download>, int)}——1.8.0 是 List 形式，
 *   不是单 Download 形式。</li>
 *   <li>{@code getScheduler()} 返回 null：手动下载，不用 JobScheduler/WorkManager；
 *   因此 Manifest 里的 RESTART intent-filter 目前也不会被触发，只是按官方示例保留。</li>
 *   <li>控制全部走静态 send* 方法：它们用显式 Intent（component 直接指向本类），
 *   不依赖 intent-filter；RESTART filter 只是给未来 Scheduler 预留。</li>
 * </ul>
 *
 * <p>注意：DownloadService 在 onCreate 里调 {@code DownloadManager.resumeDownloads()}，
 * 所以 App 被强杀后重启，只要有人调 {@link #startService(Context)}（或新入队一个下载），
 * 未完成的下载就会自动从断点恢复；App.onCreate 已在主进程调 startService 接线。</p>
 */
@OptIn(markerClass = UnstableApi.class)
public class OfflineDownloadService extends DownloadService {

    public static final int FOREGROUND_NOTIFICATION_ID = 1001;
    public static final String CHANNEL_ID = "download";

    private DownloadNotificationHelper notificationHelper;

    public OfflineDownloadService() {
        super(FOREGROUND_NOTIFICATION_ID, DEFAULT_FOREGROUND_NOTIFICATION_UPDATE_INTERVAL,
                CHANNEL_ID, R.string.download_notification_channel, /* channelDescriptionResourceId= */ 0);
    }

    @Override
    protected DownloadManager getDownloadManager() {
        return OfflineDownloadManager.getManager(this);
    }

    @Override
    protected @Nullable Scheduler getScheduler() {
        return null;
    }

    @Override
    protected Notification getForegroundNotification(@NonNull List<Download> downloads, @Requirements.RequirementFlags int notMetRequirements) {
        if (notificationHelper == null) notificationHelper = new DownloadNotificationHelper(this, CHANNEL_ID);
        return notificationHelper.buildProgressNotification(this, R.drawable.ic_sync_download, null, message(downloads), downloads, notMetRequirements);
    }

    private String message(List<Download> downloads) {
        for (Download download : downloads) {
            String title = OfflineDownloadManager.requestTitle(download.request.data);
            if (!TextUtils.isEmpty(title)) return ResUtil.getString(R.string.download_notification, title);
        }
        return ResUtil.getString(R.string.download_notification, ResUtil.getString(R.string.download));
    }

    /** 启动服务以恢复未完成的下载（App 启动时调一次即可）。 */
    public static void startService(Context context) {
        DownloadService.start(context, OfflineDownloadService.class);
    }

    /** 入队一个下载请求。 */
    public static void addDownload(Context context, DownloadRequest request) {
        DownloadService.sendAddDownload(context, OfflineDownloadService.class, request, /* foreground= */ false);
    }

    /** 从 Media3 移除一个下载（取消并删缓存）。 */
    public static void removeDownload(Context context, String downloadId) {
        DownloadService.sendRemoveDownload(context, OfflineDownloadService.class, downloadId, /* foreground= */ false);
    }

    /** 设置 stopReason：非 0 暂停，0 继续。 */
    public static void setStopReason(Context context, String downloadId, int stopReason) {
        DownloadService.sendSetStopReason(context, OfflineDownloadService.class, downloadId, stopReason, /* foreground= */ false);
    }
}
