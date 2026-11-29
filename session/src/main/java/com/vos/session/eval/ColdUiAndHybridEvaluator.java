package com.vos.session.eval;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Cold Top-N UI task evaluator ({@code M3-UI-01}, refs #158) and 1.0 cloud-loop hybrid pipeline
 * evaluator ({@code M3-UI-05a}, refs #103, decision 30, §3.5.1, §9 Q30).
 *
 * <p>Invariants from {@code docs/TARGET-PLAN.md}:
 * <ul>
 *   <li><b>M3-UI-01 (cold Top-N UI tasks):</b>
 *       <ul>
 *         <li>Oracle success rate {@code >= 70%} over eligible cold tasks on current unpinned builds.</li>
 *         <li>Every result logs target {@code packageName}, {@code versionCode > 0}, and printable-ASCII
 *             {@code versionName} (never audited).</li>
 *         <li>Intent-only claims without UI/state oracle proof cannot pass.</li>
 *         <li>SIM-phone / real-comms seeds ({@code simPhoneOnly = true}) are explicitly delayed
 *             ({@code delayed: until_8a}) and excluded from Phone B / non-SIM pass-rate denominators.</li>
 *       </ul>
 *   </li>
 *   <li><b>M3-UI-05a (1.0 cloud-loop hybrid pipeline):</b>
 *       <ul>
 *         <li><b>Report-only on no-upload share</b> ({@code shareGated = false}; the {@code >= 60%}
 *             share gate is {@code M3-UI-05b} in the post-1.0 lane).</li>
 *         <li>Splits successful cold steps across {@link StepResolution#CONTROL_DETECT_DIRECT_TAP},
 *             {@link StepResolution#OCR_COMMIT}, {@link StepResolution#ROUTE_REPLAY}, and
 *             {@link StepResolution#CLOUD_UI_STEP}.</li>
 *         <li><b>Enforces §3.5.1 local latency budgets on panther (M3 gates held by M3-UI-05a):</b>
 *             screenshot + a11y snapshot {@code <= 80 ms}, {@code control_detect}
 *             {@code <= 120 ms p50} / {@code <= 250 ms p95}, redact + Binder handoff {@code <= 40 ms},
 *             and gesture dispatch → settle poll {@code <= 300 ms}.</li>
 *       </ul>
 *   </li>
 * </ul>
 *
 * <p>Emits token-only audit events (zero raw UI/user text or PII).
 */
public final class ColdUiAndHybridEvaluator {
    public static final String TEST_UI_COLD = "M3-UI-01";
    public static final String TEST_HYBRID_REPORT = "M3-UI-05a";
    public static final String EVENT_TASK = "eval.cold_ui_task";
    public static final String EVENT_STEP = "eval.hybrid_step";
    public static final String SCHEMA = "vos.eval.cold_ui_hybrid.v1";

    /** M3-UI-01 minimum cold oracle success rate. */
    public static final double MIN_COLD_ORACLE_SUCCESS_RATE = 0.70;

    /** §3.5.1 local latency budgets held by M3-UI-05a on panther. */
    public static final long BUDGET_CAPTURE_MS = 80L;
    public static final long BUDGET_CONTROL_DETECT_P50_MS = 120L;
    public static final long BUDGET_CONTROL_DETECT_P95_MS = 250L;
    public static final long BUDGET_REDACT_BINDER_MS = 40L;
    public static final long BUDGET_GESTURE_SETTLE_MS = 300L;

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:\\-]{0,95}");
    private static final Pattern VERSION_NAME = Pattern.compile("[\\x20-\\x7e]{1,64}");

    /** Resolution path for one cold UI step under M3-UI-05a. */
    public enum StepResolution {
        CONTROL_DETECT_DIRECT_TAP(true),
        OCR_COMMIT(true),
        ROUTE_REPLAY(true),
        CLOUD_UI_STEP(false);

        private final boolean noUpload;

        StepResolution(boolean noUpload) {
            this.noUpload = noUpload;
        }

        public boolean isNoUpload() {
            return noUpload;
        }

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** One cold M3-UI-01 task execution record on an unpinned current app build. */
    public record ColdTaskResult(
            String taskId,
            String packageName,
            long versionCode,
            String versionName,
            boolean simPhoneOnly,
            boolean executedOnSimPhone,
            boolean versionPinRequired,
            boolean intentOracleOnly,
            boolean oraclePassed) {
        public ColdTaskResult {
            requireToken("taskId", taskId);
            requireToken("packageName", packageName);
            if (versionCode <= 0L) {
                throw new IllegalArgumentException("versionCode must be > 0");
            }
            Objects.requireNonNull(versionName, "versionName");
            if (versionName.isBlank() || !VERSION_NAME.matcher(versionName).matches()) {
                throw new IllegalArgumentException(
                        "versionName must be non-blank printable ASCII (<= 64 chars)");
            }
        }

        /** True iff this seed is delayed until Pixel 8a (SIM phone) and skipped on Phone B. */
        public boolean isDelayedUntil8a() {
            return simPhoneOnly && !executedOnSimPhone;
        }

        /** True iff this task counts as a valid M3-UI-01 oracle pass. */
        public boolean effectiveOraclePass() {
            return !isDelayedUntil8a()
                    && !versionPinRequired
                    && !intentOracleOnly
                    && oraclePassed;
        }
    }

    /** One cold UI step observation with §3.5.1 local stage latencies. */
    public record HybridStepRecord(
            String taskId,
            int stepIndex,
            StepResolution resolution,
            boolean stepSucceeded,
            long captureMs,
            long controlDetectMs,
            long redactBinderMs,
            long gestureSettleMs) {
        public HybridStepRecord {
            requireToken("taskId", taskId);
            if (stepIndex < 0) {
                throw new IllegalArgumentException("stepIndex must be >= 0");
            }
            Objects.requireNonNull(resolution, "resolution");
            if (captureMs < 0L || controlDetectMs < 0L || redactBinderMs < 0L || gestureSettleMs < 0L) {
                throw new IllegalArgumentException("stage latencies must be >= 0");
            }
        }
    }

    /** §3.5.1 local latency budget summary held by M3-UI-05a. */
    public record LocalBudgetReport(
            int stepSampleCount,
            double captureMaxMs,
            double controlDetectP50Ms,
            double controlDetectP95Ms,
            double redactBinderMaxMs,
            double gestureSettleMaxMs,
            boolean captureWithinBudget,
            boolean controlDetectWithinBudget,
            boolean redactBinderWithinBudget,
            boolean gestureSettleWithinBudget,
            boolean allLocalBudgetsHeld) {
        JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("stepSampleCount", stepSampleCount)
                    .put("captureMaxMs", captureMaxMs)
                    .put("controlDetectP50Ms", controlDetectP50Ms)
                    .put("controlDetectP95Ms", controlDetectP95Ms)
                    .put("redactBinderMaxMs", redactBinderMaxMs)
                    .put("gestureSettleMaxMs", gestureSettleMaxMs)
                    .put("captureWithinBudget", captureWithinBudget)
                    .put("controlDetectWithinBudget", controlDetectWithinBudget)
                    .put("redactBinderWithinBudget", redactBinderWithinBudget)
                    .put("gestureSettleWithinBudget", gestureSettleWithinBudget)
                    .put("allLocalBudgetsHeld", allLocalBudgetsHeld);
        }
    }

    /** Combined immutable report for M3-UI-01 and M3-UI-05a. */
    public record Report(
            int totalTaskRecords,
            int eligibleColdTasks,
            int delayedUntil8aTasks,
            int passedColdTasks,
            double coldOracleSuccessRate,
            boolean anyVersionPinRequired,
            boolean meetsM3Ui01Gate,
            int successfulSteps,
            int noUploadSteps,
            double noUploadShare,
            boolean noUploadShareGated,
            Map<StepResolution, Integer> successfulStepsByResolution,
            LocalBudgetReport localBudgets,
            boolean meetsM3Ui05aLocalBudgets) {
        public Report {
            successfulStepsByResolution = Collections.unmodifiableMap(
                    new EnumMap<>(successfulStepsByResolution));
            Objects.requireNonNull(localBudgets, "localBudgets");
        }

        public JSONObject toJson() {
            try {
                JSONObject byRes = new JSONObject();
                for (StepResolution r : StepResolution.values()) {
                    byRes.put(r.token(), successfulStepsByResolution.getOrDefault(r, 0));
                }
                return new JSONObject()
                        .put("schema", SCHEMA)
                        .put("tests", new JSONArray().put(TEST_UI_COLD).put(TEST_HYBRID_REPORT))
                        .put("totalTaskRecords", totalTaskRecords)
                        .put("eligibleColdTasks", eligibleColdTasks)
                        .put("delayedUntil8aTasks", delayedUntil8aTasks)
                        .put("passedColdTasks", passedColdTasks)
                        .put("coldOracleSuccessRate", coldOracleSuccessRate)
                        .put("anyVersionPinRequired", anyVersionPinRequired)
                        .put("meetsM3Ui01Gate", meetsM3Ui01Gate)
                        .put("successfulSteps", successfulSteps)
                        .put("noUploadSteps", noUploadSteps)
                        .put("noUploadShare", noUploadShare)
                        .put("noUploadShareGated", noUploadShareGated)
                        .put("successfulStepsByResolution", byRes)
                        .put("localBudgets", localBudgets.toJson())
                        .put("meetsM3Ui05aLocalBudgets", meetsM3Ui05aLocalBudgets);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private final Consumer<Map<String, Object>> audit;
    private final List<ColdTaskResult> tasks = new ArrayList<>();
    private final List<HybridStepRecord> steps = new ArrayList<>();

    public ColdUiAndHybridEvaluator(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** Records one M3-UI-01 cold task result and emits a token-only audit event outside the lock. */
    public void recordTask(ColdTaskResult result) {
        Objects.requireNonNull(result, "result");
        synchronized (this) {
            tasks.add(result);
        }
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", EVENT_TASK);
        ev.put("taskId", result.taskId());
        ev.put("packageName", result.packageName());
        ev.put("versionCode", result.versionCode());
        ev.put("delayedUntil8a", result.isDelayedUntil8a());
        ev.put("intentOracleOnly", result.intentOracleOnly());
        ev.put("effectivePass", result.effectiveOraclePass());
        audit.accept(Collections.unmodifiableMap(ev));
    }

    /** Records one M3-UI-05a cold UI step and emits a token-only audit event outside the lock. */
    public void recordStep(HybridStepRecord step) {
        Objects.requireNonNull(step, "step");
        synchronized (this) {
            steps.add(step);
        }
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", EVENT_STEP);
        ev.put("taskId", step.taskId());
        ev.put("stepIndex", step.stepIndex());
        ev.put("resolution", step.resolution().token());
        ev.put("noUpload", step.resolution().isNoUpload());
        ev.put("stepSucceeded", step.stepSucceeded());
        audit.accept(Collections.unmodifiableMap(ev));
    }

    /** Builds an immutable combined M3-UI-01 + M3-UI-05a report snapshot. */
    public synchronized Report report() {
        int eligible = 0;
        int delayed = 0;
        int passed = 0;
        boolean anyPinned = false;

        for (ColdTaskResult t : tasks) {
            if (t.isDelayedUntil8a()) {
                delayed++;
                continue;
            }
            eligible++;
            if (t.versionPinRequired()) {
                anyPinned = true;
            }
            if (t.effectiveOraclePass()) {
                passed++;
            }
        }
        double coldRate = eligible == 0 ? 0.0 : (double) passed / eligible;
        boolean meetsM3Ui01 = eligible > 0
                && !anyPinned
                && coldRate >= MIN_COLD_ORACLE_SUCCESS_RATE;

        int successSteps = 0;
        int noUploadSteps = 0;
        Map<StepResolution, Integer> byRes = new EnumMap<>(StepResolution.class);
        for (StepResolution r : StepResolution.values()) {
            byRes.put(r, 0);
        }

        long maxCapture = 0L;
        long maxRedact = 0L;
        long maxSettle = 0L;
        List<Long> detectLatencies = new ArrayList<>(steps.size());

        for (HybridStepRecord s : steps) {
            if (s.stepSucceeded()) {
                successSteps++;
                byRes.merge(s.resolution(), 1, Integer::sum);
                if (s.resolution().isNoUpload()) {
                    noUploadSteps++;
                }
            }
            if (s.captureMs() > maxCapture) {
                maxCapture = s.captureMs();
            }
            if (s.redactBinderMs() > maxRedact) {
                maxRedact = s.redactBinderMs();
            }
            if (s.gestureSettleMs() > maxSettle) {
                maxSettle = s.gestureSettleMs();
            }
            if (s.controlDetectMs() > 0L) {
                detectLatencies.add(s.controlDetectMs());
            }
        }

        double noUploadShare = successSteps == 0 ? 0.0 : (double) noUploadSteps / successSteps;
        double detectP50 = percentile(detectLatencies, 0.50);
        double detectP95 = percentile(detectLatencies, 0.95);

        boolean hasSteps = !steps.isEmpty();
        boolean capOk = hasSteps && maxCapture <= BUDGET_CAPTURE_MS;
        boolean detectOk = hasSteps
                && (detectLatencies.isEmpty()
                        || (detectP50 <= BUDGET_CONTROL_DETECT_P50_MS
                                && detectP95 <= BUDGET_CONTROL_DETECT_P95_MS));
        boolean redactOk = hasSteps && maxRedact <= BUDGET_REDACT_BINDER_MS;
        boolean settleOk = hasSteps && maxSettle <= BUDGET_GESTURE_SETTLE_MS;
        boolean allLocalOk = capOk && detectOk && redactOk && settleOk;

        LocalBudgetReport budgets = new LocalBudgetReport(
                steps.size(),
                maxCapture,
                detectP50,
                detectP95,
                maxRedact,
                maxSettle,
                capOk,
                detectOk,
                redactOk,
                settleOk,
                allLocalOk);

        return new Report(
                tasks.size(),
                eligible,
                delayed,
                passed,
                coldRate,
                anyPinned,
                meetsM3Ui01,
                successSteps,
                noUploadSteps,
                noUploadShare,
                false, // M3-UI-05a: share is report-only; >=60% gate is post-1.0 M3-UI-05b
                byRes,
                budgets,
                allLocalOk);
    }

    static double percentile(List<Long> values, double p) {
        if (values.isEmpty()) {
            return 0.0;
        }
        if (!Double.isFinite(p) || p <= 0.0 || p > 1.0) {
            throw new IllegalArgumentException("percentile p must be in (0, 1]");
        }
        long[] sorted = new long[values.size()];
        for (int i = 0; i < values.size(); i++) {
            sorted[i] = values.get(i);
        }
        Arrays.sort(sorted);
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        idx = Math.max(0, Math.min(sorted.length - 1, idx));
        return sorted[idx];
    }

    private static void requireToken(String field, String value) {
        Objects.requireNonNull(value, field);
        if (!TOKEN.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be a structured token");
        }
    }
}
