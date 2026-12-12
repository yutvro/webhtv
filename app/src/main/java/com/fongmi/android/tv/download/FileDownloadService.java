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
 * 本地文件下载的保活服务：下载进行中显示进度通知。
 * 引擎（{@link FileDownloadEngine}）在有任务时 start、进度变化时 refresh、无任务时通知本服务自停。
 *
 * <p>刻意不用 startForegroundService：它有系统死线，任何竞态（refresh 里 stopService 抢先、
 * startForeground 抛错被吞、主线程繁忙）都会抛 ForegroundServiceDidNotStartInTimeException
 * 把整个 App 崩掉（真机已复现多次）。改普通 startService 后没有死线，onStartCommand 里
 * 尽力 startForeground 挂通知，失败也无妨；下载线程在引擎里，不依赖本服务存活。
 */
public class FileDownloadService extends Service {

    public static final int FOREGROUND_NOTIFICATION_ID = 1002;
    public static final String CHANNEL_ID = "download_file";
    private static final String ACTION_STOP = "com.fongmi.android.tv.download.STOP_FILE_DOWNLOAD_SERVICE";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForegroundWithNotification();
        } catch (Throwable ignored) {
            // 普通服务无死线，挂不上前台通知也只是少个通知，绝不崩。
        }
        if (!FileDownloadEngine.hasWork()) {
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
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

    /** 有下载任务时启动保活服务。普通 startService，后台被系统拒绝时静默，下载线程本身不受影响。 */
    public static void start(Context context) {
        if (context == null) return;
        try {
            context.startService(new Intent(context, FileDownloadService.class));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 进度/状态变化后刷新通知；无任务时发 stop intent 让服务自己停（不在外部 stopService，
     * 避免与刚发出的 start 竞态）。通知刷新失败一律静默。
     */
    public static void refresh(Context context) {
        if (context == null) return;
        if (!FileDownloadEngine.hasWork()) {
            try {
                context.startService(new Intent(context, FileDownloadService.class).setAction(ACTION_STOP));
            } catch (Throwable ignored) {
                // 后台启动被拒时服务多半也不在跑，撤掉残留通知即可。
                try {
                    NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                    if (manager != null) manager.cancel(FOREGROUND_NOTIFICATION_ID);
                } catch (Throwable ignoredToo) {
                }
            }
            return;
        }
        ensureChannel(context);
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            try {
                manager.notify(FOREGROUND_NOTIFICATION_ID, buildNotification(context));
            } catch (Throwable ignored) {
            }
        }
    }
}
