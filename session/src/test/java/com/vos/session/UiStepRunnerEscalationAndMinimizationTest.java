package com.vos.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.session.eval.CloudLoopLatencyTracker;
import com.vos.session.privacy.StepBudgetTracker;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.stream.Collectors;
import org.junit.Test;

public class UiStepRunnerEscalationAndMinimizationTest {
    private static final String TAP_E1 =
            "{\"reflect\":\"tap\",\"checklist\":[],\"action\":{\"action\":\"tap\",\"id\":\"e1\"}}";
    private static final String TAP_E2 =
            "{\"reflect\":\"tap\",\"checklist\":[],\"action\":{\"action\":\"tap\",\"id\":\"e2\"}}";
    private static final String DONE =
            "{\"reflect\":\"done\",\"checklist\":[],\"action\":{\"action\":\"goal_reached\",\"why\":\"ok\"}}";

    private static final class FakeActuator implements UiStepRunner.Actuator {
        final Queue<String> observations = new ArrayDeque<>();
        final Queue<String> execResponses = new ArrayDeque<>();
        final List<String> executedActions = new ArrayList<>();

        @Override
        public String observeScreen(String turnId, String scopeJson) {
            return observations.size() > 1 ? observations.poll() : observations.peek();
        }

        @Override
        public String executeUiAction(String turnId, String actionJson, String scopeJson) {
            executedActions.add(actionJson);
            return execResponses.size() > 1 ? execResponses.poll() : execResponses.peek();
        }

        @Override
        public void started(String turnId, String callId) { }

        @Override
        public void ended(String turnId, String callId) { }
    }

    /** Records every prompt and replays canned replies (last one repeats). */
    private static final class RecordingModel implements UiStepRunner.StepModel {
        final List<String> prompts = new ArrayList<>();
        final List<String> callIds = new ArrayList<>();
        final Queue<String> replies;

        RecordingModel(String... replies) {
            this.replies = new ArrayDeque<>(List.of(replies));
        }

        @Override
        public String nextStep(String turnId, String callId, String systemPrompt, String userPrompt,
                ModelCalls calls, TurnGate gate) {
            prompts.add(userPrompt);
            callIds.add(callId);
            return replies.size() > 1 ? replies.poll() : replies.peek();
        }
    }

    private static UiStepRunner runner(FakeActuator act, UiStepRunner.StepModel model,
            UiStepRunner.StepModel escalation, int maxSteps, List<Map<String, Object>> audit) {
        return new UiStepRunner(act, model, escalation, maxSteps, StepBudgetTracker.Budget.DEFAULT,
                new CloudLoopLatencyTracker(), audit::add);
    }

    private static List<Map<String, Object>> events(List<Map<String, Object>> audit, String name) {
        return audit.stream().filter(m -> name.equals(m.get("event"))).collect(Collectors.toList());
    }

    private static boolean auditMentions(List<Map<String, Object>> audit, String secret) {
        return audit.stream().anyMatch(m -> m.toString().contains(secret));
    }

    // ---------------------------------------------------------------- minimization

