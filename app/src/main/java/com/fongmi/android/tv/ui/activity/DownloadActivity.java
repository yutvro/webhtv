package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.MenuItem;

import androidx.annotation.NonNull;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.databinding.ActivityDownloadBinding;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.download.DownloadCenter;
import com.fongmi.android.tv.ui.adapter.DownloadAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.Notify;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * “我的下载”列表（移动端 / Leanback 共用，布局按 flavor 分放）。
 *
 * <p>列表每 2 秒刷新一次（进度在变，不等用户手动下拉）；切到后台即停。
 * 点击已下载项打开对应详情页，由详情页的离线路由决定播缓存还是在线；
 * 未下载完成时点击只提示状态，不直接播。暂停/继续/删除直接调 DownloadCenter。</p>
 */
public class DownloadActivity extends BaseActivity implements DownloadAdapter.OnClickListener {

    private static final long REFRESH_INTERVAL_MS = 2000;

    private ActivityDownloadBinding mBinding;
    private DownloadAdapter mAdapter;

    private final Runnable mRefresh = new Runnable() {
        @Override
        public void run() {
            refresh();
            App.post(this, REFRESH_INTERVAL_MS);
        }
    };

    public static void start(Activity activity) {
        activity.startActivity(new Intent(activity, DownloadActivity.class));
    }

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivityDownloadBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        Toolbar toolbar = findViewById(R.id.toolbar);
        if (toolbar != null) {
            setSupportActionBar(toolbar);
            if (getSupportActionBar() != null) getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }
        mBinding.recycler.setHasFixedSize(true);
        mBinding.recycler.setLayoutManager(new LinearLayoutManager(this));
        mBinding.recycler.setAdapter(mAdapter = new DownloadAdapter(this));
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        App.post(mRefresh, REFRESH_INTERVAL_MS);
    }

    @Override
    protected void onPause() {
        App.removeCallbacks(mRefresh);
        super.onPause();
    }

    private void refresh() {
        mAdapter.setItems(DownloadCenter.getAll(), () -> mBinding.progressLayout.showContent(true, mAdapter.getItemCount()));
    }

    @Override
    public void onItemClick(Download item) {
        if (!item.isDone()) {
            Notify.show(statusString(item));
            return;
        }
        History history = History.find(item.getHistoryKey());
        if (history != null) {
            VideoActivity.start(this, history.getSiteKey(), history.getVodId(), history.getVodName(), history.getVodPic());
            return;
        }
        String[] parts = item.getHistoryKey().split(AppDatabase.SYMBOL);
        if (parts.length < 2) return;
        VideoActivity.start(this, parts[0], parts[1], item.getVodName());
    }

    @Override
    public void onPauseResume(Download item) {
        if (item.isPaused() || item.isFailed() || item.getStatus() == Download.CANCELLED) DownloadCenter.resume(item.getId());
        else DownloadCenter.pause(item.getId());
        refresh();
    }

    @Override
    public void onDelete(Download item) {
        new MaterialAlertDialogBuilder(this).setTitle(R.string.download_delete).setMessage(item.getVodName()).setNegativeButton(R.string.dialog_negative, null).setPositiveButton(R.string.dialog_positive, (dialog, which) -> {
            DownloadCenter.remove(item);
            refresh();
        }).show();
    }

    private int statusString(Download item) {
        switch (item.getStatus()) {
            case Download.QUEUED:
                return R.string.download_queued;
            case Download.DOWNLOADING:
                return R.string.download_downloading;
            case Download.PAUSED:
                return R.string.download_paused;
            case Download.DONE:
                return R.string.download_done;
            case Download.FAILED:
                return R.string.download_failed;
            case Download.CANCELLED:
                return R.string.download_cancelled;
            default:
                return R.string.download_queued;
        }
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        if (item.getItemId() == android.R.id.home) onBackInvoked();
        return super.onOptionsItemSelected(item);
    }
}
