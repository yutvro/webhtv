package com.fongmi.android.tv.player.engine;

import androidx.media3.common.C;

import com.fongmi.android.tv.player.PlaybackAutoContext;
import com.fongmi.android.tv.player.PlaybackResourceClassifier;

import java.util.concurrent.TimeUnit;

/** Pure, conservative mapping from observed resource facts to IJK timeline semantics. */
public final class IjkStreamScenePolicy {

    static final long LEGACY_LIVE_DURATION_THRESHOLD_MS = TimeUnit.MINUTES.toMillis(1);

    private IjkStreamScenePolicy() {
    }

    public static Decision resolve(
            PlaybackResourceClassifier.Classification classification,
            long durationMs) {
        long observedAt = classification == null ? -1 : classification.observedAtElapsedMs();
        return resolve(classification, durationMs, Math.max(0, observedAt));
    }

    public static Decision resolve(
            PlaybackResourceClassifier.Classification classification,
            long durationMs,
            long nowElapsedMs) {
        return resolve(classification, durationMs, nowElapsedMs, false);
    }

    /**
     * @param liveCandidate URL/mime shape only (HLS/DASH/realtime
     *                      candidate), decided at open before any
     *                      manifest is observed. It never overrides an
     *                      authoritative manifest verdict; it only
     *                      rescues a segmented UNKNOWN inside a short
     *                      sliding window, which is the shape of the
     *                      live channels whose media manifest is never
     *                      observed fresh (not proxied, master only, or
     *                      already stale when the stall hits) and which
     *                      therefore never reported live to the shared
     *                      live guard.
     */
    public static Decision resolve(
            PlaybackResourceClassifier.Classification classification,
            long durationMs,
            long nowElapsedMs,
            boolean liveCandidate) {
        PlaybackAutoContext.Protocol protocol = classification == null
                ? PlaybackAutoContext.Protocol.UNKNOWN : classification.protocol();
        long duration = durationMs > 0 ? durationMs : C.TIME_UNSET;
        boolean seekable = duration > 0;
        boolean segmented = protocol == PlaybackAutoContext.Protocol.HLS
                || protocol == PlaybackAutoContext.Protocol.DASH;
        TimelineSnapshot timeline = segmented
                ? TimelineSnapshot.from(classification) : null;

        if (segmented) {
            Reason rejection = manifestRejection(classification, protocol, nowElapsedMs);
            if (rejection != null) {
                Decision fallback = candidateShortWindowLive(
                        protocol, liveCandidate, duration, seekable, timeline);
                if (fallback != null) return fallback;
                return new Decision(protocol, PlaybackAutoContext.StreamKind.UNKNOWN,
                        true, false, false, false, false, seekable,
                        C.TIME_UNSET, timeline, rejection);
            }
            PlaybackAutoContext.StreamKind stream = classification.streamKind();
            if (stream == PlaybackAutoContext.StreamKind.VOD) {
                return new Decision(protocol, stream, true, true,
                        false, true, false, seekable, C.TIME_UNSET,
                        timeline, Reason.MANIFEST_VOD);
            }
            if (stream == PlaybackAutoContext.StreamKind.LIVE
                    || stream == PlaybackAutoContext.StreamKind.LOW_LATENCY_LIVE) {
                return new Decision(protocol, stream, true, true,
                        true, false, true, seekable,
                        liveTargetOffsetMs(stream, classification.manifest()),
                        timeline,
                        stream == PlaybackAutoContext.StreamKind.LOW_LATENCY_LIVE
                                ? Reason.MANIFEST_LOW_LATENCY_LIVE
                                : Reason.MANIFEST_LIVE);
            }
            return new Decision(protocol, PlaybackAutoContext.StreamKind.UNKNOWN,
                    true, false, false, false, false, seekable,
                    C.TIME_UNSET, timeline, Reason.MANIFEST_UNKNOWN);
        }

        // Non-segmented candidate (direct TS/FLV/realtime shape) in a
        // short sliding window: the legacy 60s threshold called
        // 61-120s live windows VOD and disarmed the guard. Same
        // non-authoritative rescue as the segmented branch; an
        // authoritative manifest never reaches here.
        Decision candidate = candidateShortWindowLive(
                protocol, liveCandidate, duration, seekable, null);
        if (candidate != null) return candidate;
        boolean live = duration < LEGACY_LIVE_DURATION_THRESHOLD_MS;
        boolean vod = duration > LEGACY_LIVE_DURATION_THRESHOLD_MS;
        Reason reason = live ? Reason.LEGACY_DURATION_LIVE
                : vod ? Reason.LEGACY_DURATION_VOD
                : Reason.LEGACY_DURATION_AMBIGUOUS;
        return new Decision(protocol,
                live ? PlaybackAutoContext.StreamKind.LIVE
                        : vod ? PlaybackAutoContext.StreamKind.VOD
                        : PlaybackAutoContext.StreamKind.UNKNOWN,
                false, false, live, vod, duration == C.TIME_UNSET,
                seekable, C.TIME_UNSET, null, reason);
    }

