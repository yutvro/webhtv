package com.fongmi.android.tv.ui.dialog;

import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Util;

/**
 * 深底白字弹窗：黑名单长按菜单 / 多选操作 / 黑名单管理专用。
 *
 * 此前这些弹窗走 MaterialAlertDialogBuilder + ThemeOverlay.WebHTV.LightDialog
 * 浅色覆盖，真机上容器底色仍是深色（Material3 对话框容器取 surface container
 * 系颜色，覆盖里写的 colorSurface 白色压不住），而字色被覆盖写成深色，
 * 深字压深底看不清。与其继续和主题解析较劲，这里直接自绘：深色圆角底、
 * 标题/选项/正文/按钮文字全部写死白色，不依赖任何主题属性，
 * 手机（浅色/深色模式）与电视上表现一致。结构仿 LightDialog。
 */
public final class DarkDialog {

    private static final int BG = Color.parseColor("#23232B");
    private static final int FOCUSED_BG = Color.parseColor("#3DFFFFFF");
    private static final int PRESSED_BG = Color.parseColor("#2EFFFFFF");

    private DarkDialog() {
    }

    /** 标题 + 选项列表（无按钮）。 */
    public static Dialog showItems(Context context, CharSequence title, CharSequence[] items, DialogInterface.OnClickListener itemListener) {
        return showItems(context, title, items, itemListener, null, null, null, null);
    }

    /** 标题 + 选项列表 + 可选的取消/确定按钮（文字为 null 则不显示）。 */
    public static Dialog showItems(Context context, CharSequence title, CharSequence[] items, DialogInterface.OnClickListener itemListener, CharSequence negative, DialogInterface.OnClickListener negativeListener, CharSequence positive, DialogInterface.OnClickListener positiveListener) {
        return show(context, title, null, items, itemListener, negative, negativeListener, positive, positiveListener);
    }

    /** 标题 + 正文 + 可选的取消/确定按钮。 */
    public static Dialog showMessage(Context context, CharSequence title, CharSequence message, CharSequence negative, DialogInterface.OnClickListener negativeListener, CharSequence positive, DialogInterface.OnClickListener positiveListener) {
        return show(context, title, message, null, null, negative, negativeListener, positive, positiveListener);
    }

    private static Dialog show(Context context, CharSequence title, CharSequence message, CharSequence[] items, DialogInterface.OnClickListener itemListener, CharSequence negative, DialogInterface.OnClickListener negativeListener, CharSequence positive, DialogInterface.OnClickListener positiveListener) {
        Dialog dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View[] firstFocus = new View[1];
        dialog.setContentView(root(context, dialog, title, message, items, itemListener, negative, negativeListener, positive, positiveListener, firstFocus));
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnShowListener(d -> {
            applyWindow(dialog, context);
            // 电视遥控：打开即把焦点落在第一项（无选项时落取消按钮），方向键可直接选。
            if (firstFocus[0] != null) firstFocus[0].post(() -> firstFocus[0].requestFocus());
        });
        dialog.show();
        return dialog;
    }

    private static View root(Context context, Dialog dialog, CharSequence title, CharSequence message, CharSequence[] items, DialogInterface.OnClickListener itemListener, CharSequence negative, DialogInterface.OnClickListener negativeListener, CharSequence positive, DialogInterface.OnClickListener positiveListener, View[] firstFocus) {
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BG);
        bg.setCornerRadius(ResUtil.dp2px(20));
        root.setBackground(bg);
        int horizontal = ResUtil.dp2px(24);
        root.setPadding(horizontal, ResUtil.dp2px(22), horizontal, ResUtil.dp2px(16));

        if (title != null) {
            TextView titleView = whiteText(context, title, Util.isLeanback() ? 20 : 18, true);
            root.addView(titleView, matchWrap());
        }

        if (message != null) {
            TextView messageView = whiteText(context, message, Util.isLeanback() ? 17 : 15, false);
            LinearLayout.LayoutParams params = matchWrap();
            params.topMargin = ResUtil.dp2px(title == null ? 0 : 14);
            root.addView(messageView, params);
        }

