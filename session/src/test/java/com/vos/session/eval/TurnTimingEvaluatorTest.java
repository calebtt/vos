package com.vos.session.eval;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.session.eval.TurnTimingEvaluator.PatienceLevel;
import com.vos.session.eval.TurnTimingEvaluator.PatienceStats;
import com.vos.session.eval.TurnTimingEvaluator.Report;
import com.vos.session.eval.TurnTimingEvaluator.UtteranceTrial;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Test;

public class TurnTimingEvaluatorTest {

    @Test
    public void twentyUtterancesPerPatiencePassWhenAllTimestampsPresentAndLongCutsInNoMoreThanStandard()
            throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        TurnTimingEvaluator eval = new TurnTimingEvaluator(audit::add);

        // 20 STANDARD utterances with 0.5-1.5s mid-sentence pauses: 3 false cut-ins (15%)
        for (int i = 0; i < 20; i++) {
            long pause = 500L + (i % 11) * 100L;
            long speechEnd = 10_000L + i * 1_000L;
            long eot = speechEnd + 600L;
            long firstAudio = speechEnd + 700L + (i * 50L); // 700..1650 ms
            boolean cutIn = i < 3;
            eval.record(new UtteranceTrial(
                    "std.u" + i, PatienceLevel.STANDARD, pause, speechEnd, eot, firstAudio, cutIn));
        }

        // 20 LONG utterances on same fixtures: 1 false cut-in (5% <= 15%), slower first audio (above p50 target)
        for (int i = 0; i < 20; i++) {
            long pause = 500L + (i % 11) * 100L;
            long speechEnd = 40_000L + i * 1_000L;
            long eot = speechEnd + 1_200L;
            long firstAudio = speechEnd + 1_300L + (i * 40L); // 1300..2060 ms (above decision-31 target, NOT gated)
            boolean cutIn = i == 0;
            eval.record(new UtteranceTrial(
                    "long.u" + i, PatienceLevel.LONG, pause, speechEnd, eot, firstAudio, cutIn));
        }

        Report rep = eval.report();
        assertEquals(40, rep.totalTrials());
        assertTrue(rep.allTaskRecordsHaveTimestamps());
        assertFalse("decision 31 raw latency targets are reported, not gated", rep.latencyTargetsGated());
        assertTrue("long patience (5%) <= standard patience (15%)", rep.longPatienceNoWorseThanStandard());
        assertTrue("smoke gate must pass even when long latency exceeds informational target", rep.passesSmokeGate());

        assertEquals(2, rep.perPatience().size());
        PatienceStats std = rep.perPatience().get(0);
        PatienceStats lng = rep.perPatience().get(1);
        assertEquals(PatienceLevel.STANDARD, std.patience());
        assertEquals(0.15, std.falseCutInRate(), 1e-9);
        assertEquals(1_150.0, std.firstAudioP50Ms(), 1e-9);
        assertEquals(1_600.0, std.firstAudioP95Ms(), 1e-9);
        assertFalse("1150 ms > 1000 ms p50 target", std.withinP50Target());
        assertTrue("1600 ms <= 2000 ms p95 target", std.withinP95Target());
        assertFalse("15% > 5% false cut-in target", std.withinCutInTarget());

        assertEquals(PatienceLevel.LONG, lng.patience());
        assertEquals(0.05, lng.falseCutInRate(), 1e-9);
        assertTrue("5% <= 5% false cut-in target", lng.withinCutInTarget());
        assertFalse("1660 ms > 1000 ms p50 target", lng.withinP50Target());
        assertTrue("2020 ms > 2000 ms p95 target -> withinP95Target false", !lng.withinP95Target());

