package com.fongmi.android.tv.ui.fragment;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.LayoutInflater;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.Fragment;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.ui.dialog.LightDialog;
import com.fongmi.android.tv.setting.AdultFilter;
import com.fongmi.android.tv.setting.PySourceSetting;
import com.fongmi.android.tv.setting.script.Localizer;
import com.fongmi.android.tv.ui.dialog.CodeEditorDialog;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.utils.Path;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.switchmaterial.SwitchMaterial;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textview.MaterialTextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 脚本管理（手机版）：接口管理 / 脚本管理 / 站点管理 / 本地化四页签。
 * 脚本源与配置源独立，启用的 PY/JS/HTML 脚本组成脚本源站点，URL 型登记为源接口；
 * 成人过滤照常作用于这些站点，这里不做任何绕过（命中的只标注「成人过滤将隐藏」）。
 */
public class ScriptManageFragment extends Fragment {

    private static final int TAB_INTERFACE = 0;
    private static final int TAB_SCRIPT = 1;
    private static final int TAB_SITE = 2;
    private static final int TAB_LOCALIZE = 3;

    private int tab = TAB_SCRIPT;
    private String filterType = "ALL";
    private String nameFilter = "";
    private boolean urlFormVisible;
    private boolean interfaceFormVisible;
    private boolean interfaceSubscribeMode;
    private boolean localizeFormVisible;
    private boolean localizeSubscribeMode;
    private int siteFilter;
    private boolean siteSort;
    private final Set<String> selectedScripts = new HashSet<>();
    private final Set<String> selectedInterfaces = new HashSet<>();
    private final Set<String> selectedLocalize = new HashSet<>();

    // 背景随主程序壁纸玻璃（CustomWallView 垫底，根透明透出）：卡/标签不用
    // 不透明 colorSurface（深色主题近黑、盖住壁纸即纯黑底），改主题色半透明
    // 玻璃（surface/secondaryContainer 混 primary 并压暗，透壁纸且白字可读）；
    // 选中态 primary 主题色 + onPrimary。ink/muted 只用于本页玻璃面（白/白80）；
    // 弹窗内（LightDialog 主题面）另取 colorOnSurface 系成套，不用这两个。
    // GREEN/成人红为功能色保留（红提亮到玻璃面上可读）。
    private static final int GREEN = 0xFF2E9E6B;
    private static final int ADULT_RED = 0xFFFF8A80;

    private int ink() { return Color.WHITE; }
    private int muted() { return 0xCCFFFFFF; }
    private int card() { return glass(ResUtil.colorSurface(requireContext()), 0x99); }
    private int cardSelected() { return glass(ResUtil.colorSecondaryContainer(requireContext()), 0xCC); }
    private int deep() { return ResUtil.colorPrimary(requireContext()); }
    private int stroke() { return 0x4DFFFFFF; }
    private int wallInk() { return Color.WHITE; }
    private int wallMuted() { return 0xB3FFFFFF; }

    /** 主题色玻璃：与 primary 混色带主题色相，压暗到白字可读，再半透明透壁纸。 */
    private int glass(int color, int alpha) {
        int primary = deep();
        int r = (Color.red(color) * 55 + Color.red(primary) * 45) / 100;
        int g = (Color.green(color) * 55 + Color.green(primary) * 45) / 100;
        int b = (Color.blue(color) * 55 + Color.blue(primary) * 45) / 100;
        double luminance = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
        if (luminance > 0.42) {
            double scale = 0.42 / luminance;
            r = (int) (r * scale);
            g = (int) (g * scale);
            b = (int) (b * scale);
        }
        return Color.argb(alpha, r, g, b);
    }

    private boolean filterVisible;
    private LinearLayout headerPanel;
    private LinearLayout tabsPanel;
    private LinearLayout toolbarPanel;
    private LinearLayout listPanel;
    private ScrollView bodyScroll;
    private MaterialTextView localizeStatus;
    private MaterialTextView countView;
    private MaterialTextView batchCountView;
    private boolean dismissed;
    private boolean importing;
    private final Set<String> registeredTasks = new HashSet<>();
    private final Set<String> warnedTasks = new HashSet<>();

    private boolean attached() {
        return !dismissed && isAdded() && getContext() != null;
    }

    @Override
    public void onDestroyView() {
        dismissed = true;
        super.onDestroyView();
    }

