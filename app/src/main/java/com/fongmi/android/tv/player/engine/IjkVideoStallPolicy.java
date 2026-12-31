package com.fongmi.android.tv.player.engine;

/**
 * Pure classification for a mid-playback IJK video-output stall.
 *
 * <p>The first-frame watchdog only covers "prepared but never rendered".
 * A live channel can render for a while and then stop producing video
 * frames (MediaCodec output wedged by a mid-stream resolution change or
 * a timestamp discontinuity at a segment/ad boundary): the picture
 * freezes or goes black, the demuxer blocks on the unconsumed video
 * queue, and the audio clock starves into stutter. Nothing in the IJK
 * layer detected that state, so it never recovered until the user
 * switched channel.
 *
 * <p>This policy only separates that state from a plain network stall:
 * output fps near zero while decoded-input data is still queued means
 * the decoder/output path is stuck; output fps near zero with empty
 * queues means the network is starving playback, which the shared live
 * guard owns and a reopen here would only make worse.
 */
final class IjkVideoStallPolicy {

    /** Below this the video output is considered stopped, not slow. */
    static final float MIN_HEALTHY_OUTPUT_FPS = 1.0f;
    /** Queued input that proves data is available but not rendered. */
    static final long MIN_CACHED_MS = 1_500L;
    /** Consecutive 1s samples required before acting. */
    static final int CONFIRM_SAMPLES = 5;
    /** Settle time after a Surface rebind before counting again. */
    static final long REBIND_GRACE_MS = 6_000L;
    /** Ramp-up time after (re)rendering starts; fps may still read 0. */
    static final long FIRST_FRAME_GRACE_MS = 10_000L;
    /** Settle time after a mid-stream resolution change. */
    static final long SIZE_CHANGE_GRACE_MS = 6_000L;
    /** Quiet period once every recovery stage is spent. */
    static final long EXHAUSTED_GRACE_MS = 60_000L;
    /**
     * Short live window ceiling: the channels that play to the tail and
     * stop report a 44-52s sliding window as their duration. A window
     * this short that reaches its end while classified live (or not yet
     * classified, but never classified VOD) is a live tail, not a
     * programme end.
     */
    static final long SHORT_LIVE_WINDOW_MAX_MS = 120_000L;
    /** Remaining window that counts as "at the tail". */
    static final long TAIL_REMAINING_MS = 15_000L;
    /** Sustained tail buffering before a silent reopen. */
    static final long TAIL_BUFFERING_MS = 12_000L;
    /**
     * Consecutive 1s network-suspect samples with a frozen position
     * before reopening anyway: output stopped, queues empty and the
     * position not advancing in READY means the demuxer is wedged, not
     * merely starved, and the shared live guard never arms because the
     * state never leaves READY.
     */
    static final int NETWORK_FROZEN_CONFIRM_SAMPLES = 10;
    /** Healthy 1s samples that reset the spent recovery ladder. */
    static final int HEALTHY_RESET_SAMPLES = 45;
    /** Minimum interval between silent live reopens. */
    static final long REOPEN_MIN_INTERVAL_MS = 15_000L;
    /** Consecutive tail/completion reopens without healthy playback. */
    static final int MAX_CONSECUTIVE_REOPENS = 4;
    /**
     * FFmpeg HLS live_start_index for a recovery reopen (negative =
     * segments from the end; the demuxer default is -3). Rejoining at
     * the default sticks to the live edge, so a short window plays to
     * its tail again within seconds and the stall cycle repeats.
     * Eight segments back is roughly 16-48s of lag depending on segment
     * duration, clamped by the demuxer to the window start.
     */
    static final int RECOVERY_LIVE_START_INDEX = -8;
    /** Demuxer default, restored on every non-recovery open. */
    static final int DEFAULT_LIVE_START_INDEX = -3;

    private IjkVideoStallPolicy() {
    }

    enum Verdict {
        HEALTHY,
        INELIGIBLE,
        NETWORK_SUSPECT,
        STALL_SUSPECT
    }

    enum Action {
        REBIND_SURFACE,
        REOPEN_SAME_DECODE,
        REOPEN_SOFT_DECODE,
        EXHAUSTED
    }

    /**
     * Whether reaching the end / freezing at the tail should silently
     * reopen instead of ending. Authoritative VOD (an ENDLIST manifest
     * was observed) never reopens; authoritative live always does; an
     * unclassified live candidate only does so inside a short window,
     * which is the shape that plays to the tail and stops.
     */
    static boolean isShortLiveWindow(
            boolean sceneLive,
            boolean sceneVod,
            boolean liveCandidate,
            long durationMs) {
        if (sceneVod) return false;
        if (sceneLive) return true;
        return liveCandidate
                && durationMs > 0
                && durationMs <= SHORT_LIVE_WINDOW_MAX_MS;
    }

    /** Position inside the last {@link #TAIL_REMAINING_MS} of the window. */
    static boolean isNearTail(long positionMs, long durationMs) {
        return durationMs > 0
                && positionMs >= 0
                && durationMs - positionMs <= TAIL_REMAINING_MS;
    }

    static Verdict classify(
            boolean eligible,
            float outputFps,
            long videoCachedMs,
            long audioCachedMs) {
        if (!eligible) return Verdict.INELIGIBLE;
        if (!Float.isFinite(outputFps) || outputFps < 0f) {
            return Verdict.INELIGIBLE;
        }
        if (outputFps >= MIN_HEALTHY_OUTPUT_FPS) return Verdict.HEALTHY;
        if (videoCachedMs >= MIN_CACHED_MS
                || audioCachedMs >= MIN_CACHED_MS) {
            return Verdict.STALL_SUSPECT;
        }
        return Verdict.NETWORK_SUSPECT;
    }

    /**
     * Recovery ladder, each stage at most once per episode: rebind the
     * Surface (output detached / misconfigured after a resolution
     * switch), reopen with the same decode (fresh MediaCodec instance,
     * rejoin at the live edge), then rebuild with soft decode (the
     * selected hardware codec itself is wedging on this stream). An
     * already-soft stream has no third stage.
     */
    static Action nextAction(
            boolean rebindTried,
            boolean reopenTried,
            boolean softRebuildTried,
            boolean hardDecode) {
        if (!rebindTried) return Action.REBIND_SURFACE;
        if (!reopenTried) return Action.REOPEN_SAME_DECODE;
        if (!softRebuildTried && hardDecode) {
            return Action.REOPEN_SOFT_DECODE;
        }
        return Action.EXHAUSTED;
    }
}
