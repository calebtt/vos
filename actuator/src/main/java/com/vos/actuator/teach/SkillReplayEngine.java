package com.vos.actuator.teach;

import com.vos.actuator.mode.AgentMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;

/**
 * Replays a {@link LearnedSkill} through a {@link StepRunner} (M3-TEACH-01, decision 44).
 *
 * <p>Gates, in order (each refusal is audited and executes zero further steps):
 * <ol>
 *   <li><b>Mode:</b> only {@link AgentMode#FULL} may actuate UI. QUIET, PAUSED, and unknown modes are
 *       refused ({@link Status#MODE_REFUSED}); the mode is re-checked before every step so a pause
 *       mid-replay stops it.</li>
 *   <li><b>Parameters:</b> runtime values must be bounded, free of control characters, and must not
 *       contain slot tokens ({@link Status#INVALID_PARAM}).</li>
 *   <li><b>Runtime slots:</b> every runtime-only slot (e.g. a stripped secret) must have a supplied
 *       value; placeholder text is never submitted ({@link Status#MISSING_REQUIRED_SLOT}).</li>
 *   <li><b>Irreversible:</b> an IRREVERSIBLE skill needs {@link ConfirmationGate} approval before any
 *       step ({@link Status#NOT_CONFIRMED}). Runtime-only slot values are masked in what the gate sees.</li>
 *   <li><b>Scope:</b> after every step, the current package must be in
 *       {@link LearnedSkill#allowedPackages()}; otherwise stop immediately ({@link Status#SCOPE_DRIFT}).</li>
 *   <li><b>End-state oracle:</b> the final screen marker must equal
 *       {@link LearnedSkill#expectedEndMarker()} for {@link Status#VERIFIED}; otherwise
 *       {@link Status#UNVERIFIED_END_STATE}.</li>
 * </ol>
 * Audit events never contain resolved text or slot values.
 */
public final class SkillReplayEngine {
    public static final int MAX_PARAM_CHARS = 1024;
    static final String MASK = "••••";

    /** Executes one semantic step on the live UI. */
    public interface StepRunner {
        StepOutcome executeStep(DemoStep step, String resolvedText);
    }

    /** What the runner observed after a step. */
    public record StepOutcome(boolean ok, String currentPackage, String currentScreenMarker) { }

    /** Owner confirmation for IRREVERSIBLE skills (TrustedPath in production). */
    public interface ConfirmationGate {
        boolean approveIrreversible(LearnedSkill skill, Map<String, String> resolvedParams);
    }

    public enum Status {
        VERIFIED,
        UNVERIFIED_END_STATE,
        MODE_REFUSED,
        INVALID_PARAM,
        MISSING_REQUIRED_SLOT,
        NOT_CONFIRMED,
        SCOPE_DRIFT,
        STEP_FAILED
    }

    public record ReplayResult(Status status, int stepsExecuted, String detail) { }

    private final StepRunner runner;
    private final ConfirmationGate gate;
    private final Consumer<Map<String, Object>> audit;

