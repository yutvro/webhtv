package com.fongmi.android.tv.ui.adapter;

import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.AdapterMusicChartBinding;
import com.fongmi.android.tv.music.bean.MusicChart;
import com.fongmi.android.tv.utils.ImgUtil;

import java.util.ArrayList;
import java.util.List;

public class MusicChartAdapter extends RecyclerView.Adapter<MusicChartAdapter.Holder> {

    public interface Listener {
        void onChartClick(MusicChart item);
    }

    private final Listener listener;
    private final List<MusicChart> items = new ArrayList<>();

    public MusicChartAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<MusicChart> list) {
        items.clear();
        if (list != null) items.addAll(list);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder(AdapterMusicChartBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        MusicChart item = items.get(position);
        holder.binding.rank.setText(String.valueOf(position + 1));
        holder.binding.title.setText(item.name);
        String subtitle = item.description;
        if (item.trackCount > 0) subtitle = (subtitle == null || subtitle.isEmpty() ? "" : subtitle + " · ") + holder.itemView.getContext().getString(R.string.music_track_count, item.trackCount);
        holder.binding.subtitle.setText(subtitle);
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        holder.itemView.setOnClickListener(view -> listener.onChartClick(item));
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicChartBinding binding;

        Holder(AdapterMusicChartBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
