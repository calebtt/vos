package com.vos.actuator.screen;

import com.vos.actuator.FastTools;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Actuator-owned screen power, keep-awake, brightness, auto-brightness, and screen-off timeout
 * controller (Shell Contract row 22, #59, M2-SCREEN-01 #60).
 *
 * <p>Security &amp; oracle invariants:
 * <ul>
 *   <li><b>Locked wake never unlocks (decision 2):</b> waking a locked screen shows only the lock
 *       screen / allowed glance surfaces and verifies the keyguard stayed locked afterward.</li>
 *   <li><b>Oracle over confession (P3):</b> every mutation reads back the live platform state and
 *       returns {@link FastTools.Status#VERIFIED} only when the readback confirms the effect.</li>
 *   <li><b>Auto-revert:</b> temporary brightness boosts ("max brightness for a minute") and
 *       keep-awake sessions ("keep it on while I cook") schedule automatic reversion via
 *       {@link RevertScheduler} (row 23 {@code timer.internal}). Overlapping boosts preserve the
 *       original pre-boost baseline.</li>
 *   <li><b>Undoable state capture:</b> every brightness, auto-brightness, and timeout mutation
 *       captures {@link PreviousState} before mutating so "undo that" can restore exact prior
 *       values.</li>
 *   <li><b>Fail-closed audit:</b> all mutating requests check {@link FastTools.AuditGate} before
 *       touching device state; auto-revert safety cleanups always run even if audit is degraded so
 *       temporary boosts/keep-awake never get stuck on.</li>
 * </ul>
 */
public final class ScreenControl {
    public static final int MIN_BRIGHTNESS = 0;
    public static final int MAX_BRIGHTNESS = 255;
    public static final int BRIGHTNESS_TOLERANCE = 2;

    public static final long MIN_TIMEOUT_MS = 15_000L;
    public static final long MAX_TIMEOUT_MS = 30L * 60_000L;

    public static final long MIN_TEMPORARY_DURATION_MS = 5_000L;
    public static final long MAX_BOOST_DURATION_MS = 60L * 60_000L;
    public static final long DEFAULT_KEEP_AWAKE_MS = 30L * 60_000L;
    public static final long MAX_KEEP_AWAKE_MS = 4L * 3_600_000L;

    /** Android platform seam (PowerManager, KeyguardManager, AccessibilityService, Settings.System). */
    public interface Platform {
        boolean isInteractive();

        boolean isKeyguardLocked();

        /** Wakes the screen without unlocking (full-screen turnScreenOn activity or wake lock). */
        boolean wakeScreen();

        /** Puts the screen to sleep ({@code AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN}). */
        boolean sleepViaAccessibilityLock();

        boolean setKeepAwake(boolean enabled);

        boolean isKeepAwakeActive();

        /** Current manual brightness (0..255), or -1 if unreadable. */
        int getBrightness();

        /** Current auto-brightness mode, or null if unreadable. */
        Boolean isAutoBrightness();

        /** Writes manual brightness (0..255); throws SecurityException if WRITE_SETTINGS missing. */
        boolean setBrightness(int level);

        /** Writes SCREEN_BRIGHTNESS_MODE; throws SecurityException if WRITE_SETTINGS missing. */
        boolean setAutoBrightness(boolean enabled);

        /** Current SCREEN_OFF_TIMEOUT in ms, or -1 if unreadable. */
        long getScreenOffTimeoutMs();

        /** Writes SCREEN_OFF_TIMEOUT in ms; throws SecurityException if WRITE_SETTINGS missing. */
        boolean setScreenOffTimeoutMs(long timeoutMs);
    }

    /** Row 23 ({@code timer.internal} / auto-revert) scheduling seam. */
    public interface RevertScheduler {
        void scheduleRevert(String token, long delayMs, Runnable onExpire);

        void cancelRevert(String token);

        RevertScheduler NOOP = new RevertScheduler() {
            @Override public void scheduleRevert(String token, long delayMs, Runnable onExpire) { }
            @Override public void cancelRevert(String token) { }
        };
    }

    /** Snapshot of the state captured BEFORE a reversible mutation, for "undo that" (#155). */
    public record PreviousState(
            Boolean autoBrightness,
            Integer brightnessLevel,
            Long screenOffTimeoutMs) { }

    public record Outcome(
            FastTools.Status status,
            String detail,
            PreviousState previousState,
            String revertToken) { }

    private final Platform platform;
    private final RevertScheduler revertScheduler;
    private final FastTools.AuditGate auditGate;
    private final Consumer<Map<String, Object>> audit;

    private String activeKeepAwakeToken;
    private String activeBoostToken;
    private PreviousState boostBaseline;

    public ScreenControl(
            Platform platform,
            RevertScheduler revertScheduler,
            FastTools.AuditGate auditGate,
            Consumer<Map<String, Object>> audit) {
        this.platform = Objects.requireNonNull(platform, "platform");
        this.revertScheduler = revertScheduler == null ? RevertScheduler.NOOP : revertScheduler;
        this.auditGate = Objects.requireNonNull(auditGate, "auditGate");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Wakes the screen ("turn the screen on"). Decision 2: waking NEVER unlocks a locked phone.
     * Verifies interactive state via readback AND confirms keyguard stayed locked if it was locked.
     */
    public synchronized Outcome wake(String turnId) {
        if (!auditGate.writable()) {
            return auditDenied(turnId, "screen.wake", "audit_unavailable");
        }
        boolean wasLocked = platform.isKeyguardLocked();
        boolean sent = platform.wakeScreen();
        if (!sent) {
            return auditOutcome(turnId, "screen.wake", FastTools.Status.FAILED, "wake refused", null, null);
        }
        boolean nowLocked = platform.isKeyguardLocked();
        if (wasLocked && !nowLocked) {
            // Invariant violation: waking a locked screen must never unlock it.
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", "screen.locked_wake_violation");
            line.put("turnId", clip(turnId));
            audit.accept(line);
            return new Outcome(FastTools.Status.FAILED, "locked wake must never unlock the device", null, null);
        }
        boolean interactive = platform.isInteractive();
        FastTools.Status st = interactive ? FastTools.Status.VERIFIED : FastTools.Status.UNVERIFIED;
        String detail = interactive
                ? (wasLocked ? "screen awake (remained locked)" : "screen awake")
                : "wake sent but interactive readback is false";
        return auditOutcome(turnId, "screen.wake", st, detail, null, null);
    }

    /**
     * Puts the screen to sleep via {@code GLOBAL_ACTION_LOCK_SCREEN} ("screen off"), releasing any
     * active keep-awake session first.
     */
    public synchronized Outcome sleep(String turnId) {
        if (!auditGate.writable()) {
            return auditDenied(turnId, "screen.sleep", "audit_unavailable");
        }
        releaseKeepAwakeInternal(turnId, "sleep_requested");
        boolean sent = platform.sleepViaAccessibilityLock();
        if (!sent) {
            return auditOutcome(turnId, "screen.sleep", FastTools.Status.FAILED,
                    "accessibility lock action refused", null, null);
        }
        boolean stillOn = platform.isInteractive();
        FastTools.Status st = !stillOn ? FastTools.Status.VERIFIED : FastTools.Status.UNVERIFIED;
        return auditOutcome(turnId, "screen.sleep", st,
                !stillOn ? "screen off" : "sleep sent but screen still interactive", null, null);
    }

    /**
     * Keeps the screen awake for a task ("keep it on while I cook"). Refused while locked; always
     * bounded with an automatic revert timer so it cannot stay on indefinitely.
     */
    public synchronized Outcome keepAwake(String turnId, long durationMs, String reason) {
        if (!auditGate.writable()) {
            return auditDenied(turnId, "screen.keep_awake", "audit_unavailable");
        }
        if (platform.isKeyguardLocked()) {
            return auditOutcome(turnId, "screen.keep_awake", FastTools.Status.FAILED,
                    "refused: keep-awake requires an unlocked phone", null, null);
        }
        long dur = durationMs <= 0L ? DEFAULT_KEEP_AWAKE_MS : durationMs;
        if (dur < MIN_TEMPORARY_DURATION_MS || dur > MAX_KEEP_AWAKE_MS) {
            return auditOutcome(turnId, "screen.keep_awake", FastTools.Status.FAILED,
                    "duration out of range (" + MIN_TEMPORARY_DURATION_MS + ".." + MAX_KEEP_AWAKE_MS + " ms)",
                    null, null);
        }
        if (!platform.setKeepAwake(true)) {
            return auditOutcome(turnId, "screen.keep_awake", FastTools.Status.FAILED,
                    "keep-awake refused by platform", null, null);
        }
        if (activeKeepAwakeToken != null) {
            revertScheduler.cancelRevert(activeKeepAwakeToken);
        }
        String token = "ka_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        activeKeepAwakeToken = token;
        revertScheduler.scheduleRevert(token, dur, () -> onKeepAwakeExpired(token));

        boolean verified = platform.isKeepAwakeActive();
        FastTools.Status st = verified ? FastTools.Status.VERIFIED : FastTools.Status.UNVERIFIED;
        return auditOutcome(turnId, "screen.keep_awake", st,
                verified ? "keep-awake active for " + dur + " ms (" + clip(reason) + ")"
                        : "keep-awake requested but readback false",
                null, token);
    }

    /** Releases any active keep-awake session (at task end or explicit owner request). */
    public synchronized Outcome releaseKeepAwake(String turnId, String reason) {
        boolean released = releaseKeepAwakeInternal(turnId, reason);
        boolean stillActive = platform.isKeepAwakeActive();
        FastTools.Status st = (released && !stillActive) ? FastTools.Status.VERIFIED : FastTools.Status.UNVERIFIED;
        return new Outcome(st, !stillActive ? "keep-awake released" : "keep-awake still active", null, null);
    }

    /**
     * Sets manual brightness by percentage (0..100). If {@code temporaryDurationMs > 0} (e.g.
     * "max brightness for a minute"), schedules an auto-revert back to the pre-boost auto/manual
     * brightness baseline.
     */
    public synchronized Outcome setBrightnessPercent(String turnId, int percent, long temporaryDurationMs) {
        if (!auditGate.writable()) {
            return auditDenied(turnId, "screen.brightness", "audit_unavailable");
        }
        if (percent < 0 || percent > 100) {
            return auditOutcome(turnId, "screen.brightness", FastTools.Status.FAILED,
                    "percent must be 0..100", null, null);
        }
        if (temporaryDurationMs < 0L || (temporaryDurationMs > 0L
                && (temporaryDurationMs < MIN_TEMPORARY_DURATION_MS || temporaryDurationMs > MAX_BOOST_DURATION_MS))) {
            return auditOutcome(turnId, "screen.brightness", FastTools.Status.FAILED,
                    "temporary duration out of range", null, null);
        }

        Boolean prevAuto = platform.isAutoBrightness();
        int prevLevel = platform.getBrightness();
        PreviousState prev = new PreviousState(prevAuto, prevLevel >= 0 ? prevLevel : null, null);

        int targetLevel = Math.round((percent / 100.0f) * MAX_BRIGHTNESS);
        try {
            if (Boolean.TRUE.equals(prevAuto) && !platform.setAutoBrightness(false)) {
                return auditOutcome(turnId, "screen.brightness", FastTools.Status.FAILED,
                        "could not disable auto-brightness", prev, null);
            }
            if (!platform.setBrightness(targetLevel)) {
                return auditOutcome(turnId, "screen.brightness", FastTools.Status.FAILED,
                        "brightness write refused", prev, null);
            }
        } catch (SecurityException e) {
            return auditOutcome(turnId, "screen.brightness", FastTools.Status.FAILED,
                    "WRITE_SETTINGS permission missing", prev, null);
        }

        String token = null;
        if (temporaryDurationMs > 0L) {
            // Preserve the ORIGINAL pre-boost baseline if another temporary boost is already active.
            if (boostBaseline == null) {
                boostBaseline = prev;
            }
            if (activeBoostToken != null) {
                revertScheduler.cancelRevert(activeBoostToken);
            }
            token = "br_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            activeBoostToken = token;
            final String scheduledToken = token;
            revertScheduler.scheduleRevert(scheduledToken, temporaryDurationMs,
                    () -> onTemporaryBoostExpired(scheduledToken));
        } else {
            // Permanent change cancels any pending temporary boost revert.
            cancelActiveBoostLocked();
        }

        int readback = platform.getBrightness();
        Boolean readAuto = platform.isAutoBrightness();
        boolean verified = readback >= 0
                && Math.abs(readback - targetLevel) <= BRIGHTNESS_TOLERANCE
                && !Boolean.TRUE.equals(readAuto);
        FastTools.Status st = verified ? FastTools.Status.VERIFIED
                : (readback < 0 ? FastTools.Status.UNVERIFIED : FastTools.Status.FAILED);
        String detail = verified
                ? "brightness set to " + percent + "% (" + readback + "/255)"
                : "brightness readback mismatch (wanted " + targetLevel + ", got " + readback + ")";
        return auditOutcome(turnId, "screen.brightness", st, detail, prev, token);
    }

    /** Turns auto-brightness on or off with readback verification. */
    public synchronized Outcome setAutoBrightness(String turnId, boolean enabled) {
        if (!auditGate.writable()) {
            return auditDenied(turnId, "screen.auto_brightness", "audit_unavailable");
        }
        Boolean prevAuto = platform.isAutoBrightness();
        int prevLevel = platform.getBrightness();
        PreviousState prev = new PreviousState(prevAuto, prevLevel >= 0 ? prevLevel : null, null);

        cancelActiveBoostLocked();
        try {
            if (!platform.setAutoBrightness(enabled)) {
                return auditOutcome(turnId, "screen.auto_brightness", FastTools.Status.FAILED,
                        "auto-brightness write refused", prev, null);
            }
        } catch (SecurityException e) {
            return auditOutcome(turnId, "screen.auto_brightness", FastTools.Status.FAILED,
                    "WRITE_SETTINGS permission missing", prev, null);
        }

        Boolean readAuto = platform.isAutoBrightness();
        FastTools.Status st;
        if (readAuto == null) {
            st = FastTools.Status.UNVERIFIED;
        } else if (readAuto == enabled) {
            st = FastTools.Status.VERIFIED;
        } else {
            st = FastTools.Status.FAILED;
        }
        return auditOutcome(turnId, "screen.auto_brightness", st,
                "auto-brightness " + (enabled ? "on" : "off"), prev, null);
    }

    /** Sets screen-off timeout (15 s .. 30 min) with readback verification. */
    public synchronized Outcome setScreenTimeoutMs(String turnId, long timeoutMs) {
        if (!auditGate.writable()) {
            return auditDenied(turnId, "screen.timeout", "audit_unavailable");
        }
        if (timeoutMs < MIN_TIMEOUT_MS || timeoutMs > MAX_TIMEOUT_MS) {
            return auditOutcome(turnId, "screen.timeout", FastTools.Status.FAILED,
                    "timeout must be " + MIN_TIMEOUT_MS + ".." + MAX_TIMEOUT_MS + " ms", null, null);
        }
        long prevTimeout = platform.getScreenOffTimeoutMs();
        PreviousState prev = new PreviousState(null, null, prevTimeout > 0 ? prevTimeout : null);

        try {
            if (!platform.setScreenOffTimeoutMs(timeoutMs)) {
                return auditOutcome(turnId, "screen.timeout", FastTools.Status.FAILED,
                        "screen timeout write refused", prev, null);
            }
        } catch (SecurityException e) {
            return auditOutcome(turnId, "screen.timeout", FastTools.Status.FAILED,
                    "WRITE_SETTINGS permission missing", prev, null);
        }

        long readback = platform.getScreenOffTimeoutMs();
        FastTools.Status st;
        if (readback < 0) {
            st = FastTools.Status.UNVERIFIED;
        } else if (readback == timeoutMs) {
            st = FastTools.Status.VERIFIED;
        } else {
            st = FastTools.Status.FAILED;
        }
        return auditOutcome(turnId, "screen.timeout", st,
                "screen timeout set to " + timeoutMs + " ms (readback=" + readback + ")", prev, null);
    }

    /** Restores a previously captured {@link PreviousState} (used by "undo that"). */
    public synchronized Outcome restorePrevious(String turnId, PreviousState previous) {
        if (previous == null) {
            return new Outcome(FastTools.Status.FAILED, "nothing to restore", null, null);
        }
        if (!auditGate.writable()) {
            return auditDenied(turnId, "screen.restore", "audit_unavailable");
        }
        cancelActiveBoostLocked();
        return applyBaselineLocked(turnId, "screen.restore", previous);
    }

    /** Invoked by {@link RevertScheduler} when a temporary brightness boost expires (runs even in PAUSED). */
    public synchronized void onTemporaryBoostExpired(String token) {
        if (token == null || !token.equals(activeBoostToken) || boostBaseline == null) {
            return;
        }
        PreviousState baseline = boostBaseline;
        activeBoostToken = null;
        boostBaseline = null;
        applyBaselineLocked("auto_revert:" + token, "screen.boost_reverted", baseline);
    }

    /** Invoked by {@link RevertScheduler} when a keep-awake session expires (runs even in PAUSED). */
    public synchronized void onKeepAwakeExpired(String token) {
        if (token == null || !token.equals(activeKeepAwakeToken)) {
            return;
        }
        releaseKeepAwakeInternal("auto_revert:" + token, "timer_expired");
    }

    private Outcome applyBaselineLocked(String turnId, String event, PreviousState baseline) {
        boolean allOk = true;
        try {
            if (baseline.brightnessLevel() != null) {
                allOk &= platform.setBrightness(baseline.brightnessLevel());
            }
            if (baseline.autoBrightness() != null) {
                allOk &= platform.setAutoBrightness(baseline.autoBrightness());
            }
            if (baseline.screenOffTimeoutMs() != null) {
                allOk &= platform.setScreenOffTimeoutMs(baseline.screenOffTimeoutMs());
            }
        } catch (SecurityException e) {
            return auditOutcome(turnId, event, FastTools.Status.FAILED, "restore permission denied", null, null);
        }
        if (!allOk) {
            return auditOutcome(turnId, event, FastTools.Status.FAILED, "restore write refused", null, null);
        }
        boolean verified = true;
        if (baseline.autoBrightness() != null) {
            Boolean ra = platform.isAutoBrightness();
            verified &= (ra != null && ra.equals(baseline.autoBrightness()));
        }
        if (baseline.brightnessLevel() != null && !Boolean.TRUE.equals(baseline.autoBrightness())) {
            int rl = platform.getBrightness();
            verified &= (rl >= 0 && Math.abs(rl - baseline.brightnessLevel()) <= BRIGHTNESS_TOLERANCE);
        }
        if (baseline.screenOffTimeoutMs() != null) {
            long rt = platform.getScreenOffTimeoutMs();
            verified &= (rt == baseline.screenOffTimeoutMs());
        }
        FastTools.Status st = verified ? FastTools.Status.VERIFIED : FastTools.Status.FAILED;
        return auditOutcome(turnId, event, st, verified ? "previous screen state restored" : "restore readback mismatch", null, null);
    }

    private boolean releaseKeepAwakeInternal(String turnId, String reason) {
        if (activeKeepAwakeToken != null) {
            revertScheduler.cancelRevert(activeKeepAwakeToken);
            activeKeepAwakeToken = null;
        }
        boolean ok = platform.setKeepAwake(false);
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "screen.keep_awake_released");
        line.put("turnId", clip(turnId));
        line.put("reason", clip(reason));
        line.put("ok", ok);
        audit.accept(line);
        return ok;
    }

    private void cancelActiveBoostLocked() {
        if (activeBoostToken != null) {
            revertScheduler.cancelRevert(activeBoostToken);
            activeBoostToken = null;
        }
        boostBaseline = null;
    }

    private Outcome auditDenied(String turnId, String action, String reason) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", action + ".refused");
        line.put("turnId", clip(turnId));
        line.put("reason", reason);
        audit.accept(line);
        return new Outcome(FastTools.Status.FAILED, "refused: " + reason, null, null);
    }

    private Outcome auditOutcome(
            String turnId, String action, FastTools.Status status, String detail,
            PreviousState prev, String revertToken) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", action);
        line.put("turnId", clip(turnId));
        line.put("status", status.name());
        line.put("detail", clip(detail));
        if (revertToken != null) {
            line.put("revert_token", revertToken);
        }
        audit.accept(line);
        return new Outcome(status, detail, prev, revertToken);
    }

    private static String clip(String s) {
        if (s == null) {
            return "";
        }
        String clean = s.replaceAll("[^\\x20-\\x7e]", "?");
        return clean.length() > 96 ? clean.substring(0, 96) : clean;
    }
}
