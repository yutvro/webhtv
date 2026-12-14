package com.fongmi.android.tv.ui.base;

import android.view.View;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import android.widget.TextView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Vod;

public abstract class BaseVodHolder extends RecyclerView.ViewHolder {

    public BaseVodHolder(@NonNull View itemView) {
        super(itemView);
    }

    public abstract void initView(Vod item);

    public abstract void unbind();

    public void setCheck(boolean multiMode, boolean checked) {
        TextView check = itemView.findViewById(R.id.check);
        if (check == null) return;
        check.setVisibility(multiMode ? View.VISIBLE : View.GONE);
        check.setText(checked ? "\u2713" : "");
        check.setBackgroundResource(checked ? R.drawable.shape_vod_check_on : R.drawable.shape_vod_check_off);
    }
}
