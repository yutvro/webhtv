package com.fongmi.android.tv.ui.adapter;

import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Class;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.databinding.AdapterTypeBinding;
import com.fongmi.android.tv.utils.ResUtil;

import java.util.ArrayList;
import java.util.List;

public class TypeAdapter extends RecyclerView.Adapter<TypeAdapter.ViewHolder> {

    private final OnClickListener listener;
    private final List<Class> mItems;
    private boolean mFilterExpanded = true;

    public TypeAdapter(OnClickListener listener) {
        this.listener = listener;
        this.mItems = new ArrayList<>();
    }

    public interface OnClickListener {

        void onItemClick(int position, Class item);
    }

    private Class home() {
        Class type = new Class();
        type.setTypeName(ResUtil.getString(R.string.vod_home));
        type.setTypeId("home");
        return type;
    }

    public void clear() {
        mItems.clear();
        notifyDataSetChanged();
    }

    public void addAll(Result result) {
        mItems.addAll(result.getTypes());
        if (!result.getList().isEmpty()) mItems.add(0, home());
        if (!mItems.isEmpty()) mItems.get(0).setSelected(true);
        notifyDataSetChanged();
    }

    public void setSelected(int position) {
        if (position < 0 || position >= mItems.size()) return;
        for (Class item : mItems) item.setSelected(false);
        mItems.get(position).setSelected(true);
        notifyItemRangeChanged(0, mItems.size());
    }

    /** 筛选面板展开状态，只影响选中分类漏斗图标的明暗。 */
    public void setFilterExpanded(boolean expanded) {
        if (mFilterExpanded == expanded) return;
        mFilterExpanded = expanded;
        for (int i = 0; i < mItems.size(); i++) {
            if (mItems.get(i).isSelected()) notifyItemChanged(i);
        }
    }

    public Class get(int position) {
        return mItems.get(position);
    }

    public List<Class> getItems() {
        return mItems;
    }

    @Override
    public int getItemCount() {
        return mItems.size();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(AdapterTypeBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        Class item = mItems.get(position);
        holder.binding.text.setText(item.getTypeName());
        holder.binding.text.setSelected(item.isSelected());
        boolean hasFilter = !item.getFilters().isEmpty();
        holder.binding.text.setCompoundDrawables(null, null, hasFilter ? filterIcon(holder, item) : null, null);
        holder.binding.text.setCompoundDrawablePadding(hasFilter ? ResUtil.dp2px(2) : 0);
        holder.binding.text.setOnClickListener(v -> listener.onItemClick(position, item));
    }

    /** 小漏斗：选中且展开白色不透明，选中收起半透明，未选中更淡。 */
    private Drawable filterIcon(ViewHolder holder, Class item) {
        Drawable icon = AppCompatResources.getDrawable(holder.itemView.getContext(), R.drawable.ic_fab_filter);
        if (icon == null) return null;
        icon = icon.mutate();
        int size = ResUtil.dp2px(16);
        icon.setBounds(0, 0, size, size);
        icon.setTint(Color.WHITE);
        icon.setAlpha(item.isSelected() ? (mFilterExpanded ? 255 : 160) : 110);
        return icon;
    }

    public class ViewHolder extends RecyclerView.ViewHolder {

        private final AdapterTypeBinding binding;

        ViewHolder(@NonNull AdapterTypeBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
