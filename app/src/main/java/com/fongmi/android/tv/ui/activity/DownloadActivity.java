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
import com.fongmi.android.tv.download.DownloadEligibility;
import com.fongmi.android.tv.download.DownloadRecovery;
import com.fongmi.android.tv.download.FileDownloadEngine;
import com.fongmi.android.tv.download.OfflineDownloadManager;
import com.fongmi.android.tv.ui.adapter.DownloadAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * “我的下载”列表（移动端 / Leanback 共用，布局按 flavor 分放，id 一致）。
 *
 * <p>哔哩式分组：全部/已完成页签一个剧折叠成一张卡（封面缩略图+剧名+共N集·大小·状态），
 * 点开进展开页按集数 1、2、3…升序逐集显示；下载中/错误页签逐集显示（同样按剧+集数升序，
 * 不再按创建时间倒序平铺）。四页签带数量一排全看见，全部开始/全部暂停在标题栏右上
 * （共N集·大小下面）。列表每 2 秒刷新一次（进度在变）；切到后台即停。
 * 点击已下载集直接离线播放，不绕详情页在线加载，断网也能播；下载中点行暂停、暂停/失败点行继续。
 * 长按条目/折叠卡或点「批量管理」进入多选（折叠卡勾选=整剧），可全选、批量删除。
 * 展开页返回键先收起回折叠列表，再按才退出页面（电视遥控同理）。</p>
 */
public class DownloadActivity extends BaseActivity implements DownloadAdapter.OnClickListener {

    private static final long REFRESH_INTERVAL_MS = 2000;

