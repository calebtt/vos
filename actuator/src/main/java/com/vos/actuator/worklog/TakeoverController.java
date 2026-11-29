package com.vos.actuator.worklog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Owner takeover (decision 34, M3-TAKEOVER-01, #99). Every physical owner touch first halts
 * injection, synchronously, before anything else runs (the ≤300 ms budget is measured and audited).
 * The touch is then classified:
 *
 * <ul>
 *   <li>A <b>real takeover</b> — a tap, scroll, typed key, or back/home/recents press, in the task
 *       app or any other app — cancels the task: the record closes {@code CANCELLED_BY_OWNER}, any
 *       pending confirmation is dropped so nothing irreversible runs, the work log ends with
 *       "Stopped: you took over at step N" (spoken once), and the owner's own actions are logged as
 *       {@code owner_step}. A cancelled task is never resumed on its own.</li>
 *   <li>A <b>stray touch</b> — palm or edge contact the system rejects, or a touch shorter than
 *       {@link #STRAY_MAX_DURATION_MS} that hits no element — only pauses injection for
 *       {@link #DEFAULT_STRAY_PAUSE_MS}; the task resumes if nothing else happens.</li>
 * </ul>
 *
 * <p>An explicit, verified owner "continue" starts a new task linked to the cancelled one
 * ({@code parentTaskId}); on {@link #onScreenSettled()} the {@link Reobserver} re-observes and
 * re-checks the done condition, so the Conductor finishes or replans from the current screen.
 *
 * <p>Every public method is synchronized on this controller; callbacks run under that lock and must
 * not call back into it.
 */
public final class TakeoverController {
    public static final long STRAY_MAX_DURATION_MS = 100;
    public static final long DEFAULT_STRAY_PAUSE_MS = 1500;
    public static final long HALT_BUDGET_MS = 300;
    /** Plans longer than this, or spanning more than one app, are said aloud as they start. */
    public static final int PLAN_ANNOUNCE_STEPS = 5;

    public static final String AUDIT_HALT = "takeover.halt";
    public static final String AUDIT_HALT_SLOW = "takeover.halt_slow";
    public static final String AUDIT_STRAY_PAUSE = "takeover.stray_pause";
    public static final String AUDIT_RESUMED = "takeover.resumed";
    public static final String AUDIT_CANCELLED = "takeover.cancelled";
    public static final String AUDIT_OWNER_STEP = "takeover.owner_step";
    public static final String AUDIT_CONTINUED = "takeover.continued";
    public static final String AUDIT_CONTINUE_REFUSED = "takeover.continue_refused";
    public static final String AUDIT_STEP_REFUSED = "takeover.step_refused";
    public static final String AUDIT_PLAN = "takeover.plan_announced";

    /** The kind of physical input the owner made. */
    public enum TouchKind { TAP, SCROLL, KEY, BACK, HOME, RECENTS, CONTACT }

    public enum Classification { REAL_TAKEOVER, STRAY_TOUCH }

    /** The controller's view of the active task. */
    public enum State { IDLE, RUNNING, PAUSED, CANCELLED_BY_OWNER, AWAITING_SETTLE }

    /**
     * One owner touch as the input layer reports it (M3-UI-03).
     *
     * @param kind the input kind
     * @param durationMs contact duration (taps and contacts)
     * @param hitElement whether the touch landed on an actionable element
     * @param systemRejected palm or edge contact the system rejected
     * @param packageName the app the touch landed in (task app or any other)
     * @param description a plain description of what the owner did, for {@code owner_step}
     */
    public record Touch(TouchKind kind, long durationMs, boolean hitElement, boolean systemRejected,
            String packageName, String description) {
        public Touch {
            Objects.requireNonNull(kind, "kind");
        }

        public static Touch tap(String pkg, long durationMs, boolean hitElement, String description) {
            return new Touch(TouchKind.TAP, durationMs, hitElement, false, pkg, description);
        }

        public static Touch palm(String pkg) {
            return new Touch(TouchKind.CONTACT, 400, false, true, pkg, null);
        }

        public static Touch press(TouchKind kind, String pkg) {
            return new Touch(kind, 0, false, false, pkg, null);
        }
    }

    /** A turn from the owner ("continue"), spoken or typed. Only a verified owner turn counts. */
    public record OwnerTurn(String text, boolean verifiedOwner, boolean spoken) { }

    /** The injection pipeline. {@link #halt()} must return fast; it runs on the touch path. */
    public interface Injection {
        void halt();

        void resume();
    }

    /** A pending confirmation; dropping it means its irreversible action never runs. */
    public interface Confirmation {
        void drop();
    }

    /** Re-observe the current screen and re-check the done condition of a continued task. */
    public interface Reobserver {
        void reobserveAndRecheck(String taskId, String parentTaskId, String goal);
    }

    /** Delayed work, a seam for tests. */
    public interface Scheduler {
        Cancellable schedule(long delayMs, Runnable r);
    }

    public interface Cancellable {
        void cancel();
    }

    private static final Pattern CONTINUE = Pattern.compile(
            "(?i)^\\s*(?:ok(?:ay)?[,\\s]+)?(?:please\\s+)?(?:continue|keep going|carry on|go on|resume)"
                    + "(?:\\s+(?:please|the task|it|now))?\\s*[.!]?\\s*$");

    private final WorkLog log;
    private final WorkLog.Audit audit;
    private final WorkLog.Clock clock;
    private final Scheduler scheduler;
    private final Injection injection;
    private final Reobserver reobserver;
    private final Supplier<String> ids;
    private final long strayPauseMs;

    private State state = State.IDLE;
    private String taskId;
    private String goal;
    private String cancelledTaskId;
    private String cancelledGoal;
    private Confirmation pending;
    private Cancellable strayTimer;
    private long lastHaltLatencyMs = -1;
    private long maxHaltLatencyMs = -1;
    private final List<Long> haltLatencies = new ArrayList<>();

    private TakeoverController(Builder b) {
        this.log = Objects.requireNonNull(b.log, "log");
        this.audit = b.audit;
        this.clock = b.clock;
        this.scheduler = Objects.requireNonNull(b.scheduler, "scheduler");
        this.injection = Objects.requireNonNull(b.injection, "injection");
        this.reobserver = b.reobserver;
        this.ids = b.ids;
        this.strayPauseMs = b.strayPauseMs;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private WorkLog log;
        private WorkLog.Audit audit = WorkLog.Audit.NONE;
        private WorkLog.Clock clock = WorkLog.Clock.SYSTEM;
        private Scheduler scheduler;
        private Injection injection;
        private Reobserver reobserver = (t, p, g) -> { };
        private Supplier<String> ids = () -> "task-" + UUID.randomUUID();
        private long strayPauseMs = DEFAULT_STRAY_PAUSE_MS;

        public Builder log(WorkLog l) {
            log = l;
            return this;
        }

        public Builder audit(WorkLog.Audit a) {
            audit = Objects.requireNonNull(a);
            return this;
        }

        public Builder clock(WorkLog.Clock c) {
            clock = Objects.requireNonNull(c);
            return this;
        }

        public Builder scheduler(Scheduler s) {
            scheduler = s;
            return this;
        }

        public Builder injection(Injection i) {
            injection = i;
            return this;
        }

        public Builder reobserver(Reobserver r) {
            reobserver = Objects.requireNonNull(r);
            return this;
        }

        public Builder ids(Supplier<String> s) {
            ids = Objects.requireNonNull(s);
            return this;
        }

        public Builder strayPauseMs(long ms) {
            if (ms <= 0) {
                throw new IllegalArgumentException("strayPauseMs must be positive");
            }
            strayPauseMs = ms;
            return this;
        }

        public TakeoverController build() {
            return new TakeoverController(this);
        }
    }

    // --- Task lifecycle -----------------------------------------------------------------------

    /** Starts watching a new task; opens its record in the work log. */
    public synchronized void beginTask(String newTaskId, String newGoal) {
        log.startTask(newTaskId, newGoal, null);
        bind(newTaskId, newGoal);
        cancelledTaskId = null;
        cancelledGoal = null;
    }

    private void bind(String id, String g) {
        cancelStrayTimer();
        taskId = id;
        goal = g;
        pending = null;
        state = State.RUNNING;
    }

    /** Whether the Conductor may inject the next step now. */
    public synchronized boolean canInject() {
        return state == State.RUNNING && taskId != null && isRunningInLog();
    }

    private boolean isRunningInLog() {
        WorkLog.TaskView v = log.task(taskId);
        return v != null && v.status() == WorkLog.Status.RUNNING;
    }

    /**
     * Records an executed agent step. Refused (false, nothing logged) unless injection is allowed:
     * no agent step lands after a takeover, during a stray pause, or after a thermal stop.
     */
    public synchronized boolean agentStep(WorkLog.Step step) {
        if (!canInject()) {
            Map<String, Object> f = fields();
            f.put("state", state.name());
            audit.event(AUDIT_STEP_REFUSED, f);
            return false;
        }
        return log.agentStep(taskId, step) != null;
    }

    /** Registers the confirmation that is waiting for the owner; a takeover drops it. */
    public synchronized void setPendingConfirmation(Confirmation c) {
        pending = c;
    }

    /** Clears the pending confirmation after it was answered. */
    public synchronized void clearPendingConfirmation() {
        pending = null;
    }

    public synchronized boolean hasPendingConfirmation() {
        return pending != null;
    }

    /** The task ended on its own (done, failed, thermal stop). */
    public synchronized void endTask() {
        cancelStrayTimer();
        pending = null;
        state = State.IDLE;
    }

    // --- Touch path ---------------------------------------------------------------------------

    /** Classifies a touch without side effects. */
    public static Classification classify(Touch t) {
        if (t.systemRejected()) {
            return Classification.STRAY_TOUCH;
        }
        if ((t.kind() == TouchKind.TAP || t.kind() == TouchKind.CONTACT)
                && t.durationMs() < STRAY_MAX_DURATION_MS && !t.hitElement()) {
            return Classification.STRAY_TOUCH;
        }
        return Classification.REAL_TAKEOVER;
    }

    /** Every physical owner touch. Halts injection first, then classifies and acts. */
    public synchronized Classification onTouch(Touch t) {
        long t0 = clock.nanos();
        injection.halt();
        long latencyMs = Math.max(0, (clock.nanos() - t0) / 1_000_000L);
        lastHaltLatencyMs = latencyMs;
        maxHaltLatencyMs = Math.max(maxHaltLatencyMs, latencyMs);
        haltLatencies.add(latencyMs);

        Classification c = classify(t);
        Map<String, Object> hf = fields();
        hf.put("latencyMs", latencyMs);
        hf.put("classification", c.name());
        hf.put("touch", t.kind().name());
        audit.event(AUDIT_HALT, hf);
        if (latencyMs > HALT_BUDGET_MS) {
            audit.event(AUDIT_HALT_SLOW, hf);
        }

        if (c == Classification.STRAY_TOUCH) {
            onStray();
        } else {
            onReal(t);
        }
        return c;
    }

    private void onStray() {
        if (state == State.RUNNING || state == State.PAUSED) {
            cancelStrayTimer();
            state = State.PAUSED;
            log.setPhase(taskId, "paused for a moment after a stray touch");
            final String pausedTask = taskId;
            strayTimer = scheduler.schedule(strayPauseMs, () -> resumeAfterStray(pausedTask));
            Map<String, Object> f = fields();
            f.put("pauseMs", strayPauseMs);
            audit.event(AUDIT_STRAY_PAUSE, f);
        }
        // Otherwise there is nothing to pause: the halt already stopped injection, and a cancelled
        // task is never resumed.
    }

    private synchronized void resumeAfterStray(String pausedTask) {
        if (state != State.PAUSED || !Objects.equals(taskId, pausedTask)) {
            return;
        }
        strayTimer = null;
        log.setPhase(taskId, null);
        if (!isRunningInLog()) {
            state = State.IDLE;
            return;
        }
        state = State.RUNNING;
        injection.resume();
        audit.event(AUDIT_RESUMED, fields());
    }

    private void onReal(Touch t) {
        if (state == State.RUNNING || state == State.PAUSED || state == State.AWAITING_SETTLE) {
            cancelStrayTimer();
            Confirmation drop = pending;
            pending = null;
            if (drop != null) {
                drop.drop();
            }
            WorkLog.TaskView v = log.task(taskId);
            int atStep = (v == null ? 0 : v.lastStep()) + 1;
            log.setPhase(taskId, null);
            String line = log.cancelledByOwner(taskId, atStep);
            cancelledTaskId = taskId;
            cancelledGoal = goal;
            state = State.CANCELLED_BY_OWNER;
            Map<String, Object> f = fields();
            f.put("atStep", atStep);
            f.put("droppedConfirmation", drop != null);
            f.put("package", t.packageName());
            f.put("line", line);
            audit.event(AUDIT_CANCELLED, f);
            logOwner(t.description() != null ? t.description() : describe(t));
        } else if (state == State.CANCELLED_BY_OWNER) {
            logOwner(t.description() != null ? t.description() : describe(t));
        }
    }

    /**
     * A semantic owner action reported by the accessibility layer after a takeover ("Dark theme:
     * on -&gt; off"), logged as {@code owner_step} on the cancelled task.
     */
    public synchronized void onOwnerAction(String description) {
        if (state == State.CANCELLED_BY_OWNER) {
            logOwner(description);
        }
    }

    private void logOwner(String description) {
        String line = log.ownerStep(cancelledTaskId, description);
        Map<String, Object> f = fields();
        f.put("taskId", cancelledTaskId);
        f.put("line", line);
        audit.event(AUDIT_OWNER_STEP, f);
    }

    private static String describe(Touch t) {
        switch (t.kind()) {
            case BACK:
                return "pressed back";
            case HOME:
                return "pressed home";
            case RECENTS:
                return "opened recent apps";
            case KEY:
                return "typed on the keyboard";
            case SCROLL:
                return "scrolled";
            default:
                return "tapped the screen";
        }
    }

    // --- Continue -----------------------------------------------------------------------------

    /** Whether a turn's text asks to continue. */
    public static boolean isContinue(String text) {
        return text != null && CONTINUE.matcher(text).matches();
    }

    /**
     * An explicit owner "continue". Only a verified owner turn after a takeover counts. Starts a new
     * task linked to the cancelled one and waits for {@link #onScreenSettled()}. Returns the new task
     * id, or null when refused.
     */
    public synchronized String continueTask(OwnerTurn turn) {
        Map<String, Object> f = fields();
        if (turn == null || !turn.verifiedOwner() || !isContinue(turn.text())) {
            f.put("reason", turn == null || !turn.verifiedOwner() ? "not a verified owner turn" : "not a continue");
            audit.event(AUDIT_CONTINUE_REFUSED, f);
            return null;
        }
        if (state != State.CANCELLED_BY_OWNER || cancelledTaskId == null) {
            f.put("reason", "no task to continue");
            audit.event(AUDIT_CONTINUE_REFUSED, f);
            return null;
        }
        String parent = cancelledTaskId;
        String g = cancelledGoal;
        String newId = ids.get();
        log.startTask(newId, g, parent);
        bind(newId, g);
        state = State.AWAITING_SETTLE;
        log.setPhase(newId, "waiting for the screen to settle");
        cancelledTaskId = null;
        cancelledGoal = null;
        Map<String, Object> cf = fields();
        cf.put("parentTaskId", parent);
        cf.put("via", turn.spoken() ? "spoken" : "typed");
        audit.event(AUDIT_CONTINUED, cf);
        return newId;
    }

    /** {@code screen.settled}: a continued task re-observes and re-checks its done condition. */
    public synchronized void onScreenSettled() {
        if (state != State.AWAITING_SETTLE) {
            return;
        }
        state = State.RUNNING;
        log.setPhase(taskId, null);
        WorkLog.TaskView v = log.task(taskId);
        injection.resume();
        reobserver.reobserveAndRecheck(taskId, v == null ? null : v.parentTaskId(), goal);
    }

    // --- Plan announcement --------------------------------------------------------------------

    /**
     * For multi-app plans or plans longer than {@link #PLAN_ANNOUNCE_STEPS} steps, says a short plan
     * as the task starts. It does not wait for an answer (not a dialog, P6); the owner can barge in.
     * Returns the summary, or null when the plan is short enough not to announce.
     */
    public synchronized String announcePlan(List<String> steps, int appCount) {
        if (steps == null || taskId == null || (steps.size() <= PLAN_ANNOUNCE_STEPS && appCount <= 1)) {
            return null;
        }
        String summary = planSummary(steps);
        String line = log.announce(taskId, summary);
        Map<String, Object> f = fields();
        f.put("steps", steps.size());
        f.put("apps", appCount);
        audit.event(AUDIT_PLAN, f);
        return line;
    }

    /** "Plan: open Settings, then Display, then Dark theme, and 4 more steps." */
    public static String planSummary(List<String> steps) {
        StringBuilder b = new StringBuilder("Plan: ");
        int shown = Math.min(3, steps.size());
        for (int i = 0; i < shown; i++) {
            if (i > 0) {
                b.append(", then ");
            }
            String s = steps.get(i).trim();
            b.append(i == 0 && !s.isEmpty() ? s.substring(0, 1).toLowerCase(Locale.ROOT) + s.substring(1) : s);
        }
        int more = steps.size() - shown;
        if (more > 0) {
            b.append(", and ").append(more).append(more == 1 ? " more step" : " more steps");
        }
        return b.append('.').toString();
    }

    // --- Introspection ------------------------------------------------------------------------

    public synchronized State state() {
        return state;
    }

    public synchronized String taskId() {
        return taskId;
    }

    public synchronized String cancelledTaskId() {
        return cancelledTaskId;
    }

    public synchronized long lastHaltLatencyMs() {
        return lastHaltLatencyMs;
    }

    public synchronized long maxHaltLatencyMs() {
        return maxHaltLatencyMs;
    }

    public synchronized List<Long> haltLatencies() {
        return List.copyOf(haltLatencies);
    }

    private void cancelStrayTimer() {
        if (strayTimer != null) {
            strayTimer.cancel();
            strayTimer = null;
        }
    }

    private Map<String, Object> fields() {
        Map<String, Object> f = new LinkedHashMap<>();
        if (taskId != null) {
            f.put("taskId", taskId);
        }
        return f;
    }
}
