package com.fongmi.android.tv.music;

import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.github.catvod.utils.Prefers;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;

/** 音乐播放队列与状态；实际解码由 MusicService 内的独立 ExoPlayer 完成。 */
public final class MusicPlayer {

    public interface Listener {
        void onMusicStateChanged();
    }

    public enum Mode {
        SEQUENCE("顺序播放"),
        SHUFFLE("随机播放"),
        REPEAT_ONE("单曲循环"),
        REPEAT_ALL("列表循环");

        public final String label;

        Mode(String label) {
            this.label = label;
        }
    }

    private static final String KEY_MODE = "music_play_mode";
    private static final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private static List<MusicTrack> queue = new ArrayList<>();
    private static int index = -1;
    private static boolean playing;
    private static boolean loading;
    private static long positionMs;
    private static long durationMs;
    private static String error = "";
    private static float speed = 1f;

    private MusicPlayer() {
    }

    public static synchronized void play(List<MusicTrack> tracks, int startIndex) {
        if (tracks == null || tracks.isEmpty()) return;
        // 无可播源的 Apple 条目、成人屏蔽开启时的 explicit 条目（旧队列/
        // 旧收藏/已下载等）不进队列、不播；代表名干净且有干净候选的保留，
        // explicit 候选由解析层剔除。起始下标换算到过滤后位置，
        // 被滤掉时落到其前最近一首可播曲；全被滤掉则不播、不清旧队列。
        List<MusicTrack> playable = new ArrayList<>();
        int start = -1;
        for (int i = 0; i < tracks.size(); i++) {
            MusicTrack track = tracks.get(i);
            if (track == null || track.isAppleOnly()
                    || MusicUnified.isAdultBlockedStoredTrack(track)) continue;
            if (i <= startIndex) start = playable.size();
            playable.add(track);
        }
        if (playable.isEmpty()) return;
        queue = playable;
        index = Math.max(0, Math.min(start, queue.size() - 1));
        prepareTrackChange();
        send(MusicService.ACTION_PLAY);
    }

    public static void toggle() {
        if (current() == null) return;
        send(playing ? MusicService.ACTION_PAUSE : MusicService.ACTION_RESUME);
    }

    /**
     * 确认退出 App 时停音乐：停播放器、停服务、清通知，并把状态置为已停止。
     * 只在退出确认路径调用；切后台/返回桌面不调用，后台播放不受影响。
     * 服务未运行时是无操作，不会为了停止而启动服务。
     */
    public static void stop() {
        MusicService.stopForExit(App.get());
        update(false, false, positionMs(), durationMs(), "");
    }

    /**
     * 关闭音乐（迷你条关闭按钮用）：清队列/当前歌曲、停服务清通知、通知监听刷新，
     * 不杀进程、App 照常运行。与 {@link #stop()} 的区别：stop 只停播放保留队列
     * （退出确认路径），close 连队列一起清掉，迷你条随 current()==null 隐藏。
     * 服务未运行时是无操作，不会为了关闭而启动服务；重复调用无副作用。
     */
    public static void close() {
        // 先停服务：shutdown 会回写 update()，须在清状态之前完成，否则位置/时长被写回。
        MusicService.stopForExit(App.get());
        synchronized (MusicPlayer.class) {
            queue = new ArrayList<>();
            index = -1;
            playing = false;
            loading = false;
            positionMs = 0;
            durationMs = 0;
            error = "";
            speed = 1f;
        }
        notifyChanged();
    }

    public static synchronized void next() {
        advance(true);
    }

    public static synchronized void autoNext() {
        advance(false);
    }

