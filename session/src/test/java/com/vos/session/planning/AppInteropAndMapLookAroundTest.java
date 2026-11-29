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

        // Blind-tapping ambiguous screen without escalation fails gate
        CompletionVerdict blindTap = ladder.verifyCompletion(visionAmbiguous, Path.VISION_TAP, true, true);
        assertFalse(blindTap.accepted());
        assertEquals(Violation.BLIND_TAP_ON_AMBIGUOUS_TARGET, blindTap.violation());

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

        // Escalated vision + oracle verified passes with logged versionCode
        ProbeState visionEscalated = new ProbeState(
                "spot.ai_podcast", "com.spotify.music", 108001L, false,
                false, false, false,
                false, false, false,
                true, true);
        CompletionVerdict ok = ladder.verifyCompletion(visionEscalated, Path.VISION_TAP, true, false);
        assertTrue(ok.accepted());
        assertEquals(108001L, ok.loggedVersionCode());
    }

    @Test
    public void mapLookAroundAutonomouslyPansReorientsZoomsAndAnswersWithoutDriverPrompt() {
        List<Map<String, Object>> audit = new ArrayList<>();
        MapLookAroundPlanner planner = new MapLookAroundPlanner("map.left_entrance", audit::add);

        // Step 0: target is off-viewport to the LEFT -> autonomous PAN LEFT
        PlanStep s0 = planner.nextStep(new MapFrame(0, false, false, false, Direction.LEFT, true, false, false));
        assertEquals(Action.PAN, s0.action());
        assertEquals(Direction.LEFT, s0.direction());
        assertTrue(s0.autonomousExplore());
        assertFalse(s0.readyToSpeak());

        // Step 1: previous pan oracle failed (dead-end/edge) -> REORIENT opposite (RIGHT)
        PlanStep s1 = planner.nextStep(new MapFrame(1, false, false, false, Direction.LEFT, false, false, false));
        assertEquals(Action.REORIENT, s1.action());
        assertEquals(Direction.RIGHT, s1.direction());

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
    public void mapLookAroundConfirmsRerouteOnlyWithOracleAndStopsHonestlyWhenBudgetExhausted() {
        MapLookAroundPlanner reroute = new MapLookAroundPlanner("map.wrong_pin", 2, e -> { });
        // Obscured/wrong-side pin triggers REORIENT
        PlanStep r0 = reroute.nextStep(new MapFrame(0, true, false, true, Direction.EAST, true, true, false));
        assertEquals(Action.REORIENT, r0.action());
        assertEquals(Direction.EAST, r0.direction());
        // Once reroute oracle verified -> CONFIRM_REROUTE
        PlanStep r1 = reroute.nextStep(new MapFrame(1, true, true, false, Direction.NONE, true, true, true));
        assertEquals(Action.CONFIRM_REROUTE, r1.action());
        assertTrue(r1.readyToSpeak());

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
