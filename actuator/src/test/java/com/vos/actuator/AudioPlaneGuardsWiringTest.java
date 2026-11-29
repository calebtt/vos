package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.audio.AudioFocusAnnounceGuard;
import com.vos.actuator.audio.AudioFocusAnnounceGuard.AnnounceKind;
import com.vos.actuator.audio.AudioFocusAnnounceGuard.FocusAction;
import com.vos.actuator.locked.WakeRoutePolicy;
import com.vos.actuator.locked.WakeRoutePolicy.WakeInput;
import com.vos.actuator.locked.WakeRoutePolicy.WakeMicSetting;
import com.vos.actuator.locked.WakeRoutePolicy.WakeOutcome;
import com.vos.actuator.sessionguard.AppAssistStopGuard;
import com.vos.actuator.wake.AssistantRoleGuard;
import com.vos.actuator.wake.AssistantRoleGuard.RoleState;
import com.vos.actuator.wake.WakeAecController;
import com.vos.actuator.wake.WakeSettingsSchema.WakeSettings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.junit.Test;

/** Live wiring of the M4 audio, wake and stop guards into AudioPlane, and AssistantRoleGuard into RoleWatch. */
public class AudioPlaneGuardsWiringTest {

    private static final class FakePlatform implements AudioPlane.Platform {
        boolean call;
        int mode;
        String playing;
        boolean focusGrant = true;
        int focusRequests;
        int focusAbandons;

        @Override public boolean callActive() { return call; }
        @Override public int mode() { return mode; }
        @Override public void setMode(int m) { mode = m; }
        @Override public String setCommunicationDevice() { return "SPEAKER"; }
        @Override public void clearCommunicationDevice() { }
        @Override public String inputDevice() { return "BUILTIN_MIC"; }
        @Override public boolean requestFocus() { focusRequests++; return focusGrant; }
        @Override public void abandonFocus() { focusAbandons++; }
        @Override public String playingMediaPackage() { return playing; }
        @Override public boolean pauseMedia(String pkg) { playing = null; return true; }
        @Override public boolean playMedia(String pkg) { playing = pkg; return true; }
        @Override public boolean isMediaPlaying(String pkg) { return pkg.equals(playing); }
        @Override public void schedule(Runnable task, long delayMs) { }
    }

    private final FakePlatform platform = new FakePlatform();
    private final List<Map<String, Object>> audit = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong(1_000L);
    private final AudioPlane plane = new AudioPlane(platform, audit::add, clock::get);

    private List<Object> events() {
        return audit.stream().map(l -> l.get("event")).collect(Collectors.toList());
    }

    private long count(String event) {
        return audit.stream().filter(l -> event.equals(l.get("event"))).count();
    }

    // ---- ANNOUNCE ----

    @Test
    public void shortAlertDucksIntoAnnounceAndFinishReturnsToIdle() {
        platform.playing = "com.music";
        assertEquals(FocusAction.GRANTED_DUCK, plane.beginAnnounce("a1", AnnounceKind.SHORT_ALERT, "full"));
        assertEquals(AudioPlane.State.ANNOUNCE, plane.state());
        assertEquals(1, platform.focusRequests);
        assertTrue(events().contains(AudioFocusAnnounceGuard.EVENT_BEGIN));

        assertTrue(plane.finishAnnounce("a1"));
        assertEquals(AudioPlane.State.IDLE, plane.state());
        assertEquals(1, platform.focusAbandons);
        assertEquals(2, count("audio.transition"));
        assertFalse(plane.finishAnnounce("a1")); // a second finish touches nothing
        assertEquals(1, platform.focusAbandons);
    }

    @Test
    public void spokenReplyTakesExclusiveFocusAndAbortReturnsToIdle() {
        assertEquals(FocusAction.GRANTED_PAUSE_EXCLUSIVE,
                plane.beginAnnounce("a2", AnnounceKind.SPOKEN_REPLY, "full"));
        assertEquals(AudioPlane.State.ANNOUNCE, plane.state());
        plane.abortAnnounce();
        assertEquals(AudioPlane.State.IDLE, plane.state());
        assertEquals(1, platform.focusAbandons);
        plane.abortAnnounce(); // idle abort does not call the platform
        assertEquals(1, platform.focusAbandons);
    }

