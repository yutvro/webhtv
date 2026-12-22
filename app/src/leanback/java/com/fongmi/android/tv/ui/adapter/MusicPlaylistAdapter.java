package com.fongmi.android.tv.ui.adapter;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.AdapterMusicHotHeaderBinding;
import com.fongmi.android.tv.databinding.AdapterMusicPlaylistBinding;
import com.fongmi.android.tv.databinding.AdapterMusicTrackBinding;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.utils.ImgUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * 首页复合列表：上半歌单网格白卡（span=1），下半「热歌榜 · 正在热播」标题 + 全宽歌曲行
 * （span=整行，由 MusicFragment 的 SpanSizeLookup 按 {@link #isFullSpan(int)} 决定）。
 * 分类页只喂歌单、热歌为空，退化为纯网格。热歌点播走 hotListener，队列为全部热歌。
 */
public class MusicPlaylistAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    public interface Listener {
        void onPlaylistClick(MusicPlaylist item);
    }

    public interface HotListener {
        void onHotTrackClick(List<MusicTrack> tracks, int position);
    }

    private static final int TYPE_PLAYLIST = 0;
    private static final int TYPE_HOT_HEADER = 1;
    private static final int TYPE_HOT_TRACK = 2;

    private final Listener listener;
    private HotListener hotListener;
    private final List<MusicPlaylist> items = new ArrayList<>();
    /** 与 items 一一对应的来源徽标短名（小酷/易听/酷听…），混排展示用；可为空。 */
    private final List<String> sourceLabels = new ArrayList<>();
    /** 热歌榜歌曲（已转可播放 MusicTrack，多源候选在 unifiedCandidates 上）。 */
    private final List<MusicTrack> hotTracks = new ArrayList<>();

    public MusicPlaylistAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setHotListener(HotListener hotListener) {
        this.hotListener = hotListener;
    }

    public void setItems(List<MusicPlaylist> list) {
        setItems(list, null, null);
    }

    public void setItems(List<MusicPlaylist> list, List<String> labels) {
        setItems(list, labels, null);
    }

    /** 首页用：歌单网格 + 热歌榜；hot 为空则不显示热歌区块。 */
    public void setItems(List<MusicPlaylist> list, List<String> labels, List<MusicTrack> hot) {
        items.clear();
        sourceLabels.clear();
        hotTracks.clear();
        if (list != null) items.addAll(list);
        if (labels != null) sourceLabels.addAll(labels);
        if (hot != null) hotTracks.addAll(hot);
        notifyDataSetChanged();
    }

    /** 歌单项数（热歌区块起始位置 = 此值，标题行占一位）。 */
    public int playlistCount() {
        return items.size();
    }

    public boolean hasHot() {
        return !hotTracks.isEmpty();
    }

    /** 该位置是否热歌行（标题行不算，标题不可聚焦）。 */
    public boolean isHotTrack(int position) {
        return hasHot() && position > items.size();
    }

    /** 热歌标题行或热歌行：整行 span。 */
    public boolean isFullSpan(int position) {
        return hasHot() && position >= items.size();
    }

    /** 第一首热歌的 adapter 位置（无热歌返回 NO_POSITION）。 */
    public int firstHotPosition() {
        return hasHot() ? items.size() + 1 : RecyclerView.NO_POSITION;
    }

    @Override
    public int getItemViewType(int position) {
        if (position < items.size()) return TYPE_PLAYLIST;
        return position == items.size() ? TYPE_HOT_HEADER : TYPE_HOT_TRACK;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater inflater = LayoutInflater.from(parent.getContext());
        if (viewType == TYPE_HOT_HEADER) {
            return new HeaderHolder(AdapterMusicHotHeaderBinding.inflate(inflater, parent, false));
        }
        if (viewType == TYPE_HOT_TRACK) {
            return new HotHolder(AdapterMusicTrackBinding.inflate(inflater, parent, false));
        }
        return new Holder(AdapterMusicPlaylistBinding.inflate(inflater, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        if (holder instanceof HeaderHolder) {
            holder.itemView.setFocusable(false);
            holder.itemView.setClickable(false);
            return;
        }
        if (holder instanceof HotHolder hotHolder) {
            bindHot(hotHolder, position - items.size() - 1);
            return;
        }
        bindPlaylist((Holder) holder, position);
    }

    private void bindPlaylist(Holder holder, int position) {
        MusicPlaylist item = items.get(position);
        holder.binding.title.setText(item.name);
        holder.binding.count.setVisibility(item.trackCount > 0 ? View.VISIBLE : View.GONE);
        holder.binding.count.setText(holder.itemView.getContext().getString(R.string.music_track_count, item.trackCount));
        String label = position < sourceLabels.size() ? sourceLabels.get(position) : "";
        holder.binding.sourceBadge.setVisibility(label == null || label.isEmpty() ? View.GONE : View.VISIBLE);
        holder.binding.sourceBadge.setText(label);
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        holder.itemView.setFocusable(true);
        holder.itemView.setOnClickListener(view -> listener.onPlaylistClick(item));
    }

    private void bindHot(HotHolder holder, int index) {
        MusicTrack item = hotTracks.get(index);
        holder.binding.title.setText(item.name);
        holder.binding.subtitle.setText(item.subtitle());
        String sources = sourceLabels(item);
        holder.binding.sourceBadge.setVisibility(sources.isEmpty() ? View.GONE : View.VISIBLE);
        holder.binding.sourceBadge.setText(sources);
        String quality = item.qualityLabel == null ? "" : item.qualityLabel;
        holder.binding.qualityBadge.setVisibility(quality.isEmpty() ? View.GONE : View.VISIBLE);
        holder.binding.qualityBadge.setText(quality);
        holder.binding.duration.setText(MusicTrackAdapter.format(item.durationMs));
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        holder.itemView.setFocusable(true);
        holder.itemView.setOnClickListener(view -> {
            // 列表刷新后绑定位置可能过期，点击时按当前 adapter 位置换算热歌下标并判界。
            int adapterPosition = holder.getBindingAdapterPosition();
            if (adapterPosition == RecyclerView.NO_POSITION) return;
            int hotIndex = adapterPosition - items.size() - 1;
            if (hotIndex < 0 || hotIndex >= hotTracks.size() || hotListener == null) return;
            hotListener.onHotTrackClick(new ArrayList<>(hotTracks), hotIndex);
        });
    }

    /** 来源徽标：合并行显示全部候选来源（网易云·小酷），普通行显示自身来源。 */
    private static String sourceLabels(MusicTrack item) {
        List<String> labels = new ArrayList<>();
        for (MusicTrack candidate : item.candidates()) {
            String label = candidate.sourceLabel == null ? "" : candidate.sourceLabel;
            if (!label.isEmpty() && !labels.contains(label)) labels.add(label);
        }
        if (labels.isEmpty() && item.sourceLabel != null && !item.sourceLabel.isEmpty()) {
            labels.add(item.sourceLabel);
        }
        return String.join("·", labels);
    }

    @Override
    public int getItemCount() {
        return items.size() + (hasHot() ? hotTracks.size() + 1 : 0);
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicPlaylistBinding binding;

        Holder(AdapterMusicPlaylistBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }

    static class HotHolder extends RecyclerView.ViewHolder {
        final AdapterMusicTrackBinding binding;

        HotHolder(AdapterMusicTrackBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }

    static class HeaderHolder extends RecyclerView.ViewHolder {
        HeaderHolder(AdapterMusicHotHeaderBinding binding) {
            super(binding.getRoot());
        }
    }
}
