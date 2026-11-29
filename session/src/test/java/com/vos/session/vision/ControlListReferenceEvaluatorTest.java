package com.vos.session.vision;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.session.vision.ControlListReferenceEvaluator.AdjudicationStats;
import com.vos.session.vision.ControlListReferenceEvaluator.Box;
import com.vos.session.vision.ControlListReferenceEvaluator.Control;
import com.vos.session.vision.ControlListReferenceEvaluator.DiffLabel;
import com.vos.session.vision.ControlListReferenceEvaluator.FrameComparison;
import com.vos.session.vision.ControlListReferenceEvaluator.Provenance;
import com.vos.session.vision.ControlListReferenceEvaluator.ScreenClass;
import com.vos.session.vision.ControlListReferenceEvaluator.TrainingRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class ControlListReferenceEvaluatorTest {

    @Test
    public void matcherRequiresIouAtLeastHalfAndCenterInBox() {
        Box ref = new Box(100, 100, 200, 200);
        // Exact match: IoU 1.0, center (150,150) inside ref.
        assertTrue(new Box(100, 100, 200, 200).matchesReference(ref));
        // Shifted right by 20px: inter=80*100=8000, union=12000, IoU=0.667, center=(170,150) in ref.
        assertTrue(new Box(120, 100, 220, 200).matchesReference(ref));
        // Shifted right by 40px: inter=60*100=6000, union=14000, IoU=0.428 < 0.5 -> rejected.
        assertFalse(new Box(140, 100, 240, 200).matchesReference(ref));
        // Large box containing ref with center outside ref: center=(210,150) not in [100..200].
        assertFalse(new Box(100, 100, 320, 200).matchesReference(ref));
    }

    @Test
    public void adaptiveSamplerDecaysOnAgreementSpikesOnTriggerAndEnforcesBudgetAndFlagSecure() {
        List<Map<String, Object>> audit = new ArrayList<>();
        // Deterministic RNG returning 0.99 so sampling only fires when rate == 1.0.
        ControlListReferenceEvaluator eval = new ControlListReferenceEvaluator(500, () -> 0.99, audit::add);

        // FLAG_SECURE is always skipped even on an unseen screen.
        assertFalse(eval.shouldSample("com.bank.app", "sig-sec", ScreenClass.TREE_COMPLETE,
                0.2, true, true, true, 100));

        // Unseen screen samples at rate 1.0.
        assertTrue(eval.shouldSample("com.example.settings", "sig-1", ScreenClass.TREE_COMPLETE,
                0.95, false, false, false, 100));
        Control c1 = new Control("e1", "button", "Wi-Fi", new Box(10, 10, 200, 90), 0.95, false);
        FrameComparison cmp1 = eval.evaluateSample("com.example.settings", ScreenClass.TREE_COMPLETE, "sig-1",
                List.of(c1), List.of(c1), false, 100, 45);
        assertNotNull(cmp1);
        assertTrue(cmp1.agreed());
        assertEquals(0.5, eval.currentSampleRate("com.example.settings", "sig-1"), 1e-6);

        // Consecutive agreements decay sample rate toward MIN_SAMPLE_RATE.
        eval.evaluateSample("com.example.settings", ScreenClass.TREE_COMPLETE, "sig-1",
                List.of(c1), List.of(c1), false, 100, 40);
        assertEquals(0.25, eval.currentSampleRate("com.example.settings", "sig-1"), 1e-6);
        // With rng=0.99 and no trigger, steady screen is not sampled.
        assertFalse(eval.shouldSample("com.example.settings", "sig-1", ScreenClass.TREE_COMPLETE,
                0.95, false, false, false, 100));

        // Tap failure or low confidence spikes rate back to 1.0.
        assertTrue(eval.shouldSample("com.example.settings", "sig-1", ScreenClass.TREE_COMPLETE,
                0.95, true, false, false, 100));
        assertEquals(1.0, eval.currentSampleRate("com.example.settings", "sig-1"), 1e-6);

        // Budget cap (500 micros) blocks over-budget sampling and evaluation.
        assertFalse(eval.shouldSample("com.example.settings", "sig-new", ScreenClass.TREE_COMPLETE,
                0.2, true, true, false, 400));
        assertNull(eval.evaluateSample("com.example.settings", ScreenClass.TREE_COMPLETE, "sig-new",
                List.of(c1), List.of(c1), false, 400, 50));
        assertEquals(200, eval.spentCostMicros());
    }

    @Test
    public void disagreementsTriggerPixelFirstAndRecoverWithTimeToAdaptAndRedactedTrainingQueue() {
        List<Map<String, Object>> audit = new ArrayList<>();
        ControlListReferenceEvaluator eval = new ControlListReferenceEvaluator(10_000, () -> 0.0, audit::add);

        Control sensitive = new Control("e1", "text", "4242-secret-card", new Box(0, 0, 100, 50), 0.9, true);
        Control refGood = new Control("r1", "button", "Play", new Box(200, 200, 320, 280), 0.99, false);
        Control detBadBounds = new Control("e2", "button", "Play", new Box(200, 200, 230, 230), 0.6, false);

        // First disagreement: bad_bounds_from_tree + false_control, sensitive text redacted in queue.
        FrameComparison c1 = eval.evaluateSample("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home",
                List.of(sensitive, detBadBounds), List.of(refGood), false, 120, 80);
        assertFalse(c1.agreed());
        assertFalse(eval.isPixelFirst("com.spotify.music", "sig-home"));
        assertTrue(c1.diffs().stream().anyMatch(d -> d.label() == DiffLabel.BAD_BOUNDS_FROM_TREE));
        assertTrue(c1.diffs().stream().anyMatch(d -> d.label() == DiffLabel.FALSE_CONTROL));
        TrainingRecord queued = eval.trainingQueue().get(0);
        assertEquals("[redacted]", queued.treeControls().get(0).label());
        assertFalse(queued.confirmed());

        // Second mismatch (action_outcome_mismatch) flips screen class to pixel-first!
        TrainingRecord mismatch = eval.recordActionOutcomeMismatch(
                "com.spotify.music", ScreenClass.ROW_MERGED, "sig-home", detBadBounds);
        assertEquals(Provenance.ACTION_OUTCOME, mismatch.provenance());
        assertEquals(DiffLabel.ACTION_OUTCOME_MISMATCH, mismatch.diffs().get(0).label());
        assertTrue(eval.isPixelFirst("com.spotify.music", "sig-home"));

        // Two consecutive agreements recover from pixel-first and record time-to-adapt.
        Control fixed = new Control("e2", "button", "Play", new Box(200, 200, 320, 280), 0.98, false);
        eval.evaluateSample("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home",
                List.of(fixed), List.of(refGood), false, 120, 70);
        assertTrue(eval.isPixelFirst("com.spotify.music", "sig-home"));
        eval.evaluateSample("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home",
                List.of(fixed), List.of(refGood), false, 120, 60);
        assertFalse(eval.isPixelFirst("com.spotify.music", "sig-home"));
        assertEquals(2, eval.lastTimeToAdapt("com.spotify.music", "sig-home"));
    }

    @Test
    public void metricsAndOpportunisticAdjudicationTrackBothListsIndependently() {
        List<Map<String, Object>> audit = new ArrayList<>();
        ControlListReferenceEvaluator eval = new ControlListReferenceEvaluator(10_000, () -> 0.0, audit::add);

        Control d1 = new Control("e1", "button", "Send", new Box(0, 0, 100, 100), 0.9, false);
        Control r1 = new Control("r1", "icon", "Send", new Box(0, 0, 100, 100), 0.9, false);
        Control r2 = new Control("r2", "button", "Attach", new Box(200, 0, 300, 100), 0.9, false);

        FrameComparison cmp = eval.evaluateSample("com.example.mail", ScreenClass.BLIND, "sig-compose",
                List.of(d1), List.of(r1, r2), false, 150, 100);
        assertEquals(0.5, cmp.recall(), 1e-6);
        assertEquals(1.0, cmp.precision(), 1e-6);
        assertEquals(0.0, cmp.typeAccuracy(), 1e-6);
        assertEquals(1.0, cmp.labelMatchRate(), 1e-6);
        assertTrue(cmp.diffs().stream().anyMatch(d -> d.label() == DiffLabel.TYPE_MISMATCH));
        assertTrue(cmp.diffs().stream().anyMatch(d -> d.label() == DiffLabel.MISSED_CONTROL));

        // Adjudication: our list was right about "button", API reference was wrong.
        assertTrue(eval.adjudicate(cmp.recordId(), true, false, Provenance.OWNER_LABEL));
        assertFalse("double adjudication is rejected", eval.adjudicate(cmp.recordId(), false, true, Provenance.ADJUDICATED));
        AdjudicationStats stats = eval.adjudicationStats();
        assertEquals(1, stats.totalAdjudicated());
        assertEquals(1.0, stats.ourAccuracy(), 1e-6);
        assertEquals(0.0, stats.apiAccuracy(), 1e-6);
        assertTrue(eval.trainingQueue().get(0).confirmed());
        assertEquals(Provenance.OWNER_LABEL, eval.trainingQueue().get(0).provenance());
        assertEquals(150.0, eval.avgCostMicrosPerSample(), 1e-6);
        assertEquals(100.0, eval.avgLatencyMsPerSample(), 1e-6);
    }
}
