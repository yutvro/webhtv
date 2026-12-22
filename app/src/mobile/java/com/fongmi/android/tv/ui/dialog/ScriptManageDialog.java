package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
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
import android.widget.CheckBox;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;
import androidx.core.content.FileProvider;
import androidx.fragment.app.Fragment;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.setting.AdultFilter;
import com.fongmi.android.tv.setting.PySourceSetting;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.utils.Path;
import com.google.android.material.button.MaterialButton;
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
public class ScriptManageDialog extends DialogFragment {

    private static final int TAB_INTERFACE = 0;
    private static final int TAB_SCRIPT = 1;
    private static final int TAB_SITE = 2;
    private static final int TAB_LOCALIZE = 3;

    private int tab = TAB_SCRIPT;
    private String filterType = "ALL";
    private String nameFilter = "";
    private boolean urlFormVisible;
    private final Set<String> selectedScripts = new HashSet<>();
    private final Set<String> selectedInterfaces = new HashSet<>();
    private final Set<String> selectedLocalize = new HashSet<>();

    private static final String TEAL = "#0E7C6B";
    private static final String INK = "#17202A";
    private static final String MUTED = "#6B7A89";
    private static final String STROKE = "#D9E2E8";

    private boolean filterVisible;
    private LinearLayout headerPanel;
    private LinearLayout tabsPanel;
    private LinearLayout toolbarPanel;
    private LinearLayout listPanel;
    private MaterialTextView localizeStatus;
    private MaterialTextView countView;
    private boolean dismissed;

    public static void show(Fragment fragment) {
        if (fragment == null || !fragment.isAdded() || fragment.isStateSaved() || fragment.getChildFragmentManager().isStateSaved()) return;
        new ScriptManageDialog().show(fragment.getChildFragmentManager(), null);
    }

    private boolean attached() {
        return !dismissed && isAdded() && getContext() != null;
    }

    @Override
    public void onDestroyView() {
        dismissed = true;
        super.onDestroyView();
    }

    @Override
    public void onDismiss(@NonNull DialogInterface dialog) {
        dismissed = true;
        super.onDismiss(dialog);
    }

