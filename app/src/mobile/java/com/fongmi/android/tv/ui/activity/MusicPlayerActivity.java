package com.fongmi.android.tv.ui.activity;

import android.animation.ObjectAnimator;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ActivityMusicPlayerBinding;
import com.fongmi.android.tv.music.LxHost;
import com.fongmi.android.tv.music.MusicDownloads;
import com.fongmi.android.tv.music.MusicFavorites;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicT4;
import com.fongmi.android.tv.music.api.MusicPlatforms;
import com.fongmi.android.tv.music.bean.MusicLyric;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.adapter.MusicLyricAdapter;
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.engine.GlideException;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.target.Target;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** 羊壳式全屏播放器：黑胶唱机（两种样式）、同步歌词、收藏、音质、倍速、下载、定时关闭、播放模式与队列。 */
public class MusicPlayerActivity extends BaseActivity implements MusicPlayer.Listener {

    // v2：默认黑胶浅粉（羊壳默认），旧键存的全屏封面不再沿用；之后记住用户选择。
    private static final String KEY_STYLE = "music_player_style_v2";
    private static final int STYLE_VINYL = 0;
    private static final int STYLE_TURNTABLE = 1;
    private static final int STYLE_COVER = 2;
    private static final float[] SPEEDS = {0.75f, 1f, 1.25f, 1.5f, 2f};
    private static final String[] QUALITY_VALUES = {"auto", "128k", "320k", "flac", "flac24bit"};
    private static final String[] QUALITY_LABELS = {"自动", "128k", "320k", "无损FLAC", "FLAC 24bit"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ActivityMusicPlayerBinding binding;
    private MusicLyricAdapter lyricAdapter;
    private ObjectAnimator rotation;
    private boolean lyricsVisible;
    private boolean seeking;
    private Boolean tonearmDown;
    private boolean downloading;
    private int style;
    private String loadedTrackId = "";
    private String skipHandledTrackId = "";
    private String outroHandledTrackId = "";
    private String retriedTrackId = "";
    private String failHandledTrackId = "";
    private int consecutiveFailures;
    private boolean failStopToastShown;
    private String lyricTrackId = "";
    private List<MusicLyric> lyricItems;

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
        lyricAdapter = new MusicLyricAdapter();
        binding.lyrics.setLayoutManager(new LinearLayoutManager(this));
        binding.lyrics.setAdapter(lyricAdapter);
        lyricAdapter.refreshStyle();
        MusicSheets.applyEffects();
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
        refreshSpeed();
        refreshQuality();
        MusicPlayer.addListener(this);
        refresh();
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
        binding.lyricsBtn.setOnClickListener(view -> toggleLyrics());
        binding.quality.setOnClickListener(view -> showQualityDialog());
        binding.speed.setOnClickListener(view -> cycleSpeed());
        binding.download.setOnClickListener(view -> downloadCurrent());
        binding.timer.setOnClickListener(view -> MusicSheets.showTimer(this, this::refreshTimerLabel));
        binding.effects.setOnClickListener(view -> MusicSheets.showEffects(this));
        binding.skip.setOnClickListener(view -> MusicSheets.showSkip(this));
        binding.lyricStyle.setOnClickListener(view -> MusicSheets.showLyricStyle(this, () -> {
            lyricAdapter.refreshStyle();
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
        binding.coverBg.setVisibility(cover ? View.VISIBLE : View.GONE);
        binding.coverFull.setVisibility(cover ? View.VISIBLE : View.GONE);
        binding.coverBg.setAlpha(0.55f);
        binding.coverFade.setVisibility(cover ? View.VISIBLE : View.GONE);
        binding.turntable.setVisibility(cover || lyricsVisible ? View.GONE : View.VISIBLE);
        binding.disc.setVisibility(View.VISIBLE);
        binding.coverPlaceholder.setVisibility(cover || lyricsVisible ? View.GONE : binding.coverPlaceholder.getVisibility());
        if (!cover) binding.turntable.bringToFront();
        binding.turntableBase.setVisibility(turntable ? View.VISIBLE : View.GONE);
        binding.lamp.setVisibility(turntable ? View.VISIBLE : View.GONE);
        binding.tonearm.setVisibility(cover ? View.GONE : View.VISIBLE);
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
        binding.effects.setColorFilter(iconTint);
        binding.skip.setColorFilter(iconTint);
        binding.lyricStyle.setColorFilter(iconTint);
        // 全屏封面：底部毛玻璃层 + ♡/··· 圆形按钮，功能行收进 ··· 菜单，音质居中紫字。
        binding.coverActions.setVisibility(cover ? View.VISIBLE : View.GONE);
        binding.functionRow.setVisibility(cover ? View.GONE : View.VISIBLE);
        binding.download.setVisibility(cover ? View.GONE : View.VISIBLE);
        binding.bottomPanel.setBackgroundResource(cover ? R.drawable.shape_music_glass : 0);
        int panelPad = cover ? (int) (14 * getResources().getDisplayMetrics().density) : 0;
        binding.bottomPanel.setPadding(panelPad, panelPad / 3, panelPad, panelPad / 3);
        binding.seek.setProgressDrawable(getDrawable(cover
                ? R.drawable.shape_music_seek_progress_cover : R.drawable.shape_music_seek_progress));
        binding.seek.setThumb(getDrawable(cover
                ? R.drawable.shape_music_seek_thumb_cover : R.drawable.shape_music_seek_thumb));
        int grayIcon = Color.parseColor("#6B7280");
        binding.effects.setColorFilter(cover ? Color.WHITE : grayIcon);
        binding.skip.setColorFilter(cover ? Color.WHITE : grayIcon);
        binding.lyricsBtn.setColorFilter(cover ? Color.WHITE : grayIcon);
        binding.lyricStyle.setColorFilter(cover ? Color.WHITE : grayIcon);
        // 音质药丸：封面样式透明底紫字居中，其余白底灰字描边。
        binding.quality.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                cover ? Color.TRANSPARENT : Color.WHITE));
        binding.quality.setTextColor(cover ? Color.parseColor("#B79CFF") : Color.parseColor("#6A6480"));
        binding.quality.setStrokeColor(android.content.res.ColorStateList.valueOf(
                cover ? Color.TRANSPARENT : Color.parseColor("#D5D0E4")));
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
        int discDp = style == STYLE_TURNTABLE ? 268 : 320;
        int discPx = (int) (discDp * density * k);
        setSizePx(binding.disc, discPx);
        int coverPx = (int) (discPx * 0.58f);
        setSizePx(binding.cover, coverPx);
        setSizePx(binding.coverPlaceholder, coverPx);
        // 唱针子件按 k 等比：支点距右/上 30dp、臂长 150dp、针头 24x36dp。
        setBox(binding.tonearmBar, 6, 150, 30, 27, k);
        setBox(binding.tonearmHead, 24, 36, 162, 18, k);
        setBox(binding.tonearmPivot, 44, 44, 8, 8, k);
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
        Glide.with(this).load(ImgUtil.getUrl(url)).fitCenter().into(binding.coverFull);
        binding.coverFull.setVisibility(View.VISIBLE);
    }

    private void showCoverPlaceholder(MusicTrack track, boolean show) {
        if (binding == null) return;
        String name = track == null || track.name == null ? "" : track.name.trim();
        binding.coverPlaceholder.setText(name.isEmpty() ? "♪" : name.substring(0, 1));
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
            binding.artist.setText("");
            binding.play.setImageResource(R.drawable.ic_music_play);
            binding.playLoading.setVisibility(View.GONE);
            binding.favorite.setImageResource(R.drawable.ic_music_favorite);
            binding.favoriteCover.setImageResource(R.drawable.ic_music_favorite);
            updateTonearm(false);
            return;
        }
        if (!track.id.equals(loadedTrackId)) {
            loadedTrackId = track.id;
            if (rotation != null) rotation.cancel();
            binding.disc.setRotation(0f);
            loadCoverWithFallback(track);
            loadLyrics(track);
        }
        // 歌名/歌手拆分：T4 标题常是「歌名 - 歌手」，拆开两行显示，不再一行截断。
        String songName = track.name == null ? "" : track.name.trim();
        String singer = track.singer == null ? "" : track.singer.trim();
        // singer 是来源名（如 易听|音乐）时不算歌手，标题「歌手 - 歌名」照样拆。
        boolean singerIsSource = singer.contains("|");
        int split = songName.indexOf(" - ");
        if (split > 0 && split + 3 < songName.length()) {
            String head = songName.substring(0, split).trim();
            String tail = songName.substring(split + 3).trim();
            if (singer.isEmpty() || singerIsSource || head.equals(singer)) {
                // T4 集名多为「歌手 - 歌名」。
                singer = head;
                songName = tail;
            } else if (tail.equals(singer)) {
                songName = head;
            }
        }
        binding.title.setText(songName);
        String album = track.album == null ? "" : track.album.trim();
        // 专辑与歌名/原标题重复时不显示，副标题只留歌手，避免两遍歌名。
        if (album.equals(songName) || album.contains(songName) || songName.contains(album)
                || album.equals(track.name == null ? "" : track.name.trim())) album = "";
        binding.artist.setText(album.isEmpty() || album.equals(singer) ? singer
                : singer.isEmpty() ? album : singer + " · " + album);
        if (MusicPlayer.isPlaying()) resetFailureState();
        boolean loading = MusicPlayer.isLoading();
        binding.playLoading.setVisibility(loading ? View.VISIBLE : View.GONE);
        binding.play.setImageResource(MusicPlayer.isPlaying() ? R.drawable.ic_music_pause : R.drawable.ic_music_play);
        binding.play.setImageAlpha(loading ? 0 : 255);
        binding.play.setEnabled(true);
        int favoriteIcon = MusicFavorites.isFavorite(track) ? R.drawable.ic_music_favorite_filled : R.drawable.ic_music_favorite;
        binding.favorite.setImageResource(favoriteIcon);
        binding.favoriteCover.setImageResource(favoriteIcon);
        if (MusicFavorites.isFavorite(track)) binding.favoriteCover.clearColorFilter();
        else binding.favoriteCover.setColorFilter(Color.WHITE);
        String error = MusicPlayer.error();
        maybeRetry(track, error, loading);
        String status = loading ? "正在解析播放地址…" : error;
        binding.status.setText(status);
        binding.status.setVisibility(TextUtils.isEmpty(status) ? View.INVISIBLE : View.VISIBLE);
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
            binding.position.setText(MusicTrackAdapter.format(position));
        }
        binding.duration.setText(MusicTrackAdapter.format(duration));
        int line = lyricAdapter.updatePosition(position);
        updateLyricLine(position);
        if (lyricsVisible && line >= 0) binding.lyrics.smoothScrollToPosition(line);
        handleSkipIntroOutro(position, duration);
        updateRotation();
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

