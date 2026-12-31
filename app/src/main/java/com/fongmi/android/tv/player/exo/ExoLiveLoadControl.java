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
 * <p>Live is detected from the parameters' timeline window
 * ({@code isDynamic} / {@code isLive()}), the session live hint, or a set
 * {@link LoadControl.Parameters#targetLiveOffsetUs}. The target offset
 * alone is not enough: on TV the MediaItem live configuration deliberately
 * leaves the target offset unset so the playlist fills it in, and Media3
 * then reports {@link C#TIME_UNSET} in the load-control parameters even
 * for a dynamic live window whose playlist-derived target offset is known.
 * Relying on it alone silently routed every TV live channel through the
 * delegate, whose learned thresholds (observed start 5s / rebuffer 8s,
 * ready at ~8s buffered) and loading/memory gates are exactly what this
 * wrapper exists to bypass. VOD (static window, no live hint) keeps the
 * delegate's thresholds byte for byte. For live, playback starts after
 * {@link #LIVE_START_BUFFER_MS} of playout buffer (rebuffer:
 * {@link #LIVE_REBUFFER_MS}), capped at half the target live offset so a
 * low-latency edge is not chased. The delegate's {@code shouldStartPlayback}
 * is deliberately not consulted for live: in the automatic profile that call
 * locks/raises learned thresholds, which must not happen for live.
 *
 * <p>A static window no longer than {@link #SHORT_WINDOW_MAX_MS} takes the
 * same thresholds: some live sources serve a ~10s playlist with
 * {@code ENDLIST}, so playback reaches {@code ENDED} every cycle and the
 * caller silently re-fetches the same URL. Classified as VOD, that cycle
 * paid the delegate's 8s/15s thresholds and ~7s of black/buffering per
 * ~10s of picture; with live thresholds the re-fetch starts playing as
 * soon as the first segment lands. A genuinely short VOD clip gets the
 * same lower start threshold, which is the only side effect.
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
    /** Static windows at most this long use the live thresholds (see above). */
    static final long SHORT_WINDOW_MAX_MS = 15_000L;

    private final LoadControl delegate;
    private final DefaultLoadControl plainLiveLoadControl;
    private final Map<PlayerId, Boolean> liveByPlayer = new ConcurrentHashMap<>();
    // Last timeline window classified, so the frequent load-control calls
    // do not allocate a Window or re-read the timeline each time. The
    // timeline object identity changes on every playlist refresh, which
    // is exactly when reclassification is needed.
    private Timeline lastTimeline;
    private int lastWindowIndex = C.INDEX_UNSET;
    private boolean lastWindowLive;
    private long lastWindowTargetOffsetUs = C.TIME_UNSET;

    ExoLiveLoadControl(LoadControl delegate) {
        this.delegate = delegate;
        this.plainLiveLoadControl = new DefaultLoadControl.Builder().build();
    }

    /**
     * Pure live verdict from the signals available in the parameters:
     * an explicit target live offset, a dynamic/live timeline window, a
     * short static window (the ENDED-cycle live source), or the session
     * live hint. Any one is enough; none present means VOD.
     */
    static boolean isLiveSignals(long targetLiveOffsetUs,
            boolean windowDynamic, boolean windowLive,
            long windowDurationMs, boolean hintLive) {
        if (targetLiveOffsetUs != C.TIME_UNSET) return true;
        if (windowDynamic || windowLive) return true;
        if (hintLive) return true;
        return windowDurationMs > 0
                && windowDurationMs <= SHORT_WINDOW_MAX_MS;
    }

    private boolean isLive(Parameters parameters) {
        if (parameters == null
                || PlayerId.PRELOAD.equals(parameters.playerId)) {
            return false;
        }
        if (parameters.targetLiveOffsetUs != C.TIME_UNSET) return true;
        classifyWindow(parameters);
        if (lastWindowLive) return true;
        return ExoLiveSignal.isLive(ExoLiveSignal.current());
    }

    /**
     * Reads (and caches) the live verdict and playlist-derived target
     * offset of the parameters' timeline window. A missing/empty timeline
     * (before the manifest lands) leaves the previous verdict untouched
     * only when it is the same timeline object; a new empty timeline
     * resets to not-live so a following VOD item cannot inherit it.
     */
    private void classifyWindow(Parameters parameters) {
        Timeline timeline = parameters.timeline;
        int windowIndex = windowIndexOf(timeline, parameters);
        if (timeline == lastTimeline && windowIndex == lastWindowIndex) {
            return;
        }
        lastTimeline = timeline;
        lastWindowIndex = windowIndex;
        lastWindowLive = false;
        lastWindowTargetOffsetUs = C.TIME_UNSET;
        if (timeline == null || timeline.isEmpty()
                || windowIndex < 0
                || windowIndex >= timeline.getWindowCount()) {
            return;
        }
        Timeline.Window window =
                timeline.getWindow(windowIndex, new Timeline.Window());
        lastWindowLive = isLiveSignals(C.TIME_UNSET,
                window.isDynamic, window.isLive(),
                window.getDurationMs(), false);
        if (window.liveConfiguration != null
                && window.liveConfiguration.targetOffsetMs
                != C.TIME_UNSET) {
            lastWindowTargetOffsetUs =
                    window.liveConfiguration.targetOffsetMs * 1_000L;
        }
    }

    /**
     * Window index for the parameters' media period. MediaPeriodId has no
     * windowIndex field in Media3; resolve it through the timeline by
     * period uid. Returns {@link C#INDEX_UNSET} when unresolvable.
     */
    private static int windowIndexOf(Timeline timeline, Parameters parameters) {
        if (timeline == null || timeline.isEmpty()
                || parameters.mediaPeriodId == null
                || parameters.mediaPeriodId.periodUid == null) {
            return C.INDEX_UNSET;
        }
        int periodIndex = timeline.getIndexOfPeriod(
                parameters.mediaPeriodId.periodUid);
        if (periodIndex < 0 || periodIndex >= timeline.getPeriodCount()) {
            return C.INDEX_UNSET;
        }
        return timeline.getPeriod(periodIndex, new Timeline.Period()).windowIndex;
    }

    /** Target offset for the threshold cap: explicit, else playlist-derived. */
    private long effectiveTargetLiveOffsetUs(Parameters parameters) {
        if (parameters.targetLiveOffsetUs != C.TIME_UNSET) {
            return parameters.targetLiveOffsetUs;
        }
        classifyWindow(parameters);
        return lastWindowTargetOffsetUs;
    }

    static int liveThresholdMs(boolean rebuffering) {
        return rebuffering ? LIVE_REBUFFER_MS : LIVE_START_BUFFER_MS;
    }

    private boolean rememberLive(Parameters parameters) {
        boolean live = isLive(parameters);
        if (parameters != null && parameters.playerId != null
                && !PlayerId.PRELOAD.equals(parameters.playerId)) {
            // Within one item (onPrepared clears the entry for the next),
            // a temporarily empty timeline must not flip a live verdict
            // back to the delegate mid-channel.
            if (!live && isLivePlayer(parameters.playerId)
                    && (parameters.timeline == null
                    || parameters.timeline.isEmpty())) {
                live = true;
            }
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
        lastTimeline = null;
        lastWindowIndex = C.INDEX_UNSET;
        lastWindowLive = false;
        lastWindowTargetOffsetUs = C.TIME_UNSET;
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
        if (rememberLive(parameters)) {
            return plainLiveLoadControl.shouldContinueLoading(parameters);
        }
        return delegate.shouldContinueLoading(parameters);
    }

    @Override
    public boolean shouldStartPlayback(Parameters parameters) {
        if (!rememberLive(parameters)) {
            return delegate.shouldStartPlayback(parameters);
        }
        return AutoLoadControl.reachedAdaptiveThreshold(
                parameters.bufferedDurationUs,
                parameters.playbackSpeed,
                effectiveTargetLiveOffsetUs(parameters),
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
