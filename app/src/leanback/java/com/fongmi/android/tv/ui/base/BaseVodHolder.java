package com.fongmi.android.tv.ui.base;

import android.view.View;
import android.widget.TextView;

import androidx.leanback.widget.Presenter;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.ui.dialog.BlacklistMultiSelect;
import com.fongmi.android.tv.ui.presenter.VodPresenter;

public abstract class BaseVodHolder extends Presenter.ViewHolder {

    public BaseVodHolder(View view) {
        super(view);
    }

    public abstract void initView(Vod item);

    public abstract void unbind();

    /**
     * 统一绑定点击/长按：短按 OK 点击（多选时勾选），长按 OK 弹菜单（多选时弹操作菜单）。
     * 走 {@link VodPress} 自己计时，不依赖 View 自带 longClick 在遥控上的触发。
     */
    public void bindPress(Vod item, VodPresenter.OnClickListener listener) {
        VodPress.bind(view, item, () -> {
            if (BlacklistMultiSelect.toggle(item)) setCheck(item);
            else listener.onItemClick(item);
        }, () -> BlacklistMultiSelect.showActions() || listener.onLongClick(item));
    }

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
