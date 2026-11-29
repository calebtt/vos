package com.vos.actuator.sessionguard;

import com.vos.actuator.mode.AgentMode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Presence-held unlock lease (M4-UNL-01, #197, refs #4).
 *
 * <p>While VOS is actively working on a task for an owner who is verifiably present, the actuator
 * may hold the screen unlocked so the task is not interrupted by the normal screen timeout. The
 * lease is narrow by construction:
 *
 * <ul>
 *   <li>Only {@link AgentMode#FULL}. Quiet, Paused, and unknown modes refuse (fail closed).
 *   <li>Only when a task is active, owner presence is valid (headset worn or connected, or a recent
 *       physical touch), and the device is already unlocked. The lease never unlocks anything.
 *   <li>A single lease never lasts longer than {@link #MAX_LEASE_MS}. Once it expires the same task
 *       cannot re-acquire it; a fresh task (after {@link #onTaskFinished()}) is required.
 *   <li>Headset off, presence loss, task completion, a non-Full mode, or the ceiling releases the
 *       hold immediately and exactly once, returning the phone to its normal screen timeout.
 * </ul>
 *
 * <p>Every acquire, refusal, and release is audited. Thread-safe: all state transitions are
 * serialized on this instance.
 */
public final class UnlockPresenceLease {
    /** Hard ceiling on one lease: ten minutes. */
    public static final long MAX_LEASE_MS = 10 * 60 * 1000L;

    public static final String AUDIT_ACQUIRED = "unlock_lease.acquired";
    public static final String AUDIT_RELEASED = "unlock_lease.released";
    public static final String AUDIT_REFUSED = "unlock_lease.refused";

    /** Reason passed to {@link WakeLockHost#acquireHold(String)}. */
    public static final String HOLD_REASON = "vos_task_presence";

    public static final String REASON_HEADSET_OFF = "headset_off";
    public static final String REASON_PRESENCE_LOST = "presence_lost";
    public static final String REASON_TASK_FINISHED = "task_finished";
    public static final String REASON_MODE_CHANGED = "mode_changed";
    public static final String REASON_LEASE_TIMEOUT = "lease_timeout";
    public static final String REASON_DEVICE_LOCKED = "device_locked";
    public static final String REASON_CLOCK_SKEW = "clock_skew";

    /** Platform seam that actually keeps the screen on (implemented with a wake lock / window flag). */
    public interface WakeLockHost {
        void acquireHold(String reason);

        void releaseHold(String reason);
    }

    public enum Outcome {
        /** A new lease was acquired by this call. */
        ACQUIRED,
        /** The lease was already held and remains valid. */
        ALREADY_HELD,
        REFUSED_MODE_RESTRICTED,
        REFUSED_NO_ACTIVE_TASK,
        REFUSED_NO_PRESENCE,
        REFUSED_DEVICE_LOCKED,
        /** The current task already used up its lease ceiling. */
        REFUSED_LEASE_EXPIRED
    }

    private final WakeLockHost host;
    private final LongSupplier monotonicClockMs;
    private final Consumer<Map<String, Object>> audit;

    private boolean held;
    private long acquiredAtMs;
    /** Set when a lease hits the ceiling; cleared only by a task boundary. */
    private boolean expiredForCurrentTask;

    public UnlockPresenceLease(
            WakeLockHost host, LongSupplier monotonicClockMs, Consumer<Map<String, Object>> audit) {
        this.host = Objects.requireNonNull(host, "host");
        this.monotonicClockMs = Objects.requireNonNull(monotonicClockMs, "monotonicClockMs");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Asks for (or re-confirms) the unlock hold. When the conditions no longer hold and a lease is
     * active, the lease is released before the refusal is returned.
     *
     * @param taskActive         VOS is actively working on an owner task
     * @param ownerPresenceValid headset worn/connected or recent physical touch
     * @param deviceUnlocked     keyguard is already dismissed; this lease never unlocks
     * @param agentModeWire      {@link AgentMode} wire value; unknown values fail closed
     */
    public synchronized Outcome requestHold(
            boolean taskActive, boolean ownerPresenceValid, boolean deviceUnlocked, String agentModeWire) {
        checkExpiry();
        AgentMode mode = AgentMode.fromWire(agentModeWire);
        if (mode != AgentMode.FULL) {
            releaseIfHeld(REASON_MODE_CHANGED);
            return refuse(Outcome.REFUSED_MODE_RESTRICTED, mode == null ? "unknown" : mode.wireValue());
        }
        if (!taskActive) {
            releaseIfHeld(REASON_TASK_FINISHED);
            expiredForCurrentTask = false;
            return refuse(Outcome.REFUSED_NO_ACTIVE_TASK, mode.wireValue());
        }
        if (!ownerPresenceValid) {
            releaseIfHeld(REASON_PRESENCE_LOST);
            return refuse(Outcome.REFUSED_NO_PRESENCE, mode.wireValue());
        }
        if (!deviceUnlocked) {
            releaseIfHeld(REASON_DEVICE_LOCKED);
            return refuse(Outcome.REFUSED_DEVICE_LOCKED, mode.wireValue());
        }
        if (expiredForCurrentTask) {
            return refuse(Outcome.REFUSED_LEASE_EXPIRED, mode.wireValue());
        }
        if (held) {
            return Outcome.ALREADY_HELD;
        }
        long now = monotonicClockMs.getAsLong();
        host.acquireHold(HOLD_REASON);
        held = true;
        acquiredAtMs = now;
        Map<String, Object> fields = event(AUDIT_ACQUIRED);
        fields.put("max_lease_ms", MAX_LEASE_MS);
        audit.accept(fields);
        return Outcome.ACQUIRED;
    }

    /** Periodic check; releases the hold if the lease ceiling has been reached. Returns {@link #isHeld()}. */
    public synchronized boolean tick() {
        checkExpiry();
        return held;
    }

    public synchronized void onHeadsetOff() {
        releaseIfHeld(REASON_HEADSET_OFF);
    }

    public synchronized void onPresenceLost() {
        releaseIfHeld(REASON_PRESENCE_LOST);
    }

    /** Task boundary: releases the hold and lets the next task acquire a fresh lease. */
    public synchronized void onTaskFinished() {
        releaseIfHeld(REASON_TASK_FINISHED);
        expiredForCurrentTask = false;
    }

    /** Any mode other than {@link AgentMode#FULL} (including unknown values) releases the hold. */
    public synchronized void onModeChanged(String agentModeWire) {
        if (AgentMode.fromWire(agentModeWire) != AgentMode.FULL) {
            releaseIfHeld(REASON_MODE_CHANGED);
        }
    }

    /** Whether the hold is currently held, after applying the lease ceiling. */
    public synchronized boolean isHeld() {
        checkExpiry();
        return held;
    }

    private void checkExpiry() {
        if (!held) {
            return;
        }
        long elapsed = monotonicClockMs.getAsLong() - acquiredAtMs;
        if (elapsed < 0) {
            // A monotonic clock must not go backwards; fail toward the normal timeout.
            expiredForCurrentTask = true;
            releaseIfHeld(REASON_CLOCK_SKEW);
        } else if (elapsed >= MAX_LEASE_MS) {
            expiredForCurrentTask = true;
            releaseIfHeld(REASON_LEASE_TIMEOUT);
        }
    }

    private void releaseIfHeld(String reason) {
        if (!held) {
            return;
        }
        long heldMs = Math.max(0L, monotonicClockMs.getAsLong() - acquiredAtMs);
        // Flip state first so a throwing host can never leave us believing the hold is still ours
        // and so the release is attempted exactly once.
        held = false;
        Map<String, Object> fields = event(AUDIT_RELEASED);
        fields.put("reason", reason);
        fields.put("held_ms", heldMs);
        try {
            host.releaseHold(reason);
        } finally {
            audit.accept(fields);
        }
    }

    private Outcome refuse(Outcome outcome, String modeWire) {
        Map<String, Object> fields = event(AUDIT_REFUSED);
        fields.put("outcome", outcome.name());
        fields.put("agent_mode", modeWire);
        audit.accept(fields);
        return outcome;
    }

    private static Map<String, Object> event(String name) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("event", name);
        return fields;
    }
}
