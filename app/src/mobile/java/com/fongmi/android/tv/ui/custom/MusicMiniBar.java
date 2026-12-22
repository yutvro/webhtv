package com.fongmi.android.tv.ui.custom;

import android.content.Context;
import android.content.Intent;
import android.view.View;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ViewMusicMiniBinding;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.activity.MusicPlayerActivity;
import com.fongmi.android.tv.utils.ImgUtil;

/**
 * 底部悬浮播放条（主题 colorPrimary 底 / colorOnPrimary 字），首页、搜索和歌单页共用。
 * 按钮序：关闭 X（暂停左侧）→ 暂停/播放 → 下一首；X 停播并收起（MusicPlayer.close）。
 */
public class MusicMiniBar implements MusicPlayer.Listener {

    private final ViewMusicMiniBinding binding;

    public MusicMiniBar(ViewMusicMiniBinding binding) {
        this.binding = binding;
        binding.getRoot().setOnClickListener(view -> openPlayer(view.getContext()));
        binding.close.setOnClickListener(view -> {
            MusicPlayer.close();
            binding.getRoot().setVisibility(View.GONE);
        });
        binding.play.setOnClickListener(view -> MusicPlayer.toggle());
        binding.next.setOnClickListener(view -> MusicPlayer.next());
        MusicPlayer.addListener(this);
        refresh();
    }

    public void release() {
        MusicPlayer.removeListener(this);
    }

    @Override
    public void onMusicStateChanged() {
        refresh();
    }

    private void refresh() {
        MusicTrack track = MusicPlayer.current();
        binding.getRoot().setVisibility(track == null ? View.GONE : View.VISIBLE);
        if (track == null) return;
        binding.title.setText(track.name);
        binding.artist.setText(track.subtitle()); // 加载时不显示「正在解析…」文字
        binding.play.setIconResource(MusicPlayer.isPlaying() ? R.drawable.ic_music_pause : R.drawable.ic_music_play);
        ImgUtil.load(track.name, track.cover, binding.cover);
    }

    private void openPlayer(Context context) {
        context.startActivity(new Intent(context, MusicPlayerActivity.class));
    }
}
