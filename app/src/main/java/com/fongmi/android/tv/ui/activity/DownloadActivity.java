package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.MenuItem;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.databinding.ActivityDownloadBinding;
import com.fongmi.android.tv.download.DownloadCenter;
import com.fongmi.android.tv.ui.adapter.DownloadAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.Notify;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

/**
 * “我的下载”列表（移动端 / Leanback 共用，布局按 flavor 分放，id 一致）。
 *
 * <p>列表每 2 秒刷新一次（进度在变，不等用户手动下拉）；切到后台即停。
 * 点击已下载项直接离线播放这一集，不绕详情页在线加载，断网也能播；
 * 未下载完成时点击只提示状态。暂停/继续/删除直接调 DownloadCenter。
 * 长按条目或点「批量管理」进入多选模式（TV 遥控器长按不方便，按钮兜底），
 * 可全选、批量删除；顶部显示条数与已下载占用空间。</p>
 */
public class DownloadActivity extends BaseActivity implements DownloadAdapter.OnClickListener {

    private static final long REFRESH_INTERVAL_MS = 2000;

    private ActivityDownloadBinding mBinding;
    private DownloadAdapter mAdapter;
    private List<Download> mItems = new ArrayList<>();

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
        mBinding.batchManage.setOnClickListener(view -> enterSelectMode(null));
        mBinding.selectAll.setOnClickListener(view -> mAdapter.toggleSelectAll());
        mBinding.deleteSelected.setOnClickListener(view -> confirmDeleteSelected());
        mBinding.cancelSelection.setOnClickListener(view -> exitSelectMode());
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
        mItems = DownloadCenter.getAll();
        // 保留勾选状态：只剔除已被删掉的 id，定时刷新不打扰多选。
        mAdapter.retainSelection(mItems);
        mAdapter.setItems(mItems, () -> mBinding.progressLayout.showContent(true, mAdapter.getItemCount()));
        updateStorageInfo();
        updateSelectionBar();
    }

    /** 顶部存储占用：条数 + 已下载（DONE）总大小。 */
    private void updateStorageInfo() {
        long bytes = 0;
        for (Download item : mItems) {
            if (!item.isDone()) continue;
            bytes += item.getDownloadedBytes() > 0 ? item.getDownloadedBytes() : item.getTotalBytes();
        }
        mBinding.storageInfo.setText(bytes > 0
                ? getString(R.string.download_storage_info, mItems.size(), DownloadAdapter.formatSize(bytes))
                : getString(R.string.download_storage_count, mItems.size()));
    }

    private void enterSelectMode(Download preselect) {
        if (mItems.isEmpty()) {
            Notify.show(R.string.download_empty);
            return;
        }
        if (!mAdapter.isSelectMode()) mAdapter.setSelectMode(true);
        if (preselect != null && !mAdapter.isSelected(preselect)) mAdapter.toggleSelected(preselect);
        updateSelectionBar();
    }

    private void exitSelectMode() {
        mAdapter.setSelectMode(false);
        updateSelectionBar();
    }

    private void updateSelectionBar() {
        boolean selecting = mAdapter != null && mAdapter.isSelectMode();
        mBinding.headerBar.setVisibility(selecting ? View.GONE : View.VISIBLE);
        mBinding.selectionBar.setVisibility(selecting ? View.VISIBLE : View.GONE);
        if (selecting) {
            int count = mAdapter.getSelectedCount();
            mBinding.selectedCount.setText(getString(R.string.download_selected_count, count));
            mBinding.deleteSelected.setEnabled(count > 0);
        }
    }

    private void confirmDeleteSelected() {
        List<Download> selected = new ArrayList<>();
        for (Download item : mItems) if (mAdapter.isSelected(item)) selected.add(item);
        if (selected.isEmpty()) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.download_delete)
                .setMessage(getString(R.string.download_delete_selected_confirm, selected.size()))
                .setNegativeButton(R.string.dialog_negative, null)
                .setPositiveButton(R.string.dialog_positive, (dialog, which) -> {
                    for (Download item : selected) DownloadCenter.remove(item);
                    exitSelectMode();
                    refresh();
                })
                .show();
    }

    @Override
    public void onItemClick(Download item) {
        if (mAdapter.isSelectMode()) {
            mAdapter.toggleSelected(item);
            return;
        }
        if (!item.isDone()) {
            Notify.show(statusString(item));
            return;
        }
        // 已下载直接离线播放这一集（哔哩式），不绕详情页在线加载，断网也能播。
        VideoActivity.startOffline(this, item.getId(), item.getVodName());
    }

    @Override
    public void onItemLongClick(Download item) {
        if (mAdapter.isSelectMode()) mAdapter.toggleSelected(item);
        else enterSelectMode(item);
    }

    @Override
    public void onSelectionChanged() {
        updateSelectionBar();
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
    protected void onBackInvoked() {
        // 多选模式下返回键先退出多选，不退出页面。
        if (mAdapter != null && mAdapter.isSelectMode()) exitSelectMode();
        else super.onBackInvoked();
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        if (item.getItemId() == android.R.id.home) onBackInvoked();
        return super.onOptionsItemSelected(item);
    }
}
