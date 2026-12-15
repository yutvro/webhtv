package com.fongmi.android.tv.ui.adapter;

import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestBuilder;
import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.databinding.AdapterSearchBinding;
import com.fongmi.android.tv.setting.Blacklist;
import com.fongmi.android.tv.ui.base.VodPress;
import com.fongmi.android.tv.ui.dialog.BlacklistMultiSelect;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.ResUtil;

import java.util.ArrayList;
import java.util.List;

public class SearchAdapter extends RecyclerView.Adapter<SearchAdapter.ViewHolder> {

    private final OnClickListener listener;
    private final List<Vod> items;
    private final List<Vod> source;
    private final int height;
    private final int width;

    public SearchAdapter(OnClickListener listener, int width, int height) {
        this.listener = listener;
        this.items = new ArrayList<>();
        this.source = new ArrayList<>();
        this.width = width;
        this.height = height;
    }

    public interface OnClickListener {

        void onItemClick(Vod item);

        boolean onLongClick(Vod item);

        boolean onItemKey(int position, int keyCode, KeyEvent event);
    }

    public void addAll(List<Vod> items) {
        int start = this.items.size();
        this.items.addAll(items);
        notifyItemRangeInserted(start, items.size());
    }

    public void setItems(List<Vod> items, Runnable runnable) {
        this.items.clear();
        this.items.addAll(items);
        notifyDataSetChanged();
        if (runnable != null) runnable.run();
    }

    public void replaceFirst(List<Vod> items) {
        this.items.clear();
        this.items.addAll(items);
        notifyDataSetChanged();
    }

    public void setSource(List<Vod> items, int visibleCount) {
        source.clear();
        source.addAll(items);
        replaceFirst(new ArrayList<>(source.subList(0, Math.min(source.size(), visibleCount))));
    }

    public boolean ensureLoaded(int position, int preloadCount) {
        if (source.isEmpty()) return false;
        int target = Math.min(source.size(), Math.max(items.size(), position + preloadCount));
        if (target <= items.size()) return false;
        int start = items.size();
        items.addAll(source.subList(start, target));
        notifyItemRangeInserted(start, target - start);
        return true;
    }

    public void appendSource(List<Vod> items, int minVisibleCount) {
        source.addAll(items);
        int target = Math.min(source.size(), Math.max(this.items.size(), minVisibleCount));
        if (target <= this.items.size()) return;
        int start = this.items.size();
        this.items.addAll(source.subList(start, target));
        notifyItemRangeInserted(start, target - start);
    }

    /** 全部搜索结果（全选用，含还没懒加载显示出来的）。 */
    public List<Vod> getAllItems() {
        return new ArrayList<>(source);
    }

    /** 拉黑后移除已屏蔽影片，显示列表与源列表一起清，切换站点不会再冒出来。 */
    public void removeBlocked() {
        items.removeIf(Blacklist::isBlocked);
        source.removeIf(Blacklist::isBlocked);
        notifyDataSetChanged();
    }

    public void clear() {
        this.items.clear();
        this.source.clear();
        notifyDataSetChanged();
    }

    public RequestBuilder<?> getPreloadRequest(int position) {
        if (position < 0 || position >= items.size()) return null;
        Vod item = items.get(position);
        return Glide.with(App.get()).load(ImgUtil.getUrl(item.getPic())).override(width, height).centerCrop();
    }

    public void preload(int start, int count) {
        int end = Math.min(items.size(), start + count);
        for (int i = Math.max(0, start); i < end; i++) {
            RequestBuilder<?> request = getPreloadRequest(i);
            if (request != null) request.preload(width, height);
        }
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        ViewHolder holder = new ViewHolder(AdapterSearchBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
        holder.binding.getRoot().getLayoutParams().width = width;
        holder.binding.getRoot().getLayoutParams().height = height + ResUtil.dp2px(34);
        holder.binding.image.getLayoutParams().height = height;
        return holder;
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        Vod item = items.get(position);
        holder.bindName(item.getName());
        holder.binding.site.setText(item.getSiteName());
        holder.binding.remark.setText(item.getRemarks());
        holder.binding.site.setVisibility(item.getSiteVisible());
        holder.binding.remark.setVisibility(item.getRemarkVisible());
        holder.setCheck(item);
        VodPress.bind(holder.binding.getRoot(), item, () -> {
            if (BlacklistMultiSelect.toggle(item)) holder.setCheck(item);
            else listener.onItemClick(item);
        }, () -> BlacklistMultiSelect.showActions() || listener.onLongClick(item),
                (v, keyCode, event) -> listener.onItemKey(holder.getBindingAdapterPosition(), keyCode, event));
        ImgUtil.load(item.getName(), item.getPic(), holder.binding.image, width, height);
    }

    @Override
    public void onViewRecycled(@NonNull ViewHolder holder) {
        Glide.with(holder.binding.image).clear(holder.binding.image);
        holder.setMarquee(false);
        VodPress.clear(holder.binding.getRoot());
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {

        private final AdapterSearchBinding binding;

        ViewHolder(@NonNull AdapterSearchBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
            binding.name.setSingleLine(true);
            binding.name.setHorizontallyScrolling(true);
            binding.name.setMarqueeRepeatLimit(-1);
            binding.getRoot().setOnFocusChangeListener((view, hasFocus) -> setMarquee(hasFocus));
        }

        /** 多选勾选标记：选中紫底白勾，未选空心圆，非多选隐藏（与 VodHolder 一致）。 */
        void setCheck(Vod item) {
            boolean multi = BlacklistMultiSelect.isActive();
            boolean checked = BlacklistMultiSelect.isChecked(item);
            binding.check.setVisibility(multi ? View.VISIBLE : View.GONE);
            binding.check.setText(checked ? "\u2713" : "");
            binding.check.setBackgroundResource(checked ? R.drawable.shape_vod_check_on : R.drawable.shape_vod_check_off);
        }

        private void bindName(String name) {
            binding.name.setText(name);
            setMarquee(binding.getRoot().hasFocus());
        }

        private void setMarquee(boolean focused) {
            binding.name.setEllipsize(focused ? TextUtils.TruncateAt.MARQUEE : TextUtils.TruncateAt.END);
            binding.name.setSelected(focused);
        }
    }
}
