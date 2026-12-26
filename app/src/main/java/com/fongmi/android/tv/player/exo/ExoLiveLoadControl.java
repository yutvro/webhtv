package com.fongmi.android.tv.player.exo;

import androidx.media3.common.C;
import androidx.media3.common.Timeline;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.upstream.Allocator;

import com.fongmi.android.tv.utils.Util;

/**
 * Live-only start/rebuffer thresholds wrapped around the configured
 * (VOD-tuned, possibly high-buffer / learning) load control.
 *
 * <p>Live is detected from {@link LoadControl.Parameters#targetLiveOffsetUs}:
 * Media3 sets it from the live window's live configuration and leaves it
 * {@link C#TIME_UNSET} for VOD, so no app-side live flag is needed and VOD
 * keeps the delegate's thresholds byte for byte. For live, playback starts
 * after {@link #LIVE_START_BUFFER_MS} of playout buffer (rebuffer:
 * {@link #LIVE_REBUFFER_MS}), capped at half the target live offset so a
 * low-latency edge is not chased. The delegate's {@code shouldStartPlayback}
 * is deliberately not consulted for live: in the automatic profile that call
 * locks/raises learned thresholds, which must not happen for live. Loading
 * itself (target bytes, min/max buffer, back buffer) stays with the delegate.
 */
final class ExoLiveLoadControl implements LoadControl {

    static final int LIVE_START_BUFFER_MS = 1_000;
    static final int LIVE_REBUFFER_MS = 2_000;

    private final LoadControl delegate;

    ExoLiveLoadControl(LoadControl delegate) {
        this.delegate = delegate;
    }

    static boolean isLive(Parameters parameters) {
        return parameters != null
                && !PlayerId.PRELOAD.equals(parameters.playerId)
                && parameters.targetLiveOffsetUs != C.TIME_UNSET;
    }

    // TV live aligns with plain Media3/OK影视 defaults (2.5s start, 5s
    // after rebuffer): resuming at 1s/2s on a weak TV network drains in
    // half a second and loops stall-play-stall. Mobile keeps 1s/2s.
    static final int TV_LIVE_START_BUFFER_MS = 2_500;
    static final int TV_LIVE_REBUFFER_MS = 5_000;

    static int liveThresholdMs(boolean rebuffering) {
        if (Util.isLeanback()) return rebuffering ? TV_LIVE_REBUFFER_MS : TV_LIVE_START_BUFFER_MS;
        return rebuffering ? LIVE_REBUFFER_MS : LIVE_START_BUFFER_MS;
    }

    @Override
    public void onPrepared(PlayerId playerId) {
        delegate.onPrepared(playerId);
    }

    @Override
    public void onTracksSelected(Parameters parameters, TrackGroupArray trackGroups,
            ExoTrackSelection[] trackSelections) {
        delegate.onTracksSelected(parameters, trackGroups, trackSelections);
    }

    @Override
    public void onStopped(PlayerId playerId) {
        delegate.onStopped(playerId);
    }

    @Override
    public void onReleased(PlayerId playerId) {
        delegate.onReleased(playerId);
    }

    @Override
    public Allocator getAllocator(PlayerId playerId) {
        return delegate.getAllocator(playerId);
    }

    @Override
    public long getBackBufferDurationUs(PlayerId playerId) {
        return delegate.getBackBufferDurationUs(playerId);
    }

    @Override
    public boolean retainBackBufferFromKeyframe(PlayerId playerId) {
        return delegate.retainBackBufferFromKeyframe(playerId);
    }

    @Override
    public boolean shouldContinueLoading(Parameters parameters) {
        return delegate.shouldContinueLoading(parameters);
    }

    @Override
    public boolean shouldStartPlayback(Parameters parameters) {
        if (!isLive(parameters)) return delegate.shouldStartPlayback(parameters);
        return AutoLoadControl.reachedAdaptiveThreshold(
                parameters.bufferedDurationUs,
                parameters.playbackSpeed,
                parameters.targetLiveOffsetUs,
                liveThresholdMs(parameters.rebuffering));
    }

    @Override
    public boolean shouldContinuePreloading(PlayerId playerId,
            Timeline timeline,
            MediaSource.MediaPeriodId mediaPeriodId, long bufferedDurationUs) {
        return delegate.shouldContinuePreloading(
                playerId, timeline, mediaPeriodId, bufferedDurationUs);
    }
}
