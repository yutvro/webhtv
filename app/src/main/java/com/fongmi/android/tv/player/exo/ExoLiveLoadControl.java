package com.fongmi.android.tv.player.exo;

import androidx.media3.common.C;
import androidx.media3.common.Timeline;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.upstream.Allocator;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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
 * locks/raises learned thresholds, which must not happen for live.
 *
 * <p>Live on both TV and mobile additionally takes its <em>loading</em>
 * decision from a plain {@link DefaultLoadControl} (Media3 defaults: load
 * until 50s buffered, no retained back buffer) instead of the VOD
 * delegate. The delegate's automatic profile loads only to a 30s minimum
 * / learned target-bytes tier and can pause loading outright under its
 * memory-pressure gate, and a configured back buffer keeps already-played
 * live data in the allocator; on a weak TV that combination lets the
 * forward buffer sit shallower than a plain player and can stop loading
 * minutes into a channel, drain, recover and repeat. The same delegate
 * gates exist on mobile, so the plain loading decision is shared. All
 * VOD keeps the delegate exactly as before. The plain control's own
 * allocator is never used for allocation ({@link #getAllocator} still
 * returns the delegate's), so its byte target never binds and only its
 * time thresholds decide. Live loading is bounded by the live window, so
 * the 50s plain target does not grow memory beyond what the window holds.
 *
 * <p>Start/rebuffer thresholds are the same on TV and mobile
 * (2.5s/5s): resuming live at 1s/2s on the phone drained within half a
 * second on a weak network and looped stall-play-stall exactly like the
 * TV did before its thresholds were raised.
 */
final class ExoLiveLoadControl implements LoadControl {

    static final int LIVE_START_BUFFER_MS = 2_500;
    static final int LIVE_REBUFFER_MS = 5_000;

    private final LoadControl delegate;
    private final DefaultLoadControl plainLiveLoadControl;
    private final Map<PlayerId, Boolean> liveByPlayer = new ConcurrentHashMap<>();

    ExoLiveLoadControl(LoadControl delegate) {
        this.delegate = delegate;
        this.plainLiveLoadControl = new DefaultLoadControl.Builder().build();
    }

    static boolean isLive(Parameters parameters) {
        return parameters != null
                && !PlayerId.PRELOAD.equals(parameters.playerId)
                && parameters.targetLiveOffsetUs != C.TIME_UNSET;
    }

    static int liveThresholdMs(boolean rebuffering) {
        return rebuffering ? LIVE_REBUFFER_MS : LIVE_START_BUFFER_MS;
    }

    static boolean usePlainLiveLoading(Parameters parameters) {
        return isLive(parameters);
    }

    private boolean rememberLive(Parameters parameters) {
        boolean live = isLive(parameters);
        if (parameters != null && parameters.playerId != null
                && !PlayerId.PRELOAD.equals(parameters.playerId)) {
            liveByPlayer.put(parameters.playerId, live);
        }
        return live;
    }

    private boolean isLivePlayer(PlayerId playerId) {
        return playerId != null
                && Boolean.TRUE.equals(liveByPlayer.get(playerId));
    }

    @Override
    public void onPrepared(PlayerId playerId) {
        if (playerId != null) liveByPlayer.remove(playerId);
        delegate.onPrepared(playerId);
        plainLiveLoadControl.onPrepared(playerId);
    }

    @Override
    public void onTracksSelected(Parameters parameters, TrackGroupArray trackGroups,
            ExoTrackSelection[] trackSelections) {
        rememberLive(parameters);
        delegate.onTracksSelected(parameters, trackGroups, trackSelections);
        plainLiveLoadControl.onTracksSelected(parameters, trackGroups, trackSelections);
    }

    @Override
    public void onStopped(PlayerId playerId) {
        if (playerId != null) liveByPlayer.remove(playerId);
        delegate.onStopped(playerId);
        plainLiveLoadControl.onStopped(playerId);
    }

    @Override
    public void onReleased(PlayerId playerId) {
        if (playerId != null) liveByPlayer.remove(playerId);
        delegate.onReleased(playerId);
        plainLiveLoadControl.onReleased(playerId);
    }

    @Override
    public Allocator getAllocator(PlayerId playerId) {
        return delegate.getAllocator(playerId);
    }

    @Override
    public long getBackBufferDurationUs(PlayerId playerId) {
        // Live retains no already-played data (plain-player default);
        // it only competes with the forward buffer in the allocator.
        if (isLivePlayer(playerId)) return 0;
        return delegate.getBackBufferDurationUs(playerId);
    }

    @Override
    public boolean retainBackBufferFromKeyframe(PlayerId playerId) {
        if (isLivePlayer(playerId)) return false;
        return delegate.retainBackBufferFromKeyframe(playerId);
    }

    @Override
    public boolean shouldContinueLoading(Parameters parameters) {
        rememberLive(parameters);
        if (usePlainLiveLoading(parameters)) {
            return plainLiveLoadControl.shouldContinueLoading(parameters);
        }
        return delegate.shouldContinueLoading(parameters);
    }

    @Override
    public boolean shouldStartPlayback(Parameters parameters) {
        rememberLive(parameters);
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
