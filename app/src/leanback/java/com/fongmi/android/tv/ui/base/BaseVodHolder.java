package com.fongmi.android.tv.ui.base;

import android.view.View;
import android.widget.TextView;

import androidx.leanback.widget.Presenter;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.ui.dialog.BlacklistMultiSelect;

public abstract class BaseVodHolder extends Presenter.ViewHolder {

    public BaseVodHolder(View view) {
        super(view);
    }

    public abstract void initView(Vod item);

    public abstract void unbind();

    /** 多选勾选标记：选中紫底白勾，未选空心圆，非多选隐藏。 */
    public void setCheck(Vod item) {
        TextView check = view.findViewById(R.id.check);
        if (check == null) return;
        boolean multi = BlacklistMultiSelect.isActive();
        boolean checked = BlacklistMultiSelect.isChecked(item);
        check.setVisibility(multi ? View.VISIBLE : View.GONE);
        check.setText(checked ? "\u2713" : "");
        check.setBackgroundResource(checked ? R.drawable.shape_vod_check_on : R.drawable.shape_vod_check_off);
    }
}
