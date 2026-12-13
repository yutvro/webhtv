package com.fongmi.android.tv.ui.adapter;

import android.view.LayoutInflater;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup;
import android.widget.PopupMenu;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.databinding.AdapterDownloadBinding;
import com.fongmi.android.tv.utils.ResUtil;

import java.util.Collection;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;

/**
 * “我的下载”列表：显示 Download 的字段（剧名、集名、状态、进度、大小），
 * 暂停/继续/删除走 DownloadCenter，点击已下载项由 Activity 直达离线播放。
 *
 * <p>多选模式（长按或「批量管理」进入）：条目显示勾选框、点按切换勾选，
 * 已选 id 集合保存在 Adapter 里，2 秒定时刷新 setItems 不会清掉勾选状态。</p>
 */
public class DownloadAdapter extends BaseDiffAdapter<Download, DownloadAdapter.ViewHolder> {

    private final OnClickListener listener;
    private final Set<String> selectedIds = new HashSet<>();
    /** 下载速度（字节/秒），Activity 按相邻刷新字节差估算后喂进来，算不出的不在表里。 */
    private final Map<String, Long> speeds = new HashMap<>();
    private boolean selectMode;
    /** 已完成页签分组模式：按剧名显示分组标题行，行内标题只显示集名。 */
    private boolean grouped;

    public DownloadAdapter(OnClickListener listener) {
        this.listener = listener;
    }

    public interface OnClickListener {

        void onItemClick(Download item);

        void onItemLongClick(Download item);

        void onPauseResume(Download item);

        void onDelete(Download item);

        void onSelectionChanged();
    }

    public void setSpeeds(Map<String, Long> speeds) {
        this.speeds.clear();
        if (speeds != null) this.speeds.putAll(speeds);
    }

    public void setGrouped(boolean grouped) {
        if (this.grouped == grouped) return;
        this.grouped = grouped;
        notifyDataSetChanged();
    }

    public boolean isSelectMode() {
        return selectMode;
    }

    public void setSelectMode(boolean selectMode) {
        if (this.selectMode == selectMode) return;
        this.selectMode = selectMode;
        if (!selectMode) selectedIds.clear();
        notifyDataSetChanged();
        listener.onSelectionChanged();
    }

    public int getSelectedCount() {
        return selectedIds.size();
    }

    public boolean isSelected(Download item) {
        return selectedIds.contains(item.getId());
    }

    public void toggleSelected(Download item) {
        if (!selectedIds.remove(item.getId())) selectedIds.add(item.getId());
        notifyDataSetChanged();
        listener.onSelectionChanged();
    }

    /** 全选当前列表；已全选时再次调用则清空（全选按钮的切换语义）。 */
    public void toggleSelectAll() {
        List<Download> items = getItems();
        if (selectedIds.size() >= items.size() && !items.isEmpty()) selectedIds.clear();
        else for (Download item : items) selectedIds.add(item.getId());
        notifyDataSetChanged();
        listener.onSelectionChanged();
    }

