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
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.music.MusicSource;
import com.fongmi.android.tv.music.MusicSourceManager;
import com.fongmi.android.tv.music.MusicT4;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;

/**
 * 音源管理弹层（音乐首页「全部源·N」与统一搜索页共用）：
 * 上半列出全部点播音乐源（MusicT4.allMusicSites），可多选启用/停用
 * （MusicT4.isSiteEnabled / setSiteEnabled），改后回调宿主刷新首页混排与计数；
 * 下半洛雪导入/管理：链接粘贴导入、本地 .js 文件导入、启用/停用/删除，
 * 导入后并入统一展示与搜索容灾。
 * 文件选择器须由宿主在 onCreate 前注册，选中后把 Uri 交给 {@link #importPickedFile}。
 * 配色随主程序主题（Material3 DynamicColors DayNight）：底 colorSurface、
 * 行卡 colorSurfaceVariant、选中药丸 colorPrimary、未选中 colorSecondaryContainer、
 * 文字 colorOnSurface / colorOnSurfaceVariant，运行时解析不写死。
 */
public final class MusicLxSourceSheet {

    public interface Host {
        Context context();

        /** 打开系统文件选择器选 .js（宿主注册的 ActivityResultLauncher）。 */
        void pickJsFile();

        /** 启停/导入/删除后刷新宿主页面（全部源计数、首页混排）。 */
        void onSourcesChanged();
    }

    // 主题色（buildContent 时按宿主主题解析，仅 UI 线程使用）。
    private static int colorBg;
    private static int colorCard;
    private static int colorPrimary;
    private static int colorOnPrimary;
    private static int colorPillOff;
    private static int colorOnPillOff;
    private static int colorText;
    private static int colorSub;
    private static int colorHandle;

