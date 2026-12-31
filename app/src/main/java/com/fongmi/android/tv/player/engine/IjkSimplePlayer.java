package com.fongmi.android.tv.player.engine;

import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.SimpleBasePlayer;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.mpvplayer.MpvHlsProxy;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.player.cache.PlaybackDiskBufferStore;
import com.fongmi.android.tv.player.exo.ExoUtil;
import com.fongmi.android.tv.player.PlaybackResourceClassifier;
import com.fongmi.android.tv.player.PlayerHelper;
import com.fongmi.android.tv.player.PlaybackRoute;
import com.fongmi.android.tv.player.ijk.IjkBufferPolicy;
import com.fongmi.android.tv.player.ijk.IjkDecodePressurePolicy;
import com.fongmi.android.tv.player.ijk.IjkRealtimeRecoveryPolicy;
import com.fongmi.android.tv.setting.IjkPerformanceSetting;
import com.fongmi.android.tv.setting.PlaybackPerformanceCatalog;
import com.fongmi.android.tv.setting.PlaybackPerformanceSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.utils.Util;
import com.github.catvod.crawler.SpiderDebug;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import tv.danmaku.ijk.media.player.IMediaPlayer;
import tv.danmaku.ijk.media.player.IjkMediaPlayer;
import tv.danmaku.ijk.media.player.IjkTimedText;
import tv.danmaku.ijk.media.player.misc.ITrackInfo;

@UnstableApi
class IjkSimplePlayer extends SimpleBasePlayer implements IMediaPlayer.Listener {

    private static final long STATE_REFRESH_INTERVAL_MS = 1000;
    // First-frame watchdog: prepared (audio may already render) but no
    // MEDIA_INFO_VIDEO_RENDERING_START within this window escalates one
    // stage at a time: rebind Surface -> soft-decode rebuild -> engine
    // fallback. Each stage is tried at most once per episode.
    private static final long FIRST_FRAME_BUFFERING_DEFER_MS = 2000;
    private static final int FIRST_FRAME_MAX_BUFFERING_DEFERS = 2;
    // Prepare watchdog (live candidates only): the first-frame watchdog
    // arms after onPrepared, so a prepare that never completes (redirect
    // stall, dead token endpoint) previously hung forever with no error
    // for the owner to retry/fall back on.
    // Logged ready times are 2.4-5.4s; 12s is already generous
    // for a live candidate, 20s kept for non-candidate VOD.
    private static final long PREPARE_WATCHDOG_LIVE_MS = 12_000;
    private static final long PREPARE_WATCHDOG_MS = 20_000;
    // Bounded per-episode memory: size last reported for an
    // episode (codec selection + picture-queue cap on re-entry)
    // and episodes whose oversize hard decode already failed, so
    // switching back does not re-enter the crash/audio-only path.
    private static final int EPISODE_MEMORY_MAX = 32;
    private static final java.util.Map<String, int[]> EPISODE_VIDEO_SIZE =
            new java.util.LinkedHashMap<>();
    private static final java.util.Set<String> EPISODE_OVERSIZE_HARD_FAILED =
            new java.util.LinkedHashSet<>();

