package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.leanback.widget.ArrayObjectAdapter;
import androidx.leanback.widget.ListRow;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.setting.Blacklist;
import com.fongmi.android.tv.utils.KeyUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Leanback 黑名单遥控多选：长按影片选「多选」进入，焦点项按 OK 勾选/取消，
 * 菜单键或长按弹「加入黑名单 / 全选 / 取消多选」，返回键退出。
 * 同一时刻只有一个页面处于多选，静态 active 供 VodHolder 绑定勾选标记。
 */
public class BlacklistMultiSelect {

    private static BlacklistMultiSelect active;

    private final Activity activity;
    private final Supplier<ArrayObjectAdapter> adapterSupplier;
    private final Runnable afterPurge;
    // 搜索页是 RecyclerView + List<Vod>，不用 ArrayObjectAdapter，走这三个回调。
    private final Supplier<List<Vod>> itemsSupplier;
    private final Runnable refreshAction;
    private final Runnable purgeAction;
    // Vod.equals 只比 id，跨站同 id 会串，用身份集合按对象勾选。
    private final Set<Vod> selected = Collections.newSetFromMap(new IdentityHashMap<>());
    private TextView banner;

    public BlacklistMultiSelect(Activity activity, Supplier<ArrayObjectAdapter> adapterSupplier, Runnable afterPurge) {
        this.activity = activity;
        this.adapterSupplier = adapterSupplier;
        this.afterPurge = afterPurge;
        this.itemsSupplier = null;
        this.refreshAction = null;
        this.purgeAction = null;
    }

    /** 搜索页版：itemsSupplier 给全选用的全部影片，refreshAction 刷勾选标记，purgeAction 拉黑后移除已屏蔽项。 */
    public BlacklistMultiSelect(Activity activity, Supplier<List<Vod>> itemsSupplier, Runnable refreshAction, Runnable purgeAction, Runnable afterPurge) {
        this.activity = activity;
        this.adapterSupplier = null;
        this.afterPurge = afterPurge;
        this.itemsSupplier = itemsSupplier;
        this.refreshAction = refreshAction;
        this.purgeAction = purgeAction;
    }

    public static boolean isActive() {
        return active != null;
    }

    public static boolean isChecked(Vod item) {
        return active != null && active.selected.contains(item);
    }

    /** 多选中的 OK 点击由 Holder 调用，返回 true 表示已消费（不进详情）。 */
    public static boolean toggle(Vod item) {
        if (active == null || item == null) return false;
        if (!item.isAction() && !item.isFolder()) {
            if (!active.selected.remove(item)) active.selected.add(item);
            active.updateBanner();
        }
        return true;
    }

    /** 多选中的长按由 Holder 调用，弹操作菜单。 */
    public static boolean showActions() {
        if (active == null) return false;
        active.showActionDialog();
        return true;
    }

    /** 菜单键/返回键拦截，各宿主 Activity 在 dispatchKeyEvent 开头调用。 */
    public static boolean handleKey(KeyEvent event) {
        if (active == null) return false;
        if (KeyUtil.isMenuKey(event)) {
            active.showActionDialog();
            return true;
        }
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (KeyUtil.isActionUp(event)) active.exit();
            return true;
        }
        return false;
    }

    public void start(Vod preselect) {
        if (active != null && active != this) active.exit();
        active = this;
        selected.clear();
        if (preselect != null && !preselect.isAction() && !preselect.isFolder()) selected.add(preselect);
        showBanner();
        refresh();
        Notify.show("多选模式：OK 勾选，菜单键或长按操作，返回退出");
    }

    public void exit() {
        if (active == this) active = null;
        selected.clear();
        hideBanner();
        refresh();
    }

    public static void destroyActive() {
        if (active != null) active.destroy();
    }

    /** 页面销毁时调用，只清状态不刷新已销毁的列表。 */
    public void destroy() {
        if (active == this) active = null;
        selected.clear();
        hideBanner();
    }

    private void showActionDialog() {
        String[] options = new String[]{"加入黑名单（已选 " + selected.size() + " 部）", "全选", "取消多选"};
        new MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_WebHTV_LightDialog)
                .setTitle("多选操作")
                .setItems(options, (dialog, which) -> {
                    if (which == 0) confirmBlock();
                    else if (which == 1) selectAll();
                    else exit();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void confirmBlock() {
        if (selected.isEmpty()) {
            Notify.show("还没有勾选影片");
            return;
        }
        List<Vod> items = new ArrayList<>(selected);
        int added = Blacklist.addAll(items);
        exit();
        if (purgeAction != null) purgeAction.run();
        else BlacklistDialog.purgeBlocked(adapterSupplier.get());
        if (afterPurge != null) afterPurge.run();
        Notify.show("已加入黑名单 " + added + " 部");
    }

    private void selectAll() {
        if (itemsSupplier != null) {
            List<Vod> items = itemsSupplier.get();
            if (items != null) for (Vod vod : items) if (!vod.isAction() && !vod.isFolder()) selected.add(vod);
        } else {
            collectAll(adapterSupplier.get(), selected);
        }
        updateBanner();
        refresh();
    }

    private void collectAll(ArrayObjectAdapter adapter, Set<Vod> out) {
        if (adapter == null) return;
        for (int i = 0; i < adapter.size(); i++) {
            Object object = adapter.get(i);
            if (object instanceof Vod) {
                Vod vod = (Vod) object;
                if (!vod.isAction() && !vod.isFolder()) out.add(vod);
            } else if (object instanceof ListRow && ((ListRow) object).getAdapter() instanceof ArrayObjectAdapter) {
                collectAll((ArrayObjectAdapter) ((ListRow) object).getAdapter(), out);
            }
        }
    }

    private void refresh() {
        if (refreshAction != null) refreshAction.run();
        else refresh(adapterSupplier.get());
    }

    private void refresh(ArrayObjectAdapter adapter) {
        if (adapter == null || adapter.size() == 0) return;
        adapter.notifyArrayItemRangeChanged(0, adapter.size());
        for (int i = 0; i < adapter.size(); i++) {
            Object object = adapter.get(i);
            if (object instanceof ListRow && ((ListRow) object).getAdapter() instanceof ArrayObjectAdapter) {
                refresh((ArrayObjectAdapter) ((ListRow) object).getAdapter());
            }
        }
    }

    private void showBanner() {
        if (banner != null) {
            updateBanner();
            return;
        }
        banner = new TextView(activity);
        banner.setTextColor(Color.WHITE);
        banner.setTextSize(16);
        banner.setGravity(Gravity.CENTER);
        banner.setFocusable(false);
        banner.setPadding(ResUtil.dp2px(20), ResUtil.dp2px(8), ResUtil.dp2px(20), ResUtil.dp2px(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE64A3A8A);
        bg.setCornerRadius(ResUtil.dp2px(20));
        banner.setBackground(bg);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.topMargin = ResUtil.dp2px(16);
        ((ViewGroup) activity.getWindow().getDecorView()).addView(banner, params);
        updateBanner();
    }

    private void updateBanner() {
        if (banner != null) banner.setText("多选模式：已选 " + selected.size() + " 部 · OK 勾选 · 菜单键/长按操作 · 返回退出");
    }

    private void hideBanner() {
        if (banner == null) return;
        ((ViewGroup) activity.getWindow().getDecorView()).removeView(banner);
        banner = null;
    }
}
