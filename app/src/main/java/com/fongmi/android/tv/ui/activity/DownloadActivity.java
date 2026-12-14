package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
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
import com.fongmi.android.tv.download.DownloadRecovery;
import com.fongmi.android.tv.download.FileDownloadEngine;
import com.fongmi.android.tv.download.OfflineDownloadManager;
import com.fongmi.android.tv.ui.adapter.DownloadAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.Notify;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    private static final int TAB_ALL = 0;
    private static final int TAB_ACTIVE = 1;
    private static final int TAB_DONE = 2;
    private static final int TAB_ERROR = 3;

    /** 当前页签（1DM+ 样式）：默认打开「全部」。 */
    private int mTab = TAB_ALL;
    /** 速度估算：id -> {上次已下字节, 上次采样时刻 uptimeMillis}。 */
    private final Map<String, long[]> mLastSample = new HashMap<>();
    /** 速度估算结果：id -> 字节/秒，算不出（首帧/暂停/回退）时不在表里，界面不显示。 */
    private final Map<String, Long> mSpeeds = new HashMap<>();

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
        mBinding.tabAll.setOnClickListener(view -> switchTab(TAB_ALL));
        mBinding.tabActive.setOnClickListener(view -> switchTab(TAB_ACTIVE));
        mBinding.tabDone.setOnClickListener(view -> switchTab(TAB_DONE));
        mBinding.tabError.setOnClickListener(view -> switchTab(TAB_ERROR));
        mBinding.startAll.setOnClickListener(view -> startAll());
        mBinding.pauseAll.setOnClickListener(view -> pauseAll());
        mBinding.selectAll.setOnClickListener(view -> mAdapter.toggleSelectAll());
        mBinding.deleteSelected.setOnClickListener(view -> confirmDeleteSelected());
        mBinding.cancelSelection.setOnClickListener(view -> exitSelectMode());
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 打开下载页时把排队中但没在跑的任务重新入队，避免卡在等待下载。
        FileDownloadEngine.restore();
        // 重装后 Room 记录丢失：扫描下载目录补建之前下载/未完成的记录，补完刷新列表。
        DownloadRecovery.scanAndRestore(this::refresh);
        App.post(mRefresh, REFRESH_INTERVAL_MS);
    }

    @Override
    protected void onPause() {
        App.removeCallbacks(mRefresh);
        super.onPause();
    }

    private void switchTab(int tab) {
        if (mTab == tab) return;
        mTab = tab;
        if (mAdapter.isSelectMode()) exitSelectMode();
        refresh();
    }

    /** 页签过滤：全部=所有，下载中=排队+下载中+暂停，已完成=完成，错误=失败。 */
    private boolean inTab(Download item, int tab) {
        switch (tab) {
            case TAB_ACTIVE:
                return item.getStatus() == Download.QUEUED
                        || item.getStatus() == Download.DOWNLOADING
                        || item.getStatus() == Download.PAUSED;
            case TAB_DONE:
                return item.isDone();
            case TAB_ERROR:
                return item.isFailed();
            default:
                return true;
        }
    }

    private List<Download> tabItems() {
        List<Download> list = new ArrayList<>();
        for (Download item : mItems) if (inTab(item, mTab)) list.add(item);
        if (mTab == TAB_DONE) sortDoneBySeries(list);
        return list;
    }

    /**
     * 已完成列表按剧集分类排列：同一剧名一组，组内按集序号升序
     * （无序号的排组尾按集名），组间按该剧最近下载时间倒序、剧名兜底。
     */
    private void sortDoneBySeries(List<Download> list) {
        Map<String, Long> latest = new HashMap<>();
        for (Download item : list) {
            String key = seriesKey(item);
            latest.merge(key, item.getCreateTime(), Math::max);
        }
        list.sort(Comparator
                .comparingLong((Download item) -> latest.getOrDefault(seriesKey(item), 0L)).reversed()
                .thenComparing(DownloadActivity::seriesKey)
                .thenComparingInt(item -> episodeNumber(item.getEpisodeName()) < 0 ? 1 : 0)
                .thenComparingInt(item -> episodeNumber(item.getEpisodeName()))
                .thenComparing(item -> item.getEpisodeName() == null ? "" : item.getEpisodeName())
                .thenComparingLong(Download::getCreateTime));
    }

    private static String seriesKey(Download item) {
        String name = item.getVodName();
        return name == null || name.trim().isEmpty() ? "未知剧集" : name.trim();
    }

    /** 从集名提取集序号：第12集/EP12/12/第十二集；提不出返回 -1。 */
    static int episodeNumber(String name) {
        if (name == null) return -1;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*(\\d+)\\s*[集话期回]").matcher(name);
        if (m.find()) return parseIntSafe(m.group(1));
        m = java.util.regex.Pattern.compile("(?i)(?:EP|E)\\s*(\\d+)").matcher(name);
        if (m.find()) return parseIntSafe(m.group(1));
        m = java.util.regex.Pattern.compile("第\\s*([零一二三四五六七八九十百]+)\\s*[集话期回]").matcher(name);
        if (m.find()) return chineseNumber(m.group(1));
        m = java.util.regex.Pattern.compile("\\d+").matcher(name);
        if (m.find()) return parseIntSafe(m.group());
        return -1;
    }

    private static int parseIntSafe(String text) {
        try {
            long value = Long.parseLong(text);
            return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 中文数字（一~九百九十九）转整数，解析不了返回 -1。 */
    private static int chineseNumber(String text) {
        int result = 0, digit = 0;
        for (char c : text.toCharArray()) {
            int value = "零一二三四五六七八九".indexOf(c);
            if (value >= 0) {
                digit = value;
            } else if (c == '十') {
                result += (digit == 0 ? 1 : digit) * 10;
                digit = 0;
            } else if (c == '百') {
                result += (digit == 0 ? 1 : digit) * 100;
                digit = 0;
            } else {
                return -1;
            }
        }
        return result + digit;
    }

    private void updateTabs() {
        int active = 0, done = 0, error = 0;
        for (Download item : mItems) {
            if (inTab(item, TAB_ACTIVE)) active++;
            else if (item.isDone()) done++;
            else if (item.isFailed()) error++;
        }
        android.widget.TextView[] tabs = {mBinding.tabAll, mBinding.tabActive, mBinding.tabDone, mBinding.tabError};
        tabs[TAB_ALL].setText(getString(R.string.download_tab_all_count, mItems.size()));
        tabs[TAB_ACTIVE].setText(getString(R.string.download_tab_active_count, active));
        tabs[TAB_DONE].setText(getString(R.string.download_tab_done_count, done));
        tabs[TAB_ERROR].setText(getString(R.string.download_tab_error_count, error));
        for (int i = 0; i < tabs.length; i++) {
            boolean selected = mTab == i;
            tabs[i].setBackgroundResource(selected ? R.drawable.shape_download_tab_selected : R.drawable.shape_download_tab_unselected);
            tabs[i].setTextColor(selected ? 0xFFFFFFFF : 0xFFB8B0D0);
        }
    }

    /** 全部开始：暂停/失败/排队任务逐个重新入队（失败走 DownloadCenter.resume 重试逻辑）。 */
    private void startAll() {
        for (Download item : new ArrayList<>(mItems)) {
            int status = item.getStatus();
            if (status == Download.PAUSED || status == Download.FAILED || status == Download.QUEUED) {
                DownloadCenter.resume(item.getId());
            }
        }
        refresh();
    }

    /** 全部暂停：排队/下载中任务逐个暂停。 */
    private void pauseAll() {
        for (Download item : new ArrayList<>(mItems)) {
            int status = item.getStatus();
            if (status == Download.QUEUED || status == Download.DOWNLOADING) {
                DownloadCenter.pause(item.getId());
            }
        }
        refresh();
    }

    private void refresh() {
        mItems = DownloadCenter.getAll();
        syncLiveState();
        mAdapter.setSpeeds(mSpeeds);
        // 保留勾选状态：只剔除已被删掉的 id，定时刷新不打扰多选。
        mAdapter.retainSelection(mItems);
        List<Download> shown = tabItems();
        mAdapter.setGrouped(mTab == TAB_DONE);
        mAdapter.setItems(shown, () -> mBinding.progressLayout.showContent());
        mBinding.emptyText.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        mBinding.emptyText.setText(mTab == TAB_DONE ? R.string.download_empty_done
                : mTab == TAB_ACTIVE ? R.string.download_empty_active
                : mTab == TAB_ERROR ? R.string.download_empty_error
                : R.string.download_empty);
        updateTabs();
        updateStorageInfo();
        updateSelectionBar();
    }

    /**
     * Media3 的 onDownloadChanged 不可靠地推送进度（下载中 Room 里 status/bytes
     * 长期不更新，列表一直显示等待下载），所以刷新时主动拉 Media3 索引的实时状态
     * 覆盖条目对象，状态映射与 DownloadCenter.ProgressListener 一致，并同步回 Room。
     * 已完成条目跳过（终态已同步）；Media3 里查不到（还没入队/已被移除）保持 Room 值。
     */
    private void syncLiveState() {
        long now = SystemClock.uptimeMillis();
        Set<String> liveIds = new HashSet<>();
        for (Download item : mItems) {
            if (item.isDone()) continue;
            // 本地文件引擎的条目进度已写 Room，直接读 Room；只用已下字节估算速度，不拉 Media3 状态覆盖。
            if (FileDownloadEngine.isActive(item.getId())) {
                if (item.getStatus() == Download.DOWNLOADING) {
                    liveIds.add(item.getId());
                    updateSpeed(item.getId(), item.getDownloadedBytes(), now);
                }
                continue;
            }
            androidx.media3.exoplayer.offline.Download media3 = OfflineDownloadManager.getDownload(item.getId());
            if (media3 == null) continue;
            int status;
            switch (media3.state) {
                case androidx.media3.exoplayer.offline.Download.STATE_QUEUED:
                    status = Download.QUEUED;
                    break;
                case androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING:
                    status = Download.DOWNLOADING;
                    break;
                case androidx.media3.exoplayer.offline.Download.STATE_STOPPED:
                    status = media3.stopReason != androidx.media3.exoplayer.offline.Download.STOP_REASON_NONE
                            ? Download.PAUSED : Download.QUEUED;
                    break;
                case androidx.media3.exoplayer.offline.Download.STATE_COMPLETED:
                    status = Download.DONE;
                    break;
                case androidx.media3.exoplayer.offline.Download.STATE_FAILED:
                    status = Download.FAILED;
                    break;
                default:
                    // STATE_REMOVING / STATE_RESTARTING：不动，等移除/重建。
                    continue;
            }
            long downloaded = media3.getBytesDownloaded();
            long total = media3.contentLength;
            if (status == Download.DONE && total > 0) downloaded = total;
            boolean changed = item.getStatus() != status
                    || item.getDownloadedBytes() != downloaded
                    || item.getTotalBytes() != total;
            item.setStatus(status);
            item.setDownloadedBytes(downloaded);
            item.setTotalBytes(total);
            item.setLivePercent((int) media3.getPercentDownloaded());
            if (status == Download.DOWNLOADING || status == Download.DONE) item.setFailureReason(null);
            if (changed) {
                try {
                    item.save();
                } catch (Exception ignored) {
                    // 同步回 Room 失败不影响本次列表显示，下轮刷新再试。
                }
            }
            if (status == Download.DOWNLOADING) {
                liveIds.add(item.getId());
                updateSpeed(item.getId(), downloaded, now);
            }
        }
        // 不再下载中的条目清掉采样与速度，避免残留旧速度。
        mLastSample.keySet().retainAll(liveIds);
        mSpeeds.keySet().retainAll(liveIds);
    }

    /** 用相邻两次刷新的已下字节差估算速度；间隔太短保留旧采样拉长窗口。 */
    private void updateSpeed(String id, long downloaded, long now) {
        long[] last = mLastSample.get(id);
        if (last == null) {
            mLastSample.put(id, new long[]{downloaded, now});
            return;
        }
        long elapsed = now - last[1];
        if (elapsed < 500) return;
        long delta = downloaded - last[0];
        if (delta > 0) mSpeeds.put(id, delta * 1000 / elapsed);
        else mSpeeds.remove(id);
        last[0] = downloaded;
        last[1] = now;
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
        if (tabItems().isEmpty()) {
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
        // 1DM+ 操作：点行下载中暂停、已暂停/失败继续、已完成播放。
        if (!item.isDone()) {
            onPauseResume(item);
            return;
        }
        // 已下载直接离线播放这一集，不绕详情页在线加载，断网也能播。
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