    @Test
    public void splitScreenBubbleAndSecureWindowTextIsStrippedAndAuditedWithoutLeaking() {
        String chatSecret = "Meet me at the pier tonight";
        String bubbleSecret = "Bubble gossip about Dana";
        String secureSecret = "Balance 9,412 hidden";
        FakeActuator act = new FakeActuator();
        act.observations.add("{\"status\":\"OK\",\"settled\":\"SETTLED\",\"screen_sig\":\"s1\","
                + "\"foreground_package\":\"com.example.shop\","
                + "\"observation_text\":\"[e1] Add to cart\\n[e9] " + chatSecret + "\\n[e10] "
                + bubbleSecret + "\\n" + secureSecret + "\","
                + "\"windows\":["
                + "{\"window_id\":1,\"package\":\"com.example.shop\",\"kind\":\"SPLIT_SCREEN\",\"layer\":1,"
                + "\"bounds\":[0,0,1080,1200],\"text\":[\"[e1] Add to cart\"]},"
                + "{\"window_id\":2,\"package\":\"com.chat.app\",\"kind\":\"SPLIT_SCREEN\",\"layer\":1,"
                + "\"bounds\":[0,1200,1080,2400],\"text\":[\"" + chatSecret + "\"]},"
                + "{\"window_id\":3,\"package\":\"com.example.shop\",\"kind\":\"BUBBLE\",\"layer\":5,"
                + "\"bounds\":[900,100,1050,250],\"text\":[\"" + bubbleSecret + "\"]},"
                + "{\"window_id\":4,\"package\":\"com.bank\",\"kind\":\"APPLICATION\",\"layer\":2,\"secure\":true,"
                + "\"bounds\":[0,0,10,10],\"text\":[\"" + secureSecret + "\"]}"
                + "]}");
        act.execResponses.add("{\"status\":\"VERIFIED\",\"detail\":\"done\"}");

        RecordingModel model = new RecordingModel(DONE);
        List<Map<String, Object>> audit = new ArrayList<>();
        UiStepRunner.Result r = runner(act, model, null, 5, audit)
                .run("t-min", "Add item", "{\"apps\":[\"com.example.shop\"]}", new TurnGate());

        assertEquals(UiStepRunner.Status.VERIFIED, r.status);
        assertEquals(1, model.prompts.size());
        String prompt = model.prompts.get(0);
        assertTrue(prompt.contains("Add to cart"));
        for (String secret : List.of(chatSecret, bubbleSecret, secureSecret)) {
            assertFalse("out-of-scope text leaked: " + secret, prompt.contains(secret));
            assertFalse("audit leaked stripped text: " + secret, auditMentions(audit, secret));
        }
        assertFalse(prompt.contains("com.chat.app"));

        List<Map<String, Object>> min = events(audit, "ui.minimize");
        assertEquals(1, min.size());
        assertEquals(3, min.get(0).get("stripped_windows"));
        assertEquals(1, min.get(0).get("kept_windows"));
        assertEquals("t-min", min.get(0).get("turn_id"));
        assertTrue(min.get(0).containsKey("redacted_count"));
    }

    @Test
    public void outOfScopePackageAnnotatedElementsAreStripped() {
        FakeActuator act = new FakeActuator();
        act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"s1\","
                + "\"observation_text\":\"[e1] Settings\\n[e2] Private DM from Sam\","
                + "\"elements\":[{\"id\":\"e1\",\"text\":\"Settings\",\"package\":\"com.android.settings\"},"
                + "{\"id\":\"e2\",\"text\":\"Private DM from Sam\",\"package\":\"com.chat.app\"}]}");
        act.execResponses.add("{\"status\":\"VERIFIED\",\"detail\":\"done\"}");
        RecordingModel model = new RecordingModel(DONE);
        List<Map<String, Object>> audit = new ArrayList<>();

        runner(act, model, null, 3, audit)
                .run("t-el", "Open settings", "{\"apps\":[\"com.android.settings\"]}", new TurnGate());

