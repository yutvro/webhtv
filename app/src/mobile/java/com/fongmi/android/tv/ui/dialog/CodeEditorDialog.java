package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.textview.MaterialTextView;

import java.nio.charset.StandardCharsets;

/**
 * 代码/JSON 全文编辑器（自写等效实现，不引入第三方编辑器依赖）。
 *
 * <p>行号栏与编辑区位于同一个 {@link ScrollView} 内，天然同步滚动；行号按编辑区
 * 实际排版（Layout）生成，自动换行的续行留空，保证行号与逻辑行对齐。
 * 内容超过 1MB 时直接提示且不打开，绝不截断，避免保存时丢数据。</p>
 */
public final class CodeEditorDialog {

    public interface OnSave {
        /** 返回 true 关闭对话框；返回 false 不关闭（校验失败提示由调用方负责）。 */
        boolean onSave(String text);
    }

    private static final int MAX_BYTES = 1024 * 1024;

    private CodeEditorDialog() {
    }

    public static void show(Context context, String title, String initialText, OnSave onSave) {
        if (context == null) return;
        if (context instanceof Activity) {
            Activity activity = (Activity) context;
            if (activity.isFinishing() || activity.isDestroyed()) return;
        }
        String initial = initialText == null ? "" : initialText;
        if (isTooLarge(initial)) {
            Toast.makeText(context, "内容过大（超过 1MB），无法打开编辑", Toast.LENGTH_LONG).show();
            return;
        }
        new Editor(context, title, initial, onSave).open();
    }

    private static boolean isTooLarge(String text) {
        int length = text.length();
        // UTF-8 每字符至少 1 字节、至多 3 字节（代理对为 4 字节/2 字符），
        // 只在可能超限时才编码计算，避免大文本无谓拷贝。
        if (length > MAX_BYTES) return true;
        if (length <= MAX_BYTES / 3) return false;
        return text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES;
    }

    private static final class Editor {

        private final Context context;
        private final String title;
        private final String initial;
        private final OnSave onSave;

        private Dialog dialog;
        private ScrollView scroll;
        private LinearLayout row;
        private TextView gutter;
        private CodeEditText editor;
        private boolean confirmShowing;
        private boolean gutterPending;
        private String lastGutterText = "";

        Editor(Context context, String title, String initial, OnSave onSave) {
            this.context = context;
            this.title = title;
            this.initial = initial;
            this.onSave = onSave;
        }

        void open() {
            dialog = new Dialog(context) {
                @Override
                public void onBackPressed() {
                    Editor.this.attemptClose();
                }
            };
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setContentView(createRoot());
            dialog.setCanceledOnTouchOutside(false);
            dialog.setCancelable(true);
            dialog.show();

            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(new ColorDrawable(ResUtil.colorSurface(context)));
                window.getDecorView().setPadding(0, 0, 0, 0);
                // ADJUST_RESIZE：键盘弹出时窗口收缩，底部取消/保存栏始终在键盘上方；
                // STATE_HIDDEN：打开时先看内容不弹键盘，点击编辑区再输入。
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                        | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
                window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            }
            editor.requestFocus();
            editor.setSelection(0);
            scroll.post(() -> scroll.scrollTo(0, 0));
            scheduleGutterUpdate();
        }