    @Test
    public void quietAndPausedRefuseWithoutTouchingFocus() {
        assertEquals(FocusAction.REFUSED_MODE_QUIET_OR_PAUSED,
                plane.beginAnnounce("q", AnnounceKind.SHORT_ALERT, "quiet"));
        assertEquals(FocusAction.REFUSED_MODE_QUIET_OR_PAUSED,
                plane.beginAnnounce("p", AnnounceKind.CRITICAL_SAFETY, "paused"));
        assertEquals(AudioPlane.State.IDLE, plane.state());
        assertEquals(0, platform.focusRequests);
        // Critical safety may still speak in Quiet.
        assertEquals(FocusAction.GRANTED_PAUSE_EXCLUSIVE,
                plane.beginAnnounce("c", AnnounceKind.CRITICAL_SAFETY, "quiet"));
        assertEquals(AudioPlane.State.ANNOUNCE, plane.state());
    }

    @Test
    public void activeCallRefusesAnnounce() {
        platform.call = true;
        assertEquals(FocusAction.REFUSED_IN_CALL, plane.beginAnnounce("a", AnnounceKind.SHORT_ALERT, "full"));
        assertEquals(AudioPlane.State.IDLE, plane.state());
        assertEquals(0, platform.focusRequests);
        assertEquals(0, platform.focusAbandons);
    }

    @Test
    public void overlappingAnnounceIsRefusedAndCannotReleaseTheFirst() {
        plane.beginAnnounce("a1", AnnounceKind.SHORT_ALERT, "full");
        assertEquals(FocusAction.REFUSED_OVERLAP, plane.beginAnnounce("a2", AnnounceKind.SPOKEN_REPLY, "full"));
        assertEquals(1, count("audio.refused"));
        assertFalse(plane.finishAnnounce("a2"));
        assertEquals(AudioPlane.State.ANNOUNCE, plane.state());
        assertEquals(0, platform.focusAbandons);
    }

    @Test
    public void focusDeniedStaysIdle() {
        platform.focusGrant = false;
        assertEquals(FocusAction.REFUSED_FOCUS_DENIED, plane.beginAnnounce("a", AnnounceKind.SHORT_ALERT, "full"));
        assertEquals(AudioPlane.State.IDLE, plane.state());
    }

    @Test
    public void cannotSummonDuringAnnounce() {
        plane.beginAnnounce("a1", AnnounceKind.SHORT_ALERT, "full");
        assertNull(plane.summon("hardware"));
        assertEquals(AudioPlane.State.ANNOUNCE, plane.state());
        plane.finishAnnounce("a1");
        assertNotNull(plane.summon("hardware"));
        assertEquals(AudioPlane.State.CAPTURE, plane.state());
    }

    @Test
    public void cannotAnnounceDuringCapture() {
        String turn = plane.summon("hardware");
        assertNotNull(turn);
        int requests = platform.focusRequests;
        assertEquals(FocusAction.REFUSED_OVERLAP, plane.beginAnnounce("a", AnnounceKind.CRITICAL_SAFETY, "full"));
        assertEquals(AudioPlane.State.CAPTURE, plane.state());
        assertEquals(requests, platform.focusRequests);
        assertTrue(plane.end(turn, "done"));
        assertEquals(AudioPlane.State.IDLE, plane.state());
    }

    // ---- APP_ASSIST ----

    @Test
    public void stopInvalidatesTheTokenImmediatelyAndReturnsToIdle() {
        AppAssistStopGuard.AssistToken token = plane.beginAppAssist("turn-1", "com.example.app");
        assertNotNull(token);
        assertEquals(AudioPlane.State.APP_ASSIST, plane.state());
        assertTrue(plane.canExecuteAppAssistStep(token));
        assertNull(plane.summon("hardware")); // the plane is held
        assertNull(plane.beginAppAssist("turn-2", "com.other"));

        AppAssistStopGuard.StopResult r = plane.stopAppAssist("user_stop");
        assertTrue(r.stopped());
        assertEquals(AudioPlane.State.IDLE, plane.state());
        assertFalse(plane.canExecuteAppAssistStep(token));
        assertFalse(plane.finishAppAssist(token));
        assertEquals(1, count(AppAssistStopGuard.AUDIT_STOPPED));
        assertFalse(plane.stopAppAssist("user_stop").stopped()); // nothing active
        assertEquals(AudioPlane.State.IDLE, plane.state());
    }

