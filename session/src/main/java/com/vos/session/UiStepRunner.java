package com.vos.session;

import java.io.IOException;
import java.security.GeneralSecurityException;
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
 * <p>Orchestrates {@code observeScreen -> ui_step model -> executeUiAction} over IPC v7 while
 * enforcing:
 * <ul>
 *   <li>Every model call reports {@link ModelCalls#started}/{@link ModelCalls#ended} for the
 *       actuator's indicator.</li>
 *   <li>No retries around an actuator {@code VETOED} decision — a veto stops the loop at once.</li>
 *   <li>Bounded step budget and stuck-screen detection (at most 2 escalations before yielding to
 *       the owner via {@code NEEDS_USER}).</li>
 *   <li>Immediate abort if the turn's {@link TurnGate} closes (owner stop / deadline).</li>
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
        VERIFIED, SATISFIED, NEEDS_USER, VETOED, FAILED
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
    private final int maxSteps;

    UiStepRunner(Actuator actuator, StepModel model) {
        this(actuator, model, DEFAULT_MAX_STEPS);
    }

    UiStepRunner(Actuator actuator, StepModel model, int maxSteps) {
        this.actuator = actuator;
        this.model = model;
        this.maxSteps = Math.max(1, maxSteps);
    }

    /** Runs a bounded UI task for an open owner turn. */
    Result run(String turnId, String goal, String scopeJson, TurnGate gate) {
        String lastSig = null;
        int sameSigStreak = 0;
        int escalations = 0;
        String lastOutcome = null;

        for (int step = 1; step <= maxSteps; step++) {
            if (!gate.isOpen()) {
                return new Result(Status.FAILED, "turn closed", null, step - 1, escalations);
            }
            String obsRaw = gate.ifOpen(() -> actuator.observeScreen(turnId, scopeJson), null);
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

            String sig = obs.optString("screen_sig", "");
            String stuckHint = null;
            if (!sig.isEmpty() && sig.equals(lastSig)) {
                sameSigStreak++;
                if (sameSigStreak >= 2) {
                    escalations++;
                    if (escalations > MAX_ESCALATIONS) {
                        return new Result(Status.NEEDS_USER,
                                "screen did not change after repeated actions; please take over",
                                null, step, escalations);
                    }
                    stuckHint = "Screen signature unchanged (" + sameSigStreak
                            + "x). Try a different element, scroll toward end/start, or back.";
                }
            } else {
                sameSigStreak = 0;
                lastSig = sig;
            }

            String prompt = UiStepCodec.buildStepPrompt(goal, step, maxSteps, obs, lastOutcome, stuckHint);
            String reply;
            try {
                reply = model.nextStep(turnId, "ui-" + step, UiStepCodec.SYSTEM_PROMPT, prompt, actuator, gate);
            } catch (IOException e) {
                return new Result(Status.FAILED, "ui_step model failed: " + e.getMessage(), null, step, escalations);
            }

            UiStepCodec.ParsedStep parsed;
            try {
                parsed = UiStepCodec.parseStepReply(reply);
            } catch (IllegalArgumentException e) {
                lastOutcome = "BAD_MODEL_JSON: " + e.getMessage();
                continue;
            }

            // Stamp the observed tree_gen and screen_sig onto the action so the actuator rejects
            // stale element ids cleanly with stale_observation instead of retargeting a changed tree.
            JSONObject stampedAction = stampObservationEpoch(parsed.action, obs);
            String execRaw = gate.ifOpen(
                    () -> actuator.executeUiAction(turnId, stampedAction.toString(), scopeJson), null);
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

        XaiUiStepModel(Egress egress, KeyVault keyVault, ModelPolicy.Entry model) {
            this.egress = egress;
            this.keyVault = keyVault;
            this.model = model;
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
            Request req = new Request.Builder()
                    .url(model.get("url"))
                    .header("Authorization", "Bearer " + key)
                    .post(RequestBody.create(body.toString(), JSON))
                    .build();
            okhttp3.Call call = egress.client().newCall(req);
            call.timeout().timeout(CALL_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS);
            if (!gate.track(call)) {
                throw new IOException("turn closed");
            }
            calls.started(turnId, callId);
            try (Response r = call.execute()) {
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
                gate.untrack(call);
                calls.ended(turnId, callId);
            }
        }
    }
}
