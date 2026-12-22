package com.fongmi.android.tv.ui.custom;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fongmi.android.tv.music.MusicSource;
import com.fongmi.android.tv.music.MusicSourceManager;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;

/**
 * 洛雪音源导入/管理弹层（音乐首页与统一搜索页共用）：
 * 链接粘贴导入、本地 .js 文件导入、启用/停用/删除。
 * 导入或启停后回调宿主刷新「全部源·N」与展示/搜索，洛雪自动并入统一搜索容灾。
 * 文件选择器须由宿主在 onCreate 前注册，选中后把 Uri 交给 {@link #importPickedFile}。
 * 颜色与主程序统一：主紫 #6A5ACD 底、浅紫 #7B6AD6 卡片、深紫 #2D145E 徽标/选中。
 */
public final class MusicLxSourceSheet {

    public interface Host {
        Context context();

        /** 打开系统文件选择器选 .js（宿主注册的 ActivityResultLauncher）。 */
        void pickJsFile();

        /** 导入/启停/删除后刷新宿主页面（全部源计数、列表）。 */
        void onSourcesChanged();
    }

    private static final int COLOR_BG = 0xFF6A5ACD;
    private static final int COLOR_CARD = 0xFF7B6AD6;
    private static final int COLOR_DEEP = 0xFF2D145E;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_SUB = 0xFFD9D2F5;

    private MusicLxSourceSheet() {
    }

    /** 全部源计数：真音乐站数 + 洛雪（有启用源才算 1）。 */
    public static int allSourceCount(int audioSiteCount) {
        return audioSiteCount + (MusicSourceManager.hasEnabledSources() ? 1 : 0);
    }

    public static void show(Host host) {
        if (host == null || host.context() == null) return;
        BottomSheetDialog dialog = new BottomSheetDialog(host.context());
        dialog.setContentView(buildContent(host, dialog));
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        dialog.show();
    }

    /** 文件选择器选中 .js 后调用：校验后缀、拷到缓存再异步导入，结果 Toast 提示并回调宿主。 */
    public static void importPickedFile(Host host, Uri uri) {
        if (host == null || host.context() == null || uri == null) return;
        Context context = host.context().getApplicationContext();
        String name = displayName(context, uri);
        if (TextUtils.isEmpty(name) || !name.toLowerCase(Locale.ROOT).endsWith(".js")) {
            Notify.show("请选择洛雪音源 .js 文件");
            return;
        }
        Task.execute(() -> {
            File temp = null;
            try {
                temp = new File(context.getCacheDir(), "lx_import_" + System.currentTimeMillis() + ".js");
                try (InputStream input = context.getContentResolver().openInputStream(uri);
                     OutputStream output = new FileOutputStream(temp)) {
                    if (input == null) throw new java.io.IOException("无法读取所选文件");
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
                }
                File file = temp;
                MusicSourceManager.importFromFileAsync(file, new MusicSourceManager.ImportCallback() {
                    @Override
                    public void onImported(MusicSource source) {
                        file.delete();
                        Notify.show("洛雪音源已导入：" + source.displayName() + "，已并入全部源搜索");
                        host.onSourcesChanged();
                    }

                    @Override
                    public void onError(String message) {
                        file.delete();
                        Notify.show("导入失败：" + message);
                    }
                });
            } catch (Exception e) {
                if (temp != null) temp.delete();
                String message = TextUtils.isEmpty(e.getMessage()) ? "无法读取所选文件" : e.getMessage();
                com.fongmi.android.tv.App.post(() -> Notify.show("导入失败：" + message));
            }
        });
    }

