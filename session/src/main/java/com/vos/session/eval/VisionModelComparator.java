package com.vos.session.eval;

import com.vos.session.ModelPolicy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Cheap vs best {@code vision_step} comparison over the Top-N UI tasks (M3-MODEL-01, refs #170).
 *
 * <p>The thin policy has two bindings for {@code vision_step}: <i>cheap</i>, the lowest
 * {@code cost_tier} candidate, and <i>best</i>, the highest ({@link #resolveBindings}). The harness
 * runs each task under both and records every trial as a {@link TaskRun}; every escalation a trial
 * makes (cheap → larger model on a stuck signal, decision 25) is recorded with
 * {@link #recordEscalation}, which audits it as a {@value #ESCALATION_EVENT} event.
 *
 * <p>Invariants:
 * <ul>
 *   <li><b>Tokens only in the audit:</b> the event holds exactly {@code event}, {@code taskId},
 *       {@code fromTier}, {@code toTier}, {@code fromModel}, {@code toModel}, {@code reason} and
 *       {@code stepIndex}. Task and model ids must be structured tokens ({@link #isToken}); whitespace,
 *       {@code @}, slashes and anything else that could carry user or screen text are rejected, and the
 *       reason is a closed {@link Reason} enum, so free text can never reach the audit.</li>
 *   <li><b>Overflow-safe cost:</b> cost, latency and step totals saturate at {@link Long#MAX_VALUE}
 *       instead of wrapping, and the report says so ({@link ComparisonReport#costSaturated()}).</li>
 *   <li><b>Paired comparison:</b> headline rates and costs cover only tasks run under both tiers;
 *       tasks run under one tier are listed in {@link ComparisonReport#unpairedTaskIds()}.</li>
 * </ul>
 */
public final class VisionModelComparator {
    public static final String TEST_ID = "M3-MODEL-01";
    public static final String VISION_STEP = "vision_step";
    public static final String ESCALATION_EVENT = "vision.model_escalation";
    public static final String SCHEMA = "vos.eval.model_compare.v1";

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:\\-]{0,95}");

    /** The two thin-policy bindings, in escalation order. */
    public enum Tier {
        CHEAP, BEST;

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Why a trial escalated. Closed set: the audit never carries a free-text reason. */
    public enum Reason {
        STUCK, NO_PROGRESS, LOW_CONFIDENCE, DENSE_UI, ORACLE_MISMATCH, REPEATED_ACTION;

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** One trial of one task under one tier. {@code modelId} is the model the trial started on. */
    public record TaskRun(String taskId, Tier tier, String modelId, boolean success, int steps,
            long latencyMs, long costMicros, int escalations) {
        public TaskRun {
            requireToken("taskId", taskId);
            Objects.requireNonNull(tier, "tier");
            requireToken("modelId", modelId);
            if (steps < 0) {
                throw new IllegalArgumentException("steps must be >= 0");
            }
            if (latencyMs < 0) {
                throw new IllegalArgumentException("latencyMs must be >= 0");
            }
            if (costMicros < 0) {
                throw new IllegalArgumentException("costMicros must be >= 0");
            }
            if (escalations < 0) {
                throw new IllegalArgumentException("escalations must be >= 0");
            }
        }
    }

    /** The cheap and best entries for a task class; either is null when the class is unbound. */
    public record VisionBindings(String taskClass, ModelPolicy.Entry cheap, ModelPolicy.Entry best) {
        public VisionBindings {
            Objects.requireNonNull(taskClass, "taskClass");
            if ((cheap == null) != (best == null)) {
                throw new IllegalArgumentException("cheap and best are bound together");
            }
        }

        public boolean bound() {
            return cheap != null;
        }

        /** True when one entry serves both tiers (a single-candidate class). */
        public boolean singleBinding() {
            return bound() && cheap.id.equals(best.id);
        }

        public ModelPolicy.Entry entry(Tier tier) {
            return Objects.requireNonNull(tier, "tier") == Tier.CHEAP ? cheap : best;
        }

        public String modelId(Tier tier) {
            ModelPolicy.Entry e = entry(tier);
            return e == null ? null : e.id;
        }
    }

    /** Per-task cheap vs best figures; deltas are {@code best - cheap}. */
    public record TaskDelta(String taskId, int cheapRuns, int bestRuns, int cheapSuccesses,
            int bestSuccesses, long cheapCostMicros, long bestCostMicros, long cheapLatencyMs,
            long bestLatencyMs, long cheapSteps, long bestSteps, int cheapEscalations,
            int bestEscalations) {
        public double cheapSuccessRate() {
            return rate(cheapSuccesses, cheapRuns);
        }

        public double bestSuccessRate() {
            return rate(bestSuccesses, bestRuns);
        }

        public double successRateDelta() {
            return bestSuccessRate() - cheapSuccessRate();
        }

        /** Both totals are non-negative, so the difference cannot overflow. */
        public long costDeltaMicros() {
            return bestCostMicros - cheapCostMicros;
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("taskId", taskId)
                    .put("cheapRuns", cheapRuns)
                    .put("bestRuns", bestRuns)
                    .put("cheapSuccessRate", cheapSuccessRate())
                    .put("bestSuccessRate", bestSuccessRate())
                    .put("successRateDelta", successRateDelta())
                    .put("cheapCostMicros", cheapCostMicros)
                    .put("bestCostMicros", bestCostMicros)
                    .put("costDeltaMicros", costDeltaMicros())
                    .put("cheapLatencyMs", cheapLatencyMs)
                    .put("bestLatencyMs", bestLatencyMs)
                    .put("cheapSteps", cheapSteps)
                    .put("bestSteps", bestSteps)
                    .put("cheapEscalations", cheapEscalations)
                    .put("bestEscalations", bestEscalations);
        }
    }

    /** Immutable result of {@link #report()}. Rates are 0.0 when there is no paired task. */
    public record ComparisonReport(String cheapModelId, String bestModelId, int pairedTaskCount,
            double cheapSuccessRate, double bestSuccessRate, long cheapTotalCostMicros,
            long bestTotalCostMicros, int totalEscalations, int auditedEscalations,
            boolean costSaturated, List<TaskDelta> taskDeltas, List<String> unpairedTaskIds) {
        public ComparisonReport {
            taskDeltas = List.copyOf(taskDeltas);
            unpairedTaskIds = List.copyOf(unpairedTaskIds);
        }

        public boolean hasComparison() {
            return pairedTaskCount > 0;
        }

        /** Every escalation a trial reported was also audited through {@link #recordEscalation}. */
        public boolean allEscalationsAudited() {
            return auditedEscalations >= totalEscalations;
        }

        public JSONObject toJson() {
            try {
                JSONArray deltas = new JSONArray();
                for (TaskDelta d : taskDeltas) {
                    deltas.put(d.toJson());
                }
                return new JSONObject()
                        .put("schema", SCHEMA)
                        .put("test", TEST_ID)
                        .put("refs", new JSONArray().put("#170"))
                        .put("cheapModelId", cheapModelId == null ? JSONObject.NULL : cheapModelId)
                        .put("bestModelId", bestModelId == null ? JSONObject.NULL : bestModelId)
                        .put("pairedTaskCount", pairedTaskCount)
                        .put("cheapSuccessRate", cheapSuccessRate)
                        .put("bestSuccessRate", bestSuccessRate)
                        .put("cheapTotalCostMicros", cheapTotalCostMicros)
                        .put("bestTotalCostMicros", bestTotalCostMicros)
                        .put("totalEscalations", totalEscalations)
                        .put("auditedEscalations", auditedEscalations)
                        .put("allEscalationsAudited", allEscalationsAudited())
                        .put("costSaturated", costSaturated)
                        .put("taskDeltas", deltas)
                        .put("unpairedTaskIds", new JSONArray(unpairedTaskIds));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class Acc {
        int runs;
        int successes;
        long cost;
        long latency;
        long steps;
        int escalations;
        boolean saturated;

        void add(TaskRun r) {
            runs = saturatingAdd(runs, 1);
            if (r.success()) {
                successes = saturatingAdd(successes, 1);
            }
            saturated |= overflows(cost, r.costMicros());
            cost = saturatingAdd(cost, r.costMicros());
            latency = saturatingAdd(latency, r.latencyMs());
            steps = saturatingAdd(steps, r.steps());
            escalations = saturatingAdd(escalations, r.escalations());
        }
    }

    private final VisionBindings bindings;
    private final Consumer<Map<String, Object>> audit;
    private final Map<String, Acc[]> byTask = new LinkedHashMap<>();
    private int auditedEscalations;

    /** No binding check: any token model id is accepted. */
    public VisionModelComparator(Consumer<Map<String, Object>> audit) {
        this(null, audit);
    }

    /**
     * With bound {@code bindings}, a run's model must be its tier's binding, and an escalation must
     * go between the two bound models.
     */
    public VisionModelComparator(VisionBindings bindings, Consumer<Map<String, Object>> audit) {
        this.bindings = bindings != null && bindings.bound() ? bindings : null;
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public synchronized void record(TaskRun run) {
        Objects.requireNonNull(run, "run");
        checkBinding(run.tier(), run.modelId());
        byTask.computeIfAbsent(run.taskId(), k -> new Acc[] {new Acc(), new Acc()})[run.tier().ordinal()]
                .add(run);
    }

    public void record(String taskId, Tier tier, String modelId, boolean success, int steps,
            long latencyMs, long costMicros, int escalations) {
        record(new TaskRun(taskId, tier, modelId, success, steps, latencyMs, costMicros, escalations));
    }

    /**
     * Audits one escalation as {@value #ESCALATION_EVENT}. Escalation only goes up a tier
     * ({@code fromTier} before {@code toTier}); {@code stepIndex} is the 0-based step that escalated.
     * Returns the event that was audited.
     */
    public Map<String, Object> recordEscalation(String taskId, Tier fromTier, Tier toTier,
            String fromModel, String toModel, Reason reason, int stepIndex) {
        requireToken("taskId", taskId);
        Objects.requireNonNull(fromTier, "fromTier");
        Objects.requireNonNull(toTier, "toTier");
        requireToken("fromModel", fromModel);
        requireToken("toModel", toModel);
        Objects.requireNonNull(reason, "reason");
        if (fromTier.ordinal() >= toTier.ordinal()) {
            throw new IllegalArgumentException("escalation goes from cheap to best, not "
                    + fromTier.token() + " to " + toTier.token());
        }
        if (stepIndex < 0) {
            throw new IllegalArgumentException("stepIndex must be >= 0");
        }
        checkBinding(fromTier, fromModel);
        checkBinding(toTier, toModel);
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event", ESCALATION_EVENT);
        event.put("taskId", taskId);
        event.put("fromTier", fromTier.token());
        event.put("toTier", toTier.token());
        event.put("fromModel", fromModel);
        event.put("toModel", toModel);
        event.put("reason", reason.token());
        event.put("stepIndex", stepIndex);
        Map<String, Object> frozen = Collections.unmodifiableMap(event);
        synchronized (this) {
            auditedEscalations = saturatingAdd(auditedEscalations, 1);
        }
        audit.accept(frozen);
        return frozen;
    }

    public synchronized ComparisonReport report() {
        List<TaskDelta> deltas = new ArrayList<>();
        List<String> unpaired = new ArrayList<>();
        long cheapRuns = 0;
        long bestRuns = 0;
        long cheapOk = 0;
        long bestOk = 0;
        long cheapCost = 0;
        long bestCost = 0;
        int escalations = 0;
        boolean saturated = false;
        for (Map.Entry<String, Acc[]> e : byTask.entrySet()) {
            Acc cheap = e.getValue()[Tier.CHEAP.ordinal()];
            Acc best = e.getValue()[Tier.BEST.ordinal()];
            escalations = saturatingAdd(escalations, saturatingAdd(cheap.escalations, best.escalations));
            if (cheap.runs == 0 || best.runs == 0) {
                unpaired.add(e.getKey());
                continue;
            }
            deltas.add(new TaskDelta(e.getKey(), cheap.runs, best.runs, cheap.successes, best.successes,
                    cheap.cost, best.cost, cheap.latency, best.latency, cheap.steps, best.steps,
                    cheap.escalations, best.escalations));
            cheapRuns += cheap.runs;
            bestRuns += best.runs;
            cheapOk += cheap.successes;
            bestOk += best.successes;
            saturated |= cheap.saturated || best.saturated
                    || overflows(cheapCost, cheap.cost) || overflows(bestCost, best.cost);
            cheapCost = saturatingAdd(cheapCost, cheap.cost);
            bestCost = saturatingAdd(bestCost, best.cost);
        }
        return new ComparisonReport(
                bindings == null ? null : bindings.cheap().id,
                bindings == null ? null : bindings.best().id,
                deltas.size(), rate(cheapOk, cheapRuns), rate(bestOk, bestRuns), cheapCost, bestCost,
                escalations, auditedEscalations, saturated, deltas, unpaired);
    }

    /**
     * Resolves the thin policy's cheap and best {@code vision_step} bindings with every candidate
     * available, as a release build sees them.
     */
    public static VisionBindings resolveBindings(ModelPolicy policy) {
        return resolveBindings(policy, VISION_STEP, false, e -> true);
    }

    /**
     * Cheap = lowest {@code cost_tier} among {@code taskClass}'s usable candidates, best = highest;
     * a tie goes to the earlier policy entry. A candidate is usable when the class may use it
     * ({@link ModelPolicy#allowed}), it is not debug-only in a release build, {@code available}
     * accepts it, and it declares a numeric {@code cost_tier}. Unbound when none is usable.
     */
    public static VisionBindings resolveBindings(ModelPolicy policy, String taskClass, boolean debugBuild,
            Predicate<ModelPolicy.Entry> available) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(taskClass, "taskClass");
        Objects.requireNonNull(available, "available");
        ModelPolicy.Entry cheap = null;
        ModelPolicy.Entry best = null;
        int cheapTier = Integer.MAX_VALUE;
        int bestTier = Integer.MIN_VALUE;
        for (String id : policy.candidates(taskClass)) {
            ModelPolicy.Entry e = policy.entry(id);
            if (e == null || !ModelPolicy.allowed(taskClass, e) || (e.debugOnly && !debugBuild)
                    || !available.test(e)) {
                continue;
            }
            Object raw = e.fields.opt("cost_tier");
            if (!(raw instanceof Number)) {
                continue;
            }
            int tier = ((Number) raw).intValue();
            if (cheap == null || tier < cheapTier) {
                cheap = e;
                cheapTier = tier;
            }
            if (best == null || tier > bestTier) {
                best = e;
                bestTier = tier;
            }
        }
        return new VisionBindings(taskClass, cheap, best);
    }

    /** True when {@code s} is a structured id token that cannot carry free text. */
    public static boolean isToken(String s) {
        return s != null && TOKEN.matcher(s).matches();
    }

    private void checkBinding(Tier tier, String modelId) {
        if (bindings != null && !bindings.modelId(tier).equals(modelId)) {
            throw new IllegalArgumentException(tier.token() + " runs on " + bindings.modelId(tier)
                    + ", not " + modelId);
        }
    }

    private static void requireToken(String name, String value) {
        Objects.requireNonNull(value, name);
        if (!isToken(value)) {
            // The value itself is not echoed: it may be the free text the token rule keeps out.
            throw new IllegalArgumentException(name + " must be a structured token");
        }
    }

    /** For non-negative operands: whether {@code a + b} exceeds {@link Long#MAX_VALUE}. */
    static boolean overflows(long a, long b) {
        return b > Long.MAX_VALUE - a;
    }

    static long saturatingAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0) {
            return r < 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return r;
    }

    static int saturatingAdd(int a, int b) {
        long r = (long) a + b;
        return r > Integer.MAX_VALUE ? Integer.MAX_VALUE : r < Integer.MIN_VALUE ? Integer.MIN_VALUE : (int) r;
    }

    private static double rate(long ok, long runs) {
        return runs == 0 ? 0.0 : (double) ok / runs;
    }
}
