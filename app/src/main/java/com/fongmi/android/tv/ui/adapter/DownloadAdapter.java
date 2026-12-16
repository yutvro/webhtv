package com.fongmi.android.tv.ui.adapter;

import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.os.SystemClock;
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
import com.fongmi.android.tv.download.FileDownloadEngine;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.ResUtil;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * “我的下载”列表（哔哩式）：全部/已完成页签一个剧折叠成一张卡（封面缩略图+剧名+
 * 共N集·大小·状态+›），点开进展开页按集数升序逐集显示；下载中/错误页签直接逐集显示。
 *
 * <p>封面用记录里存的 vodPic（入队时从详情/列表拿），旧记录无封面回退剧名文字占位，
 * 不再用胶片卷图标。1DM+ 式整行背景填充百分比保留（折叠卡填整剧总进度）。
 * 多选模式（长按或「批量管理」进入）：折叠卡勾选=整剧全选/取消，展开页逐集勾选；
 * 已选 id 集合保存在 Adapter 里，2 秒定时刷新不会清掉勾选状态。</p>
 */
public class DownloadAdapter extends RecyclerView.Adapter<DownloadAdapter.ViewHolder> {

    private final OnClickListener listener;
    private final Set<String> selectedIds = new HashSet<>();
    /** 下载速度（字节/秒），Activity 按相邻刷新字节差估算后喂进来，算不出的不在表里。 */
    private final Map<String, Long> speeds = new HashMap<>();
    /** 首次见到下载中的时刻（uptimeMillis），算已用/剩余时间；终态清除。 */
    private final Map<String, Long> startTimes = new HashMap<>();
    private List<Row> rows = new ArrayList<>();
    private String rowsSignature = "";
    private boolean selectMode;

    public DownloadAdapter(OnClickListener listener) {
        this.listener = listener;
    }

    public interface OnClickListener {

        /** 点折叠卡（多于一集）：展开这一剧。 */
        void onSeriesClick(Row row);

        void onSeriesLongClick(Row row);

        void onItemClick(Download item);

        void onItemLongClick(Download item);

        void onPauseResume(Download item);

        void onDelete(Download item);

        void onSelectionChanged();
    }

    /** 一行：折叠卡（series=true，items 为整剧）或单集（items 只有这一集）。 */
    public static final class Row {
        public final boolean series;
        public final String key;
        public final String name;
        public final String cover;
        public final List<Download> items;
        /** 展开页/平铺页签里标题只显示集名时为 true。 */
        public final boolean episodeTitleOnly;

        private Row(boolean series, String key, String name, String cover, List<Download> items, boolean episodeTitleOnly) {
            this.series = series;
            this.key = key;
            this.name = name;
            this.cover = cover == null ? "" : cover;
            this.items = items;
            this.episodeTitleOnly = episodeTitleOnly;
        }

        public static Row series(String key, String name, String cover, List<Download> items) {
            return new Row(true, key, name, cover, items, false);
        }

        public static Row episode(Download item, String cover, boolean episodeTitleOnly) {
            List<Download> items = new ArrayList<>();
            items.add(item);
            String name = item.getVodName() == null || item.getVodName().trim().isEmpty() ? "未知剧集" : item.getVodName().trim();
            return new Row(false, item.getId(), name, cover, items, episodeTitleOnly);
        }

        public Download first() {
            return items.isEmpty() ? null : items.get(0);
        }
    }

    public void setSpeeds(Map<String, Long> speeds) {
        this.speeds.clear();
        if (speeds != null) this.speeds.putAll(speeds);
    }

    /**
     * 设置当前行。内容签名没变（已完成列表静置时每 2 秒刷新）就不 notify，
     * 免得电视端焦点被反复打扰、封面反复重载。
     */
    public void setRows(List<Row> newRows) {
        String signature = signature(newRows);
        rows = newRows == null ? new ArrayList<>() : newRows;
        if (signature.equals(rowsSignature)) return;
        rowsSignature = signature;
        notifyDataSetChanged();
    }