        if (items != null && items.length > 0) {
            LinearLayout list = new LinearLayout(context);
            list.setOrientation(LinearLayout.VERTICAL);
            for (int i = 0; i < items.length; i++) {
                final int index = i;
                TextView row = whiteText(context, items[i], Util.isLeanback() ? 18 : 16, false);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(ResUtil.dp2px(12), ResUtil.dp2px(13), ResUtil.dp2px(12), ResUtil.dp2px(13));
                row.setBackground(rowBackground());
                row.setFocusable(true);
                row.setFocusableInTouchMode(Util.isLeanback());
                row.setClickable(true);
                row.setOnClickListener(v -> {
                    dialog.dismiss();
                    if (itemListener != null) itemListener.onClick(dialog, index);
                });
                if (firstFocus[0] == null) firstFocus[0] = row;
                list.addView(row, matchWrap());
            }
            CappedScrollView scroll = new CappedScrollView(context);
            scroll.setMaxHeight(Math.round(ResUtil.getScreenHeight(context) * 0.55f));
            scroll.addView(list, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams params = matchWrap();
            params.topMargin = ResUtil.dp2px(title == null ? 0 : 10);
            root.addView(scroll, params);
        }

        if (negative != null || positive != null) {
            LinearLayout actions = new LinearLayout(context);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            if (negative != null) {
                TextView button = button(context, dialog, negative, negativeListener);
                if (firstFocus[0] == null) firstFocus[0] = button;
                actions.addView(button, wrapWrap());
            }
            if (positive != null) {
                TextView button = button(context, dialog, positive, positiveListener);
                if (firstFocus[0] == null) firstFocus[0] = button;
                LinearLayout.LayoutParams params = wrapWrap();
                params.leftMargin = ResUtil.dp2px(8);
                actions.addView(button, params);
            }
            LinearLayout.LayoutParams params = matchWrap();
            params.topMargin = ResUtil.dp2px(10);
            root.addView(actions, params);
        }
        return root;
    }

    private static TextView whiteText(Context context, CharSequence text, float sizeSp, boolean bold) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextColor(Color.WHITE);
        view.setTextSize(sizeSp);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    private static TextView button(Context context, Dialog dialog, CharSequence text, DialogInterface.OnClickListener listener) {
        TextView button = whiteText(context, text, Util.isLeanback() ? 17 : 15, false);
        button.setGravity(Gravity.CENTER);
        button.setPadding(ResUtil.dp2px(16), ResUtil.dp2px(10), ResUtil.dp2px(16), ResUtil.dp2px(10));
        button.setBackground(rowBackground());
        button.setFocusable(true);
        button.setFocusableInTouchMode(Util.isLeanback());
        button.setClickable(true);
        button.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) listener.onClick(dialog, DialogInterface.BUTTON_POSITIVE);
        });
        return button;
    }

    /** 选项/按钮背景：聚焦（遥控）与按下时浅白高亮，其余透明；字色始终白色。 */
    private static StateListDrawable rowBackground() {
        StateListDrawable selector = new StateListDrawable();
        selector.addState(new int[]{android.R.attr.state_focused}, rounded(FOCUSED_BG));
        selector.addState(new int[]{android.R.attr.state_pressed}, rounded(PRESSED_BG));
        selector.addState(new int[]{}, rounded(Color.TRANSPARENT));
        return selector;
    }

    private static GradientDrawable rounded(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(ResUtil.dp2px(10));
        return drawable;
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static LinearLayout.LayoutParams wrapWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static void applyWindow(Dialog dialog, Context context) {
        Window window = dialog.getWindow();
        if (window == null) return;
        WindowManager.LayoutParams params = window.getAttributes();
        boolean land = ResUtil.isLand(context);
        params.width = Math.min(Math.round(ResUtil.getScreenWidth(context) * (land ? 0.52f : 0.9f)), ResUtil.dp2px(560));
        params.height = WindowManager.LayoutParams.WRAP_CONTENT;
        params.dimAmount = 0.58f;
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.getDecorView().setPadding(0, 0, 0, 0);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setAttributes(params);
        window.setLayout(params.width, params.height);
    }

    /** 选项很多时（黑名单管理）限高滚动，避免弹窗撑出屏幕。 */
    private static final class CappedScrollView extends ScrollView {

        private int maxHeight;

        CappedScrollView(Context context) {
            super(context);
        }

        void setMaxHeight(int maxHeight) {
            this.maxHeight = maxHeight;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (maxHeight > 0) {
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int size = MeasureSpec.getSize(heightMeasureSpec);
                int capped = mode == MeasureSpec.UNSPECIFIED ? maxHeight : Math.min(size, maxHeight);
                heightMeasureSpec = MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }
}
