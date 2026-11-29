package com.vos.session.planning;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.session.planning.AppInteropLadder.CompletionVerdict;
import com.vos.session.planning.AppInteropLadder.Decision;
import com.vos.session.planning.AppInteropLadder.Path;
import com.vos.session.planning.AppInteropLadder.ProbeState;
import com.vos.session.planning.AppInteropLadder.Violation;
import com.vos.session.planning.MapLookAroundPlanner.Action;
import com.vos.session.planning.MapLookAroundPlanner.Direction;
import com.vos.session.planning.MapLookAroundPlanner.GateFailure;
import com.vos.session.planning.MapLookAroundPlanner.MapFrame;
import com.vos.session.planning.MapLookAroundPlanner.PlanStep;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class AppInteropAndMapLookAroundTest {

    @Test
    public void spotifyLadderEnforcesTypedFirstThenDuplexWithAuditThenVisionWithEscalation() {
        List<Map<String, Object>> audit = new ArrayList<>();
        AppInteropLadder ladder = new AppInteropLadder(audit::add);

        // 1. Typed interop available -> MUST be selected first
        ProbeState typedAvail = new ProbeState(
                "spot.ai_podcast", "com.spotify.music", 108001L, false,
                true, false, false,
                true, false, false,
                false, false);
        Decision d1 = ladder.selectNext(typedAvail);
        assertEquals(Path.TYPED_INTEROP, d1.chosenPath());
        assertTrue(d1.allowed());

        // Malformed claim: claiming TYPED_INTEROP succeeded when it was never attempted fails closed
        CompletionVerdict fakeTyped = ladder.verifyCompletion(typedAvail, Path.TYPED_INTEROP, true, false);
        assertFalse(fakeTyped.accepted());
        assertEquals(Violation.CLAIMED_PATH_NOT_VERIFIED, fakeTyped.violation());

        // Skipping available typed interop fails M3-SPOT-01 completion gate
        CompletionVerdict skippedTyped = ladder.verifyCompletion(typedAvail, Path.VISION_TAP, true, false);
        assertFalse(skippedTyped.accepted());
        assertEquals(Violation.SKIPPED_AVAILABLE_TYPED, skippedTyped.violation());

        // 2. Typed unavailable, duplex available -> APP_ASSISTANT_DUPLEX + APP_ASSIST audited
        audit.clear();
        ProbeState duplexAvail = new ProbeState(
                "spot.ai_podcast", "com.spotify.music", 108001L, false,
                false, false, false,
                true, false, false,
                false, false);
        Decision d2 = ladder.selectNext(duplexAvail);
        assertEquals(Path.APP_ASSISTANT_DUPLEX, d2.chosenPath());
        assertTrue(d2.appAssistAudited());
        assertTrue("APP_ASSIST must be audited when duplex is used",
                audit.stream().anyMatch(ev -> AppInteropLadder.EVENT_APP_ASSIST.equals(ev.get("event"))));

        // Claiming APP_ASSISTANT_DUPLEX without attempting/succeeding fails closed
        CompletionVerdict fakeDuplex = ladder.verifyCompletion(duplexAvail, Path.APP_ASSISTANT_DUPLEX, true, false);
        assertFalse(fakeDuplex.accepted());
        assertEquals(Violation.CLAIMED_PATH_NOT_VERIFIED, fakeDuplex.violation());

        // Skipping available unattempted duplex to VISION_TAP fails closed
        CompletionVerdict skippedDuplex = ladder.verifyCompletion(duplexAvail, Path.VISION_TAP, true, false);
        assertFalse(skippedDuplex.accepted());
        assertEquals(Violation.SKIPPED_AVAILABLE_DUPLEX, skippedDuplex.violation());

        // 3. Duplex absent -> clean fallthrough to VISION_TAP (not a hard fail for missing voice UI)
        ProbeState visionAmbiguous = new ProbeState(
                "spot.ai_podcast", "com.spotify.music", 108001L, false,
                false, false, false,
                false, false, false,
                true, false);
        Decision d3 = ladder.selectNext(visionAmbiguous);
        assertEquals(Path.VISION_TAP, d3.chosenPath());
        assertTrue("ambiguous same-type Spotify titles must request multimodal escalation",
                d3.requireMultimodalEscalation());

        // Ambiguous vision without escalation fails even when blindTappedAmbiguous=false
        CompletionVerdict unescalatedAmbig = ladder.verifyCompletion(visionAmbiguous, Path.VISION_TAP, true, false);
        assertFalse(unescalatedAmbig.accepted());
        assertEquals(Violation.BLIND_TAP_ON_AMBIGUOUS_TARGET, unescalatedAmbig.violation());

        // Simultaneous blind tap is rejected even if escalatedMultimodal=true
        ProbeState visionEscalated = new ProbeState(
                "spot.ai_podcast", "com.spotify.music", 108001L, false,
                false, false, false,
                false, false, false,
                true, true);
        CompletionVerdict escalatedBlind = ladder.verifyCompletion(visionEscalated, Path.VISION_TAP, true, true);
        assertFalse(escalatedBlind.accepted());
        assertEquals(Violation.BLIND_TAP_ON_AMBIGUOUS_TARGET, escalatedBlind.violation());

        // Intent-only claim with no oracle fails gate
        CompletionVerdict intentOnly = ladder.verifyCompletion(visionAmbiguous, Path.INTENT_PROBE, true, false);
        assertFalse(intentOnly.accepted());
        assertEquals(Violation.INTENT_ONLY_NO_ORACLE, intentOnly.violation());

        // Requiring a version pin fails immediately
        ProbeState pinned = new ProbeState(
                "spot.ai_podcast", "com.spotify.music", 108001L, true,
                false, false, false,
                false, false, false,
                false, false);
        Decision dPin = ladder.selectNext(pinned);
        assertFalse(dPin.allowed());
        assertEquals(Violation.VERSION_PIN_REQUIRED, dPin.violation());

        // Escalated vision + oracle verified (without blind tap) passes with logged versionCode
        CompletionVerdict ok = ladder.verifyCompletion(visionEscalated, Path.VISION_TAP, true, false);
        assertTrue(ok.accepted());
        assertEquals(108001L, ok.loggedVersionCode());
    }

    @Test
    public void mapLookAroundAutonomouslyPansReorientsZoomsAndAnswersWithoutDriverPrompt() {
        List<Map<String, Object>> audit = new ArrayList<>();
        MapLookAroundPlanner planner = new MapLookAroundPlanner("map.left_entrance", audit::add);

        // Step 0: target off-viewport with NONE suggested -> default autonomous PAN AHEAD
        PlanStep s0 = planner.nextStep(new MapFrame(0, false, false, false, Direction.NONE, true, false, false));
        assertEquals(Action.PAN, s0.action());
        assertEquals(Direction.AHEAD, s0.direction());
        assertTrue(s0.autonomousExplore());
        assertFalse(s0.readyToSpeak());

        // Step 1: default PAN AHEAD stalled -> REORIENT opposite (BACK, never NONE!)
        PlanStep s1 = planner.nextStep(new MapFrame(1, false, false, false, Direction.NONE, false, false, false));
        assertEquals(Action.REORIENT, s1.action());
        assertEquals(Direction.BACK, s1.direction());

        // Step 2: target now visible, needs entrance/lot zoom -> ZOOM_IN
        PlanStep s2 = planner.nextStep(new MapFrame(2, true, false, false, Direction.NONE, true, false, false));
        assertEquals(Action.ZOOM_IN, s2.action());

        // Step 3: target visible with detail -> ANSWER
        PlanStep s3 = planner.nextStep(new MapFrame(3, true, true, false, Direction.NONE, true, false, false));
        assertEquals(Action.ANSWER, s3.action());
        assertTrue(s3.readyToSpeak());

        assertEquals(3, planner.exploreStepsTaken());
        assertEquals(4, planner.scratchpad().size());
        assertEquals(GateFailure.NONE, planner.evaluateGate(false, false, false));

        // M3-MAP-01 / M3-MAP-02 intelligence bar failures
        assertEquals(GateFailure.STATIC_ANSWER_OFF_VIEWPORT, planner.evaluateGate(true, false, false));
        assertEquals(GateFailure.ASKED_DRIVER_TO_PAN, planner.evaluateGate(false, true, false));
        assertEquals(GateFailure.REROUTE_WITHOUT_ORACLE, planner.evaluateGate(false, false, true));

        // Audit lines contain structured tokens only
        assertEquals(4, audit.size());
        for (Map<String, Object> ev : audit) {
            assertEquals(MapLookAroundPlanner.EVENT_STEP, ev.get("event"));
            assertEquals("map.left_entrance", ev.get("taskId"));
        }
    }

    @Test
    public void mapLookAroundHoldsPendingRerouteWithoutBurningBudgetAndHandlesZoomStallSafely() {
        // Pending reroute on visible detailed pin holds via AWAIT_REROUTE_ORACLE without burning steps
        MapLookAroundPlanner reroute = new MapLookAroundPlanner("map.wrong_pin", 1, e -> { });
        PlanStep r0 = reroute.nextStep(new MapFrame(0, true, false, true, Direction.EAST, true, true, false));
        assertEquals(Action.REORIENT, r0.action());
        assertEquals(1, reroute.exploreStepsTaken());

        // Multiple waiting frames while reroute oracle is pending do NOT zoom or exhaust budget
        PlanStep wait1 = reroute.nextStep(new MapFrame(1, true, true, false, Direction.NONE, true, true, false));
        PlanStep wait2 = reroute.nextStep(new MapFrame(2, true, true, false, Direction.NONE, true, true, false));
        assertEquals(Action.AWAIT_REROUTE_ORACLE, wait1.action());
        assertEquals(Action.AWAIT_REROUTE_ORACLE, wait2.action());
        assertFalse(wait1.autonomousExplore());
        assertFalse(wait1.readyToSpeak());
        assertEquals("waiting for reroute oracle must not burn explore budget", 1, reroute.exploreStepsTaken());

        // Leaving AWAIT_REROUTE_ORACLE with prevActionOraclePassed=false must NOT reverse an older pan
        MapLookAroundPlanner awaitLeave = new MapLookAroundPlanner("map.await_leave", 4, e -> { });
        awaitLeave.nextStep(new MapFrame(0, false, false, false, Direction.LEFT, true, true, false));
        assertEquals(Action.AWAIT_REROUTE_ORACLE,
                awaitLeave.nextStep(new MapFrame(1, true, true, false, Direction.NONE, true, true, false)).action());
        PlanStep afterHold = awaitLeave.nextStep(
                new MapFrame(2, false, false, false, Direction.NORTH, false, true, false));
        assertEquals("leaving hold must follow suggested direction, not reverse stale LEFT pan",
                Action.PAN, afterHold.action());
        assertEquals(Direction.NORTH, afterHold.direction());

        // Once reroute oracle verified -> CONFIRM_REROUTE
        PlanStep r3 = reroute.nextStep(new MapFrame(3, true, true, false, Direction.NONE, true, true, true));
        assertEquals(Action.CONFIRM_REROUTE, r3.action());
        assertTrue(r3.readyToSpeak());

        // Failed ZOOM_IN after a PAN must NOT reorient away from the visible target
        MapLookAroundPlanner zoomStall = new MapLookAroundPlanner("map.zoom_stall", 4, e -> { });
        zoomStall.nextStep(new MapFrame(0, false, false, false, Direction.LEFT, true, false, false));
        PlanStep z1 = zoomStall.nextStep(new MapFrame(1, true, false, false, Direction.NONE, true, false, false));
        assertEquals(Action.ZOOM_IN, z1.action());
        PlanStep z2 = zoomStall.nextStep(new MapFrame(2, true, false, false, Direction.NONE, false, false, false));
        assertEquals(Action.HONEST_STOP, z2.action());
        assertEquals("zoom_oracle_stalled", z2.reasonToken());

        // Exhausted budget produces HONEST_STOP and EXCEEDED_STEP_BUDGET
        MapLookAroundPlanner bounded = new MapLookAroundPlanner("map.bounded", 1, e -> { });
        bounded.nextStep(new MapFrame(0, false, false, false, Direction.NORTH, true, false, false));
        PlanStep stop = bounded.nextStep(new MapFrame(1, false, false, false, Direction.NORTH, true, false, false));
        assertEquals(Action.HONEST_STOP, stop.action());
        assertEquals(GateFailure.EXCEEDED_STEP_BUDGET, bounded.evaluateGate(false, false, false));

        // Reject invalid tokens and non-positive bounds
        assertThrows(IllegalArgumentException.class,
                () -> new MapLookAroundPlanner("123 Main St", 4, e -> { }));
        assertThrows(IllegalArgumentException.class,
                () -> new MapLookAroundPlanner("map.ok", 0, e -> { }));
    }
}
