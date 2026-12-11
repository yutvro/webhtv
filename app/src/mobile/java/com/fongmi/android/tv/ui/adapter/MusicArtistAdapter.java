package com.fongmi.android.tv.ui.adapter;

import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.databinding.AdapterMusicArtistBinding;
import com.fongmi.android.tv.music.bean.MusicArtist;
import com.fongmi.android.tv.utils.ImgUtil;

import java.util.ArrayList;
import java.util.List;

public class MusicArtistAdapter extends RecyclerView.Adapter<MusicArtistAdapter.Holder> {

    public interface Listener {
        void onArtistClick(MusicArtist item);
    }

    private final Listener listener;
    private final List<MusicArtist> items = new ArrayList<>();

    public MusicArtistAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<MusicArtist> list) {
        items.clear();
        if (list != null) items.addAll(list);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder(AdapterMusicArtistBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        MusicArtist item = items.get(position);
        holder.binding.title.setText(item.name);
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        holder.itemView.setOnClickListener(view -> listener.onArtistClick(item));
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicArtistBinding binding;

        Holder(AdapterMusicArtistBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
