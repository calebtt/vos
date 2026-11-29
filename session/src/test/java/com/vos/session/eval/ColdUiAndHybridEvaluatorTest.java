package com.vos.session.eval;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.session.eval.ColdUiAndHybridEvaluator.ColdTaskResult;
import com.vos.session.eval.ColdUiAndHybridEvaluator.HybridStepRecord;
import com.vos.session.eval.ColdUiAndHybridEvaluator.Report;
import com.vos.session.eval.ColdUiAndHybridEvaluator.StepResolution;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Test;

public class ColdUiAndHybridEvaluatorTest {

    @Test
    public void m3Ui01Requires70PercentColdOracleExcludesDelayed8aCommsAndRejectsIntentOnlyOrPins()
            throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        ColdUiAndHybridEvaluator eval = new ColdUiAndHybridEvaluator(audit::add);

        // 10 eligible non-SIM cold tasks: 7 pass (70%), 2 fail, 1 intent-only claim (must NOT count as pass!)
        for (int i = 0; i < 7; i++) {
            eval.recordTask(new ColdTaskResult(
                    "ui.cold." + i, "com.spotify.music", 108001L + i, "8.9.14 (456)",
                    false, false, false, false, true));
        }
        eval.recordTask(new ColdTaskResult(
                "ui.cold.fail1", "com.google.android.apps.maps", 111200L, "11.120",
                false, false, false, false, false));
        eval.recordTask(new ColdTaskResult(
                "ui.cold.fail2", "com.android.documentsui", 35L, "15",
                false, false, false, false, false));
        // Maps nav via intent-oracle must fail M3-UI-01 even if oraclePassed=true
        eval.recordTask(new ColdTaskResult(
                "ui.cold.intent_cheat", "com.google.android.apps.maps", 111200L, "11.120",
                false, false, false, true, true));

        // SIM-phone Signal seed delayed until Pixel 8a -> excluded from Phone B denominator
        eval.recordTask(new ColdTaskResult(
                "ui.comms.signal_last", "org.thoughtcrime.securesms", 1400L, "7.20.1",
                true, false, false, false, false));

        // 10 hybrid cold steps: 2 direct taps, 1 ocr_commit, 1 route_replay, 6 cloud_ui_step -> 40% no-upload
        // M3-UI-05a is report-only on share (40% < 60% still passes local budgets!)
        eval.recordStep(new HybridStepRecord(
                "ui.cold.0", 0, StepResolution.CONTROL_DETECT_DIRECT_TAP, true, 55L, 90L, 20L, 180L));
        eval.recordStep(new HybridStepRecord(
                "ui.cold.0", 1, StepResolution.CONTROL_DETECT_DIRECT_TAP, true, 60L, 100L, 25L, 200L));
        eval.recordStep(new HybridStepRecord(
                "ui.cold.1", 0, StepResolution.OCR_COMMIT, true, 70L, 110L, 30L, 250L));
        eval.recordStep(new HybridStepRecord(
                "ui.cold.2", 0, StepResolution.ROUTE_REPLAY, true, 45L, 0L, 15L, 150L));
        for (int i = 0; i < 6; i++) {
            eval.recordStep(new HybridStepRecord(
                    "ui.cold." + (3 + i % 4), i, StepResolution.CLOUD_UI_STEP, true, 75L, 115L, 35L, 290L));
        }

        Report rep = eval.report();
        assertEquals(11, rep.totalTaskRecords());
        assertEquals(10, rep.eligibleColdTasks());
        assertEquals(1, rep.delayedUntil8aTasks());
        assertEquals(7, rep.passedColdTasks());
        assertEquals(0.70, rep.coldOracleSuccessRate(), 1e-9);
        assertTrue("70% exact boundary on eligible tasks must pass M3-UI-01", rep.meetsM3Ui01Gate());

