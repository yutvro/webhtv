package com.fongmi.android.tv.ui.activity;

import android.animation.ObjectAnimator;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.SeekBar;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ActivityMusicPlayerBinding;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.api.MusicApi;
import com.fongmi.android.tv.music.api.NeteaseApi;
import com.fongmi.android.tv.music.bean.MusicLyric;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.adapter.MusicLyricAdapter;
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;

/** 羊壳式全屏播放器：旋转唱片、同步歌词、播放模式与队列。 */
public class MusicPlayerActivity extends BaseActivity implements MusicPlayer.Listener {

    private final MusicApi api = new NeteaseApi();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private ActivityMusicPlayerBinding binding;
    private MusicLyricAdapter lyricAdapter;
    private ObjectAnimator rotation;
    private boolean lyricsVisible;
    private boolean seeking;
    private String loadedTrackId = "";
    private String lyricTrackId = "";

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshProgress();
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
        rotation = ObjectAnimator.ofFloat(binding.cover, View.ROTATION, 0f, 360f);
        rotation.setDuration(24000);
        rotation.setInterpolator(new LinearInterpolator());
        rotation.setRepeatCount(ObjectAnimator.INFINITE);
        MusicPlayer.addListener(this);
        refresh();
    }

    @Override
    protected void initEvent() {
        binding.stage.setOnClickListener(view -> toggleLyrics());
        binding.cover.setOnClickListener(view -> toggleLyrics());
        binding.lyrics.setOnClickListener(view -> toggleLyrics());
        binding.lyricEmpty.setOnClickListener(view -> toggleLyrics());
        binding.play.setOnClickListener(view -> MusicPlayer.toggle());
        binding.next.setOnClickListener(view -> MusicPlayer.next());
        binding.previous.setOnClickListener(view -> MusicPlayer.previous());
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

    private void refresh() {
        if (binding == null) return;
        MusicTrack track = MusicPlayer.current();
        if (track == null) {
            binding.title.setText("暂无播放歌曲");
            binding.artist.setText("");
            binding.play.setText("▶");
            return;
        }
        if (!track.id.equals(loadedTrackId)) {
            loadedTrackId = track.id;
            binding.cover.setRotation(0f);
            ImgUtil.load(track.name, track.cover, binding.cover);
            loadLyrics(track);
        }
        binding.title.setText(track.name);
        binding.artist.setText(track.subtitle());
        binding.play.setText(MusicPlayer.isPlaying() ? "⏸" : "▶");
        String error = MusicPlayer.error();
        String status = MusicPlayer.isLoading() ? "正在解析播放地址…" : error;
        binding.status.setText(status);
        binding.status.setVisibility(TextUtils.isEmpty(status) ? View.GONE : View.VISIBLE);
        refreshMode();
        refreshProgress();
        updateRotation();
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
        if (lyricsVisible && line >= 0) binding.lyrics.smoothScrollToPosition(line);
        updateRotation();
    }

    private void updateRotation() {
        if (rotation == null || lyricsVisible) {
            if (rotation != null && rotation.isRunning()) rotation.pause();
            return;
        }
        if (MusicPlayer.isPlaying()) {
            if (!rotation.isStarted()) rotation.start();
            else if (rotation.isPaused()) rotation.resume();
        } else if (rotation.isRunning()) {
            rotation.pause();
        }
    }

    private void toggleLyrics() {
        lyricsVisible = !lyricsVisible;
        binding.cover.setVisibility(lyricsVisible ? View.GONE : View.VISIBLE);
        boolean hasLyrics = lyricAdapter.getItemCount() > 0;
        binding.lyrics.setVisibility(lyricsVisible && hasLyrics ? View.VISIBLE : View.GONE);
        binding.lyricEmpty.setVisibility(lyricsVisible && !hasLyrics ? View.VISIBLE : View.GONE);
        updateRotation();
        refreshProgress();
    }

    private void loadLyrics(MusicTrack track) {
        lyricTrackId = track.id;
        lyricAdapter.setItems(null);
        if (lyricsVisible) toggleLyricsVisibilityOnly();
        Task.execute(() -> {
            try {
                List<MusicLyric> lyrics = api.lyrics(track.id);
                App.post(() -> {
                    if (!track.id.equals(lyricTrackId)) return;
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
        int text = switch (MusicPlayer.mode()) {
            case SEQUENCE -> R.string.music_mode_sequence;
            case SHUFFLE -> R.string.music_mode_shuffle;
            case REPEAT_ONE -> R.string.music_mode_repeat_one;
            case REPEAT_ALL -> R.string.music_mode_repeat_all;
        };
        binding.mode.setText(text);
    }

    private void showQueue() {
        RecyclerView recycler = new RecyclerView(this);
        recycler.setLayoutManager(new LinearLayoutManager(this));
        final androidx.appcompat.app.AlertDialog[] holder = new androidx.appcompat.app.AlertDialog[1];
        MusicTrackAdapter adapter = new MusicTrackAdapter((tracks, position) -> {
            MusicPlayer.playAt(position);
            if (holder[0] != null) holder[0].dismiss();
        });
        adapter.setHighlightCurrent(true);
        adapter.setItems(MusicPlayer.queue());
        recycler.setAdapter(adapter);
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this)
                .setTitle("播放队列")
                .setView(recycler)
                .setNegativeButton("关闭", null);
        androidx.appcompat.app.AlertDialog dialog = builder.create();
        holder[0] = dialog;
        recycler.post(() -> {
            int index = MusicPlayer.index();
            if (index >= 0) recycler.scrollToPosition(index);
        });
        dialog.show();
    }
}