    private static synchronized void advance(boolean manual) {
        if (queue.isEmpty()) return;
        Mode mode = mode();
        if (!manual && mode == Mode.REPEAT_ONE) {
            // 单曲循环仍重新解析地址，避免签名地址过期后无法重播。
        } else if (!manual && mode == Mode.SEQUENCE && index >= queue.size() - 1) {
            update(false, false, durationMs, durationMs, "");
            return;
        } else if (mode == Mode.SHUFFLE && queue.size() > 1) {
            int next;
            do next = new Random().nextInt(queue.size()); while (next == index);
            index = next;
        } else {
            index = (index + 1) % queue.size();
        }
        prepareTrackChange();
        send(MusicService.ACTION_PLAY);
    }

    public static synchronized void playAt(int target) {
        if (target < 0 || target >= queue.size()) return;
        index = target;
        prepareTrackChange();
        send(MusicService.ACTION_PLAY);
    }

    public static Mode mode() {
        String value = Prefers.getString(KEY_MODE, Mode.REPEAT_ALL.name());
        try {
            return Mode.valueOf(value);
        } catch (Exception e) {
            return Mode.REPEAT_ALL;
        }
    }

    public static Mode cycleMode() {
        Mode[] values = Mode.values();
        Mode next = values[(mode().ordinal() + 1) % values.length];
        Prefers.put(KEY_MODE, next.name());
        notifyChanged();
        return next;
    }

    public static synchronized void previous() {
        if (queue.isEmpty()) return;
        index = (index - 1 + queue.size()) % queue.size();
        prepareTrackChange();
        send(MusicService.ACTION_PLAY);
    }

    public static void seekTo(long position) {
        Intent intent = intent(MusicService.ACTION_SEEK);
        intent.putExtra(MusicService.EXTRA_POSITION, position);
        start(intent);
    }

    public static synchronized float speed() {
        return speed;
    }

    public static synchronized void setSpeed(float value) {
        speed = value <= 0 ? 1f : value;
        Intent intent = intent(MusicService.ACTION_SPEED);
        intent.putExtra(MusicService.EXTRA_SPEED, speed);
        start(intent);
        notifyChanged();
    }

    public static synchronized MusicTrack current() {
        return index >= 0 && index < queue.size() ? queue.get(index) : null;
    }

    public static synchronized List<MusicTrack> queue() {
        return new ArrayList<>(queue);
    }

    public static synchronized int index() {
        return index;
    }

    public static synchronized boolean isPlaying() {
        return playing;
    }

    public static synchronized boolean isLoading() {
        return loading;
    }

    public static synchronized long positionMs() {
        return positionMs;
    }

    public static synchronized long durationMs() {
        return durationMs;
    }

    public static synchronized String error() {
        return error;
    }

    public static void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public static void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    static synchronized void update(boolean newPlaying, boolean newLoading, long newPosition, long newDuration, String newError) {
        // close() 清队列后服务的迟到回调（publish/错误）不再复活已关闭状态。
        if (queue.isEmpty()) {
            playing = false;
            loading = false;
            positionMs = 0;
            durationMs = 0;
            error = "";
            notifyChanged();
            return;
        }
        playing = newPlaying;
        loading = newLoading;
        positionMs = Math.max(0, newPosition);
        if (newDuration > 0) durationMs = newDuration;
        error = newError == null ? "" : newError;
        notifyChanged();
    }

    /** 所有切歌入口（play/playAt/next/previous/autoNext）最终都走这里，统一记最近播放。 */
    private static void prepareTrackChange() {
        error = "";
        loading = true;
        playing = false;
        positionMs = 0;
        durationMs = current() == null ? 0 : current().durationMs;
        MusicRecent.record(current());
        notifyChanged();
    }

    private static void send(String action) {
        start(intent(action));
    }

    private static Intent intent(String action) {
        Context context = App.get();
        Intent intent = new Intent(context, MusicService.class);
        intent.setAction(action);
        return intent;
    }

    private static void start(Intent intent) {
        Context context = App.get();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent);
        else context.startService(intent);
    }

    private static void notifyChanged() {
        App.post(() -> {
            for (Listener listener : listeners) listener.onMusicStateChanged();
        });
    }
}
