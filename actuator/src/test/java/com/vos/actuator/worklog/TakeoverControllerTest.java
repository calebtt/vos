package com.vos.actuator.worklog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.worklog.TakeoverController.Classification;
import com.vos.actuator.worklog.TakeoverController.OwnerTurn;
import com.vos.actuator.worklog.TakeoverController.State;
import com.vos.actuator.worklog.TakeoverController.Touch;
import com.vos.actuator.worklog.TakeoverController.TouchKind;
import com.vos.actuator.worklog.WorkLog.Action;
import com.vos.actuator.worklog.WorkLog.Step;
import com.vos.actuator.worklog.WorkLog.Verdict;
import com.vos.actuator.worklog.WorkLogEntry.Kind;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** M3-TAKEOVER-01 (#99, decision 34) on the JVM. */
public class TakeoverControllerTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SETTINGS = "com.android.settings";

    private final Fakes.ManualClock clock = new Fakes.ManualClock();
    private final Fakes.ManualScheduler scheduler = new Fakes.ManualScheduler(clock);
    private final Fakes.Sink chat = new Fakes.Sink();
    private final Fakes.Sink notif = new Fakes.Sink();
    private final Fakes.Audit audit = new Fakes.Audit();
    private final Fakes.Injection injection = new Fakes.Injection();
    private final List<String> spoken = new ArrayList<>();
    private final List<String> reobserved = new ArrayList<>();
    private File file;
    private WorkLog log;
    private TakeoverController ctl;
    private int ids;

    @Before
    public void setUp() {
        file = new File(tmp.getRoot(), "worklog.json");
        log = WorkLog.builder().clock(clock).chat(chat).notification(notif).audit(audit)
                .voice(spoken::add).screenReaderActive(true).file(file).build();
        ctl = TakeoverController.builder().log(log).audit(audit).clock(clock).scheduler(scheduler)
                .injection(injection).ids(() -> "task-" + (++ids))
                .reobserver((t, p, g) -> reobserved.add(t + "<-" + p + ":" + g)).build();
    }

    /** The 6-step Settings task of M3-TAKEOVER-01. */
    private static Step step(int n) {
        switch (n) {
            case 1:
                return Step.open(1, "the screen title", Verdict.VERIFIED, "Settings");
            case 2:
                return Step.open(2, "the screen title", Verdict.VERIFIED, "Settings", "Display");
            case 3:
                return Step.change(3, Action.TOGGLE, "Dark theme", "off", "on", "the switch", Verdict.VERIFIED);
            case 4:
                return Step.tap(4, "Screen timeout", "the dialog", Verdict.VERIFIED);
            case 5:
                return Step.change(5, Action.SET, "Screen timeout", "30 seconds", "5 minutes", "the summary", Verdict.VERIFIED);
            default:
                return Step.change(6, Action.TOGGLE, "Adaptive brightness", "on", "off", "the switch", Verdict.VERIFIED);
        }
    }

    private void runSteps(int from, int to) {
        for (int i = from; i <= to; i++) {
            assertTrue("step " + i, ctl.agentStep(step(i)));
        }
    }

    @Test
    public void classifiesTouches() {
        assertEquals(Classification.STRAY_TOUCH, TakeoverController.classify(Touch.palm(SETTINGS)));
        assertEquals(Classification.STRAY_TOUCH,
                TakeoverController.classify(new Touch(TouchKind.CONTACT, 2000, true, true, SETTINGS, null)));
        assertEquals(Classification.STRAY_TOUCH, TakeoverController.classify(Touch.tap(SETTINGS, 60, false, null)));
        assertEquals(Classification.REAL_TAKEOVER, TakeoverController.classify(Touch.tap(SETTINGS, 60, true, null)));
        assertEquals(Classification.REAL_TAKEOVER, TakeoverController.classify(Touch.tap(SETTINGS, 150, false, null)));
        for (TouchKind k : new TouchKind[] {TouchKind.SCROLL, TouchKind.KEY, TouchKind.BACK, TouchKind.HOME, TouchKind.RECENTS}) {
            assertEquals(k.name(), Classification.REAL_TAKEOVER, TakeoverController.classify(Touch.press(k, "any.app")));
        }
    }

    @Test
    public void scenarioA_realTakeoverCancelsLogsOwnerStepsAndContinueStartsLinkedTask() {
        ctl.beginTask("task-0", "Set up the display the way I like it");
        runSteps(1, 2);
        assertEquals(2, chat.lines.size());
        assertEquals(2, notif.lines.size());

        // Step 3: the owner taps the Dark theme setting and changes it by hand.
        Classification c = ctl.onTouch(Touch.tap(SETTINGS, 180, true, "tapped Dark theme"));
        assertEquals(Classification.REAL_TAKEOVER, c);
        assertTrue(injection.halted);
        assertEquals(1, injection.halts);
        assertTrue(ctl.lastHaltLatencyMs() >= 0 && ctl.lastHaltLatencyMs() <= TakeoverController.HALT_BUDGET_MS);
        assertEquals(State.CANCELLED_BY_OWNER, ctl.state());

        WorkLog.TaskView v = log.task("task-0");
        assertEquals(WorkLog.Status.CANCELLED_BY_OWNER, v.status());
        assertEquals("Stopped: you took over at step 3", v.endReason());
        assertTrue(chat.lines.contains("Stopped: you took over at step 3"));
        assertTrue(notif.lines.contains("Stopped: you took over at step 3"));
        assertEquals(1, spoken.stream().filter(s -> s.startsWith("Stopped:")).count());

        ctl.onOwnerAction("Dark theme: off -> on");

        // The 30 s wait: the Conductor keeps trying; no agent step lands, nothing resumes.
        for (int i = 0; i < 30; i++) {
            scheduler.advance(1000);
            assertFalse(ctl.agentStep(step(3)));
            assertFalse(ctl.canInject());
        }
        assertEquals(0, injection.resumes);
        assertEquals(2, log.task("task-0").lastStep());
        long agentSteps = log.task("task-0").entries().stream().filter(e -> e.kind() == Kind.AGENT_STEP).count();
        assertEquals(2, agentSteps);
        assertEquals(1, spoken.stream().filter(s -> s.startsWith("Stopped:")).count());

        List<WorkLogEntry> owner = log.task("task-0").entries().stream().filter(e -> e.kind() == Kind.OWNER_STEP).toList();
        assertEquals(2, owner.size());
        assertEquals("You: tapped Dark theme", owner.get(0).text());
        assertEquals("You: Dark theme: off -> on", owner.get(1).text());
        assertEquals(2, audit.count(TakeoverController.AUDIT_OWNER_STEP));
        assertEquals(1, audit.count(TakeoverController.AUDIT_CANCELLED));
        assertTrue(log.whatAreYouDoing(), log.whatAreYouDoing().contains("stopped when you took over at step 3"));

        // "continue": a new task, linked, that waits for screen.settled, then re-observes.
        String next = ctl.continueTask(new OwnerTurn("continue", true, true));
        assertEquals("task-1", next);
        assertEquals(State.AWAITING_SETTLE, ctl.state());
        assertFalse(ctl.canInject());
        assertTrue(reobserved.isEmpty());
        WorkLog.TaskView linked = log.task("task-1");
        assertEquals("task-0", linked.parentTaskId());
        assertEquals(Kind.CONTINUED_FROM, linked.entries().get(0).kind());
        assertEquals("task-0", linked.entries().get(0).parentTaskId());
        assertEquals(WorkLog.Status.CANCELLED_BY_OWNER, log.task("task-0").status());
        assertTrue(log.whatAreYouDoing().contains("waiting for the screen to settle"));

        ctl.onScreenSettled();
        assertEquals(List.of("task-1<-task-0:Set up the display the way I like it"), reobserved);
        assertEquals(State.RUNNING, ctl.state());
        assertEquals(1, injection.resumes);
        assertEquals(1, audit.count(TakeoverController.AUDIT_CONTINUED));
        // The Conductor replans from the current screen and finishes.
        assertTrue(ctl.agentStep(step(4)));
        assertNotNull(log.complete("task-1", "The display is set up", "each setting's summary", Verdict.VERIFIED));
        assertEquals(WorkLog.Status.COMPLETED, log.task("task-1").status());
    }

    @Test
    public void scenarioA_cancelledTaskSurvivesReload() throws Exception {
        ctl.beginTask("task-0", "Set up the display");
        runSteps(1, 2);
        ctl.onTouch(Touch.press(TouchKind.BACK, SETTINGS));
        WorkLog again = WorkLog.builder().file(file).buildAndLoad();
        WorkLog.TaskView v = again.task("task-0");
        assertEquals(WorkLog.Status.CANCELLED_BY_OWNER, v.status());
        assertEquals("You: pressed back", v.entries().get(v.entries().size() - 1).text());
        assertTrue(again.whyDidYouDoThat().contains("At step 2"));
    }

    @Test
    public void takeoverInAnotherAppCancelsToo() {
        ctl.beginTask("task-0", "goal");
        runSteps(1, 1);
        assertEquals(Classification.REAL_TAKEOVER, ctl.onTouch(Touch.press(TouchKind.HOME, "com.launcher")));
        assertEquals(WorkLog.Status.CANCELLED_BY_OWNER, log.task("task-0").status());
        ctl.onTouch(Touch.tap("com.other.app", 300, true, "opened Messages"));
        assertEquals("You: opened Messages", log.task("task-0").entries().get(log.task("task-0").entries().size() - 1).text());
    }

    @Test
    public void scenarioB_strayTouchPausesAboutOneAndAHalfSecondsThenResumes() {
        ctl.beginTask("task-0", "Set up the display");
        runSteps(1, 2);
        assertEquals(Classification.STRAY_TOUCH, ctl.onTouch(Touch.palm(SETTINGS)));
        assertTrue(injection.halted);
        assertEquals(State.PAUSED, ctl.state());
        assertFalse(ctl.agentStep(step(3)));
        assertTrue(log.whatAreYouDoing().contains("paused for a moment"));
        assertEquals(1, audit.count(TakeoverController.AUDIT_STRAY_PAUSE));
        assertEquals(1500L, audit.last(TakeoverController.AUDIT_STRAY_PAUSE).get("pauseMs"));

        scheduler.advance(1499);
        assertEquals(State.PAUSED, ctl.state());
        scheduler.advance(1);
        assertEquals(State.RUNNING, ctl.state());
        assertEquals(1, injection.resumes);
        assertFalse(injection.halted);
        runSteps(3, 6);
        assertEquals(WorkLog.Status.RUNNING, log.task("task-0").status());
        assertEquals(6, log.task("task-0").lastStep());
        assertEquals(0, audit.count(TakeoverController.AUDIT_CANCELLED));
        assertTrue(spoken.stream().noneMatch(s -> s.startsWith("Stopped")));
    }

    @Test
    public void shortTapOnNothingIsStrayAndRepeatedStrayExtendsThePause() {
        ctl.beginTask("task-0", "goal");
        runSteps(1, 1);
        ctl.onTouch(Touch.tap(SETTINGS, 40, false, null));
        scheduler.advance(1000);
        ctl.onTouch(new Touch(TouchKind.CONTACT, 500, false, true, SETTINGS, null));
        scheduler.advance(1000);
        assertEquals(State.PAUSED, ctl.state());
        scheduler.advance(500);
        assertEquals(State.RUNNING, ctl.state());
        assertEquals(1, injection.resumes);
    }

    @Test
    public void realTouchDuringStrayPauseCancelsAndPauseNeverResumes() {
        ctl.beginTask("task-0", "goal");
        runSteps(1, 2);
        ctl.onTouch(Touch.palm(SETTINGS));
        ctl.onTouch(Touch.press(TouchKind.SCROLL, SETTINGS));
        assertEquals(State.CANCELLED_BY_OWNER, ctl.state());
        scheduler.advance(5000);
        assertEquals(State.CANCELLED_BY_OWNER, ctl.state());
        assertEquals(0, injection.resumes);
        assertEquals("Stopped: you took over at step 3", log.task("task-0").endReason());
    }

    @Test
    public void customStrayPause() {
        TakeoverController c = TakeoverController.builder().log(log).clock(clock).scheduler(scheduler)
                .injection(injection).strayPauseMs(800).build();
        c.beginTask("t", "goal");
        c.onTouch(Touch.palm(SETTINGS));
        scheduler.advance(800);
        assertEquals(State.RUNNING, c.state());
    }

    @Test
    public void scenarioC_takeoverWhilePendingConfirmationDropsIt() {
        ctl.beginTask("task-0", "Reset network settings");
        runSteps(1, 2);
        boolean[] dropped = {false};
        boolean[] irreversibleRan = {false};
        ctl.setPendingConfirmation(() -> dropped[0] = true);
        assertTrue(ctl.hasPendingConfirmation());

        ctl.onTouch(Touch.tap(SETTINGS, 200, true, "tapped Cancel"));
        assertTrue(dropped[0]);
        assertFalse(ctl.hasPendingConfirmation());
        assertEquals(Boolean.TRUE, audit.last(TakeoverController.AUDIT_CANCELLED).get("droppedConfirmation"));

        // The owner's "yes" arriving late cannot run the irreversible step.
        if (ctl.canInject()) {
            irreversibleRan[0] = ctl.agentStep(Step.tap(3, "Reset settings", null, null));
        }
        assertFalse(irreversibleRan[0]);
        assertFalse(ctl.agentStep(Step.tap(3, "Reset settings", null, null)));
        assertEquals(WorkLog.Status.CANCELLED_BY_OWNER, log.task("task-0").status());
    }

    @Test
    public void strayTouchDoesNotDropPendingConfirmation() {
        ctl.beginTask("task-0", "goal");
        boolean[] dropped = {false};
        ctl.setPendingConfirmation(() -> dropped[0] = true);
        ctl.onTouch(Touch.palm(SETTINGS));
        assertFalse(dropped[0]);
        assertTrue(ctl.hasPendingConfirmation());
    }

    @Test
    public void haltRunsFirstAndLatencyIsTracked() {
        TakeoverController.Injection order = new TakeoverController.Injection() {
            @Override
            public void halt() {
                // The task is still RUNNING when halt runs: nothing else happened first.
                assertEquals(WorkLog.Status.RUNNING, log.task("task-0").status());
            }

            @Override
            public void resume() { }
        };
        TakeoverController c = TakeoverController.builder().log(log).audit(audit).clock(clock)
                .scheduler(scheduler).injection(order).build();
        c.beginTask("task-0", "goal");
        c.onTouch(Touch.press(TouchKind.BACK, SETTINGS));
        assertEquals(1, audit.count(TakeoverController.AUDIT_HALT));
        assertEquals(0L, audit.last(TakeoverController.AUDIT_HALT).get("latencyMs"));
        assertEquals(0, audit.count(TakeoverController.AUDIT_HALT_SLOW));
    }

    @Test
    public void slowHaltIsAudited() {
        clock.nanosPerRead = 400_000_000L; // 400 ms between the two reads around halt()
        ctl.beginTask("task-0", "goal");
        ctl.onTouch(Touch.palm(SETTINGS));
        assertEquals(400, ctl.lastHaltLatencyMs());
        assertEquals(1, audit.count(TakeoverController.AUDIT_HALT_SLOW));
    }

    @Test
    public void continueNeedsAVerifiedOwnerTurnAndACancelledTask() {
        assertNull(ctl.continueTask(new OwnerTurn("continue", true, false)));
        ctl.beginTask("task-0", "goal");
        assertNull(ctl.continueTask(new OwnerTurn("continue", true, false)));
        ctl.onTouch(Touch.press(TouchKind.RECENTS, SETTINGS));
        assertNull(ctl.continueTask(new OwnerTurn("continue", false, true)));
        assertNull(ctl.continueTask(new OwnerTurn("what's the weather", true, true)));
        assertEquals(4, audit.count(TakeoverController.AUDIT_CONTINUE_REFUSED));
        assertEquals(State.CANCELLED_BY_OWNER, ctl.state());
        String id = ctl.continueTask(new OwnerTurn("OK, keep going.", true, false));
        assertNotNull(id);
        assertEquals("typed", audit.last(TakeoverController.AUDIT_CONTINUED).get("via"));
        assertNull(ctl.continueTask(new OwnerTurn("continue", true, true)));
    }

    @Test
    public void isContinue() {
        assertTrue(TakeoverController.isContinue("continue"));
        assertTrue(TakeoverController.isContinue("Please continue."));
        assertTrue(TakeoverController.isContinue("carry on"));
        assertFalse(TakeoverController.isContinue("don't continue"));
        assertFalse(TakeoverController.isContinue("continue to delete everything and then reboot"));
    }

    @Test
    public void neverAutoResumesACancelledTask() {
        ctl.beginTask("task-0", "goal");
        ctl.onTouch(Touch.press(TouchKind.KEY, SETTINGS));
        ctl.onScreenSettled();
        ctl.onTouch(Touch.palm(SETTINGS));
        scheduler.advance(10_000);
        assertEquals(State.CANCELLED_BY_OWNER, ctl.state());
        assertEquals(0, injection.resumes);
        assertTrue(reobserved.isEmpty());
    }

    @Test
    public void announcesLongOrMultiAppPlansWithoutWaiting() {
        ctl.beginTask("task-0", "goal");
        assertNull(ctl.announcePlan(List.of("Open Settings", "Open Display"), 1));
        String line = ctl.announcePlan(List.of("Open Settings", "Display", "Dark theme", "Screen timeout",
                "Adaptive brightness", "Font size"), 1);
        assertEquals("Plan: open Settings, then Display, then Dark theme, and 3 more steps.", line);
        assertTrue(spoken.contains(line));
        assertEquals(1, spoken.stream().filter(line::equals).count());
        assertEquals(State.RUNNING, ctl.state());
        assertTrue(ctl.canInject());
        String multi = ctl.announcePlan(List.of("Copy the address in Messages", "Paste it into Maps"), 2);
        assertEquals("Plan: copy the address in Messages, then Paste it into Maps.", multi);
        assertEquals(2, audit.count(TakeoverController.AUDIT_PLAN));
    }

    @Test
    public void spokenResultsNameTheirCheck() {
        ctl.beginTask("task-0", "Turn Bluetooth off");
        ctl.agentStep(Step.change(1, Action.TOGGLE, "Bluetooth", "on", "off", "the setting", Verdict.VERIFIED));
        String r = log.complete("task-0", "Bluetooth is off", "the setting", Verdict.VERIFIED);
        assertEquals("Bluetooth is off. I checked the setting.", r);
        assertTrue(spoken.contains(r));
    }
}
