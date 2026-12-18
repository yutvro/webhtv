package com.fongmi.android.tv.ui.adapter;

import android.graphics.Typeface;
import android.view.LayoutInflater;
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
        boolean current = highlightCurrent && position == MusicPlayer.index() && MusicPlayer.current() != null && item.id.equals(MusicPlayer.current().id);
        holder.binding.title.setText((current ? "♪ " : "") + item.name);
        holder.binding.title.setTypeface(Typeface.DEFAULT, current ? Typeface.BOLD : Typeface.NORMAL);
        holder.binding.title.setTextColor(current ? 0xFF0A5CBD : 0xFF23202B);
        holder.binding.subtitle.setText(item.subtitle());
        holder.binding.duration.setText(format(item.durationMs));
        holder.itemView.setAlpha(1f);
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        holder.itemView.setFocusable(true);
        holder.itemView.setOnClickListener(view -> listener.onTrackClick(getItems(), position));
    }

    @Override
    public int getItemCount() {
        return items.size();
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
