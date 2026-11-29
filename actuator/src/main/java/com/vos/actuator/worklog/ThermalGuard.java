package com.vos.actuator.worklog;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The thermal rule for UI-task step loops (§3.5.1 cloud-loop rule 7, M3-THERM-01, #100). The
 * caller reads {@code PowerManager.getThermalHeadroom(30)} and the thermal status each step and
 * hands both to {@link #onStep}. Every reading goes into the audit ({@code thermal.step}) and the
 * task record. At headroom ≥ {@link #SLOW_HEADROOM} the loop slows (an extra delay, a lower capture
 * rate, route replay preferred) and VOS says so once per task. At status {@link Status#SEVERE} or
 * worse, or headroom ≥ {@link #STOP_HEADROOM}, the task stops honestly as
 * {@link WorkLog.Status#STOPPED_THERMAL}, its record intact.
 *
 * <p>A headroom the platform cannot report ({@code NaN}) is logged as unknown and decided by the
 * status alone. Pure Java; the Android reads stay in the caller.
 */
public final class ThermalGuard {
    public static final float SLOW_HEADROOM = 0.8f;
    public static final float STOP_HEADROOM = 1.0f;
    public static final long DEFAULT_SLOW_DELAY_MS = 1500;
    /** Capture rate multiplier while slowed. */
    public static final float SLOW_CAPTURE_SCALE = 0.5f;

    public static final String AUDIT_STEP = "thermal.step";
    public static final String AUDIT_SLOWED = "thermal.slowed";
    public static final String AUDIT_STOPPED = "thermal.stopped";

    public static final String SLOW_LINE = "The phone is hot, so I'm slowing down.";
    public static final String STOP_LINE =
            "Stopped: the phone is too hot to keep going safely. What I did so far is saved.";

    /** {@code PowerManager.THERMAL_STATUS_*}, in order. */
    public enum Status { NONE, LIGHT, MODERATE, SEVERE, CRITICAL, EMERGENCY, SHUTDOWN;

        /** Maps {@code PowerManager.THERMAL_STATUS_*} (0..6); anything out of range is the worst. */
        public static Status fromPlatform(int code) {
            Status[] v = values();
            return code >= 0 && code < v.length ? v[code] : SHUTDOWN;
        }
    }

    public enum Action { PROCEED, SLOW, STOP }

    /** What the step loop does next. */
    public record Decision(Action action, long extraDelayMs, float captureScale, boolean preferReplay,
            String line) {
        static final Decision PROCEED = new Decision(Action.PROCEED, 0, 1f, false, null);
    }

    private final WorkLog log;
    private final WorkLog.Audit audit;
    private final long slowDelayMs;
    private final Set<String> announced = new HashSet<>();

    public ThermalGuard(WorkLog log, WorkLog.Audit audit) {
        this(log, audit, DEFAULT_SLOW_DELAY_MS);
    }

    public ThermalGuard(WorkLog log, WorkLog.Audit audit, long slowDelayMs) {
        this.log = Objects.requireNonNull(log, "log");
        this.audit = Objects.requireNonNull(audit, "audit");
        if (slowDelayMs < 0) {
            throw new IllegalArgumentException("slowDelayMs must not be negative");
        }
        this.slowDelayMs = slowDelayMs;
    }

    /** One step's reading. Logs it, then decides. */
    public synchronized Decision onStep(String taskId, int step, float headroom, Status status) {
        Status st = status == null ? Status.NONE : status;
        boolean known = !Float.isNaN(headroom);
        log.recordThermal(taskId, step, headroom, st.name());
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("taskId", taskId);
        f.put("step", step);
        f.put("headroom", known ? (Object) headroom : "unknown");
        f.put("status", st.name());
        audit.event(AUDIT_STEP, f);

        WorkLog.TaskView v = log.task(taskId);
        if (v != null && v.status() == WorkLog.Status.STOPPED_THERMAL) {
            return new Decision(Action.STOP, 0, 0f, false, v.endReason());
        }
        if (st.compareTo(Status.SEVERE) >= 0 || (known && headroom >= STOP_HEADROOM)) {
            String line = log.stopThermal(taskId, STOP_LINE);
            if (line != null) {
                Map<String, Object> s = new LinkedHashMap<>(f);
                s.put("reason", line);
                audit.event(AUDIT_STOPPED, s);
            }
            announced.remove(taskId);
            return new Decision(Action.STOP, 0, 0f, false, line != null ? line : STOP_LINE);
        }
        if (known && headroom >= SLOW_HEADROOM) {
            String line = null;
            if (announced.add(taskId)) {
                line = log.thermalNotice(taskId, SLOW_LINE, true);
                Map<String, Object> s = new LinkedHashMap<>(f);
                s.put("extraDelayMs", slowDelayMs);
                audit.event(AUDIT_SLOWED, s);
            }
            return new Decision(Action.SLOW, slowDelayMs, SLOW_CAPTURE_SCALE, true, line);
        }
        return Decision.PROCEED;
    }

    /** Forgets a finished task's once-only announcement. */
    public synchronized void taskEnded(String taskId) {
        announced.remove(taskId);
    }
}
