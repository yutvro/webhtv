package com.fongmi.android.tv.ui.adapter;

import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;

import com.fongmi.android.tv.bean.Style;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.databinding.AdapterVodListBinding;
import com.fongmi.android.tv.databinding.AdapterVodOvalBinding;
import com.fongmi.android.tv.databinding.AdapterVodRectBinding;
import com.fongmi.android.tv.ui.base.BaseVodHolder;
import com.fongmi.android.tv.ui.base.ViewType;
import com.fongmi.android.tv.ui.holder.VodListHolder;
import com.fongmi.android.tv.ui.holder.VodOvalHolder;
import com.fongmi.android.tv.ui.holder.VodRectHolder;

public class VodAdapter extends BaseDiffAdapter<Vod, BaseVodHolder> {

    private final OnClickListener listener;
    private final Style style;
    private final int[] size;

    public VodAdapter(OnClickListener listener, Style style, int[] size) {
        this.listener = listener;
        this.style = style;
        this.size = size;
    }

    public interface OnClickListener {

        void onItemClick(Vod item);

        boolean onLongClick(Vod item);
    }

    public Style getStyle() {
        return style;
    }

    private final java.util.Set<Vod> selected = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private boolean multiMode;

    public boolean isMultiMode() {
        return multiMode;
    }

    public void setMultiMode(boolean multiMode) {
        if (this.multiMode == multiMode) return;
        this.multiMode = multiMode;
        if (!multiMode) selected.clear();
        notifyDataSetChanged();
    }

    public boolean isSelected(Vod item) {
        return selected.contains(item);
    }

    public int getSelectedCount() {
        return selected.size();
    }

    public java.util.List<Vod> getSelected() {
        return new java.util.ArrayList<>(selected);
    }

    public boolean toggleSelected(Vod item) {
        boolean now = !selected.remove(item);
        if (now) selected.add(item);
        java.util.List<Vod> items = getItems();
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i) == item) {
                notifyItemChanged(i);
                break;
            }
        }
        return now;
    }

    @Override
    public int getItemViewType(int position) {
        return style.getViewType();
    }

    @Override
    public void onBindViewHolder(@NonNull BaseVodHolder holder, int position) {
        Vod item = getItem(position);
        holder.initView(item);
        boolean checked = selected.contains(item);
        holder.itemView.setSelected(checked);
        holder.itemView.setAlpha(1f);
        holder.setCheck(multiMode, checked);
    }

    @Override
    public void onViewRecycled(@NonNull BaseVodHolder holder) {
        holder.itemView.setAlpha(1f);
        holder.itemView.setSelected(false);
        holder.setCheck(false, false);
        holder.unbind();
    }

    @NonNull
    @Override
    public BaseVodHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return switch (viewType) {
            case ViewType.LIST -> new VodListHolder(AdapterVodListBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false), listener);
            case ViewType.OVAL -> new VodOvalHolder(AdapterVodOvalBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false), listener).size(size);
            default -> new VodRectHolder(AdapterVodRectBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false), listener).size(size);
        };
    }
}
