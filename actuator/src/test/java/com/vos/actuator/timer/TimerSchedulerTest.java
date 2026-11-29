package com.vos.actuator.timer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.timer.TimerEntry.Kind;
import com.vos.actuator.timer.TimerEntry.State;
import com.vos.actuator.timer.TimerScheduler.Delivery;
import com.vos.actuator.timer.TimerScheduler.Mode;
import com.vos.actuator.timer.TimerScheduler.Result;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** M2-TIMER-01 (#58) / Shell Contract row 23 (#57), decision 20, on the JVM. */
public class TimerSchedulerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final long MIN = 60_000L;
    private static final long T0 = 1_800_000_000_000L; // a fixed wall clock

    static final class FakeClock implements TimerScheduler.Clock {
        long wall = T0;
        long mono = 5_000;

        @Override
        public long wallMs() {
            return wall;
        }

        @Override
        public long monotonicMs() {
            return mono;
        }

        void advance(long ms) {
            wall += ms;
            mono += ms;
        }
    }

    /** Stands in for AlarmManager: what is armed, and whether as an alarm clock. */
    static final class FakeAlarms implements AlarmScheduler {
        final Map<String, Long> armed = new HashMap<>();
        final Map<String, Boolean> alarmClock = new HashMap<>();
        int arms;
        boolean fail;

        @Override
        public void arm(TimerEntry e, boolean asAlarmClock) {
            if (fail) {
                throw new SecurityException("no exact alarm grant");
            }
            arms++;
            armed.put(e.id, e.triggerAtWallMs);
            alarmClock.put(e.id, asAlarmClock);
        }

        @Override
        public void disarm(String id) {
            armed.remove(id);
        }
    }

    static final class Fired {
        final String id;
        final Kind kind;
        final Delivery delivery;
        final boolean overdue;

        Fired(TimerEntry e, Delivery d, boolean overdue) {
            this.id = e.id;
            this.kind = e.kind;
            this.delivery = d;
            this.overdue = overdue;
        }

        @Override
        public String toString() {
            return id + "/" + kind + "/" + delivery + (overdue ? "/overdue" : "");
        }
    }

    private final FakeClock clock = new FakeClock();
    private FakeAlarms alarms = new FakeAlarms();
    private final AtomicBoolean writable = new AtomicBoolean(true);
    private final List<Map<String, Object>> audit = new ArrayList<>();
    private final List<Fired> fired = new ArrayList<>();
    private final TimerScheduler.FireHandler handler = (e, d, o) -> fired.add(new Fired(e, d, o));

    private File file() {
        return new File(tmp.getRoot(), "de/timers.json");
    }

    private TimerScheduler open() {
        return new TimerScheduler(file(), clock, alarms, writable::get, audit::add);
    }

    private List<String> events() {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> m : audit) {
            out.add((String) m.get("event"));
        }
        return out;
    }

    private Map<String, Object> lastEvent(String event) {
        for (int i = audit.size() - 1; i >= 0; i--) {
            if (event.equals(audit.get(i).get("event"))) {
                return audit.get(i);
            }
        }
        return null;
    }

    private void assertNoLabelInAudit(String label) {
        for (Map<String, Object> m : audit) {
            assertFalse("label leaked into audit: " + m, m.toString().contains(label));
        }
    }

    // ---- offline owner timers and alarms ----

    @Test
    public void aTimerArmsFiresOnceRingsSnoozesAndCancels() {
        TimerScheduler s = open();
        Result r = s.setTimer(10 * MIN, "pasta");
        assertTrue(r.toString(), r.ok);
        assertEquals(Long.valueOf(T0 + 10 * MIN), alarms.armed.get(r.id));
        assertTrue("owner timers use setAlarmClock", alarms.alarmClock.get(r.id));
        assertEquals(1, s.listOwner().size());
        assertEquals("pasta", s.listOwner().get(0).label);
        assertEquals(10 * MIN, s.get(r.id).durationMs);

        clock.advance(10 * MIN);
        assertTrue(s.onAlarmFired(r.id, Mode.FULL, handler));
        assertEquals(1, fired.size());
        assertEquals(Delivery.RING, fired.get(0).delivery);
        assertFalse(fired.get(0).overdue);
        assertEquals(State.RINGING, s.get(r.id).state);
        assertFalse("a repeated alarm never rings twice", s.onAlarmFired(r.id, Mode.FULL, handler));
        assertEquals(1, fired.size());

        assertTrue(s.snooze(r.id, 5 * MIN).ok);
        assertEquals(State.SCHEDULED, s.get(r.id).state);
        assertEquals(1, s.get(r.id).snoozes);
        assertEquals(Long.valueOf(clock.wall + 5 * MIN), alarms.armed.get(r.id));
        assertFalse("an early (stale) alarm is re-armed, not fired", s.onAlarmFired(r.id, Mode.FULL, handler));
        assertEquals("timer.fire_early", events().get(events().size() - 1));
        clock.advance(5 * MIN);
        assertTrue(s.onAlarmFired(r.id, Mode.FULL, handler));
        assertEquals(2, fired.size());

        assertTrue(s.cancel(r.id).ok);
        assertNull(s.get(r.id));
        assertFalse(alarms.armed.containsKey(r.id));
        assertEquals("RINGING", lastEvent("timer.cancelled").get("was"));
        assertEquals(TimerScheduler.NOT_FOUND, s.cancel(r.id).reason);
        assertNoLabelInAudit("pasta");
    }

    @Test
    public void alarmsListSoonestFirstAndCancelDisarms() {
        TimerScheduler s = open();
        Result late = s.setAlarm(T0 + 8 * 60 * MIN, "work");
        Result soon = s.setAlarm(T0 + 30 * MIN, "call\u0007 mum\n");
        Result timer = s.setTimer(60 * MIN, null);
        assertTrue(late.ok && soon.ok && timer.ok);
        List<TimerEntry> list = s.listOwner();
        assertEquals(soon.id, list.get(0).id);
        assertEquals(timer.id, list.get(1).id);
        assertEquals(late.id, list.get(2).id);
        assertEquals("control characters are removed", "call mum", list.get(0).label);
        assertEquals("", list.get(1).label);

        assertTrue(s.cancel(soon.id).ok);
        assertEquals(2, s.listOwner().size());
        assertFalse(alarms.armed.containsKey(soon.id));

        assertEquals(TimerScheduler.BAD_ARGS, s.setAlarm(T0 - MIN, "past").reason);
        assertEquals(TimerScheduler.BAD_ARGS, s.setAlarm(T0 + TimerScheduler.MAX_AHEAD_MS + MIN, "far").reason);
        assertEquals(TimerScheduler.BAD_ARGS, s.setTimer(0, "zero").reason);
        assertEquals(TimerScheduler.WRONG_KIND,
                s.snooze(s.setInternalWakeup(T0 + MIN, "deadline", "g1").id, MIN).reason);
        assertEquals(TimerScheduler.BAD_ARGS, s.snooze(late.id, TimerScheduler.MAX_SNOOZE_MS + 1).reason);
        assertNoLabelInAudit("work");
        assertNoLabelInAudit("mum");
    }

    @Test
    public void internalArgumentsAreChecked() {
        TimerScheduler s = open();
        assertEquals(TimerScheduler.BAD_ARGS, s.setInternalWakeup(T0 + MIN, "launch_missiles", "g1").reason);
        assertEquals(TimerScheduler.BAD_ARGS, s.setInternalWakeup(T0 + MIN, "wake_role", "bad goal id!").reason);
        assertEquals(TimerScheduler.BAD_ARGS, s.setInternalWakeup(T0 + MIN, "wake_role", null).reason);
        assertEquals(TimerScheduler.BAD_ARGS, s.setAutoRevert(MIN, "brightness; rm -rf", null).reason);
        Result w = s.setInternalWakeup(T0 + MIN, "wake_role", "goal-7");
        assertTrue(w.ok);
        assertFalse("internal wakeups use setExactAndAllowWhileIdle", alarms.alarmClock.get(w.id));
        Map<String, Object> set = lastEvent("timer.set");
        assertEquals("timer_internal", set.get("audit_class"));
        assertEquals("goal-7", set.get("goal"));
        assertEquals("wake_role", set.get("tag"));
    }

    // ---- stopwatch ----

    @Test
    public void stopwatchStartLapPauseResumeReset() {
        Stopwatch w = open().stopwatch();
        assertEquals(Stopwatch.State.IDLE, w.state());
        assertFalse(w.pause());
        assertEquals(-1, w.lap());
        assertTrue(w.start());
        assertFalse("already running", w.start());
        clock.advance(1_500);
        assertEquals(1_500, w.lap());
        clock.advance(1_000);
        assertTrue(w.pause());
        clock.advance(60_000); // paused time does not count
        assertEquals(2_500, w.elapsedMs());
        clock.wall -= 3_600_000; // a wall-clock change does not move it
        assertTrue(w.resume());
        clock.advance(500);
        assertEquals(3_000, w.lap());
        assertEquals(List.of(1_500L, 3_000L), w.laps());
        w.reset();
        assertEquals(0, w.elapsedMs());
        assertTrue(w.laps().isEmpty());
        assertEquals(Stopwatch.State.IDLE, w.state());
        assertTrue(events().containsAll(List.of("stopwatch.start", "stopwatch.lap", "stopwatch.pause",
                "stopwatch.resume", "stopwatch.reset")));
    }

    // ---- Paused / Quiet (decision 20) ----

    @Test
    public void pausedOwnerAlarmRingsPlainAutoRevertFiresInternalIsHeldUntilResumeThenFiresOnce() {
        TimerScheduler s = open();
        Result alarm = s.setAlarm(T0 + MIN, "wake up");
        Result revert = s.setAutoRevert(MIN, "brightness", "goal-b");
        Result internal = s.setInternalWakeup(T0 + MIN, "wake_role", "goal-i");
        clock.advance(MIN);

        assertTrue(s.onAlarmFired(alarm.id, Mode.PAUSED, handler));
        assertTrue(s.onAlarmFired(revert.id, Mode.PAUSED, handler));
        assertTrue(s.onAlarmFired(internal.id, Mode.PAUSED, handler));
        assertEquals(2, fired.size());
        assertEquals(Delivery.RING_PLAIN, fired.get(0).delivery);
        assertEquals(Delivery.REVERT, fired.get(1).delivery);
        assertNull("the revert is done", s.get(revert.id));
        assertEquals(State.HELD, s.get(internal.id).state);
        assertEquals("goal-i", lastEvent("timer.held").get("goal"));
        assertFalse("a held entry does not fire again", s.onAlarmFired(internal.id, Mode.PAUSED, handler));

        assertEquals("still paused: nothing released", 0, s.onModeResumed(Mode.PAUSED, handler));
        clock.advance(30 * MIN);
        assertEquals(1, s.onModeResumed(Mode.FULL, handler));
        assertEquals(3, fired.size());
        assertEquals(internal.id, fired.get(2).id);
        assertEquals(Delivery.WAKE, fired.get(2).delivery);
        assertTrue(fired.get(2).overdue);
        assertNull(s.get(internal.id));
        assertEquals("overdue fires once", 0, s.onModeResumed(Mode.FULL, handler));
        assertEquals(3, fired.size());
    }

    @Test
    public void quietRingsPlainAndRunsInternalWakeups() {
        TimerScheduler s = open();
        Result t = s.setTimer(MIN, "tea");
        Result i = s.setInternalWakeup(T0 + MIN, "deadline", "g");
        clock.advance(MIN);
        s.onAlarmFired(t.id, Mode.QUIET, handler);
        s.onAlarmFired(i.id, Mode.QUIET, handler);
        assertEquals(Delivery.RING_PLAIN, fired.get(0).delivery);
        assertEquals(Delivery.WAKE, fired.get(1).delivery);
    }

    @Test
    public void resumeAlsoFiresAnInternalWakeupWhoseAlarmNeverCameAndReArmsFutureOnes() {
        TimerScheduler s = open();
        Result due = s.setInternalWakeup(T0 + MIN, "wake_role", "g1");
        Result later = s.setInternalWakeup(T0 + 120 * MIN, "wake_role", "g2");
        clock.advance(5 * MIN);
        alarms.armed.clear();
        assertEquals(1, s.onModeResumed(Mode.QUIET, handler));
        assertEquals(due.id, fired.get(0).id);
        assertTrue("a future internal wakeup is re-armed at resume", alarms.armed.containsKey(later.id));
    }

    // ---- reboot ----

    @Test
    public void rebootReArmsFutureEntriesAndFiresEachOverdueOneOnceWithoutDuplicates() throws IOException {
        TimerScheduler s = open();
        Result future = s.setAlarm(T0 + 120 * MIN, "morning");
        Result futureInternal = s.setInternalWakeup(T0 + 90 * MIN, "deadline", "g-f");
        Result overdueTimer = s.setTimer(10 * MIN, "oven");
        Result overdueRevert = s.setAutoRevert(5 * MIN, "keep_awake", "g-r");
        Result overdueInternal = s.setInternalWakeup(T0 + 6 * MIN, "wake_role", "g-o");

        // Powered off at T0 + 1 min, back on at T0 + 15 min with a new process and an empty AlarmManager.
        clock.advance(15 * MIN);
        alarms = new FakeAlarms();
        TimerScheduler after = open();
        TimerScheduler.BootSummary b = after.onBootCompleted(clock.wall, 20_000, Mode.FULL, handler);
        assertEquals(5, b.loaded);
        assertEquals(2, b.rearmed);
        assertEquals(3, b.fired);
        assertEquals(Long.valueOf(T0 + 120 * MIN), alarms.armed.get(future.id));
        assertTrue(alarms.alarmClock.get(future.id));
        assertEquals(Long.valueOf(T0 + 90 * MIN), alarms.armed.get(futureInternal.id));
        assertEquals("fired in trigger order", List.of(overdueRevert.id, overdueInternal.id, overdueTimer.id),
                List.of(fired.get(0).id, fired.get(1).id, fired.get(2).id));
        assertEquals(Delivery.REVERT, fired.get(0).delivery);
        assertEquals(Delivery.WAKE, fired.get(1).delivery);
        assertEquals(Delivery.RING, fired.get(2).delivery);
        assertTrue(fired.get(0).overdue && fired.get(1).overdue && fired.get(2).overdue);
        assertEquals(State.RINGING, after.get(overdueTimer.id).state);

        // LOCKED_BOOT_COMPLETED then BOOT_COMPLETED: the second broadcast for the same boot fires nothing.
        clock.advance(2_000);
        TimerScheduler.BootSummary again = after.onBootCompleted(clock.wall, 22_000, Mode.FULL, handler);
        assertEquals(0, again.fired);
        assertEquals(3, fired.size());
        assertEquals("still ringing in the same boot", State.RINGING, after.get(overdueTimer.id).state);

        // The process dies and the same boot's broadcast is replayed from disk: still nothing twice.
        TimerScheduler restarted = open();
        restarted.onBootCompleted(clock.wall, 22_500, Mode.FULL, handler);
        assertEquals(3, fired.size());
        assertEquals(State.RINGING, restarted.get(overdueTimer.id).state);

        // A second reboot: the ring ended with the first one, the future alarm re-arms again.
        clock.advance(MIN);
        alarms = new FakeAlarms();
        TimerScheduler second = open();
        TimerScheduler.BootSummary b2 = second.onBootCompleted(clock.wall, 10_000, Mode.FULL, handler);
        assertEquals(0, b2.fired);
        assertEquals(3, fired.size());
        assertNull(second.get(overdueTimer.id));
        assertEquals(2, b2.rearmed);
        assertNotNull(lastEvent("timer.ring_ended"));
        assertNoLabelInAudit("oven");
        assertNoLabelInAudit("morning");
    }

    @Test
    public void bootingIntoPausedHoldsOverdueInternalWakeupsButStillRevertsAndRings() {
        TimerScheduler s = open();
        Result internal = s.setInternalWakeup(T0 + MIN, "wake_role", "g");
        Result revert = s.setAutoRevert(MIN, "dnd", null);
        Result alarm = s.setAlarm(T0 + 2 * MIN, "a");
        clock.advance(10 * MIN);
        alarms = new FakeAlarms();
        TimerScheduler after = open();
        TimerScheduler.BootSummary b = after.onBootCompleted(clock.wall, 30_000, Mode.PAUSED, handler);
        assertEquals(2, b.fired);
        assertEquals(1, b.held);
        assertEquals(revert.id, fired.get(0).id);
        assertEquals(alarm.id, fired.get(1).id);
        assertEquals(Delivery.RING_PLAIN, fired.get(1).delivery);
        assertEquals(State.HELD, after.get(internal.id).state);

        // Another reboot while still Paused keeps it held; resuming fires it exactly once.
        clock.advance(MIN);
        TimerScheduler again = open();
        assertEquals(1, again.onBootCompleted(clock.wall, 5_000, Mode.PAUSED, handler).held);
        assertEquals(2, fired.size());
        assertEquals(1, again.onModeResumed(Mode.FULL, handler));
        assertEquals(internal.id, fired.get(2).id);
        assertTrue(fired.get(2).overdue);
        TimerScheduler reopened = open();
        assertEquals(0, reopened.onBootCompleted(clock.wall + MIN, 1_000, Mode.FULL, handler).fired);
        assertEquals(3, fired.size());
    }

    @Test
    public void anOwnerAlarmFoundHoursLateAtBootIsAMissedNoticeNotARing() {
        TimerScheduler s = open();
        Result a = s.setAlarm(T0 + MIN, "6:30");
        clock.advance(5 * 60 * MIN);
        alarms = new FakeAlarms();
        open().onBootCompleted(clock.wall, 60_000, Mode.FULL, handler);
        assertEquals(1, fired.size());
        assertEquals(a.id, fired.get(0).id);
        assertEquals(Delivery.MISSED, fired.get(0).delivery);
        assertTrue(open().listActive().isEmpty());
    }

    // ---- fail closed, corruption, capacity ----

    @Test
    public void creationFailsClosedWhileTheAuditIsUnwritableButCancelSnoozeAndRevertStillWork() {
        TimerScheduler s = open();
        Result t = s.setTimer(MIN, "x");
        writable.set(false);
        alarms.armed.clear();
        assertEquals(TimerScheduler.AUDIT_UNWRITABLE, s.setTimer(MIN, "y").reason);
        assertEquals(TimerScheduler.AUDIT_UNWRITABLE, s.setAlarm(T0 + MIN, "y").reason);
        assertEquals(TimerScheduler.AUDIT_UNWRITABLE, s.setInternalWakeup(T0 + MIN, "deadline", "g").reason);
        assertTrue("nothing was armed", alarms.armed.isEmpty());
        assertEquals(1, s.listActive().size());
        assertFalse(s.stopwatch().start());

        assertTrue(s.setAutoRevert(MIN, "brightness", null).ok);
        assertTrue(s.snooze(t.id, MIN).ok);
        assertTrue(s.cancel(t.id).ok);
        assertEquals(1, s.listActive().size());
    }

    @Test
    public void aCorruptFileIsQuarantinedAuditedAndStartsEmpty() throws IOException {
        File f = file();
        f.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write("{\"v\":1,\"entries\":[{\"id\"".getBytes(StandardCharsets.UTF_8));
        }
        TimerScheduler s = open();
        assertTrue(s.listActive().isEmpty());
        Map<String, Object> m = lastEvent("timer.store_rejected");
        assertEquals("unreadable", m.get("reason"));
        assertEquals(true, m.get("quarantined"));
        assertTrue(new File(f.getParentFile(), "timers.json.bad").isFile());
        assertTrue(s.setTimer(MIN, "after").ok);
        assertEquals(1, open().listActive().size());
    }

    @Test
    public void anEditedFileFailsItsChecksumAndIsRejected() throws Exception {
        TimerScheduler s = open();
        s.setAlarm(T0 + 60 * MIN, "real");
        String text = new String(Files.readAllBytes(file().toPath()), StandardCharsets.UTF_8);
        String edited = text.replace(Long.toString(T0 + 60 * MIN), Long.toString(T0 + 61 * MIN));
        assertFalse(text.equals(edited));
        try (FileOutputStream out = new FileOutputStream(file())) {
            out.write(edited.getBytes(StandardCharsets.UTF_8));
        }
        audit.clear();
        assertTrue(open().listActive().isEmpty());
        assertEquals("checksum", lastEvent("timer.store_rejected").get("reason"));
    }

    @Test
    public void invalidOrDuplicateEntriesWithAValidChecksumAreDroppedOneByOne() throws Exception {
        TimerScheduler s = open();
        Result good = s.setAlarm(T0 + 60 * MIN, "keep");
        JSONObject root = new JSONObject(new String(Files.readAllBytes(file().toPath()), StandardCharsets.UTF_8));
        JSONArray arr = root.getJSONArray("entries");
        arr.put(new JSONObject(arr.getJSONObject(0).toString())); // duplicate id
        JSONObject held = new JSONObject(arr.getJSONObject(0).toString());
        held.put("id", "tm_other");
        held.put("state", "HELD"); // only an internal wakeup may be held
        arr.put(held);
        arr.put("not an object");
        root.put("sha256", TimerStore.sha256(TimerStore.signed(arr, root.getLong("boot"))));
        try (FileOutputStream out = new FileOutputStream(file())) {
            out.write(root.toString().getBytes(StandardCharsets.UTF_8));
        }
        audit.clear();
        TimerScheduler reopened = open();
        assertEquals(1, reopened.listActive().size());
        assertEquals(good.id, reopened.listActive().get(0).id);
        assertEquals(3, events().stream().filter("timer.entry_dropped"::equals).count());
    }

    @Test
    public void capacityIsBoundedWithSlotsReservedForAutoRevert() {
        TimerScheduler s = open();
        int ownerCap = TimerScheduler.MAX_ACTIVE - TimerScheduler.REVERT_RESERVE;
        for (int i = 0; i < ownerCap; i++) {
            assertTrue("timer " + i, s.setTimer(MIN + i * 1_000L, "t").ok);
        }
        assertEquals(TimerScheduler.CAPACITY, s.setTimer(MIN, "one too many").reason);
        assertEquals(TimerScheduler.CAPACITY, s.setInternalWakeup(T0 + MIN, "deadline", "g").reason);
        for (int i = 0; i < TimerScheduler.REVERT_RESERVE; i++) {
            assertTrue("revert " + i, s.setAutoRevert(MIN, "brightness", null).ok);
        }
        assertEquals(TimerScheduler.CAPACITY, s.setAutoRevert(MIN, "brightness", null).reason);
        assertEquals(TimerScheduler.MAX_ACTIVE, s.listActive().size());
        assertEquals(TimerScheduler.MAX_ACTIVE, open().listActive().size());
    }

    @Test
    public void anArmFailureOrASaveFailureRefusesTheSetAndLeavesNothingBehind() throws IOException {
        TimerScheduler s = open();
        alarms.fail = true;
        assertEquals(TimerScheduler.CANNOT_ARM, s.setTimer(MIN, "x").reason);
        assertEquals("SecurityException", lastEvent("timer.arm_failed").get("error"));
        assertTrue(s.listActive().isEmpty());
        alarms.fail = false;

        File blocker = new File(tmp.getRoot(), "blocked");
        assertTrue(blocker.createNewFile()); // a file where the directory should be
        TimerScheduler unsaved = new TimerScheduler(new File(blocker, "timers.json"), clock, alarms, writable::get,
                audit::add);
        assertEquals(TimerScheduler.NOT_SAVED, unsaved.setTimer(MIN, "x").reason);
        assertTrue("disarmed again", alarms.armed.isEmpty());
        assertTrue(unsaved.listActive().isEmpty());
    }

    @Test
    public void aThrowingHandlerIsAuditedAndDoesNotStopTheOtherFires() {
        TimerScheduler s = open();
        s.setAutoRevert(MIN, "brightness", null);
        s.setTimer(MIN, "x");
        clock.advance(10 * MIN);
        alarms = new FakeAlarms();
        List<Delivery> seen = new ArrayList<>();
        open().onBootCompleted(clock.wall, 1_000, Mode.FULL, (e, d, o) -> {
            seen.add(d);
            if (d == Delivery.REVERT) {
                throw new IllegalStateException("boom");
            }
        });
        assertEquals(2, seen.size());
        assertEquals("IllegalStateException", lastEvent("timer.deliver_failed").get("error"));
    }

    @Test
    public void anUnknownIdFromTheAlarmManagerIsIgnoredAndAudited() {
        TimerScheduler s = open();
        assertFalse(s.onAlarmFired("tm_gone", Mode.FULL, handler));
        assertFalse(s.onAlarmFired("../../etc", Mode.FULL, handler));
        assertEquals("invalid", lastEvent("timer.fire_stale").get("id"));
        assertTrue(fired.isEmpty());
    }

    @Test
    public void modeParsesTheOwnerSetting() {
        assertEquals(Mode.FULL, Mode.of("full"));
        assertEquals(Mode.QUIET, Mode.of("quiet"));
        assertEquals(Mode.PAUSED, Mode.of("paused"));
        assertEquals(Mode.FULL, Mode.of(null));
    }
}