    /**
     * Segmented UNKNOWN + live candidate + short window: judged live,
     * but never authoritative, so an ENDLIST/static manifest observed
     * later still vetoes it and no live timeline configuration is
     * invented from it. The ceiling is the stall policy's short live
     * window, shared so the guard and the tail recovery agree on the
     * shape they rescue.
     */
    private static Decision candidateShortWindowLive(
            PlaybackAutoContext.Protocol protocol,
            boolean liveCandidate,
            long durationMs,
            boolean seekable,
            TimelineSnapshot timeline) {
        if (!liveCandidate
                || durationMs <= 0
                || durationMs > IjkVideoStallPolicy.SHORT_LIVE_WINDOW_MAX_MS) {
            return null;
        }
        boolean segmented = protocol == PlaybackAutoContext.Protocol.HLS
                || protocol == PlaybackAutoContext.Protocol.DASH;
        return new Decision(protocol, PlaybackAutoContext.StreamKind.LIVE,
                segmented, false, true, false, true, seekable,
                C.TIME_UNSET, timeline, Reason.CANDIDATE_SHORT_WINDOW_LIVE);
    }

    /**
     * Provisional-live window after an open: every logged
     * {@code buffering-not-live guard=inactive} fired ~0.1s after a
     * channel switch, before any manifest was observed
     * (stream=unknown), and the same channel reported stream=live
     * 1-2s later. Scene live cannot cover that gap without also
     * calling every VOD HLS live at startup, so provisional live
     * needs an independent hint (the previous item on this player
     * was live, i.e. a channel switch, or the item carries a live
     * configuration) and expires: an authoritative VOD manifest
     * vetoes it at once, and a manifest that never arrives stops
     * being trusted after this window.
     */
    static final long PROVISIONAL_LIVE_WINDOW_MS = 30_000L;

    public static boolean isProvisionalLive(
            Decision scene,
            boolean liveCandidate,
            boolean liveHint,
            boolean actualManifest,
            long msSinceOpen) {
        return scene != null
                && liveCandidate
                && liveHint
                && !actualManifest
                && !isAuthoritativeVod(scene)
                && msSinceOpen >= 0
                && msSinceOpen <= PROVISIONAL_LIVE_WINDOW_MS;
    }

    public static boolean isLive(
            Decision scene, boolean everLiveThisItem, boolean provisionalLive) {
        return isLive(scene, everLiveThisItem)
                || (provisionalLive && !isAuthoritativeVod(scene));
    }

    /** Only an observed ENDLIST/static manifest vetoes live. A legacy
     *  duration guess (non-segmented, over the threshold) is not a VOD
     *  verdict: a live window that grows past it must not lose live. */
    public static boolean isAuthoritativeVod(Decision scene) {
        return scene != null && scene.authoritative() && scene.vod();
    }

    /**
     * Effective live for the shared live guard and tail recovery:
     * {@code scene.live || (everLiveThisItem && !authoritativeVod)}.
     * The latch is set by the player only on an authoritative live
     * manifest or the candidate short-window fallback, never on a
     * legacy duration guess, so a progressive VOD whose duration is
     * not known yet cannot latch live for the whole item. Once
     * latched, a manifest going stale (the stall itself stops the
     * refresh that would keep it fresh) no longer disarms live.
     */
    public static boolean isLive(Decision scene, boolean everLiveThisItem) {
        return scene != null
                && (scene.live()
                || (everLiveThisItem && !isAuthoritativeVod(scene)));
    }

    private static Reason manifestRejection(
            PlaybackResourceClassifier.Classification classification,
            PlaybackAutoContext.Protocol protocol,
            long nowElapsedMs) {
        if (classification == null || !classification.actualManifest()) {
            return Reason.MANIFEST_UNKNOWN;
        }
        PlaybackAutoContext.ManifestKind kind = classification.manifest().kind();
        boolean compatible = protocol == PlaybackAutoContext.Protocol.HLS
                ? kind == PlaybackAutoContext.ManifestKind.HLS_MEDIA
                : kind == PlaybackAutoContext.ManifestKind.DASH_STATIC
                || kind == PlaybackAutoContext.ManifestKind.DASH_DYNAMIC;
        if (!compatible) return Reason.MANIFEST_NOT_MEDIA;
        PlaybackAutoContext.StreamKind stream = classification.streamKind();
        if (stream == PlaybackAutoContext.StreamKind.UNKNOWN) {
            return Reason.MANIFEST_UNKNOWN;
        }
        if ((stream == PlaybackAutoContext.StreamKind.LIVE
                || stream == PlaybackAutoContext.StreamKind.LOW_LATENCY_LIVE)
                && isStale(classification, nowElapsedMs)) {
            return Reason.MANIFEST_STALE;
        }
        return null;
    }