    /** 唱臂绕轴座旋转：播放时落到唱片上，暂停时抬起停靠右侧。 */
    private void updateTonearm(boolean playing) {
        if (binding == null || (tonearmDown != null && tonearmDown == playing)) return;
        tonearmDown = playing;
        View arm = binding.tonearm;
        arm.post(() -> {
            float density = getResources().getDisplayMetrics().density;
            // 支点在右上角（距右/上各 30dp），针头中心距支点 150dp，舞台 340dp、唱片中心 (170,170)。
            // 黑胶：唱片 320dp（半径160）、封面半径93，播放 +14° 针头距中心约104dp 落在胶纹内，
            //       暂停 -10° 距中心约166dp 停靠唱片外。
            // 唱机：唱片 268dp（半径134）、封面半径78，播放 +16° 针头距中心约99dp 落在胶纹中段，
            //       暂停 -4° 距中心约151dp 停靠唱片外但仍在方形机台内，不悬出机台右侧。
            float k = arm.getWidth() / (340f * density);
            arm.setPivotX(arm.getWidth() - 30 * density * k);
            arm.setPivotY(30 * density * k);
            float angle = style == STYLE_TURNTABLE
                    ? (playing ? 16f : -4f)
                    : (playing ? 14f : -10f);
            arm.animate().rotation(angle).setDuration(650).start();
        });
    }

