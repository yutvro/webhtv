package com.fongmi.android.tv.download;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.ui.activity.DownloadActivity;
import com.fongmi.android.tv.utils.ResUtil;

/**
 * 本地文件下载的前台服务：下载进行中显示进度通知，保活下载线程。
 * 引擎（{@link FileDownloadEngine}）在有任务时 start、进度变化时 refresh、无任务时由本服务自停。
 */
public class FileDownloadService extends Service {

    public static final int FOREGROUND_NOTIFICATION_ID = 1002;
    public static final String CHANNEL_ID = "download_file";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // startForegroundService 启动后必须先 startForeground，哪怕任务已结束，否则系统抛
        // ForegroundServiceDidNotStartInTimeException 崩溃。
        try {
            startForegroundWithNotification();
        } catch (Exception ignored) {
        }
        if (!FileDownloadEngine.hasWork()) {
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startForegroundWithNotification() {
        ensureChannel(this);
        Notification notification;
        try {
            notification = buildNotification(this);
        } catch (Exception e) {
            // 通知构建失败也不能挡住 startForeground，否则系统崩溃。
            notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_sync_download)
                    .setContentTitle(ResUtil.getString(R.string.download))
                    .setOngoing(true)
                    .build();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(FOREGROUND_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(FOREGROUND_NOTIFICATION_ID, notification);
        }
    }

    static Notification buildNotification(Context context) {
        Download item = FileDownloadEngine.firstActiveItem();
        String title = item != null && !TextUtils.isEmpty(item.getVodName()) ? item.getVodName() : ResUtil.getString(R.string.download);
        int percent = item != null ? item.getProgress() : -1;
        Intent intent = new Intent(context, DownloadActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_sync_download)
                .setContentTitle(ResUtil.getString(R.string.download_notification, title))
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        if (percent >= 0) {
            builder.setContentText(percent + "%");
            builder.setProgress(100, percent, false);
        } else {
            builder.setProgress(0, 0, true);
        }
        return builder.build();
    }

    private static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null || manager.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                ResUtil.getString(R.string.download_notification_channel), NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);
    }

    /** 有下载任务时启动前台服务（后台启动被系统拒绝时静默，下载线程本身不受影响）。 */
    public static void start(Context context) {
        if (context == null) return;
        try {
            Intent intent = new Intent(context, FileDownloadService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (Exception ignored) {
        }
    }

    /** 进度/状态变化后刷新通知；无任务时停服务撤通知。 */
    public static void refresh(Context context) {
        if (context == null) return;
        if (!FileDownloadEngine.hasWork()) {
            try {
                context.stopService(new Intent(context, FileDownloadService.class));
            } catch (Exception ignored) {
            }
            return;
        }
        ensureChannel(context);
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            try {
                manager.notify(FOREGROUND_NOTIFICATION_ID, buildNotification(context));
            } catch (Exception ignored) {
            }
        }
    }
}
