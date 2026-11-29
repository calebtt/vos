package com.vos.actuator.sessionguard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Concurrent stop during APP_ASSIST (M4-AUD-09, #195, S-31, refs #4).
 *
 * <p>An APP_ASSIST session drives another app step by step. A "stop" may arrive at any moment and
 * from any thread (voice barge-in, hardware key, UI button). {@link #requestStop(String)} must:
 *
 * <ol>
 *   <li>atomically mark the active session cancelled, so every later {@link #canExecuteStep} for
 *       that session returns {@code false} (zero post-stop steps);
 *   <li>invoke the {@link AbortHook} right away so in-flight actuation is interrupted;
 *   <li>drop every queued step for the session;
 *   <li>audit {@link #AUDIT_STOPPED} with {@code stop_latency_ms} measured from the stop request to
 *       the abort hook's return.
 * </ol>
 *
 * <p>Sessions carry a monotonically increasing id, so a token from an earlier session is stale
 * forever, even after a new session starts. When several stops race, exactly one wins: it runs the
 * abort hook and writes the single audit line; the others report {@code alreadyStopped}.
 *
 * <p>Executors must call {@link #canExecuteStep} (or {@link #pollStep}) immediately before every
 * step. The cancel flag is set before the abort hook runs, so a check that happens after the stop
 * request has begun always fails.
 */
public final class AppAssistStopGuard {
    public static final String AUDIT_STARTED = "app_assist.started";
    public static final String AUDIT_STOPPED = "app_assist.stopped";
    public static final String AUDIT_FINISHED = "app_assist.finished";

    /** Reason recorded when {@link #beginAppAssist} replaces a still-active session. */
    public static final String REASON_SUPERSEDED = "superseded";

    private static final Pattern SAFE_REASON = Pattern.compile("[a-z0-9_]{1,32}");
    private static final Pattern SAFE_PACKAGE = Pattern.compile("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+){0,15}");
    private static final Pattern SAFE_TURN_ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    /** Interrupts in-flight actuation (cancels gestures, stops injection). Must be fast and non-blocking. */
    @FunctionalInterface
    public interface AbortHook {
        void abort(long sessionId, String reason);
    }

    /** Proof that a caller belongs to a specific APP_ASSIST session. */
    public record AssistToken(long sessionId, String turnId) {}

    /**
     * @param stopped        this call cancelled an active session
     * @param alreadyStopped the session had already been cancelled by a concurrent stop
     * @param sessionId      session affected, or {@code 0} when none was active
     * @param droppedSteps   queued steps discarded by this call
     * @param stopLatencyMs  stop request to abort hook return; {@code -1} if this call did not stop
     */
    public record StopResult(
            boolean stopped, boolean alreadyStopped, long sessionId, int droppedSteps, long stopLatencyMs) {}

    private static final class Session {
        final long id;
        final String turnId;
        final String targetPackage;
        final long startedAtMs;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final Queue<Runnable> pending = new ConcurrentLinkedQueue<>();

        Session(long id, String turnId, String targetPackage, long startedAtMs) {
            this.id = id;
            this.turnId = turnId;
            this.targetPackage = targetPackage;
            this.startedAtMs = startedAtMs;
        }
    }

    private final LongSupplier monotonicClockMs;
    private final AbortHook abortHook;
    private final Consumer<Map<String, Object>> audit;
    private final AtomicLong generation = new AtomicLong(0L);
    private final AtomicReference<Session> active = new AtomicReference<>();

    /**
     * @param abortHook optional; {@code null} means no in-flight actuation to interrupt
     */
    public AppAssistStopGuard(
            LongSupplier monotonicClockMs, AbortHook abortHook, Consumer<Map<String, Object>> audit) {
        this.monotonicClockMs = Objects.requireNonNull(monotonicClockMs, "monotonicClockMs");
        this.abortHook = abortHook;
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Starts a new APP_ASSIST session. A still-active earlier session is stopped first (reason
     * {@link #REASON_SUPERSEDED}), so its tokens can never run another step.
     */
    public AssistToken beginAppAssist(String turnId, String targetPackage) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(targetPackage, "targetPackage");
        long id = generation.incrementAndGet();
        Session next = new Session(id, turnId, targetPackage, monotonicClockMs.getAsLong());
        Session previous = active.getAndSet(next);
        if (previous != null) {
            cancel(previous, REASON_SUPERSEDED, monotonicClockMs.getAsLong());
        }
        Map<String, Object> fields = event(AUDIT_STARTED, next);
        audit.accept(fields);
        return new AssistToken(id, turnId);
    }

    /**
     * Cancels the active session. Safe to call concurrently from any thread; exactly one caller
     * wins per session.
     */
    public StopResult requestStop(String reason) {
        long requestedAt = monotonicClockMs.getAsLong();
        Session s = active.get();
        if (s == null) {
            return new StopResult(false, false, 0L, 0, -1L);
        }
        return cancel(s, reason, requestedAt);
    }

    /**
     * {@code true} only if {@code token} belongs to the current session and no stop has been
     * requested for it. Call immediately before executing each step.
     */
    public boolean canExecuteStep(AssistToken token) {
        if (token == null) {
            return false;
        }
        Session s = active.get();
        return s != null && s.id == token.sessionId() && !s.cancelled.get();
    }

    /** Queues a step for the token's session. Returns {@code false} (and drops the step) if the token is not current. */
    public boolean enqueueStep(AssistToken token, Runnable step) {
        Objects.requireNonNull(step, "step");
        Session s = current(token);
        if (s == null) {
            return false;
        }
        s.pending.add(step);
        if (s.cancelled.get()) {
            // A stop raced with the enqueue; make sure nothing survives it.
            s.pending.clear();
            return false;
        }
        return true;
    }

    /** Next queued step for the token's session, or {@code null} if none or the token is no longer current. */
    public Runnable pollStep(AssistToken token) {
        Session s = current(token);
        if (s == null) {
            return null;
        }
        Runnable step = s.pending.poll();
        if (step != null && s.cancelled.get()) {
            s.pending.clear();
            return null;
        }
        return step;
    }

    /** Queued steps for the active session (0 when none or cancelled). */
    public int pendingCount() {
        Session s = active.get();
        return s == null || s.cancelled.get() ? 0 : s.pending.size();
    }

    /** Normal completion. Returns {@code false} if the token was stale or the session was already stopped. */
    public boolean finish(AssistToken token) {
        Session s = current(token);
        if (s == null || !s.cancelled.compareAndSet(false, true)) {
            return false;
        }
        s.pending.clear();
        active.compareAndSet(s, null);
        Map<String, Object> fields = event(AUDIT_FINISHED, s);
        fields.put("duration_ms", Math.max(0L, monotonicClockMs.getAsLong() - s.startedAtMs));
        audit.accept(fields);
        return true;
    }

    /** Id of the active, non-cancelled session, or {@code 0}. */
    public long activeSessionId() {
        Session s = active.get();
        return s == null || s.cancelled.get() ? 0L : s.id;
    }

    private Session current(AssistToken token) {
        if (token == null) {
            return null;
        }
        Session s = active.get();
        return s != null && s.id == token.sessionId() && !s.cancelled.get() ? s : null;
    }

    private StopResult cancel(Session s, String reason, long requestedAt) {
        if (!s.cancelled.compareAndSet(false, true)) {
            return new StopResult(false, true, s.id, 0, -1L);
        }
        String safeReason = reason != null && SAFE_REASON.matcher(reason).matches() ? reason : "other";
        boolean hookError = false;
        if (abortHook != null) {
            try {
                abortHook.abort(s.id, safeReason);
            } catch (RuntimeException e) {
                hookError = true;
            }
        }
        long latency = Math.max(0L, monotonicClockMs.getAsLong() - requestedAt);
        List<Runnable> dropped = new ArrayList<>();
        Runnable r;
        while ((r = s.pending.poll()) != null) {
            dropped.add(r);
        }
        active.compareAndSet(s, null);
        Map<String, Object> fields = event(AUDIT_STOPPED, s);
        fields.put("reason", safeReason);
        fields.put("stop_latency_ms", latency);
        fields.put("dropped_steps", dropped.size());
        fields.put("abort_hook", abortHook != null);
        fields.put("abort_hook_error", hookError);
        audit.accept(fields);
        return new StopResult(true, false, s.id, dropped.size(), latency);
    }

    private static Map<String, Object> event(String name, Session s) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("event", name);
        fields.put("session_id", s.id);
        fields.put("turn_id", SAFE_TURN_ID.matcher(s.turnId).matches() ? s.turnId : "rejected");
        fields.put("target_package", s.targetPackage.length() <= 255
                && SAFE_PACKAGE.matcher(s.targetPackage).matches() ? s.targetPackage : "rejected");
        return fields;
    }
}