    private void toggleLyrics() {
        lyricsVisible = !lyricsVisible;
        binding.turntable.setVisibility(lyricsVisible || style == STYLE_COVER ? View.GONE : View.VISIBLE);
        if (lyricsVisible) binding.coverPlaceholder.setVisibility(View.GONE);
        boolean hasLyrics = lyricAdapter.getItemCount() > 0;
        binding.lyrics.setVisibility(lyricsVisible && hasLyrics ? View.VISIBLE : View.GONE);
        binding.lyricEmpty.setVisibility(lyricsVisible && !hasLyrics ? View.VISIBLE : View.GONE);
        updateRotation();
        refreshProgress();
    }

    private void toggleFavorite() {
        MusicTrack track = MusicPlayer.current();
        if (track == null) return;
        boolean favorite = MusicFavorites.toggle(track);
        int icon = favorite ? R.drawable.ic_music_favorite_filled : R.drawable.ic_music_favorite;
        binding.favorite.setImageResource(icon);
        binding.favoriteCover.setImageResource(icon);
        if (favorite) binding.favoriteCover.clearColorFilter();
        else binding.favoriteCover.setColorFilter(Color.WHITE);
        Notify.show(favorite ? "已收藏" : "已取消收藏");
    }

    private void cycleSpeed() {
        float current = MusicPlayer.speed();
        float next = SPEEDS[0];
        for (int i = 0; i < SPEEDS.length; i++) {
            if (Math.abs(SPEEDS[i] - current) < 0.01f) {
                next = SPEEDS[(i + 1) % SPEEDS.length];
                break;
            }
        }
        MusicPlayer.setSpeed(next);
        refreshSpeed();
    }

