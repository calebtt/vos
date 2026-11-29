package com.vos.session.planning;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Deterministic app-agent contact ladder enforcing decision 16 / P9 for {@code M3-SPOT-01} (#176),
 * {@code M3-SPOT-02} (#177), and {@code M3-MAP-01} (#173):
 * <ol>
 *   <li>{@link Path#TYPED_INTEROP} — VTB / AppFunctions / typed text API first whenever available.
 *       Skipping an available typed channel without an explicit failure/cause is a gate violation.</li>
 *   <li>{@link Path#APP_ASSISTANT_DUPLEX} — {@code APP_ASSIST} voice duplex to the app's own built-in
 *       voice UI when typed is unavailable or failed. Missing voice UI falls through cleanly rather
 *       than hard-failing.</li>
 *   <li>{@link Path#VISION_TAP} — screenshot + on-device control detect + tap, escalating to cloud
 *       multimodal or re-screenshot on ambiguous same-type targets rather than blind-tapping.</li>
 * </ol>
 *
 * <p>Public media/nav intents ({@link Path#INTENT_PROBE}) are weak probes only and are <b>never</b>
 * accepted as task completion without a real UI/state oracle. No version pin may ever be required.
 * Emits token-only {@value #EVENT_LADDER} audit records (zero query/title/address PII).
 */
public final class AppInteropLadder {
    public static final String EVENT_LADDER = "interop.ladder";
    public static final String EVENT_APP_ASSIST = "APP_ASSIST";

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:\\-]{0,95}");

    public enum Path {
        TYPED_INTEROP,
        APP_ASSISTANT_DUPLEX,
        VISION_TAP,
        INTENT_PROBE,
        HONEST_STOP;

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum Violation {
        NONE,
        SKIPPED_AVAILABLE_TYPED,
        SKIPPED_AVAILABLE_DUPLEX,
        CLAIMED_PATH_NOT_VERIFIED,
        INTENT_ONLY_NO_ORACLE,
        VERSION_PIN_REQUIRED,
        BLIND_TAP_ON_AMBIGUOUS_TARGET;

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Capabilities and runtime state observed for the target app on its current unpinned build. */
    public record ProbeState(
            String taskId,
            String packageName,
            long versionCode,
            boolean versionPinRequired,
            boolean typedAvailable,
            boolean typedAttempted,
            boolean typedSucceeded,
            boolean duplexAvailable,
            boolean duplexAttempted,
            boolean duplexSucceeded,
            boolean visionAmbiguousTargets,
            boolean escalatedMultimodal) {
        public ProbeState {
            requireToken("taskId", taskId);
            requireToken("packageName", packageName);
            if (versionCode <= 0L) {
                throw new IllegalArgumentException("versionCode must be > 0");
            }
        }
    }

    /** Next-step ladder decision returned to the Conductor. */
    public record Decision(
            Path chosenPath,
            boolean appAssistAudited,
            boolean requireMultimodalEscalation,
            boolean allowed,
            Violation violation,
            String reason) {
        public Decision {
            Objects.requireNonNull(chosenPath, "chosenPath");
            Objects.requireNonNull(violation, "violation");
            requireToken("reason", reason);
        }
    }

    /** Final completion verification for M3-SPOT-01/02 & M3-MAP-01. */
    public record CompletionVerdict(
            boolean accepted,
            Path completionPath,
            Violation violation,
            long loggedVersionCode) {
        public CompletionVerdict {
            Objects.requireNonNull(completionPath, "completionPath");
            Objects.requireNonNull(violation, "violation");
        }
    }

    private final Consumer<Map<String, Object>> audit;

    public AppInteropLadder(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Selects the next path in decision-16 order (typed -> duplex -> vision) and emits token-only
     * audit metadata (including {@value #EVENT_APP_ASSIST} whenever duplex is selected).
     */
    public Decision selectNext(ProbeState state) {
        Objects.requireNonNull(state, "state");

        Decision decision;
        if (state.versionPinRequired()) {
            decision = new Decision(
                    Path.HONEST_STOP, false, false, false,
                    Violation.VERSION_PIN_REQUIRED, "version_pin_forbidden");
        } else if (state.typedAvailable() && !state.typedAttempted()) {
            decision = new Decision(
                    Path.TYPED_INTEROP, false, false, true,
                    Violation.NONE, "typed_first");
        } else if (state.typedAvailable() && state.typedSucceeded()) {
            decision = new Decision(
                    Path.TYPED_INTEROP, false, false, true,
                    Violation.NONE, "typed_succeeded");
        } else if (state.duplexAvailable() && !state.duplexAttempted()) {
            decision = new Decision(
                    Path.APP_ASSISTANT_DUPLEX, true, false, true,
                    Violation.NONE, "fallthrough_to_duplex");
        } else if (state.duplexAvailable() && state.duplexSucceeded()) {
            decision = new Decision(
                    Path.APP_ASSISTANT_DUPLEX, true, false, true,
                    Violation.NONE, "duplex_succeeded");
        } else {
            // Fall through cleanly to vision+tap (never hard-fail solely for missing app voice UI)
            boolean escalate = state.visionAmbiguousTargets() && !state.escalatedMultimodal();
            String reason = escalate ? "vision_escalate_ambiguous" : "fallthrough_to_vision";
            decision = new Decision(
                    Path.VISION_TAP, false, escalate, true,
                    Violation.NONE, reason);
        }

        auditLadder(state, decision);
        if (decision.appAssistAudited()) {
            Map<String, Object> aa = new LinkedHashMap<>();
            aa.put("event", EVENT_APP_ASSIST);
            aa.put("taskId", state.taskId());
            aa.put("packageName", state.packageName());
            aa.put("versionCode", state.versionCode());
            aa.put("reason", decision.reason());
            audit.accept(Collections.unmodifiableMap(aa));
        }
        return decision;
    }

    /**
     * Verifies whether a claimed task completion honors M3-SPOT-01/02 invariants (fail-closed):
     * <ul>
     *   <li>Rejects version pins, {@link Path#INTENT_PROBE}, or missing oracle proof.</li>
     *   <li>Rejects {@link Path#TYPED_INTEROP} or {@link Path#APP_ASSISTANT_DUPLEX} claims unless
     *       that rung was actually available, attempted, and succeeded in {@code state}.</li>
     *   <li>Rejects skipping an available unattempted higher rung ({@code TYPED_INTEROP} before
     *       duplex/vision; {@code APP_ASSISTANT_DUPLEX} before vision).</li>
     *   <li>Rejects blind-tapping an ambiguous vision target (even if escalation flag is set).</li>
     * </ul>
     */
    public CompletionVerdict verifyCompletion(
            ProbeState state,
            Path claimedPath,
            boolean oracleVerified,
            boolean blindTappedAmbiguous) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(claimedPath, "claimedPath");

        Violation v = Violation.NONE;
        if (state.versionPinRequired()) {
            v = Violation.VERSION_PIN_REQUIRED;
        } else if (claimedPath == Path.HONEST_STOP) {
            v = Violation.NONE;
        } else if (claimedPath == Path.INTENT_PROBE || !oracleVerified) {
            v = Violation.INTENT_ONLY_NO_ORACLE;
        } else if (claimedPath == Path.TYPED_INTEROP
                && (!state.typedAvailable() || !state.typedAttempted() || !state.typedSucceeded())) {
            v = Violation.CLAIMED_PATH_NOT_VERIFIED;
        } else if (claimedPath != Path.TYPED_INTEROP
                && state.typedAvailable() && !state.typedAttempted()) {
            v = Violation.SKIPPED_AVAILABLE_TYPED;
        } else if (claimedPath == Path.APP_ASSISTANT_DUPLEX
                && (!state.duplexAvailable() || !state.duplexAttempted() || !state.duplexSucceeded())) {
            v = Violation.CLAIMED_PATH_NOT_VERIFIED;
        } else if (claimedPath == Path.VISION_TAP
                && state.duplexAvailable() && !state.duplexAttempted()) {
            v = Violation.SKIPPED_AVAILABLE_DUPLEX;
        } else if (claimedPath == Path.VISION_TAP
                && (blindTappedAmbiguous || (state.visionAmbiguousTargets() && !state.escalatedMultimodal()))) {
            v = Violation.BLIND_TAP_ON_AMBIGUOUS_TARGET;
        }

        boolean accepted = v == Violation.NONE && claimedPath != Path.HONEST_STOP;
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", EVENT_LADDER);
        ev.put("taskId", state.taskId());
        ev.put("packageName", state.packageName());
        ev.put("versionCode", state.versionCode());
        ev.put("path", claimedPath.token());
        ev.put("accepted", accepted);
        ev.put("violation", v.token());
        audit.accept(Collections.unmodifiableMap(ev));
        return new CompletionVerdict(accepted, claimedPath, v, state.versionCode());
    }

    private void auditLadder(ProbeState state, Decision decision) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", EVENT_LADDER);
        ev.put("taskId", state.taskId());
        ev.put("packageName", state.packageName());
        ev.put("versionCode", state.versionCode());
        ev.put("path", decision.chosenPath().token());
        ev.put("allowed", decision.allowed());
        ev.put("violation", decision.violation().token());
        ev.put("reason", decision.reason());
        audit.accept(Collections.unmodifiableMap(ev));
    }

    private static void requireToken(String field, String value) {
        Objects.requireNonNull(value, field);
        if (!TOKEN.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be a structured token");
        }
    }
}
