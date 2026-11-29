package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.view.accessibility.AccessibilityWindowInfo;
import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.timer.AlarmScheduler;
import com.vos.actuator.timer.TimerEntry;
import com.vos.actuator.timer.TimerScheduler;
import com.vos.actuator.ui.ScreenSettler;
import com.vos.actuator.ui.ScreenSnapshot;
import com.vos.actuator.ui.UiAgentBridge;
import com.vos.actuator.ui.UiLoopController;
import com.vos.actuator.ui.UiNode;
import com.vos.actuator.ui.UiRect;
import com.vos.actuator.ui.UiSafetyGate;
import com.vos.actuator.ui.WindowObservationCodec;
import com.vos.actuator.ui.WindowObservationCodec.WindowKind;
import com.vos.actuator.vault.OwnerVault;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** Seam A (BootCheck timer delivery + mode resume) and Seam B (multi-window observation JSON). */
public class TimerFireAndMultiWindowTest {

    // ---------------------------------------------------------------- Seam A: timers

    private static final class FakeClock implements TimerScheduler.Clock {
        long wall = 1_800_000_000_000L;
        long mono = 1_000L;

        @Override public long wallMs() { return wall; }
        @Override public long monotonicMs() { return mono; }

        void advance(long ms) {
            wall += ms;
            mono += ms;
        }
    }

    private static final class FakeAlarms implements AlarmScheduler {
        final Set<String> armed = new HashSet<>();

        @Override public void arm(TimerEntry entry, boolean alarmClock) { armed.add(entry.id); }
        @Override public void disarm(String id) { armed.remove(id); }
    }

    private static final class Fired {
        final TimerEntry entry;
        final TimerScheduler.Delivery delivery;
        final boolean overdue;

        Fired(TimerEntry entry, TimerScheduler.Delivery delivery, boolean overdue) {
            this.entry = entry;
            this.delivery = delivery;
            this.overdue = overdue;
        }
    }

    private static final class Rig {
        final FakeClock clock = new FakeClock();
        final FakeAlarms alarms = new FakeAlarms();
        final List<Map<String, Object>> audits = new ArrayList<>();
        final List<Fired> fired = new ArrayList<>();
        AgentMode mode = AgentMode.FULL;
        final TimerScheduler scheduler;
        final TimerFireAudit fireAudit;
        final TimerScheduler.FireHandler handler;

        Rig() throws Exception {
            this(null);
        }

        Rig(TimerFireAudit.AlertSink sink) throws Exception {
            File dir = Files.createTempDirectory("vos-timer-fire").toFile();
            scheduler = new TimerScheduler(new File(dir, "timers/schedule.json"), clock, alarms, () -> true,
                    audits::add);
            fireAudit = sink == null ? new TimerFireAudit(audits::add, () -> mode)
                    : new TimerFireAudit(audits::add, () -> mode, sink);
            handler = (e, d, o) -> {
                fired.add(new Fired(e, d, o));
                fireAudit.fire(e, d, o);
            };
        }