    private void refreshSpeed() {
        float speed = MusicPlayer.speed();
        String text = speed == Math.round(speed)
                ? String.format(Locale.US, "%dx", Math.round(speed))
                : String.format(Locale.US, "%sx", trimZero(speed));
        binding.speed.setText(text);
        binding.speed.setTextColor(Color.parseColor("#3A3D45"));
        binding.speed.setIconTint(android.content.res.ColorStateList.valueOf(Color.parseColor("#3A3D45")));
    }

    private String trimZero(float value) {
        String text = String.format(Locale.US, "%.2f", value);
        while (text.endsWith("0")) text = text.substring(0, text.length() - 1);
        if (text.endsWith(".")) text = text.substring(0, text.length() - 1);
        return text;
    }

    private void refreshQuality() {
        String value = LxHost.qualityPreference();
        String label = "自动";
        for (int i = 0; i < QUALITY_VALUES.length; i++) {
            if (QUALITY_VALUES[i].equals(value)) label = i == 0 ? "自动" : QUALITY_VALUES[i].equals("flac") ? "无损FLAC" : QUALITY_VALUES[i].equals("flac24bit") ? "24bit" : QUALITY_VALUES[i];
        }
        binding.quality.setText(label);
    }

    private void showQualityDialog() {
        MusicTrack track = MusicPlayer.current();
        if (track != null && track.isT4()) {
            Notify.show("T4 站点歌曲不支持音质选择");
            return;
        }
        String current = LxHost.qualityPreference();
        int checked = 0;
        for (int i = 0; i < QUALITY_VALUES.length; i++) if (QUALITY_VALUES[i].equals(current)) checked = i;
        new MaterialAlertDialogBuilder(this)
                .setTitle("音质选择")
                .setSingleChoiceItems(QUALITY_LABELS, checked, (dialog, which) -> {
                    dialog.dismiss();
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
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 下载当前歌曲到 /TV/music/，地址用洛雪音源按当前音质偏好解析。 */
    private void downloadCurrent() {
        MusicTrack track = MusicPlayer.current();
        if (track == null || downloading) return;
        downloading = true;
        setDownloadLabel("解析中");
        Task.execute(() -> {
            File part = null;
            try {
                MusicT4.Resolved resolved = track.isT4()
                        ? MusicT4.resolve(track)
                        : new MusicT4.Resolved(LxHost.resolve(track), null);
                String url = resolved.url;
                File dir = new File(Path.tv(), "music");
                if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("无法创建下载目录");
                String base = fileBaseName(track);
                String ext = extensionFromUrl(url);
                if (ext != null) {
                    File existing = new File(dir, base + "." + ext);
                    if (existing.exists() && existing.length() > 0) {
                        MusicDownloads.record(track, existing);
                        finishDownload("已下载：" + existing.getAbsolutePath());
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
                        MusicDownloads.record(track, target);
                        finishDownload("已下载：" + target.getAbsolutePath());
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
                                    setDownloadLabel(percent + "%");
                                }
                            }
                        }
                    }
                    if (done <= 0) throw new IllegalStateException("下载失败：文件为空");
                    if (target.exists()) target.delete();
                    if (!part.renameTo(target)) throw new IllegalStateException("下载失败：无法保存文件");
                    part = null;
                    MusicDownloads.record(track, target);
                    finishDownload("下载完成：" + target.getAbsolutePath());
                }
            } catch (Exception e) {
                if (part != null && part.exists()) part.delete();
                String message = e.getMessage();
                finishDownload(TextUtils.isEmpty(message) ? "下载失败" : message.startsWith("下载失败") ? message : "下载失败：" + message);
            }
        });
    }

