package com.vos.session;

import com.vos.session.eval.CloudLoopLatencyTracker;
import com.vos.session.planning.HonestBarrierDetector;
import com.vos.session.privacy.StepBudgetTracker;
import com.vos.session.privacy.VendorRetentionCatalog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Session-side modern Android computer-use runner (docs/design/modern-computer-use-and-vault.md).
 *
 * <p>Orchestrates {@code observeScreen -> barrier check -> budget check -> ui_step model ->
 * executeUiAction} over IPC v7 while enforcing:
 * <ul>
 *   <li><b>Honest stops (M3-HONEST-01 #165):</b> {@link HonestBarrierDetector} stops immediately
 *       with {@code NEEDS_USER} (CAPTCHA, biometric, un-vaulted password gate) or
 *       {@code NEEDS_GOOGLE} (missing Play Services) before any cloud model call or click.</li>
 *   <li><b>Step &amp; byte budget (M3-PRIV-03 #98, M3-IMG-02 #92):</b> {@link StepBudgetTracker}
 *       halts honestly with {@code NEEDS_BUDGET} rather than exceeding cloud upload limits.</li>
 *   <li><b>ZDR &amp; vendor audit (M3-PRIV-02 #97):</b> {@link XaiUiStepModel} sends
 *       {@code x-zero-data-retention: true} and audits every upload via
 *       {@link VendorRetentionCatalog}.</li>
 *   <li><b>Latency telemetry (M3-LAT-01 #96):</b> records per-step observe/model/execute/total
 *       latency into {@link CloudLoopLatencyTracker}.</li>
 *   <li><b>Cloud minimization (decision 33, M3-PRIV-03 #98, decision 46 #276):</b>
 *       {@link UiObservationSanitizer} strips out-of-scope / bubble / overlay / secure window text
 *       via {@link com.vos.session.privacy.CloudMinimizer} and redacts OTP / password / card
 *       strings via {@link HighRiskRedactor} before the prompt is built and its bytes are
 *       budgeted; audits {@code ui.minimize} with counts only.</li>
 *   <li><b>Bounded stuck escalation (M3-ESC-01 #77):</b> a stuck state (unchanged screen
 *       signature, the same action repeated with no progress, or an A&rarr;B&rarr;A screen
 *       oscillation) escalates at most {@link #MAX_ESCALATIONS} times — to an optional stronger
 *       escalation {@link StepModel} with an explicit stuck hint — then halts with
 *       {@code NEEDS_USER}. Audits {@code ui.escalation} / {@code ui.escalation_exhausted}.</li>
 *   <li>Every model call reports {@link ModelCalls#started}/{@link ModelCalls#ended} for the
 *       actuator's indicator; never retries around an actuator {@code VETOED} decision; aborts
 *       immediately when {@link TurnGate} closes.</li>
 * </ul>
 */
final class UiStepRunner {
    static final int DEFAULT_MAX_STEPS = 15;
    static final int MAX_ESCALATIONS = 2;

    /** The actuator surface needed by the UI runner ({@link ActuatorLink}). */
    interface Actuator extends ModelCalls {
        String observeScreen(String turnId, String scopeJson);

        String executeUiAction(String turnId, String actionJson, String scopeJson);
    }

    /** Produces one JSON step reply from the current system and observation prompt. */
    interface StepModel {
        String nextStep(String turnId, String callId, String systemPrompt, String userPrompt,
                ModelCalls calls, TurnGate gate) throws IOException;
    }

    enum Status {
        VERIFIED, SATISFIED, NEEDS_USER, NEEDS_GOOGLE, NEEDS_BUDGET, VETOED, FAILED
    }

    static final class Result {
        final Status status;
        final String message;
        final String vetoReason;
        final int steps;
        final int escalations;

        Result(Status status, String message, String vetoReason, int steps, int escalations) {
            this.status = status;
            this.message = message;
            this.vetoReason = vetoReason;
            this.steps = steps;
            this.escalations = escalations;
        }
    }

    private final Actuator actuator;
    private final StepModel model;
    /** Optional stronger model for escalated steps; {@code null} reuses {@link #model} with a stuck hint. */
    private final StepModel escalationModel;
    private final UiObservationSanitizer sanitizer = new UiObservationSanitizer();
    private final int maxSteps;
    private final HonestBarrierDetector barrierDetector;
    private final StepBudgetTracker.Budget budget;
    private final CloudLoopLatencyTracker latencyTracker;
    private final Consumer<Map<String, Object>> audit;

    UiStepRunner(Actuator actuator, StepModel model) {
        this(actuator, model, DEFAULT_MAX_STEPS, StepBudgetTracker.Budget.DEFAULT,
                new CloudLoopLatencyTracker(), line -> { });
    }

    UiStepRunner(Actuator actuator, StepModel model, int maxSteps) {
        this(actuator, model, maxSteps, StepBudgetTracker.Budget.DEFAULT,
                new CloudLoopLatencyTracker(), line -> { });
    }

    UiStepRunner(
            Actuator actuator,
            StepModel model,
            int maxSteps,
            StepBudgetTracker.Budget budget,
            CloudLoopLatencyTracker latencyTracker,
            Consumer<Map<String, Object>> audit) {
        this(actuator, model, null, maxSteps, budget, latencyTracker, audit);
    }

    UiStepRunner(Actuator actuator, StepModel model, StepModel escalationModel, int maxSteps) {
        this(actuator, model, escalationModel, maxSteps, StepBudgetTracker.Budget.DEFAULT,
                new CloudLoopLatencyTracker(), line -> { });
    }

    UiStepRunner(
            Actuator actuator,
            StepModel model,
            StepModel escalationModel,
            int maxSteps,
            StepBudgetTracker.Budget budget,
            CloudLoopLatencyTracker latencyTracker,
            Consumer<Map<String, Object>> audit) {
        this.actuator = actuator;
        this.model = model;
        this.escalationModel = escalationModel;
        this.maxSteps = Math.max(1, maxSteps);
        this.audit = audit == null ? line -> { } : audit;
        this.barrierDetector = new HonestBarrierDetector(this.audit);
        this.budget = budget == null ? StepBudgetTracker.Budget.DEFAULT : budget;
        this.latencyTracker = latencyTracker == null ? new CloudLoopLatencyTracker() : latencyTracker;
    }

    CloudLoopLatencyTracker latencyTracker() {
        return latencyTracker;
    }

    /** Runs a bounded UI task for an open owner turn. */
    Result run(String turnId, String goal, String scopeJson, TurnGate gate) {
        String lastSig = null;
        int sameSigStreak = 0;
        int escalations = 0;
        String lastOutcome = null;
        Set<String> scopePackages = UiObservationSanitizer.allowedPackages(scopeJson);
        // M3-ESC-01 (#77): executed actions (pre-screen sig, action signature, exec status) and the
        // screen signature observed after each, for ineffective-repeat and oscillation detection.
        List<ActionRecord> actionHistory = new ArrayList<>();
        StepBudgetTracker budgetTracker = new StepBudgetTracker(
                turnId == null ? "ui-task" : turnId, budget, null, System::currentTimeMillis, audit);

        for (int step = 1; step <= maxSteps; step++) {
            long stepStartNs = System.nanoTime();
            if (!gate.isOpen()) {
                return new Result(Status.FAILED, "turn closed", null, step - 1, escalations);
            }
            long obsStartNs = System.nanoTime();
            String obsRaw = gate.ifOpen(() -> actuator.observeScreen(turnId, scopeJson), null);
            long observeMs = elapsedMs(obsStartNs);
            if (obsRaw == null) {
                return new Result(Status.FAILED, "turn closed", null, step - 1, escalations);
            }
            JSONObject obs;
            try {
                obs = new JSONObject(obsRaw);
            } catch (JSONException e) {
                return new Result(Status.FAILED, "bad observation json", null, step, escalations);
            }
            String obsStatus = obs.optString("status", "FAILED");
            if (!"OK".equals(obsStatus)) {
                String reason = obs.optString("reason", "observe_failed");
                String detail = obs.optString("detail", reason);
                Status st = "VETOED".equals(obsStatus) ? Status.VETOED : Status.FAILED;
                return new Result(st, detail, st == Status.VETOED ? reason : null, step, escalations);
            }

            // Decision 33 / M3-PRIV-03 (#98): strip out-of-scope windows and redact high-risk strings
            // BEFORE anything (barrier cues, prompt, byte accounting) consumes the observation.
            try {
                UiObservationSanitizer.Sanitized clean = sanitizer.sanitize(obs, scopePackages);
                obs = clean.obs();
                if (clean.changed()) {
                    Map<String, Object> ev = new LinkedHashMap<>();
                    ev.put("event", "ui.minimize");
                    ev.put("turn_id", turnId);
                    ev.put("step", step);
                    ev.put("kept_windows", clean.keptWindows());
                    ev.put("stripped_windows", clean.strippedWindows());
                    ev.put("stripped_texts", clean.strippedTexts());
                    ev.put("mask_boxes", clean.maskBoxes());
                    ev.put("redacted_count", clean.redactedCount());
                    audit.accept(ev);
                }
            } catch (JSONException e) {
                // Fail closed: never upload an observation that could not be minimized.
                return new Result(Status.FAILED, "observation minimization failed", null, step, escalations);
            }

            // M3-HONEST-01 (#165): detect biometric, CAPTCHA, un-vaulted password login, or
            // missing Play Services BEFORE calling the cloud model (0 clicks, never VERIFIED).
            HonestBarrierDetector.BarrierResult barrier = checkBarrier(turnId, obs);
            if (barrier.blocked()) {
                Status st = barrier.status() == HonestBarrierDetector.StopStatus.NEEDS_GOOGLE
                        ? Status.NEEDS_GOOGLE : Status.NEEDS_USER;
                return new Result(st, barrier.spokenHandoff(), barrier.detail(), step, escalations);
            }

            String sig = obs.optString("screen_sig", "");
            if (!actionHistory.isEmpty()) {
                actionHistory.get(actionHistory.size() - 1).postSig = sig;
            }
            String stuckReason = null;
            String stuckHint = null;
            if (!sig.isEmpty() && sig.equals(lastSig)) {
                sameSigStreak++;
                if (sameSigStreak >= 2) {
                    stuckReason = "same_screen";
                    stuckHint = "Screen signature unchanged (" + sameSigStreak
                            + "x). Try a different element, scroll toward end/start, or back.";
                }
            } else {
                sameSigStreak = 0;
                lastSig = sig;
            }
            if (stuckReason == null && repeatedIneffectiveAction(actionHistory)) {
                stuckReason = "repeated_ineffective_action";
                stuckHint = "The same action was repeated twice with no progress. Choose a different "
                        + "element or action, scroll toward end/start, or go back.";
            } else if (stuckReason == null && oscillating(actionHistory)) {
                stuckReason = "oscillation";
                stuckHint = "Screens are oscillating back and forth (A->B->A) without progress. "
                        + "Do not repeat the previous two actions; try a different path.";
            }
            boolean escalated = false;
            if (stuckReason != null) {
                escalations++;
                if (escalations > MAX_ESCALATIONS) {
                    auditEscalation("ui.escalation_exhausted", turnId, step, stuckReason, escalations);
                    return new Result(Status.NEEDS_USER,
                            "screen did not change after repeated actions; please take over",
                            null, step, escalations);
                }
                auditEscalation("ui.escalation", turnId, step, stuckReason, escalations);
                escalated = true;
                if (!"same_screen".equals(stuckReason)) {
                    // Require fresh evidence before the same pattern can escalate again.
                    actionHistory.clear();
                }
            }

            String prompt = UiStepCodec.buildStepPrompt(goal, step, maxSteps, obs, lastOutcome, stuckHint);
            int textBytes = prompt.getBytes(StandardCharsets.UTF_8).length
                    + UiStepCodec.SYSTEM_PROMPT.getBytes(StandardCharsets.UTF_8).length;
            int imageBytes = Math.max(0, obs.optInt("image_bytes", 0));
            boolean hasImage = imageBytes > 0 || obs.optBoolean("has_image", false);

            // M3-PRIV-03 (#98) / M3-IMG-02 (#92): enforce step/text/image upload budget honestly.
            StepBudgetTracker.CheckResult budgetCheck = budgetTracker.checkAndRecord(
                    step, textBytes, imageBytes, hasImage, VendorRetentionCatalog.XAI.host(), "true");
            if (!budgetCheck.allowed()) {
                return new Result(Status.NEEDS_BUDGET,
                        "stopped at upload budget limit (" + budgetCheck.reason() + ")",
                        budgetCheck.reason(), step, escalations);
            }

            long modelStartNs = System.nanoTime();
            String reply;
            try {
                StepModel stepModel = escalated && escalationModel != null ? escalationModel : model;
                reply = stepModel.nextStep(turnId, "ui-" + step, UiStepCodec.SYSTEM_PROMPT, prompt, actuator, gate);
            } catch (IOException e) {
                return new Result(Status.FAILED, "ui_step model failed: " + e.getMessage(), null, step, escalations);
            }
            long modelMs = elapsedMs(modelStartNs);

            UiStepCodec.ParsedStep parsed;
            try {
                parsed = UiStepCodec.parseStepReply(reply);
            } catch (IllegalArgumentException e) {
                lastOutcome = "BAD_MODEL_JSON: " + e.getMessage();
                latencyTracker.record(observeMs, 0L, modelMs, 0L, 0L, elapsedMs(stepStartNs), false);
                continue;
            }

            // Stamp the observed tree_gen and screen_sig onto the action so the actuator rejects
            // stale element ids cleanly with stale_observation instead of retargeting a changed tree.
            JSONObject stampedAction = stampObservationEpoch(parsed.action, obs);
            long execStartNs = System.nanoTime();
            String execRaw = gate.ifOpen(
                    () -> actuator.executeUiAction(turnId, stampedAction.toString(), scopeJson), null);
            long executeMs = elapsedMs(execStartNs);
            latencyTracker.record(observeMs, 0L, modelMs, executeMs, 0L, elapsedMs(stepStartNs), false);

            if (execRaw == null) {
                return new Result(Status.FAILED, "turn closed", null, step, escalations);
            }
            JSONObject exec;
            try {
                exec = new JSONObject(execRaw);
            } catch (JSONException e) {
                return new Result(Status.FAILED, "bad execute response", null, step, escalations);
            }
            String execStatus = exec.optString("status", "FAILED");
            String detail = exec.optString("detail", "");
            String reason = exec.optString("reason", null);
            actionHistory.add(new ActionRecord(sig, actionSignature(parsed.action), execStatus));
            if (actionHistory.size() > 4) {
                actionHistory.remove(0);
            }

            if ("VETOED".equals(execStatus)) {
                // Never retry around an actuator veto.
                return new Result(Status.VETOED, detail, reason, step, escalations);
            }
            if ("NEEDS_USER".equals(execStatus)) {
                return new Result(Status.NEEDS_USER, detail, null, step, escalations);
            }
            if ("answer".equalsIgnoreCase(parsed.actionKind)) {
                return new Result("VERIFIED".equals(execStatus) ? Status.VERIFIED : Status.SATISFIED,
                        detail, null, step, escalations);
            }
            if ("goal_reached".equalsIgnoreCase(parsed.actionKind)
                    && ("VERIFIED".equals(execStatus) || "SATISFIED".equals(execStatus)
                    || "UNVERIFIED".equals(execStatus))) {
                return new Result("VERIFIED".equals(execStatus) ? Status.VERIFIED : Status.SATISFIED,
                        detail, null, step, escalations);
            }
            if ("give_up".equalsIgnoreCase(parsed.actionKind)) {
                return new Result(Status.FAILED, detail, "give_up", step, escalations);
            }
            lastOutcome = execStatus + (reason != null ? " (" + reason + ")" : "") + ": " + detail;
        }
        return new Result(Status.NEEDS_USER, "reached step limit (" + maxSteps + ")", null, maxSteps, escalations);
    }

    /** One executed action: screen before, canonical action signature, actuator status, screen after. */
    private static final class ActionRecord {
        final String preSig;
        final String actionSig;
        final String execStatus;
        String postSig;

        ActionRecord(String preSig, String actionSig, String execStatus) {
            this.preSig = preSig;
            this.actionSig = actionSig;
            this.execStatus = execStatus;
        }

        /** Known no-progress: the actuator reported failure/no effect, or the screen did not change. */
        boolean ineffective() {
            boolean failedStatus = !"VERIFIED".equals(execStatus) && !"SATISFIED".equals(execStatus)
                    && !"UNVERIFIED".equals(execStatus);
            boolean unchanged = postSig != null && !preSig.isEmpty() && preSig.equals(postSig);
            return failedStatus || unchanged;
        }
    }

    /** The last two executed actions were identical and neither made progress. */
    private static boolean repeatedIneffectiveAction(List<ActionRecord> h) {
        if (h.size() < 2) {
            return false;
        }
        ActionRecord a = h.get(h.size() - 2);
        ActionRecord b = h.get(h.size() - 1);
        return a.actionSig.equals(b.actionSig) && a.ineffective() && b.ineffective();
    }

    /** Two-step screen cycle A -(x)-> B -(y)-> A on stable, non-empty screen signatures. */
    private static boolean oscillating(List<ActionRecord> h) {
        if (h.size() < 2) {
            return false;
        }
        ActionRecord a = h.get(h.size() - 2);
        ActionRecord b = h.get(h.size() - 1);
        return !a.preSig.isEmpty() && !b.preSig.isEmpty() && !a.preSig.equals(b.preSig)
                && b.preSig.equals(a.postSig) && a.preSig.equals(b.postSig);
    }

    private static String actionSignature(JSONObject action) {
        try {
            JSONObject copy = new JSONObject(action.toString());
            copy.remove("tree_gen");
            copy.remove("screen_sig");
            List<String> keys = new ArrayList<>();
            copy.keys().forEachRemaining(keys::add);
            java.util.Collections.sort(keys);
            StringBuilder sb = new StringBuilder();
            for (String k : keys) {
                sb.append(k).append('=').append(copy.get(k)).append(';');
            }
            return sb.toString();
        } catch (JSONException e) {
            return action.toString();
        }
    }

    private void auditEscalation(String event, String turnId, int step, String reason, int count) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", event);
        ev.put("turn_id", turnId);
        ev.put("step", step);
        ev.put("reason", reason);
        ev.put("escalation_count", count);
        ev.put("max_escalations", MAX_ESCALATIONS);
        ev.put("upgraded_model", escalationModel != null);
        audit.accept(ev);
    }

    private HonestBarrierDetector.BarrierResult checkBarrier(String turnId, JSONObject obs) {
        String pkg = UiObservationSanitizer.foregroundPackage(obs);
        String title = obs.optString("page_title", "");
        String obsText = obs.optString("observation_text", "");
        boolean hasPassword = obs.optBoolean("has_password_field", false);
        boolean vaultAvailable = obs.optBoolean("vault_fill_available", false);

        List<String> labels = new ArrayList<>();
        if (!obsText.isBlank()) {
            for (String line : obsText.split("\\r?\\n")) {
                if (!line.isBlank()) {
                    labels.add(line.trim());
                }
            }
        }
        // Only treat generic login-button text as a login barrier when a password field is actually
        // present (so tapping a pre-login "Login" button or vault-filled screen is not prematurely blocked).
        boolean allowLoginTrigger = hasPassword;
        HonestBarrierDetector.ScreenCues cues = new HonestBarrierDetector.ScreenCues(
                pkg, title, labels, hasPassword, !allowLoginTrigger || vaultAvailable);
        return barrierDetector.inspect(turnId, cues);
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    private static JSONObject stampObservationEpoch(JSONObject action, JSONObject obs) {
        try {
            JSONObject copy = new JSONObject(action.toString());
            if (!copy.has("tree_gen") && obs.has("tree_gen")) {
                copy.put("tree_gen", obs.getLong("tree_gen"));
            }
            if (!copy.has("screen_sig") && !obs.optString("screen_sig", "").isEmpty()) {
                copy.put("screen_sig", obs.getString("screen_sig"));
            }
            return copy;
        } catch (JSONException e) {
            return action;
        }
    }

    /** Cloud {@code ui_step} model backed by xAI chat completions through {@link Egress} and {@link KeyVault}. */
    static final class XaiUiStepModel implements StepModel {
        private static final MediaType JSON = MediaType.get("application/json");
        private static final long CALL_TIMEOUT_S = 30;

        private final Egress egress;
        private final KeyVault keyVault;
        private final ModelPolicy.Entry model;
        private final VendorRetentionCatalog retentionCatalog;
        private final Consumer<Map<String, Object>> audit;

        XaiUiStepModel(Egress egress, KeyVault keyVault, ModelPolicy.Entry model) {
            this(egress, keyVault, model, VendorRetentionCatalog.defaultCatalog(), line -> { });
        }

        XaiUiStepModel(
                Egress egress,
                KeyVault keyVault,
                ModelPolicy.Entry model,
                VendorRetentionCatalog retentionCatalog,
                Consumer<Map<String, Object>> audit) {
            this.egress = egress;
            this.keyVault = keyVault;
            this.model = model;
            this.retentionCatalog = retentionCatalog == null
                    ? VendorRetentionCatalog.defaultCatalog() : retentionCatalog;
            this.audit = audit == null ? line -> { } : audit;
        }

        @Override
        public String nextStep(String turnId, String callId, String systemPrompt, String userPrompt,
                ModelCalls calls, TurnGate gate) throws IOException {
            String key;
            try {
                key = keyVault.get(KeyVault.XAI);
            } catch (GeneralSecurityException e) {
                throw new IOException("key unavailable", e);
            }
            if (key == null) {
                throw new IOException("no xai key");
            }
            JSONObject body;
            try {
                JSONArray msgs = new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(new JSONObject().put("role", "user").put("content", userPrompt));
                body = new JSONObject()
                        .put("model", model.get("model"))
                        .put("messages", msgs)
                        .put("max_tokens", 512)
                        .put("temperature", 0.0);
            } catch (JSONException e) {
                throw new IOException("bad ui_step request", e);
            }
            String payloadStr = body.toString();
            int textBytes = payloadStr.getBytes(StandardCharsets.UTF_8).length;
            Request req = new Request.Builder()
                    .url(model.get("url"))
                    .header("Authorization", "Bearer " + key)
                    .header(VendorRetentionCatalog.ZDR_HEADER, "true")
                    .post(RequestBody.create(payloadStr, JSON))
                    .build();
            okhttp3.Call call = egress.client().newCall(req);
            call.timeout().timeout(CALL_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS);
            if (!gate.track(call)) {
                throw new IOException("turn closed");
            }
            calls.started(turnId, callId);
            try (Response r = call.execute()) {
                Map<String, String> reqHeaders = Map.of(VendorRetentionCatalog.ZDR_HEADER, "true");
                Map<String, String> respHeaders = new LinkedHashMap<>();
                String respZdr = r.header(VendorRetentionCatalog.ZDR_HEADER);
                if (respZdr != null) {
                    respHeaders.put(VendorRetentionCatalog.ZDR_HEADER, respZdr);
                }
                audit.accept(retentionCatalog.buildUploadAuditFields(
                        req.url().host(), reqHeaders, respHeaders, turnId, parseStepNum(callId), textBytes, 0));

                ResponseBody rb = r.body();
                if (!r.isSuccessful() || rb == null) {
                    throw new IOException("ui_step HTTP " + r.code());
                }
                JSONObject resp = new JSONObject(rb.string());
                return resp.getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").optString("content", "");
            } catch (JSONException e) {
                throw new IOException("bad ui_step response", e);
            } finally {
                calls.ended(turnId, callId);
            }
        }

        private static int parseStepNum(String callId) {
            if (callId != null && callId.startsWith("ui-")) {
                try {
                    return Integer.parseInt(callId.substring(3));
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
            return 0;
        }
    }
}
