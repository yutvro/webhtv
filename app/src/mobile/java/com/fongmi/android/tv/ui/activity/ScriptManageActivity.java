package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ActivityScriptManageBinding;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.fragment.ScriptManageFragment;

/** 脚本管理全屏页：接口管理 / 脚本管理 / 站点管理 / 本地化，返回回首页。 */
public class ScriptManageActivity extends BaseActivity {

    private ActivityScriptManageBinding mBinding;

    public static void start(Activity activity) {
        activity.startActivity(new Intent(activity, ScriptManageActivity.class));
    }

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivityScriptManageBinding.inflate(getLayoutInflater());
    }

    @Override
    protected boolean customWall() {
        return false;
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        if (savedInstanceState == null) {
            getSupportFragmentManager().beginTransaction()
                    .replace(R.id.container, new ScriptManageFragment())
                    .commit();
        }
    }
}
