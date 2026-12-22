package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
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
import com.google.android.material.textfield.TextInputLayout;
import com.google.android.material.textview.MaterialTextView;

import java.io.File;
import java.util.List;

/**
 * 手机版 PY 源导入：粘贴 .py 链接或选本地 .py 文件，生成真 Site 混入站点列表。
 * 每次增删改后重载 VodConfig（同时清掉 PyLoader 缓存的旧蜘蛛），与站点注入同一刷新方式。
 */
public class PySourceDialog extends DialogFragment {

    private Runnable callback;
    private LinearLayout listPanel;
    private TextInputEditText nameInput;
    private TextInputEditText urlInput;
    private TextInputEditText extInput;
    private MaterialButton importUrlButton;
    private MaterialButton importFileButton;
    private MaterialButton cancelEditButton;
    private String editingId;

    public static void show(Fragment fragment, Runnable callback) {
        if (fragment == null || !fragment.isAdded() || fragment.isStateSaved() || fragment.getActivity() == null || fragment.getChildFragmentManager().isStateSaved()) return;
        PySourceDialog dialog = new PySourceDialog();
        dialog.callback = callback;
        dialog.show(fragment.getChildFragmentManager(), null);
    }

    private final ActivityResultLauncher<Intent> launcher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
        List<String> paths = FileChooser.getPathsFromIntent(result.getData());
        if (paths.isEmpty()) return;
        try {
            File source = Path.local(paths.get(0));
            PySourceSetting.importFile(source, text(nameInput), text(extInput));
            onChanged(R.string.setting_py_source_added);
            clearForm();
        } catch (Throwable e) {
            Notify.show(message(e));
        }
    });

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        return LightDialog.create(requireContext(), getString(R.string.setting_py_source), createContent(), getString(R.string.dialog_positive), null, null, null);
    }

    private View createContent() {
        LinearLayout root = new LinearLayout(requireContext());
        root.setOrientation(LinearLayout.VERTICAL);

        MaterialTextView hint = textView(getString(R.string.setting_py_source_hint), 13, ResUtil.colorOnSurfaceVariant(requireContext()));
        root.addView(hint, matchWrap());

        listPanel = new LinearLayout(requireContext());
        listPanel.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listParams = matchWrap();
        listParams.topMargin = ResUtil.dp2px(12);
        root.addView(listPanel, listParams);

        nameInput = input(getString(R.string.setting_py_source_name), false);
        urlInput = input(getString(R.string.setting_py_source_url), false);
        extInput = input(getString(R.string.setting_py_source_ext), true);
        root.addView(layout(nameInput), topMargin(16));
        root.addView(layout(urlInput), topMargin(8));
        root.addView(layout(extInput), topMargin(8));

        importUrlButton = button(getString(R.string.setting_py_source_import_url), true);
        importUrlButton.setOnClickListener(view -> importUrl());
        root.addView(importUrlButton, topMargin(12));

        importFileButton = button(getString(R.string.setting_py_source_import_file), false);
        importFileButton.setOnClickListener(view -> FileChooser.from(launcher).show("*/*", new String[]{"text/x-python", "text/plain", "application/octet-stream", "*/*"}));
        root.addView(importFileButton, topMargin(8));

        cancelEditButton = button(getString(R.string.setting_py_source_cancel_edit), false);
        cancelEditButton.setVisibility(View.GONE);
        cancelEditButton.setOnClickListener(view -> clearForm());
        root.addView(cancelEditButton, topMargin(8));

        ScrollView scroll = new ScrollView(requireContext());
        scroll.setFillViewport(true);
        scroll.addView(root, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        refreshList();
        return scroll;
    }

    private void importUrl() {
        try {
            if (editingId != null) {
                PySourceSetting.update(editingId, text(nameInput), text(urlInput), text(extInput));
                onChanged(R.string.setting_py_source_updated);
            } else {
                boolean updated = PySourceSetting.importUrl(text(urlInput), text(nameInput), text(extInput));
                onChanged(updated ? R.string.setting_py_source_updated : R.string.setting_py_source_added);
            }
            clearForm();
        } catch (Throwable e) {
            Notify.show(message(e));
        }
    }

    private void startEdit(PySourceSetting.Item item) {
        editingId = item.getId();
        nameInput.setText(item.getName());
        urlInput.setText(item.isUrl() ? item.getUrl() : "");
        urlInput.setEnabled(item.isUrl());
        extInput.setText(item.getExt());
        importUrlButton.setText(R.string.setting_py_source_save);
        importFileButton.setVisibility(View.GONE);
        cancelEditButton.setVisibility(View.VISIBLE);
    }

    private void clearForm() {
        editingId = null;
        nameInput.setText("");
        urlInput.setText("");
        urlInput.setEnabled(true);
        extInput.setText("");
        importUrlButton.setText(R.string.setting_py_source_import_url);
        importFileButton.setVisibility(View.VISIBLE);
        cancelEditButton.setVisibility(View.GONE);
    }

    private void confirmDelete(PySourceSetting.Item item) {
        Dialog[] holder = new Dialog[1];
        holder[0] = LightDialog.create(requireContext(), getString(R.string.setting_py_source_delete_confirm, item.getName()), null,
                getString(R.string.setting_py_source_delete), view -> {
                    try {
                        PySourceSetting.delete(item.getId());
                        if (item.getId().equals(editingId)) clearForm();
                        onChanged(R.string.setting_py_source_deleted);
                    } catch (Throwable e) {
                        Notify.show(message(e));
                    }
                    holder[0].dismiss();
                }, getString(R.string.dialog_negative), null);
        holder[0].show();
    }

    private void onChanged(int messageRes) {
        Notify.show(messageRes);
        refreshList();
        // 重载配置让站点列表立即增删，并清掉 PyLoader 里按 key 缓存的旧蜘蛛/ext。
        VodConfig.get().clear().config(VodConfig.get().getConfig()).load(new Callback() {
        });
        if (callback != null) callback.run();
    }

    private void refreshList() {
        if (listPanel == null) return;
        listPanel.removeAllViews();
        List<PySourceSetting.Item> items = PySourceSetting.load().getItems();
        if (items.isEmpty()) {
            listPanel.addView(textView(getString(R.string.setting_py_source_empty), 14, ResUtil.colorOnSurfaceVariant(requireContext())), matchWrap());
            return;
        }
        for (PySourceSetting.Item item : items) listPanel.addView(itemRow(item), topMargin(8));
    }

    private View itemRow(PySourceSetting.Item item) {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(requireContext());
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(textView(item.getName(), 15, ResUtil.colorOnSurface(requireContext())), matchWrap());
        String source = getString(item.isUrl() ? R.string.setting_py_source_from_url : R.string.setting_py_source_from_file)
                + " · " + (item.isUrl() ? item.getUrl() : item.getFile());
        MaterialTextView sourceView = textView(source, 12, ResUtil.colorOnSurfaceVariant(requireContext()));
        sourceView.setSingleLine(true);
        sourceView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(sourceView, matchWrap());
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        MaterialButton edit = smallButton(getString(R.string.setting_py_source_edit));
        edit.setOnClickListener(view -> startEdit(item));
        row.addView(edit, wrapWrap());

        MaterialButton delete = smallButton(getString(R.string.setting_py_source_delete));
        delete.setOnClickListener(view -> confirmDelete(item));
        row.addView(delete, wrapWrap());
        return row;
    }

    private MaterialTextView textView(String text, int sizeSp, int color) {
        MaterialTextView view = new MaterialTextView(requireContext());
        view.setText(text);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        return view;
    }

    private TextInputEditText input(String hint, boolean multiLine) {
        TextInputEditText edit = new TextInputEditText(requireContext());
        edit.setHint(hint);
        edit.setTextColor(ResUtil.colorOnSurface(requireContext()));
        edit.setHintTextColor(ResUtil.colorOnSurfaceVariant(requireContext()));
        edit.setGravity(multiLine ? Gravity.START | Gravity.TOP : Gravity.CENTER_VERTICAL);
        edit.setSingleLine(!multiLine);
        edit.setInputType(multiLine
                ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        if (multiLine) edit.setMinLines(2);
        return edit;
    }

    private TextInputLayout layout(TextInputEditText edit) {
        TextInputLayout layout = new TextInputLayout(requireContext());
        layout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        layout.setBoxBackgroundColor(ResUtil.colorSurfaceVariant(requireContext()));
        layout.setBoxStrokeColor(ResUtil.getColor(R.color.dialog_outlined_button_stroke));
        layout.setHintTextColor(ColorStateList.valueOf(ResUtil.colorOnSurfaceVariant(requireContext())));
        layout.setHint(edit.getHint());
        edit.setHint(null);
        layout.addView(edit, new TextInputLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return layout;
    }

    private MaterialButton button(String text, boolean primary) {
        MaterialButton button = new MaterialButton(requireContext());
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(15);
        if (!primary) {
            button.setBackgroundColor(Color.TRANSPARENT);
            button.setTextColor(ResUtil.colorOnSurface(requireContext()));
        }
        return button;
    }

    private MaterialButton smallButton(String text) {
        MaterialButton button = button(text, false);
        button.setTextSize(14);
        button.setMinWidth(ResUtil.dp2px(56));
        button.setPadding(ResUtil.dp2px(8), 0, ResUtil.dp2px(8), 0);
        return button;
    }

    private String text(TextInputEditText edit) {
        return edit.getText() == null ? "" : edit.getText().toString().trim();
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
