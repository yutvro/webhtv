package com.fongmi.android.tv.ui.base;

import android.view.KeyEvent;
import android.view.SoundEffectConstants;
import android.view.View;
import android.view.ViewConfiguration;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Vod;

import java.util.function.BooleanSupplier;

/**
 * 电视影片卡片的统一按键处理：短按 OK 点击、长按 OK 触发长按菜单。
 *
 * <p>不依赖 View 自带 longClick（遥控长按在部分电视上不触发或与点击竞态）：
 * 确认键按下时自己计时，达到系统长按时长触发 onLongClick 并吞掉松开时的点击；
 * 短按松开时才触发 onClick。触摸/鼠标长按仍走 View 的 OnLongClickListener，
 * 两条路径共用同一状态防重复弹窗。绑定时把 Vod 存进 root tag，
 * 卡片回收重绑后旧状态靠 tag 比对失效。</p>
 */
public final class VodPress {

    private VodPress() {
    }

    public static void bind(View root, Vod item, Runnable onClick, BooleanSupplier onLongClick) {
        bind(root, item, onClick, onLongClick, null);
    }

    public static void bind(View root, Vod item, Runnable onClick, BooleanSupplier onLongClick, View.OnKeyListener extraKey) {
        Object old = root.getTag(R.id.vod_press_state);
        if (old instanceof State) root.removeCallbacks(((State) old).longRunnable);
        State state = new State(root, item, onClick, onLongClick);
        root.setTag(R.id.vod_press_state, state);
        root.setTag(R.id.vod_item, item);
        root.setLongClickable(true);
        root.setOnClickListener(v -> state.click());
        root.setOnLongClickListener(v -> state.longPress());
        root.setOnKeyListener((v, keyCode, event) -> state.key(keyCode, event, extraKey));
    }

    /** 回收时清掉 tag，避免旧状态回调误触发。 */
    public static void clear(View root) {
        if (root == null) return;
        Object old = root.getTag(R.id.vod_press_state);
        if (old instanceof State) root.removeCallbacks(((State) old).longRunnable);
        root.setTag(R.id.vod_press_state, null);
        root.setTag(R.id.vod_item, null);
    }

    private static boolean isConfirmKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER;
    }

    private static final class State {

        private final View root;
        private final Vod item;
        private final Runnable onClick;
        private final BooleanSupplier onLongClick;
        private final Runnable longRunnable = this::fireLong;
        private boolean keyDown;
        private boolean longFired;
        private boolean suppressClick;

        State(View root, Vod item, Runnable onClick, BooleanSupplier onLongClick) {
            this.root = root;
            this.item = item;
            this.onClick = onClick;
            this.onLongClick = onLongClick;
        }

        /** 卡片已被回收重绑到别的影片时，旧状态的回调一律失效。 */
        private boolean stale() {
            return root.getTag(R.id.vod_item) != item;
        }

        void click() {
            if (stale()) return;
            if (suppressClick) {
                suppressClick = false;
                longFired = false;
                return;
            }
            if (onClick != null) onClick.run();
        }

        boolean longPress() {
            if (stale()) return false;
            fireLong();
            // 触摸长按没有按键松开来清标记，延时清掉，避免下一次短按被吞。
            root.postDelayed(() -> {
                if (!keyDown) {
                    suppressClick = false;
                    longFired = false;
                }
            }, 700);
            return true;
        }

        private void fireLong() {
            if (stale() || longFired) return;
            longFired = true;
            suppressClick = true;
            if (onLongClick != null) onLongClick.getAsBoolean();
        }

        boolean key(int keyCode, KeyEvent event, View.OnKeyListener extraKey) {
            if (!isConfirmKey(keyCode)) {
                return extraKey != null && extraKey.onKey(root, keyCode, event);
            }
            if (stale()) return false;
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    keyDown = true;
                    longFired = false;
                    suppressClick = false;
                    root.removeCallbacks(longRunnable);
                    root.postDelayed(longRunnable, ViewConfiguration.getLongPressTimeout());
                } else if (keyDown && !longFired
                        && event.getEventTime() - event.getDownTime() >= ViewConfiguration.getLongPressTimeout()) {
                    // 计时回调被主线程繁忙耽误时，重复按键事件也能兜底触发长按。
                    root.removeCallbacks(longRunnable);
                    fireLong();
                }
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                root.removeCallbacks(longRunnable);
                boolean wasDown = keyDown;
                keyDown = false;
                if (longFired) {
                    // 长按已弹菜单，松开不触发点击进详情。
                    longFired = false;
                    suppressClick = false;
                    return true;
                }
                if (wasDown) {
                    root.playSoundEffect(SoundEffectConstants.CLICK);
                    click();
                }
                return true;
            }
            return true;
        }
    }
}