    private final ActivityResultLauncher<Intent> fileLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (!attached()) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
        List<String> paths = FileChooser.getPathsFromIntent(result.getData());
        if (paths.isEmpty()) return;
        try {
            int count = PySourceSetting.importAny(Path.local(paths.get(0)));
            Notify.show(getString(R.string.script_import_done, count));
            onChanged();
        } catch (Throwable e) {
            Notify.show(message(e));
        }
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

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        return LightDialog.create(requireContext(), null, createContent());
    }

    private View createContent() {
        LinearLayout root = new LinearLayout(requireContext());
        root.setOrientation(LinearLayout.VERTICAL);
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
        ScrollView scroll = new ScrollView(requireContext());
        scroll.setFillViewport(true);
        scroll.addView(body, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int height = Math.round(ResUtil.getScreenHeight(requireContext()) * 0.66f);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height));
        tabsPanel = new LinearLayout(requireContext());
        tabsPanel.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tabsParams = matchWrap();
        tabsParams.topMargin = ResUtil.dp2px(12);
        root.addView(tabsPanel, tabsParams);
        rebuild();
        return root;
    }

    /** 顶部：当前页签名 + 筛选名称 / 设置 / 关闭。 */
    private void buildHeader() {
        if (!attached()) return;
        headerPanel.removeAllViews();
        int[] titles = {R.string.script_tab_interface, R.string.script_tab_script, R.string.script_tab_site, R.string.script_tab_localize};
        MaterialTextView title = textView(getString(titles[tab]), 22, INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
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
        MaterialButton close = chip("✕", false);
        close.setContentDescription(getString(R.string.dialog_negative));
        close.setOnClickListener(v -> dismiss());
        LinearLayout.LayoutParams closeParams = wrapWrap();
        closeParams.leftMargin = ResUtil.dp2px(6);
        headerPanel.addView(close, closeParams);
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
            button.setTextSize(15);
            button.setCornerRadius(ResUtil.dp2px(24));
            button.setOnClickListener(v -> {
                tab = index;
                rebuild();
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ResUtil.dp2px(48), 1);
            if (i > 0) params.leftMargin = ResUtil.dp2px(8);
            tabsPanel.addView(button, params);
        }
    }

    private void buildToolbar() {
        if (!attached()) return;
        toolbarPanel.removeAllViews();
        if (filterVisible || !TextUtils.isEmpty(nameFilter)) {
            TextInputEditText nameInput = input(getString(R.string.script_filter_name_hint));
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
            toolbarPanel.addView(nameInput, topMargin(10));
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
            params.rightMargin = ResUtil.dp2px(8);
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
        urlParams.leftMargin = ResUtil.dp2px(8);
        folders.addView(addUrl, urlParams);
        MaterialButton importFile = chip(getString(R.string.script_import), false);
        importFile.setOnClickListener(v -> FileChooser.from(fileLauncher).show("*/*", new String[]{"*/*"}));
        LinearLayout.LayoutParams importParams = wrapWrap();
        importParams.leftMargin = ResUtil.dp2px(8);
        folders.addView(importFile, importParams);
        toolbarPanel.addView(scrollRow(folders), topMargin(12));

        MaterialTextView path = textView(PySourceSetting.defaultDir().getAbsolutePath(), 12, MUTED);
        path.setSingleLine(true);
        path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        toolbarPanel.addView(path, topMargin(8));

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
            params.rightMargin = ResUtil.dp2px(8);
            types.addView(chip, params);
        }
        List<PySourceSetting.ScriptEntry> all = visibleEntries();
        int enabledCount = 0;
        for (PySourceSetting.ScriptEntry entry : all) if (entry.isEnabled()) enabledCount++;
        countView = textView(getString(R.string.script_enabled_count, enabledCount, all.size()), 13, MUTED);
        countView.setGravity(Gravity.END);
        types.addView(countView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        toolbarPanel.addView(types, topMargin(10));
    }

    /** +URL 表单：名称 / 地址 / 代理开关。 */
    private View urlForm() {
        LinearLayout form = new LinearLayout(requireContext());
        form.setOrientation(LinearLayout.VERTICAL);
        TextInputEditText name = input(getString(R.string.script_url_name_hint));
        form.addView(name, matchWrap());
        TextInputEditText url = input(getString(R.string.script_url_address_hint));
        form.addView(url, topMargin(4));
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox proxy = new CheckBox(requireContext());
        proxy.setText(R.string.script_url_proxy);
        proxy.setTextColor(Color.parseColor(INK));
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
        LinearLayout batch = new LinearLayout(requireContext());
        batch.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton load = chip(getString(R.string.script_interface_load_selected), false);
        load.setOnClickListener(v -> {
            PySourceSetting.InterfaceEntry entry = selectedInterface();
            if (entry == null) Notify.show(R.string.script_interface_select_first);
            else loadInterface(entry, false);
        });
        batch.addView(load, wrapWrap());
        MaterialButton current = chip(getString(R.string.script_interface_set_current), false);
        current.setOnClickListener(v -> {
            PySourceSetting.InterfaceEntry entry = selectedInterface();
            if (entry == null) Notify.show(R.string.script_interface_select_first);
            else loadInterface(entry, true);
        });
        batch.addView(current, wrapWrap());
        MaterialButton offline = chip(getString(R.string.script_interface_offline), false);
        offline.setOnClickListener(v -> {
            PySourceSetting.InterfaceEntry entry = selectedInterface();
            if (entry == null) Notify.show(R.string.script_interface_select_first);
            else offlineInterface(entry);
        });
        batch.addView(offline, wrapWrap());
        toolbarPanel.addView(scrollRow(batch), topMargin(6));
    }

    private void buildSiteToolbar() {
        boolean script = VodConfig.get().isScriptSource();
        String title = script ? getString(R.string.script_site_current_script)
                : getString(R.string.script_site_current_config, VodConfig.getDesc());
        toolbarPanel.addView(textView(title, 13, MUTED), topMargin(6));
    }

    private void buildLocalizeToolbar() {
        toolbarPanel.addView(textView(getString(R.string.script_localize_hint), 13, MUTED), topMargin(6));
        TextInputEditText name = input(getString(R.string.script_url_name_hint));
        toolbarPanel.addView(name, topMargin(4));
        TextInputEditText url = input(getString(R.string.script_url_address_hint));
        toolbarPanel.addView(url, topMargin(4));
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox proxy = new CheckBox(requireContext());
        proxy.setText(R.string.script_url_proxy);
        proxy.setTextColor(Color.parseColor(INK));
        row.addView(proxy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        MaterialButton add = chip(getString(R.string.script_localize_add), true);
        add.setOnClickListener(v -> localizeNew(text(name), text(url), proxy.isChecked()));
        row.addView(add, wrapWrap());
        toolbarPanel.addView(row, topMargin(4));

        LinearLayout batch = new LinearLayout(requireContext());
        batch.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton selected = chip(getString(R.string.script_localize_selected), false);
        selected.setOnClickListener(v -> localizeIds(new ArrayList<>(selectedLocalize)));
        batch.addView(selected, wrapWrap());
        MaterialButton all = chip(getString(R.string.script_localize_all), false);
        all.setOnClickListener(v -> {
            List<String> ids = new ArrayList<>();
            for (PySourceSetting.Item item : PySourceSetting.remoteItems()) ids.add(item.getId());
            localizeIds(ids);
        });
        batch.addView(all, wrapWrap());
        toolbarPanel.addView(scrollRow(batch), topMargin(6));
        localizeStatus = textView("", 13, MUTED);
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
        boolean any = false;
        for (boolean enabled : new boolean[]{true, false}) {
            List<PySourceSetting.ScriptEntry> zone = new ArrayList<>();
            for (PySourceSetting.ScriptEntry entry : entries) if (entry.isEnabled() == enabled) zone.add(entry);
            LinearLayout header = new LinearLayout(requireContext());
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            MaterialTextView title = textView(getString(enabled ? R.string.script_enabled_zone : R.string.script_disabled_zone), 16, INK);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (enabled) {
                header.addView(textAction(getString(R.string.script_select_all), v -> {
                    for (PySourceSetting.ScriptEntry entry : visibleEntries()) selectedScripts.add(entry.selectKey());
                    refreshList();
                }), wrapWrap());
                header.addView(textAction(getString(R.string.script_select_invert), v -> {
                    for (PySourceSetting.ScriptEntry entry : visibleEntries()) {
                        if (!selectedScripts.remove(entry.selectKey())) selectedScripts.add(entry.selectKey());
                    }
                    refreshList();
                }), wrapWrap());
                header.addView(textAction(getString(R.string.script_enable), v -> batchEnable(true)), wrapWrap());
                header.addView(textAction(getString(R.string.script_disable), v -> batchEnable(false)), wrapWrap());
                header.addView(textAction(getString(R.string.script_discard), v -> confirmBatch(false)), wrapWrap());
                header.addView(textAction(getString(R.string.script_delete_with_file), v -> confirmBatch(true)), wrapWrap());
            }
            listPanel.addView(header, topMargin(16));
            if (zone.isEmpty()) {
                listPanel.addView(cardGrid(null, null), topMargin(8));
            } else {
                for (int i = 0; i < zone.size(); i += 2) {
                    View left = entryRow(zone.get(i));
                    View right = i + 1 < zone.size() ? entryRow(zone.get(i + 1)) : dashedPlaceholder();
                    listPanel.addView(cardGrid(left, right), topMargin(8));
                }
                any = true;
            }
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_empty), 14, MUTED), topMargin(12));
    }

    private View cardGrid(View left, View right) {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(left == null ? dashedPlaceholder() : left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        params.leftMargin = ResUtil.dp2px(10);
        row.addView(right == null ? dashedPlaceholder() : right, params);
        return row;
    }

    private View dashedPlaceholder() {
        View view = new View(requireContext());
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.TRANSPARENT);
        bg.setCornerRadius(ResUtil.dp2px(14));
        bg.setStroke(ResUtil.dp2px(1), Color.parseColor(STROKE), ResUtil.dp2px(5), ResUtil.dp2px(4));
        view.setBackground(bg);
        view.setMinimumHeight(ResUtil.dp2px(56));
        return view;
    }

    private MaterialTextView textAction(String text, View.OnClickListener listener) {
        MaterialTextView view = textView(text, 13, MUTED);
        view.setPadding(ResUtil.dp2px(6), ResUtil.dp2px(4), ResUtil.dp2px(2), ResUtil.dp2px(4));
        view.setOnClickListener(listener);
        return view;
    }

    private View entryRow(PySourceSetting.ScriptEntry entry) {
        boolean selected = selectedScripts.contains(entry.selectKey());
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ResUtil.dp2px(12), ResUtil.dp2px(10), ResUtil.dp2px(10), ResUtil.dp2px(10));
        row.setMinimumHeight(ResUtil.dp2px(56));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(selected ? "#E6F2EF" : "#FFFFFF"));
        bg.setCornerRadius(ResUtil.dp2px(14));
        bg.setStroke(ResUtil.dp2px(selected ? 2 : 1), Color.parseColor(selected ? TEAL : STROKE));
        row.setBackground(bg);
        // 左侧圆点：实心=启用，空心=停用，点按切换启停
        MaterialTextView dot = textView(entry.isEnabled() ? "●" : "○", 15, entry.isEnabled() ? TEAL : "#9AA7B4");
        dot.setPadding(0, 0, ResUtil.dp2px(8), 0);
        dot.setOnClickListener(v -> toggleEntry(entry));
        row.addView(dot, wrapWrap());
        LinearLayout texts = new LinearLayout(requireContext());
        texts.setOrientation(LinearLayout.VERTICAL);
        MaterialTextView name = textView(entry.getDisplayName(), 15, INK);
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
        if (adult) {
            if (badge.length() > 0) badge.append(" · ");
            badge.append(getString(R.string.script_adult_badge));
        }
        if (badge.length() > 0) {
            MaterialTextView detail = textView(badge.toString(), 11, adult ? "#C0392B" : MUTED);
            detail.setSingleLine(true);
            detail.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(detail, matchWrap());
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        MaterialTextView type = textView(entry.getType().toLowerCase(Locale.ROOT), 12, TEAL);
        type.setPadding(ResUtil.dp2px(8), ResUtil.dp2px(3), ResUtil.dp2px(8), ResUtil.dp2px(3));
        GradientDrawable typeBg = new GradientDrawable();
        typeBg.setColor(Color.parseColor("#E6F2EF"));
        typeBg.setCornerRadius(ResUtil.dp2px(10));
        type.setBackground(typeBg);
        row.addView(type, wrapWrap());
        // 点按卡片勾选批量选择，长按出菜单
        row.setOnClickListener(v -> {
            if (!selectedScripts.remove(entry.selectKey())) selectedScripts.add(entry.selectKey());
            refreshList();
        });
        row.setOnLongClickListener(v -> {
            entryMenu(entry);
            return true;
        });
        return row;
    }

    private void toggleEntry(PySourceSetting.ScriptEntry entry) {
        try {
            PySourceSetting.setScriptEnabled(entry, !entry.isEnabled());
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
            rows.addView(row, i == 0 ? matchWrap() : topMargin(8));
        }
        String title = entry.getDisplayName() + " [" + entry.getType().toLowerCase(Locale.ROOT) + "]";
        holder[0] = LightDialog.create(requireContext(), title, rows);
        holder[0].show();
    }

    private MaterialButton menuRow(String text) {
        MaterialButton button = new MaterialButton(requireContext());
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(15);
        button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        button.setTextColor(Color.parseColor(INK));
        button.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#F7FAFB")));
        button.setStrokeColor(ColorStateList.valueOf(Color.parseColor(STROKE)));
        button.setStrokeWidth(ResUtil.dp2px(1));
        button.setCornerRadius(ResUtil.dp2px(22));
        button.setMinHeight(ResUtil.dp2px(44));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setPadding(ResUtil.dp2px(18), 0, ResUtil.dp2px(18), 0);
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
            Notify.show(getString(R.string.script_share_failed, message(e)));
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
        PySourceSetting.Item item = PySourceSetting.findItem(itemId);
        LinearLayout form = new LinearLayout(requireContext());
        form.setOrientation(LinearLayout.VERTICAL);
        TextInputEditText alias = input(getString(R.string.script_edit_alias_hint));
        alias.setText(item == null ? "" : item.getAlias());
        form.addView(alias, matchWrap());
        TextInputEditText ext = input(getString(R.string.script_edit_ext_hint));
        ext.setText(item == null ? "" : item.getExt());
        form.addView(ext, topMargin(4));
        CheckBox proxy = new CheckBox(requireContext());
        proxy.setText(R.string.script_url_proxy);
        proxy.setTextColor(Color.parseColor(INK));
        proxy.setChecked(item != null && item.isProxy());
        form.addView(proxy, topMargin(4));
        Dialog[] holder = new Dialog[1];
        holder[0] = LightDialog.create(requireContext(), getString(R.string.script_edit_entry), form,
                getString(R.string.dialog_positive), view -> {
                    PySourceSetting.updateItem(itemId, text(alias), text(ext), proxy.isChecked());
                    Notify.show(R.string.script_saved);
                    onChanged();
                    holder[0].dismiss();
                }, getString(R.string.dialog_negative), null);
        holder[0].show();
    }

    private void viewCode(PySourceSetting.ScriptEntry entry) {
        File file = entryFile(entry);
        if (file == null && !PySourceSetting.isHttpUrl(entry.getPath())) {
            Notify.show(R.string.script_code_empty);
            return;
        }
        Task.execute(() -> {
            String code;
            try {
                code = file != null ? readCapped(new FileInputStream(file))
                        : readCapped(new URL(entry.getPath()).openStream());
            } catch (Throwable e) {
                code = message(e);
            }
            String shown = code;
            App.post(() -> {
                if (!attached()) return;
                MaterialTextView text = textView(TextUtils.isEmpty(shown) ? getString(R.string.script_code_empty) : shown, 12, INK);
                text.setTypeface(Typeface.MONOSPACE);
                text.setTextIsSelectable(true);
                ScrollView scroll = new ScrollView(requireContext());
                scroll.addView(text, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                int height = Math.round(ResUtil.getScreenHeight(requireContext()) * 0.6f);
                LinearLayout box = new LinearLayout(requireContext());
                box.setOrientation(LinearLayout.VERTICAL);
                box.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height));
                LightDialog.create(requireContext(), entry.getDisplayName(), box).show();
            });
        });
    }

    private String readCapped(InputStream input) throws Exception {
        StringBuilder builder = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            char[] buffer = new char[4096];
            int read;
            while ((read = reader.read(buffer)) != -1) {
                builder.append(buffer, 0, read);
                if (builder.length() > 200_000) {
                    builder.setLength(200_000);
                    builder.append("\n").append(getString(R.string.script_code_truncated));
                    break;
                }
            }
        }
        return builder.toString();
    }

    private void loadEntry(PySourceSetting.ScriptEntry entry) {
        try {
            if ("URL".equals(entry.getType()) && PySourceSetting.isHttpUrl(entry.getPath())) {
                PySourceSetting.setSourceActive(false);
                VodConfig.load(Config.find(entry.getPath(), entry.getDisplayName(), 0), new Callback() {
                    @Override public void success() {
                        Notify.show(getString(R.string.script_interface_loaded, entry.getDisplayName()));
                        refreshList();
                    }
                    @Override public void error(String msg) {
                        Notify.show(TextUtils.isEmpty(msg) ? message(new IllegalStateException()) : msg);
                        refreshList();
                    }
                });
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

    private void confirmBatch(boolean delete) {
        List<PySourceSetting.ScriptEntry> entries = selectedEntries();
        if (entries.isEmpty()) {
            Notify.show(R.string.script_interface_select_first);
            return;
        }
        Dialog[] holder = new Dialog[1];
        holder[0] = LightDialog.create(requireContext(),
                getString(delete ? R.string.script_delete_confirm_count : R.string.script_discard_confirm, entries.size()), null,
                getString(delete ? R.string.script_delete_with_file : R.string.script_discard), view -> {
                    int count = delete ? PySourceSetting.deleteScriptsWithFile(entries) : PySourceSetting.discardScripts(entries);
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
        List<PySourceSetting.InterfaceEntry> entries = PySourceSetting.listInterfaces();
        boolean any = false;
        for (PySourceSetting.InterfaceEntry entry : entries) {
            if (!nameMatches(entry.getName(), entry.getDetail())) continue;
            listPanel.addView(interfaceRow(entry), topMargin(8));
            any = true;
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_interface_empty), 14, MUTED), topMargin(12));
    }

    private View interfaceRow(PySourceSetting.InterfaceEntry entry) {
        LinearLayout card = new LinearLayout(requireContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(ResUtil.dp2px(12), ResUtil.dp2px(10), ResUtil.dp2px(10), ResUtil.dp2px(10));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.WHITE);
        cardBg.setCornerRadius(ResUtil.dp2px(14));
        cardBg.setStroke(ResUtil.dp2px(1), Color.parseColor(STROKE));
        card.setBackground(cardBg);
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox select = new CheckBox(requireContext());
        select.setChecked(selectedInterfaces.contains(entry.getId()));
        select.setOnCheckedChangeListener((button, checked) -> {
            if (checked) selectedInterfaces.add(entry.getId());
            else selectedInterfaces.remove(entry.getId());
        });
        row.addView(select, wrapWrap());
        LinearLayout texts = new LinearLayout(requireContext());
        texts.setOrientation(LinearLayout.VERTICAL);
        StringBuilder title = new StringBuilder(entry.getName());
        if (entry.isCurrent()) title.append(" · ").append(getString(R.string.script_interface_current));
        if (entry.isOffline()) title.append(" · ").append(getString(R.string.script_offline_badge));
        if (entry.isProxy()) title.append(" · ").append(getString(R.string.script_proxy_badge));
        texts.addView(textView(title.toString(), 15, INK), matchWrap());
        MaterialTextView detail = textView(entry.getKind() + " · " + entry.getDetail(), 12, MUTED);
        detail.setSingleLine(true);
        detail.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(detail, matchWrap());
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        card.addView(row, matchWrap());

        LinearLayout actions = new LinearLayout(requireContext());
        actions.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton current = chip(getString(R.string.script_interface_set_current), entry.isCurrent());
        current.setOnClickListener(v -> loadInterface(entry, true));
        actions.addView(current, wrapWrap());
        MaterialButton load = chip(getString(R.string.script_interface_load), false);
        load.setOnClickListener(v -> loadInterface(entry, false));
        actions.addView(load, wrapWrap());
        MaterialButton offline = chip(getString(entry.isOffline() ? R.string.script_interface_online : R.string.script_interface_offline), false);
        offline.setOnClickListener(v -> {
            if (entry.isOffline()) {
                PySourceSetting.setInterfaceOffline(entry.getId(), false);
                refreshList();
            } else {
                offlineInterface(entry);
            }
        });
        actions.addView(offline, wrapWrap());
        MaterialButton alias = chip(getString(R.string.script_interface_alias), false);
        alias.setOnClickListener(v -> aliasDialog(entry));
        actions.addView(alias, wrapWrap());
        card.addView(scrollRow(actions), topMargin(4));
        return card;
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
                    VodConfig.load(config, new Callback() {
                        @Override public void success() {
                            Notify.show(getString(R.string.script_interface_loaded, entry.getName()));
                            refreshList();
                        }
                        @Override public void error(String msg) {
                            Notify.show(TextUtils.isEmpty(msg) ? message(new IllegalStateException()) : msg);
                            refreshList();
                        }
                    });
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
                        @Override public void success() { refreshList(); }
                        @Override public void error(String msg) { refreshList(); }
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
            LinearLayout row = cardRow();
            CheckBox check = new CheckBox(requireContext());
            check.setChecked(item.isEnabled() && !item.isOffline());
            check.setOnCheckedChangeListener((button, checked) -> {
                PySourceSetting.setItemEnabled(item.getId(), checked);
                onChanged();
            });
            row.addView(check, wrapWrap());
            LinearLayout texts = new LinearLayout(requireContext());
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(textView(item.getDisplayName(), 15, INK), matchWrap());
            StringBuilder detail = new StringBuilder(item.getType()).append(" · ")
                    .append(item.isUrl() ? item.getUrl() : item.getFile());
            if (item.isOffline()) detail.append(" · ").append(getString(R.string.script_offline_badge));
            if (AdultFilter.isEnabled() && AdultFilter.isAdultSite(item.site())) {
                detail.append(" · ").append(getString(R.string.script_adult_badge));
            }
            MaterialTextView path = textView(detail.toString(), 12, MUTED);
            path.setSingleLine(true);
            path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(path, matchWrap());
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.addView(moveButton(true, () -> {
                PySourceSetting.moveItem(item.getId(), -1);
                onChanged();
            }), wrapWrap());
            row.addView(moveButton(false, () -> {
                PySourceSetting.moveItem(item.getId(), 1);
                onChanged();
            }), wrapWrap());
            listPanel.addView(row, topMargin(6));
            any = true;
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_site_empty), 14, MUTED), topMargin(12));
    }

    private void refreshConfigSites() {
        String configUrl = VodConfig.getUrl();
        List<Site> sites = new ArrayList<>(VodConfig.get().getConfigSites());
        boolean any = false;
        for (Site site : sites) {
            if (!nameMatches(site.getName(), site.getKey())) continue;
            LinearLayout row = cardRow();
            boolean disabled = PySourceSetting.isConfigSiteDisabled(configUrl, site.getKey());
            CheckBox check = new CheckBox(requireContext());
            check.setChecked(!disabled && !site.isHide());
            check.setOnCheckedChangeListener((button, checked) -> {
                PySourceSetting.setConfigSiteDisabled(configUrl, site.getKey(), !checked);
                site.setHide(checked ? 0 : 1);
                refreshList();
            });
            row.addView(check, wrapWrap());
            LinearLayout texts = new LinearLayout(requireContext());
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(textView(site.getName(), 15, INK), matchWrap());
            StringBuilder detail = new StringBuilder(site.getKey()).append(" · ").append(site.getApi());
            if (site.isHide() && !disabled) detail.append(" · ").append(getString(R.string.script_site_config_hidden));
            if (AdultFilter.isEnabled() && AdultFilter.isAdultSite(site)) {
                detail.append(" · ").append(getString(R.string.script_adult_badge));
            }
            MaterialTextView path = textView(detail.toString(), 12, MUTED);
            path.setSingleLine(true);
            path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(path, matchWrap());
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.addView(moveButton(true, () -> moveConfigSite(configUrl, site, -1)), wrapWrap());
            row.addView(moveButton(false, () -> moveConfigSite(configUrl, site, 1)), wrapWrap());
            listPanel.addView(row, topMargin(6));
            any = true;
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_site_empty), 14, MUTED), topMargin(12));
    }

    private void moveConfigSite(String configUrl, Site site, int delta) {
        List<String> keys = new ArrayList<>();
        for (Site item : VodConfig.get().getConfigSites()) keys.add(item.getKey());
        PySourceSetting.moveConfigSite(configUrl, keys, site.getKey(), delta);
        PySourceSetting.applyConfigSitePrefs(configUrl, VodConfig.get().getConfigSites());
        refreshList();
    }

    private MaterialButton moveButton(boolean up, Runnable action) {
        MaterialButton button = chip(up ? "↑" : "↓", false);
        button.setContentDescription(getString(up ? R.string.script_site_move_up : R.string.script_site_move_down));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    // ---------------------------------------------------------------- 本地化

    private void refreshLocalize() {
        if (!attached()) return;
        boolean any = false;
        for (PySourceSetting.Item item : PySourceSetting.remoteItems()) {
            if (!nameMatches(item.getDisplayName(), item.getName(), item.getUrl())) continue;
            LinearLayout row = cardRow();
            CheckBox select = new CheckBox(requireContext());
            select.setChecked(selectedLocalize.contains(item.getId()));
            select.setOnCheckedChangeListener((button, checked) -> {
                if (checked) selectedLocalize.add(item.getId());
                else selectedLocalize.remove(item.getId());
            });
            row.addView(select, wrapWrap());
            LinearLayout texts = new LinearLayout(requireContext());
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(textView(item.getDisplayName(), 15, INK), matchWrap());
            StringBuilder detail = new StringBuilder(item.getType()).append(" · ").append(item.getUrl());
            if (item.isProxy()) detail.append(" · ").append(getString(R.string.script_proxy_badge));
            if (!item.isEnabled()) detail.append(" · ").append(getString(R.string.script_disable));
            MaterialTextView path = textView(detail.toString(), 12, MUTED);
            path.setSingleLine(true);
            path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(path, matchWrap());
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            MaterialButton localize = chip(getString(R.string.script_localize_one), false);
            localize.setOnClickListener(v -> localizeIds(List.of(item.getId())));
            row.addView(localize, wrapWrap());
            listPanel.addView(row, topMargin(6));
            any = true;
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_localize_empty), 14, MUTED), topMargin(12));
    }

    private void localizeIds(List<String> ids) {
        if (ids.isEmpty()) {
            Notify.show(R.string.script_interface_select_first);
            return;
        }
        setLocalizeStatus(getString(R.string.script_localize_doing));
        Task.execute(() -> {
            int count = 0;
            String error = null;
            for (String id : ids) {
                try {
                    count += PySourceSetting.localize(id);
                } catch (Throwable e) {
                    if (error == null) error = message(e);
                }
            }
            int total = count;
            String failure = error;
            App.post(() -> {
                if (!attached()) return;
                setLocalizeStatus("");
                selectedLocalize.clear();
                if (total > 0) Notify.show(getString(R.string.script_localize_done, total));
                if (failure != null) Notify.show(getString(R.string.script_localize_failed, failure));
                onChanged();
            });
        });
    }

    private void localizeNew(String name, String url, boolean proxy) {
        if (TextUtils.isEmpty(url)) {
            Notify.show(R.string.script_interface_select_first);
            return;
        }
        setLocalizeStatus(getString(R.string.script_localize_doing));
        Task.execute(() -> {
            try {
                int count = PySourceSetting.localizeUrl(name, url, proxy);
                App.post(() -> {
                    if (!attached()) return;
                    setLocalizeStatus("");
                    Notify.show(getString(R.string.script_localize_done, count));
                    onChanged();
                });
            } catch (Throwable e) {
                App.post(() -> {
                    if (!attached()) return;
                    setLocalizeStatus("");
                    Notify.show(getString(R.string.script_localize_failed, message(e)));
                    refreshList();
                });
            }
        });
    }

    private void setLocalizeStatus(String text) {
        if (attached() && localizeStatus != null) localizeStatus.setText(text);
    }

    // ---------------------------------------------------------------- 共用

    private void onChanged() {
        if (!attached()) return;
        refreshList();
        VodConfig.get().clear().config(VodConfig.get().getConfig()).load(new Callback() {
            @Override public void success() { refreshList(); }
            @Override public void error(String msg) { refreshList(); }
        });
    }

    private LinearLayout cardRow() {
        if (!attached()) return new LinearLayout(App.get());
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ResUtil.dp2px(12), ResUtil.dp2px(10), ResUtil.dp2px(10), ResUtil.dp2px(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(ResUtil.dp2px(14));
        bg.setStroke(ResUtil.dp2px(1), Color.parseColor(STROKE));
        row.setBackground(bg);
        return row;
    }

    private HorizontalScrollView scrollRow(View content) {
        HorizontalScrollView scroll = new HorizontalScrollView(requireContext());
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.addView(content, new HorizontalScrollView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private MaterialButton chip(String text, boolean selected) {
        MaterialButton button = new MaterialButton(requireContext());
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(14);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(ResUtil.dp2px(14), 0, ResUtil.dp2px(14), 0);
        button.setCornerRadius(ResUtil.dp2px(20));
        button.setMinHeight(ResUtil.dp2px(38));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        if (selected) {
            button.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor(TEAL)));
            button.setTextColor(Color.WHITE);
            button.setStrokeWidth(0);
        } else {
            button.setBackgroundTintList(ColorStateList.valueOf(Color.WHITE));
            button.setTextColor(Color.parseColor(INK));
            button.setStrokeColor(ColorStateList.valueOf(Color.parseColor(STROKE)));
            button.setStrokeWidth(ResUtil.dp2px(1));
        }
        return button;
    }

    private TextInputEditText input(String hint) {
        TextInputEditText input = new TextInputEditText(requireContext());
        input.setHint(hint);
        input.setSingleLine(true);
        input.setTextColor(Color.BLACK);
        return input;
    }

    private MaterialTextView textView(String text, int sizeSp, String color) {
        MaterialTextView view = new MaterialTextView(requireContext());
        view.setText(text);
        view.setTextSize(sizeSp);
        view.setTextColor(Color.parseColor(color));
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