    private String signature(List<Row> list) {
        StringBuilder text = new StringBuilder();
        text.append(selectMode).append('|').append(selectedIds.size()).append('|');
        if (list != null) {
            for (Row row : list) {
                text.append(row.series ? 'S' : 'E').append(row.key).append(':').append(row.cover).append(':');
                for (Download item : row.items) {
                    text.append(item.getId()).append(',')
                            .append(item.getStatus()).append(',')
                            .append(item.getPercent()).append(',')
                            .append(item.getDownloadedBytes()).append(',')
                            .append(item.getTotalBytes()).append(',')
                            .append(selectedIds.contains(item.getId()) ? 1 : 0).append(',')
                            .append(speeds.getOrDefault(item.getId(), 0L)).append(';');
                }
                text.append('|');
            }
        }
        return text.toString();
    }

    public boolean isSelectMode() {
        return selectMode;
    }

    public void setSelectMode(boolean selectMode) {
        if (this.selectMode == selectMode) return;
        this.selectMode = selectMode;
        if (!selectMode) selectedIds.clear();
        rowsSignature = "";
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
        rowsSignature = "";
        notifyDataSetChanged();
        listener.onSelectionChanged();
    }

    /** 折叠卡勾选：整剧全选，已全选则整剧取消。 */
    public void toggleSeriesSelected(Row row) {
        boolean all = !row.items.isEmpty();
        for (Download item : row.items) if (!selectedIds.contains(item.getId())) all = false;
        for (Download item : row.items) {
            if (all) selectedIds.remove(item.getId());
            else selectedIds.add(item.getId());
        }
        rowsSignature = "";
        notifyDataSetChanged();
        listener.onSelectionChanged();
    }

    /** 全选当前页签/展开页的全部集；已全选时再次调用则清空（全选按钮的切换语义）。 */
    public void toggleSelectAll() {
        List<String> ids = new ArrayList<>();
        for (Row row : rows) for (Download item : row.items) ids.add(item.getId());
        if (!ids.isEmpty() && selectedIds.containsAll(ids)) selectedIds.removeAll(ids);
        else selectedIds.addAll(ids);
        rowsSignature = "";
        notifyDataSetChanged();
        listener.onSelectionChanged();
    }

    /** 定时刷新后剔除已被删掉的已选 id，保留其余勾选。 */
    public void retainSelection(Collection<Download> items) {
        if (selectedIds.isEmpty()) return;
        Set<String> ids = new HashSet<>();
        for (Download item : items) ids.add(item.getId());
        if (selectedIds.retainAll(ids)) {
            rowsSignature = "";
            listener.onSelectionChanged();
        }
    }