    private static String displayName(Context context, Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) return cursor.getString(index);
            }
        } catch (Exception ignored) {
        }
        String segment = uri.getLastPathSegment();
        return segment == null ? "" : segment;
    }

    private static View buildContent(Host host, BottomSheetDialog dialog) {
        Context context = host.context();
        float density = context.getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_BG);
        bg.setCornerRadii(new float[]{24 * density, 24 * density, 24 * density, 24 * density, 0, 0, 0, 0});
        root.setBackground(bg);
        root.setPadding(dp(density, 20), dp(density, 10), dp(density, 20), dp(density, 24));

        View handle = new View(context);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(COLOR_SUB);
        handleBg.setCornerRadius(3 * density);
        handle.setBackground(handleBg);
        LinearLayout.LayoutParams handleParams = new LinearLayout.LayoutParams(dp(density, 44), dp(density, 5));
        handleParams.gravity = Gravity.CENTER_HORIZONTAL;
        handleParams.bottomMargin = dp(density, 14);
        handle.setLayoutParams(handleParams);
        root.addView(handle);

        List<MusicSource> sources = MusicSourceManager.getSources();
        int enabled = MusicSourceManager.enabledSources().size();

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(context, "洛雪音源", 22, COLOR_TEXT, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView count = text(context, sources.isEmpty() ? "未导入"
                : "已导入 " + sources.size() + " 个 · 启用 " + enabled + " · 自动容灾", 13, COLOR_SUB, false);
        header.addView(title);
        header.addView(count);
        root.addView(header);
        root.addView(text(context, "链接 / 本地 .js 导入，网易·QQ·酷我·酷狗·咪咕一起搜索，点歌多源自动选可用/高音质",
                13, COLOR_SUB, false));

        // 链接导入
        LinearLayout urlRow = new LinearLayout(context);
        urlRow.setOrientation(LinearLayout.HORIZONTAL);
        urlRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams urlRowParams = matchWrap();
        urlRowParams.topMargin = dp(density, 16);
        urlRow.setLayoutParams(urlRowParams);
        EditText urlInput = new EditText(context);
        urlInput.setHint("粘贴洛雪音源链接（https://…js）");
        urlInput.setHintTextColor(COLOR_SUB);
        urlInput.setTextColor(COLOR_TEXT);
        urlInput.setTextSize(14);
        urlInput.setSingleLine(true);
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(COLOR_CARD);
        inputBg.setCornerRadius(22 * density);
        urlInput.setBackground(inputBg);
        urlInput.setPadding(dp(density, 16), dp(density, 10), dp(density, 16), dp(density, 10));
        urlInput.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        MaterialButton importUrl = pill(context, density, "导入链接", true);
        LinearLayout.LayoutParams importParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(density, 44));
        importParams.setMarginStart(dp(density, 10));
        importUrl.setLayoutParams(importParams);
        importUrl.setOnClickListener(view -> {
            String url = urlInput.getText().toString().trim();
            if (TextUtils.isEmpty(url)) {
                Notify.show("请先粘贴洛雪音源链接");
                return;
            }
            importUrl.setEnabled(false);
            importUrl.setText("导入中…");
            MusicSourceManager.importFromUrlAsync(url, new MusicSourceManager.ImportCallback() {
                @Override
                public void onImported(MusicSource source) {
                    Notify.show("洛雪音源已导入：" + source.displayName() + "，已并入全部源搜索");
                    host.onSourcesChanged();
                    if (dialog.isShowing()) dialog.setContentView(buildContent(host, dialog));
                }

                @Override
                public void onError(String message) {
                    Notify.show("导入失败：" + message);
                    if (dialog.isShowing()) dialog.setContentView(buildContent(host, dialog));
                }
            });
        });
        urlRow.addView(urlInput);
        urlRow.addView(importUrl);
        root.addView(urlRow);

        MaterialButton importFile = pill(context, density, "＋ 导入洛雪源（本地 .js 文件）", false);
        LinearLayout.LayoutParams fileParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(density, 46));
        fileParams.topMargin = dp(density, 12);
        importFile.setLayoutParams(fileParams);
        importFile.setOnClickListener(view -> {
            dialog.dismiss();
            host.pickJsFile();
        });
        root.addView(importFile);

        // 已导入列表：启用/停用/删除
        if (sources.isEmpty()) {
            TextView empty = text(context, "还没有导入洛雪音源。导入后网易/QQ 等平台歌曲会并入全部源展示与搜索。",
                    14, COLOR_SUB, false);
            LinearLayout.LayoutParams emptyParams = matchWrap();
            emptyParams.topMargin = dp(density, 18);
            empty.setLayoutParams(emptyParams);
            root.addView(empty);
        }
        for (MusicSource source : sources) {
            root.addView(sourceRow(host, dialog, source, density));
        }

        ScrollView scroll = new ScrollView(context);
        scroll.addView(root);
        return scroll;
    }

    private static View sourceRow(Host host, BottomSheetDialog dialog, MusicSource source, float density) {
        Context context = host.context();
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_CARD);
        bg.setCornerRadius(16 * density);
        row.setBackground(bg);
        row.setPadding(dp(density, 16), dp(density, 12), dp(density, 12), dp(density, 12));
        LinearLayout.LayoutParams rowParams = matchWrap();
        rowParams.topMargin = dp(density, 10);
        row.setLayoutParams(rowParams);

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        texts.addView(text(context, source.displayName(), 16, COLOR_TEXT, true));
        StringBuilder sub = new StringBuilder(source.isEnabled() ? "已启用 · 参与搜索容灾" : "已停用");
        if (!TextUtils.isEmpty(source.version)) sub.append(" · v").append(source.version);
        if (!TextUtils.isEmpty(source.author)) sub.append(" · ").append(source.author);
        texts.addView(text(context, sub.toString(), 12, COLOR_SUB, false));
        row.addView(texts);

        MaterialButton toggle = pill(context, density, source.isEnabled() ? "已启用" : "启用", source.isEnabled());
        toggle.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(density, 38)));
        toggle.setOnClickListener(view -> {
            MusicSourceManager.setEnabled(source.id, !source.isEnabled());
            host.onSourcesChanged();
            if (dialog.isShowing()) dialog.setContentView(buildContent(host, dialog));
        });
        row.addView(toggle);

        MaterialButton delete = pill(context, density, "删除", false);
        LinearLayout.LayoutParams deleteParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(density, 38));
        deleteParams.setMarginStart(dp(density, 8));
        delete.setLayoutParams(deleteParams);
        delete.setOnClickListener(view -> {
            MusicSourceManager.delete(source);
            Notify.show("已删除音源：" + source.displayName());
            host.onSourcesChanged();
            if (dialog.isShowing()) dialog.setContentView(buildContent(host, dialog));
        });
        row.addView(delete);
        return row;
    }

    private static MaterialButton pill(Context context, float density, String label, boolean deep) {
        MaterialButton button = new MaterialButton(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(0);
        button.setMinWidth(0);
        button.setTextSize(14);
        button.setCornerRadius(dp(density, 22));
        button.setPadding(dp(density, 16), 0, dp(density, 16), 0);
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(deep ? COLOR_DEEP : Color.WHITE));
        button.setTextColor(deep ? COLOR_TEXT : COLOR_DEEP);
        return button;
    }

    private static TextView text(Context context, String value, int sp, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static int dp(float density, int value) {
        return (int) (value * density + 0.5f);
    }
}