    private void setDownloadLabel(String text) {
        App.post(() -> {
            if (binding == null) return;
            binding.download.setEnabled(false);
            binding.download.setText(text);
        });
    }

    private void finishDownload(String message) {
        App.post(() -> {
            downloading = false;
            if (binding != null) {
                binding.download.setEnabled(true);
                binding.download.setText("");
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
        binding.timer.setText(active ? MusicSheets.timerLabel() : "");
        binding.timer.setTextColor(active ? Color.parseColor("#7C5CFF") : Color.parseColor("#3A3D45"));
        binding.timer.setIconTint(android.content.res.ColorStateList.valueOf(
                active ? Color.parseColor("#7C5CFF") : Color.parseColor("#3A3D45")));
    }

    private void loadLyrics(MusicTrack track) {
        lyricTrackId = track.id;
        lyricItems = null;
        binding.lyricLine.setText("");
        lyricAdapter.setItems(null);
        if (lyricsVisible) toggleLyricsVisibilityOnly();
        // T4 站点歌曲没有歌词接口，直接显示暂无歌词，不报错。
        if (track.isT4()) return;
        Task.execute(() -> {
            try {
                List<MusicLyric> lyrics = MusicPlatforms.api(track.source).lyrics(track.id);
                App.post(() -> {
                    if (!track.id.equals(lyricTrackId)) return;
                    lyricItems = lyrics;
                    lyricAdapter.setItems(lyrics);
                    if (lyricsVisible) toggleLyricsVisibilityOnly();
                    refreshProgress();
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (!track.id.equals(lyricTrackId)) return;
                    lyricAdapter.setItems(null);
                    if (lyricsVisible) toggleLyricsVisibilityOnly();
                });
            }
        });
    }

    private void toggleLyricsVisibilityOnly() {
        boolean hasLyrics = lyricAdapter.getItemCount() > 0;
        binding.lyrics.setVisibility(hasLyrics ? View.VISIBLE : View.GONE);
        binding.lyricEmpty.setVisibility(hasLyrics ? View.GONE : View.VISIBLE);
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
        String[] items = {"音效", "倍速", "定时关闭", "跳过片头片尾", "歌词样式", "音质选择", "下载歌曲"};
        new MaterialAlertDialogBuilder(this)
                .setItems(items, (dialog, which) -> {
                    switch (which) {
                        case 0 -> MusicSheets.showEffects(this);
                        case 1 -> cycleSpeed();
                        case 2 -> MusicSheets.showTimer(this, this::refreshTimerLabel);
                        case 3 -> MusicSheets.showSkip(this);
                        case 4 -> MusicSheets.showLyricStyle(this, () -> {
                            lyricAdapter.refreshStyle();
                            refreshProgress();
                        });
                        case 5 -> showQualityDialog();
                        case 6 -> downloadCurrent();
                    }
                })
                .show();
    }

    private void showQueue() {
        MusicSheets.showQueue(this);
    }
}