        assertTrue(model.prompts.get(0).contains("[e1] Settings"));
        assertFalse(model.prompts.get(0).contains("Private DM"));
        assertFalse(model.prompts.get(0).contains("[e2]"));
        assertEquals(1, events(audit, "ui.minimize").size());
        assertEquals(1, events(audit, "ui.minimize").get(0).get("stripped_texts"));
        assertFalse(auditMentions(audit, "Private DM"));
    }

    @Test
    public void highRiskOtpPasswordCardAndReleasedStringsAreRedactedBeforeModel() {
        String otp = "482913";
        String password = "hunter2pass";
        String card = "4111 1111 1111 1111";
        String released = "ZX-77-QK";
        FakeActuator act = new FakeActuator();
        act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"s1\",\"foreground_package\":\"com.bank\","
                + "\"observation_text\":\"Your verification code is " + otp + "\\n"
                + "Password: " + password + "\\nCard " + card + "\\nRef " + released + "\\n[e1] Continue\","
                + "\"memory_snippet\":\"last OTP " + otp + "\","
                + "\"released_high_risk\":[{\"text\":\"" + released + "\",\"source_app\":\"Auth\"}]}");
        act.execResponses.add("{\"status\":\"VERIFIED\",\"detail\":\"done\"}");

        RecordingModel model = new RecordingModel(DONE);
        List<Map<String, Object>> audit = new ArrayList<>();
        runner(act, model, null, 3, audit).run("t-otp", "Continue", "{\"apps\":[\"com.bank\"]}", new TurnGate());

        String prompt = model.prompts.get(0);
        for (String secret : List.of(otp, password, card, released, "4111111111111111")) {
            assertFalse("high-risk string reached model: " + secret, prompt.contains(secret));
            assertFalse("audit leaked high-risk string: " + secret, auditMentions(audit, secret));
        }
        assertTrue(prompt.contains("[e1] Continue"));
        assertTrue(prompt.contains(UiObservationSanitizer.CARD_PLACEHOLDER));
        assertTrue(prompt.contains("Password: " + UiObservationSanitizer.SECRET_PLACEHOLDER));
        assertFalse(prompt.contains("released_high_risk"));

        List<Map<String, Object>> min = events(audit, "ui.minimize");
        assertEquals(1, min.size());
        assertTrue((Integer) min.get(0).get("redacted_count") >= 5);
        assertEquals(0, min.get(0).get("stripped_windows"));
    }

    @Test
    public void cleanObservationEmitsNoMinimizeAuditAndKeepsOrdinaryNumbers() {
        FakeActuator act = new FakeActuator();
        act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"s1\","
                + "\"observation_text\":\"Order 2024 shipped\\n[e1] Track\"}");
        act.execResponses.add("{\"status\":\"VERIFIED\",\"detail\":\"done\"}");
        RecordingModel model = new RecordingModel(DONE);
        List<Map<String, Object>> audit = new ArrayList<>();
        runner(act, model, null, 3, audit).run("t-clean", "Track", "{}", new TurnGate());

        assertTrue(model.prompts.get(0).contains("Order 2024 shipped"));
        assertTrue(events(audit, "ui.minimize").isEmpty());
    }

    // ---------------------------------------------------------------- foreground_pkg alignment

    /** {@code UiActionCodec.encodeObservation} emits {@code foreground_pkg}; empty scope must still fall back to it. */
    @Test
    public void foregroundPkgKeyDrivesEmptyScopeFallbackEndToEnd() {
        String chatSecret = "Private DM from Sam";
        FakeActuator act = new FakeActuator();
        act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"s1\","
                + "\"foreground_pkg\":\"com.example.shop\","
                + "\"observation_text\":\"[e1] Add to cart\\n[e9] " + chatSecret + "\","
                + "\"windows\":["
                + "{\"window_id\":1,\"package\":\"com.example.shop\",\"kind\":\"SPLIT_SCREEN\",\"layer\":1,"
                + "\"bounds\":[0,0,1080,1200],\"text\":[\"[e1] Add to cart\"]},"
                + "{\"window_id\":2,\"package\":\"com.chat.app\",\"kind\":\"SPLIT_SCREEN\",\"layer\":1,"
                + "\"bounds\":[0,1200,1080,2400],\"text\":[\"" + chatSecret + "\"]}"
                + "]}");
        act.execResponses.add("{\"status\":\"VERIFIED\",\"detail\":\"done\"}");

        RecordingModel model = new RecordingModel(DONE);
        List<Map<String, Object>> audit = new ArrayList<>();
        UiStepRunner.Result r = runner(act, model, null, 3, audit)
                .run("t-fgpkg", "Add item", "{}", new TurnGate());

        assertEquals(UiStepRunner.Status.VERIFIED, r.status);
        String prompt = model.prompts.get(0);
        assertTrue("foreground window text kept", prompt.contains("[e1] Add to cart"));
        assertFalse("out-of-scope window text leaked", prompt.contains(chatSecret));
        assertFalse(auditMentions(audit, chatSecret));
        List<Map<String, Object>> min = events(audit, "ui.minimize");
        assertEquals(1, min.size());
        assertEquals(1, min.get(0).get("kept_windows"));
        assertEquals(1, min.get(0).get("stripped_windows"));
    }

    @Test
    public void foregroundPkgAndForegroundPackageSanitizeIdentically() throws Exception {
        String base = "\"status\":\"OK\",\"observation_text\":\"[e1] Add to cart\\n[e9] DM\\n"
                + "Your verification code is 482913\","
                + "\"windows\":[{\"window_id\":1,\"package\":\"com.example.shop\",\"text\":[\"[e1] Add to cart\"]},"
                + "{\"window_id\":2,\"package\":\"com.chat.app\",\"text\":[\"[e9] DM\"]}]";
        UiObservationSanitizer s = new UiObservationSanitizer();
        UiObservationSanitizer.Sanitized a = s.sanitize(
                new org.json.JSONObject("{" + base + ",\"foreground_pkg\":\"com.example.shop\"}"),
                UiObservationSanitizer.allowedPackages("{}"));
        UiObservationSanitizer.Sanitized b = s.sanitize(
                new org.json.JSONObject("{" + base + ",\"foreground_package\":\"com.example.shop\"}"),
                UiObservationSanitizer.allowedPackages("{}"));

        String ta = a.obs().getString("observation_text");
        assertEquals(b.obs().getString("observation_text"), ta);
        assertEquals(b.keptWindows(), a.keptWindows());
        assertEquals(b.strippedWindows(), a.strippedWindows());
        assertEquals(b.redactedCount(), a.redactedCount());
        assertEquals(1, a.keptWindows());
        assertEquals(1, a.strippedWindows());
        assertTrue(ta.contains("[e1] Add to cart"));
        assertFalse(ta.contains("DM"));
        assertFalse(ta.contains("482913"));
        // High-risk source attribution comes from the foreground package under either key.
        assertTrue(ta, ta.contains("a code from com.example.shop"));
    }

    @Test
    public void foregroundPackageHelperPrefersLongKeyAndIgnoresSentinels() throws Exception {
        assertEquals("a", UiObservationSanitizer.foregroundPackage(
                new org.json.JSONObject("{\"foreground_package\":\"a\",\"foreground_pkg\":\"b\"}")));
        assertEquals("b", UiObservationSanitizer.foregroundPackage(
                new org.json.JSONObject("{\"foreground_package\":\" \",\"foreground_pkg\":\" b \"}")));
        assertEquals("", UiObservationSanitizer.foregroundPackage(
                new org.json.JSONObject("{\"foreground_pkg\":\"[blocked]\"}")));
        assertEquals("", UiObservationSanitizer.foregroundPackage(
                new org.json.JSONObject("{\"foreground_pkg\":\"[scope_empty]\"}")));
        assertEquals("", UiObservationSanitizer.foregroundPackage(new org.json.JSONObject("{}")));
        assertEquals("", UiObservationSanitizer.foregroundPackage(null));
    }

    @Test
    public void foregroundPkgFeedsBarrierPackageCue() {
        // "Fingerprint sensor" alone is only a biometric barrier when the foreground is a system biometric package.
        for (String key : List.of("foreground_pkg", "foreground_package")) {
            FakeActuator act = new FakeActuator();
            act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"s1\",\"" + key
                    + "\":\"com.android.systemui\",\"observation_text\":\"Fingerprint sensor\"}");
            act.execResponses.add("{\"status\":\"VERIFIED\",\"detail\":\"done\"}");
            RecordingModel model = new RecordingModel(DONE);
            UiStepRunner.Result r = runner(act, model, null, 3, new ArrayList<>())
                    .run("t-bar", "Unlock", "{}", new TurnGate());
            assertEquals(key, UiStepRunner.Status.NEEDS_USER, r.status);
            assertTrue(key, model.prompts.isEmpty());
            assertTrue(key, act.executedActions.isEmpty());
        }
    }

    // ---------------------------------------------------------------- escalation

    @Test
    public void sameScreenStreakUsesEscalationModelAuditsAndHaltsAfterMaxEscalations() {
        FakeActuator act = new FakeActuator();
        act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"stuck\",\"observation_text\":\"[e1] Next\"}");
        act.execResponses.add("{\"status\":\"VERIFIED\",\"detail\":\"tapped\"}");

        RecordingModel primary = new RecordingModel(TAP_E1);
        RecordingModel upgraded = new RecordingModel(TAP_E1);
        List<Map<String, Object>> audit = new ArrayList<>();
        UiStepRunner.Result r = runner(act, primary, upgraded, 10, audit)
                .run("t-stuck", "Advance", "{}", new TurnGate());

        assertEquals(UiStepRunner.Status.NEEDS_USER, r.status);
        assertEquals("escalation model used exactly MAX_ESCALATIONS times",
                UiStepRunner.MAX_ESCALATIONS, upgraded.prompts.size());
        assertEquals(List.of("ui-3", "ui-4"), upgraded.callIds);
        assertEquals(List.of("ui-1", "ui-2"), primary.callIds);
        assertTrue(upgraded.prompts.stream().allMatch(p -> p.contains("stuck_hint:")));
        assertTrue(primary.prompts.stream().noneMatch(p -> p.contains("stuck_hint:")));

        List<Map<String, Object>> esc = events(audit, "ui.escalation");
        assertEquals(UiStepRunner.MAX_ESCALATIONS, esc.size());
        for (int i = 0; i < esc.size(); i++) {
            Map<String, Object> e = esc.get(i);
            assertEquals("t-stuck", e.get("turn_id"));
            assertEquals("same_screen", e.get("reason"));
            assertEquals(i + 1, e.get("escalation_count"));
            assertEquals(UiStepRunner.MAX_ESCALATIONS, e.get("max_escalations"));
            assertEquals(Boolean.TRUE, e.get("upgraded_model"));
            assertTrue(e.containsKey("step"));
        }
        assertEquals(1, events(audit, "ui.escalation_exhausted").size());
        assertEquals(4, act.executedActions.size()); // halted before a 5th action
    }

    @Test
    public void escalationWithoutUpgradedModelReusesPrimaryWithHint() {
        FakeActuator act = new FakeActuator();
        act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"stuck\",\"observation_text\":\"[e1] Next\"}");
        act.execResponses.add("{\"status\":\"VERIFIED\",\"detail\":\"tapped\"}");
        RecordingModel primary = new RecordingModel(TAP_E1);
        List<Map<String, Object>> audit = new ArrayList<>();

        UiStepRunner.Result r = new UiStepRunner(act, primary, null, 10).run("t", "Advance", "{}", new TurnGate());
        assertEquals(UiStepRunner.Status.NEEDS_USER, r.status);
        assertEquals(4, primary.prompts.size());
        assertEquals(2, primary.prompts.stream().filter(p -> p.contains("stuck_hint:")).count());

        runner(act, new RecordingModel(TAP_E1), null, 10, audit).run("t2", "Advance", "{}", new TurnGate());
        assertTrue(events(audit, "ui.escalation").stream()
                .allMatch(e -> Boolean.FALSE.equals(e.get("upgraded_model"))));
    }

    @Test
    public void repeatedIneffectiveActionEscalatesEvenWhenScreenSigChanges() {
        // Signatures keep changing (e.g. a ticking clock) but the same tap keeps failing.
        FakeActuator act = new FakeActuator();
        for (int i = 1; i <= 10; i++) {
            act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"clock" + i
                    + "\",\"observation_text\":\"[e1] Submit\"}");
        }
        act.execResponses.add("{\"status\":\"FAILED\",\"reason\":\"no_effect\",\"detail\":\"nothing happened\"}");

        RecordingModel primary = new RecordingModel(TAP_E1);
        RecordingModel upgraded = new RecordingModel(TAP_E1);
        List<Map<String, Object>> audit = new ArrayList<>();
        UiStepRunner.Result r = runner(act, primary, upgraded, 10, audit)
                .run("t-ineff", "Submit", "{}", new TurnGate());

        assertEquals(UiStepRunner.Status.NEEDS_USER, r.status);
        assertEquals(UiStepRunner.MAX_ESCALATIONS, upgraded.prompts.size());
        assertTrue(upgraded.prompts.get(0).contains("same action was repeated"));
        List<Map<String, Object>> esc = events(audit, "ui.escalation");
        assertEquals(UiStepRunner.MAX_ESCALATIONS, esc.size());
        assertTrue(esc.stream().allMatch(e -> "repeated_ineffective_action".equals(e.get("reason"))));
        List<Map<String, Object>> exhausted = events(audit, "ui.escalation_exhausted");
        assertEquals(1, exhausted.size());
        assertEquals(UiStepRunner.MAX_ESCALATIONS + 1, exhausted.get(0).get("escalation_count"));
    }

    @Test
    public void abaOscillationEscalatesAndHaltsAfterMaxEscalations() {
        // tap e1 on A -> B, tap e2 on B -> A, forever.
        FakeActuator act = new FakeActuator();
        for (int i = 0; i < 12; i++) {
            String sig = i % 2 == 0 ? "A" : "B";
            act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"" + sig
                    + "\",\"observation_text\":\"[e1] Open\\n[e2] Back\"}");
        }
        act.execResponses.add("{\"status\":\"VERIFIED\",\"detail\":\"tapped\"}");

        RecordingModel primary = new RecordingModel(TAP_E1, TAP_E2, TAP_E1, TAP_E2, TAP_E1, TAP_E2,
                TAP_E1, TAP_E2, TAP_E1, TAP_E2, TAP_E1, TAP_E2);
        RecordingModel upgraded = new RecordingModel(TAP_E1);
        List<Map<String, Object>> audit = new ArrayList<>();
        UiStepRunner.Result r = runner(act, primary, upgraded, 12, audit)
                .run("t-osc", "Find it", "{}", new TurnGate());

        assertEquals(UiStepRunner.Status.NEEDS_USER, r.status);
        assertTrue(upgraded.prompts.size() <= UiStepRunner.MAX_ESCALATIONS);
        assertEquals(UiStepRunner.MAX_ESCALATIONS, upgraded.prompts.size());
        assertTrue(upgraded.prompts.get(0).contains("oscillating"));
        List<Map<String, Object>> esc = events(audit, "ui.escalation");
        assertEquals(UiStepRunner.MAX_ESCALATIONS, esc.size());
        assertTrue(esc.stream().allMatch(e -> "oscillation".equals(e.get("reason"))));
        assertEquals(1, events(audit, "ui.escalation_exhausted").size());
        assertTrue(r.steps < 12);
    }

    @Test
    public void escalationRecoveryCompletesTaskWithoutExhaustion() {
        FakeActuator act = new FakeActuator();
        act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"stuck\",\"observation_text\":\"[e1] Next\"}");
        act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"stuck\",\"observation_text\":\"[e1] Next\"}");
        act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"stuck\",\"observation_text\":\"[e1] Next\"}");
        act.observations.add("{\"status\":\"OK\",\"screen_sig\":\"done\",\"observation_text\":\"Finished\"}");
        act.execResponses.add("{\"status\":\"VERIFIED\",\"detail\":\"ok\"}");

        RecordingModel primary = new RecordingModel(TAP_E1, TAP_E1, DONE);
        RecordingModel upgraded = new RecordingModel(TAP_E2);
        List<Map<String, Object>> audit = new ArrayList<>();
        UiStepRunner.Result r = runner(act, primary, upgraded, 10, audit)
                .run("t-rec", "Advance", "{}", new TurnGate());

        assertEquals(UiStepRunner.Status.VERIFIED, r.status);
        assertEquals(1, upgraded.prompts.size());
        assertEquals(1, r.escalations);
        assertTrue(act.executedActions.get(2).contains("\"id\":\"e2\""));
        assertTrue(events(audit, "ui.escalation_exhausted").isEmpty());
    }

    @Test
    public void sentinelInPrimaryForegroundKeyFallsBackToForegroundPkg() {
        org.json.JSONObject mixed = new org.json.JSONObject(Map.of(
                "foreground_package", "[blocked]",
                "foreground_pkg", "com.android.systemui"));
        assertEquals("com.android.systemui", UiObservationSanitizer.foregroundPackage(mixed));
        org.json.JSONObject onlySentinel = new org.json.JSONObject(Map.of("foreground_pkg", "[scope_empty]"));
        assertEquals("", UiObservationSanitizer.foregroundPackage(onlySentinel));
    }
}
