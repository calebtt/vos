package com.vos.actuator.worklog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.worklog.ThermalGuard.Action;
import com.vos.actuator.worklog.ThermalGuard.Decision;
import com.vos.actuator.worklog.ThermalGuard.Status;
import com.vos.actuator.worklog.WorkLog.Step;
import com.vos.actuator.worklog.WorkLog.Verdict;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** M3-THERM-01 (#100, §3.5.1) on the JVM. */
public class ThermalGuardTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final Fakes.ManualClock clock = new Fakes.ManualClock();
    private final Fakes.Audit audit = new Fakes.Audit();
    private final Fakes.Sink chat = new Fakes.Sink();
    private final List<String> spoken = new ArrayList<>();
    private File file;
    private WorkLog log;
    private ThermalGuard guard;

    @Before
    public void setUp() {
        file = new File(tmp.getRoot(), "worklog.json");
        log = WorkLog.builder().clock(clock).audit(audit).chat(chat).voice(spoken::add).file(file).build();
        guard = new ThermalGuard(log, audit);
        log.startTask("maps", "Follow the route in Maps", null);
    }

    private Decision step(int n, float headroom, Status status) {
        Decision d = guard.onStep("maps", n, headroom, status);
        if (d.action() != Action.STOP) {
            log.agentStep("maps", Step.tap(n, "Next", "the screen", Verdict.VERIFIED));
        }
        return d;
    }

    @Test
    public void headroomIsLoggedEveryStep() {
        for (int i = 1; i <= 10; i++) {
            assertEquals(Action.PROCEED, step(i, 0.3f + i * 0.01f, Status.NONE).action());
        }
        assertEquals(10, audit.count(ThermalGuard.AUDIT_STEP));
        assertEquals(10, log.task("maps").thermal().size());
        assertEquals(0.4f, log.task("maps").thermal().get(9).headroom(), 1e-6);
        assertEquals(10, audit.last(ThermalGuard.AUDIT_STEP).get("step"));
        assertEquals(0, audit.count(ThermalGuard.AUDIT_SLOWED));
        assertTrue(spoken.isEmpty());
    }

    @Test
    public void atPointEightTheLoopSlowsAndSaysSoOnce() {
        step(1, 0.5f, Status.LIGHT);
        Decision first = step(2, 0.8f, Status.MODERATE);
        assertEquals(Action.SLOW, first.action());
        assertEquals(ThermalGuard.DEFAULT_SLOW_DELAY_MS, first.extraDelayMs());
        assertEquals(ThermalGuard.SLOW_CAPTURE_SCALE, first.captureScale(), 0f);
        assertTrue(first.preferReplay());
        assertEquals(ThermalGuard.SLOW_LINE, first.line());
        for (int i = 3; i <= 20; i++) {
            Decision d = step(i, 0.85f + (i % 3) * 0.03f, Status.MODERATE);
            assertEquals(Action.SLOW, d.action());
            assertNull(d.line());
        }
        assertEquals(1, spoken.stream().filter(ThermalGuard.SLOW_LINE::equals).count());
        assertEquals(1, audit.count(ThermalGuard.AUDIT_SLOWED));
        assertEquals(1, chat.lines.stream().filter(ThermalGuard.SLOW_LINE::equals).count());
        long notices = log.task("maps").entries().stream()
                .filter(e -> e.kind() == WorkLogEntry.Kind.THERMAL_NOTICE).count();
        assertEquals(1, notices);
        // Cooling down lifts the slowdown.
        assertEquals(Action.PROCEED, step(21, 0.6f, Status.LIGHT).action());
    }

    @Test
    public void severeStopsTheTaskHonestlyWithRecordIntact() throws Exception {
        for (int i = 1; i <= 4; i++) {
            step(i, 0.5f, Status.NONE);
        }
        step(5, 0.9f, Status.MODERATE);
        Decision stop = step(6, 0.95f, Status.SEVERE);
        assertEquals(Action.STOP, stop.action());
        assertEquals(ThermalGuard.STOP_LINE, stop.line());
        assertEquals(1, audit.count(ThermalGuard.AUDIT_STOPPED));
        WorkLog.TaskView v = log.task("maps");
        assertEquals(WorkLog.Status.STOPPED_THERMAL, v.status());
        assertEquals(ThermalGuard.STOP_LINE, v.endReason());
        assertEquals(5, v.lastStep());
        assertEquals(6, v.thermal().size());
        assertTrue(spoken.contains(ThermalGuard.STOP_LINE));
        assertTrue(log.whatAreYouDoing().contains("stopped because the phone got too hot"));
        assertFalse(log.whatAreYouDoing().matches(".*\\d\\.\\d.*"));

        // Further steps are refused and the stop is not repeated.
        assertEquals(Action.STOP, guard.onStep("maps", 7, 0.97f, Status.CRITICAL).action());
        assertNull(log.agentStep("maps", Step.tap(7, "Next", null, null)));
        assertEquals(1, audit.count(ThermalGuard.AUDIT_STOPPED));
        assertEquals(1, spoken.stream().filter(ThermalGuard.STOP_LINE::equals).count());

        // No lost task record: it reloads from disk.
        WorkLog again = WorkLog.builder().file(file).buildAndLoad();
        WorkLog.TaskView r = again.task("maps");
        assertEquals(WorkLog.Status.STOPPED_THERMAL, r.status());
        assertEquals(5, r.entries().stream().filter(e -> e.kind() == WorkLogEntry.Kind.AGENT_STEP).count());
        assertEquals(7, r.thermal().size());
        assertEquals("SEVERE", r.thermal().get(5).status());
        assertTrue(again.whyDidYouDoThat().contains("At step 5"));
    }

    @Test
    public void headroomAtOneStopsEvenWithoutSevereStatus() {
        step(1, 0.5f, Status.NONE);
        assertEquals(Action.STOP, step(2, 1.02f, Status.MODERATE).action());
        assertEquals(WorkLog.Status.STOPPED_THERMAL, log.task("maps").status());
    }

    @Test
    public void unknownHeadroomIsLoggedAndStatusDecides() {
        assertEquals(Action.PROCEED, step(1, Float.NaN, Status.NONE).action());
        assertEquals("unknown", audit.last(ThermalGuard.AUDIT_STEP).get("headroom"));
        assertTrue(Float.isNaN(log.task("maps").thermal().get(0).headroom()));
        assertEquals(Action.STOP, step(2, Float.NaN, Status.EMERGENCY).action());
    }

    @Test
    public void slowAnnouncementIsOncePerTask() {
        step(1, 0.85f, Status.MODERATE);
        log.complete("maps", "You arrived", "the route banner", Verdict.SATISFIED);
        guard.taskEnded("maps");
        log.startTask("maps2", "Next route", null);
        guard.onStep("maps2", 1, 0.85f, Status.MODERATE);
        guard.onStep("maps2", 2, 0.86f, Status.MODERATE);
        assertEquals(2, spoken.stream().filter(ThermalGuard.SLOW_LINE::equals).count());
    }

    @Test
    public void platformStatusMapping() {
        assertEquals(Status.NONE, Status.fromPlatform(0));
        assertEquals(Status.SEVERE, Status.fromPlatform(3));
        assertEquals(Status.SHUTDOWN, Status.fromPlatform(6));
        assertEquals(Status.SHUTDOWN, Status.fromPlatform(42));
    }

    @Test
    public void thermalStopAlsoBlocksTakeoverControllerSteps() {
        Fakes.ManualScheduler scheduler = new Fakes.ManualScheduler(clock);
        TakeoverController ctl = TakeoverController.builder().log(log).clock(clock).scheduler(scheduler)
                .injection(new Fakes.Injection()).build();
        ctl.beginTask("maps3", "Drive home");
        assertTrue(ctl.agentStep(Step.tap(1, "Start", null, null)));
        assertEquals(Action.STOP, guard.onStep("maps3", 2, 0.9f, Status.SEVERE).action());
        assertFalse(ctl.canInject());
        assertFalse(ctl.agentStep(Step.tap(2, "Next", null, null)));
    }
}
