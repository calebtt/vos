package com.vos.actuator.timer;

import com.vos.actuator.timer.TimerEntry.Kind;
import com.vos.actuator.timer.TimerEntry.State;
import java.io.File;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The actuator's timers, alarms and agent-internal wakeups (Shell Contract row 23, {@code timer.*}, #57;
 * M2-TIMER-01, #58). Everything is held here and in the {@link AlarmScheduler} (Android's
 * {@code AlarmManager}), never in the session, so entries fire offline, with the screen off and with the
 * session process dead, and re-arm after a reboot from a durable file in device-protected storage.
 *
 * <p>Agent modes (decision 20): owner timers and alarms ring in every mode, as plain alarms (sound and
 * notification, no house voice) in Quiet and Paused; auto-revert entries fire in every mode, because they
 * restore the owner's settings; internal wakeups that come due while Paused are held and fire once at
 * {@link #onModeResumed resume}.
 *
 * <p>Delivery is at most once: an entry's fired state is written to the file before the
 * {@link FireHandler} runs, so a crash or a second boot broadcast never fires it twice. Creating an
 * owner or internal entry needs a writable audit (fail closed, #340); cancel, snooze, the stopwatch's
 * stop controls and auto-revert never do. Audit lines carry ids, kinds, times, modes and reason codes,
 * never the owner's label.
 */
public final class TimerScheduler {
    /** The owner's agent mode, as stored in {@code OwnerSettings} {@code agent_mode}. */
    public enum Mode {
        FULL, QUIET, PAUSED;

        /** Parses an {@code agent_mode} value; anything unknown is FULL, the setting's own default. */
        public static Mode of(String setting) {
            if ("quiet".equals(setting)) {
                return QUIET;
            }
            return "paused".equals(setting) ? PAUSED : FULL;
        }
    }

    /** How the Android side should present a fire. */
    public enum Delivery {
        /** Owner timer/alarm in Full: sound, notification and the spoken ring. */
        RING,
        /** Owner timer/alarm in Quiet or Paused: sound and notification, no voice. */
        RING_PLAIN,
        /** Owner timer/alarm found more than {@link #MISSED_AFTER_MS} late (after a reboot): a notification only. */
        MISSED,
        /** Internal wakeup: wake the owning role or raise the deadline. */
        WAKE,
        /** Auto-revert: run the pre-registered revert named by {@link TimerEntry#tag}. */
        REVERT
    }

    /** Receives each fire, outside the scheduler's lock. A throw is caught and audited. */
    public interface FireHandler {
        void fire(TimerEntry entry, Delivery delivery, boolean overdue);
    }

    /** Whether the audit can take a line now (the same contract as {@code FastTools.AuditGate}, #340). */
    public interface AuditGate {
        boolean writable();

        AuditGate OPEN = () -> true;
    }

    /** Wall clock (triggers) and monotonic clock (the stopwatch). */
    public interface Clock {
        long wallMs();

        long monotonicMs();

        Clock SYSTEM = new Clock() {
            @Override
            public long wallMs() {
                return System.currentTimeMillis();
            }

            @Override
            public long monotonicMs() {
                return System.nanoTime() / 1_000_000L;
            }
        };
    }

    /** The outcome of a set, cancel or snooze: an id, or a reason from the closed set below. */
    public static final class Result {
        public final boolean ok;
        public final String id;
        public final String reason;

        private Result(boolean ok, String id, String reason) {
            this.ok = ok;
            this.id = id;
            this.reason = reason;
        }

        static Result ok(String id) {
            return new Result(true, id, null);
        }

        static Result refused(String reason) {
            return new Result(false, null, reason);
        }

        @Override
        public String toString() {
            return ok ? "ok:" + id : "refused:" + reason;
        }
    }

    /** What {@link #onBootCompleted} did. */
    public static final class BootSummary {
        public final int loaded;
        public final int rearmed;
        public final int fired;
        public final int held;
        public final int dropped;

        BootSummary(int loaded, int rearmed, int fired, int held, int dropped) {
            this.loaded = loaded;
            this.rearmed = rearmed;
            this.fired = fired;
            this.held = held;
            this.dropped = dropped;
        }
    }

    public static final String AUDIT_UNWRITABLE = "audit_unwritable";
    public static final String CAPACITY = "capacity";
    public static final String BAD_ARGS = "bad_args";
    public static final String NOT_SAVED = "not_saved";
    public static final String CANNOT_ARM = "cannot_arm";
    public static final String NOT_FOUND = "not_found";
    public static final String WRONG_KIND = "wrong_kind";

    /** The {@code timer.internal} actions held as INTERNAL_WAKEUP; {@code revert_change} is AUTO_REVERT. */
    public static final Set<String> INTERNAL_ACTIONS = Set.of("wake_role", "deadline");

    /** The most entries held at once. */
    public static final int MAX_ACTIVE = 64;
    /** Slots only auto-revert may use, so a full list never blocks restoring the owner's settings. */
    public static final int REVERT_RESERVE = 8;
    /** The shortest delay and the furthest trigger accepted. */
    public static final long MIN_DELAY_MS = 1_000L;
    public static final long MAX_AHEAD_MS = 31L * 24 * 3600 * 1000;
    /** The longest snooze. */
    public static final long MAX_SNOOZE_MS = 24L * 3600 * 1000;
    /** A fire this late is reported as overdue. */
    public static final long OVERDUE_AFTER_MS = 60_000L;
    /** An owner ring this late (found at boot) is a missed notification, not a ring. */
    public static final long MISSED_AFTER_MS = 3600_000L;
    /** A fire this much before its trigger is a stale alarm (an id re-armed later): re-armed, not fired. */
    public static final long EARLY_TOLERANCE_MS = 2_000L;
    /** Two boot broadcasts whose boot times agree this closely are the same boot. */
    static final long SAME_BOOT_MS = 10_000L;

    private static final Comparator<TimerEntry> ORDER =
            Comparator.comparingLong((TimerEntry e) -> e.triggerAtWallMs).thenComparing(e -> e.id);

    private final Object lock = new Object();
    private final TimerStore store;
    private final Clock clock;
    private final AlarmScheduler alarms;
    private final AuditGate gate;
    private final Consumer<Map<String, Object>> audit;
    private final Stopwatch stopwatch;
    private final SecureRandom rng = new SecureRandom();
    private final Map<String, TimerEntry> entries = new LinkedHashMap<>();
    /** Wall-clock time of the boot last handled ({@code now - uptime}), 0 if none. */
    private long bootWallMs;

    /**
     * Opens the store at {@code file} (in device-protected storage) and loads it. Loading arms nothing:
     * after a process restart the {@code AlarmManager} still holds every alarm; after a reboot the boot
     * receiver calls {@link #onBootCompleted}.
     */
    public TimerScheduler(File file, Clock clock, AlarmScheduler alarms, AuditGate gate,
            Consumer<Map<String, Object>> audit) {
        this.store = new TimerStore(file);
        this.clock = clock;
        this.alarms = alarms;
        this.gate = gate;
        this.audit = audit;
        this.stopwatch = new Stopwatch(clock::monotonicMs, gate, audit);
        synchronized (lock) {
            load();
        }
    }

    public Stopwatch stopwatch() {
        return stopwatch;
    }

    // ---- set ----

    /** An owner countdown of {@code durationMs} ({@code timer.set}). */
    public Result setTimer(long durationMs, String label) {
        synchronized (lock) {
            long now = clock.wallMs();
            if (durationMs < MIN_DELAY_MS || durationMs > MAX_AHEAD_MS) {
                return refuse(Kind.OWNER_TIMER, BAD_ARGS);
            }
            return add(new TimerEntry(newId(), Kind.OWNER_TIMER, State.SCHEDULED, TimerEntry.cleanLabel(label),
                    now + durationMs, now, durationMs, 0, null, null));
        }
    }

    /** An owner alarm at {@code atWallMs} ({@code alarm.set}); the caller resolves "6:30" to the next occurrence. */
    public Result setAlarm(long atWallMs, String label) {
        synchronized (lock) {
            long now = clock.wallMs();
            if (!inWindow(atWallMs, now)) {
                return refuse(Kind.OWNER_ALARM, BAD_ARGS);
            }
            return add(new TimerEntry(newId(), Kind.OWNER_ALARM, State.SCHEDULED, TimerEntry.cleanLabel(label),
                    atWallMs, now, 0, 0, null, null));
        }
    }

    /** {@code timer.internal{at, goalId, action: wake_role|deadline}}. */
    public Result setInternalWakeup(long atWallMs, String action, String goalId) {
        synchronized (lock) {
            long now = clock.wallMs();
            if (!inWindow(atWallMs, now) || !INTERNAL_ACTIONS.contains(action) || !TimerEntry.validIdent(goalId)) {
                return refuse(Kind.INTERNAL_WAKEUP, BAD_ARGS);
            }
            return add(new TimerEntry(newId(), Kind.INTERNAL_WAKEUP, State.SCHEDULED, "", atWallMs, now, 0, 0,
                    goalId, action));
        }
    }

    /**
     * {@code timer.internal{after, action: revert_change}}: run the revert registered as {@code revertKey}
     * (for example {@code brightness}, {@code keep_awake}, {@code dnd}) after {@code afterMs}. Allowed while
     * the audit is unwritable and from the reserved slots, because it only restores the owner's settings.
     */
    public Result setAutoRevert(long afterMs, String revertKey, String goalId) {
        synchronized (lock) {
            long now = clock.wallMs();
            if (afterMs < MIN_DELAY_MS || afterMs > MAX_AHEAD_MS || !TimerEntry.validIdent(revertKey)
                    || (goalId != null && !TimerEntry.validIdent(goalId))) {
                return refuse(Kind.AUTO_REVERT, BAD_ARGS);
            }
            return add(new TimerEntry(newId(), Kind.AUTO_REVERT, State.SCHEDULED, "", now + afterMs, now, 0, 0,
                    goalId, revertKey));
        }
    }

    private Result add(TimerEntry e) {
        boolean revert = e.kind == Kind.AUTO_REVERT;
        if (!revert && !gate.writable()) {
            return refuse(e.kind, AUDIT_UNWRITABLE);
        }
        if (entries.size() >= (revert ? MAX_ACTIVE : MAX_ACTIVE - REVERT_RESERVE)) {
            return refuse(e.kind, CAPACITY);
        }
        if (!arm(e)) {
            return refuse(e.kind, CANNOT_ARM);
        }
        List<TimerEntry> next = new ArrayList<>(entries.values());
        next.add(e);
        next.sort(ORDER);
        try {
            store.save(next, bootWallMs);
        } catch (IOException ex) {
            disarm(e.id);
            Map<String, Object> m = line("timer.refused", e);
            m.put("reason", NOT_SAVED);
            m.put("error", ex.getClass().getSimpleName());
            audit.accept(m);
            return Result.refused(NOT_SAVED);
        }
        entries.put(e.id, e);
        audit.accept(line("timer.set", e));
        return Result.ok(e.id);
    }

    // ---- list, cancel, snooze ----

    /** Every held entry (scheduled, ringing or held), soonest first. */
    public List<TimerEntry> listActive() {
        synchronized (lock) {
            return Collections.unmodifiableList(sorted());
        }
    }

    /** The owner's timers and alarms only ({@code timer.list}, {@code alarm.query}), soonest first. */
    public List<TimerEntry> listOwner() {
        synchronized (lock) {
            List<TimerEntry> out = new ArrayList<>();
            for (TimerEntry e : sorted()) {
                if (e.kind.owner()) {
                    out.add(e);
                }
            }
            return Collections.unmodifiableList(out);
        }
    }

    public TimerEntry get(String id) {
        synchronized (lock) {
            return entries.get(id);
        }
    }

    /** Cancels (or, if ringing, dismisses) {@code id}. Always allowed; takes effect even if the file write fails. */
    public Result cancel(String id) {
        synchronized (lock) {
            TimerEntry e = id == null ? null : entries.remove(id);
            if (e == null) {
                return refuseId("timer.cancel_refused", id, NOT_FOUND);
            }
            disarm(e.id);
            saveQuietly();
            Map<String, Object> m = line("timer.cancelled", e);
            m.put("was", e.state.name());
            audit.accept(m);
            return Result.ok(e.id);
        }
    }

    /** Snoozes an owner timer or alarm (ringing or not) by {@code durationMs} from now. Never needs the audit gate. */
    public Result snooze(String id, long durationMs) {
        synchronized (lock) {
            TimerEntry e = id == null ? null : entries.get(id);
            if (e == null) {
                return refuseId("timer.snooze_refused", id, NOT_FOUND);
            }
            if (!e.kind.owner()) {
                return refuseId("timer.snooze_refused", id, WRONG_KIND);
            }
            if (durationMs < MIN_DELAY_MS || durationMs > MAX_SNOOZE_MS) {
                return refuseId("timer.snooze_refused", id, BAD_ARGS);
            }
            TimerEntry next = e.snoozedUntil(clock.wallMs() + durationMs);
            if (!arm(next)) {
                return refuseId("timer.snooze_refused", id, CANNOT_ARM);
            }
            entries.put(id, next);
            saveQuietly();
            Map<String, Object> m = line("timer.snoozed", next);
            m.put("snooze_ms", durationMs);
            m.put("snoozes", next.snoozes);
            audit.accept(m);
            return Result.ok(id);
        }
    }

    // ---- fire, resume, boot ----

    private static final class Fire {
        final TimerEntry entry;
        final Delivery delivery;
        final boolean overdue;

        Fire(TimerEntry entry, Delivery delivery, boolean overdue) {
            this.entry = entry;
            this.delivery = delivery;
            this.overdue = overdue;
        }
    }

    /**
     * The {@code AlarmManager} fired {@code id}. Returns whether anything fired (or was held): an unknown,
     * already-fired or early id is audited and ignored, so a stale or repeated alarm never fires twice.
     */
    public boolean onAlarmFired(String id, Mode mode, FireHandler handler) {
        List<Fire> fires = new ArrayList<>();
        synchronized (lock) {
            long now = clock.wallMs();
            TimerEntry e = id == null ? null : entries.get(id);
            if (e == null || e.state != State.SCHEDULED) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("event", "timer.fire_stale");
                m.put("audit_class", "timer");
                m.put("id", TimerEntry.validIdent(id) ? id : "invalid");
                m.put("state", e == null ? "absent" : e.state.name());
                audit.accept(m);
                return false;
            }
            if (now + EARLY_TOLERANCE_MS < e.triggerAtWallMs) {
                arm(e);
                Map<String, Object> m = line("timer.fire_early", e);
                m.put("early_ms", e.triggerAtWallMs - now);
                audit.accept(m);
                return false;
            }
            decide(e, mode, now, fires);
            saveQuietly(); // before delivery: at most once
        }
        deliver(fires, handler);
        return true;
    }

    /**
     * The owner left Paused for {@code mode}. Every internal wakeup held while Paused, or due and not
     * fired, fires once now, overdue, soonest first; future internal wakeups are re-armed. Returns how
     * many fired.
     */
    public int onModeResumed(Mode mode, FireHandler handler) {
        if (mode == Mode.PAUSED) {
            return 0;
        }
        List<Fire> fires = new ArrayList<>();
        synchronized (lock) {
            long now = clock.wallMs();
            for (TimerEntry e : sorted()) {
                if (e.kind != Kind.INTERNAL_WAKEUP) {
                    continue;
                }
                if (e.state == State.HELD || e.triggerAtWallMs <= now) {
                    entries.remove(e.id);
                    disarm(e.id);
                    fires.add(new Fire(e, Delivery.WAKE, true));
                    Map<String, Object> m = line("timer.released", e);
                    m.put("mode", mode.name());
                    m.put("late_ms", Math.max(0, now - e.triggerAtWallMs));
                    audit.accept(m);
                } else {
                    arm(e);
                }
            }
            if (!fires.isEmpty()) {
                saveQuietly();
            }
        }
        deliver(fires, handler);
        return fires.size();
    }

    /**
     * After a reboot ({@code BOOT_COMPLETED} / {@code LOCKED_BOOT_COMPLETED}): reloads the file, re-arms every
     * future entry, and settles the overdue ones in trigger order: an owner ring fires once (or is a missed
     * notification if over {@link #MISSED_AFTER_MS} late), an auto-revert fires, an internal wakeup fires once
     * (or is held if booting into Paused). A second broadcast for the same boot keeps a ringing entry ringing
     * and fires nothing already fired.
     */
    public BootSummary onBootCompleted(long nowWallMs, long nowUptimeMs, Mode mode, FireHandler handler) {
        List<Fire> fires = new ArrayList<>();
        BootSummary summary;
        synchronized (lock) {
            entries.clear();
            int dropped = load();
            int loaded = entries.size();
            long boot = nowWallMs - Math.max(0, nowUptimeMs);
            boolean sameBoot = bootWallMs != 0 && Math.abs(bootWallMs - boot) <= SAME_BOOT_MS;
            int rearmed = 0;
            int held = 0;
            for (TimerEntry e : sorted()) {
                if (e.state == State.RINGING) {
                    if (!sameBoot) {
                        entries.remove(e.id); // it rang before the reboot; the ring ended with it
                        Map<String, Object> m = line("timer.ring_ended", e);
                        m.put("reason", "reboot");
                        audit.accept(m);
                    }
                } else if (e.state == State.HELD) {
                    if (mode == Mode.PAUSED) {
                        held++;
                    } else {
                        entries.remove(e.id);
                        fires.add(new Fire(e, Delivery.WAKE, true));
                        audit.accept(line("timer.released", e));
                    }
                } else if (e.triggerAtWallMs <= nowWallMs) {
                    decide(e, mode, nowWallMs, fires);
                    if (entries.containsKey(e.id) && entries.get(e.id).state == State.HELD) {
                        held++;
                    }
                } else if (arm(e)) {
                    rearmed++;
                }
            }
            bootWallMs = boot;
            saveQuietly(); // before delivery: at most once, and records the boot
            summary = new BootSummary(loaded, rearmed, fires.size(), held, dropped);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("event", "timer.boot");
            m.put("audit_class", "timer");
            m.put("mode", mode.name());
            m.put("uptime_ms", nowUptimeMs);
            m.put("same_boot", sameBoot);
            m.put("loaded", loaded);
            m.put("rearmed", rearmed);
            m.put("fired", fires.size());
            m.put("held", held);
            m.put("dropped", dropped);
            audit.accept(m);
        }
        deliver(fires, handler);
        return summary;
    }

    /** Applies decision 20 to a due SCHEDULED entry: updates {@link #entries} and adds its delivery, if any. */
    private void decide(TimerEntry e, Mode mode, long now, List<Fire> fires) {
        long late = Math.max(0, now - e.triggerAtWallMs);
        boolean overdue = late > OVERDUE_AFTER_MS;
        Delivery d;
        if (e.kind.owner()) {
            if (late > MISSED_AFTER_MS) {
                entries.remove(e.id);
                d = Delivery.MISSED;
            } else {
                entries.put(e.id, e.withState(State.RINGING));
                d = mode == Mode.FULL ? Delivery.RING : Delivery.RING_PLAIN;
            }
        } else if (e.kind == Kind.AUTO_REVERT) {
            entries.remove(e.id);
            d = Delivery.REVERT; // every mode: it restores the owner's settings
        } else if (mode == Mode.PAUSED) {
            entries.put(e.id, e.withState(State.HELD));
            Map<String, Object> m = line("timer.held", e);
            m.put("mode", mode.name());
            audit.accept(m);
            return;
        } else {
            entries.remove(e.id);
            d = Delivery.WAKE;
        }
        fires.add(new Fire(e, d, overdue));
        Map<String, Object> m = line("timer.fired", e);
        m.put("mode", mode.name());
        m.put("delivery", d.name());
        m.put("overdue", overdue);
        m.put("late_ms", late);
        audit.accept(m);
    }

    private void deliver(List<Fire> fires, FireHandler handler) {
        for (Fire f : fires) {
            try {
                handler.fire(f.entry, f.delivery, f.overdue);
            } catch (RuntimeException ex) {
                Map<String, Object> m = line("timer.deliver_failed", f.entry);
                m.put("error", ex.getClass().getSimpleName());
                audit.accept(m);
            }
        }
    }

    // ---- storage and helpers (called under the lock) ----

    /** Replaces {@link #entries} from the file; returns how many stored entries were dropped. */
    private int load() {
        TimerStore.Loaded r = store.load();
        if (r.status == TimerStore.Loaded.Status.MISSING) {
            return 0;
        }
        if (r.status != TimerStore.Loaded.Status.OK) {
            boolean moved = store.quarantine();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("event", "timer.store_rejected");
            m.put("audit_class", "timer");
            m.put("reason", r.status.name().toLowerCase(java.util.Locale.ROOT));
            if (r.error != null) {
                m.put("error", r.error);
            }
            m.put("quarantined", moved);
            audit.accept(m);
            return 0;
        }
        bootWallMs = r.bootWallMs;
        List<TimerEntry> ok = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int dropped = 0;
        for (int i = 0; i < r.entries.size(); i++) {
            TimerEntry e = TimerEntry.fromJson(r.entries.get(i));
            if (e == null || !seen.add(e.id)) {
                dropped++;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("event", "timer.entry_dropped");
                m.put("audit_class", "timer");
                m.put("index", i);
                m.put("reason", e == null ? "invalid" : "duplicate_id");
                audit.accept(m);
                continue;
            }
            ok.add(e);
        }
        ok.sort(ORDER);
        for (TimerEntry e : ok) {
            if (entries.size() >= MAX_ACTIVE) {
                dropped++;
                Map<String, Object> m = line("timer.entry_dropped", e);
                m.put("reason", CAPACITY);
                audit.accept(m);
                continue;
            }
            entries.put(e.id, e);
        }
        return dropped;
    }

    private void saveQuietly() {
        try {
            store.save(sorted(), bootWallMs);
        } catch (IOException ex) {
            // The change holds in memory; the next successful write carries it.
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("event", "timer.store_write_failed");
            m.put("audit_class", "timer");
            m.put("error", ex.getClass().getSimpleName());
            audit.accept(m);
        }
    }

    private boolean arm(TimerEntry e) {
        try {
            alarms.arm(e, e.kind.owner());
            return true;
        } catch (RuntimeException ex) {
            Map<String, Object> m = line("timer.arm_failed", e);
            m.put("error", ex.getClass().getSimpleName());
            audit.accept(m);
            return false;
        }
    }

    private void disarm(String id) {
        try {
            alarms.disarm(id);
        } catch (RuntimeException ex) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("event", "timer.disarm_failed");
            m.put("audit_class", "timer");
            m.put("id", id);
            m.put("error", ex.getClass().getSimpleName());
            audit.accept(m);
        }
    }

    private List<TimerEntry> sorted() {
        List<TimerEntry> l = new ArrayList<>(entries.values());
        l.sort(ORDER);
        return l;
    }

    private static boolean inWindow(long atWallMs, long now) {
        return atWallMs - now >= MIN_DELAY_MS && atWallMs - now <= MAX_AHEAD_MS;
    }

    private String newId() {
        String id;
        do {
            id = "tm_" + Long.toHexString(rng.nextLong() & 0xffffffffffffL);
        } while (entries.containsKey(id));
        return id;
    }

    private Result refuse(Kind kind, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", "timer.refused");
        m.put("audit_class", auditClass(kind));
        m.put("kind", kind.name());
        m.put("reason", reason);
        audit.accept(m);
        return Result.refused(reason);
    }

    private Result refuseId(String event, String id, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", event);
        m.put("audit_class", "timer");
        m.put("id", TimerEntry.validIdent(id) ? id : "invalid");
        m.put("reason", reason);
        audit.accept(m);
        return Result.refused(reason);
    }

    private static String auditClass(Kind k) {
        return k.owner() ? "timer" : "timer_internal";
    }

    /** The structured fields every entry line carries. Never the label. */
    private static Map<String, Object> line(String event, TimerEntry e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", event);
        m.put("audit_class", auditClass(e.kind));
        m.put("id", e.id);
        m.put("kind", e.kind.name());
        m.put("at", e.triggerAtWallMs);
        if (e.goalId != null) {
            m.put("goal", e.goalId);
        }
        if (e.tag != null) {
            m.put("tag", e.tag);
        }
        return m;
    }
}
