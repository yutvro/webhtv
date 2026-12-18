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

    public MusicPlaylistAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<MusicPlaylist> list) {
        items.clear();
        if (list != null) items.addAll(list);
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