    private static boolean isStale(
            PlaybackResourceClassifier.Classification classification,
            long nowElapsedMs) {
        long observedAt = classification.observedAtElapsedMs();
        if (observedAt < 0) return false;
        long now = Math.max(0, nowElapsedMs);
        if (now < observedAt) return true;
        return now - observedAt >= PlaybackResourceClassifier.manifestTtlMs(
                classification.manifest());
    }

    private static long liveTargetOffsetMs(
            PlaybackAutoContext.StreamKind stream,
            PlaybackAutoContext.ManifestFacts manifest) {
        if (manifest == null) return C.TIME_UNSET;
        Long holdBack = positive(manifest.holdBackMs());
        if (holdBack != null) return holdBack;
        if (stream == PlaybackAutoContext.StreamKind.LOW_LATENCY_LIVE) {
            Long part = positive(manifest.partDurationMs());
            if (part != null) return multiplySaturated(part, 3);
        }
        Long target = positive(manifest.targetDurationMs());
        return target == null ? C.TIME_UNSET : multiplySaturated(target, 3);
    }

    private static Long positive(Long value) {
        return value == null || value <= 0 ? null : value;
    }

    private static long multiplySaturated(long value, long multiplier) {
        if (value <= 0 || multiplier <= 0) return C.TIME_UNSET;
        return value > Long.MAX_VALUE / multiplier
                ? Long.MAX_VALUE : value * multiplier;
    }

    public record Decision(
            PlaybackAutoContext.Protocol protocol,
            PlaybackAutoContext.StreamKind streamKind,
            boolean segmented,
            boolean authoritative,
            boolean live,
            boolean vod,
            boolean dynamic,
            boolean seekable,
            long targetOffsetMs,
            TimelineSnapshot timelineSnapshot,
            Reason reason) {

        public Decision {
            protocol = protocol == null
                    ? PlaybackAutoContext.Protocol.UNKNOWN : protocol;
            streamKind = streamKind == null
                    ? PlaybackAutoContext.StreamKind.UNKNOWN : streamKind;
            if (targetOffsetMs < 0 && targetOffsetMs != C.TIME_UNSET) {
                targetOffsetMs = C.TIME_UNSET;
            }
            reason = reason == null ? Reason.MANIFEST_UNKNOWN : reason;
        }
    }

    /** URL-free value object used as the Media3 timeline manifest identity. */
    public record TimelineSnapshot(
            PlaybackAutoContext.Protocol protocol,
            PlaybackAutoContext.StreamKind streamKind,
            PlaybackAutoContext.ManifestFacts manifest,
            boolean actualManifest,
            long observedAtElapsedMs) {

        public TimelineSnapshot {
            protocol = protocol == null
                    ? PlaybackAutoContext.Protocol.UNKNOWN : protocol;
            streamKind = streamKind == null
                    ? PlaybackAutoContext.StreamKind.UNKNOWN : streamKind;
            manifest = manifest == null
                    ? PlaybackAutoContext.ManifestFacts.unknown() : manifest;
            observedAtElapsedMs = Math.max(-1, observedAtElapsedMs);
        }

        private static TimelineSnapshot from(
                PlaybackResourceClassifier.Classification classification) {
            if (classification == null) {
                return new TimelineSnapshot(
                        PlaybackAutoContext.Protocol.UNKNOWN,
                        PlaybackAutoContext.StreamKind.UNKNOWN,
                        PlaybackAutoContext.ManifestFacts.unknown(),
                        false,
                        -1);
            }
            return new TimelineSnapshot(
                    classification.protocol(),
                    classification.streamKind(),
                    classification.manifest(),
                    classification.actualManifest(),
                    classification.observedAtElapsedMs());
        }
    }

    public enum Reason {
        MANIFEST_VOD("manifest-vod"),
        MANIFEST_LIVE("manifest-live"),
        MANIFEST_LOW_LATENCY_LIVE("manifest-ll-live"),
        MANIFEST_UNKNOWN("manifest-unknown"),
        MANIFEST_NOT_MEDIA("manifest-not-media"),
        MANIFEST_STALE("manifest-stale"),
        CANDIDATE_SHORT_WINDOW_LIVE("candidate-short-window-live"),
        LEGACY_DURATION_LIVE("legacy-duration-live"),
        LEGACY_DURATION_VOD("legacy-duration-vod"),
        LEGACY_DURATION_AMBIGUOUS("legacy-duration-ambiguous");

        private final String label;

        Reason(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }
}