    /** 定时刷新后剔除已被删掉的已选 id，保留其余勾选。 */
    public void retainSelection(Collection<Download> items) {
        if (selectedIds.isEmpty()) return;
        Set<String> ids = new HashSet<>();
        for (Download item : items) ids.add(item.getId());
        if (selectedIds.retainAll(ids)) listener.onSelectionChanged();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(AdapterDownloadBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        Download item = getItem(position);
        String episode = item.getEpisodeName();
        boolean hasEpisode = episode != null && !episode.isEmpty() && !episode.equals(item.getVodName());
        holder.binding.title.setText(grouped && hasEpisode ? episode
                : hasEpisode ? item.getVodName() + "-" + episode : item.getVodName());
        bindGroupHeader(holder, item, position);
        holder.binding.metaLeft.setText(metaLeftText(item));
        holder.binding.metaRight.setText(statusText(item));
        int progress = item.getProgress();
        // 行底部细进度条：已完成/失败不显示；下载中且总大小未知才用不确定进度，不闪。
        boolean showProgress = item.getStatus() == Download.QUEUED
                || item.getStatus() == Download.DOWNLOADING
                || item.getStatus() == Download.PAUSED;
        holder.binding.progress.setVisibility(showProgress ? View.VISIBLE : View.GONE);
        boolean indeterminate = item.getStatus() == Download.DOWNLOADING && progress < 0;
        if (holder.binding.progress.isIndeterminate() != indeterminate) holder.binding.progress.setIndeterminate(indeterminate);
        if (!indeterminate) {
            int value = Math.max(progress, 0);
            if (holder.binding.progress.getProgress() != value) holder.binding.progress.setProgress(value, false);
        }
        boolean selected = selectMode && isSelected(item);
        holder.binding.check.setVisibility(selectMode ? View.VISIBLE : View.GONE);
        holder.binding.check.setChecked(selected);
        holder.binding.more.setVisibility(selectMode ? View.GONE : View.VISIBLE);
        // 选中/遥控焦点行青绿底，普通行深色分隔线（1DM+ 样式）。
        setRowBackground(holder.binding.getRoot(), selected || holder.binding.getRoot().isFocused());
        holder.binding.getRoot().setOnFocusChangeListener((view, hasFocus) ->
                setRowBackground(view, selected || hasFocus));
        holder.binding.more.setOnClickListener(view -> showMenu(view, item));
        holder.binding.getRoot().setOnClickListener(view -> listener.onItemClick(item));
        holder.binding.getRoot().setOnLongClickListener(view -> {
            listener.onItemLongClick(item);
            return true;
        });
    }

    /** 分组标题行：每组第一行上方显示「剧名 · 共N集」，其余行隐藏。 */
    private void bindGroupHeader(ViewHolder holder, Download item, int position) {
        if (!grouped) {
            holder.binding.groupHeader.setVisibility(View.GONE);
            return;
        }
        String name = seriesName(item);
        boolean firstOfGroup = position == 0 || !name.equals(seriesName(getItem(position - 1)));
        holder.binding.groupHeader.setVisibility(firstOfGroup ? View.VISIBLE : View.GONE);
        if (!firstOfGroup) return;
        int count = 0;
        for (Download other : getItems()) if (name.equals(seriesName(other))) count++;
        holder.binding.groupHeader.setText(name + " · 共" + count + "集");
    }

    private static String seriesName(Download item) {
        String name = item.getVodName();
        return name == null || name.trim().isEmpty() ? "未知剧集" : name.trim();
    }

    /** 右侧 ⋮ 菜单：按状态给播放/暂停/继续/重试/删除。 */
    private void showMenu(View anchor, Download item) {
        PopupMenu menu = new PopupMenu(anchor.getContext(), anchor);
        if (item.isDone()) {
            menu.getMenu().add(Menu.NONE, 1, 0, R.string.download_play);
        } else if (item.isFailed() || item.getStatus() == Download.CANCELLED) {
            menu.getMenu().add(Menu.NONE, 2, 0, R.string.download_retry);
        } else if (item.isPaused()) {
            menu.getMenu().add(Menu.NONE, 2, 0, R.string.download_resume);
        } else {
            menu.getMenu().add(Menu.NONE, 2, 0, R.string.download_pause);
        }
        menu.getMenu().add(Menu.NONE, 3, 1, R.string.download_delete_selected);
        menu.setOnMenuItemClickListener(menuItem -> {
            switch (menuItem.getItemId()) {
                case 1:
                    listener.onItemClick(item);
                    return true;
                case 2:
                    listener.onPauseResume(item);
                    return true;
                case 3:
                    listener.onDelete(item);
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    private void setRowBackground(View root, boolean highlighted) {
        root.setBackgroundResource(highlighted ? R.drawable.shape_download_row_selected : R.drawable.shape_download_row);
    }

    /** 左下小字：「百分比 | 大小」。 */
    private String metaLeftText(Download item) {
        long size = item.getTotalBytes() > 0 ? item.getTotalBytes() : item.getDownloadedBytes();
        int progress = item.isDone() ? 100 : item.getProgress();
        if (progress >= 0 && size > 0) return progress + "% | " + formatSize(size);
        if (progress >= 0) return progress + "%";
        if (size > 0) return formatSize(item.getDownloadedBytes()) + " / " + formatSize(size);
        return "";
    }

    /** 右下小字：状态 + 速度/失败原因。 */
    private String statusText(Download item) {
        if (item.isDone()) return ResUtil.getString(R.string.download_completed);
        int res = switch (item.getStatus()) {
            case Download.QUEUED -> R.string.download_queued;
            case Download.DOWNLOADING -> R.string.download_downloading;
            case Download.PAUSED -> R.string.download_paused;
            case Download.FAILED -> R.string.download_failed;
            case Download.CANCELLED -> R.string.download_cancelled;
            default -> R.string.download_queued;
        };
        String text = ResUtil.getString(res);
        if (item.isFailed() && item.getFailureReason() != null && !item.getFailureReason().isEmpty()) {
            text += "：" + item.getFailureReason();
        }
        if (item.getStatus() == Download.DOWNLOADING) {
            Long speed = speeds.get(item.getId());
            if (speed != null && speed > 0) text += " · " + formatSize(speed) + "/s";
        }
        return text;
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.getDefault(), "%.1f KB", bytes / 1024f);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.getDefault(), "%.2f MB", bytes / 1024f / 1024f);
        return String.format(Locale.getDefault(), "%.2f GB", bytes / 1024f / 1024f / 1024f);
    }

    public class ViewHolder extends RecyclerView.ViewHolder {

        private final AdapterDownloadBinding binding;

        ViewHolder(@NonNull AdapterDownloadBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
