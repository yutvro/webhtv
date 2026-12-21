package com.fongmi.android.tv.player.exo;

import android.os.SystemClock;

import com.fongmi.android.tv.player.PlaybackAutoContext;
import com.fongmi.android.tv.player.PlaybackAutoContextStore;

/**
 * Best-known live/VOD signal for the current playback session, read from the
 * automatic playback context (manifest classification published by
 * PlayerManager / the byte-position data source). This is a hint only:
 * explicit playlist markers always win over it, and a new session resets it,
 * so a stale live hint cannot leak into the next VOD item. PlaySpec carries
 * no live flag, so this plus playlist-head markers and the known-live URI
 * memory in {@link ExoAdPlaylistDataSource} are the available live paths.
 */
final class ExoLiveSignal {

    enum Kind {
        UNKNOWN,
        LIVE,
        LOW_LATENCY_LIVE,
        VOD
    }

    private ExoLiveSignal() {
    }

    static Kind current() {
        try {
            PlaybackAutoContext context = PlaybackAutoContextStore.process().snapshot();
            if (context == null || context.session() == null || !context.session().active()) {
                return Kind.UNKNOWN;
            }
            PlaybackAutoContext.Fact<PlaybackAutoContext.StreamKind> fact =
                    context.resource().streamKind();
            if (fact == null || !fact.isUsable(SystemClock.elapsedRealtime())) {
                return Kind.UNKNOWN;
            }
            return switch (fact.value()) {
                case LIVE -> Kind.LIVE;
                case LOW_LATENCY_LIVE -> Kind.LOW_LATENCY_LIVE;
                case VOD -> Kind.VOD;
                default -> Kind.UNKNOWN;
            };
        } catch (Throwable ignored) {
            return Kind.UNKNOWN;
        }
    }

    static boolean isLive(Kind kind) {
        return kind == Kind.LIVE || kind == Kind.LOW_LATENCY_LIVE;
    }
}
