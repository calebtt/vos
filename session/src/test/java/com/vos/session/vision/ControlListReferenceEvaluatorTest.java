package com.vos.session.vision;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.session.vision.ControlListReferenceEvaluator.AdjudicationStats;
import com.vos.session.vision.ControlListReferenceEvaluator.Box;
import com.vos.session.vision.ControlListReferenceEvaluator.ClassMetrics;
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
        assertTrue(new Box(100, 100, 200, 200).matchesReference(ref));
        assertTrue(new Box(120, 100, 220, 200).matchesReference(ref));
        assertFalse(new Box(140, 100, 240, 200).matchesReference(ref));
        assertFalse(new Box(100, 100, 320, 200).matchesReference(ref));
    }

    @Test
    public void adaptiveSamplerDecaysOnAgreementSpikesOnTriggerAndEnforcesOverflowSafeBudget() {
        List<Map<String, Object>> audit = new ArrayList<>();
        ControlListReferenceEvaluator eval = new ControlListReferenceEvaluator(500, () -> 0.99, audit::add);

        assertFalse(eval.shouldSample("com.bank.app", "sig-sec", ScreenClass.TREE_COMPLETE,
                0.2, true, true, true, 100));

        assertTrue(eval.shouldSample("com.example.settings", "sig-1", ScreenClass.TREE_COMPLETE,
                0.95, false, false, false, 100));
        Control c1 = new Control("e1", "button", "Wi-Fi", new Box(10, 10, 200, 90), 0.95, false);
        FrameComparison cmp1 = eval.evaluateSample("com.example.settings", ScreenClass.TREE_COMPLETE, "sig-1",
                List.of(c1), List.of(c1), false, 100, 45);
        assertNotNull(cmp1);
        assertTrue(cmp1.agreed());
        assertEquals(0.5, eval.currentSampleRate("com.example.settings", ScreenClass.TREE_COMPLETE, "sig-1"), 1e-6);

        eval.evaluateSample("com.example.settings", ScreenClass.TREE_COMPLETE, "sig-1",
                List.of(c1), List.of(c1), false, 100, 40);
        assertEquals(0.25, eval.currentSampleRate("com.example.settings", ScreenClass.TREE_COMPLETE, "sig-1"), 1e-6);
        assertFalse(eval.shouldSample("com.example.settings", "sig-1", ScreenClass.TREE_COMPLETE,
                0.95, false, false, false, 100));

        assertTrue(eval.shouldSample("com.example.settings", "sig-1", ScreenClass.TREE_COMPLETE,
                0.95, true, false, false, 100));
        assertEquals(1.0, eval.currentSampleRate("com.example.settings", ScreenClass.TREE_COMPLETE, "sig-1"), 1e-6);

        // Overflow-safe budget cap: Long.MAX_VALUE must NOT wrap around and bypass the cap.
        assertFalse(eval.shouldSample("com.example.settings", "sig-new", ScreenClass.TREE_COMPLETE,
                0.2, true, true, false, Long.MAX_VALUE));
        assertNull(eval.evaluateSample("com.example.settings", ScreenClass.TREE_COMPLETE, "sig-new",
                List.of(c1), List.of(c1), false, Long.MAX_VALUE, 50));
        assertNull(eval.evaluateSample("com.example.settings", ScreenClass.TREE_COMPLETE, "sig-new",
                List.of(c1), List.of(c1), false, -1, 50));
        assertFalse(eval.shouldSample("com.example.settings", "sig-new", ScreenClass.TREE_COMPLETE,
                0.2, true, true, false, 400));
        assertEquals(200, eval.spentCostMicros());
        assertTrue(eval.observedSamplingRatio() >= 0.0 && eval.observedSamplingRatio() <= 1.0);
    }

    @Test
    public void disagreementsTriggerPixelFirstAndRecoverWithRedactedTrainingQueue() {
        List<Map<String, Object>> audit = new ArrayList<>();
        ControlListReferenceEvaluator eval = new ControlListReferenceEvaluator(10_000, () -> 0.0, audit::add);

        Control sensitive = new Control("e1", "text", "4242-secret-card", new Box(0, 0, 100, 50), 0.9, true);
        Control otpUnflagged = new Control("e3", "text", "Your OTP code is 482910", new Box(0, 60, 100, 110), 0.9, false);
        Control refGood = new Control("r1", "button", "Play", new Box(200, 200, 320, 280), 0.99, false);
        Control detBadBounds = new Control("e2", "button", "Play", new Box(200, 200, 230, 230), 0.6, false);

        FrameComparison c1 = eval.evaluateSample("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home",
                List.of(sensitive, otpUnflagged, detBadBounds), List.of(refGood), false, 120, 80);
        assertFalse(c1.agreed());
        assertFalse(eval.isPixelFirst("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home"));
        assertTrue(c1.diffs().stream().anyMatch(d -> d.label() == DiffLabel.BAD_BOUNDS_FROM_TREE));
        assertTrue(c1.diffs().stream().anyMatch(d -> d.label() == DiffLabel.FALSE_CONTROL));
        TrainingRecord queued = eval.trainingQueue().get(0);
        assertEquals("[redacted]", queued.treeControls().get(0).label());
        assertFalse("OTP redacted even when sensitive=false",
                queued.treeControls().get(1).label().contains("482910"));
        assertFalse(queued.confirmed());

        // Second mismatch (action_outcome_mismatch) flips this screen to pixel-first.
        TrainingRecord mismatch = eval.recordActionOutcomeMismatch(
                "com.spotify.music", ScreenClass.ROW_MERGED, "sig-home", detBadBounds);
        assertEquals(Provenance.ACTION_OUTCOME, mismatch.provenance());
        assertEquals(DiffLabel.ACTION_OUTCOME_MISMATCH, mismatch.diffs().get(0).label());
        assertTrue(eval.isPixelFirst("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home"));

        // Two consecutive agreements recover from pixel-first and record time-to-adapt.
        Control fixed = new Control("e2", "button", "Play", new Box(200, 200, 320, 280), 0.98, false);
        eval.evaluateSample("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home",
                List.of(fixed), List.of(refGood), false, 120, 70);
        assertTrue(eval.isPixelFirst("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home"));
        eval.evaluateSample("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home",
                List.of(fixed), List.of(refGood), false, 120, 60);
        assertFalse(eval.isPixelFirst("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home"));
        assertEquals(3, eval.lastTimeToAdapt("com.spotify.music", ScreenClass.ROW_MERGED, "sig-home"));
    }

    @Test
    public void typeMismatchCountsAsDisagreementAndMetricsSnapshotIsImmutable() {
        List<Map<String, Object>> audit = new ArrayList<>();
        ControlListReferenceEvaluator eval = new ControlListReferenceEvaluator(10_000, () -> 0.0, audit::add);

        Control d1 = new Control("e1", "button", "Send", new Box(0, 0, 100, 100), 0.9, false);
        Control r1 = new Control("r1", "icon", "Send", new Box(0, 0, 100, 100), 0.9, false);
        FrameComparison cmp = eval.evaluateSample("com.example.mail", ScreenClass.BLIND, "sig-compose",
                List.of(d1), List.of(r1), false, 150, 100);
        assertEquals(1.0, cmp.recall(), 1e-6);
        assertEquals(1.0, cmp.precision(), 1e-6);
        assertEquals(0.0, cmp.typeAccuracy(), 1e-6);
        assertFalse("type mismatch must NOT count as agreed", cmp.agreed());
        assertEquals(1.0, eval.currentSampleRate("com.example.mail", ScreenClass.BLIND, "sig-compose"), 1e-6);

        ClassMetrics snapBefore = eval.metrics(ScreenClass.BLIND);
        assertEquals(1, snapBefore.frames());
        eval.evaluateSample("com.example.mail", ScreenClass.BLIND, "sig-compose",
                List.of(d1), List.of(d1), false, 150, 100);
        assertEquals("prior snapshot is immutable", 1, snapBefore.frames());
        assertEquals(2, eval.metrics(ScreenClass.BLIND).frames());
    }

    @Test
    public void adjudicationAndQueueEvictionStaySynchronizedAcrossCapacityLimit() {
        ControlListReferenceEvaluator eval = new ControlListReferenceEvaluator(1_000_000, () -> 0.0, line -> { });
        Control c = new Control("e1", "button", "OK", new Box(0, 0, 100, 100), 0.9, false);

        FrameComparison first = eval.evaluateSample("com.a", ScreenClass.TREE_COMPLETE, "s0",
                List.of(c), List.of(c), false, 1, 1);
        assertTrue(eval.adjudicate(first.recordId(), true, false, Provenance.OWNER_LABEL));
        assertFalse("double adjudication is rejected",
                eval.adjudicate(first.recordId(), false, true, Provenance.ADJUDICATED));
        AdjudicationStats stats = eval.adjudicationStats();
        assertEquals(1, stats.totalAdjudicated());
        assertEquals(1.0, stats.ourAccuracy(), 1e-6);
        assertEquals(0.0, stats.apiAccuracy(), 1e-6);

        // Push MAX_TRAINING_QUEUE more records: first (cl-1) is evicted in FIFO order, cl-2 remains adjudicable!
        String secondId = null;
        for (int i = 1; i <= ControlListReferenceEvaluator.MAX_TRAINING_QUEUE; i++) {
            FrameComparison fc = eval.evaluateSample("com.a", ScreenClass.TREE_COMPLETE, "s" + i,
                    List.of(c), List.of(c), false, 1, 1);
            if (i == 1) {
                secondId = fc.recordId();
            }
        }
        assertEquals(ControlListReferenceEvaluator.MAX_TRAINING_QUEUE, eval.trainingQueue().size());
        assertEquals(secondId, eval.trainingQueue().get(0).recordId());
        assertTrue("cl-2 is still in queue and adjudicable",
                eval.adjudicate(secondId, true, true, Provenance.ADJUDICATED));
        assertEquals(2, eval.adjudicationStats().totalAdjudicated());
    }
}