        // Verify decision-31 constants match docs/TARGET-PLAN.md
        assertEquals(1_000L, TurnTimingEvaluator.TARGET_FIRST_AUDIO_P50_MS);
        assertEquals(800L, TurnTimingEvaluator.TARGET_FIRST_AUDIO_P50_STRETCH_MS);
        assertEquals(2_000L, TurnTimingEvaluator.TARGET_FIRST_AUDIO_P95_MS);
        assertEquals(0.05, TurnTimingEvaluator.TARGET_MAX_FALSE_CUT_IN_RATE, 1e-9);

        // Audit lines carry structured tokens only
        assertEquals(40, audit.size());
        for (Map<String, Object> ev : audit) {
            assertEquals(Set.of("event", "trialId", "patience", "hasAllTimestamps",
                    "firstAudioLatencyMs", "falseCutIn"), ev.keySet());
        }

        JSONObject json = rep.toJson();
        assertEquals(TurnTimingEvaluator.SCHEMA, json.getString("schema"));
        assertTrue(json.getBoolean("passesSmokeGate"));
        assertFalse(json.getBoolean("latencyTargetsGated"));
    }

    @Test
    public void failsSmokeGateIfMissingTimestampOrLongPatienceCutsInMoreOftenThanStandard() {
        // Missing firstAudioMs fails allTaskRecordsHaveTimestamps
        TurnTimingEvaluator missingTs = new TurnTimingEvaluator(e -> { });
        missingTs.record(new UtteranceTrial(
                "std.0", PatienceLevel.STANDARD, 800L, 1_000L, 1_600L, 2_000L, false));
        missingTs.record(new UtteranceTrial(
                "long.0", PatienceLevel.LONG, 800L, 2_000L, 3_200L, null, false));
        Report r1 = missingTs.report();
        assertFalse(r1.allTaskRecordsHaveTimestamps());
        assertFalse(r1.passesSmokeGate());

        // LONG cutting in more often than STANDARD fails smoke gate
        TurnTimingEvaluator worseLong = new TurnTimingEvaluator(e -> { });
        worseLong.record(new UtteranceTrial(
                "std.0", PatienceLevel.STANDARD, 1_000L, 1_000L, 1_600L, 1_900L, false));
        worseLong.record(new UtteranceTrial(
                "long.0", PatienceLevel.LONG, 1_000L, 2_000L, 3_200L, 3_500L, true));
        Report r2 = worseLong.report();
        assertTrue(r2.allTaskRecordsHaveTimestamps());
        assertFalse(r2.longPatienceNoWorseThanStandard());
        assertFalse(r2.passesSmokeGate());

        // Only STANDARD recorded (no LONG comparison) cannot claim M1-VOICE-01 pass
        TurnTimingEvaluator standardOnly = new TurnTimingEvaluator(e -> { });
        standardOnly.record(new UtteranceTrial(
                "std.0", PatienceLevel.STANDARD, 700L, 1_000L, 1_600L, 1_800L, false));
        assertFalse(standardOnly.report().passesSmokeGate());
    }

    @Test
    public void rejectsNonMonotonicTimestampsAndFreeTextTrialIds() {
        assertThrows(IllegalArgumentException.class, () -> new UtteranceTrial(
                "call mom now", PatienceLevel.STANDARD, 500L, 1_000L, 1_600L, 1_900L, false));
        assertThrows(IllegalArgumentException.class, () -> new UtteranceTrial(
                "u1", PatienceLevel.STANDARD, -1L, 1_000L, 1_600L, 1_900L, false));
        assertThrows(IllegalArgumentException.class, () -> new UtteranceTrial(
                "u1", PatienceLevel.STANDARD, 500L, 2_000L, 1_500L, 2_500L, false));
        assertThrows(IllegalArgumentException.class, () -> new UtteranceTrial(
                "u1", PatienceLevel.STANDARD, 500L, 2_000L, 2_500L, 2_400L, false));
        assertThrows(IllegalArgumentException.class, () -> new UtteranceTrial(
                "u1", PatienceLevel.STANDARD, 500L, 2_000L, null, 1_500L, false));
    }
}
