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
