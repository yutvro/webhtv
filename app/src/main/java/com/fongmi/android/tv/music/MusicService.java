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
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.net.OkHttp;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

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
    /** 一首歌播放器层面自动换路（换音质/线路/来源）上限，防整列坏源无限重试。 */
    private static final int MAX_FAILOVER_ATTEMPTS = 12;
    /** 缓冲看门狗：prepare 后这么久还没播起来视为该路地址不可用，自动换下一路。 */
    private static final long BUFFERING_TIMEOUT_MS = 25_000;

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
    /** 正在解析地址（播放器尚无媒体项）：publish 的 loading 必须包含它，否则转圈被进度回调冲掉。 */
    private boolean resolving;
    /** 解析期间用户按了暂停：地址回来只 prepare 不自动播放。 */
    private boolean pauseWhenReady;
    /** 本首歌已播失败的尝试键（来源+线路+音质），换路解析时排除。切歌/手动重播时重置。 */
    private final Set<String> failedAttempts = new HashSet<>();
    /** 本首歌已解析失败的候选标识，换路解析时跳过（由 MusicUnified 回填）。 */
    private final Set<String> skippedCandidates = new HashSet<>();
    private int failoverAttempts;
    private String currentAttemptKey = "";
    /** 换路后要恢复到的位置（中途断流换源不从头播）；0 表示从头。 */
    private long resumePositionMs;
    private boolean failoverToastShown;
    private Runnable bufferingWatchdog;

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
        cancelBufferingWatchdog();
        resolving = false;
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
        if (state == Player.STATE_ENDED) {
            cancelBufferingWatchdog();
            MusicPlayer.autoNext();
        } else {
            // 中途长时间缓冲（断流假死）同样走看门狗换路；恢复 READY 撤狗。
            if (state == Player.STATE_BUFFERING && !resolving) armBufferingWatchdog(generation);
            else if (state == Player.STATE_READY) cancelBufferingWatchdog();
            publish();
        }
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        if (isPlaying) {
            // 真正播起来了：撤缓冲看门狗，换路恢复位置已消费。
            cancelBufferingWatchdog();
            resumePositionMs = 0;
        }
        publish();
        startForegroundNotification();
    }

    /**
     * 播放器报错（典型 Source error：解析返回了地址但 403/404/过期/格式不对，
     * 解析层以为成功）：不直接报错停住，把这一路（来源+线路+音质）排除后
     * 自动换下一路续试，全部试完才报最终失败。旧逻辑只写 error 等 UI 重试，
     * UI 重试又按同一排序拿到同一条死链，等于没换源。
     */
    @Override
    public void onPlayerError(PlaybackException error) {
        cancelBufferingWatchdog();
        String detail = error.getMessage() == null ? "" : error.getMessage();
        failover(detail.isEmpty() ? "播放器报错" : detail);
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
                if (resumeAfterFocus) player.play();
            }
            resumeAfterFocus = false;
        }
        publish();
    }

    /** 新鲜播放一首歌（点歌/切歌/手动重播）：重置换路状态，从最高音质候选开始。 */
    private void playCurrent() {
        failedAttempts.clear();
        skippedCandidates.clear();
        failoverAttempts = 0;
        currentAttemptKey = "";
        resumePositionMs = 0;
        failoverToastShown = false;
        pauseWhenReady = false;
        playCurrentInternal();
    }

    /**
     * 解析并播放当前歌曲。解析走统一层容灾（多源候选逐个试、单源失败跨源搜索恢复），
     * 且排除本首歌已播失败的尝试与已解析失败的候选；本地文件也在统一层优先命中，
     * 本地播不了时同样能换到在线来源，不再单独走一条无容灾的本地路径。
     */
    private void playCurrentInternal() {
        MusicTrack track = MusicPlayer.current();
        if (track == null || player == null) return;
        int token = ++generation;
        cancelBufferingWatchdog();
        resolving = true;
        player.stop();
        player.clearMediaItems();
        MusicPlayer.update(false, true, resumePositionMs, track.durationMs, "");
        startForegroundNotification();
        // 排除集快照：解析在后台线程读，主线程后续换路往集合里加不影响本次。
        Set<String> excludedSnapshot = new HashSet<>(failedAttempts);
        Task.execute(() -> {
            try {
                MusicUnified.ResolvedTrack resolvedTrack =
                        MusicUnified.resolveSyncExcluding(track, excludedSnapshot, skippedCandidates);
                MusicT4.Resolved resolved = resolvedTrack.resolved;
                handler.post(() -> {
                    if (token != generation || player == null) return;
                    resolving = false;
                    if (resolved == null || resolved.url == null || resolved.url.isEmpty()) {
                        // 空地址不直接报错停住：排除这一路自动换下一路。
                        currentAttemptKey = resolvedTrack.attemptKey;
                        failover("播放地址为空");
                        return;
                    }
                    currentAttemptKey = resolvedTrack.attemptKey;
                    if (!requestFocus()) {
                        finalError(track, "无法获取音频焦点");
                        return;
                    }
                    MediaItem mediaItem = new MediaItem.Builder()
                            .setUri(resolved.url)
                            .setMediaId(track.id == null ? "" : track.id)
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
                    if (resumePositionMs > 0) player.seekTo(resumePositionMs);
                    // 用户已暂停时换路回来仍保持暂停，直到用户按播放/切歌才清标志。
                    if (pauseWhenReady) player.pause();
                    else player.play();
                    armBufferingWatchdog(token);
                    publish();
                    startForegroundNotification();
                });
            } catch (Throwable e) {
                // 线程池未捕获异常在 Android 上会杀进程；解析失败只报本首歌失败。
                // 走到这里说明候选+跨源搜索恢复都已试完，是最终失败，不再静默。
                handler.post(() -> {
                    if (token != generation) return;
                    resolving = false;
                    String message = e.getMessage();
                    finalError(track, message == null || message.isEmpty() ? "解析失败" : message);
                });
            }
        });
    }

    /**
     * 播放器层换路：当前这一路（来源+线路+音质）播不了时排除它，自动解析下一路。
     * 中途断流时记住位置，换源后从原位置续播。试满上限才报最终失败；
     * 换路期间保持 loading 状态，UI 的失败重试/切下一首不会提前介入。
     */
    private void failover(String reason) {
        MusicTrack track = MusicPlayer.current();
        if (track == null || player == null) return;
        long pos = position();
        if (pos > 3_000) resumePositionMs = pos;
        if (!currentAttemptKey.isEmpty()) failedAttempts.add(currentAttemptKey);
        currentAttemptKey = "";
        if (failoverAttempts >= MAX_FAILOVER_ATTEMPTS) {
            finalError(track, "已自动尝试其它音质/线路/来源仍无法播放（" + reason + "）");
            return;
        }
        failoverAttempts++;
        if (!failoverToastShown) {
            failoverToastShown = true;
            Notify.show("当前来源无法播放，正在自动切换其它来源…");
        }
        MusicPlayer.update(false, true, resumePositionMs, track.durationMs, "");
        playCurrentInternal();
    }

    /** 最终失败：写错误状态（播放页显示）+ 弹一次提示（列表/迷你条/后台也不静默）。 */
    private void finalError(MusicTrack track, String message) {
        cancelBufferingWatchdog();
        resolving = false;
        String text = message == null || message.isEmpty() ? "播放失败" : message;
        if (!text.startsWith("播放失败")) text = "播放失败：" + text;
        MusicPlayer.update(false, false, position(), track == null ? duration() : track.durationMs, text);
        String name = track == null || track.name == null || track.name.isEmpty() ? "这首歌" : "《" + track.name + "》";
        Notify.show(name + text);
        startForegroundNotification();
    }

    /** 缓冲看门狗：地址给了播放器却长时间播不起来（假死/极慢），按播不了处理换下一路。 */
    private void armBufferingWatchdog(int token) {
        cancelBufferingWatchdog();
        bufferingWatchdog = () -> {
            if (token != generation || player == null || resolving || pauseWhenReady) return;
            if (player.isPlaying() || player.getPlaybackState() == Player.STATE_ENDED) return;
            if (player.getPlaybackState() == Player.STATE_BUFFERING
                    || player.getPlaybackState() == Player.STATE_IDLE
                    || (player.getPlaybackState() == Player.STATE_READY && player.getPlayWhenReady())) {
                failover("加载超时");
            }
        };
        handler.postDelayed(bufferingWatchdog, BUFFERING_TIMEOUT_MS);
    }

    private void cancelBufferingWatchdog() {
        if (bufferingWatchdog != null) {
            handler.removeCallbacks(bufferingWatchdog);
            bufferingWatchdog = null;
        }
    }

    /** 带请求头的数据源（T4 站点直链常要 Referer/UA），本地/文件地址走默认数据源兜底。 */
    private DataSource.Factory dataSourceFactory(Map<String, String> headers) {
        OkHttpDataSource.Factory http = new OkHttpDataSource.Factory(OkHttp.player());
        http.setDefaultRequestProperties(headers);
        return new DefaultDataSource.Factory(this, http);
    }

    private void pause() {
        pauseWhenReady = true;
        if (player != null) player.pause();
        publish();
        startForegroundNotification();
    }

    private void resume() {
        if (player == null) return;
        pauseWhenReady = false;
        if (resolving) {
            // 地址还在解析：清暂停标志即可，解析回来会自动播放，不重复发起解析。
            publish();
            return;
        }
        if (player.getMediaItemCount() == 0 || !MusicPlayer.error().isEmpty()) {
            // 无媒体项或已是最终失败状态：重新解析（死链上直接 play() 恢复不了）。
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
        resolving = false;
        cancelBufferingWatchdog();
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
        // loading 含解析阶段：旧逻辑只看 BUFFERING，解析期间进度回调每 500ms
        // 把转圈冲掉，用户以为没反应/假死，还会重复点播放发起第二次解析。
        boolean loading = resolving || player.getPlaybackState() == Player.STATE_BUFFERING;
        MusicPlayer.update(player.isPlaying(), loading, position(), duration(), MusicPlayer.error());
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
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTIFICATION_ID, notification);
        } catch (RuntimeException ignored) {
            // 后台启动前台服务被系统拒绝时只丢通知，不连累正在播放的音乐崩进程。
        }
    }

    private Notification buildNotification() {
        MusicTrack track = MusicPlayer.current();
        loadCover(track);
        String title = track == null ? "音乐" : track.name;
        String text = track == null ? "准备播放" : track.subtitle();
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
