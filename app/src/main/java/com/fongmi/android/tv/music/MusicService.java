package com.fongmi.android.tv.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.media3.common.AudioAttributes.Builder;
import androidx.media3.common.C;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.session.MediaSession;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.impl.CustomTarget;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.net.OkHttp;

import java.util.Map;

/** 后台音乐前台服务；播放时才通过当前洛雪音源解析地址。 */
public class MusicService extends Service implements Player.Listener, AudioManager.OnAudioFocusChangeListener {

    public static final String ACTION_PLAY = "com.fongmi.android.tv.music.PLAY";
    public static final String ACTION_PAUSE = "com.fongmi.android.tv.music.PAUSE";
    public static final String ACTION_RESUME = "com.fongmi.android.tv.music.RESUME";
    public static final String ACTION_NEXT = "com.fongmi.android.tv.music.NEXT";
    public static final String ACTION_PREVIOUS = "com.fongmi.android.tv.music.PREVIOUS";
    public static final String ACTION_SEEK = "com.fongmi.android.tv.music.SEEK";
    public static final String ACTION_SPEED = "com.fongmi.android.tv.music.SPEED";
    public static final String ACTION_STOP = "com.fongmi.android.tv.music.STOP";
    public static final String EXTRA_POSITION = "position";
    public static final String EXTRA_SPEED = "speed";

    private static final String CHANNEL_ID = "music_playback";
    private static final int NOTIFICATION_ID = 7311;

    /** 当前运行实例；退出 App 时靠它同步停播放器/清通知，不等 onDestroy 派发。 */
    private static volatile MusicService instance;

    public static boolean isRunning() {
        return instance != null;
    }

