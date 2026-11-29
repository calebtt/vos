package com.vos.actuator.teach;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Records an owner's live UI demonstration as a bounded sequence of semantic {@link DemoStep}s and
 * compiles it into a {@link LearnedSkill} (M3-TEACH-01, decision 44, #251, #252).
 *
 * <p>Security invariants:
 * <ul>
 *   <li><b>Never record secrets.</b> When a step's field is marked sensitive, or its typed text looks
 *       like an OTP, password, card number, or other secret, the raw text is discarded and replaced
 *       with a slot token ({@code <SLOT:secret_input>}); the step is marked
 *       {@code requiresRuntimeInput = true} and a {@code teach.secret_stripped} audit event (without
 *       the text) is emitted. Labels that look like codes or card numbers are replaced with
 *       {@value #REDACTED_LABEL}.</li>
 *   <li><b>Bounded.</b> At most {@link #MAX_DEMO_STEPS} steps across at most
 *       {@link #MAX_DEMO_PACKAGES} packages. A step beyond either bound is refused and the trace is
 *       marked overflowed; an overflowed trace never compiles (a truncated demo would replay a partial
 *       flow).</li>
 *   <li><b>Exact scope.</b> The trace records the exact set of packages observed; replay may never
 *       act outside it.</li>
 *   <li><b>Owner confirmation.</b> {@link #compile} refuses unless the owner explicitly confirmed.</li>
 *   <li><b>No keyboard windows.</b> Steps observed in an input-method (keyboard) window are dropped
 *       entirely and audited ({@code teach.ime_step_dropped}), so per-key taps can never record typed
 *       text or a password letter by letter (§3.9 IME rule).</li>
 *   <li><b>Commit taps.</b> A TAP on a commit control (send, pay, buy, confirm, delete, transfer, ...)
 *       makes {@link #suggestEffectClass} propose IRREVERSIBLE; {@link #compile} audits
 *       {@code teach.effect_below_suggested} when the owner declares a weaker effect class.</li>
 * </ul>
 */
public final class DemonstrationRecorder {
    public static final int MAX_DEMO_STEPS = 30;
    public static final int MAX_DEMO_PACKAGES = 4;
    public static final int MAX_TEXT_CHARS = 1024;
    public static final String SECRET_SLOT = "secret_input";
    public static final String REDACTED_LABEL = "[redacted]";

    private static final Pattern IME_PACKAGE = Pattern.compile(
            "(?i)(inputmethod|latinime|gboard|florisboard|openboard|heliboard|swiftkey|anysoftkeyboard|keyboard|\\.ime\\b)");
    private static final Pattern COMMIT_LEXICON = Pattern.compile(
            "(?i)\\b(send|pay|buy|place order|confirm|delete|remove|post|publish|transfer|uninstall|sign out|reset|submit order)\\b");

    private final Consumer<Map<String, Object>> audit;
    private final List<DemoStep> steps = new ArrayList<>();
    private final Set<String> packages = new LinkedHashSet<>();
    private final Map<String, String> slotDefaults = new LinkedHashMap<>();
    private final Set<String> runtimeSlots = new LinkedHashSet<>();
    private boolean recording;
    private boolean overflowed;
    private int secretCount;
    private DemoTrace finished;

    public DemonstrationRecorder(Consumer<Map<String, Object>> audit) {
        this.audit = audit == null ? e -> { } : audit;
    }

    /** Starts a fresh demonstration, discarding any unfinished or finished-but-uncompiled one. */
    public synchronized void start() {
        steps.clear();
        packages.clear();
        slotDefaults.clear();
        runtimeSlots.clear();
        overflowed = false;
        secretCount = 0;
        finished = null;
        recording = true;
        emit("teach.demo_started", new LinkedHashMap<>());
    }

    public synchronized boolean isRecording() {
        return recording;
    }

    /** Records a step with no parameter slot. See {@link #record(String, DemoStep.ActionKind, String, String, boolean, String, String)}. */
    public synchronized DemoStep record(
            String packageName,
            DemoStep.ActionKind actionKind,
            String semanticTarget,
            String textInput,
            boolean sensitiveField,
            String screenMarker) {
        return record(packageName, actionKind, semanticTarget, textInput, sensitiveField, screenMarker, null);
    }

    /**
     * Records one observed owner step.
     *
     * @param parameterSlot for a TYPE step, an owner-chosen slot name (e.g. {@code "recipient"}) that
     *     turns the typed text into a replay-time parameter; the demonstrated text is kept as the
     *     slot's default unless it is a secret. {@code null} for a literal step.
     * @return the sanitized stored step, or {@code null} when the step was refused (not recording, or
     *     a bound was exceeded, which also marks the trace overflowed).
     */
    public synchronized DemoStep record(
            String packageName,
            DemoStep.ActionKind actionKind,
            String semanticTarget,
            String textInput,
            boolean sensitiveField,
            String screenMarker,
            String parameterSlot) {
        if (!recording) {
            return null;
        }
        if (packageName == null || packageName.isBlank()) {
            throw new IllegalArgumentException("packageName required");
        }
        Objects.requireNonNull(actionKind, "actionKind");
        if (isImePackage(packageName)) {
            // Never record keyboard windows: no text, no target, no package scope.
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("stepIndex", steps.size());
            ev.put("actionKind", actionKind.name());
            emit("teach.ime_step_dropped", ev);
            return null;
        }
        if (steps.size() >= MAX_DEMO_STEPS) {
            refuseOverflow("max_steps");
            return null;
        }
        if (!packages.contains(packageName) && packages.size() >= MAX_DEMO_PACKAGES) {
            refuseOverflow("max_packages");
            return null;
        }
        if (parameterSlot != null && !DemoStep.SLOT_NAME.matcher(parameterSlot).matches()) {
            throw new IllegalArgumentException("invalid slot name");
        }
        int index = steps.size();

        String storedText = null;
        boolean runtimeOnly = false;
        if (actionKind == DemoStep.ActionKind.TYPE) {
            String raw = textInput == null ? "" : textInput;
            String secretReason = sensitiveField ? "sensitive_field"
                    : TeachSecrets.looksSecret(raw) ? "secret_pattern"
                    : raw.contains(DemoStep.SLOT_PREFIX) ? "slot_token_in_text"
                    : raw.length() > MAX_TEXT_CHARS ? "too_long"
                    : null;
            if (secretReason != null) {
                // Never store the raw text: replace with a runtime-only slot.
                String slot = parameterSlot != null && !slotDefaults.containsKey(parameterSlot)
                        ? parameterSlot : nextSecretSlot();
                runtimeSlots.add(slot);
                storedText = DemoStep.slotToken(slot);
                runtimeOnly = true;
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("stepIndex", index);
                ev.put("package", packageName);
                ev.put("reason", secretReason);
                ev.put("slot", slot);
                emit("teach.secret_stripped", ev);
            } else if (parameterSlot != null && runtimeSlots.contains(parameterSlot)) {
                // Slot already runtime-only (a secret was typed into it): never attach a default.
                storedText = DemoStep.slotToken(parameterSlot);
                runtimeOnly = true;
            } else if (parameterSlot != null) {
                if (slotDefaults.containsKey(parameterSlot) && !slotDefaults.get(parameterSlot).equals(raw)) {
                    throw new IllegalArgumentException("slot already bound to a different value");
                }
                storedText = DemoStep.slotToken(parameterSlot);
                slotDefaults.put(parameterSlot, raw);
            } else {
                storedText = raw;
            }
        }

        String target = sanitizeLabel(semanticTarget, index, "semanticTarget");
        String marker = sanitizeLabel(screenMarker, index, "screenMarker");
        DemoStep step = new DemoStep(
                index, packageName, actionKind, target, storedText, sensitiveField, marker, runtimeOnly);
        steps.add(step);
        packages.add(packageName);
        return step;
    }

    /** Ends recording and returns the sanitized trace (also kept for {@link #compile}). */
    public synchronized DemoTrace finish() {
        if (!recording && finished == null) {
            throw new IllegalStateException("not recording");
        }
        if (recording) {
            recording = false;
            finished = new DemoTrace(steps, packages, slotDefaults, overflowed);
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("steps", steps.size());
            ev.put("packages", packages.size());
            ev.put("overflowed", overflowed);
            emit("teach.demo_finished", ev);
        }
        return finished;
    }

    /** Compiles the last finished trace. See {@link #compile(DemoTrace, String, String, boolean, LearnedSkill.EffectClass, String, Consumer)}. */
    public synchronized LearnedSkill compile(
            String skillId,
            String triggerPhrase,
            boolean ownerConfirmed,
            LearnedSkill.EffectClass effectClass,
            String expectedEndMarker) {
        if (finished == null) {
            emitRefusal(skillId, "no_finished_trace");
            throw new IllegalStateException("no finished demonstration");
        }
        return compile(finished, skillId, triggerPhrase, ownerConfirmed, effectClass, expectedEndMarker, audit);
    }

    /**
     * Compiles {@code trace} into a skill. Refuses (throws {@link IllegalStateException}) when the owner
     * did not confirm, the trace is empty, or the trace overflowed its bounds; throws
     * {@link IllegalArgumentException} on invalid id/phrase/effect/end marker.
     */
    public static LearnedSkill compile(
            DemoTrace trace,
            String skillId,
            String triggerPhrase,
            boolean ownerConfirmed,
            LearnedSkill.EffectClass effectClass,
            String expectedEndMarker,
            Consumer<Map<String, Object>> audit) {
        Consumer<Map<String, Object>> sink = audit == null ? e -> { } : audit;
        String refusal = !ownerConfirmed ? "not_owner_confirmed"
                : trace == null || trace.isEmpty() ? "empty_trace"
                : trace.overflowed() ? "trace_overflowed"
                : null;
        if (refusal != null) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("event", "teach.compile_refused");
            ev.put("skillId", String.valueOf(skillId));
            ev.put("reason", refusal);
            sink.accept(ev);
            throw new IllegalStateException("compile refused: " + refusal);
        }
        LearnedSkill skill = new LearnedSkill(
                skillId, triggerPhrase, trace.steps(), trace.allowedPackages(), effectClass,
                expectedEndMarker, trace.slotDefaults());
        if (suggestEffectClass(trace) == LearnedSkill.EffectClass.IRREVERSIBLE
                && skill.effectClass() != LearnedSkill.EffectClass.IRREVERSIBLE) {
            Map<String, Object> warn = new LinkedHashMap<>();
            warn.put("event", "teach.effect_below_suggested");
            warn.put("skillId", skill.skillId());
            warn.put("declared", skill.effectClass().name());
            warn.put("suggested", LearnedSkill.EffectClass.IRREVERSIBLE.name());
            sink.accept(warn);
        }
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", "teach.skill_compiled");
        ev.put("skillId", skill.skillId());
        ev.put("steps", skill.steps().size());
        ev.put("effectClass", skill.effectClass().name());
        sink.accept(ev);
        return skill;
    }

    /**
     * True when {@code packageName} looks like an input-method (keyboard) window, whose steps are
     * never recorded.
     */
    public static boolean isImePackage(String packageName) {
        return packageName != null && IME_PACKAGE.matcher(packageName).find();
    }

    /** True when a tap target (label or resource id) names an irreversible commit control. */
    public static boolean isCommitTarget(String semanticTarget) {
        return semanticTarget != null
                && COMMIT_LEXICON.matcher(semanticTarget.replace('_', ' ').replace('-', ' ')).find();
    }

    /**
     * Effect class to propose to the owner at confirmation time: IRREVERSIBLE when any TAP hits a
     * commit control, otherwise REVERSIBLE (a demo that only taps and types can still change state).
     * The owner may raise it but should not lower it without an explicit decision.
     */
    public static LearnedSkill.EffectClass suggestEffectClass(DemoTrace trace) {
        if (trace != null) {
            for (DemoStep s : trace.steps()) {
                if (s.actionKind() == DemoStep.ActionKind.TAP && isCommitTarget(s.semanticTarget())) {
                    return LearnedSkill.EffectClass.IRREVERSIBLE;
                }
            }
        }
        return LearnedSkill.EffectClass.REVERSIBLE;
    }

    private String nextSecretSlot() {
        secretCount++;
        return secretCount == 1 ? SECRET_SLOT : SECRET_SLOT + "_" + secretCount;
    }

    private String sanitizeLabel(String label, int index, String field) {
        if (label == null) {
            return "";
        }
        if (TeachSecrets.looksLikeCodeOrCard(label)) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("stepIndex", index);
            ev.put("field", field);
            ev.put("reason", "secret_pattern");
            emit("teach.secret_stripped", ev);
            return REDACTED_LABEL;
        }
        return label.length() > 256 ? label.substring(0, 256) : label;
    }

    private void refuseOverflow(String reason) {
        overflowed = true;
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("reason", reason);
        emit("teach.step_refused", ev);
    }

    private void emitRefusal(String skillId, String reason) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("skillId", String.valueOf(skillId));
        ev.put("reason", reason);
        emit("teach.compile_refused", ev);
    }

    private void emit(String event, Map<String, Object> fields) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", event);
        ev.putAll(fields);
        audit.accept(ev);
    }
}