    public SkillReplayEngine(StepRunner runner, ConfirmationGate gate, Consumer<Map<String, Object>> audit) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.gate = gate == null ? (s, p) -> false : gate; // no gate: irreversible always refused
        this.audit = audit == null ? e -> { } : audit;
    }

    /** Replays with a fixed mode wire value. */
    public ReplayResult replay(LearnedSkill skill, String agentModeWire, Map<String, String> runtimeParams) {
        return replay(skill, () -> agentModeWire, runtimeParams);
    }

    /** Replays, re-reading the live mode before every step. */
    public ReplayResult replay(LearnedSkill skill, Supplier<String> agentModeWire, Map<String, String> runtimeParams) {
        Objects.requireNonNull(skill, "skill");
        Map<String, String> params = runtimeParams == null ? Map.of() : runtimeParams;
        String modeWire = agentModeWire == null ? null : agentModeWire.get();

        Map<String, Object> start = new LinkedHashMap<>();
        start.put("skillId", skill.skillId());
        start.put("mode", String.valueOf(AgentMode.fromWire(modeWire)));
        start.put("effectClass", skill.effectClass().name());
        start.put("steps", skill.steps().size());
        start.put("paramNames", new ArrayList<>(new TreeSet<>(params.keySet())));
        emit("teach.replay_start", start);

        if (AgentMode.fromWire(modeWire) != AgentMode.FULL) {
            return refuse(skill, Status.MODE_REFUSED, 0, "mode " + AgentMode.fromWire(modeWire));
        }

        for (Map.Entry<String, String> e : params.entrySet()) {
            String bad = invalidParamReason(e.getValue());
            if (bad != null) {
                return refuse(skill, Status.INVALID_PARAM, 0, "param " + e.getKey() + ": " + bad);
            }
        }

        Map<String, String> resolved = new LinkedHashMap<>();
        for (String slot : skill.slotNames()) {
            boolean runtimeOnly = skill.runtimeOnlySlots().contains(slot);
            String value = params.get(slot);
            if (value == null && !runtimeOnly) {
                value = skill.slotDefaults().get(slot);
            }
            if (value == null || (runtimeOnly && value.isEmpty())) {
                return refuse(skill, Status.MISSING_REQUIRED_SLOT, 0, "slot " + slot);
            }
            resolved.put(slot, value);
        }

        if (skill.effectClass() == LearnedSkill.EffectClass.IRREVERSIBLE) {
            Map<String, String> shown = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : resolved.entrySet()) {
                shown.put(e.getKey(), skill.runtimeOnlySlots().contains(e.getKey()) ? MASK : e.getValue());
            }
            boolean approved;
            try {
                approved = gate.approveIrreversible(skill, Collections.unmodifiableMap(shown));
            } catch (RuntimeException ex) {
                approved = false;
            }
            if (!approved) {
                return refuse(skill, Status.NOT_CONFIRMED, 0, "owner did not confirm");
            }
            emit("teach.replay_confirmed", Map.of("skillId", skill.skillId()));
        }

        int executed = 0;
        StepOutcome last = null;
        for (DemoStep step : skill.steps()) {
            String liveMode = agentModeWire == null ? null : agentModeWire.get();
            if (AgentMode.fromWire(liveMode) != AgentMode.FULL) {
                return refuse(skill, Status.MODE_REFUSED, executed, "mode changed to " + AgentMode.fromWire(liveMode));
            }
            if (!skill.allowedPackages().contains(step.packageName())) {
                return drift(skill, executed, step.stepIndex(), step.packageName());
            }
            String text = substitute(step.textInput(), resolved);
            if (text != null && text.contains(DemoStep.SLOT_PREFIX)) {
                return refuse(skill, Status.MISSING_REQUIRED_SLOT, executed, "unresolved slot at step " + step.stepIndex());
            }
            StepOutcome out;
            try {
                out = runner.executeStep(step, text);
            } catch (RuntimeException ex) {
                out = null;
            }
            executed++;
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("skillId", skill.skillId());
            ev.put("stepIndex", step.stepIndex());
            ev.put("actionKind", step.actionKind().name());
            ev.put("package", step.packageName());
            ev.put("ok", out != null && out.ok());
            emit("teach.replay_step", ev);
            if (out == null || !out.ok()) {
                return refuse(skill, Status.STEP_FAILED, executed, "step " + step.stepIndex() + " failed");
            }
            if (out.currentPackage() == null || !skill.allowedPackages().contains(out.currentPackage())) {
                return drift(skill, executed, step.stepIndex(), out.currentPackage());
            }
            last = out;
        }

        boolean matched = last != null && skill.expectedEndMarker().equals(last.currentScreenMarker());
        Status status = matched ? Status.VERIFIED : Status.UNVERIFIED_END_STATE;
        complete(skill, status, executed);
        return new ReplayResult(status, executed,
                matched ? "end state verified" : "end marker did not match expected");
    }

    /** Single-pass slot substitution: substituted values are never re-scanned for tokens. */
    static String substitute(String template, Map<String, String> values) {
        if (template == null) {
            return null;
        }
        Matcher m = DemoStep.slotTokenPattern().matcher(template);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            String v = values.get(m.group(1));
            m.appendReplacement(b, Matcher.quoteReplacement(v != null ? v : m.group()));
        }
        m.appendTail(b);
        return b.toString();
    }

    private static String invalidParamReason(String v) {
        if (v == null) {
            return "null";
        }
        if (v.length() > MAX_PARAM_CHARS) {
            return "too long";
        }
        if (v.contains(DemoStep.SLOT_PREFIX)) {
            return "contains slot token";
        }
        for (int i = 0; i < v.length(); i++) {
            if (Character.isISOControl(v.charAt(i))) {
                return "control character";
            }
        }
        return null;
    }

    private ReplayResult drift(LearnedSkill skill, int executed, int stepIndex, String pkg) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("skillId", skill.skillId());
        ev.put("stepIndex", stepIndex);
        ev.put("package", String.valueOf(pkg));
        emit("teach.replay_drift", ev);
        complete(skill, Status.SCOPE_DRIFT, executed);
        return new ReplayResult(Status.SCOPE_DRIFT, executed, "left demonstrated apps: " + pkg);
    }

    private ReplayResult refuse(LearnedSkill skill, Status status, int executed, String detail) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("skillId", skill.skillId());
        ev.put("status", status.name());
        ev.put("stepsExecuted", executed);
        emit("teach.replay_refused", ev);
        complete(skill, status, executed);
        return new ReplayResult(status, executed, detail);
    }

    private void complete(LearnedSkill skill, Status status, int executed) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("skillId", skill.skillId());
        ev.put("status", status.name());
        ev.put("stepsExecuted", executed);
        emit("teach.replay_complete", ev);
    }

    private void emit(String event, Map<String, Object> fields) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", event);
        ev.putAll(fields);
        audit.accept(ev);
    }
}