        List<Map<String, Object>> events(String event) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> m : audits) {
                if (event.equals(m.get("event"))) {
                    out.add(m);
                }
            }
            return out;
        }
    }

    @Test
    public void timerIdComesFromExtraThenFallsBackToDataUri() {
        assertEquals("t-1", BootCheck.timerIdFrom("t-1", AndroidAlarmScheduler.dataUri("other")));
        assertEquals("t-1", BootCheck.timerIdFrom("  t-1 ", null));
        assertEquals("abc:1.2_x-y", BootCheck.timerIdFrom(null, AndroidAlarmScheduler.dataUri("abc:1.2_x-y")));
        assertEquals("a b/c", BootCheck.timerIdFrom("   ", AndroidAlarmScheduler.dataUri("a b/c")));
        assertNull(BootCheck.timerIdFrom(null, null));
        assertNull(BootCheck.timerIdFrom("", ""));
        assertNull(BootCheck.timerIdFrom(null, "vos-timer://fire/"));
        assertNull(BootCheck.timerIdFrom(null, "https://fire/t-1"));
        assertNull(BootCheck.timerIdFrom(null, "vos-timer://fire/%zz")); // malformed escape
    }

    @Test
    public void ownerTimerFiresThroughBootCheckDispatchInFullAndQuiet() throws Exception {
        Rig rig = new Rig();
        TimerScheduler.Result r = rig.scheduler.setTimer(5_000L, "Pasta for Sam");
        assertTrue(r.ok);
        rig.clock.advance(5_000L);

        String id = BootCheck.timerIdFrom(null, AndroidAlarmScheduler.dataUri(r.id));
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, id, AgentMode.FULL, rig.handler));
        assertEquals(1, rig.fired.size());
        assertEquals(TimerScheduler.Delivery.RING, rig.fired.get(0).delivery);
        assertFalse(rig.fired.get(0).overdue);

        Map<String, Object> d = rig.events(TimerFireAudit.EVENT).get(0);
        assertEquals(r.id, d.get("id"));
        assertEquals("OWNER_TIMER", d.get("kind"));
        assertEquals("RING", d.get("delivery"));
        assertEquals(false, d.get("silent_if_quiet"));
        assertEquals(true, d.get("has_label"));
        assertEquals("full", d.get("mode"));
        // The same alarm again is stale: at most once.
        assertFalse(BootCheck.dispatchTimerFire(rig.scheduler, id, AgentMode.FULL, rig.handler));
        assertEquals(1, rig.fired.size());

        // Quiet: plain ring, no house voice.
        rig.mode = AgentMode.QUIET;
        TimerScheduler.Result q = rig.scheduler.setTimer(2_000L, "");
        rig.clock.advance(2_000L);
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, q.id, AgentMode.QUIET, rig.handler));
        assertEquals(TimerScheduler.Delivery.RING_PLAIN, rig.fired.get(1).delivery);
        Map<String, Object> dq = rig.events(TimerFireAudit.EVENT).get(1);
        assertEquals(true, dq.get("silent_if_quiet"));
        assertEquals(false, dq.get("has_label"));
        assertEquals("quiet", dq.get("mode"));

        // The owner's label never reaches any audit line.
        for (Map<String, Object> m : rig.audits) {
            assertFalse(m.toString(), m.toString().contains("Pasta"));
            assertFalse(m.toString(), m.toString().contains("Sam"));
        }
    }

    @Test
    public void pausedHoldsInternalWakeupUntilResumeThenDeliversOnce() throws Exception {
        Rig rig = new Rig();
        rig.mode = AgentMode.PAUSED;
        TimerScheduler.Result r = rig.scheduler.setInternalWakeup(rig.clock.wall + 5_000L, "wake_role", "goal-1");
        assertTrue(r.ok);
        rig.clock.advance(5_000L);

        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, r.id, AgentMode.PAUSED, rig.handler));
        assertTrue("held, not delivered", rig.fired.isEmpty());
        assertEquals(1, rig.events("timer.held").size());
        assertEquals(TimerEntry.State.HELD, rig.scheduler.get(r.id).state);

        // Still Paused (or no mode): the release hook does nothing.
        assertEquals(0, ActuatorApp.releaseHeldTimers(rig.scheduler, AgentMode.PAUSED, rig.handler));
        assertEquals(0, ActuatorApp.releaseHeldTimers(rig.scheduler, null, rig.handler));
        assertEquals(0, ActuatorApp.releaseHeldTimers(null, AgentMode.FULL, rig.handler));
        assertTrue(rig.fired.isEmpty());

        // Owner resumes to Quiet: the held wakeup fires once, overdue.
        rig.mode = AgentMode.QUIET;
        rig.clock.advance(60_000L);
        assertEquals(1, ActuatorApp.releaseHeldTimers(rig.scheduler, AgentMode.QUIET, rig.handler));
        assertEquals(1, rig.fired.size());
        assertEquals(TimerScheduler.Delivery.WAKE, rig.fired.get(0).delivery);
        assertTrue(rig.fired.get(0).overdue);
        assertEquals(TimerEntry.Kind.INTERNAL_WAKEUP, rig.fired.get(0).entry.kind);
        Map<String, Object> d = rig.events(TimerFireAudit.EVENT).get(0);
        assertEquals("WAKE", d.get("delivery"));
        assertEquals(true, d.get("silent_if_quiet"));
        assertEquals(1, rig.events("timer.released").size());
        assertNull(rig.scheduler.get(r.id));

        // A second resume delivers nothing more.
        assertEquals(0, ActuatorApp.releaseHeldTimers(rig.scheduler, AgentMode.FULL, rig.handler));
        assertEquals(1, rig.fired.size());
    }

    @Test
    public void pausedStillRingsOwnerTimersPlainly() throws Exception {
        Rig rig = new Rig();
        rig.mode = AgentMode.PAUSED;
        TimerScheduler.Result r = rig.scheduler.setTimer(1_000L, "x");
        rig.clock.advance(1_000L);
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, r.id, AgentMode.PAUSED, rig.handler));
        assertEquals(TimerScheduler.Delivery.RING_PLAIN, rig.fired.get(0).delivery);
        assertEquals("paused", rig.events(TimerFireAudit.EVENT).get(0).get("mode"));
    }

    @Test
    public void missingBlankOrUnknownIdIsIgnoredCleanly() throws Exception {
        Rig rig = new Rig();
        TimerScheduler.Result r = rig.scheduler.setTimer(1_000L, "");
        rig.clock.advance(1_000L);
        int before = rig.audits.size();

        assertFalse(BootCheck.dispatchTimerFire(rig.scheduler, null, AgentMode.FULL, rig.handler));
        assertFalse(BootCheck.dispatchTimerFire(rig.scheduler, "   ", AgentMode.FULL, rig.handler));
        assertFalse(BootCheck.dispatchTimerFire(rig.scheduler,
                BootCheck.timerIdFrom(null, null), AgentMode.FULL, rig.handler));
        assertFalse(BootCheck.dispatchTimerFire(null, r.id, AgentMode.FULL, rig.handler));
        assertFalse(BootCheck.dispatchTimerFire(rig.scheduler, r.id, AgentMode.FULL, null));
        assertEquals("no id: the scheduler is never consulted", before, rig.audits.size());

        assertFalse(BootCheck.dispatchTimerFire(rig.scheduler, "no-such-id", AgentMode.FULL, rig.handler));
        assertEquals(1, rig.events("timer.fire_stale").size());
        assertTrue(rig.fired.isEmpty());
        // The real entry is untouched and still fires.
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, r.id, AgentMode.FULL, rig.handler));
        assertEquals(1, rig.fired.size());
    }

    @Test
    public void fireAuditModeMappingAndFailClosedDefaults() throws Exception {
        assertEquals(TimerScheduler.Mode.FULL, TimerFireAudit.schedulerMode(AgentMode.FULL));
        assertEquals(TimerScheduler.Mode.QUIET, TimerFireAudit.schedulerMode(AgentMode.QUIET));
        assertEquals(TimerScheduler.Mode.PAUSED, TimerFireAudit.schedulerMode(AgentMode.PAUSED));
        assertEquals(TimerScheduler.Mode.PAUSED, TimerFireAudit.schedulerMode(null));
        assertFalse(TimerFireAudit.silentIfQuiet(TimerScheduler.Delivery.RING, AgentMode.FULL));
        assertTrue(TimerFireAudit.silentIfQuiet(TimerScheduler.Delivery.RING, AgentMode.QUIET));
        assertTrue(TimerFireAudit.silentIfQuiet(TimerScheduler.Delivery.RING, null));
        assertTrue(TimerFireAudit.silentIfQuiet(TimerScheduler.Delivery.MISSED, AgentMode.FULL));

        // A mode supplier that throws fails closed to Paused; a throwing handler is audited by the scheduler.
        Rig rig = new Rig();
        List<Map<String, Object>> lines = new ArrayList<>();
        TimerFireAudit throwingMode = new TimerFireAudit(lines::add, () -> {
            throw new IllegalStateException("boom");
        });
        TimerScheduler.Result r = rig.scheduler.setTimer(1_000L, "");
        rig.clock.advance(1_000L);
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, r.id, AgentMode.FULL, throwingMode));
        assertEquals("paused", lines.get(0).get("mode"));
        assertEquals(true, lines.get(0).get("silent_if_quiet"));

        TimerScheduler.Result r2 = rig.scheduler.setTimer(1_000L, "");
        rig.clock.advance(1_000L);
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, r2.id, AgentMode.FULL, (e, d, o) -> {
            throw new IllegalStateException("handler");
        }));
        assertEquals(1, rig.events("timer.deliver_failed").size());
    }

    // ---------------------------------------------------------------- Seam A: owner alert (AndroidTimerAlert)

    private static final class Alerted {
        final TimerEntry entry;
        final TimerScheduler.Delivery delivery;
        final boolean silent;

        Alerted(TimerEntry entry, TimerScheduler.Delivery delivery, boolean silent) {
            this.entry = entry;
            this.delivery = delivery;
            this.silent = silent;
        }
    }

    @Test
    public void alertSinkGetsEveryFireAfterAuditWithSilentFlagMatchingTheAuditLine() throws Exception {
        List<Alerted> alerts = new ArrayList<>();
        List<Integer> auditSizeAtAlert = new ArrayList<>();
        Rig[] holder = new Rig[1];
        Rig rig = new Rig((e, d, silent) -> {
            auditSizeAtAlert.add(holder[0].events(TimerFireAudit.EVENT).size());
            alerts.add(new Alerted(e, d, silent));
        });
        holder[0] = rig;

        TimerScheduler.Result full = rig.scheduler.setTimer(1_000L, "Pasta for Sam");
        rig.clock.advance(1_000L);
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, full.id, AgentMode.FULL, rig.handler));

        rig.mode = AgentMode.QUIET;
        TimerScheduler.Result quiet = rig.scheduler.setTimer(1_000L, "");
        rig.clock.advance(1_000L);
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, quiet.id, AgentMode.QUIET, rig.handler));

        TimerScheduler.Result wake = rig.scheduler.setInternalWakeup(rig.clock.wall + 1_000L, "wake_role", "g-1");
        rig.clock.advance(1_000L);
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, wake.id, AgentMode.QUIET, rig.handler));

        assertEquals(3, alerts.size());
        assertEquals("audit line is written before the alert", List.of(1, 2, 3), auditSizeAtAlert);
        List<Map<String, Object>> delivered = rig.events(TimerFireAudit.EVENT);
        for (int i = 0; i < alerts.size(); i++) {
            assertEquals(delivered.get(i).get("silent_if_quiet"), alerts.get(i).silent);
            assertEquals(delivered.get(i).get("delivery"), alerts.get(i).delivery.name());
        }
        assertEquals(TimerScheduler.Delivery.RING, alerts.get(0).delivery);
        assertFalse(alerts.get(0).silent);
        assertEquals("Pasta for Sam", alerts.get(0).entry.label);
        assertEquals(TimerScheduler.Delivery.RING_PLAIN, alerts.get(1).delivery);
        assertTrue(alerts.get(1).silent);
        assertEquals(TimerScheduler.Delivery.WAKE, alerts.get(2).delivery);

        // AndroidTimerAlert's decisions for exactly these fires.
        assertTrue(AndroidTimerAlert.shouldNotify(alerts.get(0).entry, alerts.get(0).delivery));
        assertTrue(AndroidTimerAlert.shouldPlayTone(alerts.get(0).delivery, alerts.get(0).silent));
        assertTrue(AndroidTimerAlert.shouldNotify(alerts.get(1).entry, alerts.get(1).delivery));
        assertFalse(AndroidTimerAlert.shouldPlayTone(alerts.get(1).delivery, alerts.get(1).silent));
        assertFalse(AndroidTimerAlert.shouldNotify(alerts.get(2).entry, alerts.get(2).delivery));
        assertFalse(AndroidTimerAlert.shouldPlayTone(alerts.get(2).delivery, alerts.get(2).silent));
    }

    @Test
    public void throwingAlertSinkIsAuditedWithoutUndoingTheDelivery() throws Exception {
        Rig rig = new Rig((e, d, silent) -> {
            throw new SecurityException("no POST_NOTIFICATIONS for Pasta");
        });
        TimerScheduler.Result r = rig.scheduler.setTimer(1_000L, "Pasta for Sam");
        rig.clock.advance(1_000L);
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, r.id, AgentMode.FULL, rig.handler));

        assertEquals(1, rig.events(TimerFireAudit.EVENT).size());
        List<Map<String, Object>> failed = rig.events(TimerFireAudit.ALERT_FAILED_EVENT);
        assertEquals(1, failed.size());
        assertEquals(r.id, failed.get(0).get("id"));
        assertEquals("RING", failed.get(0).get("delivery"));
        assertEquals("SecurityException", failed.get(0).get("error"));
        assertTrue("the scheduler still sees a clean delivery", rig.events("timer.deliver_failed").isEmpty());
        for (Map<String, Object> m : rig.audits) {
            assertFalse(m.toString(), m.toString().contains("Pasta"));
        }
    }

    @Test
    public void nullAlertSinkAndTwoArgConstructorAreAuditOnly() throws Exception {
        List<Map<String, Object>> lines = new ArrayList<>();
        Rig rig = new Rig();
        TimerScheduler.Result r = rig.scheduler.setTimer(1_000L, "");
        rig.clock.advance(1_000L);
        assertTrue(BootCheck.dispatchTimerFire(rig.scheduler, r.id, AgentMode.FULL,
                new TimerFireAudit(lines::add, () -> AgentMode.FULL, null)));
        assertEquals(1, lines.size());
        assertEquals(TimerFireAudit.EVENT, lines.get(0).get("event"));
        TimerFireAudit.NO_ALERT.alert(null, null, true); // no-op, never throws
    }

    @Test
    public void androidTimerAlertNotifiesOnlyOwnerVisibleDeliveriesAndTonesOnlyFullRing() throws Exception {
        Rig rig = new Rig();
        TimerEntry timer = rig.scheduler.get(rig.scheduler.setTimer(60_000L, "Tea").id);
        for (TimerScheduler.Delivery d : TimerScheduler.Delivery.values()) {
            boolean visible = d == TimerScheduler.Delivery.RING || d == TimerScheduler.Delivery.RING_PLAIN
                    || d == TimerScheduler.Delivery.MISSED;
            assertEquals(d.name(), visible, AndroidTimerAlert.shouldNotify(timer, d));
            assertFalse("silent never makes a sound: " + d, AndroidTimerAlert.shouldPlayTone(d, true));
            assertEquals(d.name(), d == TimerScheduler.Delivery.RING, AndroidTimerAlert.shouldPlayTone(d, false));
        }
        assertFalse(AndroidTimerAlert.shouldNotify(null, TimerScheduler.Delivery.RING));
        assertFalse(AndroidTimerAlert.shouldNotify(timer, null));
        assertFalse(AndroidTimerAlert.shouldPlayTone(null, false));

        // Silent-if-quiet follows mode for RING, and is always true for the plain / missed deliveries.
        for (AgentMode m : AgentMode.values()) {
            for (TimerScheduler.Delivery d : List.of(TimerScheduler.Delivery.RING_PLAIN,
                    TimerScheduler.Delivery.MISSED)) {
                assertFalse(AndroidTimerAlert.shouldPlayTone(d, TimerFireAudit.silentIfQuiet(d, m)));
            }
            assertEquals(m == AgentMode.FULL, AndroidTimerAlert.shouldPlayTone(TimerScheduler.Delivery.RING,
                    TimerFireAudit.silentIfQuiet(TimerScheduler.Delivery.RING, m)));
        }
        assertEquals("vos_timers", AndroidTimerAlert.CHANNEL);
    }

    @Test
    public void androidTimerAlertTitlesAndTextsForTimersAlarmsAndMissed() throws Exception {
        Rig rig = new Rig();
        TimerEntry labeled = rig.scheduler.get(rig.scheduler.setTimer(60_000L, "Pasta for Sam").id);
        TimerEntry plain = rig.scheduler.get(rig.scheduler.setTimer(60_000L, "").id);
        TimerEntry alarm = rig.scheduler.get(rig.scheduler.setAlarm(rig.clock.wall + 3_600_000L, "").id);
        assertEquals(TimerEntry.Kind.OWNER_ALARM, alarm.kind);

        assertEquals("Timer done", AndroidTimerAlert.notificationTitle(labeled, TimerScheduler.Delivery.RING));
        assertEquals("Timer done", AndroidTimerAlert.notificationTitle(plain, TimerScheduler.Delivery.RING_PLAIN));
        assertEquals("Missed timer", AndroidTimerAlert.notificationTitle(plain, TimerScheduler.Delivery.MISSED));
        assertEquals("Alarm", AndroidTimerAlert.notificationTitle(alarm, TimerScheduler.Delivery.RING));
        assertEquals("Missed alarm", AndroidTimerAlert.notificationTitle(alarm, TimerScheduler.Delivery.MISSED));

        // The owner's own label is shown locally to the owner.
        assertEquals("Pasta for Sam", AndroidTimerAlert.notificationText(labeled, TimerScheduler.Delivery.RING));
        assertEquals("Pasta for Sam", AndroidTimerAlert.notificationText(labeled, TimerScheduler.Delivery.MISSED));
        assertEquals("Your timer is up.", AndroidTimerAlert.notificationText(plain, TimerScheduler.Delivery.RING));
        assertEquals("Your alarm is ringing.", AndroidTimerAlert.notificationText(alarm, TimerScheduler.Delivery.RING));
        assertTrue(AndroidTimerAlert.notificationText(plain, TimerScheduler.Delivery.MISSED).contains("phone was off"));
        assertTrue(AndroidTimerAlert.notificationText(alarm, TimerScheduler.Delivery.MISSED).contains("alarm"));
        assertEquals("Timer done", AndroidTimerAlert.notificationTitle(null, TimerScheduler.Delivery.RING));
        assertEquals("Your timer is up.", AndroidTimerAlert.notificationText(null, TimerScheduler.Delivery.RING));
    }

    @Test
    public void androidTimerAlertLabelIsSanitizedForTheNotificationAndNeverAudited() throws Exception {
        assertEquals("", AndroidTimerAlert.safeLabel(null));
        assertEquals("", AndroidTimerAlert.safeLabel(" \t\n "));
        assertEquals("Pasta for Sam", AndroidTimerAlert.safeLabel("  Pasta\n\tfor \u0000Sam\u200e  "));
        assertEquals("Tea \uD83C\uDF75", AndroidTimerAlert.safeLabel("Tea \uD83C\uDF75"));
        String longLabel = "x".repeat(200);
        String cut = AndroidTimerAlert.safeLabel(longLabel);
        assertEquals(TimerEntry.MAX_LABEL, cut.codePointCount(0, cut.length()));
        assertTrue(cut.endsWith("…"));
        assertEquals("y".repeat(TimerEntry.MAX_LABEL), AndroidTimerAlert.safeLabel("y".repeat(TimerEntry.MAX_LABEL)));

        Rig rig = new Rig();
        TimerEntry e = rig.scheduler.get(rig.scheduler.setTimer(60_000L, "Pasta for Sam").id);
        assertEquals("Pasta for Sam", AndroidTimerAlert.notificationText(e, TimerScheduler.Delivery.RING));
        for (boolean posted : new boolean[] {true, false}) {
            Map<String, Object> line = AndroidTimerAlert.alertAuditLine(e, TimerScheduler.Delivery.RING, posted, !posted);
            assertEquals(AndroidTimerAlert.EVENT, line.get("event"));
            assertEquals("timer", line.get("audit_class"));
            assertEquals(e.id, line.get("id"));
            assertEquals("RING", line.get("delivery"));
            assertEquals(posted, line.get("notification_posted"));
            assertEquals(!posted, line.get("tone_played"));
            assertFalse(line.toString(), line.toString().contains("Pasta"));
            assertFalse(line.toString(), line.toString().contains("Sam"));
        }
        Map<String, Object> bad = AndroidTimerAlert.alertAuditLine(null, null, false, false);
        assertEquals("invalid", bad.get("id"));
        assertEquals("unknown", bad.get("delivery"));
    }

    // ---------------------------------------------------------------- Seam B: windows

    /** The exact keys UiObservationSanitizer.parseWindow reads (primary names). */
    private static final Set<String> SANITIZER_KEYS =
            Set.of("window_id", "package", "kind", "layer", "bounds", "secure", "text");
    /** CloudMinimizer.WindowKind names. */
    private static final Set<String> SESSION_KINDS = Set.of(
            "APPLICATION", "SPLIT_SCREEN", "BUBBLE", "OVERLAY", "NOTIFICATION", "IME", "SYSTEM");

    @Test
    public void typeConstantsMatchFrameworkAndKindNamesMatchSession() {
        assertEquals(AccessibilityWindowInfo.TYPE_APPLICATION, WindowObservationCodec.TYPE_APPLICATION);
        assertEquals(AccessibilityWindowInfo.TYPE_INPUT_METHOD, WindowObservationCodec.TYPE_INPUT_METHOD);
        assertEquals(AccessibilityWindowInfo.TYPE_SYSTEM, WindowObservationCodec.TYPE_SYSTEM);
        assertEquals(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                WindowObservationCodec.TYPE_ACCESSIBILITY_OVERLAY);
        assertEquals(AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER,
                WindowObservationCodec.TYPE_SPLIT_SCREEN_DIVIDER);
        assertEquals(AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY,
                WindowObservationCodec.TYPE_MAGNIFICATION_OVERLAY);
        Set<String> names = new HashSet<>();
        for (WindowKind k : WindowKind.values()) {
            names.add(k.name());
        }
        assertEquals(SESSION_KINDS, names);
    }

    @Test
    public void windowKindMapping() {
        int app = AccessibilityWindowInfo.TYPE_APPLICATION;
        assertEquals(WindowKind.APPLICATION, WindowObservationCodec.kindFor(app, "com.a", "A", false, false));
        assertEquals(WindowKind.SPLIT_SCREEN, WindowObservationCodec.kindFor(app, "com.a", "A", true, false));
        assertEquals(WindowKind.OVERLAY, WindowObservationCodec.kindFor(app, "com.a", "A", false, true));
        assertEquals(WindowKind.SYSTEM,
                WindowObservationCodec.kindFor(app, "com.android.systemui", "", false, false));
        assertEquals(WindowKind.BUBBLE,
                WindowObservationCodec.kindFor(app, "com.android.systemui", "Bubbles", false, false));
        assertEquals(WindowKind.IME, WindowObservationCodec.kindFor(
                AccessibilityWindowInfo.TYPE_INPUT_METHOD, "com.kbd", null, false, false));
        assertEquals(WindowKind.SYSTEM, WindowObservationCodec.kindFor(
                AccessibilityWindowInfo.TYPE_SYSTEM, "com.android.systemui", "Status bar", false, false));
        assertEquals(WindowKind.NOTIFICATION, WindowObservationCodec.kindFor(
                AccessibilityWindowInfo.TYPE_SYSTEM, "com.android.systemui", "Notification shade", false, false));
        assertEquals(WindowKind.SYSTEM, WindowObservationCodec.kindFor(
                AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER, null, null, true, false));
        assertEquals(WindowKind.OVERLAY, WindowObservationCodec.kindFor(
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, "com.x", null, false, false));
        assertEquals(WindowKind.OVERLAY, WindowObservationCodec.kindFor(
                AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY, null, null, false, false));
        assertEquals("unknown type fails closed", WindowKind.OVERLAY,
                WindowObservationCodec.kindFor(99, "com.a", "A", false, false));

        // Legacy type strings (the existing 6-arg constructor) map to the same kinds.
        assertEquals(WindowKind.APPLICATION, WindowObservationCodec.kindForLegacyType("application"));
        assertEquals(WindowKind.APPLICATION, WindowObservationCodec.kindForLegacyType(null));
        assertEquals(WindowKind.IME, WindowObservationCodec.kindForLegacyType("input_method"));
        assertEquals(WindowKind.SYSTEM, WindowObservationCodec.kindForLegacyType("system"));
        assertEquals(WindowKind.BUBBLE, WindowObservationCodec.kindForLegacyType("bubble"));
        assertEquals(WindowKind.OVERLAY, WindowObservationCodec.kindForLegacyType("overlay"));
        assertEquals(WindowKind.OVERLAY, WindowObservationCodec.kindForLegacyType("other"));
        for (WindowKind k : WindowKind.values()) {
            WindowKind back = WindowObservationCodec.kindForLegacyType(WindowObservationCodec.legacyType(k));
            assertTrue(k + " -> " + back, back == k
                    || (k == WindowKind.SPLIT_SCREEN && back == WindowKind.APPLICATION)
                    || (k == WindowKind.NOTIFICATION && back == WindowKind.SYSTEM));
        }
    }

    @Test
    public void legacyWindowInfoConstructorStaysCompatible() {
        ScreenSnapshot.WindowInfo w = new ScreenSnapshot.WindowInfo(
                3, "com.a", "overlay", new UiRect(1, 2, 3, 4), false, 7);
        assertEquals("overlay", w.type);
        assertEquals(WindowKind.OVERLAY, w.kind);
        assertTrue(w.texts.isEmpty());
        ScreenSnapshot.WindowInfo d = new ScreenSnapshot.WindowInfo(3, "com.a", null, new UiRect(1, 2, 3, 4), false, 7);
        assertEquals("application", d.type);
        assertEquals(WindowKind.APPLICATION, d.kind);
        // A secure window never keeps text, even if given.
        ScreenSnapshot.WindowInfo s = new ScreenSnapshot.WindowInfo(4, "com.bank", "application",
                new UiRect(0, 0, 10, 10), true, 1, WindowKind.APPLICATION, List.of("Balance 1,234"));
        assertTrue(s.texts.isEmpty());
        assertEquals(0, ScreenSnapshot.builder().build().windows.size());
    }

    @Test
    public void snippetsAreBoundedRedactedAndDeduplicated() {
        List<UiNode> nodes = new ArrayList<>();
        nodes.add(node("e1", "Inbox").build());
        nodes.add(node("e2", "Inbox").build()); // duplicate
        nodes.add(node("e3", "hunter2").password(true).build());
        nodes.add(node("e4", "482913").otpHint(true).build());
        nodes.add(node("e5", "typed draft").editable(true).build());
        nodes.add(node("e6", "secret").secretAutofillHint(true).build());
        nodes.add(node("e7", "hidden").visible(false).build());
        nodes.add(node("e8", "line one\nline two").build());
        nodes.add(node("e9", "x".repeat(200)).build());
        List<String> s = WindowObservationCodec.snippets(nodes, false);
        assertEquals(Arrays.asList("Inbox", "line one line two", "x".repeat(WindowObservationCodec.MAX_SNIPPET_CHARS)), s);
        assertTrue(WindowObservationCodec.snippets(nodes, true).isEmpty());
        assertTrue(WindowObservationCodec.snippets(null, false).isEmpty());

        List<UiNode> many = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            many.add(node("m" + i, "row " + i).build());
        }
        assertEquals(WindowObservationCodec.MAX_SNIPPETS, WindowObservationCodec.snippets(many, false).size());
    }

    @Test
    public void windowJsonMatchesSanitizerSchema() throws Exception {
        ScreenSnapshot.WindowInfo app = new ScreenSnapshot.WindowInfo(11, "com.example.mail", "application",
                new UiRect(0, 100, 1080, 1200), false, 2, WindowKind.SPLIT_SCREEN, List.of("Inbox", "  "));
        ScreenSnapshot.WindowInfo other = new ScreenSnapshot.WindowInfo(12, "com.example.chat", "application",
                new UiRect(0, 1200, 1080, 2400), false, 3, WindowKind.SPLIT_SCREEN, List.of("Hi Alex"));
        ScreenSnapshot.WindowInfo unattributed = new ScreenSnapshot.WindowInfo(13, null, "overlay",
                new UiRect(5, 6, 7, 8), false, 9);
        JSONArray arr = WindowObservationCodec.toJson(List.of(app, other, unattributed), Set.of("com.example.mail"));
        assertEquals(3, arr.length());

        JSONObject a = arr.getJSONObject(0);
        assertEquals(SANITIZER_KEYS, keys(a));
        assertEquals(11, a.getInt("window_id"));
        assertEquals("com.example.mail", a.getString("package"));
        assertEquals("SPLIT_SCREEN", a.getString("kind"));
        assertEquals(2, a.getInt("layer"));
        assertEquals("[0,100,1080,1200]", a.getJSONArray("bounds").toString());
        assertFalse(a.getBoolean("secure"));
        assertEquals("[\"Inbox\"]", a.getJSONArray("text").toString());

        JSONObject b = arr.getJSONObject(1);
        assertEquals("out-of-scope text never crosses", 0, b.getJSONArray("text").length());
        JSONObject c = arr.getJSONObject(2);
        assertEquals("", c.getString("package"));
        assertEquals("OVERLAY", c.getString("kind"));
        assertEquals("[5,6,7,8]", c.getJSONArray("bounds").toString());
    }

    @Test
    public void observeEmitsWindowsArrayInSanitizerContract() throws Exception {
        ScreenSnapshot snap = ScreenSnapshot.builder()
                .treeGen(3).captureEpoch(9).foregroundPackage("com.example.mail").pageTitle("Inbox")
                .displaySize(1080, 2400)
                .addWindow(new ScreenSnapshot.WindowInfo(21, "com.example.mail", "application",
                        new UiRect(0, 0, 1080, 1200), false, 1, WindowKind.SPLIT_SCREEN,
                        List.of("Inbox", "Meeting at 3")))
                .addWindow(new ScreenSnapshot.WindowInfo(22, "com.example.notes", "application",
                        new UiRect(0, 1200, 1080, 2400), false, 1, WindowKind.SPLIT_SCREEN,
                        List.of("Private note")))
                .addWindow(new ScreenSnapshot.WindowInfo(23, "com.example.mail", "overlay",
                        new UiRect(100, 100, 600, 400), false, 5, WindowKind.BUBBLE, List.of("Popup")))
                .addWindow(new ScreenSnapshot.WindowInfo(24, "com.example.bank", "application",
                        new UiRect(0, 0, 10, 10), true, 6, WindowKind.APPLICATION, List.of("Balance")))
                .addNode(UiNode.builder("e1", new UiRect(10, 10, 500, 100)).windowId(21)
                        .windowPkg("com.example.mail").role("text").text("Meeting at 3").build())
                .build();

        List<Map<String, Object>> audits = new ArrayList<>();
        UiAgentBridge bridge = bridge(snap, audits);
        String raw = bridge.observe("turn-1", "{\"apps\":[\"com.example.mail\",\"com.example.bank\"]}");
        JSONObject obs = new JSONObject(raw);
        assertEquals("OK", obs.getString("status"));
        assertFalse("out-of-scope text never crosses the binder", raw.contains("Private note"));
        assertFalse("secure window text never crosses the binder", raw.contains("Balance"));

        JSONArray windows = obs.getJSONArray("windows");
        assertEquals(4, windows.length());
        int[] ids = {21, 22, 23, 24};
        String[] kinds = {"SPLIT_SCREEN", "SPLIT_SCREEN", "BUBBLE", "APPLICATION"};
        for (int i = 0; i < windows.length(); i++) {
            JSONObject w = windows.getJSONObject(i);
            assertEquals(SANITIZER_KEYS, keys(w));
            // Mirror UiObservationSanitizer.parseWindow's reads.
            assertEquals(ids[i], w.optInt("window_id", -1));
            assertTrue(SESSION_KINDS.contains(w.optString("kind", "").trim().toUpperCase()));
            assertEquals(kinds[i], w.getString("kind"));
            assertEquals(4, w.optJSONArray("bounds").length());
            assertTrue(w.get("secure") instanceof Boolean);
            assertTrue(w.get("layer") instanceof Integer);
            assertTrue(w.get("text") instanceof JSONArray);
        }
        assertEquals("[\"Inbox\",\"Meeting at 3\"]", windows.getJSONObject(0).getJSONArray("text").toString());
        assertEquals(0, windows.getJSONObject(1).getJSONArray("text").length());
        assertEquals("[\"Popup\"]", windows.getJSONObject(2).getJSONArray("text").toString());
        assertTrue(windows.getJSONObject(3).getBoolean("secure"));
        assertEquals(0, windows.getJSONObject(3).getJSONArray("text").length());
        assertEquals("[100,100,600,400]", windows.getJSONObject(2).getJSONArray("bounds").toString());
        assertEquals(5, windows.getJSONObject(2).getInt("layer"));
    }

    @Test
    public void observeOmitsWindowsWhenNoneOrSuppressed() throws Exception {
        List<Map<String, Object>> audits = new ArrayList<>();
        ScreenSnapshot plain = ScreenSnapshot.builder().foregroundPackage("com.example.mail").build();
        JSONObject o1 = new JSONObject(bridge(plain, audits).observe("turn-1", "{\"apps\":[\"com.example.mail\"]}"));
        assertEquals("OK", o1.getString("status"));
        assertFalse(o1.has("windows"));

        ScreenSnapshot blocked = ScreenSnapshot.builder()
                .foregroundPackage("com.android.permissioncontroller")
                .addWindow(new ScreenSnapshot.WindowInfo(1, "com.android.permissioncontroller", "application",
                        new UiRect(0, 0, 1080, 2400), true, 1))
                .build();
        JSONObject o2 = new JSONObject(bridge(blocked, audits).observe("turn-1",
                "{\"apps\":[\"com.android.permissioncontroller\"]}"));
        assertFalse("blocked surface reveals no windows", o2.has("windows"));
    }

    private static UiNode.Builder node(String id, String text) {
        return UiNode.builder(id, new UiRect(0, 0, 100, 100)).windowPkg("com.a").role("text").text(text);
    }

    private static Set<String> keys(JSONObject o) {
        Set<String> out = new HashSet<>();
        for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            out.add(it.next());
        }
        return out;
    }

    private static UiAgentBridge bridge(ScreenSnapshot snap, List<Map<String, Object>> audits) {
        UiLoopController.Platform platform = new UiLoopController.Platform() {
            @Override public ScreenSnapshot capture() { return snap; }
            @Override public boolean ownerTookOver() { return false; }
            @Override public boolean tap(int x, int y) { return true; }
            @Override public boolean setText(String elementId, char[] text) { return true; }
            @Override public boolean scrollVector(int sx, int sy, int ex, int ey) { return true; }
            @Override public boolean globalBack() { return true; }
            @Override public boolean globalHome() { return true; }
            @Override public boolean openApp(String pkg) { return true; }
            @Override public boolean confirmVaultFill(OwnerVault.Confirmation level, String summary) { return false; }
        };
        return new UiAgentBridge(platform, new ScreenSettler(0L), new UiSafetyGate(), null, null,
                "turn-1"::equals, () -> false, () -> true, () -> true, audits::add,
                new UiAgentBridge.ActingHook() {
                    @Override public void started(String turnId) { }
                    @Override public void ended(String turnId) { }
                }, () -> 500L);
    }
}
