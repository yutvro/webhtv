package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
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

import java.io.File;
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

    private LinearLayout tabsPanel;
    private LinearLayout toolbarPanel;
    private LinearLayout listPanel;
    private MaterialTextView localizeStatus;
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
            refreshList();
        } catch (Throwable e) {
            Notify.show(message(e));
        }
    });

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        return LightDialog.create(requireContext(), getString(R.string.script_manage), createContent(), getString(R.string.dialog_positive), null, null, null);
    }

    private View createContent() {
        LinearLayout root = new LinearLayout(requireContext());
        root.setOrientation(LinearLayout.VERTICAL);
        tabsPanel = new LinearLayout(requireContext());
        tabsPanel.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(tabsPanel, matchWrap());
        toolbarPanel = new LinearLayout(requireContext());
        toolbarPanel.setOrientation(LinearLayout.VERTICAL);
        root.addView(toolbarPanel, topMargin(8));
        listPanel = new LinearLayout(requireContext());
        listPanel.setOrientation(LinearLayout.VERTICAL);
        root.addView(listPanel, topMargin(4));
        ScrollView scroll = new ScrollView(requireContext());
        scroll.setFillViewport(true);
        scroll.addView(root, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rebuild();
        return scroll;
    }

    private void rebuild() {
        if (!attached()) return;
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
            button.setOnClickListener(v -> {
                tab = index;
                rebuild();
            });
            tabsPanel.addView(button, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
    }

    private void buildToolbar() {
        if (!attached()) return;
        toolbarPanel.removeAllViews();
        // 筛选名称 / 重置 / 刷新（四页签共用）
        LinearLayout filterRow = new LinearLayout(requireContext());
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setGravity(Gravity.CENTER_VERTICAL);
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
        filterRow.addView(nameInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        MaterialButton reset = chip(getString(R.string.script_reset), false);
        reset.setOnClickListener(v -> confirmReset());
        filterRow.addView(reset, wrapWrap());
        MaterialButton refresh = chip(getString(R.string.script_refresh), false);
        refresh.setOnClickListener(v -> onChanged());
        filterRow.addView(refresh, wrapWrap());
        toolbarPanel.addView(filterRow, matchWrap());

        if (tab == TAB_SCRIPT) buildScriptToolbar();
        else if (tab == TAB_INTERFACE) buildInterfaceToolbar();
        else if (tab == TAB_SITE) buildSiteToolbar();
        else buildLocalizeToolbar();
    }

    private void buildScriptToolbar() {
        LinearLayout chips = new LinearLayout(requireContext());
        chips.setOrientation(LinearLayout.HORIZONTAL);
        for (String type : new String[]{"ALL", "PY", "JS", "HTML", "URL"}) {
            MaterialButton chip = chip("ALL".equals(type) ? getString(R.string.script_filter_all) : type, type.equals(filterType));
            chip.setOnClickListener(v -> {
                filterType = type;
                buildToolbar();
                refreshList();
            });
            chips.addView(chip, wrapWrap());
        }
        MaterialButton addUrl = chip(getString(R.string.script_add_url), urlFormVisible);
        addUrl.setOnClickListener(v -> {
            urlFormVisible = !urlFormVisible;
            buildToolbar();
        });
        chips.addView(addUrl, wrapWrap());
        MaterialButton importFile = chip(getString(R.string.script_import), false);
        importFile.setOnClickListener(v -> FileChooser.from(fileLauncher).show("*/*", new String[]{"*/*"}));
        chips.addView(importFile, wrapWrap());
        MaterialButton addFolder = chip(getString(R.string.script_add_folder), false);
        addFolder.setOnClickListener(v -> FileChooser.from(folderLauncher).showDirectory());
        chips.addView(addFolder, wrapWrap());
        toolbarPanel.addView(scrollRow(chips), topMargin(6));

        if (urlFormVisible) toolbarPanel.addView(urlForm(), topMargin(6));

        LinearLayout batch = new LinearLayout(requireContext());
        batch.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton selectAll = chip(getString(R.string.script_select_all), false);
        selectAll.setOnClickListener(v -> {
            for (PySourceSetting.ScriptEntry entry : visibleEntries()) selectedScripts.add(entry.selectKey());
            refreshList();
        });
        batch.addView(selectAll, wrapWrap());
        MaterialButton invert = chip(getString(R.string.script_select_invert), false);
        invert.setOnClickListener(v -> {
            for (PySourceSetting.ScriptEntry entry : visibleEntries()) {
                if (!selectedScripts.remove(entry.selectKey())) selectedScripts.add(entry.selectKey());
            }
            refreshList();
        });
        batch.addView(invert, wrapWrap());
        MaterialButton enable = chip(getString(R.string.script_enable), false);
        enable.setOnClickListener(v -> batchEnable(true));
        batch.addView(enable, wrapWrap());
        MaterialButton disable = chip(getString(R.string.script_disable), false);
        disable.setOnClickListener(v -> batchEnable(false));
        batch.addView(disable, wrapWrap());
        MaterialButton discard = chip(getString(R.string.script_discard), false);
        discard.setOnClickListener(v -> confirmBatch(false));
        batch.addView(discard, wrapWrap());
        MaterialButton delete = chip(getString(R.string.script_delete_with_file), false);
        delete.setOnClickListener(v -> confirmBatch(true));
        batch.addView(delete, wrapWrap());
        toolbarPanel.addView(scrollRow(batch), topMargin(6));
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
        proxy.setTextColor(Color.parseColor("#202124"));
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
        toolbarPanel.addView(textView(title, 13, "#5F6368"), topMargin(6));
    }

    private void buildLocalizeToolbar() {
        toolbarPanel.addView(textView(getString(R.string.script_localize_hint), 13, "#5F6368"), topMargin(6));
        TextInputEditText name = input(getString(R.string.script_url_name_hint));
        toolbarPanel.addView(name, topMargin(4));
        TextInputEditText url = input(getString(R.string.script_url_address_hint));
        toolbarPanel.addView(url, topMargin(4));
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox proxy = new CheckBox(requireContext());
        proxy.setText(R.string.script_url_proxy);
        proxy.setTextColor(Color.parseColor("#202124"));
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
        localizeStatus = textView("", 13, "#5F6368");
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
        if (!"URL".equals(filterType)) {
            for (File dir : PySourceSetting.scriptDirs()) {
                if (!nameMatches(dir.getName(), dir.getAbsolutePath())) continue;
                listPanel.addView(folderRow(dir), topMargin(8));
            }
        }
        List<PySourceSetting.ScriptEntry> entries = visibleEntries();
        boolean any = false;
        for (boolean enabled : new boolean[]{true, false}) {
            boolean headerAdded = false;
            for (PySourceSetting.ScriptEntry entry : entries) {
                if (entry.isEnabled() != enabled) continue;
                if (!headerAdded) {
                    listPanel.addView(textView(getString(enabled ? R.string.script_enabled_zone : R.string.script_disabled_zone), 13, "#5F6368"), topMargin(12));
                    headerAdded = true;
                }
                listPanel.addView(entryRow(entry), topMargin(6));
                any = true;
            }
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_empty), 14, "#5F6368"), topMargin(12));
    }

    private View folderRow(File dir) {
        if (!attached()) return new LinearLayout(App.get());
        LinearLayout row = cardRow();
        LinearLayout texts = new LinearLayout(requireContext());
        texts.setOrientation(LinearLayout.VERTICAL);
        boolean isDefault = dir.equals(PySourceSetting.defaultDir());
        texts.addView(textView((isDefault ? getString(R.string.script_default_dir) : dir.getName())
                + "（" + PySourceSetting.folderScriptCount(dir) + "）", 15, "#202124"), matchWrap());
        MaterialTextView path = textView(dir.getAbsolutePath(), 12, "#5F6368");
        path.setSingleLine(true);
        path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(path, matchWrap());
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        boolean enabled = PySourceSetting.isFolderEnabled(dir);
        MaterialButton toggle = chip(getString(enabled ? R.string.script_disable : R.string.script_enable), enabled);
        toggle.setOnClickListener(v -> {
            try {
                PySourceSetting.setFolderEnabled(dir, !enabled);
                onChanged();
            } catch (Throwable e) {
                Notify.show(message(e));
                refreshList();
            }
        });
        row.addView(toggle, wrapWrap());
        return row;
    }

    private View entryRow(PySourceSetting.ScriptEntry entry) {
        LinearLayout row = cardRow();
        CheckBox select = new CheckBox(requireContext());
        select.setChecked(selectedScripts.contains(entry.selectKey()));
        select.setOnCheckedChangeListener((button, checked) -> {
            if (checked) selectedScripts.add(entry.selectKey());
            else selectedScripts.remove(entry.selectKey());
        });
        row.addView(select, wrapWrap());
        LinearLayout texts = new LinearLayout(requireContext());
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(textView(entry.getDisplayName(), 15, "#202124"), matchWrap());
        StringBuilder detail = new StringBuilder(entry.getType()).append(" · ").append(entry.getPath());
        if (!TextUtils.isEmpty(entry.getGroup())) detail.append(" · ").append(getString(R.string.script_group_label, entry.getGroup()));
        if (entry.isProxy()) detail.append(" · ").append(getString(R.string.script_proxy_badge));
        if (entry.isOffline()) detail.append(" · ").append(getString(R.string.script_offline_badge));
        if (AdultFilter.isEnabled() && AdultFilter.matches(entry.getName(), entry.getPath())) {
            detail.append(" · ").append(getString(R.string.script_adult_badge));
        }
        MaterialTextView path = textView(detail.toString(), 12, "#5F6368");
        path.setSingleLine(true);
        path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(path, matchWrap());
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        MaterialButton toggle = chip(getString(entry.isEnabled() ? R.string.script_disable : R.string.script_enable), entry.isEnabled());
        toggle.setOnClickListener(v -> {
            try {
                PySourceSetting.setScriptEnabled(entry, !entry.isEnabled());
                onChanged();
            } catch (Throwable e) {
                Notify.show(message(e));
                refreshList();
            }
        });
        row.addView(toggle, wrapWrap());
        row.setOnLongClickListener(v -> {
            confirmDelete(entry);
            return true;
        });
        return row;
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
        if (!any) listPanel.addView(textView(getString(R.string.script_interface_empty), 14, "#5F6368"), topMargin(12));
    }

    private View interfaceRow(PySourceSetting.InterfaceEntry entry) {
        LinearLayout card = new LinearLayout(requireContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(ResUtil.dp2px(8), ResUtil.dp2px(8), ResUtil.dp2px(8), ResUtil.dp2px(8));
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
        texts.addView(textView(title.toString(), 15, "#202124"), matchWrap());
        MaterialTextView detail = textView(entry.getKind() + " · " + entry.getDetail(), 12, "#5F6368");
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
            texts.addView(textView(item.getDisplayName(), 15, "#202124"), matchWrap());
            StringBuilder detail = new StringBuilder(item.getType()).append(" · ")
                    .append(item.isUrl() ? item.getUrl() : item.getFile());
            if (item.isOffline()) detail.append(" · ").append(getString(R.string.script_offline_badge));
            if (AdultFilter.isEnabled() && AdultFilter.isAdultSite(item.site())) {
                detail.append(" · ").append(getString(R.string.script_adult_badge));
            }
            MaterialTextView path = textView(detail.toString(), 12, "#5F6368");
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
        if (!any) listPanel.addView(textView(getString(R.string.script_site_empty), 14, "#5F6368"), topMargin(12));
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
            texts.addView(textView(site.getName(), 15, "#202124"), matchWrap());
            StringBuilder detail = new StringBuilder(site.getKey()).append(" · ").append(site.getApi());
            if (site.isHide() && !disabled) detail.append(" · ").append(getString(R.string.script_site_config_hidden));
            if (AdultFilter.isEnabled() && AdultFilter.isAdultSite(site)) {
                detail.append(" · ").append(getString(R.string.script_adult_badge));
            }
            MaterialTextView path = textView(detail.toString(), 12, "#5F6368");
            path.setSingleLine(true);
            path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(path, matchWrap());
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.addView(moveButton(true, () -> moveConfigSite(configUrl, site, -1)), wrapWrap());
            row.addView(moveButton(false, () -> moveConfigSite(configUrl, site, 1)), wrapWrap());
            listPanel.addView(row, topMargin(6));
            any = true;
        }
        if (!any) listPanel.addView(textView(getString(R.string.script_site_empty), 14, "#5F6368"), topMargin(12));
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
            texts.addView(textView(item.getDisplayName(), 15, "#202124"), matchWrap());
            StringBuilder detail = new StringBuilder(item.getType()).append(" · ").append(item.getUrl());
            if (item.isProxy()) detail.append(" · ").append(getString(R.string.script_proxy_badge));
            if (!item.isEnabled()) detail.append(" · ").append(getString(R.string.script_disable));
            MaterialTextView path = textView(detail.toString(), 12, "#5F6368");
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
        if (!any) listPanel.addView(textView(getString(R.string.script_localize_empty), 14, "#5F6368"), topMargin(12));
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
        row.setPadding(ResUtil.dp2px(8), ResUtil.dp2px(8), ResUtil.dp2px(8), ResUtil.dp2px(8));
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
        button.setPadding(ResUtil.dp2px(10), 0, ResUtil.dp2px(10), 0);
        if (selected) {
            button.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#E8DEF8")));
            button.setTextColor(Color.parseColor("#381E72"));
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