    private static final Commands COMMANDS = new Commands.Builder()
            .add(COMMAND_PLAY_PAUSE)
            .add(COMMAND_PREPARE)
            .add(COMMAND_STOP)
            .add(COMMAND_RELEASE)
            .add(COMMAND_SET_REPEAT_MODE)
            .add(COMMAND_GET_CURRENT_MEDIA_ITEM)
            .add(COMMAND_GET_TIMELINE)
            .add(COMMAND_GET_METADATA)
            .add(COMMAND_SET_MEDIA_ITEM)
            .add(COMMAND_CHANGE_MEDIA_ITEMS)
            .add(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .add(COMMAND_SEEK_TO_DEFAULT_POSITION)
            .add(COMMAND_GET_VOLUME)
            .add(COMMAND_SET_VOLUME)
            .add(COMMAND_SET_SPEED_AND_PITCH)
            .add(COMMAND_SET_VIDEO_SURFACE)
            .add(COMMAND_GET_TRACKS)
            .build();

    private final IjkMediaPlayer ijk;
    private final MpvHlsProxy hlsProxy;
    private final Runnable stateRefreshRunnable;
    private MediaItem mediaItem;
    private SurfaceHolder surfaceHolder;
    private Surface surface;
    private Surface boundSurface;
    private int openGeneration;
    private int prepareTimedOutGeneration = -1;
    private Runnable prepareWatchdogRunnable;
    private Object videoOutput;
    private PlaybackParameters playbackParameters;
    private PlaybackException playerError;
    private Tracks currentTracks;
    private Format selectedVideoFormat;
    private Format selectedAudioFormat;
    private VideoSize videoSize;
    private int playbackState;
    private int bufferingPercent;
    private long bufferingPositionMs;
    private int decode;
    private long pendingSeekPositionMs;
    private long pendingSeekRequestedAtMs;
    private boolean playWhenReady;
    private boolean loading;
    private boolean repeatOne;
    private boolean ownsSurface;
    private boolean currentDash;
    private volatile boolean resourceObservationActive;
    private volatile PlaybackResourceClassifier.Classification resourceClassification;
    private volatile String currentPlayableUrl;
    private volatile IjkBufferPolicy.Config automaticInputBufferConfig;
    private volatile IjkBufferPolicy.Config appliedInputBufferConfig;
    private volatile IjkDecodePressurePolicy.Config automaticDecodeControlConfig;
    private volatile IjkDecodePressurePolicy.Config appliedDecodeControlConfig;
    private IjkPlayerEngine.ErrorSnapshot lastErrorSnapshot;
    private volatile IjkPlayerEngine.OpenStage openStage;
    private volatile int lastHttpStatus;
    private volatile long lastNativeOffset;
    private volatile boolean longUrlProxied;
    private boolean prepared;
    private boolean newlyRenderedFirstFrame;
    private boolean renderedFirstFrameSeen;
    private IjkPlayerEngine.FirstFrameFallbackListener firstFrameFallbackListener;
    private final Runnable firstFrameWatchdogRunnable = this::onFirstFrameWatchdogTimeout;
    private String watchdogEpisodeKey;
    private int watchdogGeneration;
    private int watchdogArmedGeneration;
    private boolean watchdogArmed;
    private boolean watchdogSurfaceRebindTried;
    private boolean watchdogSoftRebuildTried;
    private boolean watchdogEngineFallbackTried;
    private boolean audioRenderingSeen;
    private boolean watchdogVideoSizeSeen;
    private int watchdogBufferingDefers;
    private int watchdogOriginalDecode;
    // Mid-playback video-output stall watchdog (live candidates only):
    // the first-frame watchdog disarms forever once a frame renders, so
    // a stream that plays a while and then stops producing video (no
    // picture, audio stuttering as the demuxer blocks on the unconsumed
    // video queue) never recovered. Sampled on the 1s state-refresh
    // tick; each recovery stage is tried at most once per episode.
    private boolean liveCandidate;
    // Per-item live latch: set once this item is judged live from an
    // authoritative manifest or the candidate short-window fallback,
    // cleared only when a different episode is set. Scene live alone
    // needs a fresh media manifest, and the stall itself stops the
    // refresh that keeps it fresh, so without the latch the live
    // verdict self-destructs exactly when the guard/tail recovery
    // need it.
    // A legacy duration guess never sets it (see
    // IjkStreamScenePolicy.isLive).
    private boolean everLiveThisItem;
    // Previous item on this player was live (channel switch):
    // provisional-live hint until the new manifest is observed.
    private boolean previousItemWasLive;
    private long openStartedAtMs;
    private boolean released;
    private int knownVideoWidth;
    private int knownVideoHeight;
    private long tailBufferingPositionMs = -1;
    private int stallSuspectSamples;
    private long stallGraceUntilMs;
    private boolean stallRebindTried;
    private boolean stallReopenTried;
    private boolean stallSoftRebuildTried;
    private int stallHealthySamples;
    private int networkFrozenSamples;
    private long networkFrozenPositionMs = -1;
    private long tailBufferingSinceMs;
    private long lastLiveReopenAtMs;
    private int consecutiveLiveReopens;
    // Next open is a live recovery reopen: start back from the live
    // edge (live_start_index) instead of sticking to it.
    private boolean pendingLiveBackoff;
    // Completion may report position 0; the last refresh sample is
    // the evidence playback actually reached the tail.
    private long lastKnownPositionMs;
    private float volume;
    private final com.fongmi.android.tv.player.PlaybackDiagnosticCollector diagnostics =
            new com.fongmi.android.tv.player.PlaybackDiagnosticCollector("ijk", "packaged-IjkMediaPlayer");
    private String diagnosticTrace = "none";
    private long lastDiagnosticMs;

    void setDiagnosticTrace(String trace) { diagnosticTrace = trace; }

    private void diagnosticEvent(String stage, int what, int extra, boolean error) {
        diagnostics.emit(diagnostics.context(), "ijk.event", "IMediaPlayer.Listener", "ijk-instance; callback-media-unconfirmed", e -> e
                .severity(error ? "error" : "info").observed("stage", stage).observed("value", what).observed("errorCode", extra)
                .observed("state", playbackState).observed("playWhenReady", playWhenReady)
                .unknown("physicalVideo", com.github.catvod.crawler.diagnostics.DiagnosticEvent.Status.NOT_OBSERVABLE)
                .unknown("audibility", com.github.catvod.crawler.diagnostics.DiagnosticEvent.Status.NOT_OBSERVABLE));
    }

    IjkSimplePlayer(int decode) {
        super(Looper.getMainLooper());
        this.decode = decode;
        ijk = new IjkMediaPlayer();
        ijk.setListener(this);
        ijk.setOnNativeInvokeListener(this::onNativeInvoke);
        hlsProxy = new MpvHlsProxy(PlayerSetting.IJK);
        stateRefreshRunnable = this::refreshPlaybackState;
        playbackParameters = PlaybackParameters.DEFAULT;
        currentTracks = Tracks.EMPTY;
        videoSize = VideoSize.UNKNOWN;
        playbackState = Player.STATE_IDLE;
        pendingSeekPositionMs = C.TIME_UNSET;
        pendingSeekRequestedAtMs = C.TIME_UNSET;
        playWhenReady = true;
        volume = 1f;
        automaticInputBufferConfig = IjkBufferPolicy.safeInitialConfig();
        appliedInputBufferConfig = IjkBufferPolicy.safeInitialConfig();
        automaticDecodeControlConfig = IjkDecodePressurePolicy.automaticInitialConfig();
        appliedDecodeControlConfig = IjkDecodePressurePolicy.automaticInitialConfig();
        lastErrorSnapshot = IjkPlayerEngine.ErrorSnapshot.none();
        watchdogOriginalDecode = decode;
        resetOpenDiagnostics();
    }

    void setFirstFrameFallbackListener(
            IjkPlayerEngine.FirstFrameFallbackListener listener) {
        firstFrameFallbackListener = listener;
    }

    int getDecode() {
        return decode;
    }

    @Override
    protected State getState() {
        int state = playbackState;
        boolean isLoading = loading && state != Player.STATE_IDLE && state != Player.STATE_ENDED;
        boolean firstFrameEvent = newlyRenderedFirstFrame;
        newlyRenderedFirstFrame = false;
        State.Builder builder = new State.Builder()
                .setAvailableCommands(COMMANDS)
                .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(state)
                .setIsLoading(isLoading)
                .setPlayerError(playerError)
                .setRepeatMode(repeatOne ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF)
                .setPlaybackParameters(playbackParameters)
                .setVideoSize(videoSize)
                .setNewlyRenderedFirstFrame(firstFrameEvent)
                .setVolume(volume)
                .setPlaylist(mediaItem == null ? ImmutableList.of() : ImmutableList.of(mediaItemData()))
                .setCurrentMediaItemIndex(mediaItem == null ? C.INDEX_UNSET : 0);
        if (mediaItem != null) {
            long duration = duration();
            long position = position();
            long buffered = bufferedPosition(position, duration);
            builder.setContentPositionMs(isPlayingInternal() ? PositionSupplier.getExtrapolating(position, playbackParameters.speed) : PositionSupplier.getConstant(position));
            builder.setContentBufferedPositionMs(PositionSupplier.getConstant(buffered));
            builder.setTotalBufferedDurationMs(PositionSupplier.getConstant(Math.max(0, buffered - position)));
        }
        return builder.build();
    }

    private MediaItemData mediaItemData() {
        long duration = duration();
        IjkStreamScenePolicy.Decision scene = streamSceneDecision(duration);
        MediaItemData.Builder builder = new MediaItemData.Builder(mediaItem.mediaId)
                .setMediaItem(mediaItem)
                .setMediaMetadata(mediaItem.mediaMetadata)
                .setDurationUs(duration == C.TIME_UNSET ? C.TIME_UNSET : duration * 1000)
                .setIsSeekable(scene.seekable())
                .setIsDynamic(scene.dynamic())
                .setManifest(scene.timelineSnapshot())
                .setTracks(currentTracks);
        if (scene.authoritative() && scene.live()) {
            MediaItem.LiveConfiguration.Builder live =
                    new MediaItem.LiveConfiguration.Builder();
            if (scene.targetOffsetMs() != C.TIME_UNSET) {
                live.setTargetOffsetMs(scene.targetOffsetMs());
            }
            builder.setLiveConfiguration(live.build());
        }
        return builder.build();
    }

    Tracks getCurrentTracksSnapshot() {
        return currentTracks;
    }

    @Nullable
    Format getSelectedVideoFormatSnapshot() {
        return selectedVideoFormat;
    }

    @Nullable
    Format getSelectedAudioFormatSnapshot() {
        return selectedAudioFormat;
    }

    String getVideoCodecInfoSnapshot() {
        return ijk.getVideoCodecInfo();
    }

    String getAudioCodecInfoSnapshot() {
        return ijk.getAudioCodecInfo();
    }

    int getVideoDecoderSnapshot() {
        try {
            return ijk.getVideoDecoder();
        } catch (Throwable error) {
            if (SpiderDebug.isEnabled()) SpiderDebug.log("ijk", "decoder fact unavailable type=%s", error.getClass().getSimpleName());
            return IjkMediaPlayer.FFP_PROPV_DECODER_UNKNOWN;
        }
    }

    IjkPlayerEngine.ErrorSnapshot getLastErrorSnapshot() {
        return lastErrorSnapshot;
    }

    IjkPlayerEngine.DropRateSnapshot getDropRateSnapshot() {
        try {
            float rate = ijk.getDropFrameRate();
            float decodeFps = ijk.getVideoDecodeFramesPerSecond();
            boolean available = prepared
                    && renderedFirstFrameSeen
                    && Float.isFinite(rate)
                    && rate >= 0f
                    && Float.isFinite(decodeFps)
                    && decodeFps > 0f;
            int permille = available
                    ? (int) Math.max(0,
                    Math.min(10_000, Math.round(rate * 1_000f)))
                    : 0;
            return new IjkPlayerEngine.DropRateSnapshot(
                    available, permille);
        } catch (Throwable error) {
            if (SpiderDebug.isEnabled()) {
                SpiderDebug.log(
                        "ijk-runtime-profile",
                        "drop-rate unavailable errorType=%s action=keep-unknown",
                        error.getClass().getSimpleName());
            }
            return IjkPlayerEngine.DropRateSnapshot.unknown();
        }
    }

    long getTcpSpeedSnapshot() {
        try {
            return Math.max(0, ijk.getTcpSpeed());
        } catch (Throwable error) {
            if (SpiderDebug.isEnabled()) SpiderDebug.log("ijk", "tcp speed fact unavailable type=%s", error.getClass().getSimpleName());
            return 0;
        }
    }

    long getBitrateSnapshot() {
        try {
            return Math.max(0, ijk.getBitRate());
        } catch (Throwable error) {
            if (SpiderDebug.isEnabled()) SpiderDebug.log("ijk", "bitrate fact unavailable type=%s", error.getClass().getSimpleName());
            return 0;
        }
    }

    List<Long> adSplicePointsMs() {
        return hlsProxy.adSplicePointsMs();
    }

    Long getLiveLagLowerBoundSnapshot() {
        MpvHlsProxy.LiveLagSnapshot snapshot = hlsProxy.liveLagSnapshot(
                getNativeBufferedDurationSnapshot());
        return snapshot.known() ? snapshot.lowerBoundMs() : null;
    }

    IjkRealtimeRecoveryPolicy.QueueSnapshot getRealtimeQueueSnapshot() {
        try {
            Tracks tracks = currentTracks;
            return new IjkRealtimeRecoveryPolicy.QueueSnapshot(
                    true,
                    tracks.containsType(C.TRACK_TYPE_AUDIO),
                    tracks.containsType(C.TRACK_TYPE_VIDEO),
                    ijk.getAudioCachedDuration(),
                    ijk.getVideoCachedDuration(),
                    ijk.getAudioCachedBytes(),
                    ijk.getVideoCachedBytes(),
                    ijk.getAudioCachedPackets(),
                    ijk.getVideoCachedPackets());
        } catch (Throwable error) {
            if (SpiderDebug.isEnabled()) {
                SpiderDebug.log("ijk-realtime",
                        "queue facts unavailable errorType=%s action=keep-unknown",
                        error.getClass().getSimpleName());
            }
            return IjkRealtimeRecoveryPolicy.QueueSnapshot.unknown();
        }
    }

    IjkDecodePressurePolicy.DecodeSnapshot getDecodePressureSnapshot() {
        try {
            float decodeFps = ijk.getVideoDecodeFramesPerSecond();
            float outputFps = ijk.getVideoOutputFramesPerSecond();
            return new IjkDecodePressurePolicy.DecodeSnapshot(
                    true, decodeFps, outputFps);
        } catch (Throwable error) {
            if (SpiderDebug.isEnabled()) {
                SpiderDebug.log("ijk-decode",
                        "fps facts unavailable errorType=%s action=keep-unknown",
                        error.getClass().getSimpleName());
            }
            return IjkDecodePressurePolicy.DecodeSnapshot.unknown();
        }
    }

    private long getNativeBufferedDurationSnapshot() {
        try {
            long audio = Math.max(0, ijk.getAudioCachedDuration());
            long video = Math.max(0, ijk.getVideoCachedDuration());
            Tracks tracks = currentTracks;
            return IjkBufferedDurationPolicy.resolve(
                    tracks.containsType(C.TRACK_TYPE_AUDIO),
                    tracks.containsType(C.TRACK_TYPE_VIDEO),
                    audio,
                    video);
        } catch (Throwable error) {
            if (SpiderDebug.isEnabled()) {
                SpiderDebug.log("ijk-buffer",
                        "buffer-duration unavailable errorType=%s action=keep-unknown",
                        error.getClass().getSimpleName());
            }
            return 0;
        }
    }

    void setDecode(int decode) {
        this.decode = decode;
        watchdogOriginalDecode = decode;
    }

    void stageAutomaticInputBufferConfig(IjkBufferPolicy.Config config) {
        automaticInputBufferConfig = config == null
                ? IjkBufferPolicy.safeInitialConfig() : config;
    }

    IjkBufferPolicy.Config getAppliedInputBufferConfig() {
        return appliedInputBufferConfig;
    }

    void stageAutomaticDecodeControlConfig(
            IjkDecodePressurePolicy.Config config) {
        automaticDecodeControlConfig = config == null
                ? IjkDecodePressurePolicy.automaticInitialConfig() : config;
    }

    IjkDecodePressurePolicy.Config getAppliedDecodeControlConfig() {
        return appliedDecodeControlConfig;
    }

    @Override
    protected ListenableFuture<?> handleSetMediaItems(List<MediaItem> mediaItems, int startIndex, long startPositionMs) {
        invalidateResourceObservation();
        mediaItem = mediaItems.isEmpty() ? null : mediaItems.get(0);
        String episodeKey = episodeKey(mediaItem);
        if (episodeKey == null || !episodeKey.equals(watchdogEpisodeKey)) {
            // Channel switch: free the old decoder/audio now, not
            // whenever prepare happens to run; a wedged 4K hard
            // decoder otherwise keeps running into the new item.
            stopNativeForItemChange();
            resetWatchdogForEpisode(episodeKey);
        } else {
            // Same episode re-set (retry/line restart): keep the spent
            // stage budget so the watchdog cannot loop, just disarm until
            // the new prepare completes.
            cancelFirstFrameWatchdog();
        }
        setPendingSeek(mediaItem != null && startPositionMs > 0 ? startPositionMs : C.TIME_UNSET);
        playbackState = mediaItem == null ? Player.STATE_IDLE : Player.STATE_IDLE;
        loading = false;
        currentTracks = Tracks.EMPTY;
        selectedVideoFormat = null;
        selectedAudioFormat = null;
        playerError = null;
        prepared = false;
        bufferingPercent = 0;
        bufferingPositionMs = 0;
        newlyRenderedFirstFrame = false;
        renderedFirstFrameSeen = false;
        lastErrorSnapshot = IjkPlayerEngine.ErrorSnapshot.none();
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleAddMediaItems(int index, List<MediaItem> mediaItems) {
        invalidateResourceObservation();
        mediaItem = mediaItems.isEmpty() ? null : mediaItems.get(0);
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleReplaceMediaItems(int fromIndex, int toIndex, List<MediaItem> mediaItems) {
        if (mediaItems.isEmpty()) invalidateResourceObservation();
        MediaItem next = mediaItems.isEmpty() ? null : mediaItems.get(0);
        // Metadata-only replace (same episode) must not stop
        // playback; a different episode is a channel switch.
        String nextKey = episodeKey(next);
        if (nextKey == null || !nextKey.equals(watchdogEpisodeKey)) {
            stopNativeForItemChange();
            resetWatchdogForEpisode(nextKey);
        }
        mediaItem = next;
        return Futures.immediateVoidFuture();
    }

    /**
     * Stop/reset the native player for an item change, each step
     * guarded so one native failure cannot skip the rest. The
     * Surface itself is kept for the next bind; only the binding
     * is dropped.
     */
    private void stopNativeForItemChange() {
        cancelPrepareWatchdog();
        cancelFirstFrameWatchdog();
        stopStateRefresh();
        try {
            if (playbackState != Player.STATE_IDLE && prepared) ijk.stop();
        } catch (Throwable ignored) {
        }
        try {
            ijk.reset();
        } catch (Throwable ignored) {
        }
        try {
            hlsProxy.clear();
        } catch (Throwable ignored) {
        }
        invalidateResourceObservation();
        boundSurface = null;
        openStartedAtMs = 0;
        prepared = false;
        loading = false;
        liveCandidate = false;
        currentDash = false;
        audioRenderingSeen = false;
        watchdogVideoSizeSeen = false;
        renderedFirstFrameSeen = false;
        newlyRenderedFirstFrame = false;
        currentTracks = Tracks.EMPTY;
        selectedVideoFormat = null;
        selectedAudioFormat = null;
        videoSize = VideoSize.UNKNOWN;
        ijk.setExpectedVideoSize(0, 0);
    }

    @Override
    protected ListenableFuture<?> handleRemoveMediaItems(int fromIndex, int toIndex) {
        invalidateResourceObservation();
        stopNativeForItemChange();
        resetWatchdogForEpisode(null);
        mediaItem = null;
        playbackState = Player.STATE_IDLE;
        loading = false;
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handlePrepare() {
        openCurrent();
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleSetPlayWhenReady(boolean playWhenReady) {
        this.playWhenReady = playWhenReady;
        hlsProxy.setPlaybackPaused(!playWhenReady);
        if (playbackState == Player.STATE_READY) {
            if (playWhenReady) ijk.start();
            else ijk.pause();
        }
        if (!playWhenReady) {
            cancelFirstFrameWatchdog();
            stallSuspectSamples = 0;
            requestPreload(Math.max(0, position()));
        } else {
            maybeArmFirstFrameWatchdog();
        }
        diagnosticEvent("play-when-ready", playWhenReady ? 1 : 0, 0, false);
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleStop() {
        diagnostics.end("stop-request");
        stopInternal(true);
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleRelease() {
        if (released) return Futures.immediateVoidFuture();
        released = true;
        diagnostics.end("release-request");
        cancelPrepareWatchdog();
        cancelFirstFrameWatchdog();
        stopStateRefresh();
        firstFrameFallbackListener = null;
        if (currentDash) {
            releaseDashSafely();
            return Futures.immediateVoidFuture();
        }
        try {
            stopInternal(false);
        } catch (Throwable ignored) {
        }
        try {
            clearVideoOutput();
        } catch (Throwable ignored) {
        }
        try {
            hlsProxy.release();
        } catch (Throwable ignored) {
        }
        try {
            ijk.release();
        } catch (Throwable ignored) {
        }
        return Futures.immediateVoidFuture();
    }

    private void releaseDashSafely() {
        stopStateRefresh();
        loading = false;
        playWhenReady = false;
        currentTracks = Tracks.EMPTY;
        selectedVideoFormat = null;
        selectedAudioFormat = null;
        videoSize = VideoSize.UNKNOWN;
        try {
            ijk.resetListeners();
        } catch (Throwable ignored) {
        }
        try {
            clearVideoOutput();
        } catch (Throwable ignored) {
        }
        try {
            ijk.stop();
        } catch (Throwable e) {
            SpiderDebug.log("ijk",
                    "dash switch stop failed errorType=%s action=continue-release",
                    e.getClass().getSimpleName());
        }
        SpiderDebug.log("ijk", "dash switch deferred release scheduled");
        Task.schedule(() -> {
            try {
                ijk.release();
                SpiderDebug.log("ijk", "dash switch deferred release complete");
            } catch (Throwable e) {
                SpiderDebug.log("ijk",
                        "dash switch deferred release failed errorType=%s action=release-proxy",
                        e.getClass().getSimpleName());
            } finally {
                hlsProxy.release();
            }
        }, 800, TimeUnit.MILLISECONDS);
    }

    @Override
    protected ListenableFuture<?> handleSetRepeatMode(int repeatMode) {
        repeatOne = repeatMode == Player.REPEAT_MODE_ONE;
        ijk.setLooping(repeatOne);
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleSeek(int mediaItemIndex, long positionMs, int seekCommand) {
        if (positionMs == C.TIME_UNSET) positionMs = 0;
        bufferingPercent = 0;
        bufferingPositionMs = Math.max(0, positionMs);
        setPendingSeek(positionMs > 0 ? positionMs : C.TIME_UNSET);
        if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
            ijk.seekTo(positionMs);
        }
        requestPreload(positionMs);
        invalidateState();
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleSetPlaybackParameters(PlaybackParameters playbackParameters) {
        this.playbackParameters = playbackParameters;
        ijk.setSpeed(playbackParameters.speed);
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleSetVolume(float volume, int volumeOperationType) {
        this.volume = volume;
        ijk.setVolume(volume, volume);
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleSetVideoOutput(Object videoOutput) {
        this.videoOutput = videoOutput;
        setVideoOutput(videoOutput);
        return Futures.immediateVoidFuture();
    }

    @Override
    protected ListenableFuture<?> handleClearVideoOutput(@Nullable Object videoOutput) {
        if (videoOutput == null || videoOutput == this.videoOutput) {
            this.videoOutput = null;
            clearVideoOutput();
        }
        return Futures.immediateVoidFuture();
    }

    @Override
    public void onPrepared(IMediaPlayer mp) {
        if (prepareTimedOutGeneration == openGeneration) return;
        cancelPrepareWatchdog();
        diagnosticEvent("prepared; not physical output", 0, 0, false);
        prepared = true;
        advanceOpenStage(IjkPlayerEngine.OpenStage.PREPARED);
        playbackState = Player.STATE_READY;
        loading = false;
        playerError = null;
        refreshTracks();
        if (pendingSeekPositionMs != C.TIME_UNSET) {
            ijk.seekTo(pendingSeekPositionMs);
        }
        requestPreload(Math.max(0, position()));
        if (playWhenReady) ijk.start();
        invalidateState();
        startStateRefresh();
        maybeArmFirstFrameWatchdog();
    }

    @Override
    public void onCompletion(IMediaPlayer mp) {
        if (prepareTimedOutGeneration == openGeneration) return;
        // Short live window played to its tail: the demuxer reports
        // completion instead of following the sliding window. Silently
        // reopen back from the edge instead of surfacing ENDED, which
        // the live screen would turn into a line/channel switch.
        if (tryLiveTailReopen("completion")) return;
        cancelPrepareWatchdog();
        cancelFirstFrameWatchdog();
        diagnostics.end("completion");
        setPendingSeek(C.TIME_UNSET);
        playbackState = Player.STATE_ENDED;
        loading = false;
        stopStateRefresh();
        invalidateState();
    }

    @Override
    public boolean onError(IMediaPlayer mp, int what, int extra) {
        cancelPrepareWatchdog();
        cancelFirstFrameWatchdog();
        diagnosticEvent(openStage.label(), what, extra, true);
        lastErrorSnapshot = new IjkPlayerEngine.ErrorSnapshot(
                what,
                extra,
                prepared,
                openStage,
                lastHttpStatus,
                lastNativeOffset,
                longUrlProxied);
        setPendingSeek(C.TIME_UNSET);
        playbackState = Player.STATE_IDLE;
        loading = false;
        stopStateRefresh();
        playerError = new PlaybackException(
                "IJK playback failed stage=" + openStage.label(),
                null,
                IjkErrorMappingPolicy.resolve(
                        what, extra, prepared, openStage, lastHttpStatus));
        SpiderDebug.log("ijk",
                "error what=%d extra=%d mapped=%d decode=%d prepared=%s stage=%s http=%d offset=%d longProxy=%s action=notify",
                what,
                extra,
                playerError.errorCode,
                decode,
                prepared,
                openStage.label(),
                lastHttpStatus,
                lastNativeOffset,
                longUrlProxied);
        prepared = false;
        invalidateState();
        return true;
    }

    @Override
    public void onInfo(IMediaPlayer mp, int what, int extra) {
        diagnosticEvent(what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START ? "video-rendering-start"
                : what == IMediaPlayer.MEDIA_INFO_AUDIO_RENDERING_START ? "audio-rendering-start" : "info", what, extra, false);
        if (what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) diagnostics.evidence(diagnostics.context(), true, 3);
        if (what == IMediaPlayer.MEDIA_INFO_AUDIO_RENDERING_START) diagnostics.evidence(diagnostics.context(), false, 3);
        if (what == IMediaPlayer.MEDIA_INFO_OPEN_INPUT) {
            advanceOpenStage(IjkPlayerEngine.OpenStage.INPUT_OPENED);
        } else if (what == IMediaPlayer.MEDIA_INFO_FIND_STREAM_INFO) {
            advanceOpenStage(IjkPlayerEngine.OpenStage.STREAM_INFO);
        } else if (what == IMediaPlayer.MEDIA_INFO_COMPONENT_OPEN) {
            advanceOpenStage(IjkPlayerEngine.OpenStage.COMPONENT_OPENED);
        }
        if (what == IMediaPlayer.MEDIA_INFO_BUFFERING_START) {
            loading = true;
            playbackState = Player.STATE_BUFFERING;
            startStateRefresh();
        } else if (what == IMediaPlayer.MEDIA_INFO_BUFFERING_END
                || what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
            loading = false;
            playbackState = Player.STATE_READY;
            startStateRefresh();
        }
        if (what == IMediaPlayer.MEDIA_INFO_AUDIO_RENDERING_START) {
            boolean firstAudio = !audioRenderingSeen;
            audioRenderingSeen = true;
            if (firstAudio && watchdogArmed && !renderedFirstFrameSeen) {
                // Audio proves data is flowing; restart the wait
                // at the shorter audio-only budget instead of
                // letting the original 4s run out.
                cancelFirstFrameWatchdog();
            }
            maybeArmFirstFrameWatchdog();
        }
        if (what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
            cancelFirstFrameWatchdog();
            // Output fps may still read 0 while it ramps up; do not let
            // the stall watchdog count samples against a fresh start.
            stallGraceUntilMs = Math.max(stallGraceUntilMs,
                    SystemClock.elapsedRealtime()
                            + IjkVideoStallPolicy.FIRST_FRAME_GRACE_MS);
            stallSuspectSamples = 0;
            if (!renderedFirstFrameSeen) {
                renderedFirstFrameSeen = true;
                newlyRenderedFirstFrame = true;
                advanceOpenStage(IjkPlayerEngine.OpenStage.FIRST_FRAME);
                logSelectedCodec("first-frame");
            }
        }
        if (SpiderDebug.isEnabled()
                && (what == IMediaPlayer.MEDIA_INFO_OPEN_INPUT
                || what == IMediaPlayer.MEDIA_INFO_FIND_STREAM_INFO
                || what == IMediaPlayer.MEDIA_INFO_COMPONENT_OPEN)) {
            SpiderDebug.log("ijk",
                    "open stage=%s info=%d extra=%d http=%d longProxy=%s",
                    openStage.label(), what, extra, lastHttpStatus,
                    longUrlProxied);
        }
        invalidateState();
    }

    private boolean onNativeInvoke(int event, Bundle bundle) {
        int httpStatus = bundleNumber(bundle,
                IjkMediaPlayer.OnNativeInvokeListener.ARG_HTTP_CODE, 0);
        int nativeError = bundleNumber(bundle,
                IjkMediaPlayer.OnNativeInvokeListener.ARG_ERROR, 0);
        int retry = bundleNumber(bundle,
                IjkMediaPlayer.OnNativeInvokeListener.ARG_RETRY_COUNTER, 0);
        long offset = bundleLong(bundle,
                IjkMediaPlayer.OnNativeInvokeListener.ARG_OFFSET, -1);
        if (event == IjkMediaPlayer.OnNativeInvokeListener.EVENT_WILL_HTTP_OPEN) {
            advanceOpenStage(IjkPlayerEngine.OpenStage.HTTP_OPENING);
        } else if (event
                == IjkMediaPlayer.OnNativeInvokeListener.EVENT_DID_HTTP_OPEN) {
            if (httpStatus > 0) lastHttpStatus = httpStatus;
            advanceOpenStage(IjkPlayerEngine.OpenStage.HTTP_OPENED);
        } else if (event
                == IjkMediaPlayer.OnNativeInvokeListener.EVENT_DID_HTTP_SEEK) {
            if (httpStatus > 0) lastHttpStatus = httpStatus;
            if (offset >= 0) lastNativeOffset = offset;
        } else if (event
                == IjkMediaPlayer.OnNativeInvokeListener.EVENT_WILL_HTTP_SEEK
                && offset >= 0) {
            lastNativeOffset = offset;
        }
        if (SpiderDebug.isEnabled()) {
            diagnostics.emit("input.open", "ijk-native-invoke", e -> e.observed("value", event)
                    .observed("stage", openStage.label()).observed("httpCode", httpStatus > 0 ? httpStatus : null)
                    .observed("errorCode", nativeError).observed("rangeStart", offset < 0 ? null : offset));
            SpiderDebug.log("ijk",
                    "native event=%d stage=%s http=%d error=%d offset=%d retry=%d",
                    event,
                    openStage.label(),
                    httpStatus,
                    nativeError,
                    offset,
                    retry);
        }
        return false;
    }

    @Override
    public void onBufferingUpdate(IMediaPlayer mp, int percent) {
        bufferingPercent = percent;
        invalidateState();
    }

    @Override
    public void onBufferingUpdate(IMediaPlayer mp, long positionMs) {
        bufferingPositionMs = Math.max(0, positionMs);
        invalidateState();
    }

    @Override
    public void onVideoSizeChanged(IMediaPlayer mp, int width, int height, int sarNum, int sarDen) {
        diagnostics.emit("video.output.format", "ijk-video-size", e -> e.observed("width", width).observed("height", height));
        int oldWidth = videoSize.width;
        int oldHeight = videoSize.height;
        if (IjkVideoStallPolicy.isAbsurdSize(width, height)) {
            SpiderDebug.log("ijk-video-size",
                    "action=absurd-ignored size=%dx%d decode=%d",
                    width, height, decode);
            return;
        }
        videoSize = new VideoSize(width, height);
        if (width > 0 && height > 0) {
            watchdogVideoSizeSeen = true;
            rememberVideoSize(width, height);
        }
        // Oversize hard decode: a stream that already rendered
        // at this size has proved itself; leave it. With audio
        // already rendering and still no frame, the decoder is
        // wedged (logged shape): downgrade now instead of
        // waiting inside it. Without audio yet, the watchdog
        // proof window is shortened (see maybeArm) rather than
        // downgrading every healthy 4K channel sight unseen.
        if (!renderedFirstFrameSeen && prepared && playWhenReady
                && audioRenderingSeen
                && decode != PlayerEngine.SOFT
                && IjkVideoStallPolicy.isOversize(width, height)
                && !watchdogEngineFallbackTried) {
            rememberOversizeHardFailure();
            SpiderDebug.log("ijk-video-size",
                    "action=oversize-downgrade size=%dx%d audioSeen=%s softViable=%s",
                    width, height, audioRenderingSeen, softDecodeViable());
            cancelFirstFrameWatchdog();
            if ((softDecodeViable() || firstFrameFallbackListener == null)
                    && !watchdogSoftRebuildTried) {
                watchdogSoftRebuildTried = true;
                rebuildSoftDecode();
            } else {
                engineFallback();
            }
            return;
        }
        // A mid-stream resolution change (ad insertion, variant switch)
        // is the prime suspect when output stops after playing a while:
        // log old -> new with the selected codec, and give
        // mediacodec-handle-resolution-change time to settle before the
        // stall watchdog may count samples. Deliberately no Surface
        // rebind here: rebinding a healthy stream flashes black.
        if (!renderedFirstFrameSeen && watchdogArmed
                && decode != PlayerEngine.SOFT
                && IjkVideoStallPolicy.isOversize(width, height)
                && !IjkVideoStallPolicy.isOversize(oldWidth, oldHeight)) {
            cancelFirstFrameWatchdog();
        }
        if (renderedFirstFrameSeen && width > 0 && height > 0
                && (width != oldWidth || height != oldHeight)) {
            SpiderDebug.log("ijk-video-size",
                    "action=changed old=%dx%d new=%dx%d sar=%d/%d decode=%d",
                    oldWidth, oldHeight, width, height, sarNum, sarDen,
                    decode);
            stallGraceUntilMs = Math.max(stallGraceUntilMs,
                    SystemClock.elapsedRealtime()
                            + IjkVideoStallPolicy.SIZE_CHANGE_GRACE_MS);
            stallSuspectSamples = 0;
            logSelectedCodec("video-size-changed");
        }
        // Same size again (logged three refreshes in <1s at the
        // crash tail): rebuilding track groups each time is
        // allocation churn on the main thread for no new fact.
        if (width != oldWidth || height != oldHeight
                || currentTracks.isEmpty()) {
            refreshTracks();
        }
        invalidateState();
        maybeArmFirstFrameWatchdog();
    }

    @Override
    public void onTimedText(IMediaPlayer mp, IjkTimedText text) {
    }

    private void openCurrent() {
        if (released || mediaItem == null
                || mediaItem.localConfiguration == null) return;
        openStartedAtMs = SystemClock.elapsedRealtime();
        diagnostics.begin(diagnosticTrace, "foreground");
        lastDiagnosticMs = 0;
        try {
            playbackState = Player.STATE_BUFFERING;
            loading = true;
            playerError = null;
            prepared = false;
            newlyRenderedFirstFrame = false;
            renderedFirstFrameSeen = false;
            audioRenderingSeen = false;
            watchdogVideoSizeSeen = false;
            cancelFirstFrameWatchdog();
            lastErrorSnapshot = IjkPlayerEngine.ErrorSnapshot.none();
            resetOpenDiagnostics();
            cancelPrepareWatchdog();
            int generation = ++openGeneration;
            ijk.reset();
            hlsProxy.clear();
            invalidateResourceObservation();
            ijk.setWakeMode(App.get(), PowerManager.PARTIAL_WAKE_LOCK);
            Uri sourceUri = mediaItem.localConfiguration.uri;
            Map<String, String> headers = ExoUtil.extractHeaders(mediaItem);
            String playableUrl = sourceUri.toString();
            resourceClassification = PlaybackResourceClassifier.classifyRequest(playableUrl, mediaItem.localConfiguration.mimeType, mediaItem.localConfiguration.mimeType);
            resourceObservationActive = true;
            boolean dash = isLikelyDash(mediaItem, playableUrl);
            currentDash = dash;
            // URL/mime shape only, decided before prepare like the
            // other live-candidate options; gates the stall watchdog
            // and the scene policy's short-window fallback. The mime
            // leg matters: an HLS stream behind a progressive-looking
            // URL is proxied via shouldProxyHls, so it must also be a
            // live candidate, or the two verdicts disagree on the
            // same stream.
            boolean proxyHls = !dash && shouldProxyHls(mediaItem, playableUrl);
            liveCandidate = dash
                    || proxyHls
                    || IjkHlsRoutePolicy.isLiveCandidate(sourceUri.toString());
            stallSuspectSamples = 0;
            if (dash) {
                playableUrl = hlsProxy.proxyDash(
                        playableUrl, headers,
                        PlaybackDiskBufferStore.mediaKey(mediaItem));
                SpiderDebug.log("ijk", "proxy action=enabled mode=dash");
            } else if (proxyHls) {
                playableUrl = hlsProxy.proxy(
                        playableUrl, headers,
                        PlaybackDiskBufferStore.mediaKey(mediaItem));
                SpiderDebug.log("ijk", "proxy action=enabled mode=hls");
            } else {
                IjkLongUrlPolicy.Decision longUrl =
                        IjkLongUrlPolicy.evaluate(playableUrl);
                if (longUrl.proxyRequired()) {
                    playableUrl = hlsProxy.proxyFile(
                            playableUrl,
                            headers,
                            PlaybackDiskBufferStore.mediaKey(mediaItem));
                    longUrlProxied = true;
                    SpiderDebug.log("ijk",
                            "proxy action=enabled mode=file-long-url nativeBytes=%d",
                            longUrl.nativeBytes());
                }
            }
            SpiderDebug.log("ijk",
                    "open dash=%s decode=%d mime=%s headers=%d",
                    dash,
                    decode,
                    mediaItem.localConfiguration.mimeType,
                    headers.size());
            currentPlayableUrl = playableUrl;
            // Known oversize episode whose hard decode already
            // failed (audio-only or worse): do not re-enter hard
            // decode on switch-back. Soft decode is the downgrade;
            // if it also produces no frame the first-frame ladder
            // falls back to another engine.
            if (decode != PlayerEngine.SOFT
                    && watchdogEpisodeKey != null
                    && oversizeHardFailed(watchdogEpisodeKey)) {
                decode = PlayerEngine.SOFT;
                watchdogSoftRebuildTried = true;
                SpiderDebug.log("ijk-first-frame",
                        "action=oversize-soft-downgrade size=%dx%d",
                        knownVideoWidth, knownVideoHeight);
            }
            ijk.setExpectedVideoSize(knownVideoWidth, knownVideoHeight);
            configureOptions(sourceUri, dash);
            // ijk.reset() may drop the native surface; force the rebind
            // that surfaceChanged dedupe would otherwise skip.
            boundSurface = null;
            bindVideoOutput();
            // When proxied, the proxy already holds a sanitized copy of
            // the headers for upstream fetches; sending the original
            // UA/Referer/Cookie to the localhost proxy as well only risks
            // them being merged/forwarded twice.
            boolean proxied = !playableUrl.equals(sourceUri.toString());
            ijk.setDataSource(App.get(), Uri.parse(playableUrl),
                    proxied ? Map.of() : withDefaultUa(playableUrl, headers));
            advanceOpenStage(IjkPlayerEngine.OpenStage.SOURCE_SET);
            ijk.setAudioStreamType(AudioManager.STREAM_MUSIC);
            ijk.setScreenOnWhilePlaying(true);
            ijk.setLooping(repeatOne);
            ijk.setSpeed(playbackParameters.speed);
            ijk.prepareAsync();
            // Every item gets a prepare watchdog: the logged 4K
            // channels were not live candidates by URL shape, so
            // a hung prepare there hung forever.
            armPrepareWatchdog(generation);
            invalidateState();
            startStateRefresh();
        } catch (Throwable e) {
            diagnostics.error(diagnostics.context(), "ijk", "open:" + openStage.label(), e);
            playerError = new PlaybackException(
                    "IJK open failed",
                    e,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED);
            SpiderDebug.log("ijk",
                    "open failed errorType=%s stage=%s http=%d longProxy=%s action=notify",
                    e.getClass().getSimpleName(),
                    openStage.label(),
                    lastHttpStatus,
                    longUrlProxied);
            lastErrorSnapshot = new IjkPlayerEngine.ErrorSnapshot(
                    IMediaPlayer.MEDIA_ERROR_IO,
                    0,
                    prepared,
                    openStage,
                    lastHttpStatus,
                    lastNativeOffset,
                    longUrlProxied);
            playbackState = Player.STATE_IDLE;
            loading = false;
            prepared = false;
            stopStateRefresh();
            invalidateState();
        }
    }

    /**
     * Direct (non-proxied) HTTP playback must carry a User-Agent: some
     * live CDNs reject or throttle the native demuxer's default
     * Lavf UA, and not every entry path runs PlaySpec.checkUa() before
     * the media item is built. An explicit source UA always wins.
     */
    private static Map<String, String> withDefaultUa(String url, Map<String, String> headers) {
        String lower = url == null ? "" : url.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return headers;
        if (headers != null) {
            for (String key : headers.keySet()) {
                if (key != null && key.equalsIgnoreCase("User-Agent")
                        && !TextUtils.isEmpty(headers.get(key))) return headers;
            }
        }
        Map<String, String> copy = headers == null ? new HashMap<>() : new HashMap<>(headers);
        copy.put("User-Agent", PlayerHelper.getUa());
        return copy;
    }

    private String episodeKey(MediaItem item) {
        if (item == null) return null;
        String uri = item.localConfiguration == null
                ? "" : String.valueOf(item.localConfiguration.uri);
        return item.mediaId + "|" + uri;
    }

    private void resetWatchdogForEpisode(String episodeKey) {
        cancelFirstFrameWatchdog();
        watchdogEpisodeKey = episodeKey;
        watchdogSurfaceRebindTried = false;
        watchdogSoftRebuildTried = false;
        watchdogEngineFallbackTried = false;
        audioRenderingSeen = false;
        watchdogVideoSizeSeen = false;
        stallSuspectSamples = 0;
        stallGraceUntilMs = 0;
        stallRebindTried = false;
        stallReopenTried = false;
        stallSoftRebuildTried = false;
        stallHealthySamples = 0;
        networkFrozenSamples = 0;
        networkFrozenPositionMs = -1;
        tailBufferingSinceMs = 0;
        lastLiveReopenAtMs = 0;
        consecutiveLiveReopens = 0;
        pendingLiveBackoff = false;
        tailBufferingPositionMs = -1;
        int[] known = episodeKey == null ? null
                : rememberedVideoSize(episodeKey);
        knownVideoWidth = known == null ? 0 : known[0];
        knownVideoHeight = known == null ? 0 : known[1];
        // New episode: the live latch belongs to the previous item.
        // Keep it as a provisional hint for the channel switch,
        // then clear the latch itself.
        // Same-episode retries/reopens keep it (they do not come
        // through here), which is the point of latching.
        if (everLiveThisItem) previousItemWasLive = true;
        everLiveThisItem = false;
        lastKnownPositionMs = 0;
        // Undo a soft-decode rebuild forced for the previous episode so
        // each episode starts from the decode the user/engine selected.
        decode = watchdogOriginalDecode;
    }

    private boolean hasVideoTrack() {
        return selectedVideoFormat != null
                || watchdogVideoSizeSeen
                || currentTracks.containsType(C.TRACK_TYPE_VIDEO);
    }

    private boolean hasValidVideoOutput() {
        if (surfaceHolder != null) {
            Surface holderSurface = surfaceHolder.getSurface();
            return holderSurface != null && holderSurface.isValid();
        }
        return surface != null && surface.isValid();
    }

    private void maybeArmFirstFrameWatchdog() {
        if (watchdogArmed || renderedFirstFrameSeen || !prepared
                || !playWhenReady || mediaItem == null
                || watchdogEngineFallbackTried) return;
        if (!hasVideoTrack() || !hasValidVideoOutput()) return;
        watchdogArmed = true;
        watchdogBufferingDefers = 0;
        watchdogArmedGeneration = ++watchdogGeneration;
        long timeoutMs = IjkVideoStallPolicy.firstFrameTimeoutMs(
                audioRenderingSeen,
                decode == PlayerEngine.SOFT && watchdogSoftRebuildTried,
                decode != PlayerEngine.SOFT
                        && IjkVideoStallPolicy.isOversize(
                                videoSize.width, videoSize.height));
        App.post(firstFrameWatchdogRunnable, timeoutMs);
        SpiderDebug.log("ijk-first-frame",
                "action=arm timeoutMs=%d audioSeen=%s decode=%d size=%dx%d",
                timeoutMs, audioRenderingSeen, decode,
                videoSize.width, videoSize.height);
    }

    private void cancelFirstFrameWatchdog() {
        watchdogArmed = false;
        watchdogGeneration++;
        App.removeCallbacks(firstFrameWatchdogRunnable);
    }

    private void armPrepareWatchdog(int generation) {
        cancelPrepareWatchdog();
        prepareWatchdogRunnable =
                () -> onPrepareWatchdogTimeout(generation);
        App.post(prepareWatchdogRunnable,
                liveCandidate || previousItemWasLive
                        ? PREPARE_WATCHDOG_LIVE_MS : PREPARE_WATCHDOG_MS);
    }

    private void cancelPrepareWatchdog() {
        if (prepareWatchdogRunnable != null) {
            App.removeCallbacks(prepareWatchdogRunnable);
            prepareWatchdogRunnable = null;
        }
    }

    private void onPrepareWatchdogTimeout(int generation) {
        prepareWatchdogRunnable = null;
        if (generation != openGeneration || prepared || mediaItem == null
                || playerError != null) return;
        prepareTimedOutGeneration = generation;
        SpiderDebug.log("ijk-first-frame",
                "action=prepare-timeout stage=%s decode=%d liveCandidate=%s",
                openStage.label(), decode, liveCandidate);
        onError(ijk, IMediaPlayer.MEDIA_ERROR_TIMED_OUT, 0);
    }

    private void onFirstFrameWatchdogTimeout() {
        if (watchdogArmedGeneration != watchdogGeneration) return;
        watchdogArmed = false;
        if (renderedFirstFrameSeen || !prepared || mediaItem == null
                || playerError != null) return;
        // Paused or output gone (background/PiP): not a decoder fault and
        // no stage is consumed; resume / surface return re-arms.
        if (!playWhenReady || !hasVideoTrack() || !hasValidVideoOutput()) return;
        // Buffering deferral only while nothing renders: once
        // audio is playing the buffering flag is stale evidence
        // and deferring just extends audio-only.
        if (!audioRenderingSeen
                && (loading || playbackState == Player.STATE_BUFFERING)
                && watchdogBufferingDefers < FIRST_FRAME_MAX_BUFFERING_DEFERS) {
            watchdogBufferingDefers++;
            watchdogArmed = true;
            App.post(firstFrameWatchdogRunnable,
                    FIRST_FRAME_BUFFERING_DEFER_MS);
            SpiderDebug.log("ijk-first-frame",
                    "action=defer-buffering count=%d audioSeen=%s",
                    watchdogBufferingDefers, audioRenderingSeen);
            return;
        }
        boolean oversize = IjkVideoStallPolicy.isOversize(
                videoSize.width, videoSize.height);
        if (oversize && decode != PlayerEngine.SOFT) {
            rememberOversizeHardFailure();
        }
        IjkVideoStallPolicy.FirstFrameAction action =
                IjkVideoStallPolicy.nextFirstFrameAction(
                        audioRenderingSeen, watchdogVideoSizeSeen, oversize,
                        decode != PlayerEngine.SOFT, softDecodeViable(),
                        watchdogSurfaceRebindTried,
                        watchdogSoftRebuildTried);
        switch (action) {
            case REBIND_SURFACE -> {
                watchdogSurfaceRebindTried = true;
                SpiderDebug.log("ijk-first-frame",
                        "action=rebind-surface audioSeen=%s decode=%d",
                        audioRenderingSeen, decode);
                rebindVideoOutput();
                maybeArmFirstFrameWatchdog();
            }
            case SOFT_REBUILD -> {
                watchdogSoftRebuildTried = true;
                SpiderDebug.log("ijk-first-frame",
                        "action=soft-rebuild audioSeen=%s decode=%d position=%d oversize=%s",
                        audioRenderingSeen, decode,
                        Math.max(0, position()), oversize);
                rebuildSoftDecode();
            }
            case ENGINE_FALLBACK -> engineFallback();
        }
    }

    private void engineFallback() {
        if (watchdogEngineFallbackTried) return;
        if (firstFrameFallbackListener == null
                && !watchdogSoftRebuildTried
                && decode != PlayerEngine.SOFT) {
            // No engine to fall back to: a soft attempt, however
            // unlikely, beats terminal audio-only.
            watchdogSoftRebuildTried = true;
            rebuildSoftDecode();
            return;
        }
        watchdogEngineFallbackTried = true;
        cancelFirstFrameWatchdog();
        SpiderDebug.log("ijk-first-frame",
                "action=engine-fallback audioSeen=%s originalDecode=%d listener=%s size=%dx%d",
                audioRenderingSeen, watchdogOriginalDecode,
                firstFrameFallbackListener != null,
                videoSize.width, videoSize.height);
        if (firstFrameFallbackListener != null) {
            firstFrameFallbackListener
                    .onFirstFrameFallback(watchdogOriginalDecode);
        }
    }

    /** Soft decode is a real option only off leanback/32-bit. */
    private boolean softDecodeViable() {
        return !Util.isLeanback() && Process.is64Bit();
    }

    private void rememberOversizeHardFailure() {
        if (watchdogEpisodeKey == null) return;
        synchronized (EPISODE_OVERSIZE_HARD_FAILED) {
            EPISODE_OVERSIZE_HARD_FAILED.add(watchdogEpisodeKey);
            while (EPISODE_OVERSIZE_HARD_FAILED.size()
                    > EPISODE_MEMORY_MAX) {
                java.util.Iterator<String> it =
                        EPISODE_OVERSIZE_HARD_FAILED.iterator();
                it.next();
                it.remove();
            }
        }
    }

    private static boolean oversizeHardFailed(String episodeKey) {
        synchronized (EPISODE_OVERSIZE_HARD_FAILED) {
            return EPISODE_OVERSIZE_HARD_FAILED.contains(episodeKey);
        }
    }

    private static int[] rememberedVideoSize(String episodeKey) {
        synchronized (EPISODE_VIDEO_SIZE) {
            int[] size = EPISODE_VIDEO_SIZE.get(episodeKey);
            return size == null ? null : size.clone();
        }
    }

    private void rememberVideoSize(int width, int height) {
        knownVideoWidth = width;
        knownVideoHeight = height;
        if (watchdogEpisodeKey == null) return;
        synchronized (EPISODE_VIDEO_SIZE) {
            EPISODE_VIDEO_SIZE.put(watchdogEpisodeKey,
                    new int[]{width, height});
            while (EPISODE_VIDEO_SIZE.size() > EPISODE_MEMORY_MAX) {
                java.util.Iterator<String> it =
                        EPISODE_VIDEO_SIZE.keySet().iterator();
                it.next();
                it.remove();
            }
        }
    }

    private void rebindVideoOutput() {
        try {
            ijk.setDisplay(null);
        } catch (Throwable ignored) {
        }
        try {
            ijk.setSurface(null);
        } catch (Throwable ignored) {
        }
        boundSurface = null;
        bindVideoOutput();
    }

    private void rebuildSoftDecode() {
        reopenCurrent(true);
    }

    private void reopenCurrent(boolean softDecode) {
        long resumeMs = Math.max(0, position());
        if (pendingSeekPositionMs != C.TIME_UNSET) {
            resumeMs = Math.max(resumeMs, pendingSeekPositionMs);
        }
        // Live: rejoin behind the live edge instead of seeking a stale
        // offset or sticking to the edge, where a short window plays to
        // its tail again within seconds. configureOptions applies the
        // live_start_index backoff for this open only.
        if (isShortLiveWindow()) {
            resumeMs = 0;
            pendingLiveBackoff = true;
        }
        if (softDecode) decode = PlayerEngine.SOFT;
        setPendingSeek(resumeMs > 0 ? resumeMs : C.TIME_UNSET);
        // openCurrent resets prepared/first-frame/audio evidence and
        // rebinds the output; onPrepared seeks, restarts and re-arms the
        // watchdog for the final engine-fallback stage. The spent stage
        // budget is intentionally preserved.
        openCurrent();
    }

    private void stopInternal(boolean resetState) {
        cancelPrepareWatchdog();
        cancelFirstFrameWatchdog();
        stallSuspectSamples = 0;
        stallHealthySamples = 0;
        networkFrozenSamples = 0;
        networkFrozenPositionMs = -1;
        tailBufferingSinceMs = 0;
        pendingLiveBackoff = false;
        try {
            if (playbackState != Player.STATE_IDLE) ijk.stop();
        } catch (Throwable ignored) {
        }
        try {
            ijk.reset();
        } catch (Throwable ignored) {
        }
        try {
            hlsProxy.clear();
        } catch (Throwable ignored) {
        }
        boundSurface = null;
        audioRenderingSeen = false;
        watchdogVideoSizeSeen = false;
        tailBufferingPositionMs = -1;
        invalidateResourceObservation();
        currentDash = false;
        loading = false;
        bufferingPercent = 0;
        bufferingPositionMs = 0;
        currentTracks = Tracks.EMPTY;
        selectedVideoFormat = null;
        selectedAudioFormat = null;
        videoSize = VideoSize.UNKNOWN;
        prepared = false;
        newlyRenderedFirstFrame = false;
        renderedFirstFrameSeen = false;
        lastErrorSnapshot = IjkPlayerEngine.ErrorSnapshot.none();
        resetOpenDiagnostics();
        if (resetState) playbackState = Player.STATE_IDLE;
        stopStateRefresh();
    }

    private void startStateRefresh() {
        App.post(stateRefreshRunnable, STATE_REFRESH_INTERVAL_MS);
    }

    private void invalidateResourceObservation() {
        resourceObservationActive = false;
        resourceClassification = null;
        currentPlayableUrl = null;
    }

    private void stopStateRefresh() {
        App.removeCallbacks(stateRefreshRunnable);
    }

    private void refreshPlaybackState() {
        if (mediaItem == null || playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED || playerError != null) return;
        lastKnownPositionMs = Math.max(0, position());
        requestPreload(lastKnownPositionMs);
        invalidateState();
        diagnosticSnapshot();
        // A stall recovery that reopens already posted the next refresh
        // from openCurrent; posting again would double the tick loop.
        if (!checkTailBuffering() && !checkVideoOutputStall()) {
            startStateRefresh();
        }
    }

    private boolean isVideoStallEligible() {
        // Candidate shape, or live already latched from a manifest:
        // either verdict arms the watchdog, so a stream the URL/mime
        // shape missed is not left unguarded once it proved live.
        return effectiveLiveForWatchdog()
                && prepared
                && renderedFirstFrameSeen
                && playWhenReady
                && !loading
                && playbackState == Player.STATE_READY
                && playerError == null
                && pendingSeekPositionMs == C.TIME_UNSET
                && hasVideoTrack()
                && hasValidVideoOutput();
    }

    /**
     * One stall sample per state-refresh tick. Returns true only when a
     * recovery reopened the stream (openCurrent owns the refresh loop
     * from there). Buffering/loading is deliberately ineligible: a
     * network stall belongs to the shared live guard, and reopening on
     * top of it would fight its retry. The residual case is a wedge
     * that reports buffering forever with stuttering audio; that state
     * stays with the shared guard.
     */
    private boolean checkVideoOutputStall() {
        if (!isVideoStallEligible()
                || SystemClock.elapsedRealtime() < stallGraceUntilMs) {
            stallSuspectSamples = 0;
            return false;
        }
        float outputFps;
        float decodeFps;
        long videoCachedMs;
        long audioCachedMs;
        try {
            outputFps = ijk.getVideoOutputFramesPerSecond();
            decodeFps = ijk.getVideoDecodeFramesPerSecond();
            videoCachedMs = ijk.getVideoCachedDuration();
            audioCachedMs = ijk.getAudioCachedDuration();
        } catch (Throwable e) {
            stallSuspectSamples = 0;
            SpiderDebug.log("ijk-stall",
                    "action=sample-unavailable errorType=%s",
                    e.getClass().getSimpleName());
            return false;
        }
        IjkVideoStallPolicy.Verdict verdict = IjkVideoStallPolicy.classify(
                true, outputFps, videoCachedMs, audioCachedMs);
        if (verdict == IjkVideoStallPolicy.Verdict.HEALTHY) {
            stallSuspectSamples = 0;
            networkFrozenSamples = 0;
            networkFrozenPositionMs = -1;
            onHealthySample();
            return false;
        }
        if (verdict == IjkVideoStallPolicy.Verdict.NETWORK_SUSPECT) {
            if (stallSuspectSamples > 0) {
                SpiderDebug.log("ijk-stall",
                        "action=reset-network-suspect samples=%d outputFps=%.2f videoCachedMs=%d audioCachedMs=%d",
                        stallSuspectSamples, outputFps,
                        videoCachedMs, audioCachedMs);
            }
            stallSuspectSamples = 0;
            stallHealthySamples = 0;
            return checkNetworkFrozen();
        }
        if (verdict != IjkVideoStallPolicy.Verdict.STALL_SUSPECT) {
            stallSuspectSamples = 0;
            return false;
        }
        stallHealthySamples = 0;
        networkFrozenSamples = 0;
        networkFrozenPositionMs = -1;
        stallSuspectSamples++;
        SpiderDebug.log("ijk-stall",
                "action=suspect sample=%d/%d outputFps=%.2f decodeFps=%.2f videoCachedMs=%d audioCachedMs=%d positionMs=%d decode=%d size=%dx%d",
                stallSuspectSamples, IjkVideoStallPolicy.CONFIRM_SAMPLES,
                outputFps, decodeFps, videoCachedMs, audioCachedMs,
                Math.max(0, position()), decode,
                videoSize.width, videoSize.height);
        if (stallSuspectSamples < IjkVideoStallPolicy.CONFIRM_SAMPLES) {
            return false;
        }
        stallSuspectSamples = 0;
        return recoverFromVideoStall();
    }

    /**
     * Sustained healthy output resets the spent recovery ladder and the
     * consecutive-reopen budget: without this, one stall early in a
     * channel permanently exhausts recovery for that channel.
     */
    private void onHealthySample() {
        if (++stallHealthySamples
                < IjkVideoStallPolicy.HEALTHY_RESET_SAMPLES) return;
        stallHealthySamples = 0;
        if (stallRebindTried || stallReopenTried || stallSoftRebuildTried
                || consecutiveLiveReopens > 0) {
            SpiderDebug.log("ijk-stall",
                    "action=ladder-reset rebind=%s reopen=%s soft=%s consecutiveReopens=%d",
                    stallRebindTried, stallReopenTried,
                    stallSoftRebuildTried, consecutiveLiveReopens);
        }
        stallRebindTried = false;
        stallReopenTried = false;
        stallSoftRebuildTried = false;
        consecutiveLiveReopens = 0;
    }

    private boolean isShortLiveWindow() {
        long durationMs = duration();
        IjkStreamScenePolicy.Decision scene =
                streamSceneDecision(durationMs);
        return IjkVideoStallPolicy.isShortLiveWindow(
                isLive(),
                IjkStreamScenePolicy.isAuthoritativeVod(scene),
                liveCandidate, durationMs);
    }

    /**
     * Silent reopen for a live tail/completion, throttled and capped so
     * a stream that ends immediately every time still surfaces ENDED
     * instead of looping forever. Returns true when reopening.
     */
    private boolean tryLiveTailReopen(String reason) {
        if (!playWhenReady || !renderedFirstFrameSeen || repeatOne
                || playerError != null || mediaItem == null) return false;
        long durationMs = duration();
        long positionMs = Math.max(lastKnownPositionMs,
                Math.max(0, position()));
        if (!isShortLiveWindow() || positionMs < 3_000) return false;
        long now = SystemClock.elapsedRealtime();
        if (lastLiveReopenAtMs != 0
                && now - lastLiveReopenAtMs
                        < IjkVideoStallPolicy.REOPEN_MIN_INTERVAL_MS) {
            SpiderDebug.log("ijk-stall",
                    "action=tail-reopen-skipped reason=%s cause=throttled positionMs=%d durationMs=%d",
                    reason, positionMs, durationMs);
            return false;
        }
        if (consecutiveLiveReopens
                >= IjkVideoStallPolicy.MAX_CONSECUTIVE_REOPENS) {
            SpiderDebug.log("ijk-stall",
                    "action=tail-reopen-skipped reason=%s cause=exhausted consecutive=%d positionMs=%d durationMs=%d",
                    reason, consecutiveLiveReopens, positionMs, durationMs);
            return false;
        }
        lastLiveReopenAtMs = now;
        consecutiveLiveReopens++;
        tailBufferingSinceMs = 0;
        SpiderDebug.log("ijk-stall",
                "action=tail-reopen reason=%s consecutive=%d positionMs=%d durationMs=%d decode=%d",
                reason, consecutiveLiveReopens, positionMs, durationMs,
                decode);
        reopenCurrent(false);
        return true;
    }

    /**
     * Buffering pinned at the tail of a short live window: the playlist
     * stopped sliding (or the demuxer stopped following it) and the
     * shared live guard may never arm when the engine does not report
     * authoritative live. Reopen silently after a sustained episode.
     * Returns true only when a reopen happened.
     */
    private boolean checkTailBuffering() {
        long durationMs = duration();
        long positionMs = Math.max(0, position());
        boolean nearTail = IjkVideoStallPolicy.isNearTail(
                positionMs, durationMs);
        // Duration unknown (direct live transports report none):
        // sustained buffering with a frozen position is the same
        // tail/wedge shape, judged by position movement below.
        boolean eligible = effectiveLiveForWatchdog()
                && prepared
                && renderedFirstFrameSeen
                && playWhenReady
                && playerError == null
                && (loading || playbackState == Player.STATE_BUFFERING)
                && positionMs >= 3_000
                && (nearTail || durationMs == C.TIME_UNSET)
                && isShortLiveWindow();
        if (!eligible) {
            tailBufferingSinceMs = 0;
            tailBufferingPositionMs = -1;
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        if (tailBufferingSinceMs == 0
                || tailBufferingPositionMs < 0
                || positionMs - tailBufferingPositionMs > 2_000) {
            // Position still advancing: buffering is recovering,
            // restart the sustained-episode clock.
            tailBufferingSinceMs = now;
            tailBufferingPositionMs = positionMs;
            return false;
        }
        if (now - tailBufferingSinceMs
                < IjkVideoStallPolicy.TAIL_BUFFERING_MS) return false;
        return tryLiveTailReopen("tail-buffering");
    }

    /**
     * Output stopped with empty queues in READY. A merely starved
     * network still advances the position in bursts or drops to
     * BUFFERING (the shared guard's territory); a position frozen for
     * the whole confirm window is a wedged demuxer, so reopen.
     * Returns true only when a reopen happened.
     */
    private boolean checkNetworkFrozen() {
        long positionMs = Math.max(0, position());
        if (networkFrozenPositionMs < 0
                || Math.abs(positionMs - networkFrozenPositionMs) > 2_000) {
            networkFrozenPositionMs = positionMs;
            networkFrozenSamples = 1;
            return false;
        }
        if (++networkFrozenSamples
                < IjkVideoStallPolicy.NETWORK_FROZEN_CONFIRM_SAMPLES) {
            return false;
        }
        networkFrozenSamples = 0;
        networkFrozenPositionMs = -1;
        long now = SystemClock.elapsedRealtime();
        if (lastLiveReopenAtMs != 0
                && now - lastLiveReopenAtMs
                        < IjkVideoStallPolicy.REOPEN_MIN_INTERVAL_MS) {
            SpiderDebug.log("ijk-stall",
                    "action=network-frozen-skipped cause=throttled positionMs=%d",
                    positionMs);
            return false;
        }
        lastLiveReopenAtMs = now;
        SpiderDebug.log("ijk-stall",
                "action=network-frozen-reopen positionMs=%d durationMs=%d decode=%d",
                positionMs, duration(), decode);
        reopenCurrent(false);
        return true;
    }

    private boolean recoverFromVideoStall() {
        logSelectedCodec("stall-confirmed");
        IjkVideoStallPolicy.Action action = IjkVideoStallPolicy.nextAction(
                stallRebindTried, stallReopenTried, stallSoftRebuildTried,
                decode != PlayerEngine.SOFT);
        switch (action) {
            case REBIND_SURFACE -> {
                stallRebindTried = true;
                stallGraceUntilMs = SystemClock.elapsedRealtime()
                        + IjkVideoStallPolicy.REBIND_GRACE_MS;
                SpiderDebug.log("ijk-stall",
                        "action=rebind-surface decode=%d", decode);
                rebindVideoOutput();
                return false;
            }
            case REOPEN_SAME_DECODE -> {
                stallReopenTried = true;
                SpiderDebug.log("ijk-stall",
                        "action=reopen-same-decode decode=%d positionMs=%d",
                        decode, Math.max(0, position()));
                reopenCurrent(false);
                return true;
            }
            case REOPEN_SOFT_DECODE -> {
                stallSoftRebuildTried = true;
                SpiderDebug.log("ijk-stall",
                        "action=reopen-soft-decode decode=%d positionMs=%d",
                        decode, Math.max(0, position()));
                reopenCurrent(true);
                return true;
            }
            default -> {
                stallGraceUntilMs = SystemClock.elapsedRealtime()
                        + IjkVideoStallPolicy.EXHAUSTED_GRACE_MS;
                SpiderDebug.log("ijk-stall",
                        "action=exhausted decode=%d rebind=%s reopen=%s soft=%s",
                        decode, stallRebindTried, stallReopenTried,
                        stallSoftRebuildTried);
                return false;
            }
        }
    }

    /**
     * The selected codec/decoder actually in use, as opposed to the
     * decode mode requested at prepare. Without this line a stall log
     * cannot separate a wedged hardware codec (decoder=2 mediacodec)
     * from soft decode overloading the TV CPU (decoder=1 avcodec, e.g.
     * a codec outside the narrowed mediacodec-avc/hevc/mpeg2/mpeg4 set
     * on leanback) or from a Surface problem.
     */
    private void logSelectedCodec(String reason) {
        try {
            int decoder = ijk.getVideoDecoder();
            String decoderKind = switch (decoder) {
                case IjkMediaPlayer.FFP_PROPV_DECODER_MEDIACODEC ->
                        "mediacodec";
                case IjkMediaPlayer.FFP_PROPV_DECODER_AVCODEC -> "avcodec";
                default -> "unknown";
            };
            SpiderDebug.log("ijk-codec",
                    "action=%s selectedVideoCodec=%s selectedAudioCodec=%s decoder=%d decoderKind=%s requestedDecode=%d size=%dx%d outputFps=%.2f decodeFps=%.2f dropRate=%.3f positionMs=%d videoCachedMs=%d audioCachedMs=%d videoPackets=%d audioPackets=%d state=%d loading=%s liveCandidate=%s",
                    reason,
                    ijk.getVideoCodecInfo(),
                    ijk.getAudioCodecInfo(),
                    decoder, decoderKind, decode,
                    videoSize.width, videoSize.height,
                    ijk.getVideoOutputFramesPerSecond(),
                    ijk.getVideoDecodeFramesPerSecond(),
                    ijk.getDropFrameRate(),
                    Math.max(0, position()),
                    ijk.getVideoCachedDuration(),
                    ijk.getAudioCachedDuration(),
                    ijk.getVideoCachedPackets(),
                    ijk.getAudioCachedPackets(),
                    playbackState, loading, liveCandidate);
        } catch (Throwable e) {
            SpiderDebug.log("ijk-codec",
                    "action=%s unavailable errorType=%s",
                    reason, e.getClass().getSimpleName());
        }
    }

    private void diagnosticSnapshot() {
        if (!com.fongmi.android.tv.player.PlaybackDiagnosticCollector.enabled()) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastDiagnosticMs < 5000) return;
        lastDiagnosticMs = now;
        diagnostics.baseline();
        diagnostics.emit("ijk.runtime", "ijk-public-properties", e -> {
            e.observed("state", playbackState).observed("positionMs", position()).observed("durationMs", duration() == C.TIME_UNSET ? null : duration())
                    .observed("playWhenReady", playWhenReady).observed("volume", volume).observed("speed", playbackParameters.speed)
                    .observed("videoSelected", prepared ? selectedVideoFormat != null : null)
                    .observed("audioSelected", prepared ? selectedAudioFormat != null : null)
                    .unknown("audioOutput", com.github.catvod.crawler.diagnostics.DiagnosticEvent.Status.NOT_OBSERVABLE)
                    .observed("nativeHook", "native-hook-required: IJK AudioTrack/OpenSL write/head/actual route");
            if (prepared) e.observed("decoderName", ijk.getVideoCodecInfo()).observed("decode", ijk.getVideoDecoder());
        });
        if (prepared) {
            diagnostics.emit("video.output.summary", "ijk-public-properties", e -> e
                    .observed("frameRate", ijk.getVideoOutputFramesPerSecond()).observed("metricScope", "IJK video-output-fps; not display refresh")
                    .observed("bytes", ijk.getVideoCachedBytes()));
            diagnostics.emit("audio.decoder.output", "ijk-public-properties", e -> e.observed("decoderName", ijk.getAudioCodecInfo())
                    .observed("bytes", ijk.getAudioCachedBytes()).observed("metricScope", "cached input bytes; not accepted output")
                    .unknown("audibility", com.github.catvod.crawler.diagnostics.DiagnosticEvent.Status.NOT_OBSERVABLE));
        }
        com.fongmi.android.tv.player.SystemAudioDiagnosticCollector.snapshot(diagnostics, diagnostics.context());
    }

    private void requestPreload(long positionMs) {
        if (playWhenReady) hlsProxy.preloadAround(positionMs);
        else hlsProxy.preloadWhilePaused(positionMs);
    }

    private void setVideoOutput(Object output) {
        detachSurfaceHolder();
        if (output instanceof SurfaceView view) {
            setSurfaceHolder(view.getHolder());
        } else if (output instanceof TextureView view && view.getSurfaceTexture() != null) {
            releaseOwnedSurface();
            surface = new Surface(view.getSurfaceTexture());
            ownsSurface = true;
        } else if (output instanceof SurfaceHolder holder) {
            setSurfaceHolder(holder);
        } else if (output instanceof Surface s) {
            releaseOwnedSurface();
            surface = s;
            ownsSurface = false;
        }
        bindVideoOutput();
        maybeArmFirstFrameWatchdog();
    }

    private void setSurfaceHolder(SurfaceHolder holder) {
        surfaceHolder = holder;
        surfaceHolder.addCallback(surfaceCallback);
        surface = surfaceHolder.getSurface();
        ownsSurface = false;
    }

    private void bindVideoOutput() {
        try {
            if (surfaceHolder != null) {
                surface = surfaceHolder.getSurface();
            }
            // surfaceChanged fires for size/format changes on the same
            // Surface (TV resolution/aspect switches); re-setting the
            // display for the identical Surface reconfigures MediaCodec
            // output and flashes black. Only bind a changed Surface;
            // openCurrent and the watchdog rebind force by clearing
            // boundSurface first.
            if (surface == null || !surface.isValid()
                    || surface == boundSurface) return;
            if (surfaceHolder != null) {
                SpiderDebug.log("ijk", "bind display holder=%s surface=%s", surfaceHolder, surface);
                ijk.setDisplay(surfaceHolder);
            } else {
                SpiderDebug.log("ijk", "bind surface surface=%s", surface);
                ijk.setSurface(surface);
            }
            boundSurface = surface;
        } catch (Throwable e) {
            SpiderDebug.log("ijk",
                    "bind surface failed errorType=%s action=keep-current",
                    e.getClass().getSimpleName());
        }
    }

    private void clearVideoOutput() {
        boundSurface = null;
        cancelFirstFrameWatchdog();
        detachSurfaceHolder();
        releaseOwnedSurface();
        surface = null;
        try {
            ijk.setDisplay(null);
        } catch (Throwable ignored) {
        }
        try {
            ijk.setSurface(null);
        } catch (Throwable ignored) {
        }
    }

    private void detachSurfaceHolder() {
        if (surfaceHolder == null) return;
        try {
            surfaceHolder.removeCallback(surfaceCallback);
        } catch (Throwable ignored) {
        }
        surfaceHolder = null;
    }

    private void releaseOwnedSurface() {
        if (ownsSurface && surface != null) surface.release();
        ownsSurface = false;
    }

    private void configureOptions(Uri uri, boolean dash) {
        String url = uri.toString();
        boolean automaticBuffer = PlaybackPerformanceSetting.hasAutomaticOptions(
                PlayerSetting.IJK,
                PlaybackPerformanceCatalog.IJK_BUFFER,
                PlaybackPerformanceCatalog.IJK_WATER);
        IjkBufferOptionPolicy.Decision inputBuffer =
                IjkBufferOptionPolicy.resolve(
                        automaticBuffer,
                        automaticInputBufferConfig,
                        url,
                        IjkPerformanceSetting.getScene(),
                        IjkPerformanceSetting.getBufferMb(),
                        PlayerSetting.getBufferBytes(PlayerSetting.IJK),
                        IjkPerformanceSetting.getFirstWaterMs(),
                        IjkPerformanceSetting.getNextWaterMs(),
                        IjkPerformanceSetting.getLastWaterMs());
        appliedInputBufferConfig = inputBuffer.config();
        if (PlaybackPerformanceSetting.isOverridden(
                PlayerSetting.IJK,
                PlaybackPerformanceCatalog.IJK_BUFFER)) {
            appliedInputBufferConfig = new IjkBufferPolicy.Config(
                    IjkPerformanceSetting.getBufferMb(),
                    appliedInputBufferConfig.firstWaterMs(),
                    appliedInputBufferConfig.nextWaterMs(),
                    appliedInputBufferConfig.lastWaterMs());
            inputBuffer = IjkBufferOptionPolicy.withConfig(
                    inputBuffer,
                    appliedInputBufferConfig,
                    PlayerSetting.getBufferBytes(PlayerSetting.IJK));
        }
        if (PlaybackPerformanceSetting.isOverridden(
                PlayerSetting.IJK,
                PlaybackPerformanceCatalog.IJK_WATER)) {
            appliedInputBufferConfig = new IjkBufferPolicy.Config(
                    appliedInputBufferConfig.bufferMb(),
                    IjkPerformanceSetting.getFirstWaterMs(),
                    IjkPerformanceSetting.getNextWaterMs(),
                    IjkPerformanceSetting.getLastWaterMs());
            inputBuffer = IjkBufferOptionPolicy.withConfig(
                    inputBuffer,
                    appliedInputBufferConfig,
                    PlayerSetting.getBufferBytes(PlayerSetting.IJK));
        }
        // Live stability floor: the automatic watermarks can sit at
        // 100/500/1000ms for a 2s-target playlist, so one slow segment
        // drains the queue, playback resumes on a shallow buffer and the
        // stall-play-stall cycle repeats. Live candidates keep at least
        // 500/2000/5000ms unless the user explicitly overrode the water
        // marks in settings.
        //
        // "Candidate" is URL/mime shape only (HLS/opaque endpoint, an
        // HLS mime behind a progressive-looking URL, or a realtime
        // scheme), so VOD HLS is included: these options are
        // set at open, before prepare, when no manifest has been
        // observed and duration is unknown, and the media item carries
        // no reliable live flag either (liveConfiguration is absent
        // for first-time live and for TV HLS/DASH live by design).
        // There is no signal here that separates live HLS from VOD
        // HLS without risking the live floor, so VOD HLS deliberately
        // gets the same floor: first frame may wait for up to 500ms
        // buffered and a rebuffer resumes on a deeper buffer (longer
        // pause, fewer shallow-resume repeats). Progressive VOD is
        // not a candidate and keeps the configured/automatic values;
        // an explicit user water-mark override also wins.
        if (!dash && liveCandidate
                && !PlaybackPerformanceSetting.isOverridden(
                        PlayerSetting.IJK,
                        PlaybackPerformanceCatalog.IJK_WATER)) {
            appliedInputBufferConfig = new IjkBufferPolicy.Config(
                    appliedInputBufferConfig.bufferMb(),
                    Math.max(appliedInputBufferConfig.firstWaterMs(), 500),
                    Math.max(appliedInputBufferConfig.nextWaterMs(), 2_000),
                    Math.max(appliedInputBufferConfig.lastWaterMs(), 5_000));
            inputBuffer = IjkBufferOptionPolicy.withConfig(
                    inputBuffer,
                    appliedInputBufferConfig,
                    PlayerSetting.getBufferBytes(PlayerSetting.IJK));
        }
        boolean automaticPictureQueue = PlaybackPerformanceSetting.isAuto(
                PlayerSetting.IJK,
                PlaybackPerformanceCatalog.IJK_PICTURE_QUEUE);
        boolean automaticSoftTune = PlaybackPerformanceSetting.isAuto(
                PlayerSetting.IJK,
                PlaybackPerformanceCatalog.IJK_SOFT_TUNE);
        appliedDecodeControlConfig = IjkDecodePressurePolicy.prepareConfig(
                automaticPictureQueue || automaticSoftTune,
                automaticDecodeControlConfig,
                decode == PlayerEngine.SOFT,
                IjkPerformanceSetting.getPictureQueue(),
                configuredSoftTuneMode());
        appliedDecodeControlConfig = new IjkDecodePressurePolicy.Config(
                automaticPictureQueue
                        ? appliedDecodeControlConfig.pictureQueue()
                        : IjkPerformanceSetting.getPictureQueue(),
                automaticSoftTune
                        ? appliedDecodeControlConfig.tuneMode()
                        : decode == PlayerEngine.SOFT
                        ? configuredSoftTuneMode()
                        : IjkDecodePressurePolicy.TuneMode.OFF);
        SpiderDebug.log("ijk-buffer",
                "action=prepare mode=%s bufferMb=%d maxBufferBytes=%d firstMs=%d nextMs=%d lastMs=%d realtime=%s infbuf=%s",
                automaticBuffer ? "automatic" : "fixed",
                appliedInputBufferConfig.bufferMb(),
                inputBuffer.maxBufferBytes(),
                appliedInputBufferConfig.firstWaterMs(),
                appliedInputBufferConfig.nextWaterMs(),
                appliedInputBufferConfig.lastWaterMs(),
                inputBuffer.realtime(), inputBuffer.infiniteBuffer());
        if (dash) ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "iformat", "dash");
        configureSoftDecodeOptions(appliedDecodeControlConfig.tuneMode());
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "dns_cache_clear", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "dns_cache_timeout", -1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "fflags", "fastseek");
        // SegmentBase MP4 relies on HTTP byte-range seeks for sidx/moof access.
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "http-detect-range-support", dash ? 1 : 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "enable-accurate-seek", IjkPerformanceSetting.isAccurateSeek() ? 1 : 0);
        int frameDrop = IjkPerformanceSetting.getFrameDropValue();
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", frameDrop);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", inputBuffer.maxBufferBytes());
        int packetBuffering = dash ? 0 : (IjkPerformanceSetting.isPacketBuffering() ? 1 : 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", packetBuffering);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "first-high-water-mark-ms", appliedInputBufferConfig.firstWaterMs());
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "next-high-water-mark-ms", appliedInputBufferConfig.nextWaterMs());
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "last-high-water-mark-ms", appliedInputBufferConfig.lastWaterMs());
        // Leanback / 32-bit: narrow all-videos / auto-rotate (the usual
        // black-screen-with-audio suspects on TV SoCs), but keep
        // handle-resolution-change on: live channels switch resolution
        // mid-stream (ad insertion, variant change) and with it off the
        // MediaCodec surface never reconfigures, leaving audio-only or a
        // frozen picture until the next channel switch.
        boolean narrowMediacodec = Util.isLeanback() || !Process.is64Bit();
        int mediacodecExtra = narrowMediacodec ? 0 : decode;
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", decode);
        // Per-codec switches exist in the bundled native build. With
        // mediacodec-all-videos narrowed to 0 on leanback/32-bit, AVC
        // (the common live codec) may never engage hardware decode if
        // only the generic + HEVC switches are set, leaving armv7 soft
        // decode to overload while mobile (all-videos on) stays smooth.
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-avc", decode);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", decode);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-mpeg2", decode);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-mpeg4", decode);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", mediacodecExtra);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", mediacodecExtra);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", decode);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "opensles", 0);
        // YV12 instead of RV32: soft decode no longer converts every frame
        // to 32-bit RGB on the CPU (a full extra pass at 1080p on armv7
        // TV), which was eating the headroom the demux/network threads
        // need. Hardware decode renders to the surface either way.
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "overlay-format", IjkMediaPlayer.SDL_FCC_YV12);
        // "reconnect" is an FFmpeg http protocol option, not an ijkplayer
        // player option (absent from libijkplayer, present in
        // libijkffmpeg): setting it under OPT_CATEGORY_PLAYER was a
        // no-op, so direct live connections never reconnected.
        boolean reconnect = IjkPerformanceSetting.isReconnect();
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect", reconnect ? 1 : 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect_streamed", reconnect ? 1 : 0);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect_delay_max", reconnect ? 5 : 0);
        String lowerUrl = url.toLowerCase(Locale.US);
        if (!dash && liveCandidate
                && (lowerUrl.startsWith("http://")
                || lowerUrl.startsWith("https://"))) {
            // Recovery reopens start back from the live edge; every
            // other open restores the demuxer default explicitly, since
            // options survive ijk.reset() on the same instance.
            boolean liveBackoff = pendingLiveBackoff;
            pendingLiveBackoff = false;
            int liveStartIndex = liveBackoff
                    ? IjkVideoStallPolicy.RECOVERY_LIVE_START_INDEX
                    : IjkVideoStallPolicy.DEFAULT_LIVE_START_INDEX;
            ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT,
                    "live_start_index", liveStartIndex);
            if (liveBackoff) {
                SpiderDebug.log("ijk-stall",
                        "action=live-backoff liveStartIndex=%d",
                        liveStartIndex);
            }
            // Bound a stalled live read (microseconds) so reconnect/error
            // handling can fire instead of hanging on a dead connection.
            // Must stay above the HLS proxy's 30s upstream readTimeout:
            // at 15s the native side aborted reads the proxy was still
            // legitimately waiting on, tearing down the connection
            // mid-segment on a slow-but-alive CDN.
            ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "rw_timeout", 35_000_000);
        }
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "soundtouch", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 1);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "subtitle", 1);
        int pictureQueue = IjkVideoStallPolicy.cappedPictureQueue(
                appliedDecodeControlConfig.pictureQueue(),
                IjkVideoStallPolicy.isOversize(
                        knownVideoWidth, knownVideoHeight));
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "video-pictq-size", pictureQueue);
        SpiderDebug.log("ijk-decode",
                "action=prepare mode=%s requestedDecode=%s narrowMediacodec=%s pictureQueue=%d tune=%s mediacodec=%d avc=%d hevc=%d mpeg2=%d mpeg4=%d allVideos=%d autoRotate=%d handleResolutionChange=%d framedrop=%d packetBuffering=%d overlay=YV12 opensles=0 soundtouch=1 liveCandidate=%s",
                automaticPictureQueue || automaticSoftTune
                        ? "automatic" : "fixed",
                decode == PlayerEngine.SOFT ? "software" : "hardware",
                narrowMediacodec,
                pictureQueue,
                appliedDecodeControlConfig.tuneMode().label(),
                decode, decode, decode, decode, decode,
                mediacodecExtra, mediacodecExtra, decode,
                frameDrop, packetBuffering, liveCandidate);
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "protocol_whitelist", "async,cache,crypto,file,http,https,pipe,rtmp,rtp,tcp,tls,udp,data,ijkinject,ijklongurl,ijksegment,ijkhttphook,ijklivehook,ijktcphook,ijkurlhook,ijkmediadatasource");
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "infbuf", inputBuffer.infiniteBuffer() ? 1 : 0);
        applyProbeOptions(url, dash);
        applyRtspOptions(url);
    }

    private void configureSoftDecodeOptions(
            IjkDecodePressurePolicy.TuneMode tuneMode) {
        IjkDecodePressurePolicy.TuneMode mode = tuneMode == null
                ? IjkDecodePressurePolicy.TuneMode.OFF : tuneMode;
        if (mode == IjkDecodePressurePolicy.TuneMode.OFF) return;
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "fast", mode.fast());
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC,
                "skip_loop_filter", mode.skipLoopFilter());
        ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC,
                "skip_frame", mode.skipFrame());
    }

    private IjkDecodePressurePolicy.TuneMode configuredSoftTuneMode() {
        return switch (IjkPerformanceSetting.getSoftTuneMode()) {
            case IjkPerformanceSetting.SOFT_TUNE_AGGRESSIVE ->
                    IjkDecodePressurePolicy.TuneMode.AGGRESSIVE;
            case IjkPerformanceSetting.SOFT_TUNE_MILD ->
                    IjkDecodePressurePolicy.TuneMode.MILD;
            default -> IjkDecodePressurePolicy.TuneMode.OFF;
        };
    }

    private void applyProbeOptions(String url, boolean dash) {
        // Live candidates default to the classic fast probe
        // (512K / 2s, as in the reference TVBox IJK setup) instead of
        // FFmpeg's 5MB / 5s defaults, which delay first frame and
        // pull extra segment data before playback starts. An
        // explicit user probe setting still wins; progressive VOD
        // keeps the system default under AUTO.
        boolean fast = IjkPerformanceSetting.getProbeMode() == IjkPerformanceSetting.PROBE_FAST
                || (IjkPerformanceSetting.getProbeMode() == IjkPerformanceSetting.PROBE_AUTO
                && !dash && liveCandidate);
        if (fast) {
            ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", 512_000);
            ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", 2_000_000);
        } else if (IjkPerformanceSetting.getProbeMode() == IjkPerformanceSetting.PROBE_FULL) {
            ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", 5_000_000);
            ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", 10_000_000);
        }
    }

    private void applyRtspOptions(String url) {
        if (!url.toLowerCase(Locale.US).startsWith("rtsp")) return;
        if (IjkPerformanceSetting.getRtspTransport() == IjkPerformanceSetting.RTSP_TCP) {
            ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "rtsp_transport", "tcp");
            ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "rtsp_flags", "prefer_tcp");
        } else if (IjkPerformanceSetting.getRtspTransport() == IjkPerformanceSetting.RTSP_UDP) {
            ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "rtsp_transport", "udp");
        }
    }

    private boolean shouldProxyHls(MediaItem item, String uri) {
        if (TextUtils.isEmpty(uri)) return false;
        if (IjkHlsRoutePolicy.shouldProxyHls(uri)) return true;
        if (!isLikelyHls(item, uri)) return false;
        Uri parsed = Uri.parse(uri);
        String scheme = parsed.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
        return !"/mpv/index.m3u8".equals(parsed.getPath()) && !"/mpv/item".equals(parsed.getPath());
    }

    private boolean isLikelyHls(MediaItem item, String uri) {
        if (item.localConfiguration != null) {
            String mimeType = item.localConfiguration.mimeType;
            if (MimeTypes.APPLICATION_M3U8.equals(mimeType)
                    || "application/vnd.apple.mpegurl".equalsIgnoreCase(mimeType)
                    || "application/x-mpegurl".equalsIgnoreCase(mimeType)
                    || "hls".equalsIgnoreCase(mimeType)) {
                return true;
            }
        }
        return IjkHlsRoutePolicy.shouldProxyHls(uri);
    }

    private boolean isLikelyDash(MediaItem item, String uri) {
        if (item.localConfiguration != null) {
            String mimeType = item.localConfiguration.mimeType;
            if (MimeTypes.APPLICATION_MPD.equals(mimeType)
                    || "application/dash+xml".equalsIgnoreCase(mimeType)
                    || "dash".equalsIgnoreCase(mimeType)) {
                return true;
            }
        }
        String lower = uri == null ? "" : uri.toLowerCase(Locale.US);
        return lower.contains(".mpd") || lower.contains("type=mpd") || lower.contains("format=mpd");
    }

    private final SurfaceHolder.Callback surfaceCallback = new SurfaceHolder.Callback() {

        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            surface = holder.getSurface();
            bindVideoOutput();
            maybeArmFirstFrameWatchdog();
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            surface = holder.getSurface();
            bindVideoOutput();
            maybeArmFirstFrameWatchdog();
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            cancelFirstFrameWatchdog();
            boundSurface = null;
            surface = null;
            try {
                ijk.setDisplay(null);
            } catch (Throwable ignored) {
            }
        }
    };

    private long duration() {
        long duration = safeDuration();
        return duration > 0 ? duration : C.TIME_UNSET;
    }

    PlaybackResourceClassifier.Classification getResourceClassification() {
        PlaybackResourceClassifier.Classification current = resourceClassification;
        PlaybackResourceClassifier.Classification proxy = resourceObservationActive
                ? hlsProxy.resourceClassification() : null;
        if (proxy != null) current = PlaybackResourceClassifier.merge(current, proxy);
        return current;
    }

    IjkStreamScenePolicy.Decision getStreamSceneDecision() {
        return streamSceneDecision(duration());
    }

    private IjkStreamScenePolicy.Decision streamSceneDecision(long durationMs) {
        IjkStreamScenePolicy.Decision scene = IjkStreamScenePolicy.resolve(
                getResourceClassification(), durationMs,
                SystemClock.elapsedRealtime(), liveCandidate);
        // Latch live for this item, but only on evidence: an
        // authoritative live manifest, or the candidate short-window
        // fallback. A legacy duration guess (progressive, duration
        // unset/short) must not latch, or every progressive VOD
        // would stay live for the whole item.
        if (scene.live()
                && (scene.authoritative()
                || scene.reason() == IjkStreamScenePolicy.Reason
                        .CANDIDATE_SHORT_WINDOW_LIVE)) {
            everLiveThisItem = true;
        }
        if (IjkStreamScenePolicy.isAuthoritativeVod(scene)) {
            // Proven VOD: the channel-switch hint is spent, do
            // not carry it into later items.
            previousItemWasLive = false;
        }
        return scene;
    }

    /**
     * Effective live handed to the shared live guard via the engine:
     * scene live, or live latched earlier this item and not since
     * vetoed by an authoritative VOD manifest. Scene live alone
     * needs a fresh media manifest, so a stall that stops manifest
     * refresh used to disarm the guard mid-stall.
     */
    boolean isLive() {
        IjkStreamScenePolicy.Decision scene =
                streamSceneDecision(duration());
        PlaybackResourceClassifier.Classification classification =
                getResourceClassification();
        boolean actualManifest = classification != null
                && classification.actualManifest();
        boolean liveHint = previousItemWasLive
                || (mediaItem != null
                && mediaItem.liveConfiguration
                        != MediaItem.LiveConfiguration.UNSET);
        long msSinceOpen = openStartedAtMs == 0 ? -1
                : SystemClock.elapsedRealtime() - openStartedAtMs;
        boolean provisional = IjkStreamScenePolicy.isProvisionalLive(
                scene, liveCandidate, liveHint, actualManifest,
                msSinceOpen);
        return IjkStreamScenePolicy.isLive(
                scene, everLiveThisItem, provisional);
    }

    /**
     * Watchdog eligibility uses effective live, not only the URL
     * candidate shape: the logged 4K channels were not candidates
     * by shape, so the stall/tail watchdogs never armed for them
     * even though the scene judged them live.
     */
    private boolean effectiveLiveForWatchdog() {
        return liveCandidate || everLiveThisItem || isLive();
    }

    PlaybackRoute.Resolution getPlaybackRouteResolution() {
        return PlaybackRoute.resolve(currentPlayableUrl);
    }

    private long safeDuration() {
        try {
            return ijk.getDuration();
        } catch (Throwable ignored) {
            return C.TIME_UNSET;
        }
    }

    private long position() {
        try {
            long actual = Math.max(0, ijk.getCurrentPosition());
            if (pendingSeekPositionMs == C.TIME_UNSET) return actual;
            boolean reached = Math.abs(actual - pendingSeekPositionMs) <= 1500;
            boolean expired = pendingSeekRequestedAtMs != C.TIME_UNSET && SystemClock.elapsedRealtime() - pendingSeekRequestedAtMs >= 15_000;
            if (reached || expired) {
                setPendingSeek(C.TIME_UNSET);
                return actual;
            }
            return pendingSeekPositionMs;
        } catch (Throwable ignored) {
            return pendingSeekPositionMs == C.TIME_UNSET ? 0 : pendingSeekPositionMs;
        }
    }

    private void setPendingSeek(long positionMs) {
        pendingSeekPositionMs = positionMs;
        pendingSeekRequestedAtMs = positionMs == C.TIME_UNSET ? C.TIME_UNSET : SystemClock.elapsedRealtime();
    }

    private long bufferedPosition(long position, long duration) {
        return IjkBufferedDurationPolicy.bufferedPosition(
                position, duration, bufferingPercent,
                getNativeBufferedDurationSnapshot(), bufferingPositionMs);
    }

    private boolean isPlayingInternal() {
        try {
            return playbackState == Player.STATE_READY && ijk.isPlaying();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void refreshTracks() {
        try {
            List<ITrackInfo> infos = ijk.getTrackInfo();
            if (infos == null || infos.isEmpty()) {
                currentTracks = Tracks.EMPTY;
                selectedVideoFormat = null;
                selectedAudioFormat = null;
                return;
            }
            List<Tracks.Group> groups = new java.util.ArrayList<>();
            int selectedVideoStream = selectedStream(ITrackInfo.MEDIA_TRACK_TYPE_VIDEO);
            int selectedAudioStream = selectedStream(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO);
            Format actualVideo = null;
            Format actualAudio = null;
            boolean selectedVideo = false;
            boolean selectedAudio = false;
            boolean selectedText = false;
            int index = 0;
            for (ITrackInfo info : infos) {
                int type = mediaTrackType(info.getTrackType());
                if (type == C.TRACK_TYPE_UNKNOWN) continue;
                boolean selected = switch (type) {
                    case C.TRACK_TYPE_VIDEO -> !selectedVideo;
                    case C.TRACK_TYPE_AUDIO -> !selectedAudio;
                    case C.TRACK_TYPE_TEXT -> !selectedText;
                    default -> false;
                };
                if (selected) {
                    if (type == C.TRACK_TYPE_VIDEO) selectedVideo = true;
                    else if (type == C.TRACK_TYPE_AUDIO) selectedAudio = true;
                    else if (type == C.TRACK_TYPE_TEXT) selectedText = true;
                }
                Format format = buildFormat(info, type, ++index);
                if (SpiderDebug.isEnabled()) {
                    boolean actualSelected = type == C.TRACK_TYPE_VIDEO ? info.getStreamIndex() == selectedVideoStream
                            : type == C.TRACK_TYPE_AUDIO && info.getStreamIndex() == selectedAudioStream;
                    diagnostics.emit("media.tracks", "ijk-track-info", e -> e.observed("trackId", info.getStreamIndex())
                            .observed("trackType", type).observed("selected", type == C.TRACK_TYPE_TEXT ? null : actualSelected)
                            .observed("mime", format.sampleMimeType).observed("codecs", format.codecs)
                            .observed("sampleRate", format.sampleRate > 0 ? format.sampleRate : null)
                            .observed("channels", format.channelCount > 0 ? format.channelCount : null));
                    if (type == C.TRACK_TYPE_VIDEO) diagnostics.evidence(diagnostics.context(), true, 0);
                    if (type == C.TRACK_TYPE_AUDIO) diagnostics.evidence(diagnostics.context(), false, 0);
                }
                if (type == C.TRACK_TYPE_VIDEO && info.getStreamIndex() == selectedVideoStream) actualVideo = format;
                if (type == C.TRACK_TYPE_AUDIO && info.getStreamIndex() == selectedAudioStream) actualAudio = format;
                TrackGroup group = new TrackGroup("ijk:" + type + ":" + index, format);
                groups.add(new Tracks.Group(group, false, new int[]{C.FORMAT_HANDLED}, new boolean[]{selected}));
            }
            currentTracks = groups.isEmpty() ? Tracks.EMPTY : new Tracks(groups);
            selectedVideoFormat = actualVideo;
            selectedAudioFormat = actualAudio;
            if (SpiderDebug.isEnabled()) SpiderDebug.log("ijk", "tracks refreshed count=%d groups=%d", infos.size(), groups.size());
        } catch (Throwable e) {
            currentTracks = Tracks.EMPTY;
            selectedVideoFormat = null;
            selectedAudioFormat = null;
            SpiderDebug.log("ijk", "tracks refresh failed type=%s", e.getClass().getSimpleName());
        }
    }

    private int selectedStream(int type) {
        try {
            return ijk.getSelectedTrack(type);
        } catch (Throwable error) {
            if (SpiderDebug.isEnabled()) SpiderDebug.log("ijk", "selected track fact unavailable type=%s", error.getClass().getSimpleName());
            return -1;
        }
    }

    private int mediaTrackType(int ijkType) {
        return switch (ijkType) {
            case ITrackInfo.MEDIA_TRACK_TYPE_VIDEO -> C.TRACK_TYPE_VIDEO;
            case ITrackInfo.MEDIA_TRACK_TYPE_AUDIO -> C.TRACK_TYPE_AUDIO;
            case ITrackInfo.MEDIA_TRACK_TYPE_TEXT -> C.TRACK_TYPE_TEXT;
            default -> C.TRACK_TYPE_UNKNOWN;
        };
    }

    private Format buildFormat(ITrackInfo info, int type, int index) {
        String codec = info.getMimeType();
        Format.Builder builder = new Format.Builder()
                .setId(type + ":" + index)
                .setLabel(trackLabel(type, index))
                .setCodecs(TextUtils.isEmpty(codec) ? null : codec)
                .setLanguage(TextUtils.isEmpty(info.getLanguage()) ? null : info.getLanguage())
                .setSampleMimeType(sampleMimeType(type, codec));
        if (type == C.TRACK_TYPE_VIDEO) {
            int width = info.getWidth() > 0 ? info.getWidth() : videoSize.width;
            int height = info.getHeight() > 0 ? info.getHeight() : videoSize.height;
            if (width > 0) builder.setWidth(width);
            if (height > 0) builder.setHeight(height);
            if (info.getFps() > 0) builder.setFrameRate(info.getFps());
            ColorInfo colorInfo = colorInfo(info);
            if (colorInfo != null) builder.setColorInfo(colorInfo);
        } else if (type == C.TRACK_TYPE_AUDIO) {
            if (info.getChannelCount() > 0) builder.setChannelCount(info.getChannelCount());
        }
        int bitrate = info.getBitrate();
        if (bitrate <= 0 && type == C.TRACK_TYPE_VIDEO) bitrate = safeIntBitrate(ijk.getBitRate());
        if (bitrate > 0) builder.setAverageBitrate(bitrate);
        return builder.build();
    }

    @Nullable
    private ColorInfo colorInfo(ITrackInfo info) {
        int colorSpace = colorSpace(info);
        int colorRange = colorRange(info);
        int colorTransfer = colorTransfer(info);
        if (colorSpace == C.LENGTH_UNSET && colorRange == C.LENGTH_UNSET && colorTransfer == C.LENGTH_UNSET) return null;
        ColorInfo.Builder builder = new ColorInfo.Builder();
        if (colorSpace != C.LENGTH_UNSET) builder.setColorSpace(colorSpace);
        if (colorRange != C.LENGTH_UNSET) builder.setColorRange(colorRange);
        if (colorTransfer != C.LENGTH_UNSET) builder.setColorTransfer(colorTransfer);
        return builder.build();
    }

    private int colorSpace(ITrackInfo info) {
        String value = lower(joinColor(info.getColorPrimaries(), info.getColorSpace()));
        if (value.contains("bt2020") || value.contains("bt.2020") || value.contains("2020")) return C.COLOR_SPACE_BT2020;
        if (value.contains("bt709") || value.contains("bt.709") || value.contains("709")) return C.COLOR_SPACE_BT709;
        if (value.contains("bt601") || value.contains("bt.601") || value.contains("601") || value.contains("smpte170m") || value.contains("smpte-170m")) return C.COLOR_SPACE_BT601;
        return C.LENGTH_UNSET;
    }

    private int colorRange(ITrackInfo info) {
        String value = lower(info.getColorRange());
        if (value.contains("jpeg") || value.contains("pc") || value.contains("full")) return C.COLOR_RANGE_FULL;
        if (value.contains("mpeg") || value.contains("tv") || value.contains("limited")) return C.COLOR_RANGE_LIMITED;
        return C.LENGTH_UNSET;
    }

    private int colorTransfer(ITrackInfo info) {
        String value = lower(info.getColorTransfer());
        if (value.contains("smpte2084") || value.contains("st2084") || value.contains("pq")) return C.COLOR_TRANSFER_ST2084;
        if (value.contains("arib-std-b67") || value.contains("hlg")) return C.COLOR_TRANSFER_HLG;
        if (value.contains("iec61966") || value.contains("srgb")) return C.COLOR_TRANSFER_SRGB;
        if (value.contains("linear")) return C.COLOR_TRANSFER_LINEAR;
        if (value.contains("bt709") || value.contains("bt.709") || value.contains("bt601") || value.contains("bt.601") || value.contains("smpte170m") || value.contains("smpte-170m")) return C.COLOR_TRANSFER_SDR;
        return C.LENGTH_UNSET;
    }

    private String joinColor(String first, String second) {
        return (first == null ? "" : first) + " " + (second == null ? "" : second);
    }

    private String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.US);
    }

    private int safeIntBitrate(long bitrate) {
        return bitrate > 0 && bitrate <= Integer.MAX_VALUE ? (int) bitrate : 0;
    }

    private String trackLabel(int type, int index) {
        return switch (type) {
            case C.TRACK_TYPE_VIDEO -> "Video " + index;
            case C.TRACK_TYPE_AUDIO -> "Audio " + index;
            case C.TRACK_TYPE_TEXT -> "Subtitle " + index;
            default -> "Track " + index;
        };
    }

    private String sampleMimeType(int type, String codec) {
        String value = codec == null ? "" : codec.toLowerCase(Locale.US);
        if (type == C.TRACK_TYPE_TEXT) {
            if (value.contains("pgs") || value.contains("hdmv")) return MimeTypes.APPLICATION_PGS;
            if (value.contains("dvd") || value.contains("vobsub")) return MimeTypes.APPLICATION_VOBSUB;
            if (value.contains("dvb")) return MimeTypes.APPLICATION_DVBSUBS;
            if (value.contains("ass") || value.contains("ssa")) return MimeTypes.TEXT_SSA;
            if (value.contains("webvtt") || value.contains("vtt")) return MimeTypes.TEXT_VTT;
            if (value.contains("srt") || value.contains("subrip")) return MimeTypes.APPLICATION_SUBRIP;
            if (value.contains("ttml")) return MimeTypes.APPLICATION_TTML;
            return TextUtils.isEmpty(value) ? MimeTypes.TEXT_UNKNOWN : MimeTypes.BASE_TYPE_TEXT + "/" + value;
        }
        if (type == C.TRACK_TYPE_AUDIO) {
            if (value.contains("aac")) return MimeTypes.AUDIO_AAC;
            if (value.contains("ac3")) return MimeTypes.AUDIO_AC3;
            if (value.contains("eac3") || value.contains("e-ac-3")) return MimeTypes.AUDIO_E_AC3;
            if (value.contains("opus")) return MimeTypes.AUDIO_OPUS;
            if (value.contains("vorbis")) return MimeTypes.AUDIO_VORBIS;
            if (value.contains("flac")) return MimeTypes.AUDIO_FLAC;
            if (value.contains("mp3") || value.contains("mpeg")) return MimeTypes.AUDIO_MPEG;
            return TextUtils.isEmpty(value) ? null : MimeTypes.BASE_TYPE_AUDIO + "/" + value;
        }
        if (value.contains("hevc") || value.contains("h265")) return MimeTypes.VIDEO_H265;
        if (value.contains("h264") || value.contains("avc")) return MimeTypes.VIDEO_H264;
        if (value.contains("av1")) return MimeTypes.VIDEO_AV1;
        if (value.contains("vp9")) return MimeTypes.VIDEO_VP9;
        if (value.contains("vp8")) return MimeTypes.VIDEO_VP8;
        if (value.contains("mpeg2")) return MimeTypes.VIDEO_MPEG2;
        return TextUtils.isEmpty(value) ? null : MimeTypes.BASE_TYPE_VIDEO + "/" + value;
    }

    private synchronized void resetOpenDiagnostics() {
        openStage = IjkPlayerEngine.OpenStage.NONE;
        lastHttpStatus = 0;
        lastNativeOffset = -1;
        longUrlProxied = false;
    }

    private synchronized void advanceOpenStage(
            IjkPlayerEngine.OpenStage stage) {
        if (stage != null && stage.ordinal() > openStage.ordinal()) {
            openStage = stage;
        }
    }

    private static int bundleNumber(Bundle bundle, String key, int fallback) {
        Object value = bundle == null ? null : bundle.get(key);
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static long bundleLong(Bundle bundle, String key, long fallback) {
        Object value = bundle == null ? null : bundle.get(key);
        return value instanceof Number number ? number.longValue() : fallback;
    }

}
