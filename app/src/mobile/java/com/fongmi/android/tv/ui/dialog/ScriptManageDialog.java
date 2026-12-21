package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.Fragment;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.setting.PySourceSetting;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.github.catvod.utils.Path;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textview.MaterialTextView;

import java.io.File;
import java.util.List;

/**
 * 脚本管理（手机版，仿 OK影视）：默认本地目录扫描、添加文件夹、+URL、导入；
 * 勾选=启用。启用的脚本组成独立的「脚本源」，不混入配置源站点列表；
 * 在站点弹窗顶部切换 配置源/脚本源 进入。文件夹整组启用/停用。JS/HTML 只列出，暂不支持启用。
 */
public class ScriptManageDialog extends DialogFragment {

    private LinearLayout listPanel;
    private TextInputEditText urlInput;
    private LinearLayout urlRow;
    private String filter = "ALL";

    public static void show(Fragment fragment) {
        if (fragment == null || !fragment.isAdded() || fragment.isStateSaved() || fragment.getChildFragmentManager().isStateSaved()) return;
        new ScriptManageDialog().show(fragment.getChildFragmentManager(), null);
    }

    private final ActivityResultLauncher<Intent> fileLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
        List<String> paths = FileChooser.getPathsFromIntent(result.getData());
        if (paths.isEmpty()) return;
        try {
            PySourceSetting.importFile(Path.local(paths.get(0)), null, null);
            onChanged();
        } catch (Throwable e) {
            Notify.show(message(e));
        }
    });

    private final ActivityResultLauncher<Intent> folderLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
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

        LinearLayout actions = new LinearLayout(requireContext());
        actions.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton addFolder = chip(getString(R.string.script_add_folder));
        addFolder.setOnClickListener(v -> FileChooser.from(folderLauncher).showDirectory());
        actions.addView(addFolder, wrapWrap());
        MaterialButton addUrl = chip(getString(R.string.script_add_url));
        addUrl.setOnClickListener(v -> urlRow.setVisibility(urlRow.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        actions.addView(addUrl, wrapWrap());
        MaterialButton importFile = chip(getString(R.string.script_import));
        importFile.setOnClickListener(v -> FileChooser.from(fileLauncher).show("*/*", new String[]{"text/x-python", "text/plain", "*/*"}));
        actions.addView(importFile, wrapWrap());
        root.addView(actions, matchWrap());

        urlRow = new LinearLayout(requireContext());
        urlRow.setOrientation(LinearLayout.HORIZONTAL);
        urlRow.setGravity(Gravity.CENTER_VERTICAL);
        urlRow.setVisibility(View.GONE);
        urlInput = new TextInputEditText(requireContext());
        urlInput.setHint(R.string.script_url_hint);
        urlInput.setSingleLine(true);
        urlInput.setTextColor(Color.BLACK);
        urlRow.addView(urlInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        MaterialButton urlAdd = chip(getString(R.string.script_url_add));
        urlAdd.setOnClickListener(v -> {
            try {
                PySourceSetting.importUrl(urlInput.getText() == null ? "" : urlInput.getText().toString().trim(), null, null);
                urlInput.setText("");
                onChanged();
            } catch (Throwable e) {
                Notify.show(message(e));
            }
        });
        urlRow.addView(urlAdd, wrapWrap());
        root.addView(urlRow, topMargin(8));

        LinearLayout filters = new LinearLayout(requireContext());
        filters.setOrientation(LinearLayout.HORIZONTAL);
        for (String type : new String[]{"ALL", "PY", "JS", "HTML", "URL"}) {
            MaterialButton chip = chip("ALL".equals(type) ? getString(R.string.script_filter_all) : type);
            chip.setOnClickListener(v -> { filter = type; refreshList(); });
            filters.addView(chip, wrapWrap());
        }
        root.addView(filters, topMargin(8));

        listPanel = new LinearLayout(requireContext());
        listPanel.setOrientation(LinearLayout.VERTICAL);
        root.addView(listPanel, topMargin(8));

        ScrollView scroll = new ScrollView(requireContext());
        scroll.setFillViewport(true);
        scroll.addView(root, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        refreshList();
        return scroll;
    }

    private void refreshList() {
        if (listPanel == null) return;
        listPanel.removeAllViews();
        // 文件夹源：默认目录 + 添加的文件夹，勾选整组启用
        for (File dir : PySourceSetting.scriptDirs()) {
            if (!"ALL".equals(filter) && !"PY".equals(filter)) break;
            listPanel.addView(folderRow(dir), topMargin(8));
        }
        List<PySourceSetting.ScriptEntry> entries = PySourceSetting.listScripts();
        boolean any = false;
        for (boolean enabled : new boolean[]{true, false}) {
            boolean headerAdded = false;
            for (PySourceSetting.ScriptEntry entry : entries) {
                if (entry.isEnabled() != enabled) continue;
                if (!matches(entry)) continue;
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

    private boolean matches(PySourceSetting.ScriptEntry entry) {
        if ("ALL".equals(filter)) return true;
        if ("URL".equals(filter)) return entry.getPath().startsWith("http");
        return filter.equals(entry.getType());
    }

    private View folderRow(File dir) {
        LinearLayout row = cardRow();
        CheckBox check = new CheckBox(requireContext());
        check.setChecked(PySourceSetting.isFolderEnabled(dir));
        check.setOnCheckedChangeListener((button, checked) -> {
            try {
                PySourceSetting.setFolderEnabled(dir, checked);
                onChanged();
            } catch (Throwable e) {
                Notify.show(message(e));
                refreshList();
            }
        });
        row.addView(check, wrapWrap());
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
        return row;
    }

    private View entryRow(PySourceSetting.ScriptEntry entry) {
        LinearLayout row = cardRow();
        CheckBox check = new CheckBox(requireContext());
        check.setChecked(entry.isEnabled());
        check.setOnCheckedChangeListener((button, checked) -> {
            try {
                PySourceSetting.setScriptEnabled(entry, checked);
                onChanged();
            } catch (Throwable e) {
                Notify.show(message(e));
                refreshList();
            }
        });
        row.addView(check, wrapWrap());
        LinearLayout texts = new LinearLayout(requireContext());
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(textView(entry.getName(), 15, "#202124"), matchWrap());
        MaterialTextView path = textView(entry.getType() + " · " + entry.getPath(), 12, "#5F6368");
        path.setSingleLine(true);
        path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(path, matchWrap());
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.setOnLongClickListener(v -> { confirmDelete(entry); return true; });
        return row;
    }

    private void confirmDelete(PySourceSetting.ScriptEntry entry) {
        Dialog[] holder = new Dialog[1];
        holder[0] = LightDialog.create(requireContext(), getString(R.string.script_delete_confirm, entry.getName()), null,
                getString(R.string.setting_py_source_delete), view -> {
                    PySourceSetting.deleteScript(entry);
                    onChanged();
                    holder[0].dismiss();
                }, getString(R.string.dialog_negative), null);
        holder[0].show();
    }

    private void onChanged() {
        refreshList();
        VodConfig.get().clear().config(VodConfig.get().getConfig()).load(new Callback() {
        });
    }

    private LinearLayout cardRow() {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ResUtil.dp2px(8), ResUtil.dp2px(8), ResUtil.dp2px(8), ResUtil.dp2px(8));
        return row;
    }

    private MaterialButton chip(String text) {
        MaterialButton button = new MaterialButton(requireContext());
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(14);
        button.setMinWidth(0);
        button.setPadding(ResUtil.dp2px(10), 0, ResUtil.dp2px(10), 0);
        return button;
    }

    private MaterialTextView textView(String text, int sizeSp, String color) {
        MaterialTextView view = new MaterialTextView(requireContext());
        view.setText(text);
        view.setTextSize(sizeSp);
        view.setTextColor(Color.parseColor(color));
        return view;
    }

    private String message(Throwable e) {
        return TextUtils.isEmpty(e.getMessage()) ? getString(R.string.setting_py_source_save_failed) : e.getMessage();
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
