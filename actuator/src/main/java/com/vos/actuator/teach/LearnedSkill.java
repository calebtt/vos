package com.vos.actuator.teach;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * An owner-confirmed skill compiled from a {@link DemoTrace} (M3-TEACH-01, decision 44).
 *
 * <p>Immutable and validated on every construction path, including {@link #fromJson}: a tampered or
 * corrupted skill file that smuggles raw secret-looking text, steps outside
 * {@link #allowedPackages()}, a default for a runtime-only slot, or more than
 * {@link DemonstrationRecorder#MAX_DEMO_STEPS} steps is rejected (fail closed).
 */
public final class LearnedSkill {
    /** What replaying the skill does to the world; IRREVERSIBLE always needs owner confirmation. */
    public enum EffectClass { READ, REVERSIBLE, IRREVERSIBLE }

    public static final int JSON_VERSION = 1;
    private static final Pattern SKILL_ID = Pattern.compile("[a-z0-9][a-z0-9_\\-]{0,63}");

    private final String skillId;
    private final String triggerPhrase;
    private final List<DemoStep> steps;
    private final Set<String> allowedPackages;
    private final EffectClass effectClass;
    private final String expectedEndMarker;
    private final Map<String, String> slotDefaults;

    public LearnedSkill(
            String skillId,
            String triggerPhrase,
            List<DemoStep> steps,
            Set<String> allowedPackages,
            EffectClass effectClass,
            String expectedEndMarker,
            Map<String, String> slotDefaults) {
        if (skillId == null || !SKILL_ID.matcher(skillId).matches()) {
            throw new IllegalArgumentException("skillId must match " + SKILL_ID.pattern());
        }
        if (triggerPhrase == null || triggerPhrase.isBlank() || triggerPhrase.length() > 200) {
            throw new IllegalArgumentException("triggerPhrase required (<= 200 chars)");
        }
        Objects.requireNonNull(effectClass, "effectClass");
        if (expectedEndMarker == null || expectedEndMarker.isBlank()) {
            throw new IllegalArgumentException("expectedEndMarker required (end-state oracle)");
        }
        if (steps == null || steps.isEmpty()) {
            throw new IllegalArgumentException("skill needs at least one step");
        }
        if (steps.size() > DemonstrationRecorder.MAX_DEMO_STEPS) {
            throw new IllegalArgumentException("too many steps");
        }
        if (allowedPackages == null || allowedPackages.isEmpty()
                || allowedPackages.size() > DemonstrationRecorder.MAX_DEMO_PACKAGES) {
            throw new IllegalArgumentException("allowedPackages must be 1.." + DemonstrationRecorder.MAX_DEMO_PACKAGES);
        }
        Map<String, String> defaults = slotDefaults == null ? Map.of() : slotDefaults;

        Set<String> runtimeOnly = new LinkedHashSet<>();
        Set<String> allSlots = new LinkedHashSet<>();
        for (int i = 0; i < steps.size(); i++) {
            DemoStep s = steps.get(i);
            if (s.stepIndex() != i) {
                throw new IllegalArgumentException("step indexes must be contiguous from 0");
            }
            if (!allowedPackages.contains(s.packageName())) {
                throw new IllegalArgumentException("step " + i + " outside allowedPackages");
            }
            if (s.textInput() != null && TeachSecrets.looksSecret(DemoStep.literalPart(s.textInput()))) {
                throw new IllegalArgumentException("step " + i + " stores secret-looking text");
            }
            if (s.textInput() != null && DemoStep.literalPart(s.textInput()).contains(DemoStep.SLOT_PREFIX)) {
                throw new IllegalArgumentException("step " + i + " has a malformed slot token");
            }
            if (s.sensitiveField() && !s.requiresRuntimeInput()
                    && s.actionKind() == DemoStep.ActionKind.TYPE) {
                throw new IllegalArgumentException("sensitive step " + i + " must require runtime input");
            }
            if (s.requiresRuntimeInput()) {
                if (s.slotNames().isEmpty()) {
                    throw new IllegalArgumentException("runtime-input step " + i + " has no slot");
                }
                runtimeOnly.addAll(s.slotNames());
            }
            allSlots.addAll(s.slotNames());
        }
        for (Map.Entry<String, String> e : defaults.entrySet()) {
            if (!allSlots.contains(e.getKey())) {
                throw new IllegalArgumentException("default for unknown slot " + e.getKey());
            }
            if (runtimeOnly.contains(e.getKey())) {
                throw new IllegalArgumentException("runtime-only slot " + e.getKey() + " may not have a default");
            }
            if (e.getValue() == null || TeachSecrets.looksSecret(e.getValue())) {
                throw new IllegalArgumentException("slot default " + e.getKey() + " is missing or secret-looking");
            }
        }
        for (String slot : allSlots) {
            if (!runtimeOnly.contains(slot) && !defaults.containsKey(slot)) {
                // A parameter slot with no default is runtime-only in effect; that is allowed, but the
                // steps must say so, so the replay guard sees it.
                throw new IllegalArgumentException("slot " + slot + " has no default and is not runtime-only");
            }
        }

        this.skillId = skillId;
        this.triggerPhrase = triggerPhrase.trim();
        this.steps = List.copyOf(steps);
        this.allowedPackages = Collections.unmodifiableSet(new LinkedHashSet<>(allowedPackages));
        this.effectClass = effectClass;
        this.expectedEndMarker = expectedEndMarker;
        this.slotDefaults = Collections.unmodifiableMap(new LinkedHashMap<>(defaults));
    }

    public String skillId() {
        return skillId;
    }

    public String triggerPhrase() {
        return triggerPhrase;
    }

    public List<DemoStep> steps() {
        return steps;
    }

    public Set<String> allowedPackages() {
        return allowedPackages;
    }

    public EffectClass effectClass() {
        return effectClass;
    }

    public String expectedEndMarker() {
        return expectedEndMarker;
    }

    /** Demonstrated defaults for non-secret parameter slots. */
    public Map<String, String> slotDefaults() {
        return slotDefaults;
    }

    /** Every slot name referenced by any step. */
    public Set<String> slotNames() {
        Set<String> out = new LinkedHashSet<>();
        for (DemoStep s : steps) {
            out.addAll(s.slotNames());
        }
        return out;
    }

    /** Slots that have no stored value and must be supplied at replay time (e.g. stripped secrets). */
    public Set<String> runtimeOnlySlots() {
        Set<String> out = new LinkedHashSet<>();
        for (DemoStep s : steps) {
            if (s.requiresRuntimeInput()) {
                out.addAll(s.slotNames());
            }
        }
        return out;
    }

    /** Owner-facing read-back lines ("inspect skill X"); never contain runtime slot values. */
    public List<String> describe() {
        List<String> out = new ArrayList<>();
        out.add("Skill '" + skillId + "' (\"" + triggerPhrase + "\"), " + effectClass.name().toLowerCase()
                + ", apps " + allowedPackages + ", ends at '" + expectedEndMarker + "'");
        for (DemoStep s : steps) {
            StringBuilder b = new StringBuilder();
            b.append(s.stepIndex() + 1).append(". ").append(s.actionKind().name().toLowerCase());
            if (!s.semanticTarget().isEmpty()) {
                b.append(" '").append(s.semanticTarget()).append("'");
            }
            if (s.textInput() != null) {
                b.append(" text ").append(s.textInput());
            }
            b.append(" in ").append(s.packageName());
            out.add(b.toString());
        }
        return out;
    }

    public JSONObject toJson() {
        try {
            return toJsonChecked();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private JSONObject toJsonChecked() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("version", JSON_VERSION);
        o.put("skillId", skillId);
        o.put("triggerPhrase", triggerPhrase);
        o.put("effectClass", effectClass.name());
        o.put("expectedEndMarker", expectedEndMarker);
        JSONArray pkgs = new JSONArray();
        for (String p : allowedPackages) {
            pkgs.put(p);
        }
        o.put("allowedPackages", pkgs);
        JSONObject defs = new JSONObject();
        for (Map.Entry<String, String> e : slotDefaults.entrySet()) {
            defs.put(e.getKey(), e.getValue());
        }
        o.put("slotDefaults", defs);
        JSONArray arr = new JSONArray();
        for (DemoStep s : steps) {
            arr.put(s.toJson());
        }
        o.put("steps", arr);
        return o;
    }

    /** Parses and fully re-validates a skill; throws {@link IllegalArgumentException} when invalid. */
    public static LearnedSkill fromJson(JSONObject o) {
        try {
            if (o.getInt("version") != JSON_VERSION) {
                throw new IllegalArgumentException("unsupported skill version");
            }
            Set<String> pkgs = new LinkedHashSet<>();
            JSONArray pa = o.getJSONArray("allowedPackages");
            for (int i = 0; i < pa.length(); i++) {
                pkgs.add(pa.getString(i));
            }
            Map<String, String> defs = new LinkedHashMap<>();
            JSONObject d = o.optJSONObject("slotDefaults");
            if (d != null) {
                Iterator<String> keys = d.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    defs.put(k, d.getString(k));
                }
            }
            JSONArray sa = o.getJSONArray("steps");
            if (sa.length() > DemonstrationRecorder.MAX_DEMO_STEPS) {
                throw new IllegalArgumentException("too many steps");
            }
            List<DemoStep> steps = new ArrayList<>();
            for (int i = 0; i < sa.length(); i++) {
                steps.add(DemoStep.fromJson(sa.getJSONObject(i)));
            }
            return new LearnedSkill(
                    o.getString("skillId"),
                    o.getString("triggerPhrase"),
                    steps,
                    pkgs,
                    EffectClass.valueOf(o.getString("effectClass")),
                    o.getString("expectedEndMarker"),
                    defs);
        } catch (JSONException e) {
            throw new IllegalArgumentException("malformed skill: " + e.getMessage(), e);
        }
    }
}