    private final ActivityResultLauncher<Intent> fileLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (!attached()) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
        List<String> paths = FileChooser.getPathsFromIntent(result.getData());
        if (paths.isEmpty()) return;
        // 整包 zip 解压/登记放后台线程，不卡 UI；导入中重复选文件直接提示，
        // 不并发导入同一包。页面销毁后迟到回调只丢弃提示/刷新，导入本身照常完成登记。
        if (importing) {
            Notify.show(R.string.script_import_doing);
            return;
        }
        importing = true;
        Notify.show(R.string.script_import_doing);
        File source = Path.local(paths.get(0));
        Task.execute(() -> {
            try {
                int count = PySourceSetting.importAny(source);
                App.post(() -> {
                    importing = false;
                    if (!attached()) return;
                    Notify.show(getString(R.string.script_import_done, count));
                    onChanged();
                });
            } catch (Throwable e) {
                App.post(() -> {
                    importing = false;
                    if (!attached()) return;
                    Notify.show(message(e));
                });
            }
        });
    });

    private final ActivityResultLauncher<Intent> folderLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (!attached()) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
        List<String> paths = FileChooser.getPathsFromIntent(result.getData());
        if (paths.isEmpty()) return;
        try {
            PySourceSetting.addFolder(Path.local(paths.get(0)));
            Notify.show(R.string.script_folder_added);
            rebuild();
        } catch (Throwable e) {
            Notify.show(message(e));
        }
    });

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        dismissed = false;
        Localizer.setListener(task -> App.post(() -> {
            // 页面已销毁也照常登记/重载当前包，只丢弃弹窗与列表刷新
            if (task.state == Localizer.State.DONE && !TextUtils.isEmpty(task.configFile)
                    && registeredTasks.add(task.id)) {
                try {
                    PySourceSetting.Item item = PySourceSetting.registerLocalized(
                            task.name, task.configFile, task.url, task.proxy);
                    VodConfig.get().refreshScriptSites();
                    // 完成弹窗：设为当前 / 稍后；已是当前（更新当前包）则重新
                    // 加载当前接口让新包立即生效，不重复弹窗
                    if (PySourceSetting.isLocalizedCurrent(item.getId())) {
                        if (attached()) Notify.show(getString(R.string.script_localize_done, Math.max(1, task.doneFiles)));
                        reloadLocalizedCurrent(item);
                    } else if (attached()) {
                        String msg = task.missing > 0
                                ? getString(R.string.script_localize_done_missing_msg, item.getDisplayName(), task.missing)
                                : getString(R.string.script_localize_done_msg, item.getDisplayName());
                        textDialog(getString(R.string.script_localize_done_title), msg,
                                getString(R.string.script_localize_set_current),
                                () -> setLocalizedCurrent(item),
                                getString(R.string.script_localize_later), null);
                    }
                } catch (Throwable e) {
                    Notify.show(message(e));
                }
            }
            // 防降级拒绝等失败用弹窗明示警告，短提示容易被截断看不清
            if (attached() && task.state == Localizer.State.FAILED && warnedTasks.add(task.id)
                    && !TextUtils.isEmpty(task.message)) {
                textDialog(getString(R.string.script_localize_warning_title), task.message,
                        getString(R.string.dialog_positive), null, null, null);
            }
            if (tab == TAB_LOCALIZE) refreshList();
        }));
        return createContent();
    }

    private View createContent() {
        LinearLayout root = new LinearLayout(requireContext());
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.TRANSPARENT);
        int pad = ResUtil.dp2px(16);
        root.setPadding(pad, pad, pad, pad);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            view.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom);
            return insets;
        });
        headerPanel = new LinearLayout(requireContext());
        headerPanel.setOrientation(LinearLayout.HORIZONTAL);
        headerPanel.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(headerPanel, matchWrap());
        LinearLayout body = new LinearLayout(requireContext());
        body.setOrientation(LinearLayout.VERTICAL);
        toolbarPanel = new LinearLayout(requireContext());
        toolbarPanel.setOrientation(LinearLayout.VERTICAL);
        body.addView(toolbarPanel, matchWrap());
        listPanel = new LinearLayout(requireContext());
        listPanel.setOrientation(LinearLayout.VERTICAL);
        body.addView(listPanel, topMargin(4));
        bodyScroll = new ScrollView(requireContext());
        bodyScroll.setFillViewport(true);
        bodyScroll.addView(body, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(bodyScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        tabsPanel = new LinearLayout(requireContext());
        tabsPanel.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tabsParams = matchWrap();
        tabsParams.topMargin = ResUtil.dp2px(10);
        root.addView(tabsPanel, tabsParams);
        rebuild();
        return root;
    }

    /** 顶部：返回箭头 + 当前页签名 + 筛选名称 / 设置。 */
    private void buildHeader() {
        if (!attached()) return;
        headerPanel.removeAllViews();
        int[] titles = {R.string.script_tab_interface, R.string.script_tab_script, R.string.script_tab_site, R.string.script_tab_localize};
        MaterialTextView back = textView("‹", 30, wallInk());
        back.setGravity(Gravity.CENTER);
        back.setPadding(0, 0, ResUtil.dp2px(8), ResUtil.dp2px(4));
        back.setContentDescription(getString(R.string.dialog_negative));
        back.setOnClickListener(v -> requireActivity().finish());
        headerPanel.addView(back, wrapWrap());
        MaterialTextView title = textView(getString(titles[tab]), 20, wallInk());
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        headerPanel.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        MaterialButton filter = chip(getString(R.string.script_filter_name), filterVisible || !TextUtils.isEmpty(nameFilter));
        filter.setOnClickListener(v -> {
            filterVisible = !filterVisible;
            if (!filterVisible && !TextUtils.isEmpty(nameFilter)) {
                nameFilter = "";
                refreshList();
            }
            buildHeader();
            buildToolbar();
        });
        headerPanel.addView(filter, wrapWrap());
        MaterialButton settings = chip(getString(R.string.script_settings), false);
        settings.setOnClickListener(v -> settingsDialog());
        LinearLayout.LayoutParams settingsParams = wrapWrap();
        settingsParams.leftMargin = ResUtil.dp2px(6);
        headerPanel.addView(settings, settingsParams);
    }

    private void settingsDialog() {
        LinearLayout rows = new LinearLayout(requireContext());
        rows.setOrientation(LinearLayout.VERTICAL);
        Dialog[] holder = new Dialog[1];
        MaterialButton refresh = menuRow(getString(R.string.script_refresh));
        refresh.setOnClickListener(v -> {
            holder[0].dismiss();
            onChanged();
        });
        rows.addView(refresh, matchWrap());
        MaterialButton reset = menuRow(getString(R.string.script_reset));
        reset.setOnClickListener(v -> {
            holder[0].dismiss();
            confirmReset();
        });
        rows.addView(reset, topMargin(8));
        holder[0] = LightDialog.create(requireContext(), getString(R.string.script_settings), rows);
        holder[0].show();
    }

    private void rebuild() {
        if (!attached()) return;
        buildHeader();
        buildTabs();
        buildToolbar();
        refreshList();
    }

    private void buildTabs() {
        if (!attached()) return;
        tabsPanel.removeAllViews();
        int[] titles = {R.string.script_tab_interface, R.string.script_tab_script, R.string.script_tab_site, R.string.script_tab_localize};
        for (int i = 0; i < titles.length; i++) {
            int index = i;
            MaterialButton button = chip(getString(titles[i]), tab == i);
            button.setTextSize(13);
            button.setMinHeight(ResUtil.dp2px(36));
            button.setMinimumHeight(ResUtil.dp2px(36));
            button.setPadding(ResUtil.dp2px(4), 0, ResUtil.dp2px(4), 0);
            button.setCornerRadius(ResUtil.dp2px(18));
            button.setOnClickListener(v -> {
                if (tab == index) return;
                tab = index;
                rebuild();
                if (bodyScroll != null) bodyScroll.post(() -> bodyScroll.scrollTo(0, 0));
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ResUtil.dp2px(36), 1);
            if (i > 0) params.leftMargin = ResUtil.dp2px(6);
            tabsPanel.addView(button, params);
        }
    }

    private void buildToolbar() {
        if (!attached()) return;
        toolbarPanel.removeAllViews();
        if (filterVisible || !TextUtils.isEmpty(nameFilter)) {
            TextInputEditText nameInput = inputOnPurple(getString(R.string.script_filter_name_hint));
            nameInput.setText(nameFilter);
            nameInput.setSelection(nameFilter.length());
            nameInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    nameFilter = s == null ? "" : s.toString().trim();
                    refreshList();
                }
                @Override public void afterTextChanged(Editable s) { }
            });
            toolbarPanel.addView(nameInput, topMargin(8));
        }

        if (tab == TAB_SCRIPT) buildScriptToolbar();
        else if (tab == TAB_INTERFACE) buildInterfaceToolbar();
        else if (tab == TAB_SITE) buildSiteToolbar();
        else buildLocalizeToolbar();
    }

    private void buildScriptToolbar() {
        // 文件夹 chips：默认本地目录 / 已添加文件夹（点按启停整组）+ 添加文件夹 / +URL / 导入
        LinearLayout folders = new LinearLayout(requireContext());
        folders.setOrientation(LinearLayout.HORIZONTAL);
        for (File dir : PySourceSetting.scriptDirs()) {
            boolean isDefault = dir.equals(PySourceSetting.defaultDir());
            boolean enabled = PySourceSetting.isFolderEnabled(dir);
            MaterialButton folder = chip(isDefault ? getString(R.string.script_default_dir)
                    : dir.getName() + "（" + PySourceSetting.folderScriptCount(dir) + "）", enabled);
            folder.setOnClickListener(v -> {
                try {
                    PySourceSetting.setFolderEnabled(dir, !enabled);
                    onChanged();
                } catch (Throwable e) {
                    Notify.show(message(e));
                    refreshList();
                }
            });
            LinearLayout.LayoutParams params = wrapWrap();
            params.rightMargin = ResUtil.dp2px(6);
            folders.addView(folder, params);
        }
        MaterialButton addFolder = chip(getString(R.string.script_add_folder), false);
        addFolder.setOnClickListener(v -> FileChooser.from(folderLauncher).showDirectory());
        folders.addView(addFolder, wrapWrap());
        MaterialButton addUrl = chip(getString(R.string.script_add_url), urlFormVisible);
        addUrl.setOnClickListener(v -> {
            urlFormVisible = !urlFormVisible;
            buildToolbar();
        });
        LinearLayout.LayoutParams urlParams = wrapWrap();
        urlParams.leftMargin = ResUtil.dp2px(6);
        folders.addView(addUrl, urlParams);
        toolbarPanel.addView(scrollRow(folders), topMargin(10));

        LinearLayout importRow = new LinearLayout(requireContext());
        importRow.setOrientation(LinearLayout.HORIZONTAL);
        importRow.setGravity(Gravity.CENTER_VERTICAL);
        MaterialButton importFile = chip(getString(R.string.script_import_file), false);
        importFile.setOnClickListener(v -> FileChooser.from(fileLauncher).show("*/*", new String[]{"*/*"}));
        importRow.addView(importFile, wrapWrap());
        MaterialTextView path = textView("Download/影视/默认本地目录", 12, wallMuted());
        path.setSingleLine(true);
        path.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams pathParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        pathParams.leftMargin = ResUtil.dp2px(10);
        importRow.addView(path, pathParams);
        toolbarPanel.addView(importRow, topMargin(8));

        if (urlFormVisible) toolbarPanel.addView(urlForm(), topMargin(8));

        // 类型 chips + 已启用计数
        LinearLayout types = new LinearLayout(requireContext());
        types.setOrientation(LinearLayout.HORIZONTAL);
        types.setGravity(Gravity.CENTER_VERTICAL);
        for (String type : new String[]{"ALL", "PY", "JS", "HTML", "URL"}) {
            MaterialButton chip = chip("ALL".equals(type) ? getString(R.string.script_filter_all) : type, type.equals(filterType));
            chip.setOnClickListener(v -> {
                filterType = type;
                buildToolbar();
                refreshList();
            });
            LinearLayout.LayoutParams params = wrapWrap();
            params.rightMargin = ResUtil.dp2px(6);
            types.addView(chip, params);
        }
        List<PySourceSetting.ScriptEntry> all = visibleEntries();
        int enabledCount = 0;
        for (PySourceSetting.ScriptEntry entry : all) if (entry.isEnabled()) enabledCount++;
        countView = textView(getString(R.string.script_enabled_count, enabledCount, all.size()), 12, wallMuted());
        countView.setSingleLine(true);
        countView.setPadding(ResUtil.dp2px(2), ResUtil.dp2px(6), 0, ResUtil.dp2px(6));
        types.addView(countView, wrapWrap());
        toolbarPanel.addView(scrollRow(types), topMargin(8));
        toolbarPanel.addView(scriptBatchRow(), topMargin(8));
        MaterialTextView hint = textView(getString(R.string.script_batch_hint), 12, wallMuted());
        toolbarPanel.addView(hint, topMargin(4));
    }

    /**
     * 批量操作一行小标签：已选计数 + 全选/反选/启用/停用/删除等宽排满一行，不换行。
     * 全选/反选只作用于当前筛选下可见条目；启用/停用/删除作用于已勾选（卡片右侧 ☐）条目。
     * 不再提供批量“弃”（停用已够）；删除=登记和文件一起删。
     */
    private View scriptBatchRow() {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        batchCountView = textView(getString(R.string.script_selected_count, selectedScripts.size()), 12, wallInk());
        batchCountView.setSingleLine(true);
        batchCountView.setPadding(0, 0, ResUtil.dp2px(6), 0);
        row.addView(batchCountView, wrapWrap());
        row.addView(smallBatchChip(getString(R.string.script_select_all), v -> {
            for (PySourceSetting.ScriptEntry entry : visibleEntries()) selectedScripts.add(entry.selectKey());
            refreshList();
        }), smallBatchParams(false));
        row.addView(smallBatchChip(getString(R.string.script_select_invert), v -> {
            for (PySourceSetting.ScriptEntry entry : visibleEntries()) {
                if (!selectedScripts.remove(entry.selectKey())) selectedScripts.add(entry.selectKey());
            }
            refreshList();
        }), smallBatchParams(true));
        row.addView(smallBatchChip(getString(R.string.script_enable), v -> batchEnable(true)), smallBatchParams(true));
        row.addView(smallBatchChip(getString(R.string.script_disable), v -> batchEnable(false)), smallBatchParams(true));
        row.addView(smallBatchChip(getString(R.string.script_delete_with_file), v -> confirmBatch()), smallBatchParams(true));
        return row;
    }

    /** 一行小标签等宽分配，保证五个标签始终同一行完整显示。 */
    private LinearLayout.LayoutParams smallBatchParams(boolean spaced) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        if (spaced) params.leftMargin = ResUtil.dp2px(6);
        return params;
    }

    /** 脚本批量小标签：与主功能小药丸同尺寸（28dp 高、12sp）。 */
    private MaterialButton smallBatchChip(String text, View.OnClickListener listener) {
        MaterialButton button = chip(text, false);
        button.setTextSize(12);
        button.setMinHeight(ResUtil.dp2px(28));
        button.setMinimumHeight(ResUtil.dp2px(28));
        button.setPadding(ResUtil.dp2px(4), 0, ResUtil.dp2px(4), 0);
        button.setCornerRadius(ResUtil.dp2px(14));
        button.setOnClickListener(listener);
        return button;
    }

    private LinearLayout.LayoutParams batchParams(boolean spaced) {
        LinearLayout.LayoutParams params = wrapWrap();
        if (spaced) params.leftMargin = ResUtil.dp2px(8);
        return params;
    }

    /** 批量/本地化操作按钮：与主功能小标签同风格，略放大触摸高度（32dp 高、12sp）。 */
    private MaterialButton batchChip(String text, View.OnClickListener listener) {
        MaterialButton button = chip(text, false);
        button.setTextSize(12);
        button.setMinHeight(ResUtil.dp2px(32));
        button.setMinimumHeight(ResUtil.dp2px(32));
        button.setPadding(ResUtil.dp2px(12), 0, ResUtil.dp2px(12), 0);
        button.setCornerRadius(ResUtil.dp2px(16));
        button.setOnClickListener(listener);
        return button;
    }

    /** +URL 表单：名称 / 地址 / 代理开关。 */
    private View urlForm() {
        LinearLayout form = new LinearLayout(requireContext());
        form.setOrientation(LinearLayout.VERTICAL);
        TextInputEditText name = inputOnPurple(getString(R.string.script_url_name_hint));
        form.addView(name, matchWrap());
        TextInputEditText url = inputOnPurple(getString(R.string.script_url_address_hint));
        form.addView(url, topMargin(4));
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox proxy = new CheckBox(requireContext());
        proxy.setText(R.string.script_url_proxy);
        proxy.setTextColor(wallInk());
        proxy.setButtonTintList(ColorStateList.valueOf(deep()));
        row.addView(proxy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        MaterialButton add = chip(getString(R.string.script_url_add), true);
        add.setOnClickListener(v -> {
            try {
                PySourceSetting.addUrl(text(name), text(url), proxy.isChecked());
                Notify.show(R.string.script_url_added);
                urlFormVisible = false;
                buildToolbar();
                onChanged();
            } catch (Throwable e) {
                Notify.show(message(e));
            }
        });
        row.addView(add, wrapWrap());
        form.addView(row, topMargin(4));
        return form;
    }

    private void buildInterfaceToolbar() {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton add = chip(getString(R.string.script_interface_add), interfaceFormVisible && !interfaceSubscribeMode);
        add.setOnClickListener(v -> {
            interfaceSubscribeMode = false;
            interfaceFormVisible = !interfaceFormVisible;
            buildToolbar();
        });
        row.addView(add, wrapWrap());
        MaterialButton subscribe = chip(getString(R.string.script_interface_subscribe), interfaceFormVisible && interfaceSubscribeMode);
        subscribe.setOnClickListener(v -> {
            interfaceSubscribeMode = true;
            interfaceFormVisible = true;
            buildToolbar();
        });
        LinearLayout.LayoutParams subParams = wrapWrap();
        subParams.leftMargin = ResUtil.dp2px(6);
        row.addView(subscribe, subParams);
        MaterialButton load = chip(getString(R.string.script_interface_load_selected), false);
        load.setOnClickListener(v -> {
            PySourceSetting.InterfaceEntry entry = selectedInterface();
            if (entry == null) Notify.show(R.string.script_interface_select_first);
            else loadInterface(entry, false);
        });
        LinearLayout.LayoutParams loadParams = wrapWrap();
        loadParams.leftMargin = ResUtil.dp2px(6);
        row.addView(load, loadParams);
        MaterialButton refresh = chip(getString(R.string.script_refresh), false);
        refresh.setOnClickListener(v -> onChanged());
        LinearLayout.LayoutParams refreshParams = wrapWrap();
        refreshParams.leftMargin = ResUtil.dp2px(6);
        row.addView(refresh, refreshParams);
        toolbarPanel.addView(scrollRow(row), topMargin(10));
        if (interfaceFormVisible) toolbarPanel.addView(interfaceForm(), topMargin(8));
    }

    private View interfaceForm() {
        LinearLayout form = new LinearLayout(requireContext());
        form.setOrientation(LinearLayout.VERTICAL);
        TextInputEditText name = inputOnPurple(getString(R.string.script_url_name_hint));
        form.addView(name, matchWrap());
        TextInputEditText url = inputOnPurple(getString(R.string.script_url_address_hint));
        form.addView(url, topMargin(4));
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox proxy = new CheckBox(requireContext());
        proxy.setText(R.string.script_url_proxy);
        proxy.setTextColor(wallInk());
        proxy.setButtonTintList(ColorStateList.valueOf(deep()));
        row.addView(proxy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        MaterialButton add = chip(getString(interfaceSubscribeMode ? R.string.script_register_and_load : R.string.script_register), true);
        add.setOnClickListener(v -> {
            try {
                String address = text(url);
                String title = text(name);
                PySourceSetting.addUrl(title, address, proxy.isChecked());
                Notify.show(R.string.script_url_added);
                interfaceFormVisible = false;
                if (interfaceSubscribeMode && PySourceSetting.isHttpUrl(address)) {
                    PySourceSetting.setSourceActive(false);
                    VodConfig.load(Config.find(address, title, 0), loadCallback(title));
                } else {
                    onChanged();
                }
            } catch (Throwable e) {
                Notify.show(message(e));
            }
        });
        row.addView(add, wrapWrap());
        form.addView(row, topMargin(4));
        return form;
    }

    private void buildSiteToolbar() {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        int[] labels = {R.string.script_site_all, R.string.script_site_enabled, R.string.script_site_disabled};
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            MaterialButton chip = chip(getString(labels[i]), siteFilter == i);
            chip.setOnClickListener(v -> {
                siteFilter = index;
                buildToolbar();
                refreshList();
            });
            LinearLayout.LayoutParams params = wrapWrap();
            if (i > 0) params.leftMargin = ResUtil.dp2px(6);
            row.addView(chip, params);
        }
        MaterialButton sort = chip(getString(R.string.script_site_sort), siteSort);
        sort.setOnClickListener(v -> {
            siteSort = !siteSort;
            buildToolbar();
            refreshList();
        });
        LinearLayout.LayoutParams sortParams = wrapWrap();
        sortParams.leftMargin = ResUtil.dp2px(6);
        row.addView(sort, sortParams);
        toolbarPanel.addView(scrollRow(row), topMargin(10));
        boolean script = VodConfig.get().isScriptSource();
        String title = script ? getString(R.string.script_site_current_script)
                : getString(R.string.script_site_current_config, VodConfig.getDesc());
        toolbarPanel.addView(textView(title + getString(R.string.script_site_sort_hint), 12, wallMuted()), topMargin(8));
    }

    private void buildLocalizeToolbar() {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton add = chip(getString(R.string.script_interface_add), localizeFormVisible && !localizeSubscribeMode);
        add.setOnClickListener(v -> {
            localizeSubscribeMode = false;
            localizeFormVisible = !localizeFormVisible;
            buildToolbar();
        });
        row.addView(add, wrapWrap());
        MaterialButton subscribe = chip(getString(R.string.script_interface_subscribe), localizeFormVisible && localizeSubscribeMode);
        subscribe.setOnClickListener(v -> {
            localizeSubscribeMode = true;
            localizeFormVisible = true;
            buildToolbar();
        });
        LinearLayout.LayoutParams subParams = wrapWrap();
        subParams.leftMargin = ResUtil.dp2px(6);
        row.addView(subscribe, subParams);
        MaterialButton engine = chip(getString(R.string.script_localize_settings), false);
        engine.setOnClickListener(v -> localizeSettingsDialog());
        LinearLayout.LayoutParams engineParams = wrapWrap();
        engineParams.leftMargin = ResUtil.dp2px(6);
        row.addView(engine, engineParams);
        MaterialButton run = chip(getString(R.string.script_localize_run), false);
        run.setOnClickListener(v -> {
            // 全部本地化只跑源级候选（当前源 + 已登记远程源，整包含站点依赖）；
            // 当前源站点逐个本地化走下方勾选，避免一次把全部站点都入队
            List<String> keys = new ArrayList<>();
            for (LocalizeCandidate candidate : localizeCandidates()) {
                if (!candidate.site) keys.add(candidate.key);
            }
            executeLocalize(keys);
        });
        LinearLayout.LayoutParams runParams = wrapWrap();
        runParams.leftMargin = ResUtil.dp2px(6);
        row.addView(run, runParams);
        MaterialButton pause = chip(getString(Localizer.isPaused() ? R.string.script_localize_resume : R.string.script_localize_pause), Localizer.isPaused());
        pause.setOnClickListener(v -> {
            if (Localizer.isPaused()) Localizer.resumeAll(); else Localizer.pauseAll();
            buildToolbar();
            refreshList();
        });
        LinearLayout.LayoutParams pauseParams = wrapWrap();
        pauseParams.leftMargin = ResUtil.dp2px(6);
        row.addView(pause, pauseParams);
        toolbarPanel.addView(scrollRow(row), topMargin(10));
        String currentUrl = VodConfig.getUrl();
        if (!TextUtils.isEmpty(currentUrl)) {
            MaterialTextView url = textView(currentUrl, 11, wallMuted());
            url.setSingleLine(true);
            url.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            toolbarPanel.addView(url, topMargin(8));
        }
        if (localizeFormVisible) {
            TextInputEditText name = inputOnPurple(getString(R.string.script_url_name_hint));
            toolbarPanel.addView(name, topMargin(6));
            TextInputEditText url = inputOnPurple(getString(R.string.script_url_address_hint));
            toolbarPanel.addView(url, topMargin(4));
            LinearLayout formRow = new LinearLayout(requireContext());
            formRow.setOrientation(LinearLayout.HORIZONTAL);
            formRow.setGravity(Gravity.CENTER_VERTICAL);
            CheckBox proxy = new CheckBox(requireContext());
            proxy.setText(R.string.script_url_proxy);
            proxy.setTextColor(wallInk());
            proxy.setButtonTintList(ColorStateList.valueOf(deep()));
            formRow.addView(proxy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            MaterialButton download = chip(getString(localizeSubscribeMode ? R.string.script_localize_add : R.string.script_register), true);
            download.setOnClickListener(v -> {
                if (localizeSubscribeMode) {
                    localizeNew(text(name), text(url), proxy.isChecked());
                } else {
                    try {
                        PySourceSetting.addUrl(text(name), text(url), proxy.isChecked());
                        Notify.show(R.string.script_url_added);
                        localizeFormVisible = false;
                        onChanged();
                    } catch (Throwable e) {
                        Notify.show(message(e));
                    }
                }
            });
            formRow.addView(download, wrapWrap());
            toolbarPanel.addView(formRow, topMargin(4));
        }
        LinearLayout batch = new LinearLayout(requireContext());
        batch.setOrientation(LinearLayout.HORIZONTAL);
        batch.setGravity(Gravity.CENTER_VERTICAL);
        MaterialButton zone = chip(getString(R.string.script_localize_zone), true);
        zone.setClickable(false);
        zone.setFocusable(false);
        zone.setMinHeight(ResUtil.dp2px(32));
        zone.setMinimumHeight(ResUtil.dp2px(32));
        batch.addView(zone, wrapWrap());
        // 全选/反选只作用于当前名称筛选下可见的候选（源 + 站点）
        batch.addView(batchChip(getString(R.string.script_select_all), v -> {
            for (LocalizeCandidate candidate : visibleLocalizeCandidates()) selectedLocalize.add(candidate.key);
            refreshList();
        }), batchParams(true));
        batch.addView(batchChip(getString(R.string.script_select_invert), v -> {
            for (LocalizeCandidate candidate : visibleLocalizeCandidates()) {
                if (!selectedLocalize.remove(candidate.key)) selectedLocalize.add(candidate.key);
            }
            refreshList();
        }), batchParams(true));
        MaterialButton selected = batchChip(getString(R.string.script_localize_selected),
                v -> executeLocalize(new ArrayList<>(selectedLocalize)));
        LinearLayout.LayoutParams selectedParams = wrapWrap();
        selectedParams.leftMargin = ResUtil.dp2px(6);
        batch.addView(selected, selectedParams);
        toolbarPanel.addView(scrollRow(batch), topMargin(8));
        localizeStatus = textView("", 12, wallMuted());
        toolbarPanel.addView(localizeStatus, topMargin(4));
    }

    private void confirmReset() {
        int discarded = PySourceSetting.discardedCount();
        if (discarded == 0) {
            doReset(false);
            return;
        }
        Dialog[] holder = new Dialog[1];
        holder[0] = LightDialog.create(requireContext(), getString(R.string.script_reset_confirm, discarded), null,
                getString(R.string.script_reset), view -> {
                    doReset(true);
                    holder[0].dismiss();
                }, getString(R.string.dialog_negative), null);
        holder[0].show();
    }

    private void doReset(boolean hadDiscarded) {
        nameFilter = "";
        filterType = "ALL";
        selectedScripts.clear();
        selectedInterfaces.clear();
        selectedLocalize.clear();
        PySourceSetting.resetDiscarded();
        if (hadDiscarded) Notify.show(R.string.script_discarded_restored);
        rebuild();
    }

    private void refreshList() {
        if (!attached() || listPanel == null) return;
        listPanel.removeAllViews();
        if (tab == TAB_INTERFACE) refreshInterfaces();
        else if (tab == TAB_SCRIPT) refreshScripts();
        else if (tab == TAB_SITE) refreshSites();
        else refreshLocalize();
    }

    private boolean nameMatches(String... texts) {
        if (TextUtils.isEmpty(nameFilter)) return true;
        String needle = nameFilter.toLowerCase(Locale.ROOT);
        for (String text : texts) {
            if (text != null && text.toLowerCase(Locale.ROOT).contains(needle)) return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- 脚本管理

    private List<PySourceSetting.ScriptEntry> visibleEntries() {
        List<PySourceSetting.ScriptEntry> entries = new ArrayList<>();
        for (PySourceSetting.ScriptEntry entry : PySourceSetting.listScripts()) {
            if (!"ALL".equals(filterType) && !filterType.equals(entry.getType())) continue;
            if (!nameMatches(entry.getName(), entry.getDisplayName(), entry.getPath())) continue;
            entries.add(entry);
        }
        return entries;
    }

    private void refreshScripts() {
        if (!attached()) return;
        List<PySourceSetting.ScriptEntry> entries = visibleEntries();
        if (countView != null) {
            int enabledCount = 0;
            for (PySourceSetting.ScriptEntry entry : entries) if (entry.isEnabled()) enabledCount++;
            countView.setText(getString(R.string.script_enabled_count, enabledCount, entries.size()));
        }
        if (batchCountView != null) {
            batchCountView.setText(getString(R.string.script_selected_count, selectedScripts.size()));
        }
        boolean any = false;
        for (boolean enabled : new boolean[]{true, false}) {
            List<PySourceSetting.ScriptEntry> zone = new ArrayList<>();
            for (PySourceSetting.ScriptEntry entry : entries) if (entry.isEnabled() == enabled) zone.add(entry);
            LinearLayout header = new LinearLayout(requireContext());
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            MaterialTextView title = textView(getString(enabled ? R.string.script_enabled_zone : R.string.script_disabled_zone), 15, ink());
            title.setTypeface(Typeface.DEFAULT_BOLD);
            header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            listPanel.addView(header, topMargin(12));
            if (zone.isEmpty()) {
                listPanel.addView(cardGrid(null, null), topMargin(6));
            } else {
                for (int i = 0; i < zone.size(); i += 2) {
                    View left = entryRow(zone.get(i));
                    View right = i + 1 < zone.size() ? entryRow(zone.get(i + 1)) : dashedPlaceholder();
                    listPanel.addView(cardGrid(left, right), topMargin(6));
                }
                any = true;
            }
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_empty), 13, wallMuted()), topMargin(12));
    }

    private View cardGrid(View left, View right) {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(left == null ? dashedPlaceholder() : left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        params.leftMargin = ResUtil.dp2px(8);
        row.addView(right == null ? dashedPlaceholder() : right, params);
        return row;
    }

    private View dashedPlaceholder() {
        View view = new View(requireContext());
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.TRANSPARENT);
        bg.setCornerRadius(ResUtil.dp2px(12));
        bg.setStroke(ResUtil.dp2px(1), stroke(), ResUtil.dp2px(5), ResUtil.dp2px(4));
        view.setBackground(bg);
        view.setMinimumHeight(ResUtil.dp2px(48));
        return view;
    }

    private View entryRow(PySourceSetting.ScriptEntry entry) {
        boolean selected = selectedScripts.contains(entry.selectKey());
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ResUtil.dp2px(4), ResUtil.dp2px(6), ResUtil.dp2px(4), ResUtil.dp2px(6));
        row.setMinimumHeight(ResUtil.dp2px(56));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(selected ? cardSelected() : card());
        bg.setCornerRadius(ResUtil.dp2px(12));
        if (selected) bg.setStroke(ResUtil.dp2px(2), deep());
        else bg.setStroke(ResUtil.dp2px(1), stroke());
        row.setBackground(bg);
        // 左侧圆点：实心=启用，空心=停用。圆点本身给足 44dp 触摸区，
        // 与卡片主体同一动作（切换启停），不再是只有十几 dp 的小字形。
        MaterialTextView dot = textView(entry.isEnabled() ? "●" : "○", 16, entry.isEnabled() ? GREEN : ink());
        dot.setGravity(Gravity.CENTER);
        dot.setMinWidth(ResUtil.dp2px(44));
        dot.setMinHeight(ResUtil.dp2px(44));
        dot.setContentDescription(getString(entry.isEnabled() ? R.string.script_disable : R.string.script_enable));
        dot.setOnClickListener(v -> toggleEntry(entry));
        dot.setOnLongClickListener(v -> {
            entryMenu(entry);
            return true;
        });
        row.addView(dot, wrapWrap());
        LinearLayout texts = new LinearLayout(requireContext());
        texts.setOrientation(LinearLayout.VERTICAL);
        // 文字区不拦截触摸，点名称/徽标都落到卡片主体切换启停
        texts.setClickable(false);
        texts.setFocusable(false);
        MaterialTextView name = textView(entry.getDisplayName(), 14, ink());
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name, matchWrap());
        StringBuilder badge = new StringBuilder();
        if (entry.isOffline()) badge.append(getString(R.string.script_offline_badge));
        if (entry.isProxy()) {
            if (badge.length() > 0) badge.append(" · ");
            badge.append(getString(R.string.script_proxy_badge));
        }
        if (!TextUtils.isEmpty(entry.getGroup())) {
            if (badge.length() > 0) badge.append(" · ");
            badge.append(getString(R.string.script_group_label, entry.getGroup()));
        }
        boolean adult = AdultFilter.isEnabled() && AdultFilter.matches(entry.getName(), entry.getPath());
        if (adult) addAdultBadge(texts);
        if (badge.length() > 0) {
            MaterialTextView detail = textView(badge.toString(), 11, muted());
            detail.setSingleLine(true);
            detail.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(detail, matchWrap());
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        // 右侧独立勾选框：只管批量勾选，不启停；与卡片主体/圆点的启停互不打架
        LinearLayout side = new LinearLayout(requireContext());
        side.setOrientation(LinearLayout.VERTICAL);
        side.setGravity(Gravity.CENTER_HORIZONTAL);
        MaterialTextView check = textView(selected ? "☑" : "☐", 20, selected ? GREEN : ink());
        check.setGravity(Gravity.CENTER);
        check.setMinWidth(ResUtil.dp2px(44));
        check.setMinHeight(ResUtil.dp2px(40));
        check.setContentDescription(getString(R.string.script_select_for_batch));
        check.setOnClickListener(v -> {
            if (!selectedScripts.remove(entry.selectKey())) selectedScripts.add(entry.selectKey());
            refreshList();
        });
        check.setOnLongClickListener(v -> {
            entryMenu(entry);
            return true;
        });
        side.addView(check, wrapWrap());
        MaterialTextView type = textView(entry.getType().toLowerCase(Locale.ROOT), 11, ink());
        type.setPadding(ResUtil.dp2px(7), ResUtil.dp2px(2), ResUtil.dp2px(7), ResUtil.dp2px(2));
        type.setClickable(false);
        type.setFocusable(false);
        GradientDrawable typeBg = new GradientDrawable();
        typeBg.setColor(glass(ResUtil.colorSecondaryContainer(requireContext()), 0x8C));
        typeBg.setCornerRadius(ResUtil.dp2px(9));
        typeBg.setStroke(ResUtil.dp2px(1), stroke());
        type.setBackground(typeBg);
        side.addView(type, wrapWrap());
        row.addView(side, wrapWrap());
        // 点按卡片主体（名称/徽标/空白处）切换启停，长按出菜单。
        // 旧行为点卡片只是勾选批量，用户以为启停失效；勾选改走右侧 ☐。
        row.setOnClickListener(v -> toggleEntry(entry));
        row.setOnLongClickListener(v -> {
            entryMenu(entry);
            return true;
        });
        return row;
    }

    private void toggleEntry(PySourceSetting.ScriptEntry entry) {
        boolean target = !entry.isEnabled();
        boolean wasSelected = selectedScripts.contains(entry.selectKey());
        try {
            PySourceSetting.setScriptEnabled(entry, target);
            // 未登记扫描文件首次启用会新登记，selectKey 由 path: 变 item:，
            // 把勾选迁移到新键，避免启停一次勾选就丢、看起来像点了没反应
            if (wasSelected) {
                selectedScripts.remove(entry.selectKey());
                for (PySourceSetting.ScriptEntry candidate : PySourceSetting.listScripts()) {
                    if (entry.getPath().equals(candidate.getPath())) {
                        selectedScripts.add(candidate.selectKey());
                        break;
                    }
                }
            }
            Notify.show(getString(target ? R.string.script_toggled_enabled : R.string.script_toggled_disabled,
                    entry.getDisplayName()));
            onChanged();
        } catch (Throwable e) {
            Notify.show(message(e));
            refreshList();
        }
    }

    /** 长按菜单：分享脚本 / 编辑条目 / 删除接口 / 转停用区 / 查看代码 / 加载脚本。 */
    private void entryMenu(PySourceSetting.ScriptEntry entry) {
        LinearLayout rows = new LinearLayout(requireContext());
        rows.setOrientation(LinearLayout.VERTICAL);
        Dialog[] holder = new Dialog[1];
        String[] labels = {
                getString(R.string.script_share),
                getString(R.string.script_edit_entry),
                getString(R.string.script_delete_interface),
                getString(entry.isEnabled() ? R.string.script_to_disabled : R.string.script_to_enabled),
                getString(R.string.script_view_code),
                getString(R.string.script_load_script)};
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            MaterialButton row = menuRow(labels[i]);
            row.setOnClickListener(v -> {
                holder[0].dismiss();
                switch (index) {
                    case 0 -> shareEntry(entry);
                    case 1 -> editEntry(entry);
                    case 2 -> confirmDelete(entry);
                    case 3 -> toggleEntry(entry);
                    case 4 -> viewCode(entry);
                    default -> loadEntry(entry);
                }
            });
            rows.addView(row, i == 0 ? matchWrap() : topMargin(6));
        }
        String title = entry.getDisplayName() + " [" + entry.getType().toLowerCase(Locale.ROOT) + "]";
        holder[0] = LightDialog.create(requireContext(), title, rows);
        holder[0].show();
    }

    private MaterialButton menuRow(String text) {
        MaterialButton button = new MaterialButton(requireContext());
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(13);
        button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        button.setTextColor(ResUtil.colorOnSurface(requireContext()));
        button.setBackgroundTintList(ColorStateList.valueOf(ResUtil.colorSurfaceVariant(requireContext())));
        button.setStrokeColor(ColorStateList.valueOf(ResUtil.colorOutlineVariant(requireContext())));
        button.setStrokeWidth(ResUtil.dp2px(1));
        button.setCornerRadius(ResUtil.dp2px(14));
        button.setMinHeight(ResUtil.dp2px(38));
        button.setMinimumHeight(ResUtil.dp2px(38));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setPadding(ResUtil.dp2px(12), 0, ResUtil.dp2px(12), 0);
        return button;
    }

    /** 条目对应的本地文件：扫描文件本身，或已登记条目的本地副本；远程条目返回 null。 */
    private File entryFile(PySourceSetting.ScriptEntry entry) {
        File direct = new File(entry.getPath());
        if (direct.isFile()) return direct;
        PySourceSetting.Item item = PySourceSetting.findItem(entry.getItemId());
        if (item != null && !item.isUrl()) {
            File copy = new File(new File(PySourceSetting.dir(), item.getId()), item.getFile());
            if (copy.isFile()) return copy;
        }
        return null;
    }

    private void shareEntry(PySourceSetting.ScriptEntry entry) {
        try {
            Intent intent = new Intent(Intent.ACTION_SEND);
            File file = entryFile(entry);
            if (file != null) {
                Uri uri = FileProvider.getUriForFile(requireContext(), requireContext().getPackageName() + ".provider", file);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_STREAM, uri);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                intent.setType("text/plain");
                intent.putExtra(Intent.EXTRA_TEXT, entry.getPath());
            }
            intent.putExtra(Intent.EXTRA_SUBJECT, entry.getDisplayName());
            startActivity(Intent.createChooser(intent, getString(R.string.script_share)));
        } catch (Throwable e) {
            Notify.show(App.get().getString(R.string.script_share_failed, message(e)));
        }
    }

    /** 未登记的扫描文件先导入登记，再返回条目 id（编辑/加载共用）。 */
    private String ensureItemId(PySourceSetting.ScriptEntry entry) {
        if (entry.getItemId() != null) return entry.getItemId();
        PySourceSetting.setScriptEnabled(entry, true);
        for (PySourceSetting.ScriptEntry candidate : PySourceSetting.listScripts()) {
            if (entry.getPath().equals(candidate.getPath()) && candidate.getItemId() != null) return candidate.getItemId();
        }
        return null;
    }

    /** 编辑条目：站点 JSON 全文编辑，校验后保存（照 OK）。 */
    private void editEntry(PySourceSetting.ScriptEntry entry) {
        String itemId;
        try {
            itemId = ensureItemId(entry);
        } catch (Throwable e) {
            Notify.show(message(e));
            return;
        }
        if (itemId == null) {
            Notify.show(message(new IllegalStateException()));
            return;
        }
        String json = PySourceSetting.entryJson(itemId);
        CodeEditorDialog.show(requireContext(), entry.getDisplayName() + " · " + getString(R.string.script_edit_entry), json, text -> {
            try {
                PySourceSetting.applyEntryJson(itemId, text);
                Notify.show(R.string.script_saved);
                onChanged();
                return true;
            } catch (Throwable e) {
                Notify.show(message(e));
                return false;
            }
        });
    }

    /** 查看代码：带行号可编辑，保存写回文件；远程条目保存为本地副本。 */
    private void viewCode(PySourceSetting.ScriptEntry entry) {
        File file = entryFile(entry);
        if (file == null && !PySourceSetting.isHttpUrl(entry.getPath())) {
            Notify.show(R.string.script_code_empty);
            return;
        }
        if (file != null && file.length() > 1024 * 1024) {
            Notify.show(R.string.script_code_too_large);
            return;
        }
        Task.execute(() -> {
            String code;
            try {
                code = file != null ? readAll(new FileInputStream(file))
                        : readAll(new URL(entry.getPath()).openStream());
            } catch (Throwable e) {
                App.post(() -> { if (attached()) Notify.show(message(e)); });
                return;
            }
            String shown = code;
            App.post(() -> {
                if (!attached()) return;
                CodeEditorDialog.show(requireContext(), entry.getDisplayName() + " · " + getString(R.string.script_view_code), shown, text -> {
                    try {
                        if (entry.getItemId() != null) {
                            boolean wasRemote = PySourceSetting.isHttpUrl(entry.getPath());
                            PySourceSetting.saveScriptCode(entry.getItemId(), text);
                            if (wasRemote) Notify.show(R.string.script_code_remote_saved_local);
                        } else if (file != null) {
                            Path.write(file, text.getBytes(StandardCharsets.UTF_8));
                        }
                        Notify.show(R.string.script_saved);
                        onChanged();
                        return true;
                    } catch (Throwable e) {
                        Notify.show(message(e));
                        return false;
                    }
                });
            });
        });
    }

    private String readAll(InputStream input) throws Exception {
        StringBuilder builder = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            char[] buffer = new char[8192];
            int read;
            while ((read = reader.read(buffer)) != -1) {
                builder.append(buffer, 0, read);
                if (builder.length() > 1024 * 1024) throw new IllegalStateException(App.get().getString(R.string.script_code_too_large));
            }
        }
        return builder.toString();
    }

    private void loadEntry(PySourceSetting.ScriptEntry entry) {
        try {
            if ("URL".equals(entry.getType()) && PySourceSetting.isHttpUrl(entry.getPath())) {
                PySourceSetting.setSourceActive(false);
                VodConfig.load(Config.find(entry.getPath(), entry.getDisplayName(), 0), loadCallback(entry.getDisplayName()));
                return;
            }
            if (!entry.isEnabled()) PySourceSetting.setScriptEnabled(entry, true);
            PySourceSetting.setSourceActive(true);
            Notify.show(getString(R.string.script_interface_loaded, entry.getDisplayName()));
            onChanged();
        } catch (Throwable e) {
            Notify.show(message(e));
            refreshList();
        }
    }

    private List<PySourceSetting.ScriptEntry> selectedEntries() {
        List<PySourceSetting.ScriptEntry> entries = new ArrayList<>();
        for (PySourceSetting.ScriptEntry entry : visibleEntries()) {
            if (selectedScripts.contains(entry.selectKey())) entries.add(entry);
        }
        return entries;
    }

    private void batchEnable(boolean enabled) {
        List<PySourceSetting.ScriptEntry> entries = selectedEntries();
        if (entries.isEmpty()) {
            Notify.show(R.string.script_interface_select_first);
            return;
        }
        int count = PySourceSetting.setScriptsEnabled(entries, enabled);
        Notify.show(getString(R.string.script_batch_done, count));
        onChanged();
    }

    /** 批量删除确认：登记和文件一起删（批量“弃”已去掉，停用已够）。 */
    private void confirmBatch() {
        List<PySourceSetting.ScriptEntry> entries = selectedEntries();
        if (entries.isEmpty()) {
            Notify.show(R.string.script_interface_select_first);
            return;
        }
        Dialog[] holder = new Dialog[1];
        holder[0] = LightDialog.create(requireContext(),
                getString(R.string.script_delete_confirm_count, entries.size()), null,
                getString(R.string.script_delete_with_file), view -> {
                    int count = PySourceSetting.deleteScriptsWithFile(entries);
                    selectedScripts.clear();
                    Notify.show(getString(R.string.script_batch_done, count));
                    onChanged();
                    holder[0].dismiss();
                }, getString(R.string.dialog_negative), null);
        holder[0].show();
    }

    private void confirmDelete(PySourceSetting.ScriptEntry entry) {
        Dialog[] holder = new Dialog[1];
        holder[0] = LightDialog.create(requireContext(), getString(R.string.script_delete_confirm, entry.getDisplayName()), null,
                getString(R.string.setting_py_source_delete), view -> {
                    PySourceSetting.deleteScriptWithFile(entry);
                    onChanged();
                    holder[0].dismiss();
                }, getString(R.string.dialog_negative), null);
        holder[0].show();
    }

    // ---------------------------------------------------------------- 接口管理

    private void refreshInterfaces() {
        if (!attached()) return;
        List<PySourceSetting.InterfaceEntry> current = new ArrayList<>();
        List<PySourceSetting.InterfaceEntry> saved = new ArrayList<>();
        for (PySourceSetting.InterfaceEntry entry : PySourceSetting.listInterfaces()) {
            if (!nameMatches(entry.getName(), entry.getDetail())) continue;
            if (entry.isCurrent()) current.add(entry);
            else saved.add(entry);
        }
        if (current.isEmpty() && saved.isEmpty()) {
            listPanel.addView(textView(getString(R.string.script_interface_empty), 13, wallMuted()), topMargin(12));
            return;
        }
        if (!current.isEmpty()) {
            listPanel.addView(sectionTitle(getString(R.string.script_interface_current_zone)), topMargin(12));
            for (PySourceSetting.InterfaceEntry entry : current) listPanel.addView(interfaceRow(entry), topMargin(6));
        }
        if (!saved.isEmpty()) {
            listPanel.addView(sectionTitle(getString(R.string.script_interface_saved, saved.size())), topMargin(12));
            for (PySourceSetting.InterfaceEntry entry : saved) listPanel.addView(interfaceRow(entry), topMargin(6));
        }
    }

    private MaterialTextView sectionTitle(String text) {
        MaterialTextView title = textView(text, 14, wallMuted());
        title.setTypeface(Typeface.DEFAULT_BOLD);
        return title;
    }

    private View interfaceRow(PySourceSetting.InterfaceEntry entry) {
        boolean selected = selectedInterfaces.contains(entry.getId());
        LinearLayout row = cardRow();
        if (selected) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(cardSelected());
            bg.setCornerRadius(ResUtil.dp2px(12));
            bg.setStroke(ResUtil.dp2px(2), deep());
            row.setBackground(bg);
        }
        MaterialTextView dot = textView(entry.isCurrent() ? "●" : "○", 14, entry.isCurrent() ? GREEN : ink());
        dot.setPadding(0, 0, ResUtil.dp2px(8), 0);
        row.addView(dot, wrapWrap());
        LinearLayout texts = new LinearLayout(requireContext());
        texts.setOrientation(LinearLayout.VERTICAL);
        StringBuilder title = new StringBuilder(entry.getName());
        if (entry.isOffline()) title.append(" · ").append(getString(R.string.script_offline_badge));
        if (entry.isProxy()) title.append(" · ").append(getString(R.string.script_proxy_badge));
        MaterialTextView name = textView(title.toString(), 14, ink());
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name, matchWrap());
        MaterialTextView detail = textView(entry.getDetail(), 11, muted());
        detail.setSingleLine(true);
        detail.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(detail, matchWrap());
        if (isAdultInterface(entry)) addAdultBadge(texts);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        String actionText = entry.isCurrent() ? getString(R.string.script_interface_current) + " ✓"
                : getString("SCRIPT".equals(entry.getKind()) || "FOLDER".equals(entry.getKind())
                        ? R.string.script_interface_load : R.string.script_interface_set_current);
        MaterialTextView action = textView(actionText, 12, muted());
        action.setPadding(ResUtil.dp2px(8), ResUtil.dp2px(6), ResUtil.dp2px(2), ResUtil.dp2px(6));
        action.setOnClickListener(v -> {
            if (!entry.isCurrent()) loadInterface(entry, !"SCRIPT".equals(entry.getKind()) && !"FOLDER".equals(entry.getKind()));
        });
        row.addView(action, wrapWrap());
        row.setOnClickListener(v -> {
            boolean wasSelected = selectedInterfaces.contains(entry.getId());
            selectedInterfaces.clear();
            if (!wasSelected) selectedInterfaces.add(entry.getId());
            refreshList();
        });
        row.setOnLongClickListener(v -> {
            interfaceMenu(entry);
            return true;
        });
        return row;
    }

    /** 长按接口：设为当前 / 加载 / 下线·上线 / 别名（原行内小按钮功能保留）。 */
    private void interfaceMenu(PySourceSetting.InterfaceEntry entry) {
        LinearLayout rows = new LinearLayout(requireContext());
        rows.setOrientation(LinearLayout.VERTICAL);
        Dialog[] holder = new Dialog[1];
        String[] labels = {
                getString(R.string.script_interface_set_current),
                getString(R.string.script_interface_load),
                getString(entry.isOffline() ? R.string.script_interface_online : R.string.script_interface_offline),
                getString(R.string.script_interface_alias)};
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            MaterialButton row = menuRow(labels[i]);
            row.setOnClickListener(v -> {
                holder[0].dismiss();
                switch (index) {
                    case 0 -> loadInterface(entry, true);
                    case 1 -> loadInterface(entry, false);
                    case 2 -> {
                        if (entry.isOffline()) {
                            PySourceSetting.setInterfaceOffline(entry.getId(), false);
                            refreshList();
                        } else {
                            offlineInterface(entry);
                        }
                    }
                    default -> aliasDialog(entry);
                }
            });
            rows.addView(row, i == 0 ? matchWrap() : topMargin(6));
        }
        holder[0] = LightDialog.create(requireContext(), entry.getName(), rows);
        holder[0].show();
    }

    private PySourceSetting.InterfaceEntry selectedInterface() {
        for (PySourceSetting.InterfaceEntry entry : PySourceSetting.listInterfaces()) {
            if (selectedInterfaces.contains(entry.getId())) return entry;
        }
        return null;
    }

    private void loadInterface(PySourceSetting.InterfaceEntry entry, boolean setCurrent) {
        try {
            if (entry.isOffline()) PySourceSetting.setInterfaceOffline(entry.getId(), false);
            String previousUrl = VodConfig.getUrl();
            String previousName = VodConfig.getDesc();
            switch (entry.getKind()) {
                case "SCRIPT" -> {
                    if (PySourceSetting.count() == 0) {
                        Notify.show(R.string.script_interface_no_script);
                        return;
                    }
                    if (setCurrent) PySourceSetting.markCurrentInterface(entry.getId(), previousUrl, previousName);
                    PySourceSetting.setSourceActive(true);
                    Notify.show(getString(R.string.script_interface_loaded, entry.getName()));
                    onChanged();
                }
                case "FOLDER" -> {
                    PySourceSetting.setFolderEnabled(new File(entry.getFolderPath()), true);
                    if (setCurrent) PySourceSetting.markCurrentInterface(entry.getId(), previousUrl, previousName);
                    PySourceSetting.setSourceActive(true);
                    Notify.show(getString(R.string.script_interface_loaded, entry.getName()));
                    onChanged();
                }
                default -> {
                    String url = PySourceSetting.interfaceUrl(entry);
                    if (TextUtils.isEmpty(url)) return;
                    if (setCurrent) PySourceSetting.markCurrentInterface(entry.getId(), previousUrl, previousName);
                    PySourceSetting.setSourceActive(false);
                    Config config = Config.find(url, entry.getName(), 0);
                    VodConfig.load(config, loadCallback(entry.getName()));
                    refreshList();
                }
            }
        } catch (Throwable e) {
            Notify.show(message(e));
            refreshList();
        }
    }

    private void offlineInterface(PySourceSetting.InterfaceEntry entry) {
        try {
            boolean wasCurrent = entry.isCurrent();
            PySourceSetting.setInterfaceOffline(entry.getId(), true);
            Notify.show(getString(R.string.script_interface_offline_done, entry.getName()));
            if (wasCurrent && ("SCRIPT".equals(entry.getKind()) || "FOLDER".equals(entry.getKind()))) {
                PySourceSetting.setSourceActive(false);
                onChanged();
                return;
            }
            if (wasCurrent) {
                String previous = PySourceSetting.previousConfigUrl();
                String url = PySourceSetting.interfaceUrl(entry);
                if (!TextUtils.isEmpty(previous) && !previous.equals(url)) {
                    VodConfig.load(Config.find(previous, PySourceSetting.previousConfigName(), 0), new Callback() {
                        @Override public void success() { if (attached()) rebuild(); }
                        @Override public void error(String msg) { if (attached()) refreshList(); }
                    });
                    refreshList();
                    return;
                }
            }
            refreshList();
        } catch (Throwable e) {
            Notify.show(message(e));
            refreshList();
        }
    }

    private void aliasDialog(PySourceSetting.InterfaceEntry entry) {
        TextInputEditText input = input(getString(R.string.script_interface_alias_hint));
        input.setText(entry.getName());
        input.setSelection(input.getText() == null ? 0 : input.getText().length());
        Dialog[] holder = new Dialog[1];
        holder[0] = LightDialog.create(requireContext(), getString(R.string.script_interface_alias), input,
                getString(R.string.dialog_positive), view -> {
                    PySourceSetting.setInterfaceAlias(entry.getId(), text(input));
                    Notify.show(R.string.script_interface_alias_saved);
                    onChanged();
                    holder[0].dismiss();
                }, getString(R.string.dialog_negative), null);
        holder[0].show();
    }

    // ---------------------------------------------------------------- 站点管理

    private void refreshSites() {
        if (!attached()) return;
        if (VodConfig.get().isScriptSource()) refreshScriptSites();
        else refreshConfigSites();
    }

    private void refreshScriptSites() {
        boolean any = false;
        for (PySourceSetting.Item item : PySourceSetting.scriptSiteItems()) {
            if (!nameMatches(item.getDisplayName(), item.getName())) continue;
            boolean enabled = item.isEnabled() && !item.isOffline();
            if (siteFilter == 1 && !enabled) continue;
            if (siteFilter == 2 && enabled) continue;
            LinearLayout row = cardRow();
            LinearLayout texts = new LinearLayout(requireContext());
            texts.setOrientation(LinearLayout.VERTICAL);
            MaterialTextView siteName = textView(item.getDisplayName(), 14, ink());
            siteName.setTypeface(Typeface.DEFAULT_BOLD);
            siteName.setSingleLine(true);
            siteName.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(siteName, matchWrap());
            StringBuilder detail = new StringBuilder(item.getType()).append(" · ")
                    .append(item.isUrl() ? item.getUrl() : item.getFile());
            if (item.isOffline()) detail.append(" · ").append(getString(R.string.script_offline_badge));
            MaterialTextView path = textView(detail.toString(), 11, muted());
            path.setSingleLine(true);
            path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(path, matchWrap());
            if (AdultFilter.isEnabled() && AdultFilter.isAdultSite(item.site())) addAdultBadge(texts);
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.addView(siteSwitch(enabled, checked -> {
                PySourceSetting.setItemEnabled(item.getId(), checked);
                onChanged();
            }), wrapWrap());
            if (siteSort) {
                row.addView(moveButton(true, () -> {
                    PySourceSetting.moveItem(item.getId(), -1);
                    onChanged();
                }), wrapWrap());
                row.addView(moveButton(false, () -> {
                    PySourceSetting.moveItem(item.getId(), 1);
                    onChanged();
                }), wrapWrap());
            }
            listPanel.addView(row, topMargin(6));
            any = true;
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_site_empty), 13, wallMuted()), topMargin(12));
    }

    private void refreshConfigSites() {
        String configUrl = VodConfig.getUrl();
        List<Site> sites = new ArrayList<>(VodConfig.get().getConfigSites());
        boolean any = false;
        for (Site site : sites) {
            if (!nameMatches(site.getName(), site.getKey())) continue;
            boolean disabled = PySourceSetting.isConfigSiteDisabled(configUrl, site.getKey());
            boolean enabled = !disabled && !site.isHide();
            if (siteFilter == 1 && !enabled) continue;
            if (siteFilter == 2 && enabled) continue;
            LinearLayout row = cardRow();
            LinearLayout texts = new LinearLayout(requireContext());
            texts.setOrientation(LinearLayout.VERTICAL);
            MaterialTextView siteName = textView(site.getName(), 14, ink());
            siteName.setTypeface(Typeface.DEFAULT_BOLD);
            siteName.setSingleLine(true);
            siteName.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(siteName, matchWrap());
            StringBuilder detail = new StringBuilder(site.getKey()).append(" · ").append(site.getApi());
            if (site.isHide() && !disabled) detail.append(" · ").append(getString(R.string.script_site_config_hidden));
            MaterialTextView path = textView(detail.toString(), 11, muted());
            path.setSingleLine(true);
            path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(path, matchWrap());
            if (AdultFilter.isEnabled() && AdultFilter.isAdultSite(site)) addAdultBadge(texts);
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.addView(siteSwitch(enabled, checked -> {
                PySourceSetting.setConfigSiteDisabled(configUrl, site.getKey(), !checked);
                site.setHide(checked ? 0 : 1);
                VodConfig.get().refreshHome();
                refreshList();
            }), wrapWrap());
            if (siteSort) {
                row.addView(moveButton(true, () -> moveConfigSite(configUrl, site, -1)), wrapWrap());
                row.addView(moveButton(false, () -> moveConfigSite(configUrl, site, 1)), wrapWrap());
            }
            listPanel.addView(row, topMargin(6));
            any = true;
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_site_empty), 13, wallMuted()), topMargin(12));
    }

    private void moveConfigSite(String configUrl, Site site, int delta) {
        List<String> keys = new ArrayList<>();
        for (Site item : VodConfig.get().getConfigSites()) keys.add(item.getKey());
        PySourceSetting.moveConfigSite(configUrl, keys, site.getKey(), delta);
        PySourceSetting.applyConfigSitePrefs(configUrl, VodConfig.get().getConfigSites());
        VodConfig.get().refreshHome();
        refreshList();
    }

    private MaterialTextView moveButton(boolean up, Runnable action) {
        MaterialTextView button = textView(up ? "↑" : "↓", 14, muted());
        button.setPadding(ResUtil.dp2px(6), ResUtil.dp2px(6), ResUtil.dp2px(2), ResUtil.dp2px(6));
        button.setContentDescription(getString(up ? R.string.script_site_move_up : R.string.script_site_move_down));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private SwitchMaterial siteSwitch(boolean checked, java.util.function.Consumer<Boolean> onChange) {
        SwitchMaterial toggle = new SwitchMaterial(requireContext());
        toggle.setChecked(checked);
        toggle.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        toggle.setTrackTintList(ColorStateList.valueOf(checked ? deep() : glass(ResUtil.colorSurfaceVariant(requireContext()), 0x8C)));
        toggle.setOnCheckedChangeListener((button, value) -> {
            toggle.setTrackTintList(ColorStateList.valueOf(value ? deep() : glass(ResUtil.colorSurfaceVariant(requireContext()), 0x8C)));
            onChange.accept(value);
        });
        return toggle;
    }

    // ---------------------------------------------------------------- 本地化

    /**
     * 本地化待选候选。旧实现只列已登记的远程条目（remoteItems），
     * 当前配置源若是从普通配置入口加载、没在脚本管理里登记过，待选区就是空的；
     * 当前源的站点也从不出现。现在候选 = 当前源（未登记也列出，执行时自动登记）
     * + 已登记远程源/脚本 + 当前源里可下载的站点文件（api/ext/homePage 远程脚本）。
     */
    private static class LocalizeCandidate {
        final String key;
        final String name;
        final String detail;
        final String url;
        final String itemId;
        final boolean site;
        final boolean current;
        final boolean adult;
        final boolean proxy;
        final boolean disabled;

        LocalizeCandidate(String key, String name, String detail, String url, String itemId,
                          boolean site, boolean current, boolean adult, boolean proxy, boolean disabled) {
            this.key = key;
            this.name = name;
            this.detail = detail;
            this.url = url;
            this.itemId = itemId;
            this.site = site;
            this.current = current;
            this.adult = adult;
            this.proxy = proxy;
            this.disabled = disabled;
        }
    }

    private List<LocalizeCandidate> localizeCandidates() {
        List<LocalizeCandidate> candidates = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();
        String currentUrl = VodConfig.getUrl() == null ? "" : VodConfig.getUrl().trim();
        boolean currentIsHttp = PySourceSetting.isHttpUrl(currentUrl);
        // 已登记远程条目（源接口与远程脚本）
        for (PySourceSetting.Item item : PySourceSetting.remoteItems()) {
            boolean current = currentIsHttp && currentUrl.equals(item.getUrl());
            boolean adult = AdultFilter.isEnabled() && (AdultFilter.matches(item.getDisplayName(), item.getName(), item.getUrl())
                    || AdultFilter.isAdultSite(item.site()));
            StringBuilder detail = new StringBuilder(item.getType()).append(" · ").append(item.getUrl());
            if (current) detail.append(" · ").append(getString(R.string.script_localize_current));
            if (item.isProxy()) detail.append(" · ").append(getString(R.string.script_proxy_badge));
            if (!item.isEnabled()) detail.append(" · ").append(getString(R.string.script_disable));
            candidates.add(new LocalizeCandidate("item:" + item.getId(), item.getDisplayName(), detail.toString(),
                    item.getUrl(), item.getId(), false, current, adult, item.isProxy(), !item.isEnabled()));
            seenUrls.add(item.getUrl());
        }
        // 当前正在用的配置源：未登记也必须能选，执行本地化时自动登记
        if (currentIsHttp && !seenUrls.contains(currentUrl)) {
            String name = TextUtils.isEmpty(VodConfig.getDesc()) ? getString(R.string.script_localize_current) : VodConfig.getDesc();
            boolean adult = AdultFilter.isEnabled() && AdultFilter.matches(name, currentUrl);
            candidates.add(0, new LocalizeCandidate("current:" + currentUrl, name,
                    getString(R.string.script_localize_current) + " · " + currentUrl,
                    currentUrl, null, false, true, adult, false, false));
            seenUrls.add(currentUrl);
        }
        // 当前源排待选区最前，一打开本地化页先看到正在用的源
        for (int i = 1; i < candidates.size(); i++) {
            if (candidates.get(i).current) {
                candidates.add(0, candidates.remove(i));
                break;
            }
        }
        // 当前源站点：api/ext/homePage 是可下载远程文件的才列（csp_ 内置蜘蛛无文件可下，
        // 其依赖已随整源本地化一起下载）；按地址去重，成人站点只红色标注不隐藏
        for (Site site : VodConfig.get().getConfigSites()) {
            String url = siteLocalizeUrl(site);
            if (TextUtils.isEmpty(url) || seenUrls.contains(url)) continue;
            seenUrls.add(url);
            boolean adult = AdultFilter.isEnabled() && (AdultFilter.isAdultSite(site)
                    || AdultFilter.matches(site.getName(), site.getKey(), url));
            candidates.add(new LocalizeCandidate("site:" + site.getKey() + "|" + url,
                    TextUtils.isEmpty(site.getName()) ? site.getKey() : site.getName(),
                    getString(R.string.script_localize_site) + " · " + url,
                    url, null, true, false, adult, false, false));
        }
        return candidates;
    }

    /** 站点可本地化的远程文件地址：优先 api 脚本，其次 homePage，再 ext 文件；没有返回空。 */
    private String siteLocalizeUrl(Site site) {
        if (isDownloadableFileUrl(site.getApi())) return site.getApi().trim();
        if (isRemoteHttpUrl(site.getHomePage())) return site.getHomePage().trim();
        if (isDownloadableFileUrl(site.getExt())) return site.getExt().trim();
        return "";
    }

    private boolean isRemoteHttpUrl(String value) {
        if (!PySourceSetting.isHttpUrl(value)) return false;
        // 本地服务器转换出的 127.0.0.1 地址不是远程文件，不列入待选
        String host = android.net.Uri.parse(value.trim()).getHost();
        return !"127.0.0.1".equals(host) && !"localhost".equalsIgnoreCase(host);
    }

    private boolean isDownloadableFileUrl(String value) {
        if (!isRemoteHttpUrl(value)) return false;
        String path = value.trim().toLowerCase(Locale.ROOT);
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        return path.endsWith(".py") || path.endsWith(".js") || path.endsWith(".html") || path.endsWith(".htm")
                || path.endsWith(".json") || path.endsWith(".txt") || path.endsWith(".zip");
    }

    private List<LocalizeCandidate> visibleLocalizeCandidates() {
        List<LocalizeCandidate> visible = new ArrayList<>();
        for (LocalizeCandidate candidate : localizeCandidates()) {
            if (nameMatches(candidate.name, candidate.detail, candidate.url)) visible.add(candidate);
        }
        return visible;
    }

    private void refreshLocalize() {
        if (!attached()) return;
        // 下载区：队列任务（进度/网速/排序/移除）
        List<Localizer.Task> tasks = Localizer.tasks();
        if (!tasks.isEmpty()) {
            listPanel.addView(sectionTitle(getString(R.string.script_localize_queue)), topMargin(12));
            for (Localizer.Task task : tasks) listPanel.addView(localizeTaskRow(task), topMargin(6));
        }
        List<LocalizeCandidate> candidates = visibleLocalizeCandidates();
        int sourceCount = 0;
        int siteCount = 0;
        for (LocalizeCandidate candidate : candidates) {
            if (candidate.site) siteCount++; else sourceCount++;
        }
        boolean any = false;
        boolean siteTitleShown = false;
        listPanel.addView(sectionTitle(getString(R.string.script_localize_zone) + " · " + sourceCount), topMargin(12));
        for (LocalizeCandidate candidate : candidates) {
            if (candidate.site && !siteTitleShown) {
                listPanel.addView(sectionTitle(getString(R.string.script_localize_sites_zone, siteCount)), topMargin(12));
                siteTitleShown = true;
            }
            boolean selected = selectedLocalize.contains(candidate.key);
            LinearLayout row = cardRow();
            if (selected) {
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(cardSelected());
                bg.setCornerRadius(ResUtil.dp2px(12));
                bg.setStroke(ResUtil.dp2px(2), deep());
                row.setBackground(bg);
            }
            MaterialTextView dot = textView(selected ? "☑" : "☐", 20, selected ? GREEN : ink());
            dot.setGravity(Gravity.CENTER);
            dot.setMinWidth(ResUtil.dp2px(44));
            dot.setMinHeight(ResUtil.dp2px(44));
            dot.setContentDescription(getString(R.string.script_select_for_batch));
            row.addView(dot, wrapWrap());
            LinearLayout texts = new LinearLayout(requireContext());
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setClickable(false);
            texts.setFocusable(false);
            MaterialTextView name = textView(candidate.name, 14, ink());
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(name, matchWrap());
            MaterialTextView path = textView(candidate.detail, 11, muted());
            path.setSingleLine(true);
            path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(path, matchWrap());
            if (candidate.adult) addAdultBadge(texts);
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            MaterialButton localize = batchChip(getString(R.string.script_localize_one),
                    v -> executeLocalize(List.of(candidate.key)));
            LinearLayout.LayoutParams localizeParams = wrapWrap();
            localizeParams.leftMargin = ResUtil.dp2px(6);
            row.addView(localize, localizeParams);
            // 点行任意处（含勾选框）切换勾选；行内「本地化」按钮单独执行这一条
            row.setOnClickListener(v -> {
                if (!selectedLocalize.remove(candidate.key)) selectedLocalize.add(candidate.key);
                refreshList();
            });
            listPanel.addView(row, topMargin(6));
            any = true;
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_localize_empty), 13, wallMuted()), topMargin(12));
        // 已本地化包：完整性状态（manifest/config 现算）+ 设为当前/更新/体检/
        // 报告/导出/复制路径/回滚/删除；成人红标保留，不绕过屏蔽
        List<PySourceSetting.Item> packages = PySourceSetting.localizedItems();
        if (!packages.isEmpty()) {
            listPanel.addView(sectionTitle(getString(R.string.script_localize_local_packages)), topMargin(12));
            for (PySourceSetting.Item item : packages) {
                File packageDir = PySourceSetting.localizedPackageDir(item.getId());
                Localizer.Report report = packageDir == null ? null : Localizer.report(packageDir);
                boolean current = PySourceSetting.isLocalizedCurrent(item.getId());
                LinearLayout row = new LinearLayout(requireContext());
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(ResUtil.dp2px(10), ResUtil.dp2px(8), ResUtil.dp2px(10), ResUtil.dp2px(8));
                GradientDrawable rowBg = new GradientDrawable();
                rowBg.setColor(card());
                rowBg.setCornerRadius(ResUtil.dp2px(12));
                rowBg.setStroke(ResUtil.dp2px(1), stroke());
                row.setBackground(rowBg);
                MaterialTextView name = textView(item.getDisplayName()
                        + (current ? " · " + getString(R.string.script_localize_is_current) : ""), 14, ink());
                name.setTypeface(Typeface.DEFAULT_BOLD);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(name, matchWrap());
                if (report != null) {
                    MaterialTextView status = textView(report.summary, 12,
                            report.complete ? GREEN : ADULT_RED);
                    status.setSingleLine(true);
                    status.setEllipsize(TextUtils.TruncateAt.END);
                    row.addView(status, matchWrap());
                }
                MaterialTextView path = textView(item.getLocalPath(), 11, muted());
                path.setSingleLine(true);
                path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                row.addView(path, matchWrap());
                if (AdultFilter.isEnabled() && AdultFilter.matches(item.getDisplayName(), item.getName(), item.getOrigin())) {
                    addAdultBadge(row);
                }
                LinearLayout actions = new LinearLayout(requireContext());
                actions.setOrientation(LinearLayout.HORIZONTAL);
                MaterialButton enable = chip(current
                        ? getString(R.string.script_localize_is_current)
                        : getString(R.string.script_localize_set_current), current);
                enable.setEnabled(!current);
                enable.setOnClickListener(v -> setLocalizedCurrent(item));
                actions.addView(enable, wrapWrap());
                // 该包有操作进行中（更新排队/运行、体检/导出/回滚/删除持锁）
                // 时禁用更新/体检/导出/回滚/删除，引擎互斥锁再兜底拒绝
                boolean busy = packageDir != null && Localizer.isPackageBusy(packageDir);
                if (!busy && !TextUtils.isEmpty(item.getOrigin())) {
                    for (Localizer.Task task : tasks) {
                        if (item.getOrigin().equals(task.url) && task.state != Localizer.State.DONE
                                && task.state != Localizer.State.FAILED) { busy = true; break; }
                    }
                }
                MaterialButton update = chip(getString(R.string.script_localize_update), false);
                update.setEnabled(!busy);
                update.setOnClickListener(v -> {
                    if (!TextUtils.isEmpty(item.getOrigin())) {
                        // 传登记包目录：改别名后更新仍命中同一个包
                        Localizer.enqueue(item.getDisplayName(), item.getOrigin(), item.isProxy(),
                                packageDir == null ? null : packageDir.getAbsolutePath());
                        Notify.show(getString(R.string.script_localize_queued_done, 1));
                        refreshList();
                    }
                });
                actions.addView(update, chipParams());
                MaterialButton check = chip(getString(R.string.script_localize_check), false);
                check.setEnabled(!busy);
                check.setOnClickListener(v -> checkLocalized(item.getId()));
                actions.addView(check, chipParams());
                MaterialButton reportButton = chip(getString(R.string.script_localize_report), false);
                reportButton.setOnClickListener(v -> showLocalizeReport(item));
                actions.addView(reportButton, chipParams());
                MaterialButton export = chip(getString(R.string.script_localize_export), false);
                export.setEnabled(!busy);
                export.setOnClickListener(v -> exportLocalized(item));
                actions.addView(export, chipParams());
                MaterialButton copy = chip(getString(R.string.script_localize_copy_path), false);
                copy.setOnClickListener(v -> copyPackagePath(item));
                actions.addView(copy, chipParams());
                if (packageDir != null && Localizer.hasBackup(packageDir)) {
                    MaterialButton rollback = chip(getString(R.string.script_localize_rollback), false);
                    rollback.setEnabled(!busy);
                    rollback.setOnClickListener(v -> confirmRollback(item));
                    actions.addView(rollback, chipParams());
                }
                MaterialButton delete = chip(getString(R.string.script_localize_delete), false);
                delete.setEnabled(!busy);
                delete.setOnClickListener(v -> confirmDeleteLocalized(item));
                actions.addView(delete, chipParams());
                LinearLayout.LayoutParams actionsParams = matchWrap();
                actionsParams.topMargin = ResUtil.dp2px(6);
                row.addView(scrollRow(actions), actionsParams);
                // 点行打开完整性报告（按钮各自消费点击）
                row.setOnClickListener(v -> showLocalizeReport(item));
                listPanel.addView(row, topMargin(6));
            }
        }
        LinearLayout note = new LinearLayout(requireContext());
        note.setOrientation(LinearLayout.VERTICAL);
        note.setPadding(ResUtil.dp2px(12), ResUtil.dp2px(10), ResUtil.dp2px(12), ResUtil.dp2px(10));
        GradientDrawable noteBg = new GradientDrawable();
        noteBg.setColor(card());
        noteBg.setCornerRadius(ResUtil.dp2px(12));
        noteBg.setStroke(ResUtil.dp2px(1), stroke());
        note.setBackground(noteBg);
        MaterialTextView noteTitle = textView(getString(R.string.script_localize_note_title), 13, ink());
        noteTitle.setTypeface(Typeface.DEFAULT_BOLD);
        note.addView(noteTitle, matchWrap());
        note.addView(textView(getString(R.string.script_localize_hint), 12, muted()), topMargin(4));
        listPanel.addView(note, topMargin(10));
    }

    private View localizeTaskRow(Localizer.Task task) {
        LinearLayout row = cardRow();
        LinearLayout texts = new LinearLayout(requireContext());
        texts.setOrientation(LinearLayout.VERTICAL);
        MaterialTextView name = textView(task.name + " · " + localizeStateText(task.state), 14, ink());
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name, matchWrap());
        StringBuilder detail = new StringBuilder(getString(R.string.script_localize_progress,
                task.doneFiles, task.totalFiles, formatBytes(task.doneBytes), formatBytes(task.speedBps)));
        if (task.reused > 0) detail.append(" · ").append(getString(R.string.script_localize_reused, task.reused));
        if (task.missing > 0) detail.append(" · ").append(getString(R.string.script_localize_missing, task.missing));
        if (!TextUtils.isEmpty(task.message)) detail.append(" · ").append(task.message);
        MaterialTextView progress = textView(detail.toString(), 11, muted());
        progress.setSingleLine(true);
        progress.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(progress, matchWrap());
        if (AdultFilter.isEnabled() && AdultFilter.matches(task.name, task.url)) addAdultBadge(texts);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (task.state == Localizer.State.QUEUED || task.state == Localizer.State.PAUSED) {
            row.addView(moveButton(true, () -> { Localizer.move(task.id, -1); refreshList(); }), wrapWrap());
            row.addView(moveButton(false, () -> { Localizer.move(task.id, 1); refreshList(); }), wrapWrap());
        }
        if (task.state != Localizer.State.RUNNING) {
            MaterialTextView remove = textView("✕", 14, muted());
            remove.setPadding(ResUtil.dp2px(8), ResUtil.dp2px(6), ResUtil.dp2px(2), ResUtil.dp2px(6));
            remove.setOnClickListener(v -> { Localizer.remove(task.id); refreshList(); });
            row.addView(remove, wrapWrap());
        }
        return row;
    }

    private String localizeStateText(Localizer.State state) {
        return switch (state) {
            case QUEUED -> getString(R.string.script_localize_state_queued);
            case RUNNING -> getString(R.string.script_localize_state_running);
            case PAUSED -> getString(R.string.script_localize_state_paused);
            case DONE -> getString(R.string.script_localize_state_done);
            case FAILED -> getString(R.string.script_localize_state_failed);
        };
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1fKB", bytes / 1024f);
        return String.format(Locale.ROOT, "%.1fMB", bytes / 1024f / 1024f);
    }

    private void checkLocalized(String id) {
        boolean wasCurrent = PySourceSetting.isLocalizedCurrent(id);
        setLocalizeStatus(getString(R.string.script_localize_doing));
        Task.execute(() -> {
            try {
                Localizer.RepairResult result = PySourceSetting.checkLocalized(id);
                App.post(() -> {
                    // 体检补全改了当前包文件：页面已销毁也重新加载，UI 才丢弃
                    if (wasCurrent && result.repaired > 0) {
                        PySourceSetting.Item current = PySourceSetting.findItem(id);
                        if (current != null) reloadLocalizedCurrent(current);
                    }
                    if (!attached()) return;
                    setLocalizeStatus("");
                    refreshList();
                    if (result.remaining > 0) {
                        Notify.show(getString(R.string.script_localize_check_done_remaining,
                                result.repaired, result.remaining));
                        PySourceSetting.Item item = PySourceSetting.findItem(id);
                        textDialog(getString(R.string.script_localize_check_remaining_title),
                                String.join("\n", result.remainingLines),
                                getString(R.string.script_localize_view_report),
                                item == null ? null : () -> showLocalizeReport(item),
                                getString(R.string.dialog_negative), null);
                    } else {
                        Notify.show(getString(R.string.script_localize_check_done, result.repaired));
                    }
                });
            } catch (Throwable e) {
                App.post(() -> {
                    if (!attached()) return;
                    setLocalizeStatus("");
                    Notify.show(getString(R.string.script_localize_failed, message(e)));
                });
            }
        });
    }

    /** 当前包内容已更新/回滚/补全：重新加载当前接口，旧站点/jar 不残留。 */
    private void reloadLocalizedCurrent(PySourceSetting.Item item) {
        Notify.show(R.string.script_localize_reloaded_current);
        setLocalizedCurrent(item);
    }

    /** 已本地化包设为当前：走接口管理的加载路径，站点管理随之显示本地包站点。 */
    private void setLocalizedCurrent(PySourceSetting.Item item) {
        for (PySourceSetting.InterfaceEntry entry : PySourceSetting.listInterfaces()) {
            if (item.getId().equals(entry.getItemId())) {
                loadInterface(entry, true);
                return;
            }
        }
        if (attached()) Notify.show(message(new IllegalStateException()));
    }

    /** 完整性报告弹窗：后台深扫包内 JSON，迟到回调在页面销毁后丢弃。 */
    private void showLocalizeReport(PySourceSetting.Item item) {
        File packageDir = PySourceSetting.localizedPackageDir(item.getId());
        if (packageDir == null) return;
        Task.execute(() -> {
            Localizer.Report report = Localizer.report(packageDir, true);
            App.post(() -> {
                if (!attached()) return;
                textDialog(item.getDisplayName() + " · " + getString(R.string.script_localize_report),
                        String.join("\n", report.lines),
                        getString(R.string.dialog_positive), null, null, null);
            });
        });
    }

    /** 导出整包 zip 到 Download/影视/导出/ 并调系统分享（FileProvider 授权）。 */
    private void exportLocalized(PySourceSetting.Item item) {
        setLocalizeStatus(getString(R.string.script_localize_doing));
        Task.execute(() -> {
            try {
                File zip = PySourceSetting.exportLocalized(item.getId());
                App.post(() -> {
                    if (!attached()) return;
                    setLocalizeStatus("");
                    Notify.show(getString(R.string.script_localize_export_done, zip.getAbsolutePath()));
                    try {
                        Intent intent = new Intent(Intent.ACTION_SEND);
                        Uri uri = FileProvider.getUriForFile(requireContext(),
                                requireContext().getPackageName() + ".provider", zip);
                        intent.setType("application/zip");
                        intent.putExtra(Intent.EXTRA_STREAM, uri);
                        intent.putExtra(Intent.EXTRA_SUBJECT, item.getDisplayName());
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(intent,
                                getString(R.string.script_localize_share_title)));
                    } catch (Throwable e) {
                        Notify.show(message(e));
                    }
                });
            } catch (Throwable e) {
                App.post(() -> {
                    if (!attached()) return;
                    setLocalizeStatus("");
                    Notify.show(message(e));
                });
            }
        });
    }

    private void copyPackagePath(PySourceSetting.Item item) {
        File packageDir = PySourceSetting.localizedPackageDir(item.getId());
        String path = packageDir == null ? item.getLocalPath() : packageDir.getAbsolutePath();
        ClipboardManager manager = (ClipboardManager) requireContext()
                .getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager != null) {
            manager.setPrimaryClip(ClipData.newPlainText(
                    getString(R.string.script_localize_copy_path), path));
            Notify.show(R.string.script_localize_path_copied);
        }
    }

    private void confirmRollback(PySourceSetting.Item item) {
        textDialog(getString(R.string.script_localize_rollback),
                getString(R.string.script_localize_rollback_confirm, item.getDisplayName()),
                getString(R.string.dialog_positive), () -> {
                    boolean wasCurrent = PySourceSetting.isLocalizedCurrent(item.getId());
                    Task.execute(() -> {
                    try {
                        PySourceSetting.rollbackLocalized(item.getId());
                        App.post(() -> {
                            if (attached()) {
                                Notify.show(R.string.script_localize_rollback_done);
                                refreshList();
                            }
                            // 回滚的是当前包：页面已销毁也重新加载，首页切回上一版
                            if (wasCurrent) reloadLocalizedCurrent(item);
                        });
                    } catch (Throwable e) {
                        App.post(() -> {
                            if (attached()) Notify.show(message(e));
                        });
                    }
                    });
                }, getString(R.string.dialog_negative), null);
    }

    private void confirmDeleteLocalized(PySourceSetting.Item item) {
        boolean current = PySourceSetting.isLocalizedCurrent(item.getId());
        String body = getString(R.string.script_localize_delete_confirm, item.getDisplayName());
        if (current) body = body + "\n\n" + getString(R.string.script_localize_delete_current_warning);
        textDialog(getString(R.string.script_localize_delete), body,
                getString(R.string.dialog_positive), () -> {
                    boolean wasCurrent = PySourceSetting.isLocalizedCurrent(item.getId());
                    String deletedUrl = TextUtils.isEmpty(item.getLocalPath())
                            ? "" : "file://" + item.getLocalPath();
                    Task.execute(() -> {
                        try {
                            // 只删该条目登记与它自己的包目录/备份，守卫在引擎层；
                            // currentInterfaceId 清理在 PySourceSetting.delete
                            PySourceSetting.delete(item.getId());
                            App.post(() -> {
                                if (attached()) Notify.show(R.string.script_localize_delete_done);
                                // 删的是当前包：页面已销毁也切走已删 config，不留死源
                                if (wasCurrent) switchAwayFromDeleted(deletedUrl);
                                else onChanged();
                            });
                        } catch (Throwable e) {
                            App.post(() -> {
                                if (attached()) Notify.show(message(e));
                            });
                        }
                    });
                }, getString(R.string.dialog_negative), null);
    }

    /**
     * 删除当前包后切走：删掉指向已删包的 config 记录，优先回上一个配置，
     * 否则用最近的其它配置；一个都没有则清为空配置（重启不再读已删文件）。
     */
    private void switchAwayFromDeleted(String deletedUrl) {
        try {
            if (!TextUtils.isEmpty(deletedUrl)) Config.delete(deletedUrl, 0);
            String previous = PySourceSetting.previousConfigUrl();
            Config target = !TextUtils.isEmpty(previous) && !previous.equals(deletedUrl)
                    ? Config.find(previous, PySourceSetting.previousConfigName(), 0)
                    : Config.vod();
            if (TextUtils.isEmpty(target.getUrl()) || target.getUrl().equals(deletedUrl)) {
                VodConfig.get().clear().config(target);
                PySourceSetting.setSourceActive(false);
                onChanged();
                return;
            }
            PySourceSetting.setSourceActive(false);
            VodConfig.load(target, loadCallback(target.getDesc()));
            refreshList();
        } catch (Throwable e) {
            Notify.show(message(e));
            onChanged();
        }
    }

    /** 主题面文本弹窗（LightDialog 随主程序主题，不硬编码黑底），长文可滚动。 */
    private void textDialog(String title, String body, String positive, Runnable onPositive,
                            String negative, Runnable onNegative) {
        if (!attached()) return;
        MaterialTextView text = new MaterialTextView(requireContext());
        text.setText(body);
        text.setTextSize(13);
        text.setTextColor(ResUtil.colorOnSurface(requireContext()));
        text.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(requireContext());
        scroll.addView(text, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Dialog[] holder = new Dialog[1];
        holder[0] = LightDialog.create(requireContext(), title, scroll,
                positive, view -> {
                    holder[0].dismiss();
                    if (onPositive != null) onPositive.run();
                },
                negative, view -> {
                    holder[0].dismiss();
                    if (onNegative != null) onNegative.run();
                });
        holder[0].show();
    }

    private LinearLayout.LayoutParams chipParams() {
        LinearLayout.LayoutParams params = wrapWrap();
        params.leftMargin = ResUtil.dp2px(6);
        return params;
    }

    private void localizeSettingsDialog() {
        Localizer.Settings settings = Localizer.settings();
        LinearLayout form = new LinearLayout(requireContext());
        form.setOrientation(LinearLayout.VERTICAL);
        TextInputEditText path = input(getString(R.string.script_localize_path));
        path.setText(settings.path);
        form.addView(path, matchWrap());
        TextInputEditText threads = input(getString(R.string.script_localize_threads));
        threads.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        threads.setText(String.valueOf(settings.threads));
        form.addView(threads, topMargin(4));
        TextInputEditText speed = input(getString(R.string.script_localize_speed));
        speed.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        speed.setText(String.valueOf(settings.speedKbps));
        form.addView(speed, topMargin(4));
        TextInputEditText retries = input(getString(R.string.script_localize_retries));
        retries.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        retries.setText(String.valueOf(settings.retries));
        form.addView(retries, topMargin(4));
        Dialog[] holder = new Dialog[1];
        holder[0] = LightDialog.create(requireContext(), getString(R.string.script_localize_settings), form,
                getString(R.string.dialog_positive), view -> {
                    Localizer.Settings updated = new Localizer.Settings();
                    updated.path = text(path);
                    updated.threads = parseInt(text(threads), settings.threads);
                    updated.speedKbps = parseInt(text(speed), settings.speedKbps);
                    updated.retries = parseInt(text(retries), settings.retries);
                    Localizer.saveSettings(updated);
                    Notify.show(R.string.script_saved);
                    holder[0].dismiss();
                }, getString(R.string.dialog_negative), null);
        holder[0].show();
    }

    private int parseInt(String value, int fallback) {
        try { return Integer.parseInt(value); } catch (Throwable e) { return fallback; }
    }

    /**
     * 执行本地化：源级 URL 型入整包队列，远程脚本后台下载登记，
     * 站点文件按单文件下载。未登记的当前源/站点先自动登记再执行。
     */
    private void executeLocalize(List<String> keys) {
        if (keys.isEmpty()) {
            Notify.show(R.string.script_interface_select_first);
            return;
        }
        java.util.Map<String, LocalizeCandidate> byKey = new java.util.HashMap<>();
        for (LocalizeCandidate candidate : localizeCandidates()) byKey.put(candidate.key, candidate);
        int queued = 0;
        List<String> scriptIds = new ArrayList<>();
        List<String> fileIds = new ArrayList<>();
        for (String key : keys) {
            LocalizeCandidate candidate = byKey.get(key);
            if (candidate == null) continue;
            PySourceSetting.Item item;
            try {
                item = candidate.itemId != null ? PySourceSetting.findItem(candidate.itemId)
                        : PySourceSetting.addUrl(candidate.name, candidate.url, candidate.proxy);
            } catch (Throwable e) {
                Notify.show(message(e));
                continue;
            }
            if (item == null || !item.isUrl()) continue;
            if (candidate.site) {
                fileIds.add(item.getId());
            } else if ("URL".equals(item.getType())) {
                Localizer.enqueue(item.getDisplayName(), item.getUrl(), item.isProxy());
                queued++;
            } else {
                scriptIds.add(item.getId());
            }
        }
        selectedLocalize.clear();
        if (queued > 0) Notify.show(getString(R.string.script_localize_queued_done, queued));
        if (!scriptIds.isEmpty() || !fileIds.isEmpty()) {
            setLocalizeStatus(getString(R.string.script_localize_doing));
            Task.execute(() -> {
                int count = 0;
                String error = null;
                for (String id : scriptIds) {
                    try { count += PySourceSetting.localize(id); }
                    catch (Throwable e) { if (error == null) error = message(e); }
                }
                for (String id : fileIds) {
                    try { count += PySourceSetting.localizeFile(id); }
                    catch (Throwable e) { if (error == null) error = message(e); }
                }
                int total = count;
                String failure = error;
                App.post(() -> {
                    if (!attached()) return;
                    setLocalizeStatus("");
                    if (total > 0) Notify.show(getString(R.string.script_localize_done, total));
                    if (failure != null) Notify.show(getString(R.string.script_localize_failed, failure));
                    onChanged();
                });
            });
        } else {
            refreshList();
        }
    }

    private void localizeNew(String name, String url, boolean proxy) {
        if (TextUtils.isEmpty(url)) {
            Notify.show(R.string.script_interface_select_first);
            return;
        }
        try {
            PySourceSetting.Item item = PySourceSetting.addUrl(name, url, proxy);
            localizeFormVisible = false;
            buildToolbar();
            executeLocalize(List.of("item:" + item.getId()));
        } catch (Throwable e) {
            Notify.show(message(e));
        }
    }

    private void setLocalizeStatus(String text) {
        if (attached() && localizeStatus != null) localizeStatus.setText(text);
    }

    // ---------------------------------------------------------------- 共用

    /**
     * 本地变更只重扫脚本站点并刷新界面，不清配置源、不联网重拉：
     * 弱网/断网时启停、开关、排序也不会把已加载的配置站点清成空。
     * 真正换接口仍走 VodConfig.load（用户主动加载）。
     */
    private void onChanged() {
        if (!attached()) return;
        VodConfig.get().refreshScriptSites();
        rebuild();
    }

    /** 加载回调：对话框已关闭时不再触 UI/资源（getString 会因未 attach 崩溃）。 */
    private Callback loadCallback(String name) {
        return new Callback() {
            @Override public void success() {
                if (!attached()) return;
                Notify.show(getString(R.string.script_interface_loaded, name));
                rebuild();
            }
            @Override public void error(String msg) {
                if (!attached()) return;
                Notify.show(TextUtils.isEmpty(msg) ? message(new IllegalStateException()) : msg);
                refreshList();
            }
        };
    }

    /** 成人标注独立一行，不拼进会被省略号截掉的详情行。 */
    private void addAdultBadge(LinearLayout texts) {
        MaterialTextView badge = textView(getString(R.string.script_adult_badge), 11, ADULT_RED);
        badge.setSingleLine(true);
        texts.addView(badge, matchWrap());
    }

    private boolean isAdultInterface(PySourceSetting.InterfaceEntry entry) {
        if (!AdultFilter.isEnabled()) return false;
        if (AdultFilter.matches(entry.getName(), entry.getDetail())) return true;
        PySourceSetting.Item item = PySourceSetting.findItem(entry.getItemId());
        if (item != null && (AdultFilter.matches(item.getDisplayName(), item.getName(), item.getUrl())
                || AdultFilter.isAdultSite(item.site()))) return true;
        if ("SCRIPT".equals(entry.getKind()) || "FOLDER".equals(entry.getKind())) {
            for (PySourceSetting.ScriptEntry script : PySourceSetting.listScripts()) {
                if ("FOLDER".equals(entry.getKind()) && entry.getFolderPath() != null
                        && !script.getPath().startsWith(entry.getFolderPath())) continue;
                if (AdultFilter.matches(script.getName(), script.getPath())) return true;
            }
        }
        return false;
    }

    private LinearLayout cardRow() {
        if (!attached()) return new LinearLayout(App.get());
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ResUtil.dp2px(10), ResUtil.dp2px(8), ResUtil.dp2px(10), ResUtil.dp2px(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(card());
        bg.setCornerRadius(ResUtil.dp2px(12));
        bg.setStroke(ResUtil.dp2px(1), stroke());
        row.setBackground(bg);
        return row;
    }

    /** 标签行自动换行排布：所有标签完整显示，不横向截断。 */
    private View scrollRow(LinearLayout content) {
        FlowLayout flow = new FlowLayout(requireContext());
        while (content.getChildCount() > 0) {
            View child = content.getChildAt(0);
            content.removeViewAt(0);
            flow.addView(child);
        }
        return flow;
    }

    private static class FlowLayout extends ViewGroup {
        FlowLayout(android.content.Context context) {
            super(context);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int available = width - getPaddingLeft() - getPaddingRight();
            int x = 0;
            int y = 0;
            int rowHeight = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                MarginLayoutParams params = (MarginLayoutParams) child.getLayoutParams();
                measureChildWithMargins(child, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST), 0,
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), 0);
                int childWidth = child.getMeasuredWidth() + params.leftMargin + params.rightMargin;
                int childHeight = child.getMeasuredHeight() + params.topMargin + params.bottomMargin;
                if (x > 0 && x + childWidth > available) {
                    x = 0;
                    y += rowHeight + ResUtil.dp2px(6);
                    rowHeight = 0;
                }
                x += childWidth;
                rowHeight = Math.max(rowHeight, childHeight);
            }
            setMeasuredDimension(width, resolveSize(y + rowHeight + getPaddingTop() + getPaddingBottom(), heightMeasureSpec));
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            int available = right - left - getPaddingLeft() - getPaddingRight();
            int x = getPaddingLeft();
            int y = getPaddingTop();
            int rowHeight = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                MarginLayoutParams params = (MarginLayoutParams) child.getLayoutParams();
                int childWidth = child.getMeasuredWidth() + params.leftMargin + params.rightMargin;
                int childHeight = child.getMeasuredHeight() + params.topMargin + params.bottomMargin;
                if (x > getPaddingLeft() && x - getPaddingLeft() + childWidth > available) {
                    x = getPaddingLeft();
                    y += rowHeight + ResUtil.dp2px(6);
                    rowHeight = 0;
                }
                int childLeft = x + params.leftMargin;
                int childTop = y + params.topMargin;
                child.layout(childLeft, childTop, childLeft + child.getMeasuredWidth(), childTop + child.getMeasuredHeight());
                x += childWidth;
                rowHeight = Math.max(rowHeight, childHeight);
            }
        }

        @Override
        public LayoutParams generateLayoutParams(android.util.AttributeSet attrs) {
            return new MarginLayoutParams(getContext(), attrs);
        }

        @Override
        protected LayoutParams generateLayoutParams(LayoutParams params) {
            return new MarginLayoutParams(params);
        }

        @Override
        protected LayoutParams generateDefaultLayoutParams() {
            return new MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        }
    }

    private MaterialButton chip(String text, boolean selected) {
        MaterialButton button = new MaterialButton(requireContext());
        button.setAllCaps(false);
        button.setText(text);
        button.setSingleLine(true);
        button.setMaxLines(1);
        button.setTextSize(12);
        button.setIncludeFontPadding(false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(ResUtil.dp2px(9), 0, ResUtil.dp2px(9), 0);
        button.setCornerRadius(ResUtil.dp2px(14));
        button.setMinHeight(ResUtil.dp2px(28));
        button.setMinimumHeight(ResUtil.dp2px(28));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        if (selected) {
            button.setBackgroundTintList(ColorStateList.valueOf(deep()));
            button.setTextColor(ResUtil.colorOnPrimary(requireContext()));
            button.setTypeface(Typeface.DEFAULT_BOLD);
            button.setStrokeWidth(0);
        } else {
            button.setBackgroundTintList(ColorStateList.valueOf(card()));
            button.setTextColor(ink());
            button.setStrokeColor(ColorStateList.valueOf(stroke()));
            button.setStrokeWidth(ResUtil.dp2px(1));
        }
        return button;
    }

    private TextInputEditText input(String hint) {
        TextInputEditText input = new TextInputEditText(requireContext());
        input.setHint(hint);
        input.setSingleLine(true);
        input.setTextSize(14);
        input.setTextColor(ResUtil.colorOnSurface(requireContext()));
        return input;
    }

    /** 壁纸上表单输入框：白字、白70 提示（同主程序首页壁纸上文字）。 */
    private TextInputEditText inputOnPurple(String hint) {
        TextInputEditText input = input(hint);
        input.setTextColor(wallInk());
        input.setHintTextColor(wallMuted());
        return input;
    }

    private MaterialTextView textView(String text, int sizeSp, int color) {
        MaterialTextView view = new MaterialTextView(requireContext());
        view.setText(text);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        return view;
    }

    private String text(TextInputEditText input) {
        return input.getText() == null ? "" : input.getText().toString().trim();
    }

    private String message(Throwable e) {
        if (!TextUtils.isEmpty(e.getMessage())) return e.getMessage();
        return attached() ? getString(R.string.setting_py_source_save_failed) : "";
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams wrapWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams topMargin(int dp) {
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = ResUtil.dp2px(dp);
        return params;
    }
}
