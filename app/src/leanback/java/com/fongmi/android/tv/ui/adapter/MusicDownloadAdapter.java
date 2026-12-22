package com.fongmi.android.tv.ui.adapter;

import android.graphics.drawable.GradientDrawable;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewConfiguration;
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

/** 已下载歌曲列表：歌名/歌手/大小，点播离线文件，长按进入多选批量删除。
 * TV：长按 OK 自己计时触发多选（不依赖 View 自带 longClick，遥控长按在部分电视上不触发），
 * 短按 OK 松开才点击，长按后吞掉松开的点击。 */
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
        // 勾选圈随主题：选中 primary 底 + onPrimary ✓，未选 surfaceContainerHigh 底 + outline 描边。
        if (checked) {
            circle.setColor(com.google.android.material.color.MaterialColors.getColor(
                    holder.itemView, com.google.android.material.R.attr.colorPrimary, 0xFF888888));
            holder.binding.check.setTextColor(com.google.android.material.color.MaterialColors.getColor(
                    holder.itemView, com.google.android.material.R.attr.colorOnPrimary, 0xFFFFFFFF));
        } else {
            circle.setColor(com.google.android.material.color.MaterialColors.getColor(
                    holder.itemView, com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFF888888));
            circle.setStroke((int) (2 * density), com.google.android.material.color.MaterialColors.getColor(
                    holder.itemView, com.google.android.material.R.attr.colorOutline, 0xFF888888));
        }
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
        holder.itemView.setFocusable(true);
        holder.itemView.setLongClickable(true);
        holder.itemView.setOnLongClickListener(view -> {
            enterSelecting(holder);
            return true;
        });
        // 长按 OK 计时：达到系统长按时长进多选并吞掉松开点击，短按松开才 performClick。
        if (holder.longRunnable != null) holder.itemView.removeCallbacks(holder.longRunnable);
        holder.keyDown = false;
        holder.longFired = false;
        holder.longRunnable = () -> {
            holder.longFired = true;
            enterSelecting(holder);
        };
        holder.itemView.setOnKeyListener((view, keyCode, event) -> {
            if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER && keyCode != KeyEvent.KEYCODE_ENTER
                    && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) return false;
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    holder.keyDown = true;
                    holder.longFired = false;
                    view.postDelayed(holder.longRunnable, ViewConfiguration.getLongPressTimeout());
                }
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                view.removeCallbacks(holder.longRunnable);
                if (holder.keyDown && !holder.longFired) view.performClick();
                holder.keyDown = false;
                return true;
            }
            return false;
        });
    }

    private void enterSelecting(Holder holder) {
        int current = holder.getBindingAdapterPosition();
        if (current == RecyclerView.NO_POSITION || current >= items.size()) return;
        if (!selecting) {
            selecting = true;
            selected.add(items.get(current).localPath);
            notifyDataSetChanged();
            listener.onSelectionChanged(selected.size());
        }
    }

    @Override
    public void onViewRecycled(@NonNull Holder holder) {
        if (holder.longRunnable != null) holder.itemView.removeCallbacks(holder.longRunnable);
        holder.keyDown = false;
        super.onViewRecycled(holder);
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicDownloadBinding binding;
        Runnable longRunnable;
        boolean keyDown;
        boolean longFired;

        Holder(AdapterMusicDownloadBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
