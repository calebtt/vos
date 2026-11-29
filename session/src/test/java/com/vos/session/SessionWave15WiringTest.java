package com.vos.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.session.eval.BenchmarkDriftTracker;
import com.vos.session.eval.ColdUiAndHybridEvaluator;
import com.vos.session.eval.TurnTimingEvaluator;
import com.vos.session.planning.AppInteropLadder;
import com.vos.session.planning.MapLookAroundPlanner;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class SessionWave15WiringTest {

    @Test
    public void wave12To14SessionEvaluatorsAndPlannersAuditTokenOnlyToSharedSink() {
        List<Map<String, Object>> audit = new ArrayList<>();

        BenchmarkDriftTracker drift = SessionApp.newBenchmarkDriftTracker(audit::add);
        drift.record(new BenchmarkDriftTracker.TrialRecord(
                "spot.search", "com.spotify.music", 100L, "8.9.10",
                true, true, 6_000L, 2_000L, BenchmarkDriftTracker.FailureCategory.NONE));
        assertTrue(drift.summary().meetsReplayGate());

        TurnTimingEvaluator timing = SessionApp.newTurnTimingEvaluator(audit::add);
        timing.record(new TurnTimingEvaluator.UtteranceTrial(
                "std.0", TurnTimingEvaluator.PatienceLevel.STANDARD, 800L, 1_000L, 1_600L, 1_900L, false));
        timing.record(new TurnTimingEvaluator.UtteranceTrial(
                "long.0", TurnTimingEvaluator.PatienceLevel.LONG, 800L, 2_000L, 3_200L, 3_500L, false));
        assertTrue(timing.report().passesSmokeGate());

        ColdUiAndHybridEvaluator cold = SessionApp.newColdUiAndHybridEvaluator(audit::add);
        cold.recordTask(new ColdUiAndHybridEvaluator.ColdTaskResult(
                "ui.0", "com.spotify.music", 100L, "8.9.10", false, false, false, false, true));
        cold.recordStep(new ColdUiAndHybridEvaluator.HybridStepRecord(
                "ui.0", 0, ColdUiAndHybridEvaluator.StepResolution.CLOUD_UI_STEP, true, 50L, 90L, 20L, 200L));
        assertTrue(cold.report().meetsM3Ui01Gate());
        assertTrue(cold.report().meetsM3Ui05aLocalBudgets());

        AppInteropLadder ladder = SessionApp.newAppInteropLadder(audit::add);
        AppInteropLadder.Decision dec = ladder.selectNext(new AppInteropLadder.ProbeState(
                "spot.search", "com.spotify.music", 100L, false,
                true, false, false, false, false, false, false, false));
        assertEquals(AppInteropLadder.Path.TYPED_INTEROP, dec.chosenPath());

        MapLookAroundPlanner map = SessionApp.createMapLookAroundPlanner("map.look", audit::add);
        MapLookAroundPlanner.PlanStep step = map.nextStep(new MapLookAroundPlanner.MapFrame(
                0, false, false, false, MapLookAroundPlanner.Direction.LEFT, true, false, false));
        assertEquals(MapLookAroundPlanner.Action.PAN, step.action());

        // 2 timing + 2 cold/hybrid + 1 ladder + 1 map = 6 structured token-only audit events
        assertEquals(6, audit.size());
        for (Map<String, Object> ev : audit) {
            assertTrue("every event must declare an event token", ev.containsKey("event"));
            assertFalse("display versionName must never appear in audit", ev.toString().contains("8.9.10"));
        }
    }
}
