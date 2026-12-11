package com.fongmi.android.tv.ui.adapter;

import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.databinding.AdapterMusicAlbumBinding;
import com.fongmi.android.tv.music.bean.MusicAlbum;
import com.fongmi.android.tv.utils.ImgUtil;

import java.util.ArrayList;
import java.util.List;

public class MusicAlbumAdapter extends RecyclerView.Adapter<MusicAlbumAdapter.Holder> {

    public interface Listener {
        void onAlbumClick(MusicAlbum item);
    }

    private final Listener listener;
    private final List<MusicAlbum> items = new ArrayList<>();

    public MusicAlbumAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<MusicAlbum> list) {
        items.clear();
        if (list != null) items.addAll(list);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder(AdapterMusicAlbumBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        MusicAlbum item = items.get(position);
        holder.binding.title.setText(item.name);
        holder.binding.artist.setText(item.artist);
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        holder.itemView.setOnClickListener(view -> listener.onAlbumClick(item));
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicAlbumBinding binding;

        Holder(AdapterMusicAlbumBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