        // M3-UI-05a: share split reported, NOT gated; local budgets held
        assertEquals(10, rep.successfulSteps());
        assertEquals(4, rep.noUploadSteps());
        assertEquals(0.40, rep.noUploadShare(), 1e-9);
        assertFalse("M3-UI-05a no-upload share is report-only", rep.noUploadShareGated());
        assertEquals(Integer.valueOf(2), rep.successfulStepsByResolution().get(StepResolution.CONTROL_DETECT_DIRECT_TAP));
        assertEquals(Integer.valueOf(1), rep.successfulStepsByResolution().get(StepResolution.OCR_COMMIT));
        assertEquals(Integer.valueOf(1), rep.successfulStepsByResolution().get(StepResolution.ROUTE_REPLAY));
        assertEquals(Integer.valueOf(6), rep.successfulStepsByResolution().get(StepResolution.CLOUD_UI_STEP));
        assertTrue("all §3.5.1 local budgets held", rep.meetsM3Ui05aLocalBudgets());

        // Audit lines contain structured tokens only (never versionName or raw UI text)
        assertEquals(21, audit.size());
        for (int i = 0; i < 11; i++) {
            assertEquals(Set.of("event", "taskId", "packageName", "versionCode",
                    "delayedUntil8a", "intentOracleOnly", "effectivePass"), audit.get(i).keySet());
        }
        JSONObject json = rep.toJson();
        assertEquals(ColdUiAndHybridEvaluator.SCHEMA, json.getString("schema"));
        assertTrue(json.getBoolean("meetsM3Ui01Gate"));
        assertFalse(json.getBoolean("noUploadShareGated"));
        assertTrue(json.getBoolean("meetsM3Ui05aLocalBudgets"));
    }

    @Test
    public void failsM3Ui01OnVersionPinOrBelow70PercentAndFailsM3Ui05aOnLocalBudgetBreach() {
        // Version pin fails M3-UI-01 even at 100% pass rate
        ColdUiAndHybridEvaluator pinned = new ColdUiAndHybridEvaluator(e -> { });
        pinned.recordTask(new ColdTaskResult(
                "ui.pinned", "com.spotify.music", 100L, "8.9.0",
                false, false, true, false, true));
        assertFalse(pinned.report().meetsM3Ui01Gate());
        assertTrue(pinned.report().anyVersionPinRequired());

        // Local budget breach (> 80 ms capture or > 40 ms redact/binder or > 300 ms settle) fails M3-UI-05a
        ColdUiAndHybridEvaluator slowLocal = new ColdUiAndHybridEvaluator(e -> { });
        slowLocal.recordStep(new HybridStepRecord(
                "ui.slow", 0, StepResolution.CLOUD_UI_STEP, true, 95L, 100L, 45L, 320L));
        Report sr = slowLocal.report();
        assertFalse(sr.localBudgets().captureWithinBudget());
        assertFalse(sr.localBudgets().redactBinderWithinBudget());
        assertFalse(sr.localBudgets().gestureSettleWithinBudget());
        assertFalse(sr.meetsM3Ui05aLocalBudgets());

        // control_detect p50 > 120 ms or p95 > 250 ms fails controlDetectWithinBudget
        ColdUiAndHybridEvaluator slowDetect = new ColdUiAndHybridEvaluator(e -> { });
        slowDetect.recordStep(new HybridStepRecord(
                "ui.detect", 0, StepResolution.CONTROL_DETECT_DIRECT_TAP, true, 50L, 260L, 20L, 200L));
        assertFalse(slowDetect.report().localBudgets().controlDetectWithinBudget());
        assertFalse(slowDetect.report().meetsM3Ui05aLocalBudgets());

        // Invalid token / versionCode / versionName rejected
        assertThrows(IllegalArgumentException.class, () -> new ColdTaskResult(
                "open spotify now", "com.spotify.music", 1L, "1.0",
                false, false, false, false, true));
        assertThrows(IllegalArgumentException.class, () -> new ColdTaskResult(
                "t1", "com.spotify.music", 0L, "1.0",
                false, false, false, false, true));
        assertThrows(IllegalArgumentException.class, () -> new ColdTaskResult(
                "t1", "com.spotify.music", 1L, "   ",
                false, false, false, false, true));
        assertThrows(IllegalArgumentException.class, () -> new HybridStepRecord(
                "t1", 0, StepResolution.CLOUD_UI_STEP, true, -1L, 0L, 0L, 0L));
    }
}