    /**
     * 确认退出 App 时停音乐：同步停播放器、撤前台通知、stopSelf，再 stopService 兜底。
     * 服务未运行时不做任何事（不会为了停止而把服务启起来）。
     * 必须在杀进程前调用：本服务是 START_STICKY，不先显式停掉，进程被杀后系统会把它拉起。
     */
    public static void stopForExit(Context context) {
        MusicService service = instance;
        if (service != null) service.shutdown();
        if (context != null) context.stopService(new Intent(context, MusicService.class));
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExoPlayer player;
    private MediaSession mediaSession;
    private Bitmap coverBitmap;
    private String coverUrl = "";
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean focusGranted;
    private boolean resumeAfterFocus;
    private int generation;

    private final Runnable progress = new Runnable() {
        @Override
        public void run() {
            publish();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        player = new ExoPlayer.Builder(this).build();
        player.setAudioAttributes(new Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(), false);
        player.addListener(this);
        mediaSession = new MediaSession.Builder(this, new ForwardingPlayer(player) {
            @Override
            public void seekToNext() {
                MusicPlayer.next();
            }

            @Override
            public void seekToPrevious() {
                MusicPlayer.previous();
            }

            @Override
            public Player.Commands getAvailableCommands() {
                return super.getAvailableCommands().buildUpon()
                        .add(Player.COMMAND_SEEK_TO_NEXT)
                        .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                        .build();
            }
        }).setId("music").build();
        startForegroundNotification();
        handler.post(progress);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_RESUME : intent.getAction();
        // 停止命令先处理，不要先把前台通知重新挂上去再撤。
        if (ACTION_STOP.equals(action)) {
            shutdown();
            return START_NOT_STICKY;
        }
        // shutdown 后、onDestroy 前又收到播放命令时重新认领实例，保证前台通知能挂上。
        instance = this;
        startForegroundNotification();
        if (ACTION_PLAY.equals(action)) playCurrent();
        else if (ACTION_PAUSE.equals(action)) pause();
        else if (ACTION_RESUME.equals(action)) resume();
        else if (ACTION_NEXT.equals(action)) MusicPlayer.next();
        else if (ACTION_PREVIOUS.equals(action)) MusicPlayer.previous();
        else if (ACTION_SEEK.equals(action)) {
            if (player != null) player.seekTo(Math.max(0, intent.getLongExtra(EXTRA_POSITION, 0)));
            publish();
        } else if (ACTION_SPEED.equals(action)) {
            if (player != null) player.setPlaybackSpeed(intent.getFloatExtra(EXTRA_SPEED, 1f));
        }
        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        handler.removeCallbacks(progress);
        generation++;
        // 兜底清通知：无论走 shutdown、stopService 还是系统销毁，都不留音乐通知。
        stopForeground(STOP_FOREGROUND_REMOVE);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.cancel(NOTIFICATION_ID);
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        if (player != null) {
            player.removeListener(this);
            player.release();
            player = null;
        }
        abandonFocus();
        super.onDestroy();
    }

    @Override
    public void onPlaybackStateChanged(int state) {
        if (state == Player.STATE_ENDED) MusicPlayer.autoNext();
        else publish();
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        publish();
        startForegroundNotification();
    }

    @Override
    public void onPlayerError(PlaybackException error) {
        MusicPlayer.update(false, false, position(), duration(), "播放失败：" + error.getMessage());
        startForegroundNotification();
    }

    @Override
    public void onAudioFocusChange(int focusChange) {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            resumeAfterFocus = player != null && player.isPlaying();
            if (player != null) player.pause();
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            if (player != null) player.setVolume(0.3f);
        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
            if (player != null) {
                player.setVolume(1f);
                // 暂停期间开启成人屏蔽：焦点回来也不自动续播 explicit 歌。
                if (resumeAfterFocus && !isCurrentBlocked()) player.play();
            }
            resumeAfterFocus = false;
        }
        publish();
    }

    /** 当前歌是否被成人屏蔽（旧队列/已下载/收藏切到、或播放中途开启屏蔽）。 */
    private boolean isCurrentBlocked() {
        return MusicUnified.isAdultBlockedStoredTrack(MusicPlayer.current());
    }

    private void playCurrent() {
        MusicTrack track = MusicPlayer.current();
        if (track == null || player == null) return;
        int token = ++generation;
        player.stop();
        player.clearMediaItems();
        // 成人复查在本地文件直播之前：以前下载的 explicit 歌开启屏蔽后
        // 从已下载/旧队列点开也不播本地文件（手机/TV 共用本服务）。
        // 只拦播放，不删文件/记录，关屏蔽后恢复可播。
        if (MusicUnified.isAdultBlockedStoredTrack(track)) {
            MusicPlayer.update(false, false, 0, track.durationMs, "该歌曲已被成人内容屏蔽");
            startForegroundNotification();
            return;
        }
        MusicPlayer.update(false, true, 0, track.durationMs, "");
        startForegroundNotification();
        Task.execute(() -> {
            try {
                // 已下载歌曲优先播本地文件（离线）；其余走统一层容灾解析：
                // 带多源候选时按音质排序逐个试（失败换源），无候选时兼容旧的单源解析。
                MusicT4.Resolved resolved;
                if (track.isLocal() && new java.io.File(track.localPath).exists()) {
                    resolved = new MusicT4.Resolved(Uri.fromFile(new java.io.File(track.localPath)).toString(), null);
                } else {
                    resolved = MusicUnified.resolveSync(track).resolved;
                }
                handler.post(() -> {
                    if (token != generation || player == null) return;
                    if (!requestFocus()) {
                        MusicPlayer.update(false, false, 0, track.durationMs, "无法获取音频焦点");
                        return;
                    }
                    MediaItem mediaItem = new MediaItem.Builder()
                            .setUri(resolved.url)
                            .setMediaId(track.id)
                            .setMediaMetadata(new MediaMetadata.Builder()
                                    .setTitle(track.name)
                                    .setArtist(track.singer)
                                    .setAlbumTitle(track.album)
                                    .setArtworkUri(track.cover == null || track.cover.isEmpty() ? null : Uri.parse(track.cover))
                                    .build())
                            .build();
                    if (resolved.headers.isEmpty()) {
                        player.setMediaItem(mediaItem);
                    } else {
                        player.setMediaSource(new DefaultMediaSourceFactory(dataSourceFactory(resolved.headers))
                                .createMediaSource(mediaItem));
                    }
                    player.prepare();
                    player.setPlaybackSpeed(MusicPlayer.speed());
                    player.play();
                    publish();
                    startForegroundNotification();
                });
            } catch (Exception e) {
                handler.post(() -> {
                    if (token != generation) return;
                    MusicPlayer.update(false, false, 0, track.durationMs, e.getMessage());
                    startForegroundNotification();
                });
            }
        });
    }

    /** 带请求头的数据源（T4 站点直链常要 Referer/UA），本地/文件地址走默认数据源兜底。 */
    private DataSource.Factory dataSourceFactory(Map<String, String> headers) {
        OkHttpDataSource.Factory http = new OkHttpDataSource.Factory(OkHttp.player());
        http.setDefaultRequestProperties(headers);
        return new DefaultDataSource.Factory(this, http);
    }

    private void pause() {
        if (player != null) player.pause();
        publish();
        startForegroundNotification();
    }

    private void resume() {
        if (player == null) return;
        // 暂停后开启成人屏蔽再点播放/通知栏续播：explicit 歌不续播，
        // 停在已暂停状态并报屏蔽原因；关屏蔽后可正常续播/重播。
        if (isCurrentBlocked()) {
            if (player.isPlaying()) player.pause();
            MusicTrack track = MusicPlayer.current();
            MusicPlayer.update(false, false, position(),
                    track == null ? duration() : track.durationMs, "该歌曲已被成人内容屏蔽");
            startForegroundNotification();
            return;
        }
        if (player.getMediaItemCount() == 0) {
            playCurrent();
            return;
        }
        if (requestFocus()) player.play();
        publish();
        startForegroundNotification();
    }

    /**
     * 同步停掉音乐并结束服务：作废未完成的地址解析、停播放器、放弃音频焦点、
     * 撤前台通知、stopSelf。先摘 instance，封面加载/播放状态等异步回调就不会再把通知挂回来。
     */
    private void shutdown() {
        if (instance == this) instance = null;
        generation++;
        resumeAfterFocus = false;
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }
        abandonFocus();
        stopForeground(STOP_FOREGROUND_REMOVE);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.cancel(NOTIFICATION_ID);
        MusicPlayer.update(false, false, position(), duration(), "");
        stopSelf();
    }

