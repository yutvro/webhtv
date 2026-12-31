package com.fongmi.android.tv.ui.activity;

import android.animation.ObjectAnimator;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.LinearSmoothScroller;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ActivityMusicPlayerBinding;
import com.fongmi.android.tv.music.LxHost;
import com.fongmi.android.tv.music.MusicDownloads;
import com.fongmi.android.tv.music.MusicLyrics;
import com.fongmi.android.tv.music.MusicFavorites;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicT4;
import com.fongmi.android.tv.music.MusicUnified;
import com.fongmi.android.tv.music.api.MusicPlatforms;
import com.fongmi.android.tv.music.bean.MusicLyric;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.adapter.MusicLyricAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.engine.GlideException;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.target.Target;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** TV 浅色流光播放页（leanback 独立副本）：粉桃渐变底，左大黑胶+唱片下歌名歌手，
 * 右大字歌词+音质/歌单白胶囊，底部进度+黑圆播放键+6 白胶囊功能按钮，蓝圈焦点；
 * 黑胶/唱机/全屏封面三样式（封面时右/底浅色面板保深字可读），无倍速无专业音效；
 * 遥控器焦点/媒体键见 dispatchKeyEvent。 */
public class MusicPlayerActivity extends BaseActivity implements MusicPlayer.Listener {

    // v2：默认黑胶浅粉（羊壳默认），旧键存的全屏封面不再沿用；之后记住用户选择。
    private static final String KEY_STYLE = "music_player_style_v2";
    private static final int STYLE_VINYL = 0;
    private static final int STYLE_TURNTABLE = 1;
    private static final int STYLE_COVER = 2;
    private static final String[] QUALITY_VALUES = {"auto", "128k", "320k", "flac", "flac24bit"};
    private static final String[] QUALITY_LABELS = {"自动", "128k", "320k", "无损FLAC", "FLAC 24bit"};
    // 浅色流光配色（播放页专用固定色，不随 TV 深色主题变色；Lin 选定浅色版）：
    // 深墨字/灰字/蓝焦点与选中/收藏红。手机端与共用主题不受影响。
    private static final int INK = 0xFF14161A;
    private static final int SUB = 0xFF686C78;
    private static final int ACCENT = 0xFF0A84FF;
    private static final int PILL_STROKE = 0xFFE7D5C8;

    private int ink() {
        return INK;
    }

    private int sub() {
        return SUB;
    }

    private int accent() {
        return ACCENT;
    }

