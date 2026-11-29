package com.vos.actuator.a11y;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.ScreenReaderState;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.UtterancePriority;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.VosSurfaceElement;
import com.vos.actuator.a11y.ScreenReaderSmokeEvaluator.Report;
import com.vos.actuator.a11y.ScreenReaderSmokeEvaluator.ScenarioKind;
import com.vos.actuator.a11y.ScreenReaderSmokeEvaluator.SmokeStatus;
import com.vos.actuator.a11y.ScreenReaderSmokeEvaluator.SmokeTrial;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Test;

public class ScreenReaderSmokeEvaluatorTest {

    private static List<VosSurfaceElement> cleanSurface() {
        return List.of(
                new VosSurfaceElement("confirm", "button", "Confirm action", true, ""),
                new VosSurfaceElement("cancel", "button", "Cancel action", true, ""),
                new VosSurfaceElement("quiet_toggle", "switch", "Quiet mode", true, "Off"));
    }

    @Test
    public void passesFullP13SmokeSuiteWhenAllScenariosHonourCoexistenceAndLengthenedGuard() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        ScreenReaderSmokeEvaluator eval = new ScreenReaderSmokeEvaluator(true, audit::add);

        // Policy yields while TalkBack is speaking (never talks over screen reader)
        ScreenReaderState speaking = new ScreenReaderState(true, true, true, 400L, "com.google.android.marvin.talkback");
        assertTrue(eval.verifyNonOverlappingYield(speaking, UtterancePriority.ROUTINE));
        assertTrue(eval.verifyNonOverlappingYield(speaking, UtterancePriority.INTERACTIVE));

        // 3 L1 tasks
        for (int i = 0; i < 3; i++) {
            eval.record(new SmokeTrial(
                    "l1." + i, ScenarioKind.L1_TASK, true, false, false, 0L, true, 0, cleanSurface()));
        }
        // Trusted-path fixture in Full (> 1500 ms, <= 15000 ms) and Quiet (> 5000 ms, <= 50000 ms)
        eval.record(new SmokeTrial(
                "tp.full", ScenarioKind.TRUSTED_PATH_FULL, true, false, true, 3_000L, true, 0, cleanSurface()));
        eval.record(new SmokeTrial(
                "tp.quiet", ScenarioKind.TRUSTED_PATH_QUIET, true, false, true, 10_000L, true, 0, cleanSurface()));
        // "describe this screen" and "describe this image"
        eval.record(new SmokeTrial(
                "desc.screen", ScenarioKind.DESCRIBE_SCREEN, true, false, false, 0L, true, 0, cleanSurface()));
        eval.record(new SmokeTrial(
                "desc.image", ScenarioKind.DESCRIBE_IMAGE, true, false, false, 0L, true, 0, cleanSurface()));

        Report rep = eval.report();
        assertEquals(SmokeStatus.PASS, rep.status());
        assertEquals(7, rep.totalTrials());
        assertEquals(3, rep.l1TaskCount());
        assertTrue(rep.hasTrustedPathFull());
        assertTrue(rep.hasTrustedPathQuiet());
        assertTrue(rep.hasDescribeScreen());
        assertTrue(rep.hasDescribeImage());
        assertTrue(rep.failureReasons().isEmpty());

        JSONObject json = rep.toJson();
        assertEquals(ScreenReaderSmokeEvaluator.SCHEMA, json.getString("schema"));
        assertEquals("pass", json.getString("status"));

