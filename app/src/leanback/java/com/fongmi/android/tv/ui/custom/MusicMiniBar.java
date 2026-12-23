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

/** 底部播放条（半透明黑玻璃透壁纸，三键无圈白字形，X 粗细同暂停竖条）：整条进播放页，关闭 X 在暂停左侧（X → 暂停 → 下一首）。 */
public class MusicMiniBar implements MusicPlayer.Listener {

    private final ViewMusicMiniBinding binding;
    private Runnable onHiddenListener;

    public MusicMiniBar(ViewMusicMiniBinding binding) {
        this.binding = binding;
        binding.getRoot().setFocusable(true);
        binding.getRoot().setFocusableInTouchMode(true);
        binding.close.setFocusable(true);
        binding.play.setFocusable(true);
        binding.next.setFocusable(true);
        // 播放条内左右移焦链：整条（OK 进播放页）↔ 关闭 X ↔ 播放/暂停 ↔ 下一首，两端自锁不丢焦；
        // 上下由 MusicFragment 焦点图拦截（向上回原位置、向下自锁），这里先自锁防框架焦点乱跳。
        binding.getRoot().setNextFocusLeftId(binding.getRoot().getId());
        binding.getRoot().setNextFocusRightId(binding.close.getId());
        binding.close.setNextFocusLeftId(binding.getRoot().getId());
        binding.close.setNextFocusRightId(binding.play.getId());
        binding.play.setNextFocusLeftId(binding.close.getId());
        binding.play.setNextFocusRightId(binding.next.getId());
        binding.next.setNextFocusLeftId(binding.play.getId());
        binding.next.setNextFocusRightId(binding.next.getId());
        for (View view : new View[]{binding.getRoot(), binding.close, binding.play, binding.next}) {
            view.setNextFocusUpId(view.getId());
            view.setNextFocusDownId(view.getId());
        }
        binding.getRoot().setOnClickListener(view -> openPlayer(view.getContext()));
        binding.close.setOnClickListener(view -> {
            // 关闭播放：停播清队列收起播放条；焦点在条内时由 onHiddenListener 救回列表。
            MusicPlayer.close();
            binding.getRoot().post(this::refresh);
        });
        binding.play.setOnClickListener(view -> MusicPlayer.toggle());
        binding.next.setOnClickListener(view -> MusicPlayer.next());
        MusicPlayer.addListener(this);
        refresh();
    }

    /** 迷你条是否可见（有当前歌曲才显示，没歌时菜单键不直达）。 */
    public boolean isBarVisible() {
        return binding.getRoot().getVisibility() == View.VISIBLE;
    }

    public View rootView() {
        return binding.getRoot();
    }

    public View closeView() {
        return binding.close;
    }

    public View playView() {
        return binding.play;
    }

    public View nextView() {
        return binding.next;
    }

    /** 焦点是否在播放条内（整条/关闭/播放/下一首任一）。 */
    public boolean containsFocus(View focus) {
        return focus == binding.getRoot() || focus == binding.close
                || focus == binding.play || focus == binding.next;
    }

    /** 迷你条由可见变隐藏（停播）时回调，宿主借此把焦点救回列表。 */
    public void setOnHiddenListener(Runnable listener) {
        this.onHiddenListener = listener;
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
        boolean wasVisible = binding.getRoot().getVisibility() == View.VISIBLE;
        binding.getRoot().setVisibility(track == null ? View.GONE : View.VISIBLE);
        if (track == null) {
            if (wasVisible && onHiddenListener != null) onHiddenListener.run();
            return;
        }
        binding.title.setText(track.name);
        binding.artist.setText(track.subtitle()); // 加载时不显示「正在解析…」文字
        binding.play.setIconResource(MusicPlayer.isPlaying() ? R.drawable.ic_music_pause : R.drawable.ic_music_play);
        ImgUtil.load(track.name, track.cover, binding.cover);
        long duration = MusicPlayer.durationMs();
        binding.progress.setProgress(duration <= 0 ? 0 : (int) Math.min(1000, MusicPlayer.positionMs() * 1000 / duration));
    }

    private void openPlayer(Context context) {
        context.startActivity(new Intent(context, MusicPlayerActivity.class));
    }
}
