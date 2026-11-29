package com.vos.session.eval;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.session.ModelPolicy;
import com.vos.session.eval.VisionModelComparator.ComparisonReport;
import com.vos.session.eval.VisionModelComparator.Reason;
import com.vos.session.eval.VisionModelComparator.TaskDelta;
import com.vos.session.eval.VisionModelComparator.Tier;
import com.vos.session.eval.VisionModelComparator.VisionBindings;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** M3-MODEL-01 (#170): cheap vs best {@code vision_step} comparison. */
public final class VisionModelComparatorTest {
    private static final String CHEAP = "xai:grok-4.20-0309-non-reasoning";
    private static final String BEST = "xai:grok-vision-best";

    private final List<Map<String, Object>> audit = new ArrayList<>();

    private static String shippedPolicyJson() throws Exception {
        return new String(Files.readAllBytes(Path.of("src/main/res/raw/model_policy.json")),
                StandardCharsets.UTF_8);
    }

    /** The shipped policy plus a costlier vision model and a two-entry {@code vision_step} class. */
    private static ModelPolicy policyWithVisionStep() throws Exception {
        JSONObject root = new JSONObject(shippedPolicyJson());
        root.getJSONArray("registry").put(new JSONObject()
                .put("id", BEST)
                .put("kind", "text_chat")
                .put("where", "cloud:xai")
                .put("vendor", "xai")
                .put("cost_tier", 3));
        root.getJSONObject("policy").put(VisionModelComparator.VISION_STEP,
                new JSONArray().put(BEST).put(CHEAP));
        return new ModelPolicy(root.toString());
    }

    @Test
    public void shippedPolicyLeavesVisionStepUnboundAndUiStepSingleBound() throws Exception {
        ModelPolicy shipped = new ModelPolicy(shippedPolicyJson());

        VisionBindings vision = VisionModelComparator.resolveBindings(shipped);
        assertEquals("vision_step", vision.taskClass());
        assertFalse(vision.bound());
        assertFalse(vision.singleBinding());
        assertNull(vision.modelId(Tier.CHEAP));
        assertNull(vision.modelId(Tier.BEST));

        VisionBindings ui = VisionModelComparator.resolveBindings(shipped, "ui_step", false, e -> true);
        assertTrue(ui.bound());
        assertTrue(ui.singleBinding());
        assertEquals(CHEAP, ui.modelId(Tier.CHEAP));
        assertEquals(CHEAP, ui.modelId(Tier.BEST));
    }

    @Test
    public void resolvesCheapAsLowestAndBestAsHighestCostTierRegardlessOfPolicyOrder() throws Exception {
        ModelPolicy policy = policyWithVisionStep();
        VisionBindings b = VisionModelComparator.resolveBindings(policy);
        assertTrue(b.bound());
        assertFalse(b.singleBinding());
        assertEquals(CHEAP, b.modelId(Tier.CHEAP)); // cost_tier 1, listed second
        assertEquals(BEST, b.modelId(Tier.BEST)); // cost_tier 3, listed first
        assertSame(policy.entry(CHEAP), b.entry(Tier.CHEAP));

        // The best model unavailable (no key): both tiers fall to the one that is left.
        VisionBindings noBest = VisionModelComparator.resolveBindings(
                policy, VisionModelComparator.VISION_STEP, false, e -> !e.id.equals(BEST));
        assertTrue(noBest.singleBinding());
        assertEquals(CHEAP, noBest.modelId(Tier.BEST));

        // Nothing available: unbound, not a guess.
        assertFalse(VisionModelComparator.resolveBindings(
                policy, VisionModelComparator.VISION_STEP, false, e -> false).bound());
    }

    @Test
    public void debugOnlyAndTierlessEntriesAreSkippedInReleaseBuilds() throws Exception {
        JSONObject root = new JSONObject(shippedPolicyJson());
        root.getJSONArray("registry").put(new JSONObject()
                .put("id", "cloud:tierless").put("kind", "text_chat").put("where", "cloud:xai"));
        root.getJSONObject("policy").put("vision_step",
                new JSONArray().put("debug:scripted_ui").put("cloud:tierless").put(CHEAP));
        ModelPolicy policy = new ModelPolicy(root.toString());

        VisionBindings release = VisionModelComparator.resolveBindings(policy);
        assertTrue(release.singleBinding());
        assertEquals(CHEAP, release.modelId(Tier.CHEAP));

        VisionBindings debug = VisionModelComparator.resolveBindings(policy, "vision_step", true, e -> true);
        assertEquals("debug:scripted_ui", debug.modelId(Tier.CHEAP)); // cost_tier 0
        assertEquals(CHEAP, debug.modelId(Tier.BEST)); // cost_tier 1; tierless never ranked
    }

    @Test
    public void aggregatesCheapVsBestSuccessAndCostOverPairedTasks() throws Exception {
        VisionModelComparator cmp = new VisionModelComparator(audit::add);
        // settings.wifi: cheap 1/2, best 2/2.
        cmp.record("settings.wifi", Tier.CHEAP, CHEAP, true, 6, 4000L, 1_000L, 0);
        cmp.record("settings.wifi", Tier.CHEAP, CHEAP, false, 12, 9000L, 2_500L, 1);
        cmp.record("settings.wifi", Tier.BEST, BEST, true, 5, 3000L, 8_000L, 0);
        cmp.record("settings.wifi", Tier.BEST, BEST, true, 4, 2500L, 7_000L, 0);
        // clock.alarm: cheap 1/1, best 1/1.
        cmp.record("clock.alarm", Tier.CHEAP, CHEAP, true, 3, 1500L, 500L, 0);
        cmp.record("clock.alarm", Tier.BEST, BEST, true, 3, 1400L, 4_000L, 0);

        ComparisonReport r = cmp.report();
        assertTrue(r.hasComparison());
        assertEquals(2, r.pairedTaskCount());
        assertEquals(2.0 / 3.0, r.cheapSuccessRate(), 1e-12);
        assertEquals(1.0, r.bestSuccessRate(), 0.0);
        assertEquals(4_000L, r.cheapTotalCostMicros());
        assertEquals(19_000L, r.bestTotalCostMicros());
        assertEquals(1, r.totalEscalations());
        assertEquals(0, r.auditedEscalations());
        assertFalse(r.allEscalationsAudited());
        assertFalse(r.costSaturated());
        assertNull(r.cheapModelId());
        assertEquals(List.of(), r.unpairedTaskIds());

        TaskDelta wifi = r.taskDeltas().get(0);
        assertEquals("settings.wifi", wifi.taskId());
        assertEquals(2, wifi.cheapRuns());
        assertEquals(0.5, wifi.cheapSuccessRate(), 0.0);
        assertEquals(1.0, wifi.bestSuccessRate(), 0.0);
        assertEquals(0.5, wifi.successRateDelta(), 0.0);
        assertEquals(3_500L, wifi.cheapCostMicros());
        assertEquals(15_000L, wifi.bestCostMicros());
        assertEquals(11_500L, wifi.costDeltaMicros());
        assertEquals(13_000L, wifi.cheapLatencyMs());
        assertEquals(18L, wifi.cheapSteps());
        assertEquals(1, wifi.cheapEscalations());
        assertEquals("clock.alarm", r.taskDeltas().get(1).taskId());
        assertEquals(0.0, r.taskDeltas().get(1).successRateDelta(), 0.0);

        JSONObject json = r.toJson();
        assertEquals("vos.eval.model_compare.v1", json.getString("schema"));
        assertEquals("M3-MODEL-01", json.getString("test"));
        assertEquals("#170", json.getJSONArray("refs").getString(0));
        assertTrue(json.isNull("cheapModelId"));
        assertEquals(19_000L, json.getLong("bestTotalCostMicros"));
        assertEquals(2, json.getJSONArray("taskDeltas").length());
        assertEquals(11_500L, json.getJSONArray("taskDeltas").getJSONObject(0).getLong("costDeltaMicros"));
    }

    @Test
    public void escalationIsAuditedWithExactlyTheStructuredTokens() throws Exception {
        VisionBindings b = VisionModelComparator.resolveBindings(policyWithVisionStep());
        VisionModelComparator cmp = new VisionModelComparator(b, audit::add);
        cmp.record("spotify.search", Tier.CHEAP, CHEAP, true, 9, 7000L, 3_000L, 1);
        cmp.record("spotify.search", Tier.BEST, BEST, true, 6, 5000L, 9_000L, 0);
        Map<String, Object> event = cmp.recordEscalation(
                "spotify.search", Tier.CHEAP, Tier.BEST, CHEAP, BEST, Reason.DENSE_UI, 4);

        assertEquals(1, audit.size());
        assertSame(event, audit.get(0));
        assertEquals(Set.of("event", "taskId", "fromTier", "toTier", "fromModel", "toModel", "reason",
                "stepIndex"), event.keySet());
        assertEquals("vision.model_escalation", event.get("event"));
        assertEquals("spotify.search", event.get("taskId"));
        assertEquals("cheap", event.get("fromTier"));
        assertEquals("best", event.get("toTier"));
        assertEquals(CHEAP, event.get("fromModel"));
        assertEquals(BEST, event.get("toModel"));
        assertEquals("dense_ui", event.get("reason"));
        assertEquals(4, event.get("stepIndex"));
        assertThrows(UnsupportedOperationException.class, () -> event.put("screenText", "x"));

        ComparisonReport r = cmp.report();
        assertEquals(CHEAP, r.cheapModelId());
        assertEquals(BEST, r.bestModelId());
        assertEquals(1, r.totalEscalations());
        assertEquals(1, r.auditedEscalations());
        assertTrue(r.allEscalationsAudited());
    }

    @Test
    public void freeTextNeverReachesTheAudit() {
        VisionModelComparator cmp = new VisionModelComparator(audit::add);
        String[] unsafe = {
            "text mom I'm late", "owner@example.com", "https://x.test/a", "path/to/file", "",
            " leading", "-leading-dash", "tab\tsplit", "new\nline", "x".repeat(97), "café",
        };
        for (String s : unsafe) {
            assertFalse(s, VisionModelComparator.isToken(s));
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> cmp.recordEscalation(s, Tier.CHEAP, Tier.BEST, CHEAP, BEST, Reason.STUCK, 0));
            assertFalse("message must not echo the rejected value", !s.isEmpty() && e.getMessage().contains(s));
            assertThrows(IllegalArgumentException.class,
                    () -> cmp.recordEscalation("t1", Tier.CHEAP, Tier.BEST, s, BEST, Reason.STUCK, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> cmp.recordEscalation("t1", Tier.CHEAP, Tier.BEST, CHEAP, s, Reason.STUCK, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> cmp.record(s, Tier.CHEAP, CHEAP, true, 1, 1L, 1L, 0));
        }
        assertTrue(VisionModelComparator.isToken("claude-vision-20241022"));
        assertTrue(VisionModelComparator.isToken("aw.task_017:retry-2"));
        assertTrue(VisionModelComparator.isToken("x".repeat(96)));
        assertEquals(0, audit.size());
        assertEquals(0, cmp.report().auditedEscalations());
    }

    @Test
    public void escalationMustGoUpATierAndMatchTheBindings() throws Exception {
        VisionModelComparator unbound = new VisionModelComparator(audit::add);
        assertThrows(IllegalArgumentException.class,
                () -> unbound.recordEscalation("t1", Tier.BEST, Tier.CHEAP, BEST, CHEAP, Reason.STUCK, 1));
        assertThrows(IllegalArgumentException.class,
                () -> unbound.recordEscalation("t1", Tier.CHEAP, Tier.CHEAP, CHEAP, CHEAP, Reason.STUCK, 1));
        assertThrows(IllegalArgumentException.class,
                () -> unbound.recordEscalation("t1", Tier.CHEAP, Tier.BEST, CHEAP, BEST, Reason.STUCK, -1));
        assertThrows(NullPointerException.class,
                () -> unbound.recordEscalation("t1", Tier.CHEAP, Tier.BEST, CHEAP, BEST, null, 1));

        VisionModelComparator bound = new VisionModelComparator(
                VisionModelComparator.resolveBindings(policyWithVisionStep()), audit::add);
        assertThrows(IllegalArgumentException.class,
                () -> bound.recordEscalation("t1", Tier.CHEAP, Tier.BEST, CHEAP, "xai:other", Reason.STUCK, 1));
        assertThrows(IllegalArgumentException.class,
                () -> bound.record("t1", Tier.BEST, CHEAP, true, 1, 1L, 1L, 0));
        assertEquals(0, audit.size());

        // Unbound bindings disable the model check rather than rejecting everything.
        VisionModelComparator lax = new VisionModelComparator(
                VisionModelComparator.resolveBindings(new ModelPolicy(shippedPolicyJson())), audit::add);
        lax.record("t1", Tier.BEST, "any:model", true, 1, 1L, 1L, 0);
        assertNull(lax.report().bestModelId());
    }

    @Test
    public void costAccumulationSaturatesInsteadOfWrapping() {
        VisionModelComparator cmp = new VisionModelComparator(audit::add);
        cmp.record("big", Tier.CHEAP, CHEAP, true, 1, Long.MAX_VALUE, Long.MAX_VALUE - 10, 0);
        cmp.record("big", Tier.CHEAP, CHEAP, true, 1, Long.MAX_VALUE, 100L, 0);
        cmp.record("big", Tier.BEST, BEST, true, Integer.MAX_VALUE, 1L, 5L, Integer.MAX_VALUE);
        cmp.record("big", Tier.BEST, BEST, true, Integer.MAX_VALUE, 1L, 5L, Integer.MAX_VALUE);

        ComparisonReport r = cmp.report();
        assertTrue(r.costSaturated());
        assertEquals(Long.MAX_VALUE, r.cheapTotalCostMicros());
        assertEquals(10L, r.bestTotalCostMicros());
        assertEquals(Integer.MAX_VALUE, r.totalEscalations());
        TaskDelta d = r.taskDeltas().get(0);
        assertEquals(Long.MAX_VALUE, d.cheapLatencyMs());
        assertEquals(2L * Integer.MAX_VALUE, d.bestSteps());
        assertEquals(10L - Long.MAX_VALUE, d.costDeltaMicros());

        // Saturation across tasks, each below the limit on its own.
        VisionModelComparator across = new VisionModelComparator(audit::add);
        for (String task : List.of("a", "b")) {
            across.record(task, Tier.CHEAP, CHEAP, true, 1, 1L, 1L, 0);
            across.record(task, Tier.BEST, BEST, true, 1, 1L, Long.MAX_VALUE / 2 + 1, 0);
        }
        ComparisonReport r2 = across.report();
        assertTrue(r2.costSaturated());
        assertEquals(Long.MAX_VALUE, r2.bestTotalCostMicros());
        assertEquals(2L, r2.cheapTotalCostMicros());

        assertEquals(Long.MAX_VALUE, VisionModelComparator.saturatingAdd(Long.MAX_VALUE, 1L));
        assertEquals(Long.MIN_VALUE, VisionModelComparator.saturatingAdd(Long.MIN_VALUE, -1L));
        assertEquals(Integer.MAX_VALUE, VisionModelComparator.saturatingAdd(Integer.MAX_VALUE, 1));
    }

    @Test
    public void emptyAndUnpairedTasksDoNotSkewTheHeadline() throws Exception {
        ComparisonReport empty = new VisionModelComparator(audit::add).report();
        assertFalse(empty.hasComparison());
        assertEquals(0, empty.pairedTaskCount());
        assertEquals(0.0, empty.cheapSuccessRate(), 0.0);
        assertEquals(0.0, empty.bestSuccessRate(), 0.0);
        assertEquals(0L, empty.cheapTotalCostMicros());
        assertTrue(empty.allEscalationsAudited());
        assertEquals(List.of(), empty.taskDeltas());
        assertEquals(0, empty.toJson().getInt("pairedTaskCount"));

        VisionModelComparator cmp = new VisionModelComparator(audit::add);
        cmp.record("only.cheap", Tier.CHEAP, CHEAP, false, 20, 9000L, 9_999L, 2);
        cmp.record("only.best", Tier.BEST, BEST, true, 2, 900L, 1L, 0);
        cmp.record("paired", Tier.CHEAP, CHEAP, true, 3, 1000L, 100L, 0);
        cmp.record("paired", Tier.BEST, BEST, false, 3, 1000L, 400L, 0);
        ComparisonReport r = cmp.report();
        assertEquals(1, r.pairedTaskCount());
        assertEquals(List.of("only.cheap", "only.best"), r.unpairedTaskIds());
        assertEquals(1.0, r.cheapSuccessRate(), 0.0);
        assertEquals(0.0, r.bestSuccessRate(), 0.0);
        assertEquals(100L, r.cheapTotalCostMicros());
        assertEquals(400L, r.bestTotalCostMicros());
        assertEquals(2, r.totalEscalations()); // escalations count on every task, paired or not
        assertEquals(-1.0, r.taskDeltas().get(0).successRateDelta(), 0.0);
        assertEquals(List.of("only.cheap", "only.best"),
                List.of(r.toJson().getJSONArray("unpairedTaskIds").getString(0),
                        r.toJson().getJSONArray("unpairedTaskIds").getString(1)));
    }

    @Test
    public void reportIsAnImmutableSnapshot() {
        VisionModelComparator cmp = new VisionModelComparator(audit::add);
        cmp.record("t1", Tier.CHEAP, CHEAP, true, 1, 1L, 1L, 0);
        cmp.record("t1", Tier.BEST, BEST, true, 1, 1L, 2L, 0);
        ComparisonReport before = cmp.report();
        cmp.record("t2", Tier.CHEAP, CHEAP, true, 1, 1L, 1L, 0);
        cmp.record("t2", Tier.BEST, BEST, true, 1, 1L, 2L, 0);
        assertEquals(1, before.pairedTaskCount());
        assertEquals(1, before.taskDeltas().size());
        assertEquals(2, cmp.report().pairedTaskCount());
        assertThrows(UnsupportedOperationException.class, () -> before.taskDeltas().clear());
        assertThrows(UnsupportedOperationException.class, () -> before.unpairedTaskIds().add("x"));
    }

    @Test
    public void taskRunRejectsNegativeOrMissingFields() {
        assertThrows(IllegalArgumentException.class,
                () -> new VisionModelComparator.TaskRun("t", Tier.CHEAP, CHEAP, true, -1, 0L, 0L, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new VisionModelComparator.TaskRun("t", Tier.CHEAP, CHEAP, true, 0, -1L, 0L, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new VisionModelComparator.TaskRun("t", Tier.CHEAP, CHEAP, true, 0, 0L, -1L, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new VisionModelComparator.TaskRun("t", Tier.CHEAP, CHEAP, true, 0, 0L, 0L, -1));
        assertThrows(NullPointerException.class,
                () -> new VisionModelComparator.TaskRun("t", null, CHEAP, true, 0, 0L, 0L, 0));
        assertThrows(NullPointerException.class,
                () -> new VisionModelComparator.TaskRun(null, Tier.CHEAP, CHEAP, true, 0, 0L, 0L, 0));
        assertThrows(NullPointerException.class, () -> new VisionModelComparator(null));
    }
}
