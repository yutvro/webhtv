package com.fongmi.android.tv.ui.adapter;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.utils.ImgUtil;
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
    /** 海报缓存：historyKey -> vodPic，Download 本身不存海报，从 History 取。 */
    private final Map<String, String> posters = new HashMap<>();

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
        holder.binding.title.setText(episode == null || episode.isEmpty() || episode.equals(item.getVodName())
                ? item.getVodName() : item.getVodName() + "-" + episode);
        ImgUtil.load(item.getVodName(), posterOf(item), holder.binding.poster);
        holder.binding.status.setText(statusText(item));
        holder.binding.size.setText(sizeText(item));
        int progress = item.getProgress();
        // 已下载不显示进度条与操作行（截图样式）；只有下载中且总大小未知才用不确定进度，不闪。
        holder.binding.progress.setVisibility(item.isDone() ? View.GONE : View.VISIBLE);
        boolean indeterminate = item.getStatus() == Download.DOWNLOADING && progress < 0;
        if (holder.binding.progress.isIndeterminate() != indeterminate) holder.binding.progress.setIndeterminate(indeterminate);
        if (!indeterminate) {
            int value = Math.max(progress, 0);
            if (holder.binding.progress.getProgress() != value) holder.binding.progress.setProgress(value, false);
        }
        boolean selected = selectMode && isSelected(item);
        holder.binding.check.setVisibility(selectMode ? View.VISIBLE : View.GONE);
        holder.binding.check.setChecked(selected);
        holder.binding.actions.setVisibility(selectMode || item.isDone() ? View.GONE : View.VISIBLE);
        setRowBackground(holder.binding.getRoot(), selected);
        if (!selectMode && !item.isDone()) {
            holder.binding.action.setText(item.isPaused() || item.isFailed() || item.getStatus() == Download.CANCELLED ? R.string.download_resume : R.string.pause);
        }
        holder.binding.action.setOnClickListener(view -> listener.onPauseResume(item));
        holder.binding.delete.setOnClickListener(view -> listener.onDelete(item));
        holder.binding.getRoot().setOnClickListener(view -> listener.onItemClick(item));
        holder.binding.getRoot().setOnLongClickListener(view -> {
            listener.onItemLongClick(item);
            return true;
        });
    }

    private String posterOf(Download item) {
        String key = item.getHistoryKey();
        if (key == null || key.isEmpty()) return null;
        if (!posters.containsKey(key)) {
            String pic = null;
            try {
                History history = History.find(key);
                if (history != null) pic = history.getVodPic();
            } catch (Exception ignored) {
            }
            posters.put(key, pic);
        }
        return posters.get(key);
    }

    /** 选中高亮白边深绿卡，未选中恢复半透明深绿卡。 */
    private void setRowBackground(View root, boolean selected) {
        root.setBackgroundResource(selected ? R.drawable.shape_download_card_selected : R.drawable.shape_download_card);
    }

    private String statusText(Download item) {
        int res = switch (item.getStatus()) {
            case Download.QUEUED -> R.string.download_queued;
            case Download.DOWNLOADING -> R.string.download_downloading;
            case Download.PAUSED -> R.string.download_paused;
            case Download.DONE -> R.string.download_done;
            case Download.FAILED -> R.string.download_failed;
            case Download.CANCELLED -> R.string.download_cancelled;
            default -> R.string.download_queued;
        };
        String text = ResUtil.getString(res);
        if (item.isFailed() && item.getFailureReason() != null && !item.getFailureReason().isEmpty()) text += "：" + item.getFailureReason();
        int progress = item.getProgress();
        if (progress >= 0 && (item.getStatus() == Download.DOWNLOADING || item.isPaused())) text += " · " + progress + "%";
        if (item.getStatus() == Download.DOWNLOADING) {
            Long speed = speeds.get(item.getId());
            if (speed != null && speed > 0) text += " · " + formatSize(speed) + "/s";
        }
        return text;
    }

    private String sizeText(Download item) {
        if (item.isDone()) {
            long bytes = item.getDownloadedBytes() > 0 ? item.getDownloadedBytes() : item.getTotalBytes();
            return bytes > 0 ? formatSize(bytes) : "";
        }
        if (item.getTotalBytes() > 0) return formatSize(item.getDownloadedBytes()) + " / " + formatSize(item.getTotalBytes());
        if (item.getDownloadedBytes() > 0) return formatSize(item.getDownloadedBytes());
        return "";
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
