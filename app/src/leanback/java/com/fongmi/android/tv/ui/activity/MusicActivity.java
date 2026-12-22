package com.fongmi.android.tv.ui.activity;

import android.content.Context;
import android.content.Intent;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;

import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.fragment.MusicFragment;

/**
 * TV 音乐首页宿主：FrameLayout 容器装 MusicFragment。
 * 返回逐级（详情/本地页签→浏览网格→退出）由 fragment 的 backCallback 处理，
 * 本 Activity 不拦截返回键：fragment 在 initEvent 里加入，晚于 BaseActivity
 * 注册其返回回调，fragment 回调启用时优先触发，浏览态禁用时才落到退出。
 */
public class MusicActivity extends BaseActivity {

    private FrameLayout container;

    public static void start(Context context) {
        context.startActivity(new Intent(context, MusicActivity.class));
    }

    @Override
    protected ViewBinding getBinding() {
        container = new FrameLayout(this);
        container.setId(View.generateViewId());
        container.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        return new ViewBinding() {
            @Override
            public View getRoot() {
                return container;
            }
        };
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // 遥控焦点图（方向/菜单/迷你条与搜索态返回）由 fragment 先处理，未消费再走默认逐级返回。
        androidx.fragment.app.Fragment fragment =
                getSupportFragmentManager().findFragmentById(container.getId());
        if (fragment instanceof MusicFragment music && music.handleFocusKey(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    // 不覆写 customWall：同主程序首页，BaseActivity 垫 CustomWallView 壁纸作背景，
    // fragment 根/顶栏透明透出壁纸，不再自带 surface/primaryContainer 拼色底。

    @Override
    protected void initEvent() {
        if (getSupportFragmentManager().findFragmentById(container.getId()) == null) {
            getSupportFragmentManager().beginTransaction()
                    .replace(container.getId(), MusicFragment.newInstance())
                    .commit();
        }
    }
}
