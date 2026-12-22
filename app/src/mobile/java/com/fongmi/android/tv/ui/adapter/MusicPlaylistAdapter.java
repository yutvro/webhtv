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
    /** 与 items 平行的来源徽标（小酷/易听/酷听/洛雪），无徽标时为空串。 */
    private final List<String> badges = new ArrayList<>();

    public MusicPlaylistAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<MusicPlaylist> list) {
        setItems(list, null);
    }

    public void setItems(List<MusicPlaylist> list, List<String> sourceBadges) {
        items.clear();
        badges.clear();
        if (list != null) {
            items.addAll(list);
            for (int i = 0; i < list.size(); i++) {
                badges.add(sourceBadges != null && i < sourceBadges.size() && sourceBadges.get(i) != null
                        ? sourceBadges.get(i) : "");
            }
        }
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
        // 来源徽标独立贴封面右下角小药丸；曲数仍在左上角，两者互不顶替。
        String badge = position < badges.size() ? badges.get(position) : "";
        holder.binding.sourceBadge.setVisibility(badge.isEmpty() ? View.GONE : View.VISIBLE);
        holder.binding.sourceBadge.setText(badge);
        holder.binding.count.setVisibility(item.trackCount > 0 ? View.VISIBLE : View.GONE);
        holder.binding.count.setText(holder.itemView.getContext().getString(R.string.music_track_count, item.trackCount));
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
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