    private boolean requestFocus() {
        if (audioManager == null) return true;
        int result;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(this, handler)
                        .build();
            }
            result = audioManager.requestAudioFocus(focusRequest);
        } else {
            result = audioManager.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        focusGranted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return focusGranted;
    }

    private void abandonFocus() {
        if (audioManager == null || !focusGranted) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
        else audioManager.abandonAudioFocus(this);
        focusGranted = false;
    }

    private void publish() {
        if (player == null) return;
        MusicPlayer.update(player.isPlaying(), player.getPlaybackState() == Player.STATE_BUFFERING, position(), duration(), MusicPlayer.error());
    }

    private long position() {
        return player == null ? 0 : Math.max(0, player.getCurrentPosition());
    }

    private long duration() {
        if (player == null) return MusicPlayer.durationMs();
        long duration = player.getDuration();
        return duration == C.TIME_UNSET || duration < 0 ? MusicPlayer.durationMs() : duration;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "音乐播放", NotificationManager.IMPORTANCE_LOW));
        }
    }

    private void startForegroundNotification() {
        // 已 shutdown/销毁后，封面加载等异步回调不许再把通知挂回来。
        if (instance != this) return;
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(NOTIFICATION_ID, notification);
    }

    private Notification buildNotification() {
        MusicTrack track = MusicPlayer.current();
        boolean blocked = MusicUnified.isAdultBlockedStoredTrack(track);
        // 被屏蔽时通知栏不露歌名/歌手/封面，只报屏蔽状态。
        loadCover(blocked ? null : track);
        String title = track == null || blocked ? "音乐" : track.name;
        String text = blocked ? "该歌曲已被成人内容屏蔽"
                : track == null ? "准备播放" : track.subtitle();
        boolean playing = player != null && player.isPlaying();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setLargeIcon(coverBitmap)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .addAction(android.R.drawable.ic_media_previous, "上一首", actionIntent(ACTION_PREVIOUS, 1))
                .addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play, playing ? "暂停" : "播放", actionIntent(playing ? ACTION_PAUSE : ACTION_RESUME, 2))
                .addAction(android.R.drawable.ic_media_next, "下一首", actionIntent(ACTION_NEXT, 3))
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", actionIntent(ACTION_STOP, 4));
        return builder.build();
    }

    private void loadCover(MusicTrack track) {
        String url = track == null ? "" : track.cover;
        if (url == null) url = "";
        if (url.equals(coverUrl)) return;
        coverUrl = url;
        coverBitmap = null;
        if (url.isEmpty()) return;
        String expected = url;
        ImgUtil.load(url, new CustomTarget<Bitmap>() {
            @Override
            public void onResourceReady(@androidx.annotation.NonNull Bitmap resource, @Nullable com.bumptech.glide.request.transition.Transition<? super Bitmap> transition) {
                if (!expected.equals(coverUrl)) return;
                coverBitmap = resource;
                startForegroundNotification();
            }

            @Override
            public void onLoadCleared(@Nullable Drawable placeholder) {
            }
        });
    }

    private PendingIntent actionIntent(String action, int requestCode) {
        Intent intent = new Intent(this, MusicService.class).setAction(action);
        return PendingIntent.getService(this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