    @Override
    public int getItemCount() {
        return rows.size();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(AdapterDownloadBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        Row row = rows.get(position);
        if (row.series) bindSeries(holder, row);
        else bindEpisode(holder, row);
    }

    /** 折叠卡：封面缩略图 + 剧名 + 共N集·大小·状态 + ›，整行填充整剧总进度。 */
    private void bindSeries(ViewHolder holder, Row row) {
        int done = 0, active = 0, paused = 0, failed = 0;
        long size = 0, downloaded = 0, total = 0;
        boolean allSelected = !row.items.isEmpty();
        for (Download item : row.items) {
            if (item.isDone()) done++;
            else if (item.isFailed() || item.getStatus() == Download.CANCELLED) failed++;
            else if (item.isPaused()) paused++;
            else active++;
            size += itemSize(item);
            downloaded += Math.max(0, item.getDownloadedBytes());
            if (item.getTotalBytes() > 0) total += item.getTotalBytes();
            if (!selectedIds.contains(item.getId())) allSelected = false;
        }
        holder.binding.title.setText(row.name);
        StringBuilder meta = new StringBuilder("共").append(row.items.size()).append("集");
        if (size > 0) meta.append(" · ").append(formatSize(size));
        if (done == row.items.size()) {
            meta.append(" · 已完成");
        } else {
            if (done > 0) meta.append(" · 已完成").append(done).append("集");
            if (active > 0) meta.append(" · 下载中").append(active).append("集");
            if (paused > 0) meta.append(" · 已暂停").append(paused).append("集");
            if (failed > 0) meta.append(" · 错误").append(failed).append("集");
        }
        holder.binding.metaLeft.setText(meta.toString());
        holder.binding.metaRight.setText("");
        bindCover(holder, row.name, row.cover);
        boolean selected = selectMode && allSelected;
        holder.binding.check.setVisibility(selectMode ? View.VISIBLE : View.GONE);
        holder.binding.check.setChecked(selected);
        holder.binding.pauseResume.setVisibility(View.GONE);
        holder.binding.more.setVisibility(View.GONE);
        holder.binding.chevron.setVisibility(selectMode ? View.GONE : View.VISIBLE);
        int progress = total > 0 ? (int) Math.min(100, downloaded * 100 / total)
                : row.items.isEmpty() ? 0 : done * 100 / row.items.size();
        bindRowBackground(holder, selected, progress);
        holder.binding.getRoot().setOnClickListener(view -> {
            if (selectMode) toggleSeriesSelected(row);
            else listener.onSeriesClick(row);
        });
        holder.binding.getRoot().setOnLongClickListener(view -> {
            if (selectMode) toggleSeriesSelected(row);
            else listener.onSeriesLongClick(row);
            return true;
        });
    }

    /** 单集行：封面缩略图 + 集名 + 百分比|大小 + 状态/速度 + 播放/暂停钮 + ⋮。 */
    private void bindEpisode(ViewHolder holder, Row row) {
        Download item = row.first();
        if (item == null) return;
        String episode = item.getEpisodeName();
        boolean hasEpisode = episode != null && !episode.isEmpty() && !episode.equals(item.getVodName());
        holder.binding.title.setText(row.episodeTitleOnly && hasEpisode ? episode
                : hasEpisode ? row.name + "-" + episode : row.name);
        holder.binding.metaLeft.setText(metaLeftText(item));
        holder.binding.metaRight.setText(statusText(item));
        bindCover(holder, row.name, row.cover);
        boolean selected = selectMode && isSelected(item);
        holder.binding.check.setVisibility(selectMode ? View.VISIBLE : View.GONE);
        holder.binding.check.setChecked(selected);
        holder.binding.chevron.setVisibility(View.GONE);
        holder.binding.more.setVisibility(selectMode ? View.GONE : View.VISIBLE);
        // 右侧圆形按钮：下载中/排队=暂停，已暂停/失败=继续，已完成=播放。
        holder.binding.pauseResume.setVisibility(selectMode ? View.GONE : View.VISIBLE);
        boolean playing = item.getStatus() == Download.DOWNLOADING || item.getStatus() == Download.QUEUED;
        holder.binding.pauseResume.setImageResource(playing
                ? R.drawable.ic_download_pause_circle : R.drawable.ic_download_play_circle);
        holder.binding.pauseResume.setContentDescription(ResUtil.getString(item.isDone()
                ? R.string.download_play : playing ? R.string.download_pause : R.string.download_resume));
        holder.binding.pauseResume.setOnClickListener(view -> {
            if (item.isDone()) listener.onItemClick(item);
            else listener.onPauseResume(item);
        });
        int progress = item.isDone() ? 100 : Math.max(item.getProgress(), 0);
        bindRowBackground(holder, selected, progress);
        holder.binding.more.setOnClickListener(view -> showMenu(view, item));
        holder.binding.getRoot().setOnClickListener(view -> listener.onItemClick(item));
        holder.binding.getRoot().setOnLongClickListener(view -> {
            listener.onItemLongClick(item);
            return true;
        });
    }

    /** 封面缩略图：有封面加载封面，无封面/加载失败回退剧名文字占位（ImgUtil 自带）。 */
    private void bindCover(ViewHolder holder, String name, String cover) {
        String tag = name + "|" + cover;
        if (tag.equals(holder.coverTag)) return;
        holder.coverTag = tag;
        ImgUtil.load(name, cover, holder.binding.icon);
    }

    /** 1DM+ 式整行填充：青绿从左填到百分比；选中/焦点行填充更实带描边（电视遥控焦点可见）。 */
    private void bindRowBackground(ViewHolder holder, boolean selected, int progress) {
        setRowBackground(holder.binding.rowContent, selected || holder.binding.getRoot().isFocused(), progress);
        holder.binding.getRoot().setOnFocusChangeListener((view, hasFocus) ->
                setRowBackground(holder.binding.rowContent, selected || hasFocus, progress));
    }

    private void setRowBackground(View row, boolean highlighted, int progress) {
        row.setBackgroundResource(highlighted ? R.drawable.shape_download_row_selected : R.drawable.shape_download_row);
        Drawable background = row.getBackground();
        if (background instanceof LayerDrawable layer) {
            Drawable fill = layer.findDrawableByLayerId(R.id.downloadProgressFill);
            if (fill instanceof ClipDrawable clip) clip.setLevel(Math.max(0, Math.min(100, progress)) * 100);
        }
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

    /** 左下小字（1DM+ 式）：「百分比 | 大小 - 第N个，共M个分片」（分片数仅 HLS 有登记时显示）。 */
    private String metaLeftText(Download item) {
        long size = itemSize(item);
        int progress = item.isDone() ? 100 : item.getProgress();
        StringBuilder text = new StringBuilder();
        if (progress >= 0) text.append(progress).append('%');
        if (size > 0) {
            if (text.length() > 0) text.append(" | ");
            text.append(formatSize(size));
        }
        int[] segments = FileDownloadEngine.segmentInfo(item.getId());
        if (segments != null && segments[1] > 0) {
            if (text.length() > 0) text.append(" - ");
            text.append("第").append(segments[0]).append("个，共").append(segments[1]).append("个分片");
        }
        return text.toString();
    }

    /** 右下小字（1DM+ 式）：下载中「速度 已用/剩余」，其余状态文字/失败原因。 */
    private String statusText(Download item) {
        if (item.isDone()) {
            startTimes.remove(item.getId());
            return ResUtil.getString(R.string.download_completed);
        }
        if (item.getStatus() == Download.DOWNLOADING) {
            long now = SystemClock.uptimeMillis();
            long start = startTimes.computeIfAbsent(item.getId(), id -> now);
            long elapsedSec = Math.max(0, (now - start) / 1000);
            Long speed = speeds.get(item.getId());
            String speedText = speed != null && speed > 0 ? formatSize(speed) + "/s" : "0.00B/s";
            long remainSec = -1;
            int progress = item.getProgress();
            if (speed != null && speed > 0 && item.getTotalBytes() > item.getDownloadedBytes()) {
                remainSec = (item.getTotalBytes() - item.getDownloadedBytes()) / speed;
            } else if (progress > 0 && progress < 100 && elapsedSec > 0) {
                remainSec = elapsedSec * (100 - progress) / progress;
            }
            return speedText + "  " + formatDuration(elapsedSec) + "/" + (remainSec >= 0 ? formatDuration(remainSec) : "未知");
        }
        if (item.getStatus() != Download.PAUSED) startTimes.remove(item.getId());
        int res = switch (item.getStatus()) {
            case Download.QUEUED -> R.string.download_queued;
            case Download.PAUSED -> R.string.download_paused;
            case Download.FAILED -> R.string.download_failed;
            case Download.CANCELLED -> R.string.download_cancelled;
            default -> R.string.download_queued;
        };
        String text = ResUtil.getString(res);
        if (item.isFailed() && item.getFailureReason() != null && !item.getFailureReason().isEmpty()) {
            text += "：" + item.getFailureReason();
        }
        return text;
    }

    /** 一集大小：总大小优先（已完成即文件大小），未知用已下字节。 */
    public static long itemSize(Download item) {
        return item.getTotalBytes() > 0 ? item.getTotalBytes() : Math.max(0, item.getDownloadedBytes());
    }

    /** 1DM+ 式时长：53s / 5m38s / 1h02m。 */
    private static String formatDuration(long seconds) {
        if (seconds < 60) return seconds + "s";
        if (seconds < 3600) return (seconds / 60) + "m" + (seconds % 60) + "s";
        return (seconds / 3600) + "h" + String.format(Locale.US, "%02dm", (seconds % 3600) / 60);
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.getDefault(), "%.1f KB", bytes / 1024f);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.getDefault(), "%.2f MB", bytes / 1024f / 1024f);
        return String.format(Locale.getDefault(), "%.2f GB", bytes / 1024f / 1024f / 1024f);
    }

    public class ViewHolder extends RecyclerView.ViewHolder {

        private final AdapterDownloadBinding binding;
        private String coverTag;

        ViewHolder(@NonNull AdapterDownloadBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
            // 封面圆角裁切（背景轮廓），和效果图的圆角缩略图一致。
            binding.icon.setBackgroundResource(R.drawable.shape_download_cover);
            binding.icon.setClipToOutline(true);
        }
    }
}
