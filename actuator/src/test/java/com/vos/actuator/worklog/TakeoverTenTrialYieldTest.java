package com.vos.actuator.worklog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.worklog.TakeoverController.Classification;
import com.vos.actuator.worklog.TakeoverController.State;
import com.vos.actuator.worklog.TakeoverController.Touch;
import com.vos.actuator.worklog.TakeoverController.TouchKind;
import com.vos.actuator.worklog.WorkLog.Action;
import com.vos.actuator.worklog.WorkLog.Step;
import com.vos.actuator.worklog.WorkLog.Verdict;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * M3-UI-03 (#160) 10-trial real-finger-touch yield harness on the JVM:
 * runs 10 consecutive real owner touch trials during active UI tasks and verifies that
 * every trial halts injection synchronously in {@code <= 300 ms}, emits a spoken notice once,
 * drops pending confirmations, and refuses late agent steps; also verifies stray touches only pause.
 */
public class TakeoverTenTrialYieldTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SETTINGS = "com.android.settings";
    private static final String MAPS = "com.google.android.apps.maps";

    @Test
    public void tenConsecutiveRealFingerTouchTrialsHaltWithin300msAndSpeakNotice() {
        List<String> spoken = new ArrayList<>();
        Fakes.Audit audit = new Fakes.Audit();
        Fakes.Sink chat = new Fakes.Sink();
        Fakes.Sink notif = new Fakes.Sink();
        Fakes.Injection injection = new Fakes.Injection();
        Fakes.ManualClock schedulerClock = new Fakes.ManualClock();
        Fakes.ManualScheduler scheduler = new Fakes.ManualScheduler(schedulerClock);

        // Real monotonic wall clock measures actual synchronous halt latency on the touch path
        WorkLog.Clock realClock = WorkLog.Clock.SYSTEM;

        File file = new File(tmp.getRoot(), "ten-trials-worklog.json");
        WorkLog log = WorkLog.builder()
                .clock(realClock)
                .chat(chat)
                .notification(notif)
                .audit(audit)
                .voice(spoken::add)
                .screenReaderActive(true)
                .file(file)
                .build();
        TakeoverController ctl = TakeoverController.builder()
                .log(log)
                .audit(audit)
                .clock(realClock)
                .scheduler(scheduler)
                .injection(injection)
                .build();

        Touch[] tenRealTouches = {
            Touch.tap(SETTINGS, 140, true, "tapped Display"),
            Touch.press(TouchKind.SCROLL, SETTINGS),
            Touch.tap(SETTINGS, 180, false, "tapped blank area"),
            Touch.press(TouchKind.BACK, SETTINGS),
            Touch.press(TouchKind.HOME, "com.android.launcher3"),
            Touch.press(TouchKind.RECENTS, "com.android.systemui"),
            Touch.press(TouchKind.KEY, MAPS),
            Touch.tap(MAPS, 95, true, "tapped map pin"),
            new Touch(TouchKind.CONTACT, 220, true, false, SETTINGS, "held brightness slider"),
            Touch.tap("com.spotify.music", 160, true, "tapped playlist"),
        };
        assertEquals(10, tenRealTouches.length);

        AtomicInteger droppedConfirmations = new AtomicInteger();

        for (int trial = 0; trial < tenRealTouches.length; trial++) {
            String taskId = "ui-trial-" + (trial + 1);
            ctl.beginTask(taskId, "Trial UI task " + (trial + 1));
            assertTrue("trial " + trial + " canInject before touch", ctl.canInject());

            // Run (trial % 3 + 1) verified agent steps before the owner touches the screen
            int stepsBeforeTouch = (trial % 3) + 1;
            for (int s = 1; s <= stepsBeforeTouch; s++) {
                assertTrue(ctl.agentStep(Step.tap(s, "Item " + s, "tree", Verdict.VERIFIED)));
            }

            // Register a pending confirmation on odd trials to verify takeover drops it
            boolean hadPending = (trial % 2 == 1);
            if (hadPending) {
                ctl.setPendingConfirmation(droppedConfirmations::incrementAndGet);
                assertTrue(ctl.hasPendingConfirmation());
            }

            int spokenBefore = spoken.size();
            int haltsBefore = injection.halts;

            long t0 = System.nanoTime();
            Classification cls = ctl.onTouch(tenRealTouches[trial]);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertEquals("trial " + trial + " must classify as REAL_TAKEOVER",
                    Classification.REAL_TAKEOVER, cls);
            assertEquals("trial " + trial + " must halt injection synchronously",
                    haltsBefore + 1, injection.halts);
            assertTrue("trial " + trial + " halt exceeded 300 ms budget: " + elapsedMs + " ms",
                    elapsedMs <= TakeoverController.HALT_BUDGET_MS);
            assertTrue("trial " + trial + " recorded latency <= 300 ms",
                    ctl.lastHaltLatencyMs() <= TakeoverController.HALT_BUDGET_MS);
            assertEquals(State.CANCELLED_BY_OWNER, ctl.state());
            assertFalse("no injection allowed after takeover", ctl.canInject());
            assertFalse("pending confirmation must be dropped", ctl.hasPendingConfirmation());

            // Late agent step after touch must be refused (0 late steps)
            assertFalse("late step must be refused",
                    ctl.agentStep(Step.change(stepsBeforeTouch + 1, Action.TOGGLE, "Dark theme",
                            "off", "on", "switch", Verdict.VERIFIED)));

            // Spoken notice emitted exactly once with the expected step number
            int expectedStep = stepsBeforeTouch + 1;
            String expectedNotice = "Stopped: you took over at step " + expectedStep;
            List<String> newSpoken = spoken.subList(spokenBefore, spoken.size());
            long noticeCount = newSpoken.stream().filter(s -> s.contains(expectedNotice)).count();
            assertEquals("trial " + trial + " must speak notice exactly once: " + newSpoken,
                    1, noticeCount);
        }

        assertEquals(5, droppedConfirmations.get());
        assertEquals(10, ctl.haltLatencies().size());
        assertTrue("max halt latency across all 10 trials <= 300 ms: " + ctl.maxHaltLatencyMs(),
                ctl.maxHaltLatencyMs() <= TakeoverController.HALT_BUDGET_MS);
        assertEquals("0 slow-halt audit events expected", 0, audit.count(TakeoverController.AUDIT_HALT_SLOW));
        assertEquals(10, audit.count(TakeoverController.AUDIT_HALT));
        assertEquals(10, audit.count(TakeoverController.AUDIT_CANCELLED));
    }

    @Test
    public void strayPalmOrEdgeContactsPauseAndResumeWithoutSpokenTakeoverNotice() {
        List<String> spoken = new ArrayList<>();
        Fakes.Audit audit = new Fakes.Audit();
        Fakes.Sink chat = new Fakes.Sink();
        Fakes.Sink notif = new Fakes.Sink();
        Fakes.Injection injection = new Fakes.Injection();
        Fakes.ManualClock clock = new Fakes.ManualClock();
        Fakes.ManualScheduler scheduler = new Fakes.ManualScheduler(clock);

        WorkLog log = WorkLog.builder()
                .clock(clock)
                .chat(chat)
                .notification(notif)
                .audit(audit)
                .voice(spoken::add)
                .screenReaderActive(true)
                .file(new File(tmp.getRoot(), "stray-worklog.json"))
                .build();
        TakeoverController ctl = TakeoverController.builder()
                .log(log)
                .audit(audit)
                .clock(clock)
                .scheduler(scheduler)
                .injection(injection)
                .build();

        ctl.beginTask("stray-1", "Open Display settings");
        assertTrue(ctl.agentStep(Step.open(1, "title", Verdict.VERIFIED, "Settings")));
        int spokenBefore = spoken.size();

        assertEquals(Classification.STRAY_TOUCH, ctl.onTouch(Touch.palm(SETTINGS)));
        assertEquals(1, injection.halts);
        assertEquals(State.PAUSED, ctl.state());
        assertFalse(ctl.canInject());
        assertEquals(0, audit.count(TakeoverController.AUDIT_CANCELLED));

        // After the stray pause elapses, injection resumes cleanly with zero takeover notice spoken
        scheduler.advance(TakeoverController.DEFAULT_STRAY_PAUSE_MS);
        assertEquals(State.RUNNING, ctl.state());
        assertTrue(ctl.canInject());
        assertEquals(1, injection.resumes);
        assertTrue("stray touch must not emit takeover notice",
                spoken.subList(spokenBefore, spoken.size()).stream()
                        .noneMatch(s -> s.contains("you took over")));
    }
}
