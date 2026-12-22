package com.fongmi.android.tv.ui.adapter;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.AdapterMusicPlaylistBinding;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.utils.ImgUtil;

import java.util.ArrayList;
import java.util.List;

public class MusicPlaylistAdapter extends RecyclerView.Adapter<MusicPlaylistAdapter.Holder> {

    public interface Listener {
        void onPlaylistClick(MusicPlaylist item);
    }

    private final Listener listener;
    private final List<MusicPlaylist> items = new ArrayList<>();
    /** 与 items 一一对应的来源徽标短名（小酷/易听/酷听…），混排展示用；可为空。 */
    private final List<String> sourceLabels = new ArrayList<>();

    public MusicPlaylistAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<MusicPlaylist> list) {
        setItems(list, null);
    }

    public void setItems(List<MusicPlaylist> list, List<String> labels) {
        items.clear();
        sourceLabels.clear();
        if (list != null) items.addAll(list);
        if (labels != null) sourceLabels.addAll(labels);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder(AdapterMusicPlaylistBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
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

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicPlaylistBinding binding;

        Holder(AdapterMusicPlaylistBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
