package com.vos.session.eval;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.ToLongFunction;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Per-step cloud-loop latency for UI tasks (M3-LAT-01, §3.5.1, refs #96, #3).
 *
 * <p>Each step records observe, upload, model, execute, settle and total milliseconds, and whether
 * the step took the cached route replay or cloud vision. Summaries report nearest-rank p50, p95
 * and p99, plus max and mean, for the total and for every stage, separately for the two routes.
 * A route breaches its budget when its total p95 is above the target. Defaults are cloud vision
 * p95 at most 3500 ms and cached route replay p95 at most 600 ms. A route with no samples is not
 * a breach. {@link #toJson()} is the CI summary. The replay-versus-cloud p50 ratio is report-only
 * and does not change {@link #passed()}.
 */
public final class CloudLoopLatencyTracker {
    public static final String GATE_ID = "M3-LAT-01";
    public static final String SECTION = "3.5.1";

    /** Default cloud-vision full-step p95 budget, in milliseconds. */
    public static final long DEFAULT_CLOUD_P95_MS = 3500L;
    /** Default cached-route-replay full-step p95 budget, in milliseconds. */
    public static final long DEFAULT_REPLAY_P95_MS = 600L;

    public static final String TOTAL_P95 = "totalMs.p95";

    private final long cloudP95BudgetMs;
    private final long replayP95BudgetMs;
    private final List<StepLatency> steps = new ArrayList<>();
    private final Object lock = new Object();

    public CloudLoopLatencyTracker() {
        this(DEFAULT_CLOUD_P95_MS, DEFAULT_REPLAY_P95_MS);
    }

    public CloudLoopLatencyTracker(long cloudP95BudgetMs, long replayP95BudgetMs) {
        this.cloudP95BudgetMs = nonNegative("cloudP95BudgetMs", cloudP95BudgetMs);
        this.replayP95BudgetMs = nonNegative("replayP95BudgetMs", replayP95BudgetMs);
    }

    public long cloudP95BudgetMs() {
        return cloudP95BudgetMs;
    }

    public long replayP95BudgetMs() {
        return replayP95BudgetMs;
    }

    public void record(StepLatency step) {
        Objects.requireNonNull(step, "step");
        synchronized (lock) {
            steps.add(step);
        }
    }

    /**
     * Records one step. {@code cachedRouteReplay} selects cached route replay; otherwise the step
     * is cloud vision. {@code totalMs} is the full-step measurement and is not required to equal
     * the sum of the stages.
     */
    public void record(long observeMs, long uploadMs, long modelMs, long executeMs, long settleMs,
            long totalMs, boolean cachedRouteReplay) {
        record(new StepLatency(observeMs, uploadMs, modelMs, executeMs, settleMs, totalMs,
                cachedRouteReplay ? Route.CACHED_ROUTE_REPLAY : Route.CLOUD_VISION));
    }

    public int size() {
        synchronized (lock) {
            return steps.size();
        }
    }

    public List<StepLatency> steps() {
        synchronized (lock) {
            return List.copyOf(steps);
        }
    }

    public RouteLatency cloudVision() {
        return route(Route.CLOUD_VISION, cloudP95BudgetMs);
    }

    public RouteLatency cachedRouteReplay() {
        return route(Route.CACHED_ROUTE_REPLAY, replayP95BudgetMs);
    }

    /** True when neither route's recorded total p95 is over its budget. */
    public boolean passed() {
        return breaches().isEmpty();
    }

    public List<BudgetBreach> breaches() {
        List<BudgetBreach> out = new ArrayList<>();
        addBreach(out, cloudVision());
        addBreach(out, cachedRouteReplay());
        return List.copyOf(out);
    }

    /**
     * Cloud total p50 divided by replay total p50 when both routes have steps and the replay p50
     * is positive. Null when the ratio is undefined. Report-only.
     */
    public Double replaySpeedupVsCloudP50() {
        RouteLatency cloud = cloudVision();
        RouteLatency replay = cachedRouteReplay();
        if (cloud.steps() == 0 || replay.steps() == 0 || replay.total().p50() <= 0L) {
            return null;
        }
        return (double) cloud.total().p50() / (double) replay.total().p50();
    }

    /** Structured JSON summary for CI and release reports. */
    public JSONObject toJson() throws JSONException {
        JSONArray breachArray = new JSONArray();
        for (BudgetBreach breach : breaches()) {
            breachArray.put(breach.toJson());
        }
        Double speedup = replaySpeedupVsCloudP50();
        return new JSONObject()
                .put("schema", "vos.eval.latency.v1")
                .put("gate", GATE_ID)
                .put("section", SECTION)
                .put("refs", new JSONArray().put("#96").put("#3"))
                .put("passed", passed())
                .put("budgets", new JSONObject()
                        .put("cloudVisionP95Ms", cloudP95BudgetMs)
                        .put("cachedRouteReplayP95Ms", replayP95BudgetMs))
                .put("cloudVision", cloudVision().toJson())
                .put("cachedRouteReplay", cachedRouteReplay().toJson())
                .put("replaySpeedupVsCloudP50", speedup == null ? JSONObject.NULL : speedup)
                .put("breaches", breachArray);
    }

    private RouteLatency route(Route route, long budgetMs) {
        List<StepLatency> matched = new ArrayList<>();
        for (StepLatency step : steps()) {
            if (step.route() == route) {
                matched.add(step);
            }
        }
        LatencyStats total = stats(matched, StepLatency::totalMs);
        boolean within = matched.isEmpty() || total.p95() <= budgetMs;
        return new RouteLatency(route, matched.size(), total,
                stats(matched, StepLatency::observeMs),
                stats(matched, StepLatency::uploadMs),
                stats(matched, StepLatency::modelMs),
                stats(matched, StepLatency::executeMs),
                stats(matched, StepLatency::settleMs),
                budgetMs, within);
    }

    private static void addBreach(List<BudgetBreach> out, RouteLatency route) {
        if (route.steps() == 0 || route.withinBudget()) {
            return;
        }
        long actual = route.total().p95();
        out.add(new BudgetBreach(route.route().wire(), TOTAL_P95, actual, route.p95BudgetMs(),
                route.route().wire() + " " + TOTAL_P95 + " " + actual
                        + " exceeds budget " + route.p95BudgetMs()));
    }

    private static LatencyStats stats(List<StepLatency> steps, ToLongFunction<StepLatency> field) {
        if (steps.isEmpty()) {
            return LatencyStats.EMPTY;
        }
        long[] values = new long[steps.size()];
        double sum = 0.0;
        for (int i = 0; i < steps.size(); i++) {
            values[i] = field.applyAsLong(steps.get(i));
            sum += values[i];
        }
        Arrays.sort(values);
        int n = values.length;
        return new LatencyStats(
                values[nearestRankIndex(n, 1, 2)],
                values[nearestRankIndex(n, 19, 20)],
                values[nearestRankIndex(n, 99, 100)],
                values[n - 1],
                sum / n);
    }

    /**
     * Zero-based index of the nearest-rank percentile {@code numerator/denominator}
     * (p50 = 1/2, p95 = 19/20, p99 = 99/100). The rank is {@code ceil(p * n)} computed with
     * integer arithmetic, so a binary-inexact {@code 0.95 * n} cannot land on the wrong sample.
     * {@code n} must be positive and the fraction must be in {@code (0, 1]}.
     */
    public static int nearestRankIndex(int n, int numerator, int denominator) {
        if (n <= 0) {
            throw new IllegalArgumentException("n must be positive");
        }
        if (numerator <= 0 || denominator <= 0 || numerator > denominator) {
            throw new IllegalArgumentException("percentile fraction must be in (0, 1]");
        }
        long rank = ((long) numerator * n + denominator - 1L) / denominator;
        if (rank < 1L) {
            rank = 1L;
        }
        if (rank > n) {
            rank = n;
        }
        return (int) rank - 1;
    }

    private static long nonNegative(String name, long v) {
        if (v < 0L) {
            throw new IllegalArgumentException(name + " must be >= 0");
        }
        return v;
    }

    /** Which loop produced the step. */
    public enum Route {
        CLOUD_VISION("cloud_vision"),
        CACHED_ROUTE_REPLAY("cached_route_replay");

        private final String wire;

        Route(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** One step's stage breakdown and route. */
    public record StepLatency(
            long observeMs,
            long uploadMs,
            long modelMs,
            long executeMs,
            long settleMs,
            long totalMs,
            Route route) {
        public StepLatency {
            observeMs = nonNegative("observeMs", observeMs);
            uploadMs = nonNegative("uploadMs", uploadMs);
            modelMs = nonNegative("modelMs", modelMs);
            executeMs = nonNegative("executeMs", executeMs);
            settleMs = nonNegative("settleMs", settleMs);
            totalMs = nonNegative("totalMs", totalMs);
            Objects.requireNonNull(route, "route");
        }
    }

    /** Nearest-rank p50/p95/p99, max and mean for one series of millisecond samples. */
    public record LatencyStats(long p50, long p95, long p99, long max, double mean) {
        static final LatencyStats EMPTY = new LatencyStats(0L, 0L, 0L, 0L, 0.0);

        public LatencyStats {
            p50 = nonNegative("p50", p50);
            p95 = nonNegative("p95", p95);
            p99 = nonNegative("p99", p99);
            max = nonNegative("max", max);
            if (Double.isNaN(mean) || Double.isInfinite(mean) || mean < 0.0) {
                throw new IllegalArgumentException("mean must be >= 0");
            }
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("p50", p50)
                    .put("p95", p95)
                    .put("p99", p99)
                    .put("max", max)
                    .put("mean", mean);
        }
    }

    /** Stage breakdown and p95 budget for one route. */
    public record RouteLatency(
            Route route,
            int steps,
            LatencyStats total,
            LatencyStats observe,
            LatencyStats upload,
            LatencyStats model,
            LatencyStats execute,
            LatencyStats settle,
            long p95BudgetMs,
            boolean withinBudget) {
        public RouteLatency {
            Objects.requireNonNull(route, "route");
            Objects.requireNonNull(total, "total");
            Objects.requireNonNull(observe, "observe");
            Objects.requireNonNull(upload, "upload");
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(execute, "execute");
            Objects.requireNonNull(settle, "settle");
            if (steps < 0) {
                throw new IllegalArgumentException("steps must be >= 0");
            }
            p95BudgetMs = nonNegative("p95BudgetMs", p95BudgetMs);
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("route", route.wire())
                    .put("steps", steps)
                    .put("withinBudget", withinBudget)
                    .put("p95BudgetMs", p95BudgetMs)
                    .put("total", total.toJson())
                    .put("observe", observe.toJson())
                    .put("upload", upload.toJson())
                    .put("model", model.toJson())
                    .put("execute", execute.toJson())
                    .put("settle", settle.toJson());
        }
    }

    /** A route whose total p95 is over its budget. */
    public record BudgetBreach(String route, String metric, long actual, long threshold, String detail) {
        public BudgetBreach {
            Objects.requireNonNull(route, "route");
            Objects.requireNonNull(metric, "metric");
            Objects.requireNonNull(detail, "detail");
            if (route.isBlank() || metric.isBlank()) {
                throw new IllegalArgumentException("route and metric must not be blank");
            }
            if (actual < 0L || threshold < 0L) {
                throw new IllegalArgumentException("actual and threshold must be >= 0");
            }
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("route", route)
                    .put("metric", metric)
                    .put("actual", actual)
                    .put("threshold", threshold)
                    .put("detail", detail);
        }
    }
}