        private View createRoot() {
            LinearLayout root = new LinearLayout(context);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(ResUtil.colorSurface(context));
            root.addView(titleView(), matchWrap());
            root.addView(divider(), matchHeight(ResUtil.dp2px(1)));
            root.addView(editorArea(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            root.addView(divider(), matchHeight(ResUtil.dp2px(1)));
            root.addView(bottomBar(), matchWrap());
            return root;
        }

        private View titleView() {
            MaterialTextView view = new MaterialTextView(context);
            view.setText(TextUtils.isEmpty(title) ? "编辑" : title);
            view.setTextColor(ResUtil.colorOnSurface(context));
            view.setTextSize(17);
            view.setTypeface(Typeface.DEFAULT_BOLD);
            view.setSingleLine(true);
            view.setEllipsize(TextUtils.TruncateAt.END);
            view.setGravity(Gravity.CENTER_VERTICAL);
            view.setPadding(ResUtil.dp2px(16), ResUtil.dp2px(14), ResUtil.dp2px(16), ResUtil.dp2px(14));
            return view;
        }

        private View divider() {
            View view = new View(context);
            view.setBackgroundColor(ResUtil.colorOutlineVariant(context));
            return view;
        }

        private View editorArea() {
            gutter = new TextView(context);
            gutter.setText("1");
            gutter.setTypeface(Typeface.MONOSPACE);
            gutter.setTextSize(13);
            gutter.setTextColor(ResUtil.colorOnSurfaceVariant(context));
            gutter.setBackgroundColor(ResUtil.colorSurfaceVariant(context));
            gutter.setGravity(Gravity.END | Gravity.TOP);
            gutter.setIncludeFontPadding(false);
            gutter.setLineSpacing(ResUtil.dp2px(2), 1.0f);
            gutter.setHorizontallyScrolling(false);
            gutter.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            gutter.setPadding(ResUtil.dp2px(8), ResUtil.dp2px(12), ResUtil.dp2px(8), ResUtil.dp2px(12));

            editor = new CodeEditText(context);
            editor.setText(initial);
            editor.setHint("在此输入内容");
            editor.setHintTextColor(ResUtil.colorOnSurfaceVariant(context));
            editor.setTypeface(Typeface.MONOSPACE);
            editor.setTextSize(13);
            editor.setTextColor(ResUtil.colorOnSurface(context));
            editor.setBackgroundColor(ResUtil.colorSurface(context));
            editor.setHighlightColor(ResUtil.colorPrimaryContainer(context));
            editor.setGravity(Gravity.START | Gravity.TOP);
            editor.setIncludeFontPadding(false);
            editor.setLineSpacing(ResUtil.dp2px(2), 1.0f);
            editor.setSingleLine(false);
            editor.setHorizontallyScrolling(false);
            editor.setVerticalScrollBarEnabled(false);
            editor.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            // 横屏禁止输入法全屏提取模式，避免遮住标题与保存按钮。
            editor.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
            editor.setContentDescription("代码编辑区");
            editor.setPadding(ResUtil.dp2px(8), ResUtil.dp2px(12), ResUtil.dp2px(12), ResUtil.dp2px(12));
            editor.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                }

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    scheduleGutterUpdate();
                }
            });
            editor.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                // 宽度变化会改变换行位置，行号留空行需按新排版重算。
                if (right - left != oldRight - oldLeft) scheduleGutterUpdate();
            });

            View gutterDivider = divider();

            row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBackgroundColor(ResUtil.colorSurface(context));
            row.addView(gutter, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
            row.addView(gutterDivider, new LinearLayout.LayoutParams(
                    ResUtil.dp2px(1), ViewGroup.LayoutParams.MATCH_PARENT));
            row.addView(editor, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1));

            scroll = new ScrollView(context);
            scroll.setFillViewport(true);
            scroll.setVerticalScrollBarEnabled(true);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            scroll.setBackgroundColor(ResUtil.colorSurface(context));
            scroll.addView(row, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            // 内容较短时行号栏/编辑区仍铺满可视高度；键盘弹出高度变化时同步收缩。
            scroll.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                int height = bottom - top;
                if (height > 0 && row.getMinimumHeight() != height) row.setMinimumHeight(height);
            });
            return scroll;
        }

        private View bottomBar() {
            LinearLayout bar = new LinearLayout(context);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            bar.setBackgroundColor(ResUtil.colorSurface(context));
            bar.setPadding(ResUtil.dp2px(16), ResUtil.dp2px(8), ResUtil.dp2px(16), ResUtil.dp2px(12));

            MaterialButton cancel = button(context.getString(R.string.dialog_negative), false);
            cancel.setOnClickListener(view -> attemptClose());
            bar.addView(cancel, buttonParams(false));

            MaterialButton save = button("保存", true);
            save.setOnClickListener(view -> save());
            bar.addView(save, buttonParams(true));
            return bar;
        }

        private MaterialButton button(String text, boolean primary) {
            MaterialButton button = new MaterialButton(context);
            button.setAllCaps(false);
            button.setText(text);
            button.setTextSize(15);
            button.setMinWidth(ResUtil.dp2px(88));
            button.setMinHeight(ResUtil.dp2px(40));
            button.setInsetTop(0);
            button.setInsetBottom(0);
            button.setCornerRadius(ResUtil.dp2px(6));
            button.setTextColor(ContextCompat.getColorStateList(context,
                    primary ? R.color.dialog_primary_button_text : R.color.dialog_outlined_button_text));
            button.setBackgroundTintList(ContextCompat.getColorStateList(context,
                    primary ? R.color.dialog_primary_button_bg : R.color.dialog_outlined_button_bg));
            button.setStrokeColor(ContextCompat.getColorStateList(context, R.color.dialog_outlined_button_stroke));
            button.setStrokeWidth(primary ? 0 : ResUtil.dp2px(1));
            return button;
        }

        private LinearLayout.LayoutParams buttonParams(boolean withLeftMargin) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ResUtil.dp2px(40));
            if (withLeftMargin) params.leftMargin = ResUtil.dp2px(12);
            return params;
        }

        private LinearLayout.LayoutParams matchWrap() {
            return new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        private LinearLayout.LayoutParams matchHeight(int height) {
            return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height);
        }

        /**
         * 按编辑区 Layout 的视觉行生成行号：逻辑行首显示序号，自动换行的续行留空，
         * 因此行数变化、换行位置变化后行号仍与正文逐行对齐。
         */
        private void scheduleGutterUpdate() {
            if (gutterPending || editor == null) return;
            gutterPending = true;
            editor.post(() -> {
                gutterPending = false;
                updateGutter();
            });
        }

        private void updateGutter() {
            Layout layout = editor.getLayout();
            CharSequence text = editor.getText();
            if (layout == null || text == null) return;
            StringBuilder builder = new StringBuilder();
            int logical = 0;
            int visualLines = layout.getLineCount();
            for (int i = 0; i < visualLines; i++) {
                int start = layout.getLineStart(i);
                boolean logicalStart = start == 0
                        || (start > 0 && start <= text.length() && text.charAt(start - 1) == '\n');
                if (i > 0) builder.append('\n');
                if (logicalStart) builder.append(++logical);
            }
            if (logical == 0) builder.append(1);
            String next = builder.toString();
            if (!next.equals(lastGutterText)) {
                lastGutterText = next;
                gutter.setText(next);
            }
        }

        private String currentText() {
            return editor.getText() == null ? "" : editor.getText().toString();
        }

        private boolean isDirty() {
            return !currentText().equals(initial);
        }

        private void attemptClose() {
            if (dialog == null || !dialog.isShowing()) return;
            if (!isDirty()) {
                dialog.dismiss();
                return;
            }
            if (confirmShowing) return;
            confirmShowing = true;
            MaterialTextView message = new MaterialTextView(context);
            message.setText("内容已修改，确定放弃并关闭吗？");
            message.setTextColor(ResUtil.colorOnSurfaceVariant(context));
            message.setTextSize(14);
            Dialog[] holder = new Dialog[1];
            holder[0] = LightDialog.create(context, "放弃修改？", message,
                    "放弃", view -> {
                        holder[0].dismiss();
                        dialog.dismiss();
                    },
                    "继续编辑", view -> holder[0].dismiss());
            holder[0].setOnDismissListener(d -> confirmShowing = false);
            holder[0].show();
        }

        private void save() {
            if (onSave == null) {
                dialog.dismiss();
                return;
            }
            boolean ok;
            try {
                ok = onSave.onSave(currentText());
            } catch (Exception e) {
                String detail = TextUtils.isEmpty(e.getMessage()) ? "" : "：" + e.getMessage();
                Toast.makeText(context, "保存失败" + detail, Toast.LENGTH_LONG).show();
                return;
            }
            if (ok) dialog.dismiss();
        }
    }

    /** 带当前行高亮的编辑区；高亮在正文绘制前画，不遮挡文字。 */
    private static final class CodeEditText extends EditText {

        private final Paint currentLinePaint = new Paint();
        private final Rect lineRect = new Rect();

        CodeEditText(Context context) {
            super(context);
            currentLinePaint.setColor(ResUtil.colorSecondaryContainer(context));
        }

        @Override
        protected void onSelectionChanged(int selStart, int selEnd) {
            super.onSelectionChanged(selStart, selEnd);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            Layout layout = getLayout();
            int selection = getSelectionStart();
            if (layout != null && selection >= 0) {
                int line = layout.getLineForOffset(Math.min(selection, length()));
                getLineBounds(line, lineRect);
                canvas.drawRect(0, lineRect.top, getWidth(), lineRect.bottom, currentLinePaint);
            }
            super.onDraw(canvas);
        }
    }
}
