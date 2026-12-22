package com.fongmi.android.tv.ui.adapter;

import android.graphics.Typeface;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.databinding.AdapterMusicTrackBinding;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.utils.ImgUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MusicTrackAdapter extends RecyclerView.Adapter<MusicTrackAdapter.Holder> {

    public interface Listener {
        void onTrackClick(List<MusicTrack> tracks, int position);
    }

    private final Listener listener;
    private final List<MusicTrack> items = new ArrayList<>();
    private boolean highlightCurrent;

    public MusicTrackAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setHighlightCurrent(boolean highlightCurrent) {
        this.highlightCurrent = highlightCurrent;
    }

    public void setItems(List<MusicTrack> list) {
        items.clear();
        if (list != null) items.addAll(list);
        notifyDataSetChanged();
    }

    public List<MusicTrack> getItems() {
        return new ArrayList<>(items);
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder(AdapterMusicTrackBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        MusicTrack item = items.get(position);
        boolean current = highlightCurrent && position == MusicPlayer.index() && MusicPlayer.current() != null
                && item.id != null && item.id.equals(MusicPlayer.current().id);
        holder.binding.title.setText((current ? "♪ " : "") + item.name);
        holder.binding.title.setTypeface(Typeface.DEFAULT, current ? Typeface.BOLD : Typeface.NORMAL);
        holder.binding.title.setTextColor(com.google.android.material.color.MaterialColors.getColor(
                holder.itemView, current
                        ? com.google.android.material.R.attr.colorPrimary
                        : com.google.android.material.R.attr.colorOnSurface, 0xFF888888));
        holder.binding.subtitle.setText(item.subtitle());
        String sources = sourceLabels(item);
        holder.binding.sourceBadge.setVisibility(sources.isEmpty() ? View.GONE : View.VISIBLE);
        holder.binding.sourceBadge.setText(sources);
        String quality = item.qualityLabel == null ? "" : item.qualityLabel;
        holder.binding.qualityBadge.setVisibility(quality.isEmpty() ? View.GONE : View.VISIBLE);
        holder.binding.qualityBadge.setText(quality);
        holder.binding.duration.setText(format(item.durationMs));
        holder.itemView.setAlpha(1f);
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        holder.itemView.setFocusable(true);
        holder.itemView.setOnClickListener(view -> {
            // 列表刷新后绑定时的 position 可能过期，点击时取当前 adapter 位置并判界。
            int currentPosition = holder.getBindingAdapterPosition();
            if (currentPosition == RecyclerView.NO_POSITION || currentPosition >= items.size()) return;
            listener.onTrackClick(getItems(), currentPosition);
        });
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    /** 来源徽标：统一搜索合并行显示全部候选来源（小酷·网易云），普通行显示自身来源。 */
    private static String sourceLabels(MusicTrack item) {
        java.util.List<String> labels = new ArrayList<>();
        for (MusicTrack candidate : item.candidates()) {
            String label = candidate.sourceLabel == null ? "" : candidate.sourceLabel;
            if (!label.isEmpty() && !labels.contains(label)) labels.add(label);
        }
        if (labels.isEmpty() && item.sourceLabel != null && !item.sourceLabel.isEmpty()) {
            labels.add(item.sourceLabel);
        }
        return String.join("·", labels);
    }

    public static String format(long durationMs) {
        long seconds = Math.max(0, durationMs / 1000);
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicTrackBinding binding;

        Holder(AdapterMusicTrackBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
