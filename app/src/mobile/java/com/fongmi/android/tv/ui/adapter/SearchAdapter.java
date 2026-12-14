package com.fongmi.android.tv.ui.adapter;

import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import android.view.View;
import android.widget.TextView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.databinding.AdapterSearchBinding;
import com.fongmi.android.tv.databinding.AdapterVodRectBinding;
import com.fongmi.android.tv.utils.ImgUtil;

public class SearchAdapter extends BaseDiffAdapter<Vod, RecyclerView.ViewHolder> {

    private static final int VIEW_TYPE_LIST = 0;
    private static final int VIEW_TYPE_GRID = 1;

    private final OnClickListener listener;
    private boolean grid;
    private int[] size = new int[]{0, 0};

    public SearchAdapter(OnClickListener listener) {
        this.listener = listener;
    }

    public interface OnClickListener {

        void onItemClick(Vod item);

        default boolean onLongClick(Vod item) {
            return false;
        }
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


    public void setGrid(boolean grid, int[] size) {
        this.grid = grid;
        this.size = size;
        notifyDataSetChanged();
    }

    @Override
    public int getItemViewType(int position) {
        return grid ? VIEW_TYPE_GRID : VIEW_TYPE_LIST;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return viewType == VIEW_TYPE_GRID ? new GridHolder(AdapterVodRectBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false)) : new ListHolder(AdapterSearchBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        Vod item = getItem(position);
        boolean checked = selected.contains(item);
        holder.itemView.setSelected(checked);
        holder.itemView.setAlpha(1f);
        TextView check = holder.itemView.findViewById(R.id.check);
        if (check != null) {
            check.setVisibility(multiMode ? View.VISIBLE : View.GONE);
            check.setText(checked ? "\u2713" : "");
            check.setBackgroundResource(checked ? R.drawable.shape_vod_check_on : R.drawable.shape_vod_check_off);
        }
        if (holder instanceof GridHolder gridHolder) {
            gridHolder.initView(item);
            return;
        }
        if (!(holder instanceof ListHolder listHolder)) return;
        listHolder.initView(item);
    }

    @Override
    public void onViewRecycled(@NonNull RecyclerView.ViewHolder holder) {
        holder.itemView.setAlpha(1f);
        holder.itemView.setSelected(false);
        if (holder instanceof GridHolder gridHolder) {
            Glide.with(gridHolder.binding.image).clear(gridHolder.binding.image);
            gridHolder.setMarquee(false);
        }
        if (holder instanceof ListHolder listHolder) {
            Glide.with(listHolder.binding.image).clear(listHolder.binding.image);
            listHolder.setMarquee(false);
        }
    }

    public class ListHolder extends RecyclerView.ViewHolder {

        private final AdapterSearchBinding binding;

        ListHolder(@NonNull AdapterSearchBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
            binding.getRoot().setFocusable(true);
            binding.name.setMarqueeRepeatLimit(-1);
            binding.getRoot().setOnFocusChangeListener((view, hasFocus) -> setMarquee(hasFocus));
        }

        private void initView(Vod item) {
            binding.name.setText(item.getName());
            setMarquee(binding.getRoot().hasFocus());
            binding.site.setText(item.getSiteName());
            binding.remark.setText(item.getRemarks());
            binding.site.setVisibility(item.getSiteVisible());
            binding.remark.setVisibility(item.getRemarkVisible());
            binding.getRoot().setOnClickListener(v -> listener.onItemClick(item));
            binding.getRoot().setOnLongClickListener(v -> listener.onLongClick(item));
            ImgUtil.load(item.getName(), item.getPic(), binding.image);
        }

        private void setMarquee(boolean focused) {
            binding.name.setSingleLine(focused);
            if (!focused) binding.name.setMaxLines(3);
            binding.name.setHorizontallyScrolling(focused);
            binding.name.setEllipsize(focused ? TextUtils.TruncateAt.MARQUEE : TextUtils.TruncateAt.END);
            binding.name.setSelected(focused);
        }
    }

    public class GridHolder extends RecyclerView.ViewHolder {

        private final AdapterVodRectBinding binding;

        GridHolder(@NonNull AdapterVodRectBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
            binding.getRoot().setFocusable(true);
            binding.name.setSingleLine(true);
            binding.name.setHorizontallyScrolling(true);
            binding.name.setMarqueeRepeatLimit(-1);
            binding.getRoot().setOnFocusChangeListener((view, hasFocus) -> setMarquee(hasFocus));
            applySize();
        }

        private void initView(Vod item) {
            applySize();
            binding.name.setText(item.getName());
            setMarquee(binding.getRoot().hasFocus());
            binding.site.setText(item.getSiteName());
            binding.remark.setText(item.getRemarks());
            binding.year.setVisibility(android.view.View.GONE);
            binding.site.setVisibility(item.getSiteVisible());
            binding.name.setVisibility(item.getNameVisible());
            binding.remark.setVisibility(item.getRemarkVisible());
            binding.getRoot().setOnClickListener(v -> listener.onItemClick(item));
            binding.getRoot().setOnLongClickListener(v -> listener.onLongClick(item));
            ImgUtil.load(item.getName(), item.getPic(), binding.image);
        }

        private void applySize() {
            ViewGroup.LayoutParams imageParams = binding.image.getLayoutParams();
            imageParams.height = size[1];
            binding.image.setLayoutParams(imageParams);
            ViewGroup.LayoutParams rootParams = binding.getRoot().getLayoutParams();
            rootParams.width = size[0];
            if (rootParams instanceof ViewGroup.MarginLayoutParams params) {
                int margin = size.length > 2 ? size[2] : 0;
                params.setMargins(margin, margin, margin, margin);
            }
            binding.getRoot().setLayoutParams(rootParams);
        }

        private void setMarquee(boolean focused) {
            binding.name.setEllipsize(focused ? TextUtils.TruncateAt.MARQUEE : TextUtils.TruncateAt.END);
            binding.name.setSelected(focused);
        }
    }
}
