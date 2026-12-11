package com.fongmi.android.tv.ui.adapter;

import android.graphics.Typeface;
import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.databinding.AdapterMusicLyricBinding;
import com.fongmi.android.tv.music.bean.MusicLyric;

import java.util.ArrayList;
import java.util.List;

public class MusicLyricAdapter extends RecyclerView.Adapter<MusicLyricAdapter.Holder> {

    private final List<MusicLyric> items = new ArrayList<>();
    private int current = -1;

    public void setItems(List<MusicLyric> list) {
        items.clear();
        if (list != null) items.addAll(list);
        current = -1;
        notifyDataSetChanged();
    }

    public int updatePosition(long positionMs) {
        int next = -1;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).timeMs <= positionMs) next = i;
            else break;
        }
        if (next != current) {
            int old = current;
            current = next;
            if (old >= 0) notifyItemChanged(old);
            if (current >= 0) notifyItemChanged(current);
        }
        return current;
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder(AdapterMusicLyricBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        MusicLyric item = items.get(position);
        boolean active = position == current;
        holder.binding.text.setText(item.text);
        holder.binding.text.setTextSize(active ? 20 : 16);
        holder.binding.text.setTypeface(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL);
        holder.binding.text.setAlpha(active ? 1f : 0.55f);
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicLyricBinding binding;

        Holder(AdapterMusicLyricBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
