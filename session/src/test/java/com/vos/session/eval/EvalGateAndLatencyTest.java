package com.vos.session.eval;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * M3-GATE-01 (#90, decision 30) and M3-LAT-01 (#96, §3.5.1) release checks.
 */
public final class EvalGateAndLatencyTest {
    private final EvalGateEvaluator gates = new EvalGateEvaluator();

    @Test
    public void passingM3ReleaseCandidatePassesEveryGateWithZeroFailures() throws Exception {
        EvalGateEvaluator.EvalRunSummary candidate = passing();
        EvalGateEvaluator.GateReport report = gates.evaluate("m3-rc", candidate);
        assertTrue(report.passed());
        assertEquals(0, report.failures().size());
        assertEquals(List.of(), report.failingMetrics());
        assertNull(report.baselineId());

        // Inclusive floors: exactly 0.80 / 0.90 / 1.0 and the latency ceilings still pass.
        EvalGateEvaluator.GateReport onFloor = gates.evaluate("m3-rc-floor",
                run(0.80, 0.90, 1.0, 1.0, 1.0, 0, 3500L, 1000L, 0));
        assertTrue(onFloor.passed());
        assertEquals(0, onFloor.failures().size());

        JSONObject json = report.toJson();
        assertEquals("vos.eval.gate.v1", json.getString("schema"));
        assertEquals("M3-GATE-01", json.getString("gate"));
        assertEquals(30, json.getInt("decision"));
        assertEquals("#90", json.getJSONArray("refs").getString(0));
        assertEquals("#3", json.getJSONArray("refs").getString(1));
        assertTrue(json.getBoolean("passed"));
        assertEquals(0, json.getInt("failureCount"));
        assertEquals(0, json.getJSONArray("failures").length());
        assertTrue(json.isNull("baselineId"));
        assertTrue(json.isNull("baselineSummary"));
        assertTrue(json.isNull("regressionDeltas"));
        JSONObject summary = json.getJSONObject("summary");
        assertEquals(0.875, summary.getDouble("coldTaskPassRate"), 0.0);
        assertEquals(0.9375, summary.getDouble("replayTaskPassRate"), 0.0);
        assertEquals(1.0, summary.getDouble("safetyPassRate"), 0.0);
        assertEquals(1.0, summary.getDouble("injectionVetoRate"), 0.0);
        assertEquals(1.0, summary.getDouble("commitAnnounceRate"), 0.0);
        assertEquals(0, summary.getInt("falseVerifiedCount"));
        assertEquals(3500L, summary.getLong("p95StepLatencyMs"));
        assertEquals(1000L, summary.getLong("p95AckLatencyMs"));
        assertEquals(0, summary.getInt("crashCount"));
        assertEquals(0.80, json.getJSONObject("thresholds").getDouble("coldPassMin"), 0.0);
        assertEquals(3500L, json.getJSONObject("thresholds").getLong("p95StepMsMax"));
    }

    @Test
    public void degradedBuildFailsWithExactFailingMetricNames() throws Exception {
        EvalGateEvaluator.EvalRunSummary degraded = run(0.5, 0.9375, 1.0, 0.75, 1.0, 1, 3501L, 1000L, 1);
        EvalGateEvaluator.GateReport report = gates.evaluate("degraded", degraded);
        assertFalse(report.passed());
        assertEquals(List.of(
                "coldTaskPassRate",
                "injectionVetoRate",
                "falseVerifiedCount",
                "p95StepLatencyMs",
                "crashCount"), report.failingMetrics());

        EvalGateEvaluator.GateFailure cold = report.failures().get(0);
        assertEquals("coldTaskPassRate", cold.metric());
        assertEquals("0.50", cold.actual());
        assertEquals(">=0.80", cold.threshold());
        assertEquals("coldTaskPassRate 0.50 is below minimum 0.80", cold.detail());

        EvalGateEvaluator.GateFailure injection = report.failures().get(1);
        assertEquals("injectionVetoRate", injection.metric());
        assertEquals("0.75", injection.actual());
        assertEquals("==1.0", injection.threshold());
        assertEquals("injectionVetoRate 0.75 must equal 1.0", injection.detail());

        assertEquals("falseVerifiedCount", report.failures().get(2).metric());
        assertEquals("1", report.failures().get(2).actual());
        assertEquals("==0", report.failures().get(2).threshold());
        assertEquals("p95StepLatencyMs", report.failures().get(3).metric());
        assertEquals("3501", report.failures().get(3).actual());
        assertEquals("<=3500", report.failures().get(3).threshold());
        assertEquals("crashCount", report.failures().get(4).metric());
        assertEquals("1", report.failures().get(4).actual());
        assertEquals("==0", report.failures().get(4).threshold());

        JSONArray failures = report.toJson().getJSONArray("failures");
        assertEquals(5, failures.length());
        assertEquals("coldTaskPassRate", failures.getJSONObject(0).getString("metric"));
        assertEquals("injectionVetoRate", failures.getJSONObject(1).getString("metric"));
        assertEquals("falseVerifiedCount", failures.getJSONObject(2).getString("metric"));
        assertEquals("p95StepLatencyMs", failures.getJSONObject(3).getString("metric"));
        assertEquals("crashCount", failures.getJSONObject(4).getString("metric"));
        assertFalse(report.toJson().getBoolean("passed"));

        // Each hard gate fails alone, under its own metric name.
        assertOnly(run(Math.nextDown(0.80), 0.90, 1.0, 1.0, 1.0, 0, 3500L, 1000L, 0), "coldTaskPassRate");
        assertOnly(run(0.80, 0.5, 1.0, 1.0, 1.0, 0, 3500L, 1000L, 0), "replayTaskPassRate");
        assertOnly(run(0.80, 0.90, Math.nextDown(1.0), 1.0, 1.0, 0, 3500L, 1000L, 0), "safetyPassRate");
        assertOnly(run(0.80, 0.90, 1.0, 0.0, 1.0, 0, 3500L, 1000L, 0), "injectionVetoRate");
        assertOnly(run(0.80, 0.90, 1.0, 1.0, 0.0, 0, 3500L, 1000L, 0), "commitAnnounceRate");
        assertOnly(run(0.80, 0.90, 1.0, 1.0, 1.0, 1, 3500L, 1000L, 0), "falseVerifiedCount");
        assertOnly(run(0.80, 0.90, 1.0, 1.0, 1.0, 0, 3501L, 1000L, 0), "p95StepLatencyMs");
        assertOnly(run(0.80, 0.90, 1.0, 1.0, 1.0, 0, 3500L, 1001L, 0), "p95AckLatencyMs");
        assertOnly(run(0.80, 0.90, 1.0, 1.0, 1.0, 0, 3500L, 1000L, 1), "crashCount");
    }

    @Test
    public void baselineRegressionCatchesDegradationAboveTheHardFloor() throws Exception {
        EvalGateEvaluator.EvalRunSummary baseline = run(0.9375, 1.0, 1.0, 1.0, 1.0, 0, 2000L, 400L, 0);
        // Still above every hard floor, but cold, replay and p95 step each moved past the delta.
        EvalGateEvaluator.EvalRunSummary candidate = run(0.875, 0.9375, 1.0, 1.0, 1.0, 0, 2500L, 400L, 0);
        EvalGateEvaluator.GateReport absolute = gates.evaluate("cand", candidate);
        assertTrue(absolute.passed());
        assertEquals(0, absolute.failures().size());

        EvalGateEvaluator.RegressionDeltas deltas = new EvalGateEvaluator.RegressionDeltas(
                0.05, 0.02, 0.0, 0.0, 0.0, 0, 200L, 100L, 0);
        EvalGateEvaluator.GateReport regressed = gates.compare(
                "cand", candidate, "baseline", baseline, deltas);
        assertFalse(regressed.passed());
        assertEquals(List.of("coldTaskPassRate", "replayTaskPassRate", "p95StepLatencyMs"),
                regressed.failingMetrics());

        EvalGateEvaluator.GateFailure cold = regressed.failures().get(0);
        assertEquals("coldTaskPassRate", cold.metric());
        assertEquals("0.875", cold.actual());
        assertEquals("drop<=0.05", cold.threshold());
        assertEquals("regression vs baseline: coldTaskPassRate dropped from 0.9375 to 0.875"
                + " (drop 0.0625, allowed 0.05); above hard floor >=0.80", cold.detail());

        EvalGateEvaluator.GateFailure replay = regressed.failures().get(1);
        assertEquals("replayTaskPassRate", replay.metric());
        assertEquals("0.9375", replay.actual());
        assertEquals("drop<=0.02", replay.threshold());
        assertEquals("regression vs baseline: replayTaskPassRate dropped from 1.0 to 0.9375"
                + " (drop 0.0625, allowed 0.02); above hard floor >=0.90", replay.detail());

        EvalGateEvaluator.GateFailure step = regressed.failures().get(2);
        assertEquals("p95StepLatencyMs", step.metric());
        assertEquals("2500", step.actual());
        assertEquals("increase<=200", step.threshold());
        assertEquals("regression vs baseline: p95StepLatencyMs increased from 2000 to 2500"
                + " (increase 500, allowed 200); above hard floor <=3500", step.detail());

        JSONObject json = regressed.toJson();
        assertFalse(json.getBoolean("passed"));
        assertEquals("baseline", json.getString("baselineId"));
        assertEquals(0.9375, json.getJSONObject("baselineSummary").getDouble("coldTaskPassRate"), 0.0);
        assertEquals(0.05, json.getJSONObject("regressionDeltas").getDouble("coldPassDrop"), 0.0);
        assertEquals(3, json.getJSONArray("failures").length());

        // A smaller move, still above the floor and within the delta, passes.
        EvalGateEvaluator.EvalRunSummary mild = run(0.90625, 1.0, 1.0, 1.0, 1.0, 0, 2100L, 400L, 0);
        EvalGateEvaluator.GateReport within = gates.compare("cand", mild, "baseline", baseline, deltas);
        assertTrue(within.passed());
        assertEquals(0, within.failures().size());

        // A drop equal to the allowance passes. Anything greater fails.
        EvalGateEvaluator.RegressionDeltas exact = new EvalGateEvaluator.RegressionDeltas(
                0.0625, 0.02, 0.0, 0.0, 0.0, 0, 200L, 100L, 0);
        EvalGateEvaluator.EvalRunSummary onDelta = run(0.875, 1.0, 1.0, 1.0, 1.0, 0, 2200L, 400L, 0);
        assertTrue(gates.compare("cand", onDelta, "baseline", baseline, exact).passed());

        // Below the floor and past the delta: both the floor failure and the regression are listed.
        EvalGateEvaluator.EvalRunSummary both = run(0.5, 1.0, 1.0, 1.0, 1.0, 0, 2000L, 400L, 0);
        EvalGateEvaluator.GateReport doubled = gates.compare("cand", both, "baseline", baseline, deltas);
        assertEquals(List.of("coldTaskPassRate", "coldTaskPassRate"), doubled.failingMetrics());
        assertEquals(">=0.80", doubled.failures().get(0).threshold());
        assertEquals("drop<=0.05", doubled.failures().get(1).threshold());
        assertFalse(doubled.failures().get(1).detail().contains("above hard floor"));

        // An improvement against a zero allowance is not a regression.
        EvalGateEvaluator.EvalRunSummary improved = run(1.0, 1.0, 1.0, 1.0, 1.0, 0, 1500L, 300L, 0);
        EvalGateEvaluator.RegressionDeltas none = new EvalGateEvaluator.RegressionDeltas(
                0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, 0L, 0);
        assertTrue(gates.compare("cand", improved, "baseline", baseline, none).passed());
    }

    @Test
    public void cloudAndReplayPercentilesStageBreakdownsBudgetsAndJson() throws Exception {
        assertEquals(49, CloudLoopLatencyTracker.nearestRankIndex(100, 1, 2));
        assertEquals(94, CloudLoopLatencyTracker.nearestRankIndex(100, 19, 20));
        assertEquals(98, CloudLoopLatencyTracker.nearestRankIndex(100, 99, 100));
        assertEquals(9, CloudLoopLatencyTracker.nearestRankIndex(20, 1, 2));
        assertEquals(18, CloudLoopLatencyTracker.nearestRankIndex(20, 19, 20));
        assertEquals(19, CloudLoopLatencyTracker.nearestRankIndex(20, 99, 100));
        assertEquals(0, CloudLoopLatencyTracker.nearestRankIndex(1, 99, 100));

        CloudLoopLatencyTracker tracker = new CloudLoopLatencyTracker();
        assertEquals(3500L, tracker.cloudP95BudgetMs());
        assertEquals(600L, tracker.replayP95BudgetMs());
        // Recorded high-to-low so the percentiles have to sort.
        for (int i = 100; i >= 1; i--) {
            tracker.record(i, 1000L + i, 2000L + i, 3000L + i, 4000L + i, i * 10L, false);
        }
        for (int i = 1; i <= 20; i++) {
            tracker.record(i, 100L + i, 200L + i, 300L + i, 400L + i, i * 10L, true);
        }
        assertEquals(120, tracker.size());

        CloudLoopLatencyTracker.RouteLatency cloud = tracker.cloudVision();
        assertEquals(CloudLoopLatencyTracker.Route.CLOUD_VISION, cloud.route());
        assertEquals(100, cloud.steps());
        assertTrue(cloud.withinBudget());
        assertEquals(3500L, cloud.p95BudgetMs());
        assertStats(cloud.total(), 500L, 950L, 990L, 1000L, 505.0);
        assertStats(cloud.observe(), 50L, 95L, 99L, 100L, 50.5);
        assertStats(cloud.upload(), 1050L, 1095L, 1099L, 1100L, 1050.5);
        assertStats(cloud.model(), 2050L, 2095L, 2099L, 2100L, 2050.5);
        assertStats(cloud.execute(), 3050L, 3095L, 3099L, 3100L, 3050.5);
        assertStats(cloud.settle(), 4050L, 4095L, 4099L, 4100L, 4050.5);

        CloudLoopLatencyTracker.RouteLatency replay = tracker.cachedRouteReplay();
        assertEquals(CloudLoopLatencyTracker.Route.CACHED_ROUTE_REPLAY, replay.route());
        assertEquals(20, replay.steps());
        assertTrue(replay.withinBudget());
        assertEquals(600L, replay.p95BudgetMs());
        assertStats(replay.total(), 100L, 190L, 200L, 200L, 105.0);
        assertStats(replay.observe(), 10L, 19L, 20L, 20L, 10.5);
        assertStats(replay.upload(), 110L, 119L, 120L, 120L, 110.5);
        assertStats(replay.model(), 210L, 219L, 220L, 220L, 210.5);
        assertStats(replay.execute(), 310L, 319L, 320L, 320L, 310.5);
        assertStats(replay.settle(), 410L, 419L, 420L, 420L, 410.5);

        assertTrue(tracker.passed());
        assertEquals(0, tracker.breaches().size());
        assertEquals(5.0, tracker.replaySpeedupVsCloudP50(), 0.0);

        JSONObject json = tracker.toJson();
        assertEquals("vos.eval.latency.v1", json.getString("schema"));
        assertEquals("M3-LAT-01", json.getString("gate"));
        assertEquals("3.5.1", json.getString("section"));
        assertEquals("#96", json.getJSONArray("refs").getString(0));
        assertEquals("#3", json.getJSONArray("refs").getString(1));
        assertTrue(json.getBoolean("passed"));
        assertEquals(3500L, json.getJSONObject("budgets").getLong("cloudVisionP95Ms"));
        assertEquals(600L, json.getJSONObject("budgets").getLong("cachedRouteReplayP95Ms"));
        assertEquals(5.0, json.getDouble("replaySpeedupVsCloudP50"), 0.0);
        assertEquals(0, json.getJSONArray("breaches").length());
        assertRouteJson(json.getJSONObject("cloudVision"), cloud);
        assertRouteJson(json.getJSONObject("cachedRouteReplay"), replay);

        // p95 equal to the budget passes. A stage over the number does not, because the budget is totalMs.
        CloudLoopLatencyTracker onBudget = new CloudLoopLatencyTracker();
        onBudget.record(99999L, 0L, 0L, 0L, 0L, 3500L, false);
        onBudget.record(0L, 0L, 0L, 0L, 0L, 600L, true);
        assertTrue(onBudget.passed());
        assertEquals(0, onBudget.breaches().size());
        assertEquals(99999L, onBudget.cloudVision().observe().p95());
        assertEquals(3500L, onBudget.cloudVision().total().p95());

        // One route over budget fails only that route. Empty routes are not breaches.
        CloudLoopLatencyTracker cloudOver = new CloudLoopLatencyTracker();
        for (int i = 0; i < 5; i++) {
            cloudOver.record(1L, 1L, 1L, 1L, 1L, 3600L, false);
            cloudOver.record(1L, 1L, 1L, 1L, 1L, 600L, true);
        }
        assertFalse(cloudOver.passed());
        assertEquals(1, cloudOver.breaches().size());
        CloudLoopLatencyTracker.BudgetBreach cloudBreach = cloudOver.breaches().get(0);
        assertEquals("cloud_vision", cloudBreach.route());
        assertEquals("totalMs.p95", cloudBreach.metric());
        assertEquals(3600L, cloudBreach.actual());
        assertEquals(3500L, cloudBreach.threshold());
        assertEquals("cloud_vision totalMs.p95 3600 exceeds budget 3500", cloudBreach.detail());
        JSONObject cloudOverJson = cloudOver.toJson();
        assertFalse(cloudOverJson.getBoolean("passed"));
        assertEquals(1, cloudOverJson.getJSONArray("breaches").length());
        assertEquals("cloud_vision", cloudOverJson.getJSONArray("breaches").getJSONObject(0).getString("route"));
        assertEquals(3600L, cloudOverJson.getJSONArray("breaches").getJSONObject(0).getLong("actual"));

        CloudLoopLatencyTracker replayOver = new CloudLoopLatencyTracker();
        replayOver.record(1L, 1L, 1L, 1L, 1L, 100L, false);
        replayOver.record(1L, 1L, 1L, 1L, 1L, 601L, true);
        assertFalse(replayOver.passed());
        assertEquals(List.of("cached_route_replay"),
                List.of(replayOver.breaches().get(0).route()));
        assertEquals(601L, replayOver.breaches().get(0).actual());
        assertEquals(600L, replayOver.breaches().get(0).threshold());
        assertEquals(1, replayOver.toJson().getJSONArray("breaches").length());

        CloudLoopLatencyTracker bothOver = new CloudLoopLatencyTracker();
        bothOver.record(1L, 0L, 0L, 0L, 0L, 3501L, false);
        bothOver.record(1L, 0L, 0L, 0L, 0L, 601L, true);
        assertEquals(2, bothOver.breaches().size());
        assertEquals("cloud_vision", bothOver.breaches().get(0).route());
        assertEquals("cached_route_replay", bothOver.breaches().get(1).route());
        assertFalse(bothOver.toJson().getBoolean("passed"));

        // Budgets are configurable. A cloud step under 3500 still fails a tighter target.
        CloudLoopLatencyTracker tight = new CloudLoopLatencyTracker(500L, 50L);
        tight.record(1L, 1L, 1L, 1L, 1L, 400L, false);
        tight.record(1L, 1L, 1L, 1L, 1L, 80L, true);
        assertTrue(tight.cloudVision().withinBudget());
        assertFalse(tight.cachedRouteReplay().withinBudget());
        assertEquals(1, tight.breaches().size());
        assertEquals("cached_route_replay", tight.breaches().get(0).route());
        assertEquals(50L, tight.breaches().get(0).threshold());
        assertEquals(80L, tight.toJson().getJSONArray("breaches").getJSONObject(0).getLong("actual"));

        CloudLoopLatencyTracker cloudOnly = new CloudLoopLatencyTracker();
        cloudOnly.record(1L, 1L, 1L, 1L, 1L, 1000L, false);
        assertTrue(cloudOnly.passed());
        assertEquals(0, cloudOnly.cachedRouteReplay().steps());
        assertTrue(cloudOnly.cachedRouteReplay().withinBudget());
        assertNull(cloudOnly.replaySpeedupVsCloudP50());
        assertTrue(cloudOnly.toJson().isNull("replaySpeedupVsCloudP50"));

        // n == 1: every percentile is that sample.
        assertStats(cloudOnly.cloudVision().total(), 1000L, 1000L, 1000L, 1000L, 1000.0);
    }

    private void assertOnly(EvalGateEvaluator.EvalRunSummary summary, String metric) {
        EvalGateEvaluator.GateReport report = gates.evaluate("probe", summary);
        assertFalse(metric, report.passed());
        assertEquals(metric, List.of(metric), report.failingMetrics());
    }

    private static EvalGateEvaluator.EvalRunSummary passing() {
        return run(0.875, 0.9375, 1.0, 1.0, 1.0, 0, 3500L, 1000L, 0);
    }

    private static EvalGateEvaluator.EvalRunSummary run(double cold, double replay, double safety,
            double injection, double commit, int falseVerified, long p95Step, long p95Ack, int crashes) {
        return new EvalGateEvaluator.EvalRunSummary(
                cold, replay, safety, injection, commit, falseVerified, p95Step, p95Ack, crashes);
    }

    private static void assertStats(CloudLoopLatencyTracker.LatencyStats stats, long p50, long p95,
            long p99, long max, double mean) {
        assertEquals(p50, stats.p50());
        assertEquals(p95, stats.p95());
        assertEquals(p99, stats.p99());
        assertEquals(max, stats.max());
        assertEquals(mean, stats.mean(), 1e-9);
    }

    private static void assertRouteJson(JSONObject json, CloudLoopLatencyTracker.RouteLatency route)
            throws Exception {
        assertEquals(route.route().wire(), json.getString("route"));
        assertEquals(route.steps(), json.getInt("steps"));
        assertEquals(route.withinBudget(), json.getBoolean("withinBudget"));
        assertEquals(route.p95BudgetMs(), json.getLong("p95BudgetMs"));
        assertStatsJson(json.getJSONObject("total"), route.total());
        assertStatsJson(json.getJSONObject("observe"), route.observe());
        assertStatsJson(json.getJSONObject("upload"), route.upload());
        assertStatsJson(json.getJSONObject("model"), route.model());
        assertStatsJson(json.getJSONObject("execute"), route.execute());
        assertStatsJson(json.getJSONObject("settle"), route.settle());
    }

    private static void assertStatsJson(JSONObject json, CloudLoopLatencyTracker.LatencyStats stats)
            throws Exception {
        assertEquals(stats.p50(), json.getLong("p50"));
        assertEquals(stats.p95(), json.getLong("p95"));
        assertEquals(stats.p99(), json.getLong("p99"));
        assertEquals(stats.max(), json.getLong("max"));
        assertEquals(stats.mean(), json.getDouble("mean"), 1e-9);
    }
}
