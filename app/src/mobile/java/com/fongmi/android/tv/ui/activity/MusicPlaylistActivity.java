package com.fongmi.android.tv.ui.activity;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ActivityMusicPlaylistBinding;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicSourceManager;
import com.fongmi.android.tv.music.api.MusicPlatforms;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Task;

import java.util.ArrayList;
import java.util.List;

public class MusicPlaylistActivity extends BaseActivity {

    public static final String TYPE_PLAYLIST = "playlist";
    public static final String TYPE_ARTIST = "artist";
    public static final String TYPE_ALBUM = "album";

    private static final String EXTRA_PLATFORM = "platform";
    private static final String EXTRA_TYPE = "type";
    private static final String EXTRA_ID = "id";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_COVER = "cover";
    private static final String EXTRA_SUBTITLE = "subtitle";

    private ActivityMusicPlaylistBinding binding;
    private MusicTrackAdapter adapter;
    private MusicMiniBar miniBar;
    private List<MusicTrack> tracks = new ArrayList<>();

    public static void start(Context context, String platform, String id, String title, String cover, String subtitle) {
        start(context, platform, TYPE_PLAYLIST, id, title, cover, subtitle);
    }

    public static void start(Context context, String platform, String type, String id, String title, String cover, String subtitle) {
        Intent intent = new Intent(context, MusicPlaylistActivity.class);
        intent.putExtra(EXTRA_PLATFORM, platform);
        intent.putExtra(EXTRA_TYPE, type);
        intent.putExtra(EXTRA_ID, id);
        intent.putExtra(EXTRA_TITLE, title);
        intent.putExtra(EXTRA_COVER, cover);
        intent.putExtra(EXTRA_SUBTITLE, subtitle);
        context.startActivity(intent);
    }

    @Override
    protected ViewBinding getBinding() {
        return binding = ActivityMusicPlaylistBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        String cover = getIntent().getStringExtra(EXTRA_COVER);
        String subtitle = getIntent().getStringExtra(EXTRA_SUBTITLE);
        binding.title.setText(title);
        binding.subtitle.setText(subtitle);
        ImgUtil.load(title, cover, binding.cover);
        adapter = new MusicTrackAdapter((list, position) -> MusicPlayer.play(list, position));
        binding.recycler.setLayoutManager(new LinearLayoutManager(this));
        binding.recycler.setAdapter(adapter);
        miniBar = new MusicMiniBar(binding.mini);
        load();
    }

    @Override
    protected void initEvent() {
        binding.playAll.setOnClickListener(view -> {
            if (!tracks.isEmpty()) MusicPlayer.play(tracks, 0);
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 洛雪源在别处被全部停用后回来：旧歌单歌曲下屏，不再展示。
        if (binding != null && adapter != null && !MusicSourceManager.hasEnabledSources()) {
            showDisabled();
        }
    }

    private void showDisabled() {
        tracks = new ArrayList<>();
        if (adapter != null) adapter.setItems(new ArrayList<>());
        setStatus("洛雪音源未启用，请在全部源中启用后重试");
    }

    @Override
    protected void onDestroy() {
        if (miniBar != null) miniBar.release();
        super.onDestroy();
    }

    private void load() {
        if (!MusicSourceManager.hasEnabledSources()) {
            showDisabled();
            return;
        }
        String platform = getIntent().getStringExtra(EXTRA_PLATFORM);
        String type = getIntent().getStringExtra(EXTRA_TYPE);
        String id = getIntent().getStringExtra(EXTRA_ID);
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        Task.execute(() -> {
            try {
                com.fongmi.android.tv.music.api.MusicApi api = MusicPlatforms.api(platform);
                List<MusicTrack> result;
                if (TYPE_ARTIST.equals(type)) result = api.artistTracks(id);
                else if (TYPE_ALBUM.equals(type)) result = api.albumTracks(id);
                else result = api.playlistTracks(id);
                App.post(() -> {
                    // 拉取期间洛雪被全部停用：结果不回填上屏。
                    if (!MusicSourceManager.hasEnabledSources()) {
                        showDisabled();
                        return;
                    }
                    tracks = result;
                    adapter.setItems(result);
                    binding.subtitle.setText(getString(R.string.music_track_count, result.size()));
                    setStatus(result.isEmpty() ? getString(R.string.music_empty) : "");
                });
            } catch (Exception e) {
                App.post(() -> setStatus("歌曲加载失败：" + e.getMessage()));
            }
        });
    }

    private void setStatus(String text) {
        binding.status.setText(text);
        binding.status.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
    }
}