    private static void resolveThemeColors(Context context) {
        colorBg = themeColor(context, com.google.android.material.R.attr.colorSurface);
        colorCard = themeColor(context, com.google.android.material.R.attr.colorSurfaceVariant);
        colorPrimary = themeColor(context, androidx.appcompat.R.attr.colorPrimary);
        colorOnPrimary = themeColor(context, com.google.android.material.R.attr.colorOnPrimary);
        colorPillOff = themeColor(context, com.google.android.material.R.attr.colorSecondaryContainer);
        colorOnPillOff = themeColor(context, com.google.android.material.R.attr.colorOnSecondaryContainer);
        colorText = themeColor(context, com.google.android.material.R.attr.colorOnSurface);
        colorSub = themeColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant);
        colorHandle = themeColor(context, com.google.android.material.R.attr.colorOutlineVariant);
    }

    /** 取主程序主题色（Material3 DynamicColors DayNight），不写死颜色。 */
    private static int themeColor(Context context, int attr) {
        android.content.res.TypedArray array = context.getTheme()
                .obtainStyledAttributes(new int[]{attr});
        int color = array.getColor(0, Color.BLACK);
        array.recycle();
        return color;
    }

    private MusicLxSourceSheet() {
    }

    /**
     * 全部源计数：已启用点播源数 + 已启用洛雪源数（逐个计，不把多个洛雪源合并成 1，
     * 否则启用 2 个洛雪、点播全停用时显示「全部源 · 1」与弹层「启用 2」对不上，
     * 用户会以为没启用源却仍显示网易/QQ/酷我/酷狗歌单）。
     */
    public static int allSourceCount(int enabledAudioSiteCount) {
        return enabledAudioSiteCount + MusicSourceManager.enabledSources().size();
    }

    /** 已启用点播音乐源数（全部源·N 的点播部分）。 */
    public static int enabledSiteCount() {
        int count = 0;
        for (Site site : MusicT4.allMusicSites()) if (MusicT4.isSiteEnabled(site)) count++;
        return count;
    }

    public static void show(Host host) {
        if (host == null || host.context() == null) return;
        BottomSheetDialog dialog = new BottomSheetDialog(host.context());
        dialog.setContentView(buildContent(host, dialog));
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        // 锁定面板拖拽（与音乐播放列表面板同一修法）：普通 ScrollView + 可拖拽
        // BottomSheet 时下滑手势被 BottomSheetBehavior 拖拽拦截，列表上滑看后面后
        // 滑不回顶部。展开定格 + 不可拖后，上下手势都只滚动列表本身，
        // 关闭走点面板外 / 返回键。启停后 setContentView 重建内容不换 sheet 框，
        // behavior 仍在，不用重复设置。
        dialog.setOnShowListener(d -> {
            FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet == null) return;
            BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(sheet);
            behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
            behavior.setSkipCollapsed(true);
            behavior.setDraggable(false);
        });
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
        resolveThemeColors(context);
        float density = context.getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(colorBg);
        bg.setCornerRadii(new float[]{24 * density, 24 * density, 24 * density, 24 * density, 0, 0, 0, 0});
        root.setBackground(bg);
        root.setPadding(dp(density, 20), dp(density, 10), dp(density, 20), dp(density, 24));

        View handle = new View(context);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(colorHandle);
        handleBg.setCornerRadius(3 * density);
        handle.setBackground(handleBg);
        LinearLayout.LayoutParams handleParams = new LinearLayout.LayoutParams(dp(density, 44), dp(density, 5));
        handleParams.gravity = Gravity.CENTER_HORIZONTAL;
        handleParams.bottomMargin = dp(density, 14);
        handle.setLayoutParams(handleParams);
        root.addView(handle);

        List<Site> sites = MusicT4.allMusicSites();
        int enabledSites = 0;
        for (Site site : sites) if (MusicT4.isSiteEnabled(site)) enabledSites++;
        List<MusicSource> sources = MusicSourceManager.getSources();
        int enabledLx = MusicSourceManager.enabledSources().size();

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(context, "音源管理", 22, colorText, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView count = text(context, "全部源 · " + allSourceCount(enabledSites), 14, colorPrimary, true);
        header.addView(title);
        header.addView(count);
        root.addView(header);
        root.addView(text(context, "点播源可多选启用/停用，启用的源一起混排展示、一起搜索",
                13, colorSub, false));

        // ---------- 点播音乐源：全部列出，可启用/停用多选 ----------
        root.addView(sectionTitle(context, density, "点播音乐源"
                + (sites.isEmpty() ? "" : "（已启用 " + enabledSites + " / " + sites.size() + "）")));
        if (sites.isEmpty()) {
            root.addView(text(context, "订阅配置里没有点播音乐源，请检查配置，或在下方导入洛雪源后搜索。",
                    14, colorSub, false));
        }
        for (Site site : sites) {
            root.addView(siteRow(host, dialog, site, density));
        }

        // ---------- 洛雪音源：导入/管理 ----------
        root.addView(sectionTitle(context, density, "洛雪音源"
                + (sources.isEmpty() ? "（未导入）" : "（已导入 " + sources.size() + " 个 · 启用 " + enabledLx + "）")));
        root.addView(text(context, "链接 / 本地 .js 导入，网易·QQ·酷我·酷狗·咪咕一起搜索，点歌多源自动选可用/高音质",
                13, colorSub, false));

        // 链接导入
        LinearLayout urlRow = new LinearLayout(context);
        urlRow.setOrientation(LinearLayout.HORIZONTAL);
        urlRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams urlRowParams = matchWrap();
        urlRowParams.topMargin = dp(density, 14);
        urlRow.setLayoutParams(urlRowParams);
        EditText urlInput = new EditText(context);
        urlInput.setHint("粘贴洛雪音源链接（https://…js）");
        urlInput.setHintTextColor(colorSub);
        urlInput.setTextColor(colorText);
        urlInput.setTextSize(14);
        urlInput.setSingleLine(true);
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(colorCard);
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

        // 已导入洛雪列表：启用/停用/删除
        if (sources.isEmpty()) {
            TextView empty = text(context, "还没有导入洛雪音源。导入后网易/QQ 等平台歌曲会并入全部源展示与搜索。",
                    14, colorSub, false);
            LinearLayout.LayoutParams emptyParams = matchWrap();
            emptyParams.topMargin = dp(density, 16);
            empty.setLayoutParams(emptyParams);
            root.addView(empty);
        }
        for (MusicSource source : sources) {
            root.addView(sourceRow(host, dialog, source, density));
        }

        // 有界高度的 NestedScrollView 承载全量内容（同包 CustomNestedScrollView）：
        // 与可拖拽 BottomSheet 做嵌套滚动配合，配合 show() 里锁定拖拽，
        // 上滑到底后下滑能一路滚回顶部；限高 88% 屏高，滚动范围确定，
        // 顶部留出点面板外关闭的区域。
        CustomNestedScrollView scroll = new CustomNestedScrollView(context);
        scroll.setFillViewport(true);
        scroll.setMaxHeight(context.getResources().getDisplayMetrics().heightPixels * 88 / 100);
        scroll.addView(root);
        return scroll;
    }

    /** 点播源行：点整行或药丸切换启用/停用，改后刷新弹层与宿主首页混排/计数。 */
    private static View siteRow(Host host, BottomSheetDialog dialog, Site site, float density) {
        Context context = host.context();
        boolean enabled = MusicT4.isSiteEnabled(site);
        LinearLayout row = cardRow(context, density);

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        String name = MusicT4.displayName(site);
        texts.addView(text(context, TextUtils.isEmpty(name) ? MusicT4.shortName(site) : name,
                16, colorText, true));
        texts.addView(text(context, MusicT4.typeLabel(site) + (enabled ? " · 已启用，参与混排与搜索" : " · 已停用"),
                12, colorSub, false));
        row.addView(texts);

        MaterialButton toggle = pill(context, density, enabled ? "已启用" : "启用", enabled);
        toggle.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(density, 38)));
        View.OnClickListener toggleClick = view -> {
            boolean target = !MusicT4.isSiteEnabled(site);
            MusicT4.setSiteEnabled(site, target);
            if (!target && enabledSiteCount() == 0 && !MusicSourceManager.hasEnabledSources()) {
                Notify.show("已停用全部音源，首页将无内容，可重新启用或导入洛雪源");
            }
            host.onSourcesChanged();
            if (dialog.isShowing()) dialog.setContentView(buildContent(host, dialog));
        };
        toggle.setOnClickListener(toggleClick);
        row.setOnClickListener(toggleClick);
        row.addView(toggle);
        return row;
    }

    private static View sourceRow(Host host, BottomSheetDialog dialog, MusicSource source, float density) {
        Context context = host.context();
        LinearLayout row = cardRow(context, density);

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        texts.addView(text(context, source.displayName(), 16, colorText, true));
        StringBuilder sub = new StringBuilder(source.isEnabled() ? "已启用 · 参与搜索容灾" : "已停用");
        if (!TextUtils.isEmpty(source.version)) sub.append(" · v").append(source.version);
        if (!TextUtils.isEmpty(source.author)) sub.append(" · ").append(source.author);
        texts.addView(text(context, sub.toString(), 12, colorSub, false));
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

    private static LinearLayout cardRow(Context context, float density) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(colorCard);
        bg.setCornerRadius(16 * density);
        row.setBackground(bg);
        row.setPadding(dp(density, 16), dp(density, 12), dp(density, 12), dp(density, 12));
        LinearLayout.LayoutParams rowParams = matchWrap();
        rowParams.topMargin = dp(density, 10);
        row.setLayoutParams(rowParams);
        return row;
    }

    private static TextView sectionTitle(Context context, float density, String value) {
        TextView view = text(context, value, 17, colorText, true);
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(density, 22);
        params.bottomMargin = dp(density, 2);
        view.setLayoutParams(params);
        return view;
    }

    private static MaterialButton pill(Context context, float density, String label, boolean selected) {
        MaterialButton button = new MaterialButton(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(0);
        button.setMinWidth(0);
        button.setTextSize(14);
        button.setCornerRadius(dp(density, 22));
        button.setPadding(dp(density, 16), 0, dp(density, 16), 0);
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                selected ? colorPrimary : colorPillOff));
        button.setTextColor(selected ? colorOnPrimary : colorOnPillOff);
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
