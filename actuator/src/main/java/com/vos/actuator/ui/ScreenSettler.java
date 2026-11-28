package com.vos.actuator.ui;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Event-driven {@code screen.settled} / {@code screen.loading} quiescence tracker (decision 28,
 * §3.10, M3-SETTLE-01). Replaces fixed sleeps across the computer-use loop and eval harness.
 *
 * <ul>
 *   <li>A screen is {@link State#SETTLED} once no non-moving tree event has arrived for
 *       {@link #QUIET_WINDOW_MS} (default 300 ms, §9 Q28) AND no busy indicator is active.
 *   <li>A region (video {@code SurfaceView}, live map, animated ad) that keeps emitting content
 *       changes for longer than {@link #ALWAYS_MOVING_MS} (default 3 s, §9 Q28) is tagged
 *       <em>always moving</em> and ignored for quiescence so playback never blocks settling.
 *   <li>A visible busy indicator ({@code ProgressBar}, spinner, loading WebView) holds the screen
 *       in {@link State#LOADING}; after {@link #LOADING_NOTICE_MS} (10 s) it reports
 *       {@link State#STILL_LOADING}, and after {@link #LOADING_TIMEOUT_MS} (30 s) it reports
 *       {@link State#LOADING_TIMEOUT}.
 * </ul>
 *
 * <p>Thread-safe, pure JVM.
 */
public final class ScreenSettler {
    public static final long QUIET_WINDOW_MS = 300L;
    public static final long ALWAYS_MOVING_MS = 3_000L;
    public static final long LOADING_NOTICE_MS = 10_000L;
    public static final long LOADING_TIMEOUT_MS = 30_000L;

    public enum State { LOADING, STILL_LOADING, LOADING_TIMEOUT, SETTLED }

    private final long quietWindowMs;
    private final long alwaysMovingMs;
    private final long loadingNoticeMs;
    private final long loadingTimeoutMs;

    private String currentPackage = "";
    private long lastMeaningfulEventMs;
    private long loadingSinceMs;
    private boolean busyIndicator;
    private long treeGen = 1;
    /** Region key → first timestamp it started continuously changing without a quiet gap. */
    private final Map<String, Long> regionMovingSince = new HashMap<>();
    private final Set<String> alwaysMovingRegions = new HashSet<>();

    public ScreenSettler(long startUptimeMs) {
        this(startUptimeMs, QUIET_WINDOW_MS, ALWAYS_MOVING_MS, LOADING_NOTICE_MS, LOADING_TIMEOUT_MS);
    }

    public ScreenSettler(long startUptimeMs, long quietWindowMs, long alwaysMovingMs,
            long loadingNoticeMs, long loadingTimeoutMs) {
        this.quietWindowMs = quietWindowMs;
        this.alwaysMovingMs = alwaysMovingMs;
        this.loadingNoticeMs = loadingNoticeMs;
        this.loadingTimeoutMs = loadingTimeoutMs;
        this.lastMeaningfulEventMs = startUptimeMs;
        this.loadingSinceMs = startUptimeMs;
    }

    /** Records a window-state transition (new activity/dialog/app); clears always-moving tags. */
    public synchronized void onWindowStateChanged(String pkg, long uptimeMs) {
        String p = pkg == null ? "" : pkg;
        if (!p.equals(currentPackage)) {
            currentPackage = p;
            regionMovingSince.clear();
            alwaysMovingRegions.clear();
        }
        treeGen++;
        lastMeaningfulEventMs = uptimeMs;
        loadingSinceMs = uptimeMs;
    }

    /**
     * Records a content-change event inside {@code regionKey} (e.g. a node bounds/id key). Regions
     * that keep firing past {@link #alwaysMovingMs} are tagged always-moving and stop resetting
     * quiescence.
     */
    public synchronized void onContentChanged(String pkg, String regionKey, long uptimeMs) {
        String p = pkg == null ? "" : pkg;
        if (!p.isEmpty() && !p.equals(currentPackage)) {
            onWindowStateChanged(p, uptimeMs);
            return;
        }
        if (regionKey != null && !regionKey.isEmpty()) {
            if (alwaysMovingRegions.contains(regionKey)) {
                return; // known video/map/animation region: does not block settle
            }
            Long since = regionMovingSince.get(regionKey);
            if (since == null) {
                regionMovingSince.put(regionKey, uptimeMs);
            } else if (uptimeMs - since >= alwaysMovingMs) {
                alwaysMovingRegions.add(regionKey);
                return;
            }
        }
        treeGen++;
        lastMeaningfulEventMs = uptimeMs;
    }

    /** Updates whether a busy indicator ({@code ProgressBar}/spinner/loading WebView) is visible. */
    public synchronized void setBusyIndicator(boolean busy, long uptimeMs) {
        if (busy && !this.busyIndicator) {
            loadingSinceMs = uptimeMs;
        }
        this.busyIndicator = busy;
        if (!busy) {
            lastMeaningfulEventMs = Math.max(lastMeaningfulEventMs, uptimeMs - quietWindowMs);
        }
    }

    /** Explicitly tags a known video/map region (e.g. SurfaceView/TextureView) as always moving. */
    public synchronized void markAlwaysMoving(String regionKey) {
        if (regionKey != null && !regionKey.isEmpty()) {
            alwaysMovingRegions.add(regionKey);
        }
    }

    public synchronized State state(long nowUptimeMs) {
        if (busyIndicator) {
            long elapsed = nowUptimeMs - loadingSinceMs;
            if (elapsed >= loadingTimeoutMs) {
                return State.LOADING_TIMEOUT;
            }
            if (elapsed >= loadingNoticeMs) {
                return State.STILL_LOADING;
            }
            return State.LOADING;
        }
        if (nowUptimeMs - lastMeaningfulEventMs >= quietWindowMs) {
            return State.SETTLED;
        }
        long elapsed = nowUptimeMs - loadingSinceMs;
        if (elapsed >= loadingTimeoutMs) {
            return State.LOADING_TIMEOUT;
        }
        if (elapsed >= loadingNoticeMs) {
            return State.STILL_LOADING;
        }
        return State.LOADING;
    }

    public synchronized long treeGeneration() {
        return treeGen;
    }

    public synchronized Set<String> alwaysMovingRegions() {
        return Set.copyOf(alwaysMovingRegions);
    }
}
