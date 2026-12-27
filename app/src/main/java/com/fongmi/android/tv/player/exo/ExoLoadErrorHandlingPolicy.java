package com.fongmi.android.tv.player.exo;

import androidx.media3.common.C;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;

/**
 * Load-error retries for EXO playback on TV and mobile.
 *
 * <p>Media3's default policy retries a failed manifest or media load 3
 * times with delays of 0s/1s/2s before the error becomes fatal. Token and
 * redirect live endpoints (and the segment hosts behind them) fail
 * transiently more often than that budget covers — a playlist refresh
 * that exhausts it surfaces as a playback error instead of recovering on
 * the next refresh, while a plain player keeps retrying. Raise the
 * minimum retry count for manifest and media loads to 6 and cap the
 * retry delay at 2s so a live playlist/segment recovers inside the live
 * window instead of after it. Non-retriable errors (parser failures,
 * file-not-found, cleartext, read-position-out-of-range) keep the
 * default policy's {@link C#TIME_UNSET} verdict unchanged, and track /
 * location fallback behaviour is inherited untouched.
 *
 * <p>Side effect: a genuinely dead channel or VOD link now takes a few
 * seconds longer to surface its error. That is the deliberate trade for
 * not killing a recoverable live channel on a transient failure.
 */
final class ExoLoadErrorHandlingPolicy extends DefaultLoadErrorHandlingPolicy {

    static final int MANIFEST_MEDIA_MIN_RETRY_COUNT = 6;
    static final long MAX_RETRY_DELAY_MS = 2_000L;

    @Override
    public int getMinimumLoadableRetryCount(int dataType) {
        if (dataType == C.DATA_TYPE_MANIFEST || dataType == C.DATA_TYPE_MEDIA) {
            return MANIFEST_MEDIA_MIN_RETRY_COUNT;
        }
        return super.getMinimumLoadableRetryCount(dataType);
    }

    @Override
    public long getRetryDelayMsFor(LoadErrorInfo loadErrorInfo) {
        long delayMs = super.getRetryDelayMsFor(loadErrorInfo);
        if (delayMs == C.TIME_UNSET) return C.TIME_UNSET;
        return Math.min(delayMs, MAX_RETRY_DELAY_MS);
    }
}
