package com.fongmi.android.tv.ui.adapter;

import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.databinding.AdapterMusicUnifiedTrackBinding;
import com.fongmi.android.tv.music.MusicUnified;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.utils.ImgUtil;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 统一搜索合并行：同歌多源合并为一行，徽标逐源标音质（如 易听 320K / 洛雪·网易云 自动）。
 * 点歌把整表转可播放队列（toPlayableTrack 带全部候选，MusicService 自动容灾）从点击首播。
 */
public class MusicUnifiedTrackAdapter extends RecyclerView.Adapter<MusicUnifiedTrackAdapter.Holder> {

    public interface Listener {
        void onTrackClick(List<MusicTrack> queue, int position);
    }

    private static final int MAX_BADGES = 4;

    private final Listener listener;
    private final List<MusicUnified.UnifiedTrack> items = new ArrayList<>();

    public MusicUnifiedTrackAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<MusicUnified.UnifiedTrack> list) {
        items.clear();
        if (list != null) items.addAll(list);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder(AdapterMusicUnifiedTrackBinding.inflate(
                LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        MusicUnified.UnifiedTrack item = items.get(position);
        holder.binding.title.setText(item.name);
        StringBuilder sub = new StringBuilder();
        if (!TextUtils.isEmpty(item.singer)) sub.append(item.singer);
        if (!TextUtils.isEmpty(item.album) && !item.album.equals(item.name)) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(item.album);
        }
        holder.binding.subtitle.setText(sub.toString());
        holder.binding.subtitle.setVisibility(sub.length() == 0 ? View.GONE : View.VISIBLE);
        holder.binding.duration.setText(item.durationMs > 0 ? MusicTrackAdapter.format(item.durationMs) : "");
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        bindBadges(holder, item);
        holder.itemView.setOnClickListener(view -> {
            List<MusicTrack> queue = new ArrayList<>();
            for (MusicUnified.UnifiedTrack track : items) queue.add(track.toPlayableTrack());
            listener.onTrackClick(queue, position);
        });
    }

    private void bindBadges(Holder holder, MusicUnified.UnifiedTrack item) {
        holder.binding.badges.removeAllViews();
        float density = holder.itemView.getResources().getDisplayMetrics().density;
        List<String> labels = badgeLabels(item);
        for (int i = 0; i < labels.size(); i++) {
            TextView badge = new TextView(holder.itemView.getContext());
            badge.setText(labels.get(i));
            badge.setTextColor(0xFFFFFFFF);
            badge.setTextSize(11);
            badge.setSingleLine(true);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF2D145E);
            bg.setCornerRadius(12 * density);
            badge.setBackground(bg);
            badge.setPadding((int) (9 * density), (int) (3 * density), (int) (9 * density), (int) (3 * density));
            ViewGroup.MarginLayoutParams params = new ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMarginStart((int) (6 * density));
            params.topMargin = (int) (4 * density);
            badge.setLayoutParams(params);
            holder.binding.badges.addView(badge);
        }
        holder.binding.badges.setVisibility(labels.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** 每源一个徽标（同源只留最高音质候选，候选已按音质降序），洛雪标平台名。 */
    static List<String> badgeLabels(MusicUnified.UnifiedTrack item) {
        List<String> labels = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (MusicUnified.Candidate candidate : item.candidates) {
            String label = candidate.sourceLabel == null ? "" : candidate.sourceLabel;
            if (label.isEmpty() || !seen.add(label)) continue;
            if (labels.size() >= MAX_BADGES) break;
            String quality = candidate.qualityLabel == null ? "" : candidate.qualityLabel;
            if ("lx".equals(candidate.kind)) {
                String suffix = quality.contains("未导入") ? "未导入" : "自动";
                labels.add("洛雪·" + label + " " + suffix);
            } else {
                labels.add(TextUtils.isEmpty(quality) ? label : label + " " + quality);
            }
        }
        int extra = seen.size() - labels.size();
        if (extra > 0) labels.add("+" + extra + " 源");
        return labels;
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicUnifiedTrackBinding binding;

        Holder(AdapterMusicUnifiedTrackBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
