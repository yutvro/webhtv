package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.text.TextUtils;

import androidx.leanback.widget.ArrayObjectAdapter;
import androidx.leanback.widget.ListRow;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.setting.Blacklist;
import com.fongmi.android.tv.ui.activity.CollectActivity;
import com.fongmi.android.tv.utils.Notify;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Leanback 黑名单 UI：影片长按菜单（加入黑名单 / 多选 / 搜索同名）与设置里的黑名单管理。
 * 核心存储在 {@link Blacklist}，这里只负责弹窗与列表刷新。
 */
public class BlacklistDialog {

    /**
     * 长按影片弹菜单。onBlocked 在加入黑名单后回调，调用方据此刷新/移除列表项。
     */
    public static void showMenu(Activity activity, Vod item, Runnable onBlocked) {
        showMenu(activity, item, onBlocked, null);
    }

    public static void showMenu(Activity activity, Vod item, Runnable onBlocked, Runnable onMultiSelect) {
        if (activity == null || item == null) return;
        // 永远三项：多选入口不能因为调用方没传回调就消失（真机出现过只有两项）。
        String[] options = new String[]{"加入黑名单", "多选", "搜索同名"};
        new MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_WebHTV_LightDialog)
                .setTitle(item.getName())
                .setItems(options, (dialog, which) -> {
                    if (which == 0) {
                        boolean added = Blacklist.add(item);
                        Notify.show((added ? "已加入黑名单：" : "已在黑名单中：") + item.getName());
                        if (onBlocked != null) onBlocked.run();
                    } else if (which == 1) {
                        if (onMultiSelect != null) onMultiSelect.run();
                        else Notify.show("当前页面不支持多选，请在首页、搜索或分类页长按影片多选");
                    } else {
                        CollectActivity.start(activity, item.getName());
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /**
     * 从 ArrayObjectAdapter 中移除所有已被黑名单屏蔽的影片，兼容两种结构：
     * 直接平铺的 Vod（list 样式）与 ListRow 包裹的行（grid 样式，行空则整行移除）。
     * Func / History 等非 Vod 行不受影响。
     */
    public static void purgeBlocked(ArrayObjectAdapter adapter) {
        if (adapter == null) return;
        for (int i = adapter.size() - 1; i >= 0; i--) {
            Object object = adapter.get(i);
            if (object instanceof Vod) {
                if (Blacklist.isBlocked((Vod) object)) adapter.removeItems(i, 1);
            } else if (object instanceof ListRow && ((ListRow) object).getAdapter() instanceof ArrayObjectAdapter) {
                ArrayObjectAdapter inner = (ArrayObjectAdapter) ((ListRow) object).getAdapter();
                boolean removed = false;
                for (int j = inner.size() - 1; j >= 0; j--) {
                    if (inner.get(j) instanceof Vod && Blacklist.isBlocked((Vod) inner.get(j))) {
                        inner.removeItems(j, 1);
                        removed = true;
                    }
                }
                if (removed && inner.size() == 0) adapter.removeItems(i, 1);
            }
        }
    }

    /**
     * 黑名单管理弹窗：点条目移除单条（二次确认），可清空全部。遥控方向键 + 确认即可操作。
     * onChanged 在移除/清空后回调，调用方据此刷新计数等显示。
     */
    public static void showManage(Activity activity, Runnable onChanged) {
        if (activity == null) return;
        List<Blacklist.Entry> entries = Blacklist.all();
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_WebHTV_LightDialog)
                .setTitle("黑名单管理（共 " + entries.size() + " 条）")
                .setNegativeButton("关闭", null);
        if (entries.isEmpty()) {
            builder.setMessage("黑名单为空，长按影片可加入黑名单。");
        } else {
            String[] labels = new String[entries.size()];
            for (int i = 0; i < entries.size(); i++) labels[i] = label(entries.get(i));
            builder.setItems(labels, (dialog, which) -> confirmRemove(activity, entries.get(which), onChanged));
            builder.setPositiveButton("清空全部", (dialog, which) -> confirmClear(activity, onChanged));
        }
        builder.show();
    }

    private static void confirmRemove(Activity activity, Blacklist.Entry entry, Runnable onChanged) {
        new MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_WebHTV_LightDialog)
                .setTitle(entry.getName())
                .setMessage("确定将这部影片移出黑名单吗？移出后它会重新出现在列表中。")
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> showManage(activity, onChanged))
                .setPositiveButton("移出", (dialog, which) -> {
                    Blacklist.remove(entry);
                    Notify.show("已移出黑名单：" + entry.getName());
                    if (onChanged != null) onChanged.run();
                    showManage(activity, onChanged);
                })
                .show();
    }

    private static void confirmClear(Activity activity, Runnable onChanged) {
        new MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_WebHTV_LightDialog)
                .setTitle("清空黑名单")
                .setMessage("确定清空全部黑名单吗？被屏蔽的影片会重新出现在列表中。")
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> showManage(activity, onChanged))
                .setPositiveButton("清空", (dialog, which) -> {
                    Blacklist.clear();
                    Notify.show("黑名单已清空");
                    if (onChanged != null) onChanged.run();
                    showManage(activity, onChanged);
                })
                .show();
    }

    private static String label(Blacklist.Entry entry) {
        StringBuilder sb = new StringBuilder(entry.getName());
        if (!TextUtils.isEmpty(entry.getSiteName())) sb.append("  ·  ").append(entry.getSiteName());
        String time = formatTime(entry.getTime());
        if (!TextUtils.isEmpty(time)) sb.append("  ·  ").append(time);
        return sb.toString();
    }

    private static String formatTime(Object time) {
        if (time == null) return "";
        if (time instanceof Number) {
            long value = ((Number) time).longValue();
            if (value <= 0) return "";
            if (value < 100_000_000_000L) value *= 1000; // 秒级时间戳转毫秒
            return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date(value));
        }
        return String.valueOf(time);
    }
}
