package com.fongmi.android.tv.ui.activity;

import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ActivityMusicSearchBinding;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.api.MusicPlatforms;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.Task;

import java.util.List;

public class MusicSearchActivity extends BaseActivity {

    private ActivityMusicSearchBinding binding;
    private MusicTrackAdapter adapter;
    private MusicMiniBar miniBar;

    @Override
    protected ViewBinding getBinding() {
        return binding = ActivityMusicSearchBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        adapter = new MusicTrackAdapter((tracks, position) -> MusicPlayer.play(tracks, position));
        binding.recycler.setLayoutManager(new LinearLayoutManager(this));
        binding.recycler.setAdapter(adapter);
        miniBar = new MusicMiniBar(binding.mini);
        binding.keyword.setHint("搜索" + MusicPlatforms.nameOf(MusicPlatforms.currentId()) + "歌曲");
        binding.keyword.requestFocus();
    }

    @Override
    protected void initEvent() {
        binding.search.setOnClickListener(view -> search());
        binding.keyword.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                search();
                return true;
            }
            return false;
        });
    }

    @Override
    protected void onDestroy() {
        if (miniBar != null) miniBar.release();
        super.onDestroy();
    }

    private void search() {
        String keyword = binding.keyword.getText().toString().trim();
        if (TextUtils.isEmpty(keyword)) return;
        hideKeyboard();
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        Task.execute(() -> {
            try {
                List<MusicTrack> result = MusicPlatforms.currentApi().search(keyword);
                App.post(() -> {
                    adapter.setItems(result);
                    setStatus(result.isEmpty() ? getString(R.string.music_empty) : "");
                });
            } catch (Exception e) {
                App.post(() -> setStatus("搜索失败：" + e.getMessage()));
            }
        });
    }

    private void hideKeyboard() {
        InputMethodManager manager = getSystemService(InputMethodManager.class);
        if (manager != null) manager.hideSoftInputFromWindow(binding.keyword.getWindowToken(), 0);
    }

    private void setStatus(String text) {
        binding.status.setText(text);
        binding.status.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
    }
}
