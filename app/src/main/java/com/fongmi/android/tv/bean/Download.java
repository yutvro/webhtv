package com.fongmi.android.tv.bean;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.Ignore;
import androidx.room.Index;
import androidx.room.PrimaryKey;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.impl.Diffable;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.utils.Util;
import com.google.gson.annotations.SerializedName;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 离线下载记录（Room 实体）。
 *
 * <p>一条记录对应一个剧集（historyKey + episodeUrl）。下载本身由 Media3
 * {@code DownloadManager} 执行并保存在 Exo 的 SimpleCache 里（见
 * {@code com.fongmi.android.tv.download.OfflineDownloadManager}），所以这里不
 * 存一个可直接播放的普通文件路径：{@code localPath} 在 v1 留空，离线播放时仍用
 * {@code resolvedUrl}，Exo 的 CacheDataSource 会直接命中下载缓存。不要把
 * {@code localPath} 当作播放地址用。</p>
 *
 * <p>播放记忆与在线共用同一个 {@link History}：{@code historyKey} 就是
 * History 的 key（格式 {@code site@@@vodId@@@cid}），不要用文件路径另建 key，
 * 否则缓存和在线的进度会各记各的。</p>
 */
@Entity(indices = {@Index("historyKey")})
public class Download implements Diffable<Download> {

    public static final int QUEUED = 0;
    public static final int DOWNLOADING = 1;
    public static final int PAUSED = 2;
    public static final int DONE = 3;
    public static final int FAILED = 4;
    public static final int CANCELLED = 5;

    @NonNull
    @PrimaryKey
    @SerializedName("id")
    private String id;
    /** 与 History 同 key：site@@@vodId@@@cid */
    @SerializedName("historyKey")
    private String historyKey;
    @SerializedName("vodName")
    private String vodName;
    /** 剧集封面（入队时从 History.vodPic 拿，下载页缩略图用）；旧记录为空，界面回退文字占位。 */
    @SerializedName("vodPic")
    private String vodPic;
    @SerializedName("episodeName")
    private String episodeName;
    /** 未解析的原始集链接（用于定位是哪个集） */
    @SerializedName("episodeUrl")
    private String episodeUrl;
    /** 解析后的最终直链（下载真正用的地址） */
    @SerializedName("resolvedUrl")
    private String resolvedUrl;
    /** 下载时用的请求头，JSON 形式保存 */
    @SerializedName("headersJson")
    private String headersJson;
    /** 探测到的 mime（如 video/mp4、application/vnd.apple.mpegurl），为空时按 URL 推断 */
    @SerializedName("mimeType")
    private String mimeType;
    /** 本地文件路径（local.m3u8 / mp4）；DASH 与旧缓存记录为空 */
    @SerializedName("localPath")
    private String localPath;
    @SerializedName("totalBytes")
    private long totalBytes;
    @SerializedName("downloadedBytes")
    private long downloadedBytes;
    @SerializedName("status")
    private int status;
    @SerializedName("createTime")
    private long createTime;
    @SerializedName("duration")
    private long duration;
    /** 下载时的线路名（flag），失败重试重新解析直链时要用；旧记录为空。 */
    @SerializedName("flagName")
    private String flagName;
    /** 最近一次失败的简短原因（界面展示用），成功 / 重新入队时清空。 */
    @SerializedName("failureReason")
    private String failureReason;
    /** 下载百分比 0~100，未知为 -1。本地文件引擎按分片数/字节写回，列表优先显示它。 */
    @ColumnInfo(defaultValue = "-1")
    @SerializedName("percent")
    private int percent = -1;

    public Download() {
        this.totalBytes = -1;
        this.downloadedBytes = 0;
        this.status = QUEUED;
        this.duration = -1;
    }

    /** 稳定的下载 id：historyKey + episodeUrl 的 md5，避免把长链接当主键。 */
    public static String downloadId(String historyKey, String episodeUrl) {
        return Util.md5((historyKey == null ? "" : historyKey) + AppDatabase.SYMBOL + (episodeUrl == null ? "" : episodeUrl));
    }

