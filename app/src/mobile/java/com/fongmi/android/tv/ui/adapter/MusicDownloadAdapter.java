package com.fongmi.android.tv.ui.adapter;

import android.graphics.drawable.GradientDrawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.databinding.AdapterMusicDownloadBinding;
import com.fongmi.android.tv.music.MusicDownloads;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.utils.ImgUtil;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 已下载歌曲列表：歌名/歌手/大小，点播离线文件，长按进入多选批量删除。 */
public class MusicDownloadAdapter extends RecyclerView.Adapter<MusicDownloadAdapter.Holder> {

    public interface Listener {
        void onTrackClick(List<MusicTrack> tracks, int position);

        void onSelectionChanged(int selectedCount);
    }

    private final Listener listener;
    private final List<MusicTrack> items = new ArrayList<>();
    private final Set<String> selected = new HashSet<>();
    private boolean selecting;

    public MusicDownloadAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<MusicTrack> list) {
        items.clear();
        if (list != null) items.addAll(list);
        selected.retainAll(paths());
        notifyDataSetChanged();
    }

    public List<MusicTrack> getItems() {
        return new ArrayList<>(items);
    }

    public boolean isSelecting() {
        return selecting;
    }

    public void setSelecting(boolean selecting) {
        this.selecting = selecting;
        if (!selecting) selected.clear();
        notifyDataSetChanged();
        listener.onSelectionChanged(selected.size());
    }

    public void selectAll() {
        selected.clear();
        selected.addAll(paths());
        notifyDataSetChanged();
        listener.onSelectionChanged(selected.size());
    }

    public List<MusicTrack> selectedTracks() {
        List<MusicTrack> result = new ArrayList<>();
        for (MusicTrack item : items) if (selected.contains(item.localPath)) result.add(item);
        return result;
    }


    /** 取主程序主题色（Material3 DynamicColors DayNight），不写死颜色。 */
    private static int themeColor(android.content.Context context, int attr) {
        android.content.res.TypedArray array = context.getTheme()
                .obtainStyledAttributes(new int[]{attr});
        int color = array.getColor(0, android.graphics.Color.BLACK);
        array.recycle();
        return color;
    }

    private Set<String> paths() {
        Set<String> result = new HashSet<>();
        for (MusicTrack item : items) if (item.localPath != null) result.add(item.localPath);
        return result;
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder(AdapterMusicDownloadBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        MusicTrack item = items.get(position);
        holder.binding.title.setText(item.name);
        holder.binding.subtitle.setText(item.subtitle());
        holder.binding.size.setText(MusicDownloads.formatSize(MusicDownloads.sizeOf(item)));
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        boolean checked = selected.contains(item.localPath);
        holder.binding.check.setVisibility(selecting ? View.VISIBLE : View.GONE);
        holder.binding.check.setText(checked ? "✓" : "");
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        float density = holder.itemView.getResources().getDisplayMetrics().density;
        if (checked) circle.setColor(themeColor(holder.itemView.getContext(),
                com.google.android.material.R.attr.colorPrimary));
        else circle.setStroke((int) (2 * density), themeColor(holder.itemView.getContext(),
                com.google.android.material.R.attr.colorOutlineVariant));
        holder.binding.check.setBackground(circle);
        holder.itemView.setOnClickListener(view -> {
            // 用点击时的实时位置，列表刷新/删除后不定位到错的那首。
            int current = holder.getBindingAdapterPosition();
            if (current == RecyclerView.NO_POSITION || current >= items.size()) return;
            MusicTrack clicked = items.get(current);
            if (selecting) {
                if (selected.contains(clicked.localPath)) selected.remove(clicked.localPath);
                else selected.add(clicked.localPath);
                notifyItemChanged(current);
                listener.onSelectionChanged(selected.size());
            } else {
                listener.onTrackClick(getItems(), current);
            }
        });
        holder.itemView.setOnLongClickListener(view -> {
            int current = holder.getBindingAdapterPosition();
            if (current == RecyclerView.NO_POSITION || current >= items.size()) return true;
            if (!selecting) {
                selecting = true;
                selected.add(items.get(current).localPath);
                notifyDataSetChanged();
                listener.onSelectionChanged(selected.size());
            }
            return true;
        });
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicDownloadBinding binding;

        Holder(AdapterMusicDownloadBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