    private ActivityDownloadBinding mBinding;
    private DownloadAdapter mAdapter;
    private Toolbar mToolbar;
    private android.widget.TextView mPageTitle;
    /** 当前展开的剧（seriesKey），null 为折叠列表。 */
    private String mExpandedKey;
    private String mExpandedName;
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
        mToolbar = findViewById(R.id.toolbar);
        if (mToolbar != null) {
            setSupportActionBar(mToolbar);
            if (getSupportActionBar() != null) getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }
        // 电视端标题是普通 TextView（手机端为 Toolbar 标题），展开时换成剧名。
        mPageTitle = findViewById(R.id.pageTitle);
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
        // 等解析的占位/DASH 排队孤儿恢复入队，排队中的集轮到自动开始、不卡死。
        DownloadCenter.restoreQueued();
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
        if (mTab == tab && mExpandedKey == null) return;
        mTab = tab;
        mExpandedKey = null;
        mExpandedName = null;
        if (mAdapter.isSelectMode()) exitSelectMode();
        refresh();
    }

    private void collapseExpanded() {
        mExpandedKey = null;
        mExpandedName = null;
        if (mAdapter.isSelectMode()) exitSelectMode();
        refresh();
        focusFirstRow();
    }

    /** 展开/收起后把遥控焦点落到第一行，电视端不用再方向键找焦点。 */
    private void focusFirstRow() {
        mBinding.recycler.post(() -> {
            View child = mBinding.recycler.getChildAt(0);
            if (child != null) child.requestFocus();
        });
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
                return item.isFailed() || item.getStatus() == Download.CANCELLED;
            default:
                return true;
        }
    }

    private List<Download> tabItems() {
        List<Download> list = new ArrayList<>();
        for (Download item : mItems) if (inTab(item, mTab)) list.add(item);
        return list;
    }

    private static String seriesKey(Download item) {
        String name = item.getVodName();
        return name == null || name.trim().isEmpty() ? "未知剧集" : name.trim();
    }

    /** 组内按集数升序（1、2、3…），无集号的排组尾按集名/创建时间。 */
    private static void sortEpisodes(List<Download> list) {
        list.sort(Comparator
                .comparingInt((Download item) -> DownloadCenter.episodeNumber(item.getEpisodeName()) < 0 ? 1 : 0)
                .thenComparingInt(item -> DownloadCenter.episodeNumber(item.getEpisodeName()))
                .thenComparing(item -> item.getEpisodeName() == null ? "" : item.getEpisodeName())
                .thenComparingLong(Download::getCreateTime));
    }

    /**
     * 当前页签按剧分组：组间按该剧最近下载时间倒序（最近的剧在前）、剧名兜底，
     * 组内集数升序。全部/已完成折叠成卡、下载中/错误逐集、展开页逐集都用这份分组。
     */
    private LinkedHashMap<String, List<Download>> seriesGroups(List<Download> items) {
        Map<String, List<Download>> groups = new HashMap<>();
        Map<String, Long> latest = new HashMap<>();
        for (Download item : items) {
            String key = seriesKey(item);
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(item);
            latest.merge(key, item.getCreateTime(), Math::max);
        }
        List<String> keys = new ArrayList<>(groups.keySet());
        keys.sort(Comparator
                .comparingLong((String key) -> latest.getOrDefault(key, 0L)).reversed()
                .thenComparing(key -> key));
        LinkedHashMap<String, List<Download>> ordered = new LinkedHashMap<>();
        for (String key : keys) {
            List<Download> group = groups.get(key);
            sortEpisodes(group);
            ordered.put(key, group);
        }
        return ordered;
    }

    /** 整剧封面：任一集存了封面就用它（旧记录可能只有后下的集有封面），都没有回退占位。 */
    private static String coverOf(List<Download> group) {
        for (Download item : group) if (!item.getVodPic().isEmpty()) return item.getVodPic();
        return "";
    }

    /** 构建当前要显示的行：展开页逐集；全部/已完成折叠卡（单集剧直接逐集行）；下载中/错误逐集。 */
    private List<DownloadAdapter.Row> buildRows(LinkedHashMap<String, List<Download>> groups) {
        List<DownloadAdapter.Row> rows = new ArrayList<>();
        if (mExpandedKey != null) {
            List<Download> group = groups.get(mExpandedKey);
            if (group != null) {
                String cover = coverOf(group);
                for (Download item : group) {
                    rows.add(DownloadAdapter.Row.episode(item,
                            item.getVodPic().isEmpty() ? cover : item.getVodPic(), true));
                }
            }
            return rows;
        }
        boolean folded = mTab == TAB_ALL || mTab == TAB_DONE;
        for (Map.Entry<String, List<Download>> entry : groups.entrySet()) {
            List<Download> group = entry.getValue();
            String cover = coverOf(group);
            if (folded && group.size() > 1) {
                rows.add(DownloadAdapter.Row.series(entry.getKey(), entry.getKey(), cover, group));
            } else {
                for (Download item : group) {
                    rows.add(DownloadAdapter.Row.episode(item,
                            item.getVodPic().isEmpty() ? cover : item.getVodPic(), false));
                }
            }
        }
        return rows;
    }

    private void updateTabs() {
        int active = 0, done = 0, error = 0;
        for (Download item : mItems) {
            if (inTab(item, TAB_ACTIVE)) active++;
            else if (item.isDone()) done++;
            else if (inTab(item, TAB_ERROR)) error++;
        }
        android.widget.TextView[] tabs = {mBinding.tabAll, mBinding.tabActive, mBinding.tabDone, mBinding.tabError};
        tabs[TAB_ALL].setText(getString(R.string.download_tab_all_count, mItems.size()));
        tabs[TAB_ACTIVE].setText(getString(R.string.download_tab_active_count, active));
        tabs[TAB_DONE].setText(getString(R.string.download_tab_done_count, done));
        tabs[TAB_ERROR].setText(getString(R.string.download_tab_error_count, error));
        for (int i = 0; i < tabs.length; i++) {
            boolean selected = mTab == i;
            // 背景走 selector（选中 primary 下划线、遥控焦点高亮），这里只切 selected 态与主题字色。
            tabs[i].setSelected(selected);
            tabs[i].setTextColor(selected ? ResUtil.colorOnSurface(this) : ResUtil.colorOnSurfaceVariant(this));
        }
    }

    /**
     * 全部开始按当前页签作用（1DM+/迅雷逻辑，手机电视共用本 Activity）：
     * 下载中页=排队+下载中+已暂停继续；错误页=全部失败/取消集重新下载（含重新解析）；
     * 全部页=全部未完成；已完成页按钮隐藏。顺序按剧+集数升序。
     */
    private void startAll() {
        if (mTab == TAB_DONE) return;
        List<Download> ordered = new ArrayList<>();
        for (List<Download> group : seriesGroups(tabItems()).values()) ordered.addAll(group);
        DownloadCenter.startAll(ordered);
        refresh();
    }

    /** 全部暂停按当前页签作用：只暂停该页签里排队/下载中的集。 */
    private void pauseAll() {
        if (mTab == TAB_DONE || mTab == TAB_ERROR) return;
        List<Download> ordered = new ArrayList<>();
        for (List<Download> group : seriesGroups(tabItems()).values()) ordered.addAll(group);
        DownloadCenter.pauseAll(ordered);
        refresh();
    }

    private void refresh() {
        mItems = DownloadCenter.getAll();
        syncLiveState();
        mAdapter.setSpeeds(mSpeeds);
        // 保留勾选状态：只剔除已被删掉的 id，定时刷新不打扰多选。
        mAdapter.retainSelection(mItems);
        List<Download> shown = tabItems();
        LinkedHashMap<String, List<Download>> groups = seriesGroups(shown);
        // 展开的剧已被删完/不在当前页签：自动收起回折叠列表。
        if (mExpandedKey != null && !groups.containsKey(mExpandedKey)) {
            mExpandedKey = null;
            mExpandedName = null;
        }
        List<DownloadAdapter.Row> rows = buildRows(groups);
        mAdapter.setRows(rows);
        mBinding.emptyText.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
        mBinding.emptyText.setText(mTab == TAB_DONE ? R.string.download_empty_done
                : mTab == TAB_ACTIVE ? R.string.download_empty_active
                : mTab == TAB_ERROR ? R.string.download_empty_error
                : R.string.download_empty);
        updateTabs();
        updateHeader(groups);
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
            // 已暂停/失败/取消以 Room 为准，旧 Media3 状态不能把它们顶回排队/下载中/失败。
            if (item.isPaused() || item.isFailed() || item.getStatus() == Download.CANCELLED) continue;
            // 本地文件引擎的条目进度已写 Room，直接读 Room；只用已下字节估算速度，不拉 Media3 状态覆盖。
            if (FileDownloadEngine.isActive(item.getId())) {
                if (item.getStatus() == Download.DOWNLOADING) {
                    liveIds.add(item.getId());
                    updateSpeed(item.getId(), item.getDownloadedBytes(), now);
                }
                continue;
            }
            // 非 DASH 以 Room/文件引擎为准，不拉 Media3 残留状态覆盖。
            if (!DownloadEligibility.isDash(item.getResolvedUrl(), item.getMimeType())) continue;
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
            if (changed && !DownloadRecovery.isDeleting(item.getId())) {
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

    /**
     * 标题栏（效果图）：左标题（展开时为剧名），右上「共N集 · 大小」，
     * 其下全部开始/全部暂停（展开/多选时隐藏，见 updateSelectionBar）。
     * 展开页另有一行「共N集 · 按1、2、3…顺序」。
     */
    private void updateHeader(LinkedHashMap<String, List<Download>> groups) {
        String title;
        if (mExpandedKey != null) {
            List<Download> group = groups.getOrDefault(mExpandedKey, new ArrayList<>());
            long size = 0;
            for (Download item : group) size += DownloadAdapter.itemSize(item);
            title = mExpandedName == null ? mExpandedKey : mExpandedName;
            mBinding.storageInfo.setText(size > 0
                    ? getString(R.string.download_series_count_size, group.size(), DownloadAdapter.formatSize(size))
                    : getString(R.string.download_series_count, group.size()));
            mBinding.expandedInfo.setText(getString(R.string.download_expanded_info, group.size()));
        } else {
            long bytes = 0;
            for (Download item : mItems) bytes += Math.max(0, item.getDownloadedBytes());
            title = getString(R.string.download);
            mBinding.storageInfo.setText(bytes > 0
                    ? getString(R.string.download_series_count_size, mItems.size(), DownloadAdapter.formatSize(bytes))
                    : getString(R.string.download_series_count, mItems.size()));
        }
        if (mToolbar != null) mToolbar.setTitle(title);
        if (mPageTitle != null) mPageTitle.setText(title);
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

    /** 长按折叠卡进多选并整剧勾选。 */
    private void enterSelectModeSeries(DownloadAdapter.Row row) {
        if (tabItems().isEmpty()) {
            Notify.show(R.string.download_empty);
            return;
        }
        if (!mAdapter.isSelectMode()) mAdapter.setSelectMode(true);
        mAdapter.toggleSeriesSelected(row);
        updateSelectionBar();
    }

    private void exitSelectMode() {
        mAdapter.setSelectMode(false);
        updateSelectionBar();
    }

    private void updateSelectionBar() {
        boolean selecting = mAdapter != null && mAdapter.isSelectMode();
        boolean expanded = mExpandedKey != null;
        mBinding.headerBar.setVisibility(!selecting && !expanded ? View.VISIBLE : View.GONE);
        mBinding.expandedInfo.setVisibility(!selecting && expanded ? View.VISIBLE : View.GONE);
        mBinding.selectionBar.setVisibility(selecting ? View.VISIBLE : View.GONE);
        // 全部开始/全部暂停在标题栏右上；展开页与多选时不显示，
        // 已完成页两个都隐藏，错误页只显示全部开始（失败集无可暂停）。
        boolean showActions = !selecting && !expanded && mTab != TAB_DONE;
        mBinding.startAll.setVisibility(showActions ? View.VISIBLE : View.GONE);
        mBinding.pauseAll.setVisibility(showActions && mTab != TAB_ERROR ? View.VISIBLE : View.GONE);
        mBinding.batchManage.setVisibility(selecting ? View.GONE : View.VISIBLE);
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
    public void onSeriesClick(DownloadAdapter.Row row) {
        // 单集剧不折叠（buildRows 已逐集行），这里只处理多集折叠卡：点开进展开页。
        mExpandedKey = row.key;
        mExpandedName = row.name;
        refresh();
        focusFirstRow();
    }

    @Override
    public void onSeriesLongClick(DownloadAdapter.Row row) {
        enterSelectModeSeries(row);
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
        new MaterialAlertDialogBuilder(this).setTitle(R.string.download_delete).setMessage(item.getEpisodeName() == null || item.getEpisodeName().isEmpty() ? item.getVodName() : item.getVodName() + "-" + item.getEpisodeName()).setNegativeButton(R.string.dialog_negative, null).setPositiveButton(R.string.dialog_positive, (dialog, which) -> {
            DownloadCenter.remove(item);
            refresh();
        }).show();
    }

    @Override
    protected void onBackInvoked() {
        // 返回键：多选先退出多选，展开页先收起回折叠列表，都不是才退出页面。
        if (mAdapter != null && mAdapter.isSelectMode()) exitSelectMode();
        else if (mExpandedKey != null) collapseExpanded();
        else super.onBackInvoked();
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        if (item.getItemId() == android.R.id.home) onBackInvoked();
        return super.onOptionsItemSelected(item);
    }
}
