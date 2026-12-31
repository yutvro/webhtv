package com.fongmi.android.tv.player;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.media3.common.Player;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.BuildConfig;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.download.DownloadCenter;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.crawler.SpiderDebug;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared live-playback guard for all three kernels (EXO/IJK/MPV), driven
 * from PlayerManager's player listener. It exists for the periodic
 * stall-play-stall cycle seen on TV and phone alike, which points at the
 * shared path (radio power state, competing downloads, shallow recovery)
 * rather than one engine:
 *
 * <ul>
 *   <li>While live is playing or buffering with playWhenReady, hold a
 *       Wi-Fi high-performance lock and a partial wake lock so the radio
 *       and CPU do not drop into power-save between segments. Released
 *       on pause, end, stop, release, or when playback stops being
 *       live. Permissions (WAKE_LOCK / CHANGE_WIFI_STATE) already exist.</li>
 *   <li>Pause downloads that are actively downloading/queued for the
 *       duration of live playback and resume exactly those on exit, so a
 *       background download cannot starve the live segments. Downloads
 *       the user paused themselves are never touched; an item the user
 *       manually resumes during live is left running.</li>
 *   <li>Log every buffering episode (cycle number, interval since the
 *       previous episode, READY time played before the stall, duration,
 *       buffered duration, engine, channel host, whether the watchdog
 *       was armed and whether it fired) under Debug, so the next device
 *       round can tell a fixed period (power/timer), state flapping
 *       that keeps cancelling the watchdog, and a watchdog reload cycle
 *       apart. Buffering on an item the engine does not report as live
 *       logs once per item, so a missing live classification is visible
 *       instead of looking like a clean log.</li>
 *   <li>If one rebuffer episode lasts {@link #WATCHDOG_MS}, ask the
 *       listener to re-fetch the channel URL once (throttled), instead
 *       of waiting forever on a dead connection/token.</li>
 * </ul>
 *
 * All entry points are called on the main thread (player listener).
 */
final class LivePlaybackGuard {

    interface WatchdogListener {
        /** @return true if the channel URL re-fetch was started. */
        boolean onLiveBufferingWatchdog();
    }

    private static final long WATCHDOG_MS = 20_000;
    private static final long WATCHDOG_MIN_INTERVAL_MS = 60_000;

    private final WatchdogListener listener;
    private final Runnable watchdogRunnable = this::onWatchdogFired;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private boolean active;
    private boolean downloadsHeld;
    private final List<String> heldDownloadIds = new ArrayList<>();

    private boolean buffering;
    private boolean seenReady;
    private int cycle;
    private long bufferingStartedAtMs;
    private long lastBufferingStartedAtMs;
    private long lastWatchdogAtMs;
    private int prevState = Player.STATE_IDLE;
    private long readySinceMs;
    private long playedBeforeMs = -1;
    private boolean watchdogFiredThisEpisode;
    private boolean loggedNotLive;
    private String engineName = "";
    private String host = "";

    LivePlaybackGuard(WatchdogListener listener) {
        this.listener = listener;
    }

    /** New item/channel: episode history and the rebuffer gate reset. */
    void onNewItem() {
        endBufferingEpisode("new-item", 0);
        seenReady = false;
        cycle = 0;
        lastBufferingStartedAtMs = 0;
        prevState = Player.STATE_IDLE;
        readySinceMs = 0;
        playedBeforeMs = -1;
        loggedNotLive = false;
    }

    void update(int state, boolean live, boolean playWhenReady,
                String engine, String url, long bufferedMs) {
        engineName = engine == null ? "" : engine;
        host = hostOf(url);
        boolean nowActive = live && playWhenReady
                && (state == Player.STATE_BUFFERING || state == Player.STATE_READY);
        if (nowActive != active) {
            active = nowActive;
            if (active) {
                acquireLocks();
                holdDownloads();
            } else {
                releaseLocks();
                resumeDownloads();
            }
        }
        if (state == Player.STATE_READY) {
            seenReady = true;
            if (prevState != Player.STATE_READY) {
                readySinceMs = SystemClock.elapsedRealtime();
            }
        }
        prevState = state;
        if (!live && state == Player.STATE_BUFFERING && playWhenReady && !loggedNotLive) {
            // One line per item: buffering the guard cannot see because the
            // engine does not report live (token/script live addresses are
            // the usual suspects). Without it, "no live-buffer lines" is
            // indistinguishable from Debug being off or playback being fine.
            loggedNotLive = true;
            if (SpiderDebug.isEnabled()) {
                SpiderDebug.log("live-buffer",
                        "event=buffering-not-live engine=%s host=%s guard=inactive",
                        engineName, host);
            }
        }
        if (live && state == Player.STATE_BUFFERING && playWhenReady) {
            startBufferingEpisode(bufferedMs);
        } else if (buffering) {
            endBufferingEpisode(stateName(state), bufferedMs);
        }
    }

    /** Pause/stop/release: drop locks, resume downloads, cancel watchdog. */
    void deactivate(String reason) {
        endBufferingEpisode(reason, 0);
        if (active) {
            active = false;
            releaseLocks();
            resumeDownloads();
        }
    }

    void release() {
        deactivate("release");
        seenReady = false;
        cycle = 0;
        lastBufferingStartedAtMs = 0;
        prevState = Player.STATE_IDLE;
        readySinceMs = 0;
        playedBeforeMs = -1;
        loggedNotLive = false;
    }

    private void startBufferingEpisode(long bufferedMs) {
        if (buffering) return;
        buffering = true;
        cycle++;
        long now = SystemClock.elapsedRealtime();
        long intervalMs = lastBufferingStartedAtMs == 0
                ? -1 : now - lastBufferingStartedAtMs;
        bufferingStartedAtMs = now;
        lastBufferingStartedAtMs = now;
        watchdogFiredThisEpisode = false;
        // How long READY actually played before this stall: a short
        // playedBeforeMs with a short intervalMs is state flapping (each
        // READY blip cancels the watchdog), a long one is a genuine
        // play-then-stall cycle. The two need different fixes.
        playedBeforeMs = seenReady && readySinceMs > 0
                ? Math.max(0, now - readySinceMs) : -1;
        if (SpiderDebug.isEnabled()) {
            SpiderDebug.log("live-buffer",
                    "event=start cycle=%d intervalMs=%d playedBeforeMs=%d bufferedMs=%d engine=%s host=%s rebuffer=%s watchdog=%s",
                    cycle, intervalMs, playedBeforeMs, Math.max(0, bufferedMs),
                    engineName, host, seenReady,
                    seenReady ? "armed" : "not-armed-startup");
        }
        // Only a rebuffer (playback had reached READY) arms the watchdog:
        // startup stalls already have per-engine prepare/first-frame
        // watchdogs, and double-reloading would fight them.
        if (seenReady) App.post(watchdogRunnable, WATCHDOG_MS);
    }

    private void endBufferingEpisode(String reason, long bufferedMs) {
        if (!buffering) return;
        buffering = false;
        App.removeCallbacks(watchdogRunnable);
        long durationMs = Math.max(0,
                SystemClock.elapsedRealtime() - bufferingStartedAtMs);
        if (SpiderDebug.isEnabled()) {
            SpiderDebug.log("live-buffer",
                    "event=end cycle=%d durationMs=%d playedBeforeMs=%d bufferedMs=%d engine=%s host=%s reason=%s watchdogFired=%s",
                    cycle, durationMs, playedBeforeMs, Math.max(0, bufferedMs),
                    engineName, host, reason, watchdogFiredThisEpisode);
        }
    }

    private void onWatchdogFired() {
        if (!buffering || !active) return;
        long now = SystemClock.elapsedRealtime();
        if (lastWatchdogAtMs != 0 && now - lastWatchdogAtMs < WATCHDOG_MIN_INTERVAL_MS) {
            // Re-arm for when the throttle expires: dropping the
            // watchdog here left a stall that outlived the throttle
            // with no recovery at all. endBufferingEpisode removes
            // the callback if playback recovers first.
            long delayMs = WATCHDOG_MIN_INTERVAL_MS - (now - lastWatchdogAtMs);
            if (SpiderDebug.isEnabled()) {
                SpiderDebug.log("live-buffer",
                        "event=watchdog-skipped cycle=%d engine=%s host=%s reason=throttled retryInMs=%d",
                        cycle, engineName, host, delayMs);
            }
            App.post(watchdogRunnable, delayMs);
            return;
        }
        watchdogFiredThisEpisode = true;
        boolean handled = listener != null && listener.onLiveBufferingWatchdog();
        if (SpiderDebug.isEnabled()) {
            SpiderDebug.log("live-buffer",
                    "event=watchdog cycle=%d bufferedForMs=%d engine=%s host=%s handled=%s",
                    cycle, now - bufferingStartedAtMs, engineName, host, handled);
        }
        if (handled) {
            lastWatchdogAtMs = now;
        } else if (buffering && active) {
            // No live screen handled it (e.g. callback not bound yet):
            // retry on the throttle cadence instead of giving up for
            // the rest of the episode. lastWatchdogAtMs is only
            // stamped on a handled reload, so a later handler is not
            // throttled by an attempt that did nothing.
            App.post(watchdogRunnable, WATCHDOG_MIN_INTERVAL_MS);
        }
    }

    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager powerManager = (PowerManager)
                        App.get().getSystemService(Context.POWER_SERVICE);
                if (powerManager != null) {
                    wakeLock = powerManager.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            BuildConfig.APPLICATION_ID + ":live");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Throwable e) {
            SpiderDebug.log("live-buffer", e);
        }
        try {
            if (wifiLock == null) {
                WifiManager wifiManager = (WifiManager) App.get()
                        .getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wifiManager != null) {
                    wifiLock = wifiManager.createWifiLock(
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                            BuildConfig.APPLICATION_ID + ":live");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Throwable e) {
            SpiderDebug.log("live-buffer", e);
        }
    }

    private void releaseLocks() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {
        }
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
    }

    private void holdDownloads() {
        if (downloadsHeld) return;
        downloadsHeld = true;
        Task.executeSerial(() -> {
            List<Download> activeItems = new ArrayList<>();
            for (Download item : DownloadCenter.getAll()) {
                if (item != null && item.isActive()) activeItems.add(item);
            }
            if (activeItems.isEmpty()) return;
            List<String> ids = new ArrayList<>();
            for (Download item : activeItems) ids.add(item.getId());
            int paused = DownloadCenter.pauseAll(activeItems);
            synchronized (heldDownloadIds) {
                heldDownloadIds.addAll(ids);
            }
            if (SpiderDebug.isEnabled()) {
                SpiderDebug.log("live-buffer",
                        "event=downloads-held count=%d", paused);
            }
        });
    }

    private void resumeDownloads() {
        if (!downloadsHeld) return;
        downloadsHeld = false;
        Task.executeSerial(() -> {
            List<String> ids;
            synchronized (heldDownloadIds) {
                ids = new ArrayList<>(heldDownloadIds);
                heldDownloadIds.clear();
            }
            int resumed = 0;
            for (String id : ids) {
                Download item = Download.find(id);
                // Only resume what is still paused: if the user already
                // resumed it manually during live, leave it alone.
                if (item != null && item.isPaused()) {
                    DownloadCenter.resume(id);
                    resumed++;
                }
            }
            if (SpiderDebug.isEnabled() && resumed > 0) {
                SpiderDebug.log("live-buffer",
                        "event=downloads-resumed count=%d", resumed);
            }
        });
    }

    private static String hostOf(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String stateName(int state) {
        return switch (state) {
            case Player.STATE_IDLE -> "idle";
            case Player.STATE_BUFFERING -> "buffering";
            case Player.STATE_READY -> "ready";
            case Player.STATE_ENDED -> "ended";
            default -> "state-" + state;
        };
    }
}