    public static List<Download> getAll() {
        try {
            return AppDatabase.get().getDownloadDao().findAll();
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    public static Download find(String id) {
        try {
            return AppDatabase.get().getDownloadDao().find(id);
        } catch (Exception e) {
            return null;
        }
    }

    public static Download find(String historyKey, String episodeUrl) {
        return find(downloadId(historyKey, episodeUrl));
    }

    public static Download findDone(String historyKey, String episodeUrl) {
        Download item = find(historyKey, episodeUrl);
        return item != null && item.getStatus() == DONE ? item : null;
    }

    /**
     * 按集链接单独查已完成记录。historyKey 含 cid，下载时与播放时 cid 不一致
     * （换配置 / 换源）时按 historyKey+episodeUrl 的 md5 id 会 miss，这里兜底。
     */
    public static Download findDoneByEpisodeUrl(String episodeUrl) {
        if (episodeUrl == null || episodeUrl.isEmpty()) return null;
        try {
            return AppDatabase.get().getDownloadDao().findDoneByEpisodeUrl(episodeUrl);
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean isDownloaded(String historyKey, String episodeUrl) {
        return findDone(historyKey, episodeUrl) != null;
    }

    public Download save() {
        AppDatabase.get().getDownloadDao().insertOrUpdate(this);
        return this;
    }

    public void saveAsync() {
        Task.execute(this::save);
    }

    public Download delete() {
        AppDatabase.get().getDownloadDao().delete(getId());
        return this;
    }

    public boolean isDone() {
        return status == DONE;
    }

    public boolean isActive() {
        return status == QUEUED || status == DOWNLOADING;
    }

    public boolean isPaused() {
        return status == PAUSED;
    }

    public boolean isFailed() {
        return status == FAILED;
    }

    /** Media3 实时百分比（HLS 等总大小未知时按分片算），不入库，列表刷新时注入。 */
    @Ignore
    private transient int livePercent = -1;

    public void setLivePercent(int livePercent) {
        this.livePercent = livePercent;
    }

    /** 0~100：percent 字段优先（本地文件引擎写回），其次按字节算，最后 Media3 实时百分比。 */
    public int getProgress() {
        if (percent >= 0) return Math.min(100, percent);
        if (totalBytes > 0 && downloadedBytes >= 0) return (int) Math.min(100, downloadedBytes * 100 / totalBytes);
        return livePercent >= 0 ? Math.min(100, livePercent) : -1;
    }

    public int getPercent() {
        return percent;
    }

    public void setPercent(int percent) {
        this.percent = percent;
    }

    @NonNull
    public String getId() {
        return id;
    }

    public void setId(@NonNull String id) {
        this.id = id;
    }

    public String getHistoryKey() {
        return historyKey;
    }

    public void setHistoryKey(String historyKey) {
        this.historyKey = historyKey;
    }

    public String getVodName() {
        return vodName;
    }

    public void setVodName(String vodName) {
        this.vodName = vodName;
    }

    public String getVodPic() {
        return vodPic == null ? "" : vodPic;
    }

    public void setVodPic(String vodPic) {
        this.vodPic = vodPic;
    }

    public String getEpisodeName() {
        return episodeName;
    }

    public void setEpisodeName(String episodeName) {
        this.episodeName = episodeName;
    }

    public String getEpisodeUrl() {
        return episodeUrl == null ? "" : episodeUrl;
    }

    public void setEpisodeUrl(String episodeUrl) {
        this.episodeUrl = episodeUrl;
    }

    public String getResolvedUrl() {
        return resolvedUrl == null ? "" : resolvedUrl;
    }

    public void setResolvedUrl(String resolvedUrl) {
        this.resolvedUrl = resolvedUrl;
    }

    public String getHeadersJson() {
        return headersJson == null ? "" : headersJson;
    }

    public void setHeadersJson(String headersJson) {
        this.headersJson = headersJson;
    }

    public String getMimeType() {
        return mimeType == null ? "" : mimeType;
    }

    public void setMimeType(String mimeType) {
        this.mimeType = mimeType;
    }

    public String getLocalPath() {
        return localPath == null ? "" : localPath;
    }

    public void setLocalPath(String localPath) {
        this.localPath = localPath;
    }

    public long getTotalBytes() {
        return totalBytes;
    }

    public void setTotalBytes(long totalBytes) {
        this.totalBytes = totalBytes;
    }

    public long getDownloadedBytes() {
        return downloadedBytes;
    }

    public void setDownloadedBytes(long downloadedBytes) {
        this.downloadedBytes = downloadedBytes;
    }

    public int getStatus() {
        return status;
    }

    public void setStatus(int status) {
        this.status = status;
    }

    public long getCreateTime() {
        return createTime;
    }

    public void setCreateTime(long createTime) {
        this.createTime = createTime;
    }

    public long getDuration() {
        return duration;
    }

    public void setDuration(long duration) {
        this.duration = duration;
    }

    public String getFlagName() {
        return flagName;
    }

    public void setFlagName(String flagName) {
        this.flagName = flagName;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public void setFailureReason(String failureReason) {
        this.failureReason = failureReason;
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof Download it)) return false;
        return Objects.equals(getId(), it.getId());
    }

    @Override
    public int hashCode() {
        return Objects.hash(getId());
    }

    @NonNull
    @Override
    public String toString() {
        return App.gson().toJson(this);
    }

    @Override
    public boolean isSameItem(Download other) {
        return equals(other);
    }

    @Override
    public boolean isSameContent(Download other) {
        return getStatus() == other.getStatus() && getDownloadedBytes() == other.getDownloadedBytes() && getTotalBytes() == other.getTotalBytes() && getPercent() == other.getPercent() && Objects.equals(getFailureReason(), other.getFailureReason()) && Objects.equals(getLocalPath(), other.getLocalPath()) && Objects.equals(getVodPic(), other.getVodPic()) && Objects.equals(getVodName(), other.getVodName()) && Objects.equals(getEpisodeName(), other.getEpisodeName());
    }
}
