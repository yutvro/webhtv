package com.fongmi.android.tv.ui.dialog;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.widget.ScrollView;

import androidx.fragment.app.FragmentActivity;

import com.fongmi.android.tv.setting.CrashLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.android.material.textview.MaterialTextView;

/** 查看最近一次崩溃堆栈：可滚动、可长按选中，按钮复制全文 / 清空 / 关闭。 */
public final class CrashLogDialog {

    private CrashLogDialog() {
    }

    /** @param onCleared 清空后的回调（刷新设置行摘要），可为 null */
    public static void show(FragmentActivity activity, Runnable onCleared) {
        String text = CrashLog.read(activity);
        MaterialTextView content = new MaterialTextView(activity);
        content.setText(text.isEmpty() ? "暂无崩溃记录。\n\n以后再崩溃，重启后到这里就能看到完整堆栈，不用截图。" : text);
        content.setTextColor(ResUtil.colorOnSurfaceVariant(activity));
        content.setTextSize(13);
        content.setTypeface(Typeface.MONOSPACE);
        content.setTextIsSelectable(true);
        content.setLineSpacing(ResUtil.dp2px(2), 1f);
        ScrollView scroll = new ScrollView(activity);
        scroll.setFocusable(true);
        scroll.addView(content);
        android.app.Dialog[] holder = new android.app.Dialog[1];
        holder[0] = LightDialog.create(activity, "崩溃日志", scroll,
                text.isEmpty() ? null : "复制全文", v -> copy(activity, text),
                "关闭", null,
                text.isEmpty() ? null : "清空", v -> {
                    CrashLog.clear(activity);
                    Notify.show("崩溃日志已清空");
                    if (onCleared != null) onCleared.run();
                    if (holder[0] != null) holder[0].dismiss();
                });
        holder[0].show();
    }

    private static void copy(Context context, String text) {
        ClipboardManager manager = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager == null) return;
        manager.setPrimaryClip(ClipData.newPlainText("崩溃日志", text));
        Notify.show("崩溃日志已复制");
    }
}
