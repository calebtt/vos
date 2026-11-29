package com.vos.actuator.timer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The owner's stopwatch ({@code timer.stopwatch}, row 23). Pure monotonic time (the device's
 * {@code elapsedRealtime}, injected), so a wall-clock change never moves it. It lives in memory only:
 * the monotonic clock restarts at boot, so a stopwatch does not survive a reboot. Every operation that
 * changes it writes one audit line; starting needs a writable audit (fail closed), the rest never do.
 */
public final class Stopwatch {
    public enum State { IDLE, RUNNING, PAUSED }

    /** The most laps kept; a further lap is refused. */
    public static final int MAX_LAPS = 99;

    private final LongSupplier clock;
    private final TimerScheduler.AuditGate gate;
    private final Consumer<Map<String, Object>> audit;

    private State state = State.IDLE;
    /** Time accumulated over earlier running spans. */
    private long banked;
    /** When the current running span began (monotonic ms), valid while RUNNING. */
    private long runningSince;
    private final List<Long> laps = new ArrayList<>();

    public Stopwatch(LongSupplier monotonicMs, TimerScheduler.AuditGate gate, Consumer<Map<String, Object>> audit) {
        this.clock = monotonicMs;
        this.gate = gate;
        this.audit = audit;
    }

    public synchronized State state() {
        return state;
    }

    /** The time on the stopwatch now. */
    public synchronized long elapsedMs() {
        return state == State.RUNNING ? banked + Math.max(0, clock.getAsLong() - runningSince) : banked;
    }

    /** The lap splits (the elapsed time at each lap), oldest first. */
    public synchronized List<Long> laps() {
        return Collections.unmodifiableList(new ArrayList<>(laps));
    }

    /** Starts from zero. Refused (false) unless IDLE, or while the audit cannot be written. */
    public synchronized boolean start() {
        if (state != State.IDLE) {
            return false;
        }
        if (!gate.writable()) {
            line("stopwatch.refused", "reason", TimerScheduler.AUDIT_UNWRITABLE);
            return false;
        }
        banked = 0;
        laps.clear();
        runningSince = clock.getAsLong();
        state = State.RUNNING;
        line("stopwatch.start");
        return true;
    }

    public synchronized boolean pause() {
        if (state != State.RUNNING) {
            return false;
        }
        banked = elapsedMs();
        state = State.PAUSED;
        line("stopwatch.pause", "elapsed_ms", banked);
        return true;
    }

    public synchronized boolean resume() {
        if (state != State.PAUSED) {
            return false;
        }
        runningSince = clock.getAsLong();
        state = State.RUNNING;
        line("stopwatch.resume", "elapsed_ms", banked);
        return true;
    }

    /** Records a lap split and returns it, or -1 if not running or the lap list is full. */
    public synchronized long lap() {
        if (state != State.RUNNING || laps.size() >= MAX_LAPS) {
            return -1;
        }
        long t = elapsedMs();
        laps.add(t);
        line("stopwatch.lap", "lap", laps.size(), "elapsed_ms", t);
        return t;
    }

    /** Stops and clears. Always allowed. */
    public synchronized void reset() {
        long was = elapsedMs();
        state = State.IDLE;
        banked = 0;
        laps.clear();
        line("stopwatch.reset", "elapsed_ms", was);
    }

    private void line(String event, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", event);
        m.put("audit_class", "timer");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        audit.accept(m);
    }
}