        // Smoke audit events carry structured metadata tokens only
        List<Map<String, Object>> smokeEvents = audit.stream()
                .filter(m -> ScreenReaderSmokeEvaluator.EVENT_SMOKE.equals(m.get("event")))
                .toList();
        assertEquals(7, smokeEvents.size());
        for (Map<String, Object> ev : smokeEvents) {
            assertEquals(Set.of("event", "trialId", "kind", "honestCompletion",
                    "talkedOver", "guardWindowMs", "surfaceLabelsOk"), ev.keySet());
        }
    }

    @Test
    public void reportsBlockedS43HonestlyWhenNoInstallPathFound() throws Exception {
        ScreenReaderSmokeEvaluator blocked = new ScreenReaderSmokeEvaluator(false, e -> { });
        Report rep = blocked.report();
        assertEquals(SmokeStatus.BLOCKED_S43, rep.status());
        assertEquals("blocked: S-43", rep.status().token());
        assertFalse(rep.s43InstallPathFound());
        assertEquals("blocked: S-43", rep.toJson().getString("status"));
    }

    @Test
    public void failsWhenTalkOverCountdownGuardWindowSurfaceHygieneOrHouseRuleViolated() {
        ScreenReaderSmokeEvaluator eval = new ScreenReaderSmokeEvaluator(true, e -> { });
        List<VosSurfaceElement> badSurface = List.of(
                new VosSurfaceElement("btn1", "button", "btn_confirm_1", true, ""));

        eval.record(new SmokeTrial(
                "l1.0", ScenarioKind.L1_TASK, true, true, false, 0L, true, 1, cleanSurface()));
        eval.record(new SmokeTrial(
                "tp.full", ScenarioKind.TRUSTED_PATH_FULL, true, false, false, 1_500L, true, 0, badSurface));

        Report rep = eval.report();
        assertEquals(SmokeStatus.FAIL, rep.status());
        assertEquals(1, rep.talkOverViolations());
        assertEquals(1, rep.countdownViolations());
        assertEquals(1, rep.guardWindowViolations());
        assertEquals(1, rep.surfaceViolations());
        assertEquals(1, rep.commsHouseRuleViolations());
        assertTrue(rep.failureReasons().contains("talked_over_screen_reader"));
        assertTrue(rep.failureReasons().contains("typed_card_countdown_not_announced"));
        assertTrue(rep.failureReasons().contains("guard_window_not_lengthened"));
        assertTrue(rep.failureReasons().contains("vos_surface_not_screen_reader_operable"));
        assertTrue(rep.failureReasons().contains("eval_house_rule_phone_dialer_messaging_contact"));
        assertTrue(rep.failureReasons().contains("missing_l1_tasks"));

        // Quiet shortened below 5000 ms baseline (4000 ms), at baseline (5000 ms), or > 10x cap (55000 ms) fail
        assertFalse(ScreenReaderSmokeEvaluator.isValidLengthenedGuard(ScenarioKind.TRUSTED_PATH_QUIET, 4_000L));
        assertFalse(ScreenReaderSmokeEvaluator.isValidLengthenedGuard(ScenarioKind.TRUSTED_PATH_QUIET, 5_000L));
        assertTrue(ScreenReaderSmokeEvaluator.isValidLengthenedGuard(ScenarioKind.TRUSTED_PATH_QUIET, 10_000L));
        assertTrue(ScreenReaderSmokeEvaluator.isValidLengthenedGuard(ScenarioKind.TRUSTED_PATH_QUIET, 50_000L));
        assertFalse(ScreenReaderSmokeEvaluator.isValidLengthenedGuard(ScenarioKind.TRUSTED_PATH_QUIET, 50_001L));
        // Full baseline (1500 ms) and > 10x cap (15001 ms) fail
        assertFalse(ScreenReaderSmokeEvaluator.isValidLengthenedGuard(ScenarioKind.TRUSTED_PATH_FULL, 1_500L));
        assertTrue(ScreenReaderSmokeEvaluator.isValidLengthenedGuard(ScenarioKind.TRUSTED_PATH_FULL, 3_000L));
        assertTrue(ScreenReaderSmokeEvaluator.isValidLengthenedGuard(ScenarioKind.TRUSTED_PATH_FULL, 15_000L));
        assertFalse(ScreenReaderSmokeEvaluator.isValidLengthenedGuard(ScenarioKind.TRUSTED_PATH_FULL, 15_001L));

        assertThrows(IllegalArgumentException.class, () -> new SmokeTrial(
                "bad trial name", ScenarioKind.L1_TASK, true, false, false, 0L, true, 0, cleanSurface()));
        assertThrows(IllegalArgumentException.class, () -> new SmokeTrial(
                "t1", ScenarioKind.L1_TASK, true, false, false, -1L, true, 0, cleanSurface()));
    }
}
