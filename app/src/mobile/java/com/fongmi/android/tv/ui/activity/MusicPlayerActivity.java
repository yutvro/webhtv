package com.fongmi.android.tv.ui.activity;

import android.animation.ObjectAnimator;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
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
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.custom.MusicSingerNames;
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
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** 羊壳式全屏播放器：黑胶唱机（两种样式）、同步歌词、收藏、音质、下载、定时关闭、播放模式与队列。 */
public class MusicPlayerActivity extends BaseActivity implements MusicPlayer.Listener {

    // v2：默认黑胶浅粉（羊壳默认），旧键存的全屏封面不再沿用；之后记住用户选择。
    private static final String KEY_STYLE = "music_player_style_v2";
    private static final int STYLE_VINYL = 0;
    private static final int STYLE_TURNTABLE = 1;
    private static final int STYLE_COVER = 2;
    private static final String[] QUALITY_VALUES = {"auto", "128k", "320k", "flac", "flac24bit"};
    private static final String[] QUALITY_LABELS = {"自动", "128k", "320k", "无损FLAC", "FLAC 24bit"};

    /**
     * 当前播放页实例（弱引用）：播放页只允许一个。singleTop 只在栈顶时复用，
     * 播放页→歌手页→点歌会再叠一个播放页，两个实例都注册 MusicPlayer 监听、
     * 双份回调（跳片头/失败重试等副作用跑两遍）。新实例创建时先摘掉旧实例
     * 的监听再 finish 旧实例（关旧开新）：栈变为 …→歌手页→新播放页，
     * 返回回歌手页、再返回回进入歌手页前的位置，finish 不停 MusicPlayer，
     * 返回不中断播放口径不变。
     */
    private static WeakReference<MusicPlayerActivity> currentInstance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ActivityMusicPlayerBinding binding;
    private MusicLyricAdapter lyricAdapter;
    private ObjectAnimator rotation;
    private boolean lyricsVisible;
    private boolean coverPlaceholderNeeded;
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
    // 已滚动到的歌词行，换行才滚一次，ticker 重复回调不重触发 smoothScroll。
    private int scrolledLyricLine = -1;
    // 用户手动滑动歌词期间暂停自动跟随，松手停稳后再等一会儿才恢复，不抢滚。
    private boolean lyricUserScrolling;
    private long lyricFollowResumeAt;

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
    protected void initView(Bundle savedInstanceState) {
        // 关旧开新：先摘旧监听（本实例稍后才 addListener，任一时刻只一份
        // 回调），再 finish 旧页；旧页 onDestroy 的 removeListener 幂等。
        MusicPlayerActivity previous = currentInstance == null ? null : currentInstance.get();
        currentInstance = new WeakReference<>(this);
        if (previous != null && previous != this
                && !previous.isFinishing() && !previous.isDestroyed()) {
            MusicPlayer.removeListener(previous);
            previous.finish();
        }
        lyricAdapter = new MusicLyricAdapter();
        binding.lyrics.setLayoutManager(new LinearLayoutManager(this));
        binding.lyrics.setAdapter(lyricAdapter);
        // 只认手指拖动（DRAGGING），程序 smoothScroll 是 SETTLING，不会误暂停跟随。
        binding.lyrics.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    lyricUserScrolling = true;
                } else if (newState == RecyclerView.SCROLL_STATE_IDLE && lyricUserScrolling) {
                    lyricUserScrolling = false;
                    lyricFollowResumeAt = System.currentTimeMillis() + 3000;
                    // 手动滑走后已滚记录失效：停稳约 3 秒后即使还在同一行也要
                    // 滚回当前行（旧逻辑同行直接返回，同一行内永远不恢复跟随）。
                    scrolledLyricLine = -1;
                }
            }
        });
        lyricAdapter.refreshStyle();
        rotation = ObjectAnimator.ofFloat(binding.disc, View.ROTATION, 0f, 360f);
        rotation.setDuration(24000);
        rotation.setInterpolator(new LinearInterpolator());
        rotation.setRepeatCount(ObjectAnimator.INFINITE);
        style = Prefers.getInt(KEY_STYLE, STYLE_VINYL);
        // 舞台高度自适应：唱片按可用宽高取 min(340dp, 可用) 等比缩小，完整圆形不裁切。
        binding.stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
            if (r - l != orr - ol || b - t != ob - ot) layoutStage();
        });
        applyStyle();
        refreshQuality();
        MusicPlayer.addListener(this);
        refresh();
    }

    @Override
    protected void initEvent() {
        binding.close.setOnClickListener(view -> finish());
        binding.styleSwitch.setOnClickListener(view -> {
            // 黑胶 -> 唱机 -> 全屏封面 三种样式轮换，不显示样式字样。
            // 歌词模式下按样式键先退出歌词再轮换，保证按钮永远能切回去（封面模式无功能行）。
            lyricsVisible = false;
            scrolledLyricLine = -1;
            style = (style + 1) % 3;
            Prefers.put(KEY_STYLE, style);
            applyStyle();
            updateRotation();
        });
        binding.stage.setOnClickListener(view -> toggleLyrics());
        binding.turntable.setOnClickListener(view -> toggleLyrics());
        // 歌词 RecyclerView 铺满舞台且消费触摸滚动，setOnClickListener 点不回去；
        // 用单击手势切回（不拦截事件，上下滚动看歌词不受影响，滑动不会误触发）。
        GestureDetector lyricTap = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                toggleLyrics();
                return false;
            }
        });
        binding.lyrics.setOnTouchListener((view, event) -> {
            lyricTap.onTouchEvent(event);
            return false;
        });
        binding.lyricEmpty.setOnClickListener(view -> toggleLyrics());
        binding.favorite.setOnClickListener(view -> toggleFavorite());
        binding.favoriteCover.setOnClickListener(view -> toggleFavorite());
        binding.moreCover.setOnClickListener(view -> showMoreMenu());
        binding.title.setOnLongClickListener(view -> { showMoreMenu(); return true; });
        binding.lyricsBtn.setOnClickListener(view -> toggleLyrics());
        binding.quality.setOnClickListener(view -> showQualityDialog());
        binding.download.setOnClickListener(view -> downloadCurrent());
        binding.timer.setOnClickListener(view -> MusicSheets.showTimer(this, this::refreshTimerLabel));
        binding.skip.setOnClickListener(view -> MusicSheets.showSkip(this));
        binding.lyricStyle.setOnClickListener(view -> MusicSheets.showLyricStyle(this, () -> {
            lyricAdapter.refreshStyle();
            scrolledLyricLine = -1;
            refreshProgress();
        }));
        binding.play.setOnClickListener(view -> {
            resetFailureState();
            // 失败停住后点播放要重新解析当前歌，普通 resume 在出错状态下无反应。
            int index = MusicPlayer.index();
            if (!TextUtils.isEmpty(MusicPlayer.error()) && index >= 0) MusicPlayer.playAt(index);
            else MusicPlayer.toggle();
        });
        binding.next.setOnClickListener(view -> {
            resetFailureState();
            MusicPlayer.next();
        });
        binding.previous.setOnClickListener(view -> {
            resetFailureState();
            MusicPlayer.previous();
        });
        binding.mode.setOnClickListener(view -> {
            MusicPlayer.Mode mode = MusicPlayer.cycleMode();
            Notify.show(mode.label);
            refreshMode();
        });
        binding.queue.setOnClickListener(view -> showQueue());
        binding.seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) binding.position.setText(MusicTrackAdapter.format(MusicPlayer.durationMs() * progress / 1000));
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

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(ticker);
        refresh();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        MusicPlayer.removeListener(this);
        if (currentInstance != null && currentInstance.get() == this) {
            currentInstance = null;
        }
        if (rotation != null) rotation.cancel();
        super.onDestroy();
    }

    @Override
    public void onMusicStateChanged() {
        refresh();
    }

    /** 三种样式：黑胶（浅紫灰渐变大唱片）/ 唱机（白色机身+绿灯）/ 全屏封面（封面铺满+渐变底部）。 */
    private void applyStyle() {
        boolean cover = style == STYLE_COVER;
        boolean turntable = style == STYLE_TURNTABLE;
        binding.root.setBackgroundResource(turntable
                ? R.drawable.shape_music_player_bg_white : R.drawable.shape_music_player_bg);
        // 羊壳封面模式：封面图全屏铺满（coverBg centerCrop），无前景方图、不压暗。
        binding.coverBg.setVisibility(cover ? View.VISIBLE : View.GONE);
        binding.coverFull.setVisibility(View.GONE);
        binding.coverBg.setAlpha(1f);
        // 封面模式歌名/歌手移到底部左对齐，顶部只留下拉/计数/图片图标。
        binding.title.setVisibility(cover ? View.GONE : View.VISIBLE);
        binding.artist.setVisibility(cover ? View.GONE : View.VISIBLE);
        binding.styleSwitch.setImageResource(cover ? R.drawable.ic_music_image : R.drawable.ic_music_disc);
        binding.coverFade.setVisibility(cover ? View.VISIBLE : View.GONE);
        binding.disc.setVisibility(View.VISIBLE);
        applyLyricsVisibility();
        if (!cover) binding.turntable.bringToFront();
        binding.turntableBase.setVisibility(turntable ? View.VISIBLE : View.GONE);
        binding.turntableMark.setVisibility(turntable ? View.VISIBLE : View.GONE);
        binding.lamp.setVisibility(turntable ? View.VISIBLE : View.GONE);
        // 黑胶弯臂小白唱头；唱机银球座粗臂大黑唱头（整图 vector，播放位绘制）。
        binding.tonearmImage.setImageResource(turntable
                ? R.drawable.ic_music_tonearm_turntable : R.drawable.ic_music_tonearm_vinyl);
        binding.tonearmImage.setVisibility(cover ? View.GONE : View.VISIBLE);
        // 机台灰底在最下，唱片/P/开关/唱臂依次在上（唱机空白曾因 base elevation 盖住上层）。
        binding.turntableBase.bringToFront();
        binding.disc.bringToFront();
        binding.coverPlaceholder.bringToFront();
        binding.turntableMark.bringToFront();
        binding.lamp.bringToFront();
        binding.tonearmImage.bringToFront();
        layoutStage();
        int titleColor = cover ? Color.WHITE : Color.parseColor("#22242A");
        int subColor = cover ? Color.parseColor("#D8D2E8") : Color.parseColor("#8A84A0");
        binding.title.setTextColor(titleColor);
        binding.artist.setTextColor(subColor);
        binding.lyricLine.setTextColor(subColor);
        binding.queuePosition.setTextColor(subColor);
        binding.position.setTextColor(subColor);
        binding.duration.setTextColor(subColor);
        int iconTint = cover ? Color.WHITE : Color.parseColor("#3A3D45");
        binding.close.setColorFilter(iconTint);
        binding.styleSwitch.setColorFilter(iconTint);
        binding.mode.setColorFilter(iconTint);
        binding.previous.setColorFilter(iconTint);
        binding.next.setColorFilter(iconTint);
        binding.queue.setColorFilter(iconTint);
        binding.lyricsBtn.setColorFilter(iconTint);
        binding.skip.setColorFilter(iconTint);
        binding.lyricStyle.setColorFilter(iconTint);
        // 羊壳封面模式隐藏功能行，显示歌名行（♡/···）；黑胶/唱机功能行 6 小按钮。
        binding.coverActions.setVisibility(cover ? View.VISIBLE : View.GONE);
        binding.functionRow.setVisibility(cover ? View.GONE : View.VISIBLE);
        binding.quality.setVisibility(View.VISIBLE);
        // 底部顺序：封面=歌名行/进度/时间+音质/控制；其余=功能/控制/进度/时间。
        binding.bottomPanel.removeAllViews();
        if (cover) {
            binding.bottomPanel.addView(binding.coverActions);
            binding.bottomPanel.addView(binding.seek);
            binding.bottomPanel.addView(binding.timesRow);
            binding.bottomPanel.addView(binding.controlRow);
        } else {
            binding.bottomPanel.addView(binding.coverActions);
            binding.bottomPanel.addView(binding.functionRow);
            binding.bottomPanel.addView(binding.controlRow);
            binding.bottomPanel.addView(binding.seek);
            binding.bottomPanel.addView(binding.timesRow);
        }
        // 封面模式控制行白色图标无紫圆；黑胶/唱机紫色大圆播放键。
        binding.play.setBackgroundResource(cover ? 0 : R.drawable.shape_music_play_button);
        binding.play.setElevation(cover ? 0 : 8 * getResources().getDisplayMetrics().density);
        int funcTint = cover ? Color.WHITE : Color.parseColor("#3A3D45");
        MusicTrack current = MusicPlayer.current();
        if (current != null && MusicFavorites.isFavorite(current)) binding.favorite.clearColorFilter();
        else binding.favorite.setColorFilter(funcTint);
        binding.download.setIconTint(android.content.res.ColorStateList.valueOf(funcTint));
        binding.download.setTextColor(funcTint);
        refreshDownloadButton(current);
        refreshTimerLabel();
        binding.bottomPanel.setBackgroundResource(0);
        binding.bottomPanel.setPadding(0, 0, 0, 0);
        binding.seek.setProgressDrawable(getDrawable(cover
                ? R.drawable.shape_music_seek_progress_cover : R.drawable.shape_music_seek_progress));
        binding.seek.setThumb(getDrawable(cover
                ? R.drawable.shape_music_seek_thumb_cover : R.drawable.shape_music_seek_thumb));
        int grayIcon = Color.parseColor("#3A3D45");
        binding.skip.setColorFilter(cover ? Color.WHITE : grayIcon);
        binding.lyricsBtn.setColorFilter(cover ? Color.WHITE : grayIcon);
        binding.lyricStyle.setColorFilter(cover ? Color.WHITE : grayIcon);
        // 音质文字：封面模式进度条下方居中桃色（如高品质320K）。
        binding.quality.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.TRANSPARENT));
        binding.quality.setTextColor(Color.parseColor(cover ? "#F2B8A0" : "#7C5CFF"));
        refreshQuality();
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
        updateRotation();
    }

    private void setSize(View view, int dp) {
        ViewGroup.LayoutParams params = view.getLayoutParams();
        int px = (int) (dp * getResources().getDisplayMetrics().density + 0.5f);
        params.width = px;
        params.height = px;
        view.setLayoutParams(params);
    }

    /**
     * 舞台等比缩放：机台边长 = min(340dp, 舞台宽, 舞台高)，唱片/封面/唱针全部按比例，
     * 屏幕高度不足时唱片完整圆形不裁切，唱针支点完整可见。
     */
    private void layoutStage() {
        if (binding == null) return;
        float density = getResources().getDisplayMetrics().density;
        int stageW = binding.stage.getWidth();
        int stageH = binding.stage.getHeight();
        int max = (int) (340 * density);
        int size = max;
        if (stageW > 0) size = Math.min(size, stageW);
        if (stageH > 0) size = Math.min(size, stageH);
        if (size <= 0) size = max;
        float k = size / (340f * density);
        setSizePx(binding.turntable, size);
        int discDp = style == STYLE_TURNTABLE ? 268 : 260;
        int discPx = (int) (discDp * density * k);
        setSizePx(binding.disc, discPx);
        // 羊壳黑胶封面占唱片约78%留黑边；唱机封面占约55%。
        int coverPx = (int) (discPx * (style == STYLE_TURNTABLE ? 0.55f : 0.78f));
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
        coverPlaceholderNeeded = show;
        boolean visible = show && style != STYLE_COVER && !lyricsVisible;
        binding.coverPlaceholder.setVisibility(visible ? View.VISIBLE : View.GONE);
        binding.cover.setVisibility(show ? View.INVISIBLE : View.VISIBLE);
    }

    private void refresh() {
        if (binding == null) return;
        MusicTrack track = MusicPlayer.current();
        int total = MusicPlayer.queue().size();
        int index = MusicPlayer.index();
        binding.queuePosition.setText(total <= 0 ? "- / -"
                : Math.min(Math.max(index + 1, 1), total) + " / " + total);
        if (track == null) {
            binding.title.setText("暂无播放歌曲");
            bindArtist("");
            binding.play.setImageResource(R.drawable.ic_music_play);
            binding.playLoading.setVisibility(View.GONE);
            binding.favorite.setImageResource(R.drawable.ic_music_favorite);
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
        bindArtist(singer);
        binding.titleCover.setText(songTitle);
        if (MusicPlayer.isPlaying()) resetFailureState();
        boolean loading = MusicPlayer.isLoading();
        binding.playLoading.setVisibility(loading ? View.VISIBLE : View.GONE);
        binding.play.setImageResource(MusicPlayer.isPlaying() ? R.drawable.ic_music_pause : R.drawable.ic_music_play);
        binding.play.setImageAlpha(loading ? 0 : 255);
        binding.play.setEnabled(true);
        int favoriteIcon = MusicFavorites.isFavorite(track) ? R.drawable.ic_music_favorite_filled : R.drawable.ic_music_favorite;
        binding.favorite.setImageResource(favoriteIcon);
        binding.favoriteCover.setImageResource(favoriteIcon);
        if (MusicFavorites.isFavorite(track)) { binding.favoriteCover.clearColorFilter(); binding.favorite.clearColorFilter(); }
        else { binding.favoriteCover.setColorFilter(Color.WHITE); binding.favorite.setColorFilter(style == STYLE_COVER ? Color.WHITE : Color.parseColor("#3A3D45")); }
        refreshDownloadButton(track);
        String error = MusicPlayer.error();
        maybeRetry(track, error, loading);
        // 加载/播放时不显示文字提示，只转圈（playLoading）；仅失败时显示错误。
        String status = loading ? "" : error;
        binding.status.setText(status);
        binding.status.setVisibility(TextUtils.isEmpty(status) ? View.GONE : View.VISIBLE);
        refreshMode();
        refreshProgress();
        updateRotation();
    }

    /**
     * 歌手名可点进歌手全部歌曲页（黑胶/唱机顶部行与封面模式底部行共用）：
     * 数据来自 MusicPlayer.current() 的 MusicTrack.singer，队列/收藏/最近/下载
     * 等入口播的歌都在同一队列里，本地下载歌同样可点；多歌手逐个可点，
     * 空/未知/佚名与来源名兜底不可点无下划线（见 MusicSingerNames）。
     * 返回播放页时播放不中断（歌手页独立 Activity 叠在上面）。
     */
    private void bindArtist(String singer) {
        MusicTrack track = MusicPlayer.current();
        List<String> excluded = track == null || TextUtils.isEmpty(track.sourceLabel)
                ? Collections.emptyList() : Collections.singletonList(track.sourceLabel);
        MusicSingerNames.Listener listener = name -> MusicArtistActivity.start(this, name);
        MusicSingerNames.apply(binding.artist, singer, "", excluded, listener);
        MusicSingerNames.apply(binding.artistCover, singer, "", excluded, listener);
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
            binding.position.setText(MusicTrackAdapter.format(position));
        }
        binding.duration.setText(MusicTrackAdapter.format(duration));
        int line = lyricAdapter.updatePosition(position);
        updateLyricLine(position);
        if (lyricsVisible && line >= 0) scrollLyricTo(line);
        handleSkipIntroOutro(position, duration);
        updateRotation();
    }

    /**
     * 只在换行时平滑滚一次，当前行停在歌词区约 2/5 高度处固定不动。
     * 旧实现 ticker 每 300ms 无条件 smoothScrollToPosition，动画被反复重启，
     * 表现为上下跳动。正常跟随行未变直接返回；手动滑动/暂停跟随期间先失效
     * 已滚记录再返回，恢复跟随后滚到当时当前行（还在同一行也滚回）；
     * 列表未布局好时不记账，下个 ticker 再试。
     */
    private void scrollLyricTo(int line) {
        if (binding == null) return;
        if (lyricUserScrolling || System.currentTimeMillis() < lyricFollowResumeAt) {
            scrolledLyricLine = -1;
            return;
        }
        if (line == scrolledLyricLine) return;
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
        // 无可播源条目不播（队列入口已过滤，这里兜底），不参与跳片头片尾。
        if (track == null || track.isAppleOnly()
                || !MusicPlayer.isPlaying() || duration <= 0) return;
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
        if (rotation == null || lyricsVisible) {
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
        lyricUserScrolling = false;
        lyricFollowResumeAt = 0;
        applyLyricsVisibility();
        updateRotation();
        refreshProgress();
    }

    /**
     * 舞台模式唯一渲染入口：黑胶/唱机（turntable）/ 全屏封面（coverBg 由 applyStyle 管）/
     * 歌词三者互斥且可逆。任何入口（舞台点击、歌词区单击、功能行歌词键、样式键、
     * 封面菜单歌词项）只改 lyricsVisible/style 后调这里，避免各处 visibility 不一致切不回去。
     */
    private void applyLyricsVisibility() {
        boolean hasLyrics = lyricAdapter != null && lyricAdapter.getItemCount() > 0;
        binding.turntable.setVisibility(lyricsVisible || style == STYLE_COVER ? View.GONE : View.VISIBLE);
        binding.lyrics.setVisibility(lyricsVisible && hasLyrics ? View.VISIBLE : View.GONE);
        binding.lyricEmpty.setVisibility(lyricsVisible && !hasLyrics ? View.VISIBLE : View.GONE);
        binding.coverPlaceholder.setVisibility(
                coverPlaceholderNeeded && !lyricsVisible && style != STYLE_COVER ? View.VISIBLE : View.GONE);
    }

    private void toggleFavorite() {
        MusicTrack track = MusicPlayer.current();
        if (track == null) return;
        boolean favorite = MusicFavorites.toggle(track);
        int icon = favorite ? R.drawable.ic_music_favorite_filled : R.drawable.ic_music_favorite;
        binding.favorite.setImageResource(icon);
        binding.favoriteCover.setImageResource(icon);
        if (favorite) { binding.favoriteCover.clearColorFilter(); binding.favorite.clearColorFilter(); }
        else { binding.favoriteCover.setColorFilter(Color.WHITE); binding.favorite.setColorFilter(style == STYLE_COVER ? Color.WHITE : Color.parseColor("#3A3D45")); }
        Notify.show(favorite ? "已收藏" : "已取消收藏");
    }

    private void refreshQuality() {
        MusicTrack current = MusicPlayer.current();
        if (current != null && current.isAppleOnly()) {
            binding.quality.setText("无可播源");
            return;
        }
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

    /** 羊壳式音质选择底部 sheet：深色圆角、拖动条、HQ 标题、两列描边按钮，选中紫底紫字。 */
    private void showQualitySheet(String[] names, int checked, java.util.function.IntConsumer onPick) {
        BottomSheetDialog dialog = new BottomSheetDialog(this);
        View root = getLayoutInflater().inflate(R.layout.dialog_music_quality, null);
        GridLayout grid = root.findViewById(R.id.qualityGrid);
        for (int i = 0; i < names.length; i++) {
            int which = i;
            boolean selected = i == checked;
            TextView option = new TextView(this);
            option.setText(names[i]);
            option.setGravity(Gravity.CENTER);
            option.setTextSize(16);
            option.setTextColor(Color.parseColor(selected ? "#C39BFF" : "#E8E8EE"));
            option.setBackgroundResource(selected ? R.drawable.shape_music_quality_option_selected : R.drawable.shape_music_quality_option);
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
        dialog.setContentView(root);
        dialog.setOnShowListener(d -> {
            FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet == null) return;
            sheet.setBackgroundColor(Color.TRANSPARENT);
            BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(sheet);
            behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
            behavior.setSkipCollapsed(true);
        });
        dialog.show();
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
        if (track != null && track.isAppleOnly()) {
            Notify.show("该歌曲暂无可播放来源");
            return;
        }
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
            binding.download.setEnabled(false);
            binding.download.setAlpha(1f);
            binding.download.setText("");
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
        // 无可播源条目、成人屏蔽开启时的 explicit 条目：下载置灰，无全曲可下。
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
        boolean disabled = downloading || currentDownloaded;
        binding.download.setEnabled(!disabled);
        binding.download.setAlpha(currentDownloaded && !downloading ? 0.35f : 1f);
        binding.download.setText("");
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
        // 无可播源条目不下载（按钮已置灰，这里再兜底防误触/状态竞态）。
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
            binding.download.setEnabled(false);
            binding.download.setAlpha(1f);
            binding.download.setText("");
            binding.downloadRing.showProgress(percent);
        });
    }

    private void finishDownload(String message, boolean success, MusicTrack downloadedTrack) {
        App.post(() -> {
            downloading = false;
            if (binding != null) {
                binding.download.setText("");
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
        int idle = style == STYLE_COVER ? Color.WHITE : Color.parseColor("#3A3D45");
        binding.timer.setText(active ? MusicSheets.timerLabel() : "");
        binding.timer.setTextColor(active ? Color.parseColor("#7C5CFF") : idle);
        binding.timer.setIconTint(android.content.res.ColorStateList.valueOf(
                active ? Color.parseColor("#7C5CFF") : idle));
    }

    private void loadLyrics(MusicTrack track) {
        scrolledLyricLine = -1;
        lyricUserScrolling = false;
        lyricFollowResumeAt = 0;
        lyricTrackId = track.id;
        lyricItems = null;
        binding.lyricLine.setText("");
        lyricAdapter.setItems(null);
        applyLyricsVisibility();
        // 无可播源条目不查歌词：id 是 apple:区:trackId，拿去查网易云等平台
        // 只会错配/白等；歌词区保持空（lyricTrackId 已更新，迟到回调自弃）。
        if (track.isAppleOnly()) return;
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
                    applyLyricsVisibility();
                    refreshProgress();
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (!track.id.equals(lyricTrackId)) return;
                    lyricAdapter.setItems(null);
                    applyLyricsVisibility();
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
        String[] items = {"歌词", "定时关闭", "跳过片头片尾", "歌词样式", "音质选择", "下载歌曲"};
        new MaterialAlertDialogBuilder(this)
                .setItems(items, (dialog, which) -> {
                    switch (which) {
                        case 0 -> toggleLyrics();
                        case 1 -> MusicSheets.showTimer(this, this::refreshTimerLabel);
                        case 2 -> MusicSheets.showSkip(this);
                        case 3 -> MusicSheets.showLyricStyle(this, () -> {
                            lyricAdapter.refreshStyle();
                            scrolledLyricLine = -1;
                            refreshProgress();
                        });
                        case 4 -> showQualityDialog();
                        case 5 -> downloadCurrent();
                    }
                })
                .show();
    }

    private void showQueue() {
        MusicSheets.showQueue(this);
    }
}