    private static final int FAVORITE_RED = Color.parseColor("#E5484D");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ActivityMusicPlayerBinding binding;
    private MusicLyricAdapter lyricAdapter;
    private ObjectAnimator rotation;
    // 右侧大字歌词默认显示；歌词按钮切换为单行歌词，唱片始终在左。
    private boolean lyricsVisible = true;
    private boolean seeking;
    private Boolean tonearmDown;
    private boolean downloading;
    private String downloadStateKey = "";
    private boolean currentDownloaded;
    private int style;
    private String loadedTrackId = "";
    private String skipHandledTrackId = "";
    private String outroHandledTrackId = "";
    private String retriedTrackId = "";
    private String failHandledTrackId = "";
    private int consecutiveFailures;
    private boolean failStopToastShown;
    // T4 音质解析防循环：同一首歌只自动解析一次（进行中不重复发请求，
    // 已尝试后不自动重试），切歌时在 refresh() 清除尝试记录再允许试。
    // 只在主线程读写（点击入口与 App.post 回调），后台线程只跑 resolve。
    private final Set<String> qualityResolvingTrackIds = new HashSet<>();
    private String qualityResolveAttemptedTrackId;
    private boolean qualityResolveFailed;
    private String lyricTrackId = "";
    private List<MusicLyric> lyricItems;
    // B3：已滚动到的歌词行，换行才滚一次，ticker 重复回调不重触发 smoothScroll。
    private int scrolledLyricLine = -1;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshProgress();
            refreshTimerLabel();
            handler.postDelayed(this, 300);
        }
    };

    @Override
    protected ViewBinding getBinding() {
        return binding = ActivityMusicPlayerBinding.inflate(getLayoutInflater());
    }

    @Override
    protected boolean customWall() {
        return false;
    }

    /** mm:ss（原手机版在 MusicTrackAdapter，TV 副本不依赖该 adapter，内联同实现）。 */
    private static String formatTime(long durationMs) {
        long seconds = Math.max(0, durationMs / 1000);
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        lyricAdapter = new MusicLyricAdapter();
        binding.lyrics.setLayoutManager(new LinearLayoutManager(this));
        binding.lyrics.setAdapter(lyricAdapter);
        // 歌词区/舞台/标题只展示不聚焦：挡住后代焦点，遥控路径只走显式焦点图，
        // 不会被歌词行或唱片吞掉（触摸点击切换歌词不受影响）。
        binding.lyrics.setFocusable(false);
        binding.lyrics.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        binding.stage.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        binding.lyricEmpty.setFocusable(false);
        binding.lyricLine.setFocusable(false);
        binding.title.setFocusable(false);
        binding.artist.setFocusable(false);
        lyricAdapter.refreshStyle();
        rotation = ObjectAnimator.ofFloat(binding.disc, View.ROTATION, 0f, 360f);
        rotation.setDuration(24000);
        rotation.setInterpolator(new LinearInterpolator());
        rotation.setRepeatCount(ObjectAnimator.INFINITE);
        style = Prefers.getInt(KEY_STYLE, STYLE_VINYL);
        // 舞台高度自适应：唱片按可用宽高取 min(400dp, 可用) 等比缩小，完整圆形不裁切。
        binding.stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
            if (r - l != orr - ol || b - t != ob - ot) layoutStage();
        });
        applyStyle();
        refreshQuality();
        MusicPlayer.addListener(this);
        refresh();
        // TV 初始焦点落在播放键，OK 即播放/暂停。
        binding.play.post(() -> binding.play.requestFocus());
    }

    @Override
    protected void initEvent() {
        binding.close.setOnClickListener(view -> finish());
        binding.styleSwitch.setOnClickListener(view -> {
            // 黑胶 -> 唱机 -> 全屏封面 三种样式轮换，不显示样式字样。
            style = (style + 1) % 3;
            Prefers.put(KEY_STYLE, style);
            applyStyle();
        });
        binding.stage.setOnClickListener(view -> toggleLyrics());
        binding.turntable.setOnClickListener(view -> toggleLyrics());
        binding.lyrics.setOnClickListener(view -> toggleLyrics());
        binding.lyricEmpty.setOnClickListener(view -> toggleLyrics());
        binding.favorite.setOnClickListener(view -> toggleFavorite());
        binding.favoriteCover.setOnClickListener(view -> toggleFavorite());
        binding.moreCover.setOnClickListener(view -> showMoreMenu());
        binding.title.setOnLongClickListener(view -> { showMoreMenu(); return true; });
        binding.lyricsBtn.setOnClickListener(view -> toggleLyrics());
        binding.quality.setOnClickListener(view -> showQualityDialog());
        // 歌单胶囊与底行歌单键同一入口，遥控可达、OK 打开播放列表。
        binding.queuePosition.setOnClickListener(view -> showQueue());
        binding.download.setOnClickListener(view -> downloadCurrent());
        binding.timer.setOnClickListener(view -> MusicSheets.showTimer(this, this::refreshTimerLabel));
        binding.skip.setOnClickListener(view -> MusicSheets.showSkip(this));
        binding.lyricStyle.setOnClickListener(view -> MusicSheets.showLyricStyle(this, () -> {
            lyricAdapter.refreshStyle();
            scrolledLyricLine = -1;
            refreshProgress();
        }));
        binding.play.setOnClickListener(view -> togglePlay());
        binding.next.setOnClickListener(view -> nextTrack());
        binding.previous.setOnClickListener(view -> previousTrack());
        binding.mode.setOnClickListener(view -> {
            MusicPlayer.Mode mode = MusicPlayer.cycleMode();
            Notify.show(mode.label);
            refreshMode();
        });
        binding.queue.setOnClickListener(view -> showQueue());
        binding.seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) binding.position.setText(formatTime(MusicPlayer.durationMs() * progress / 1000));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                seeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                seeking = false;
                MusicPlayer.seekTo(MusicPlayer.durationMs() * seekBar.getProgress() / 1000);
            }
        });
    }

    private void togglePlay() {
        resetFailureState();
        // 失败停住后点播放要重新解析当前歌，普通 resume 在出错状态下无反应。
        int index = MusicPlayer.index();
        if (!TextUtils.isEmpty(MusicPlayer.error()) && index >= 0) MusicPlayer.playAt(index);
        else MusicPlayer.toggle();
    }

    private void nextTrack() {
        resetFailureState();
        MusicPlayer.next();
    }

    private void previousTrack() {
        resetFailureState();
        MusicPlayer.previous();
    }

    /** 快退/快进 10 秒并立即刷新进度显示（长按左右键连发即连续跳）。 */
    private void seekBy(long deltaMs) {
        long duration = MusicPlayer.durationMs();
        if (duration <= 0) return;
        long target = Math.max(0, Math.min(duration, MusicPlayer.positionMs() + deltaMs));
        MusicPlayer.seekTo(target);
        binding.seek.setProgress((int) Math.min(1000, target * 1000 / duration));
        binding.position.setText(formatTime(target));
    }

    /**
     * TV 遥控器：
     * - OK/回车触发当前聚焦按钮（默认分发）；焦点在进度条或无焦点时 OK 播放/暂停；
     * - 左右键：只有焦点在进度条时快退/快进 10 秒（媒体快退/快进键也可直达），
     *   播放键在内的底行左右键一律移焦点，上一首/下一首/6 胶囊全可达；
     * - 上下键正常移焦点（显式焦点图见布局与 setupFocusGraph）；
     * - 媒体键播放/暂停/上一首/下一首/快退/快进/停止；
     * - 返回键不拦截：面板打开时面板先关，播放页上由 BaseActivity 退出播放页。
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (binding == null) return super.dispatchKeyEvent(event);
        int keyCode = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        View focus = getCurrentFocus();
        // 焦点丢失/落在隐藏或不可聚焦控件时，方向键先救回播放键并吞掉这一次，
        // 不让遥控出现按了没反应的死键（面板打开时按键走面板窗口，不进这里）。
        boolean dpad = keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN;
        if (dpad && !isValidFocus(focus)) {
            if (down) binding.play.requestFocus();
            return true;
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (focus == binding.seek) {
                    if (down) seekBy(keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -10000 : 10000);
                    return true;
                }
                break;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (focus == null || focus == binding.seek || !focus.isClickable()) {
                    if (down && event.getRepeatCount() == 0) togglePlay();
                    return true;
                }
                break;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                if (down && event.getRepeatCount() == 0) togglePlay();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                if (down && !MusicPlayer.isPlaying()) togglePlay();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
                if (down && MusicPlayer.isPlaying()) togglePlay();
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (down && event.getRepeatCount() == 0) nextTrack();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (down && event.getRepeatCount() == 0) previousTrack();
                return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (down) seekBy(10000);
                return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (down) seekBy(-10000);
                return true;
            default:
                break;
        }
        return super.dispatchKeyEvent(event);
    }

    /** 焦点是否可用：存在、可见、可聚焦、可用，缺一即视为丢失需救援。 */
    private boolean isValidFocus(View focus) {
        return focus != null && focus.isShown() && focus.isFocusable() && focus.isEnabled();
    }

    /** 面板/弹窗关闭后焦点回打开它的按钮；打开者已隐藏则回播放键。 */
    private void restoreFocus(View opener) {
        View target = isValidFocus(opener) ? opener : binding.play;
        target.post(() -> {
            if (isValidFocus(target)) target.requestFocus();
        });
    }

    /**
     * 显式焦点图（三样式共用骨架，封面多一行收藏/更多）：
     *   close <-> styleSwitch            （顶行，两端自锁、上自锁）
     *     |           |
     *   quality <-> queuePosition        （音质/歌单胶囊，两端自锁）
     *     |           |                    封面：下到 favoriteCover/moreCover
     *   [favoriteCover <-> moreCover]    （仅全屏封面，两端自锁）
     *     \         /
     *        seek                        （左右=快退/快进10秒，上回胶囊行，下到 play）
     *          |
     *   mode <-> previous <-> play <-> next <-> queue <-> favorite <-> lyricsBtn
     *        <-> download <-> skip <-> lyricStyle <-> timer
     *                                      （底行两端自锁，上回 seek，下自锁；
     *                                        封面功能行隐藏，queue 右自锁）
     * 歌词区/舞台不可聚焦且挡后代焦点，不吞焦点、不挡路径。
     * previousFocusId 为切换样式前（隐藏发生前）的焦点：落在新样式隐藏行时
     * 映射到等价可见控件（收藏<->封面收藏、功能胶囊->封面更多、封面更多->歌单），
     * 不等系统在隐藏时把焦点乱甩到首个控件；焦点本就可见则原地不动。
     */
    private void setupFocusGraph(boolean cover, int previousFocusId) {
        // 顶行 <-> 胶囊行：左右对位（close<->quality、styleSwitch<->queuePosition）。
        binding.close.setNextFocusLeftId(R.id.close);
        binding.close.setNextFocusRightId(R.id.styleSwitch);
        binding.close.setNextFocusUpId(R.id.close);
        binding.close.setNextFocusDownId(R.id.quality);
        binding.styleSwitch.setNextFocusLeftId(R.id.close);
        binding.styleSwitch.setNextFocusRightId(R.id.styleSwitch);
        binding.styleSwitch.setNextFocusUpId(R.id.styleSwitch);
        binding.styleSwitch.setNextFocusDownId(R.id.queuePosition);
        binding.quality.setNextFocusLeftId(R.id.quality);
        binding.quality.setNextFocusRightId(R.id.queuePosition);
        binding.quality.setNextFocusUpId(R.id.close);
        binding.quality.setNextFocusDownId(cover ? R.id.favoriteCover : R.id.seek);
        binding.queuePosition.setNextFocusLeftId(R.id.quality);
        binding.queuePosition.setNextFocusRightId(R.id.queuePosition);
        binding.queuePosition.setNextFocusUpId(R.id.styleSwitch);
        binding.queuePosition.setNextFocusDownId(cover ? R.id.moreCover : R.id.seek);
        // 全屏封面收藏/更多行：上回胶囊行，下到进度条。
        binding.favoriteCover.setNextFocusLeftId(R.id.favoriteCover);
        binding.favoriteCover.setNextFocusRightId(R.id.moreCover);
        binding.favoriteCover.setNextFocusUpId(R.id.quality);
        binding.favoriteCover.setNextFocusDownId(R.id.seek);
        binding.moreCover.setNextFocusLeftId(R.id.favoriteCover);
        binding.moreCover.setNextFocusRightId(R.id.moreCover);
        binding.moreCover.setNextFocusUpId(R.id.queuePosition);
        binding.moreCover.setNextFocusDownId(R.id.seek);
        // 进度条左右被快退/快进占用（dispatchKeyEvent），显式自锁防几何甩焦；上下离开。
        binding.seek.setNextFocusLeftId(R.id.seek);
        binding.seek.setNextFocusRightId(R.id.seek);
        binding.seek.setNextFocusUpId(cover ? R.id.favoriteCover : R.id.quality);
        binding.seek.setNextFocusDownId(R.id.play);
        View[] bottom = {binding.mode, binding.previous, binding.play, binding.next, binding.queue,
                binding.favorite, binding.lyricsBtn, binding.download, binding.skip,
                binding.lyricStyle, binding.timer};
        for (View view : bottom) {
            view.setNextFocusUpId(R.id.seek);
            view.setNextFocusDownId(view.getId());
        }
        // 底行左右显式链：不依赖几何猜测，播放键左右直达上一首/下一首。
        for (int i = 0; i < bottom.length; i++) {
            int left = i == 0 ? bottom[i].getId() : bottom[i - 1].getId();
            int right = i == bottom.length - 1 ? bottom[i].getId() : bottom[i + 1].getId();
            bottom[i].setNextFocusLeftId(left);
            bottom[i].setNextFocusRightId(right);
        }
        if (cover) binding.queue.setNextFocusRightId(R.id.queue);
        // 焦点救援：先按切换前焦点映射隐藏行，再兜底播放键。
        View rescue = rescueTarget(previousFocusId, cover);
        if (rescue != null) {
            if (getCurrentFocus() != rescue) rescue.post(() -> rescue.requestFocus());
        } else if (!isValidFocus(getCurrentFocus())) {
            binding.play.post(() -> binding.play.requestFocus());
        }
    }

    /** 切换样式后原焦点落在隐藏行时的等价可见控件；原焦点仍可见返回 null（不动）。 */
    private View rescueTarget(int previousFocusId, boolean cover) {
        if (cover) {
            if (previousFocusId == R.id.favorite) return binding.favoriteCover;
            if (previousFocusId == R.id.lyricsBtn || previousFocusId == R.id.download
                    || previousFocusId == R.id.skip || previousFocusId == R.id.lyricStyle
                    || previousFocusId == R.id.timer) return binding.moreCover;
        } else {
            if (previousFocusId == R.id.favoriteCover) return binding.favorite;
            if (previousFocusId == R.id.moreCover) return binding.queue;
        }
        return null;
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(ticker);
        refresh();
        // 从面板/弹窗/后台回来焦点若已丢失或落在隐藏控件，救回播放键；有效焦点不抢。
        if (binding != null) binding.play.post(() -> {
            if (!isValidFocus(getCurrentFocus())) binding.play.requestFocus();
        });
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 面板关闭、切回前台时窗口焦点回来：焦点环必须落在可见控件上。
        // 面板 dismiss 的回焦 post 在先执行，这里只兜底仍无效的情况，不抢有效焦点。
        if (hasFocus && binding != null) binding.play.post(() -> {
            if (!isValidFocus(getCurrentFocus())) binding.play.requestFocus();
        });
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        MusicPlayer.removeListener(this);
        if (rotation != null) rotation.cancel();
        super.onDestroy();
    }

    @Override
    public void onMusicStateChanged() {
        refresh();
    }

    /** 三种样式共用浅色流光底与深字：黑胶（大黑盘白唱臂）/ 唱机（奶白台面+绿灯）/
     * 全屏封面（封面铺满+浅色罩，右歌词/底部加浅色面板保深字可读）。 */
    private void applyStyle() {
        boolean cover = style == STYLE_COVER;
        boolean turntable = style == STYLE_TURNTABLE;
        // 隐藏行之前先记焦点：控件 GONE 后系统可能已把焦点甩走，事后无从判断原位置。
        View focusBefore = getCurrentFocus();
        int previousFocusId = focusBefore == null ? View.NO_ID : focusBefore.getId();
        binding.root.setBackgroundResource(R.drawable.shape_music_light_player_bg);
        binding.coverBg.setVisibility(cover ? View.VISIBLE : View.GONE);
        binding.coverFull.setVisibility(View.GONE);
        binding.coverBg.setAlpha(1f);
        // 封面模式歌名/歌手移到底部面板，唱片下标题隐藏。
        binding.title.setVisibility(cover ? View.GONE : View.VISIBLE);
        binding.artist.setVisibility(cover ? View.GONE : View.VISIBLE);
        binding.status.setVisibility(cover ? View.GONE : binding.status.getVisibility());
        binding.styleSwitch.setImageResource(cover ? R.drawable.ic_music_image : R.drawable.ic_music_disc);
        binding.coverFade.setVisibility(cover ? View.VISIBLE : View.GONE);
        binding.turntable.setVisibility(cover ? View.GONE : View.VISIBLE);
        binding.disc.setVisibility(View.VISIBLE);
        if (!cover) binding.turntable.bringToFront();
        binding.turntableBase.setVisibility(turntable ? View.VISIBLE : View.GONE);
        binding.turntableMark.setVisibility(turntable ? View.VISIBLE : View.GONE);
        binding.lamp.setVisibility(turntable ? View.VISIBLE : View.GONE);
        // 黑胶白弯臂；唱机粗白臂大黑唱头（整图 vector，播放落针/暂停抬起）。
        binding.tonearmImage.setImageResource(turntable
                ? R.drawable.ic_music_tonearm_turntable : R.drawable.ic_music_tonearm_vinyl);
        binding.tonearmImage.setVisibility(cover ? View.GONE : View.VISIBLE);
        // 机台在最下，唱片/占位/P/开关/唱臂依次在上。
        binding.turntableBase.bringToFront();
        binding.disc.bringToFront();
        binding.coverPlaceholder.bringToFront();
        binding.turntableMark.bringToFront();
        binding.lamp.bringToFront();
        binding.tonearmImage.bringToFront();
        layoutStage();
        // 三样式统一深字灰字（封面靠浅色罩+面板保可读，不再翻白字）。
        binding.title.setTextColor(ink());
        binding.artist.setTextColor(sub());
        binding.titleCover.setTextColor(ink());
        binding.artistCover.setTextColor(sub());
        binding.lyricLine.setTextColor(ink());
        binding.lyricEmpty.setTextColor(sub());
        binding.queuePosition.setTextColor(ink());
        binding.position.setTextColor(sub());
        binding.duration.setTextColor(sub());
        binding.close.setColorFilter(ink());
        binding.styleSwitch.setColorFilter(ink());
        binding.mode.setColorFilter(ink());
        binding.previous.setColorFilter(ink());
        binding.next.setColorFilter(ink());
        binding.queue.setColorFilter(ink());
        // 封面模式更多键图标原图为白色，白圆底上须染深墨才可见。
        binding.moreCover.setColorFilter(ink());
        // 封面模式隐藏 6 功能胶囊，显示歌名行收藏/更多（功能经更多菜单）。
        binding.coverActions.setVisibility(cover ? View.VISIBLE : View.GONE);
        binding.functionRow.setVisibility(cover ? View.GONE : View.VISIBLE);
        binding.quality.setVisibility(View.VISIBLE);
        // 黑圆播放键三样式一致，白图标。
        binding.play.setBackgroundResource(R.drawable.shape_music_play_button);
        binding.play.setElevation(6 * getResources().getDisplayMetrics().density);
        MusicTrack current = MusicPlayer.current();
        applyFavoriteTint(current != null && MusicFavorites.isFavorite(current));
        binding.download.setIconTint(android.content.res.ColorStateList.valueOf(ink()));
        binding.download.setTextColor(ink());
        refreshDownloadButton(current);
        refreshTimerLabel();
        // 封面时右歌词列与底部加浅色半透明面板；其余样式直接落在粉桃底上。
        // 全屏封面：隐藏左唱片列，歌词框拉满与底部控制框同宽左右对齐（lin 真机要求）；
        // 黑胶/唱机恢复左唱片列 + 右歌词列原布局。
        int panelPad = (int) (14 * getResources().getDisplayMetrics().density);
        binding.leftPanel.setVisibility(cover ? View.GONE : View.VISIBLE);
        android.view.ViewGroup.MarginLayoutParams rightParams =
                (android.view.ViewGroup.MarginLayoutParams) binding.rightPanel.getLayoutParams();
        rightParams.setMarginStart(cover ? 0 : (int) (44 * getResources().getDisplayMetrics().density));
        binding.rightPanel.setLayoutParams(rightParams);
        binding.rightPanel.setPadding(cover ? panelPad : (int) (20 * getResources().getDisplayMetrics().density),
                cover ? panelPad / 2 : 0,
                cover ? panelPad : (int) (8 * getResources().getDisplayMetrics().density),
                cover ? panelPad / 2 : 0);
        binding.rightPanel.setBackgroundResource(cover ? R.drawable.shape_music_light_player_panel : 0);
        binding.bottomPanel.setBackgroundResource(cover ? R.drawable.shape_music_light_player_panel : 0);
        binding.bottomPanel.setPadding(cover ? panelPad : 0, cover ? panelPad / 2 : 0,
                cover ? panelPad : 0, cover ? panelPad / 2 : 0);
        // 进度条已播深墨、未播白色，thumb 白心深圈，三样式一致。
        binding.seek.setProgressDrawable(getDrawable(R.drawable.shape_music_light_player_seek_progress));
        binding.seek.setThumb(getDrawable(R.drawable.shape_music_light_player_seek_thumb));
        // 音质白胶囊深字。
        binding.quality.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        binding.quality.setStrokeColor(android.content.res.ColorStateList.valueOf(PILL_STROKE));
        binding.quality.setTextColor(ink());
        refreshQuality();
        updateLyricsPanel();
        // 切样式后唱片尺寸变了，强制按新样式几何重摆唱针（播放落下/暂停停靠）。
        tonearmDown = null;
        updateTonearm(MusicPlayer.isPlaying());
        MusicTrack track = MusicPlayer.current();
        if (cover && track != null) {
            loadCoverWithFallback(track);
        } else {
            Glide.with(this).clear(binding.coverFull);
            Glide.with(this).clear(binding.coverBg);
            binding.coverFull.setVisibility(View.GONE);
            binding.coverBg.setVisibility(View.GONE);
        }
        setupFocusGraph(cover, previousFocusId);
        updateRotation();
    }

    /** 收藏图标色：已收藏红心，未收藏深色（功能胶囊与封面白圆一致）。 */
    private void applyFavoriteTint(boolean favorite) {
        int tint = favorite ? FAVORITE_RED : ink();
        binding.favorite.setIconTint(android.content.res.ColorStateList.valueOf(tint));
        binding.favoriteCover.setColorFilter(tint);
    }

    /** 右侧歌词区：歌词列表 / 暂无歌词 / 单行歌词三选一，唱片不受影响。 */
    private void updateLyricsPanel() {
        boolean hasLyrics = lyricAdapter != null && lyricAdapter.getItemCount() > 0;
        binding.lyrics.setVisibility(lyricsVisible && hasLyrics ? View.VISIBLE : View.GONE);
        binding.lyricEmpty.setVisibility(lyricsVisible && !hasLyrics ? View.VISIBLE : View.GONE);
        binding.lyricLine.setVisibility(lyricsVisible ? View.GONE : View.VISIBLE);
    }

    private void setSize(View view, int dp) {
        ViewGroup.LayoutParams params = view.getLayoutParams();
        int px = (int) (dp * getResources().getDisplayMetrics().density + 0.5f);
        params.width = px;
        params.height = px;
        view.setLayoutParams(params);
    }

    /**
     * 舞台等比缩放：机台边长 = min(400dp, 舞台宽, 舞台高)，唱片/封面/唱针全部按比例，
     * 屏幕高度不足时唱片完整圆形不裁切，唱针支点完整可见。
     */
    private void layoutStage() {
        if (binding == null) return;
        float density = getResources().getDisplayMetrics().density;
        int stageW = binding.stage.getWidth();
        int stageH = binding.stage.getHeight();
        int max = (int) (400 * density);
        int size = max;
        if (stageW > 0) size = Math.min(size, stageW);
        if (stageH > 0) size = Math.min(size, stageH);
        if (size <= 0) size = max;
        float k = size / (340f * density);
        setSizePx(binding.turntable, size);
        // 黑胶大盘占满舞台（白边+厚黑圈），唱机盘略小留出台面。
        int discDp = style == STYLE_TURNTABLE ? 272 : 312;
        int discPx = (int) (discDp * density * k);
        setSizePx(binding.disc, discPx);
        // 封面占唱片约55%留厚黑圈（效果图橙色中心比例），唱机约50%。
        int coverPx = (int) (discPx * (style == STYLE_TURNTABLE ? 0.50f : 0.55f));
        setSizePx(binding.cover, coverPx);
        setSizePx(binding.coverPlaceholder, coverPx);
        // 全屏封面前景方形居中。
        int fullPx = (int) (Math.min(stageW > 0 ? stageW : size, stageH > 0 ? stageH : size) * 0.92f);
        if (fullPx > 0) setSizePx(binding.coverFull, fullPx);
        // 唱臂整图随舞台等比（340 基准 vector 铺满 turntable），无需子件几何。
        tonearmDown = null;
        updateTonearm(MusicPlayer.isPlaying());
    }

    private void setSizePx(View view, int px) {
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params.width == px && params.height == px) return;
        params.width = px;
        params.height = px;
        view.setLayoutParams(params);
    }

    private void setBox(View view, int wDp, int hDp, int topDp, int endDp, float k) {
        float density = getResources().getDisplayMetrics().density;
        android.widget.FrameLayout.LayoutParams params =
                (android.widget.FrameLayout.LayoutParams) view.getLayoutParams();
        params.width = Math.max(1, (int) (wDp * density * k));
        params.height = Math.max(1, (int) (hDp * density * k));
        params.topMargin = (int) (topDp * density * k);
        params.setMarginEnd((int) (endDp * density * k));
        view.setLayoutParams(params);
    }

    /**
     * 封面加载链：歌曲封面 -> 歌单封面 -> 占位字（独立层不旋转）。
     * ImgUtil 失败直接给文字占位且有失败缓存，effectiveCover 兜底不到，所以这里自己走 Glide 回调。
     */
    private void loadCoverWithFallback(MusicTrack track) {
        String primary = track.cover == null ? "" : track.cover.trim();
        String fallback = track.playlistCover == null ? "" : track.playlistCover.trim();
        if (primary.isEmpty()) primary = fallback;
        if (fallback.equals(primary)) fallback = "";
        String first = primary;
        String second = fallback;
        showCoverPlaceholder(track, first.isEmpty());
        if (first.isEmpty()) return;
        Glide.with(this).load(ImgUtil.getUrl(first)).centerCrop()
                .listener(new RequestListener<Drawable>() {
                    @Override
                    public boolean onLoadFailed(GlideException e, Object model,
                            Target<Drawable> target, boolean isFirst) {
                        if (!second.isEmpty()) loadFallbackCover(track, second);
                        else showCoverPlaceholder(track, true);
                        return true;
                    }

                    @Override
                    public boolean onResourceReady(Drawable resource, Object model,
                            Target<Drawable> target, DataSource source, boolean isFirst) {
                        showCoverPlaceholder(track, false);
                        loadCoverSurfaces(track, first);
                        return false;
                    }
                }).into(binding.cover);
    }

    private void loadFallbackCover(MusicTrack track, String url) {
        Glide.with(this).load(ImgUtil.getUrl(url)).centerCrop()
                .listener(new RequestListener<Drawable>() {
                    @Override
                    public boolean onLoadFailed(GlideException e, Object model,
                            Target<Drawable> target, boolean isFirst) {
                        showCoverPlaceholder(track, true);
                        return true;
                    }

                    @Override
                    public boolean onResourceReady(Drawable resource, Object model,
                            Target<Drawable> target, DataSource source, boolean isFirst) {
                        showCoverPlaceholder(track, false);
                        loadCoverSurfaces(track, url);
                        return false;
                    }
                }).into(binding.cover);
    }

    /** 全屏封面两层只在封面样式加载/显示，其余样式清掉防灰方块残留。 */
    private void loadCoverSurfaces(MusicTrack track, String url) {
        if (style != STYLE_COVER) return;
        Glide.with(this).load(ImgUtil.getUrl(url)).centerCrop().into(binding.coverBg);
        binding.coverBg.setVisibility(View.VISIBLE);
        binding.coverFull.setVisibility(View.GONE);
    }

    private void showCoverPlaceholder(MusicTrack track, boolean show) {
        if (binding == null) return;
        String name = track == null || track.name == null ? "" : track.name.trim();
        binding.coverPlaceholder.setText(name.isEmpty() ? "♪" : name.substring(0, 1));
        boolean visible = show && style != STYLE_COVER;
        binding.coverPlaceholder.setVisibility(visible ? View.VISIBLE : View.GONE);
        binding.cover.setVisibility(show ? View.INVISIBLE : View.VISIBLE);
    }

    private void refresh() {
        if (binding == null) return;
        MusicTrack track = MusicPlayer.current();
        int total = MusicPlayer.queue().size();
        int index = MusicPlayer.index();
        binding.queuePosition.setText(total <= 0 ? "歌单 - / -"
                : "歌单 " + Math.min(Math.max(index + 1, 1), total) + " / " + total);
        if (track == null) {
            binding.title.setText("暂无播放歌曲");
            binding.artist.setText("");
            binding.play.setImageResource(R.drawable.ic_music_play);
            binding.playLoading.setVisibility(View.GONE);
            binding.favorite.setIconResource(R.drawable.ic_music_favorite);
            binding.favoriteCover.setImageResource(R.drawable.ic_music_favorite);
            refreshDownloadButton(null);
            updateTonearm(false);
            return;
        }
        if (!track.id.equals(loadedTrackId)) {
            loadedTrackId = track.id;
            // 切歌后音质可再试；进行中的解析不取消，回调按 trackId 校验当前歌。
            qualityResolveAttemptedTrackId = null;
            qualityResolveFailed = false;
            if (rotation != null) rotation.cancel();
            binding.disc.setRotation(0f);
            loadCoverWithFallback(track);
            loadLyrics(track);
            refreshQuality();
        }
        // 羊壳：歌名粗体居中单行，下方歌手灰字居中；封面模式底部左对齐白字。
        String songTitle = cleanText(track.name);
        String singer = cleanText(track.singer);
        if (singer.contains("|") || singer.contains("┃")) {
            int cut = songTitle.indexOf(" - ");
            singer = cut > 0 ? songTitle.substring(0, cut).trim() : "";
        }
        binding.title.setText(songTitle);
        binding.artist.setText(singer);
        binding.titleCover.setText(songTitle);
        binding.artistCover.setText(singer);
        if (MusicPlayer.isPlaying()) resetFailureState();
        boolean loading = MusicPlayer.isLoading();
        binding.playLoading.setVisibility(loading ? View.VISIBLE : View.GONE);
        binding.play.setImageResource(MusicPlayer.isPlaying() ? R.drawable.ic_music_pause : R.drawable.ic_music_play);
        binding.play.setImageAlpha(loading ? 0 : 255);
        binding.play.setEnabled(true);
        int favoriteIcon = MusicFavorites.isFavorite(track) ? R.drawable.ic_music_favorite_filled : R.drawable.ic_music_favorite;
        binding.favorite.setIconResource(favoriteIcon);
        binding.favoriteCover.setImageResource(favoriteIcon);
        applyFavoriteTint(MusicFavorites.isFavorite(track));
        refreshDownloadButton(track);
        String error = MusicPlayer.error();
        maybeRetry(track, error, loading);
        // 加载/播放时不显示文字提示，只转圈（playLoading）；仅失败时显示错误。
        String status = loading ? "" : error;
        binding.status.setText(status);
        binding.status.setVisibility(TextUtils.isEmpty(status) || style == STYLE_COVER ? View.GONE : View.VISIBLE);
        refreshMode();
        refreshProgress();
        updateRotation();
    }

    private void resetFailureState() {
        consecutiveFailures = 0;
        failStopToastShown = false;
        failHandledTrackId = "";
        retriedTrackId = "";
    }

    /**
     * 播放失败先自动重试一次，再失败切下一首；连续失败 3 首停止自动切，
     * 只弹一次提示，避免整列坏源无限循环刷 toast。手动播放/切歌或成功播放后计数清零。
     */
    private void maybeRetry(MusicTrack track, String error, boolean loading) {
        if (track == null || loading || TextUtils.isEmpty(error)) return;
        if (track.id.equals(failHandledTrackId)) return;
        failHandledTrackId = track.id;
        if (!track.id.equals(retriedTrackId)) {
            retriedTrackId = track.id;
            int index = MusicPlayer.index();
            handler.postDelayed(() -> {
                MusicTrack current = MusicPlayer.current();
                if (current != null && current.id.equals(track.id) && index >= 0) {
                    failHandledTrackId = "";
                    MusicPlayer.playAt(index);
                }
            }, 900);
        } else {
            retriedTrackId = "";
            consecutiveFailures++;
            if (consecutiveFailures >= 3) {
                if (!failStopToastShown) {
                    failStopToastShown = true;
                    Notify.show("播放失败，请换一首或切换数据源");
                }
                binding.play.setEnabled(true);
                return;
            }
            handler.postDelayed(() -> {
                MusicTrack current = MusicPlayer.current();
                if (current != null && current.id.equals(track.id)
                        && !TextUtils.isEmpty(MusicPlayer.error())) MusicPlayer.next();
            }, 900);
        }
    }

    private void refreshProgress() {
        if (binding == null) return;
        long duration = MusicPlayer.durationMs();
        long position = MusicPlayer.positionMs();
        if (!seeking) {
            binding.seek.setProgress(duration <= 0 ? 0 : (int) Math.min(1000, position * 1000 / duration));
            binding.position.setText(formatTime(position));
        }
        binding.duration.setText(formatTime(duration));
        int line = lyricAdapter.updatePosition(position);
        // 当前行扫光比例：本行起始到下一行起始（末行按歌曲时长）。
        if (line >= 0 && lyricItems != null && line < lyricItems.size()) {
            long startMs = lyricItems.get(line).timeMs;
            long endMs = line + 1 < lyricItems.size() ? lyricItems.get(line + 1).timeMs : duration;
            lyricAdapter.setSweep(endMs > startMs
                    ? (float) (position - startMs) / (float) (endMs - startMs) : 0f);
        }
        updateLyricLine(position);
        if (lyricsVisible && line >= 0) scrollLyricTo(line);
        handleSkipIntroOutro(position, duration);
        updateRotation();
    }

    /**
     * B3：只在换行时平滑滚一次，当前行停在歌词区约 2/5 高度处固定不动。
     * 旧实现 ticker 每 300ms 无条件 smoothScrollToPosition，动画被反复重启，
     * 表现为上下跳动。行未变直接返回；列表未布局好时不记账，下个 ticker 再试。
     */
    private void scrollLyricTo(int line) {
        if (line == scrolledLyricLine || binding == null) return;
        if (binding.lyrics.getHeight() <= 0
                || !(binding.lyrics.getLayoutManager() instanceof LinearLayoutManager)) return;
        scrolledLyricLine = line;
        LinearSmoothScroller scroller = new LinearSmoothScroller(this) {
            @Override
            public int calculateDyToMakeVisible(View view, int snapPreference) {
                // 目标：当前行顶边落在歌词区 2/5 高度（返回值=目标位置-当前顶边，
                // 与 LinearSmoothScroller SNAP_TO_START 的 boxStart-childStart 同号）。
                return binding.lyrics.getHeight() * 2 / 5 - view.getTop();
            }

            @Override
            protected float calculateSpeedPerPixel(android.util.DisplayMetrics displayMetrics) {
                // 比默认慢一倍，一行距离约 300ms 内滑完，不抢 ticker 节奏。
                return 50f / displayMetrics.densityDpi;
            }
        };
        scroller.setTargetPosition(line);
        binding.lyrics.getLayoutManager().startSmoothScroll(scroller);
    }

    /** 唱片下方当前歌词一行；无歌词留白（高度固定）。 */
    private void updateLyricLine(long position) {
        if (binding == null) return;
        String text = "";
        if (lyricItems != null) {
            for (MusicLyric item : lyricItems) {
                if (item.timeMs <= position) text = item.text == null ? "" : item.text;
                else break;
            }
        }
        if (!text.equals(binding.lyricLine.getText().toString())) binding.lyricLine.setText(text);
    }

    /** 跳过片头片尾：新歌自动跳片头，进片尾区间自动下一首（播放页存活期间生效）。 */
    private void handleSkipIntroOutro(long position, long duration) {
        MusicTrack track = MusicPlayer.current();
        if (track == null || !MusicPlayer.isPlaying() || duration <= 0) return;
        int intro = MusicSheets.skipIntroSec();
        if (intro > 0 && !track.id.equals(skipHandledTrackId)
                && position > 0 && position < intro * 1000L && duration > intro * 1000L + 5000) {
            skipHandledTrackId = track.id;
            MusicPlayer.seekTo(intro * 1000L);
            return;
        }
        int outro = MusicSheets.skipOutroSec();
        if (outro > 0 && !track.id.equals(outroHandledTrackId)
                && position > intro * 1000L && duration - position <= outro * 1000L) {
            outroHandledTrackId = track.id;
            MusicPlayer.next();
        }
    }

    private void updateRotation() {
        boolean playing = MusicPlayer.isPlaying();
        updateTonearm(playing);
        if (rotation == null) {
            if (rotation != null && rotation.isRunning()) rotation.pause();
            return;
        }
        if (playing) {
            if (!rotation.isStarted()) rotation.start();
            else if (rotation.isPaused()) rotation.resume();
        } else if (rotation.isRunning()) {
            rotation.pause();
        }
    }

    /**
     * 唱臂绕支点旋转（vector 按播放位绘制，0°=落针）：
     * 黑胶支点(185,14)唱片上方中间，暂停 -18° 外摆，唱头离开唱片到右上方；
     * 唱机球座(308,32)，暂停 -14° 外摆，唱头移出机台右外侧，绿灯灭变灰（播放绿灯亮）。
     */
    private void updateTonearm(boolean playing) {
        if (binding == null) return;
        binding.lamp.setBackgroundResource(playing
                ? R.drawable.shape_music_turntable_switch
                : R.drawable.shape_music_turntable_switch_off);
        if (tonearmDown != null && tonearmDown == playing) return;
        tonearmDown = playing;
        View arm = binding.tonearmImage;
        arm.post(() -> {
            float density = getResources().getDisplayMetrics().density;
            float k = arm.getWidth() / (340f * density);
            boolean tt = style == STYLE_TURNTABLE;
            arm.setPivotX((tt ? 308 : 185) * density * k);
            arm.setPivotY((tt ? 32 : 14) * density * k);
            float angle = playing ? 0f : (tt ? -14f : -18f);
            arm.animate().rotation(angle).setDuration(650).start();
        });
    }

    /** 解码 HTML 实体（如歌手名 Katy&amp;nbsp;Perry -> Katy Perry）并合并空白。 */
    private static String cleanText(String text) {
        if (text == null) return "";
        return text.replace("&nbsp;", " ").replace("&#160;", " ").replace("&#xA0;", " ")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
                .replaceAll("\\s+", " ").trim();
    }

    /** 音质/线路名去广告词（如「免费分享！切勿上当！」），只留干净音质名，空则显示「音质」。 */
    private static String cleanQualityLabel(String text) {
        String label = cleanText(text)
                .replaceAll("免费分享|切勿上当|谨防上当|谨防被骗|免费|分享|广告|推广|公众号|微信|QQ群|https?://\\S+|www\\.[^\\s]+", "")
                .replaceAll("^[!！|┃·\\-—:：\\s]+|[!！|┃·\\-—:：\\s]+$", "").trim();
        return label.isEmpty() ? "音质" : label;
    }

    private void toggleLyrics() {
        lyricsVisible = !lyricsVisible;
        scrolledLyricLine = -1;
        updateLyricsPanel();
        refreshProgress();
    }

    private void toggleFavorite() {
        MusicTrack track = MusicPlayer.current();
        if (track == null) return;
        boolean favorite = MusicFavorites.toggle(track);
        int icon = favorite ? R.drawable.ic_music_favorite_filled : R.drawable.ic_music_favorite;
        binding.favorite.setIconResource(icon);
        binding.favoriteCover.setImageResource(icon);
        applyFavoriteTint(favorite);
        Notify.show(favorite ? "已收藏" : "已取消收藏");
    }

    private void refreshQuality() {
        MusicTrack current = MusicPlayer.current();
        if (current != null && current.isT4()) {
            String label = "音质";
            // 优先 playerContent 返回的真音质名，其次才是详情线路名。
            if (current.t4QualityNames != null && !current.t4QualityNames.isEmpty()) {
                int index = Math.max(0, Math.min(current.t4QualityIndex, current.t4QualityNames.size() - 1));
                label = current.t4QualityNames.get(index);
            } else if (current.t4FlagNames != null && current.t4FlagKeys != null) {
                for (int i = 0; i < current.t4FlagKeys.size() && i < current.t4FlagNames.size(); i++) {
                    if (current.t4FlagKeys.get(i).equals(current.t4Flag == null ? "" : current.t4Flag)) label = current.t4FlagNames.get(i);
                }
            }
            binding.quality.setText(cleanQualityLabel(label));
            return;
        }
        String value = LxHost.qualityPreference();
        String label = "自动";
        for (int i = 0; i < QUALITY_VALUES.length; i++) {
            if (QUALITY_VALUES[i].equals(value)) label = i == 0 ? "自动" : QUALITY_VALUES[i].equals("flac") ? "无损FLAC" : QUALITY_VALUES[i].equals("flac24bit") ? "24bit" : QUALITY_VALUES[i].equals("320k") ? "高品质320K" : QUALITY_VALUES[i].equals("128k") ? "标准128K" : QUALITY_VALUES[i];
        }
        binding.quality.setText(label);
    }

    /** 音质选择底部 sheet：浅色圆角、拖动条、HQ 标题、两列白胶囊，选中蓝底白字、未选白底深字。 */
    private void showQualitySheet(String[] names, int checked, java.util.function.IntConsumer onPick) {
        // 打开者（音质胶囊，或封面更多菜单里的音质项对应的更多键）关闭后回焦。
        View current = getCurrentFocus();
        View opener = isValidFocus(current) ? current : binding.quality;
        BottomSheetDialog dialog = new BottomSheetDialog(this);
        dialog.setOnDismissListener(d -> restoreFocus(opener));
        View root = getLayoutInflater().inflate(R.layout.dialog_music_quality, null);
        root.setBackgroundResource(R.drawable.shape_music_light_player_sheet);
        recolorSheetText(root);
        GridLayout grid = root.findViewById(R.id.qualityGrid);
        View[] options = new View[names.length];
        for (int i = 0; i < names.length; i++) {
            int which = i;
            boolean selected = i == checked;
            TextView option = new TextView(this);
            option.setText(names[i]);
            option.setGravity(Gravity.CENTER);
            option.setTextSize(16);
            option.setMaxLines(1);
            option.setEllipsize(TextUtils.TruncateAt.END);
            option.setPadding(ResUtil.dp2px(12), 0, ResUtil.dp2px(12), 0);
            // 选中蓝底白字，未选白底深字（固定浅色版配色，不取主题色）。
            option.setTextColor(selected ? Color.WHITE : ink());
            option.setBackgroundResource(selected ? R.drawable.shape_music_light_player_quality_option_selected : R.drawable.shape_music_light_player_quality_option);
            // TV：音质项可聚焦，foreground 焦点框叠在描边背景上，OK 选择、返回关闭。
            option.setFocusable(true);
            option.setId(View.generateViewId());
            options[i] = option;
            option.setForeground(getDrawable(R.drawable.selector_music_light_player_focus));
            GridLayout.LayoutParams params = new GridLayout.LayoutParams();
            params.width = 0;
            params.height = ResUtil.dp2px(56);
            params.columnSpec = GridLayout.spec(i % 2, 1f);
            params.rowSpec = GridLayout.spec(i / 2);
            params.setMargins(ResUtil.dp2px(i % 2 == 0 ? 0 : 6), ResUtil.dp2px(i < 2 ? 0 : 12), ResUtil.dp2px(i % 2 == 0 ? 6 : 0), 0);
            option.setLayoutParams(params);
            option.setOnClickListener(v -> {
                dialog.dismiss();
                onPick.accept(which);
            });
            grid.addView(option);
        }
        // 两列网格显式焦点：左右同行、上下同列，四边自锁不丢焦。
        for (int i = 0; i < options.length; i++) {
            int left = i % 2 == 0 ? i : i - 1;
            int right = i % 2 == 1 || i + 1 >= options.length ? i : i + 1;
            int up = i < 2 ? i : i - 2;
            int down = i + 2 < options.length ? i + 2 : i;
            options[i].setNextFocusLeftId(options[left].getId());
            options[i].setNextFocusRightId(options[right].getId());
            options[i].setNextFocusUpId(options[up].getId());
            options[i].setNextFocusDownId(options[down].getId());
        }
        dialog.setContentView(root);
        dialog.setOnShowListener(d -> {
            FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet != null) {
                sheet.setBackgroundColor(Color.TRANSPARENT);
                BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(sheet);
                behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
                behavior.setSkipCollapsed(true);
                behavior.setDraggable(false);
            }
            // TV 初始焦点落在当前音质项，上下左右在网格内移动。
            if (checked >= 0 && checked < grid.getChildCount()) {
                View target = grid.getChildAt(checked);
                target.post(() -> target.requestFocus());
            }
        });
        dialog.show();
    }

    /** 音质 sheet 标题等文字固定深色配奶白底；HQ 徽标固定蓝底白字（不取主题色）。 */
    private void recolorSheetText(View view) {
        if (view instanceof TextView) {
            TextView text = (TextView) view;
            if ("HQ".contentEquals(text.getText())) {
                text.setTextColor(Color.WHITE);
                android.graphics.drawable.GradientDrawable badge =
                        new android.graphics.drawable.GradientDrawable();
                badge.setColor(accent());
                badge.setCornerRadius(6 * getResources().getDisplayMetrics().density);
                text.setBackground(badge);
            } else {
                text.setTextColor(ink());
            }
        } else if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) recolorSheetText(group.getChildAt(i));
        }
    }

    /**
     * T4 音质选择：优先 playerContent 多音质（与羊壳一致），
     * 还没解析过就先后台解析一次拿音质列表；真单音质时再退回详情线路。
     * resolveAttempted=true 表示本次点击已解析过一次（回调进来），无论成败
     * 都不再解析：能进面板（多音质/多线路）就进，进不了只提示一次。
     * 旧实现失败后 t4QualityNames 仍为空，回调递归又进解析分支，
     * 「正在获取音质…」与请求无限循环。
     */
    private void showT4QualityDialog(MusicTrack track) {
        showT4QualityDialog(track, false);
    }

    private void showT4QualityDialog(MusicTrack track, boolean resolveAttempted) {
        if (track.t4QualityNames != null && track.t4QualityNames.size() > 1) {
            String[] names = track.t4QualityNames.stream().map(MusicPlayerActivity::cleanQualityLabel).toArray(String[]::new);
            int checked = Math.max(0, Math.min(track.t4QualityIndex, names.length - 1));
            showQualitySheet(names, checked, which -> {
                if (which < 0 || which >= names.length || which == track.t4QualityIndex) return;
                track.t4QualityIndex = which;
                MusicT4.setQualityIndex(which);
                refreshQuality();
                int index = MusicPlayer.index();
                if (index >= 0) MusicPlayer.playAt(index);
                Notify.show("已切换音质：" + names[which]);
            });
            return;
        }
        boolean hasQualityNames = track.t4QualityNames != null && !track.t4QualityNames.isEmpty();
        String trackId = track.id == null ? "" : track.id;
        if (!hasQualityNames && !resolveAttempted
                && !trackId.equals(qualityResolveAttemptedTrackId)) {
            if (qualityResolvingTrackIds.contains(trackId)) {
                // 正常等待中：只提示状态，不重复发请求，也不设超时误判失败，
                // 等解析回调回来再进面板或报失败。
                Notify.show("正在获取音质…");
                return;
            }
            qualityResolvingTrackIds.add(trackId);
            Notify.show("正在获取音质…");
            Task.execute(() -> {
                boolean failed;
                try {
                    MusicT4.resolve(track);
                    failed = false;
                } catch (Exception ignored) {
                    failed = true;
                }
                boolean resolveFailed = failed;
                App.post(() -> {
                    qualityResolvingTrackIds.remove(trackId);
                    if (isFinishing() || isDestroyed()) return;
                    MusicTrack current = MusicPlayer.current();
                    // 解析期间已切歌：不把旧歌的面板/失败提示盖到新歌上；
                    // 切回旧歌时 refresh 已清尝试记录，可重新试。
                    if (current == null || !trackId.equals(current.id == null ? "" : current.id)) return;
                    qualityResolveAttemptedTrackId = trackId;
                    qualityResolveFailed = resolveFailed;
                    refreshQuality();
                    showT4QualityDialog(track, true);
                });
            });
            return;
        }
        if (track.t4FlagNames == null || track.t4FlagNames.size() <= 1) {
            if (!hasQualityNames && qualityResolveFailed
                    && trackId.equals(qualityResolveAttemptedTrackId)) {
                // 解析失败且没有可进的线路面板：明确失败，不再自动重试，
                // 同一首歌再点也只重复这句提示、不发请求，切歌后才可再试。
                Notify.show("获取音质失败，当前无法切换音质");
                return;
            }
            String only = track.t4QualityNames != null && !track.t4QualityNames.isEmpty()
                    ? cleanQualityLabel(track.t4QualityNames.get(0))
                    : track.t4FlagNames != null && !track.t4FlagNames.isEmpty() ? cleanQualityLabel(track.t4FlagNames.get(0)) : "";
            Notify.show(only.isEmpty() || "音质".equals(only) ? "当前歌曲只有一种音质" : "当前只有一种音质：" + only);
            return;
        }
        String[] names = track.t4FlagNames.stream().map(MusicPlayerActivity::cleanQualityLabel).toArray(String[]::new);
        int checked = 0;
        for (int i = 0; i < track.t4FlagKeys.size(); i++) {
            if (track.t4FlagKeys.get(i).equals(track.t4Flag == null ? "" : track.t4Flag)) checked = i;
        }
        showQualitySheet(names, checked, which -> {
            if (which < 0 || which >= track.t4FlagKeys.size()) return;
            if (track.t4FlagKeys.get(which).equals(track.t4Flag)) return;
            track.t4Flag = track.t4FlagKeys.get(which);
            track.t4EpisodeUrl = track.t4FlagUrls.get(which);
            track.id = track.t4SiteKey + "|" + track.t4Flag + "|" + track.t4EpisodeUrl;
            refreshQuality();
            int index = MusicPlayer.index();
            if (index >= 0) MusicPlayer.playAt(index);
            Notify.show("已切换音质：" + names[which]);
        });
    }

    private void showQualityDialog() {
        MusicTrack track = MusicPlayer.current();
        if (track != null && track.isT4()) {
            showT4QualityDialog(track);
            return;
        }
        String current = LxHost.qualityPreference();
        int checked = 0;
        for (int i = 0; i < QUALITY_VALUES.length; i++) if (QUALITY_VALUES[i].equals(current)) checked = i;
        showQualitySheet(QUALITY_LABELS, checked, which -> {
            String value = QUALITY_VALUES[which];
            if (value.equals(LxHost.qualityPreference())) return;
            LxHost.setQualityPreference(value);
            refreshQuality();
            int index = MusicPlayer.index();
            if (MusicPlayer.current() != null && index >= 0) {
                // 立即按新音质重解析当前歌（会从头播放）。
                MusicPlayer.playAt(index);
                Notify.show("已切换音质：" + QUALITY_LABELS[which] + "，正在重新解析");
            } else {
                Notify.show("已切换音质：" + QUALITY_LABELS[which] + "，下首歌生效");
            }
        });
    }


    /**
     * 本地已下载歌曲不再重复下载：localPath 非空立即置灰；在线歌曲异步查已下载记录，
     * 命中同样置灰。切回未下载的在线歌曲恢复可点。下载进行中保留按钮外进度环（不显示文字）。
     */
    private void refreshDownloadButton(MusicTrack track) {
        if (binding == null) return;
        if (downloading) {
            // TV：保持 enabled 以免焦点丢失，重复点击由 downloadCurrent 守卫挡住。
            binding.download.setEnabled(true);
            binding.download.setAlpha(1f);
            binding.download.setText("下载");
            if (binding.downloadRing.getVisibility() != View.VISIBLE) binding.downloadRing.showProgress(-1);
            return;
        }
        if (track == null) {
            downloadStateKey = "";
            currentDownloaded = true;
            applyDownloadButtonState();
            return;
        }
        String key = downloadTrackKey(track);
        // 无可播源条目、成人屏蔽开启时的 explicit 条目：下载置灰（焦点保留，
        // 点击由 downloadCurrent 守卫提示），与手机口径一致。
        boolean local = !value(track.localPath).isEmpty() || track.isAppleOnly()
                || MusicUnified.isAdultBlockedStoredTrack(track);
        if (!key.equals(downloadStateKey)) {
            downloadStateKey = key;
            currentDownloaded = local;
            if (!local) {
                Task.execute(() -> {
                    boolean hit = isDownloadedRecord(track);
                    App.post(() -> {
                        if (binding == null || downloading || !key.equals(downloadStateKey)) return;
                        currentDownloaded = hit;
                        applyDownloadButtonState();
                    });
                });
            }
        } else if (local) {
            currentDownloaded = true;
        }
        applyDownloadButtonState();
    }

    private void applyDownloadButtonState() {
        if (binding == null) return;
        // TV：已下载/下载中只置灰不禁用，否则焦点会丢；点击守卫见 downloadCurrent。
        binding.download.setEnabled(true);
        binding.download.setAlpha(currentDownloaded && !downloading ? 0.35f : 1f);
        binding.download.setText("下载");
        // 非下载中一律无环：完成置灰、失败恢复可点重试时环都消失。
        if (!downloading) binding.downloadRing.hide();
    }

    private static String downloadTrackKey(MusicTrack track) {
        if (track == null) return "";
        return value(track.source) + "\u0001" + value(track.id) + "\u0001"
                + value(track.t4SiteKey) + "\u0001" + value(track.t4EpisodeUrl) + "\u0001"
                + value(track.hash) + "\u0001" + value(track.copyrightId) + "\u0001"
                + value(track.name) + "\u0001" + value(track.singer) + "\u0001"
                + value(track.localPath);
    }

    private static String value(String text) {
        return text == null ? "" : text.trim();
    }

    private static boolean isDownloadedRecord(MusicTrack track) {
        if (track == null) return false;
        for (MusicTrack item : MusicDownloads.all()) {
            if (item == null || TextUtils.isEmpty(item.localPath)) continue;
            if (!value(track.localPath).isEmpty() && value(track.localPath).equals(value(item.localPath))) return true;
            if (!value(track.id).isEmpty() && !"local".equals(value(track.source))
                    && value(track.id).equals(value(item.id))
                    && value(track.source).equals(value(item.source))) return true;
            if (!value(track.t4SiteKey).isEmpty() && !value(track.t4EpisodeUrl).isEmpty()
                    && value(track.t4SiteKey).equals(value(item.t4SiteKey))
                    && value(track.t4EpisodeUrl).equals(value(item.t4EpisodeUrl))) return true;
            if (!value(track.hash).isEmpty() && value(track.hash).equals(value(item.hash))) return true;
            if (!value(track.copyrightId).isEmpty()
                    && value(track.copyrightId).equals(value(item.copyrightId))) return true;
            // 旧版无记录文件扫描补列时只有歌名/歌手可匹配。
            if (!value(track.name).isEmpty() && !value(track.singer).isEmpty()
                    && value(track.name).equalsIgnoreCase(value(item.name))
                    && value(track.singer).equalsIgnoreCase(value(item.singer))) return true;
        }
        return false;
    }

    /** 下载当前歌曲到 /TV/music/，地址用洛雪音源按当前音质偏好解析。 */
    private void downloadCurrent() {
        MusicTrack track = MusicPlayer.current();
        if (track == null || downloading) return;
        if (track.isAppleOnly()) {
            Notify.show("暂无可下载的全曲来源");
            return;
        }
        // 成人屏蔽开启时 explicit 歌不下载（旧收藏/最近点进播放页同样拦）；
        // 候选混有 explicit 版时改下干净候选，不直解代表曲（见 downloadableTrack）。
        final MusicTrack downloadTrack = MusicUnified.downloadableTrack(track);
        if (downloadTrack == null) {
            Notify.show("该歌曲已被成人内容屏蔽，不能下载");
            refreshDownloadButton(track);
            return;
        }
        if (!value(track.localPath).isEmpty()
                || (currentDownloaded && downloadTrackKey(track).equals(downloadStateKey))) {
            refreshDownloadButton(track);
            return;
        }
        downloading = true;
        // 解析阶段先转圈（不确定进度），拿到总字节后按百分比画环，全程不显示文字。
        setDownloadProgress(-1);
        Task.execute(() -> {
            File part = null;
            try {
                // 解析前再复查一次：点击后、解析前开启屏蔽也不下 explicit 全曲。
                if (MusicUnified.isAdultBlockedStoredTrack(downloadTrack)) {
                    throw new IllegalStateException("该歌曲已被成人内容屏蔽，不能下载");
                }
                MusicT4.Resolved resolved = downloadTrack.isT4()
                        ? MusicT4.resolve(downloadTrack)
                        : new MusicT4.Resolved(LxHost.resolve(downloadTrack), null);
                String url = resolved.url;
                File dir = new File(Path.tv(), "music");
                if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("无法创建下载目录");
                String base = fileBaseName(downloadTrack);
                String ext = extensionFromUrl(url);
                if (ext != null) {
                    File existing = new File(dir, base + "." + ext);
                    if (existing.exists() && existing.length() > 0) {
                        MusicDownloads.record(downloadTrack, existing);
                        finishDownload("已下载：" + existing.getAbsolutePath(), true, track);
                        return;
                    }
                }
                Request.Builder requestBuilder = new Request.Builder().url(url)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
                for (java.util.Map.Entry<String, String> header : resolved.headers.entrySet()) {
                    if (header.getKey() != null && header.getValue() != null) requestBuilder.header(header.getKey(), header.getValue());
                }
                Request request = requestBuilder.build();
                try (Response response = OkHttp.client(30000).newCall(request).execute()) {
                    if (!response.isSuccessful()) throw new IllegalStateException("下载失败（HTTP " + response.code() + "）");
                    ResponseBody body = response.body();
                    if (body == null) throw new IllegalStateException("下载失败：无响应数据");
                    if (ext == null) ext = extensionFromContentType(body.contentType() == null ? "" : body.contentType().toString());
                    File target = new File(dir, base + "." + ext);
                    if (target.exists() && target.length() > 0) {
                        MusicDownloads.record(downloadTrack, target);
                        finishDownload("已下载：" + target.getAbsolutePath(), true, track);
                        return;
                    }
                    part = new File(dir, base + "." + ext + ".part");
                    long total = body.contentLength();
                    long done = 0;
                    int lastPercent = -1;
                    try (InputStream input = body.byteStream(); OutputStream output = new FileOutputStream(part)) {
                        byte[] buffer = new byte[64 * 1024];
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            output.write(buffer, 0, read);
                            done += read;
                            if (total > 0) {
                                int percent = (int) Math.min(100, done * 100 / total);
                                if (percent != lastPercent) {
                                    lastPercent = percent;
                                    setDownloadProgress(percent);
                                }
                            }
                        }
                    }
                    if (done <= 0) throw new IllegalStateException("下载失败：文件为空");
                    if (target.exists()) target.delete();
                    if (!part.renameTo(target)) throw new IllegalStateException("下载失败：无法保存文件");
                    part = null;
                    MusicDownloads.record(downloadTrack, target);
                    finishDownload("下载完成：" + target.getAbsolutePath(), true, track);
                }
            } catch (Exception e) {
                if (part != null && part.exists()) part.delete();
                String message = e.getMessage();
                finishDownload(TextUtils.isEmpty(message) ? "下载失败" : message.startsWith("下载失败") ? message : "下载失败：" + message, false, track);
            }
        });
    }

    /**
     * 下载进度只画按钮外一圈进度环，不显示文字/百分比字符：
     * percent 0~100（已下字节/总字节），-1 为解析中或总大小未知时转圈。
     * 后台下载线程调用，内部切回主线程更新。
     */
    private void setDownloadProgress(int percent) {
        App.post(() -> {
            if (binding == null || !downloading) return;
            binding.download.setEnabled(true);
            binding.download.setAlpha(1f);
            binding.download.setText("下载");
            binding.downloadRing.showProgress(percent);
        });
    }

    private void finishDownload(String message, boolean success, MusicTrack downloadedTrack) {
        App.post(() -> {
            downloading = false;
            if (binding != null) {
                binding.download.setText("下载");
                binding.downloadRing.hide();
                MusicTrack track = MusicPlayer.current();
                if (success && track != null
                        && downloadTrackKey(track).equals(downloadTrackKey(downloadedTrack))) {
                    downloadStateKey = downloadTrackKey(track);
                    currentDownloaded = true;
                    applyDownloadButtonState();
                } else {
                    // 下载期间切了歌：重新判定当前歌，避免把新歌误标为已下载。
                    downloadStateKey = "\u0000";
                    refreshDownloadButton(track);
                }
            }
            Notify.show(message);
        });
    }

    private static String fileBaseName(MusicTrack track) {
        String singer = sanitize(track.singer);
        String name = sanitize(track.name);
        if (name.isEmpty()) name = "未知歌曲";
        return singer.isEmpty() ? name : singer + " - " + name;
    }

    private static String sanitize(String text) {
        if (text == null) return "";
        return text.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
    }

    private static String extensionFromUrl(String url) {
        if (url == null) return null;
        String path = url.split("[?#]")[0].toLowerCase(Locale.US);
        for (String ext : new String[]{"mp3", "flac", "m4a", "aac", "ogg", "wav"}) {
            if (path.endsWith("." + ext)) return ext;
        }
        return null;
    }

    private static String extensionFromContentType(String contentType) {
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.US);
        if (type.contains("flac")) return "flac";
        if (type.contains("mp4") || type.contains("m4a")) return "m4a";
        if (type.contains("aac")) return "aac";
        if (type.contains("ogg")) return "ogg";
        if (type.contains("wav")) return "wav";
        return "mp3";
    }

    private void refreshTimerLabel() {
        if (binding == null) return;
        boolean active = MusicSheets.timerActive();
        binding.timer.setText(active ? MusicSheets.timerLabel() : "定时");
        binding.timer.setTextColor(active ? accent() : ink());
        binding.timer.setIconTint(android.content.res.ColorStateList.valueOf(active ? accent() : ink()));
    }

    private void loadLyrics(MusicTrack track) {
        scrolledLyricLine = -1;
        lyricTrackId = track.id;
        lyricItems = null;
        binding.lyricLine.setText("");
        lyricAdapter.setItems(null);
        updateLyricsPanel();
        // T4/本地歌曲站源无歌词字段，按歌名+歌手去公开接口匹配并缓存。
        Task.execute(() -> {
            try {
                List<MusicLyric> lyrics = track.isT4() || track.isLocal()
                        ? MusicLyrics.load(track)
                        : MusicPlatforms.api(track.source).lyrics(track.id);
                App.post(() -> {
                    if (!track.id.equals(lyricTrackId)) return;
                    lyricItems = lyrics;
                    lyricAdapter.setItems(lyrics);
                    updateLyricsPanel();
                    refreshProgress();
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (!track.id.equals(lyricTrackId)) return;
                    lyricAdapter.setItems(null);
                    updateLyricsPanel();
                });
            }
        });
    }

    private void refreshMode() {
        int icon = switch (MusicPlayer.mode()) {
            case SEQUENCE -> R.drawable.ic_music_mode_sequence;
            case SHUFFLE -> R.drawable.ic_music_mode_shuffle;
            case REPEAT_ONE -> R.drawable.ic_music_mode_repeat_one;
            case REPEAT_ALL -> R.drawable.ic_music_mode_repeat_all;
        };
        binding.mode.setImageResource(icon);
    }

    /** 全屏封面 ··· 菜单：收纳功能行入口。 */
    private void showMoreMenu() {
        String[] items = {"定时关闭", "跳过片头片尾", "歌词样式", "音质选择", "下载歌曲"};
        View current = getCurrentFocus();
        View opener = isValidFocus(current) ? current : binding.moreCover;
        androidx.appcompat.app.AlertDialog menu = new MaterialAlertDialogBuilder(this)
                .setItems(items, (dialog, which) -> {
                    switch (which) {
                        case 0 -> MusicSheets.showTimer(this, this::refreshTimerLabel);
                        case 1 -> MusicSheets.showSkip(this);
                        case 2 -> MusicSheets.showLyricStyle(this, () -> {
                            lyricAdapter.refreshStyle();
                            refreshProgress();
                        });
                        case 3 -> showQualityDialog();
                        case 4 -> downloadCurrent();
                    }
                })
                .show();
        menu.setOnDismissListener(dialog -> restoreFocus(opener));
    }

    private void showQueue() {
        MusicSheets.showQueue(this);
    }
}