    @Test
    public void concurrentStopAllowsZeroPostStopSteps() throws Exception {
        AppAssistStopGuard.AssistToken token = plane.beginAppAssist("turn-1", "com.example.app");
        CountDownLatch stopped = new CountDownLatch(1);
        AtomicInteger postStopSteps = new AtomicInteger();
        Thread executor = new Thread(() -> {
            try {
                stopped.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            for (int i = 0; i < 1000; i++) {
                if (plane.canExecuteAppAssistStep(token)) {
                    postStopSteps.incrementAndGet();
                }
            }
        });
        executor.start();
        Thread stopper = new Thread(() -> {
            plane.stopAppAssist("barge_in");
            stopped.countDown();
        });
        stopper.start();
        stopper.join();
        executor.join();
        assertEquals(0, postStopSteps.get());
        assertEquals(AudioPlane.State.IDLE, plane.state());
    }

    @Test
    public void finishReturnsToIdleAndANewSessionCanStart() {
        AppAssistStopGuard.AssistToken token = plane.beginAppAssist("turn-1", "com.example.app");
        clock.addAndGet(250);
        assertTrue(plane.finishAppAssist(token));
        assertEquals(AudioPlane.State.IDLE, plane.state());
        Map<String, Object> finished = audit.stream()
                .filter(l -> AppAssistStopGuard.AUDIT_FINISHED.equals(l.get("event"))).findFirst().orElseThrow();
        assertEquals(250L, finished.get("duration_ms"));
        AppAssistStopGuard.AssistToken next = plane.beginAppAssist("turn-2", "com.example.app");
        assertNotNull(next);
        assertFalse(plane.canExecuteAppAssistStep(token)); // the old token stays stale
        assertTrue(plane.canExecuteAppAssistStep(next));
    }

    @Test
    public void callActiveRefusesAppAssist() {
        platform.call = true;
        assertNull(plane.beginAppAssist("turn-1", "com.example.app"));
        assertEquals(AudioPlane.State.IDLE, plane.state());
        assertEquals(1, count("audio.refused"));
        assertEquals(0, count(AppAssistStopGuard.AUDIT_STARTED));
    }

    @Test
    public void appAssistAndAnnounceExcludeEachOther() {
        AppAssistStopGuard.AssistToken token = plane.beginAppAssist("turn-1", "com.example.app");
        assertEquals(FocusAction.REFUSED_OVERLAP, plane.beginAnnounce("a", AnnounceKind.SHORT_ALERT, "full"));
        plane.finishAppAssist(token);
        plane.beginAnnounce("a", AnnounceKind.SHORT_ALERT, "full");
        assertNull(plane.beginAppAssist("turn-2", "com.example.app"));
    }

    // ---- Wake ----

    private static WakeInput wake(String mode, boolean bfu) {
        return new WakeInput(mode, true, bfu, false, true, false, WakeMicSetting.PHONE_MIC, false, false);
    }

    @Test
    public void fullModeWithHardwareAecListensWithAec() {
        AudioPlane.WakeEvaluation e = plane.evaluateWake(
                wake("full", false), false, WakeSettings.defaults(), true, true, false);
        assertTrue(e.micOpens());
        assertEquals(WakeOutcome.LISTEN_PHONE_MIC, e.routeDecision().outcome());
        assertEquals(WakeAecController.Status.AEC_HARDWARE_ACTIVE, e.aecDecision().status());
        assertEquals(1, count(WakeRoutePolicy.AUDIT_EVENT));
        assertEquals(1, count(WakeAecController.AUDIT_EVENT));
    }

    @Test
    public void quietModeRefusesAndConfiguresNoStream() {
        AudioPlane.WakeEvaluation e = plane.evaluateWake(
                wake("quiet", false), false, WakeSettings.defaults(), true, true, false);
        assertFalse(e.micOpens());
        assertEquals(WakeOutcome.REFUSED_MODE_QUIET_OR_PAUSED, e.routeDecision().outcome());
        assertNull(e.aecDecision());
        assertEquals(0, count(WakeAecController.AUDIT_EVENT));
    }

    @Test
    public void beforeFirstUnlockWakeWaitsButDirectSummonListens() {
        AudioPlane.WakeEvaluation e = plane.evaluateWake(
                wake("full", true), false, WakeSettings.defaults(), false, false, false);
        assertEquals(WakeOutcome.REFUSED_BFU_WAIT_UNLOCK, e.routeDecision().outcome());
        assertNull(e.aecDecision());

        AudioPlane.WakeEvaluation summon = plane.evaluateWake(
                wake("full", true), true, WakeSettings.defaults(), false, false, false);
        assertEquals(WakeOutcome.LISTEN_PHONE_MIC, summon.routeDecision().outcome());
        assertEquals(WakeAecController.Status.AEC_SOFTWARE_FALLBACK, summon.aecDecision().status());
    }

    @Test
    public void legacyConstructorStillWires() {
        AudioPlane legacy = new AudioPlane(platform, audit::add);
        AppAssistStopGuard.AssistToken token = legacy.beginAppAssist("t", "com.example.app");
        assertTrue(legacy.finishAppAssist(token));
        assertEquals(AudioPlane.State.IDLE, legacy.state());
    }

    // ---- RoleWatch + AssistantRoleGuard ----

    private boolean held;
    private boolean noticeShown;
    private final List<Map<String, Object>> roleAudit = new ArrayList<>();
    private final RoleWatch roleWatch = new RoleWatch(new RoleWatch.Platform() {
        @Override public boolean holdsAssistantRole() { return held; }
        @Override public void showNotice() { noticeShown = true; }
        @Override public void clearNotice() { noticeShown = false; }
    }, roleAudit::add);

    @Test
    public void roleWatchTracksSetupActiveLostAndRestored() {
        assertNull(roleWatch.lastObservation());

        assertFalse(roleWatch.check("actuator start"));
        assertEquals(RoleState.NEEDS_SETUP, roleWatch.lastObservation().state());
        assertEquals(AssistantRoleGuard.SETUP_PROMPT, roleWatch.lastObservation().setupPrompt());
        assertTrue(noticeShown);
        assertEquals(AssistantRoleGuard.AUDIT_NEEDS_SETUP, roleAudit.get(0).get("guard_event"));

        held = true;
        assertTrue(roleWatch.check("assistant service ready"));
        assertEquals(RoleState.ACTIVE, roleWatch.lastObservation().state());
        assertTrue(roleWatch.lastObservation().summonAllowed());
        assertEquals(AssistantRoleGuard.AUDIT_GRANTED, roleAudit.get(1).get("guard_event"));

        held = false;
        roleWatch.check("assistant service shut down");
        AssistantRoleGuard.RoleObservation lost = roleWatch.lastObservation();
        assertEquals(RoleState.LOST_ROLE, lost.state());
        assertEquals(AssistantRoleGuard.LOST_NOTICE, lost.ownerNotice());
        assertTrue(lost.notifyOwner());
        assertEquals(1, roleWatch.lostCount());
        assertEquals(AssistantRoleGuard.AUDIT_LOST, roleAudit.get(2).get("guard_event"));
        assertEquals(1, roleAudit.get(2).get("lost_count"));

        roleWatch.check("boot"); // still lost: no second notice, no audit
        assertEquals(RoleState.LOST_ROLE, roleWatch.lastObservation().state());
        assertNull(roleWatch.lastObservation().ownerNotice());
        assertEquals(3, roleAudit.size());

        held = true;
        roleWatch.check("assistant service ready");
        assertEquals(RoleState.ACTIVE, roleWatch.lastObservation().state());
        assertEquals(AssistantRoleGuard.AUDIT_RESTORED, roleAudit.get(3).get("guard_event"));
        assertEquals(4, roleAudit.size());
        assertEquals(1, roleWatch.lostCount());
        for (Map<String, Object> l : roleAudit) {
            assertEquals("role.assistant", l.get("event")); // one line per change, as before
        }
    }

    @Test
    public void roleHeldAtFirstCheckIsActiveWithNoGuardEvent() {
        held = true;
        assertTrue(roleWatch.check("actuator start"));
        assertEquals(RoleState.ACTIVE, roleWatch.lastObservation().state());
        assertEquals(1, roleAudit.size());
        assertFalse(roleAudit.get(0).containsKey("guard_event"));
        assertEquals(0, roleWatch.lostCount());
    }
}
