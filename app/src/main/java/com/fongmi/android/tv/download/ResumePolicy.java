package com.fongmi.android.tv.download;

import androidx.media3.common.C;

/**
 * 播放记忆的续播位置归一化（纯逻辑，两个播放链路共用）。
 *
 * <p>规则（任务约定）：</p>
 * <ul>
 *   <li>没有有效位置（{@link C#TIME_UNSET} 或负数）→ 从头播；</li>
 *   <li>位置小于 5 秒 → 从头播（刚开头没必要续）；</li>
 *   <li>位置超过总时长 → 从头播（换了清晰度/源导致时长变了）；</li>
 *   <li>剩余不足 10 秒，或已播 95% 以上 → 从头播（片尾再续没有意义，下次应从头或跳下一集）。</li>
 * </ul>
 * <p>返回 {@link C#TIME_UNSET} 表示“从头播”，调用方再按原有逻辑叠加片头跳过。</p>
 */
public final class ResumePolicy {

    public static final long MIN_RESUME_MS = 5000;
    public static final long MIN_REMAINING_MS = 10000;
    public static final double MAX_PLAYED_RATIO = 0.95;

    private ResumePolicy() {
    }

    public static long normalizeResume(long resumeMs, long durationMs) {
        if (resumeMs == C.TIME_UNSET || resumeMs < 0) return C.TIME_UNSET;
        if (durationMs <= 0) return resumeMs < MIN_RESUME_MS ? C.TIME_UNSET : resumeMs;
        if (resumeMs < MIN_RESUME_MS) return C.TIME_UNSET;
        if (resumeMs > durationMs) return C.TIME_UNSET;
        if (durationMs - resumeMs < MIN_REMAINING_MS) return C.TIME_UNSET;
        if ((double) resumeMs / (double) durationMs >= MAX_PLAYED_RATIO) return C.TIME_UNSET;
        return resumeMs;
    }

    /** 该位置是否值得续播（供 UI 显示“继续播放”时用）。 */
    public static boolean shouldResume(long resumeMs, long durationMs) {
        return normalizeResume(resumeMs, durationMs) != C.TIME_UNSET;
    }
}
