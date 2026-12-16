package com.fongmi.android.tv.download;

import android.text.TextUtils;

import androidx.media3.common.C;

import com.github.catvod.utils.Prefers;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 已下载集的每集独立播放记忆：key 是 downloadId（一集一条），不共用 History 的
 * 单槽 position。History 只有「整剧一个 position + 集名」，不同集/不同剧（尤其
 * historyKey 为空的恢复记录共用空 key 时）会互相串位；这里每集存自己的位置，
 * 离线播放打开哪集就续哪集，新集无记录从 0 开始。
 */
public final class DownloadPositions {

    private static final String POS_PREFIX = "download_pos_";
    private static final String DUR_PREFIX = "download_dur_";
    /** 周期回调（onTimeChanged）写太频繁时节流：位置变化不足 3 秒不重复落盘。 */
    private static final Map<String, Long> LAST_WRITTEN = new ConcurrentHashMap<>();

    private DownloadPositions() {
    }

    /** 该集上次播放位置（毫秒），无记录/已播完返回 {@link C#TIME_UNSET}（从头播）。 */
    public static long getPosition(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return C.TIME_UNSET;
        long position = Prefers.getLong(POS_PREFIX + downloadId, C.TIME_UNSET);
        return ResumePolicy.normalizeResume(position, getDuration(downloadId));
    }

    public static long getDuration(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return C.TIME_UNSET;
        return Prefers.getLong(DUR_PREFIX + downloadId, C.TIME_UNSET);
    }

    /**
     * 保存该集位置。position&lt;=0（还没开始播/播放器未就绪）不写，避免把旧记忆冲掉；
     * 播到片尾（ResumePolicy 判定不值得续）或退回开头则清掉，下次从头播。
     */
    public static void save(String downloadId, long position, long duration) {
        if (TextUtils.isEmpty(downloadId) || position <= 0) return;
        if (ResumePolicy.normalizeResume(position, duration) == C.TIME_UNSET) {
            remove(downloadId);
            return;
        }
        Long last = LAST_WRITTEN.get(downloadId);
        if (last != null && Math.abs(position - last) < 3000) return;
        LAST_WRITTEN.put(downloadId, position);
        Prefers.put(POS_PREFIX + downloadId, position);
        if (duration > 0) Prefers.put(DUR_PREFIX + downloadId, duration);
    }

    /** 删除下载时一并清掉它的播放记忆，删后重下从头播、不串旧位置。 */
    public static void remove(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        LAST_WRITTEN.remove(downloadId);
        Prefers.remove(POS_PREFIX + downloadId);
        Prefers.remove(DUR_PREFIX + downloadId);
    }
}
