package com.vos.actuator.teach;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One semantic step of an owner's live UI demonstration (M3-TEACH-01, decision 44, #251, #252).
 *
 * <p>Steps are semantic, not coordinates: {@code semanticTarget} names the control the owner touched
 * (a role/label/resource id the runner re-resolves on replay), and {@code screenMarker} names the
 * screen the step happened on.
 *
 * <p>{@code textInput} is a <em>template</em>: it may contain parameter slot tokens of the form
 * {@code <SLOT:name>} that {@link SkillReplayEngine} substitutes at replay time. A step whose
 * {@code requiresRuntimeInput} is {@code true} (for example a stripped secret) can never replay from a
 * stored value: the owner must supply it at runtime, or the replay stops.
 */
public record DemoStep(
        int stepIndex,
        String packageName,
        ActionKind actionKind,
        String semanticTarget,
        String textInput,
        boolean sensitiveField,
        String screenMarker,
        boolean requiresRuntimeInput) {

    /** Bounded set of semantic actions a demonstration may contain. */
    public enum ActionKind { TAP, TYPE, SCROLL, BACK, WAIT }

    /** Slot token prefix; a token is {@code <SLOT:name>} with {@code name} matching {@link #SLOT_NAME}. */
    public static final String SLOT_PREFIX = "<SLOT:";
    /** Slot names: lower-case identifier, 1–32 characters. */
    public static final Pattern SLOT_NAME = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    private static final Pattern SLOT_TOKEN = Pattern.compile("<SLOT:([a-z][a-z0-9_]{0,31})>");

    public DemoStep {
        if (stepIndex < 0) {
            throw new IllegalArgumentException("stepIndex must be >= 0");
        }
        if (packageName == null || packageName.isBlank()) {
            throw new IllegalArgumentException("packageName required");
        }
        Objects.requireNonNull(actionKind, "actionKind");
        semanticTarget = semanticTarget == null ? "" : semanticTarget;
        screenMarker = screenMarker == null ? "" : screenMarker;
        if (actionKind != ActionKind.TYPE) {
            textInput = null; // only TYPE steps carry text
        }
    }

    /** Builds the token for {@code slotName}. */
    public static String slotToken(String slotName) {
        if (slotName == null || !SLOT_NAME.matcher(slotName).matches()) {
            throw new IllegalArgumentException("invalid slot name");
        }
        return SLOT_PREFIX + slotName + ">";
    }

    /** Slot names referenced by {@code text}, in order of first appearance. */
    public static Set<String> slotsIn(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null) {
            return out;
        }
        Matcher m = SLOT_TOKEN.matcher(text);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    /** {@link #textInput} with every slot token removed: the literal text that was actually stored. */
    public static String literalPart(String text) {
        return text == null ? "" : SLOT_TOKEN.matcher(text).replaceAll(" ");
    }

    /** Slot names referenced by this step's text template. */
    public Set<String> slotNames() {
        return slotsIn(textInput);
    }

    /** Pattern of slot tokens, for single-pass substitution. */
    static Pattern slotTokenPattern() {
        return SLOT_TOKEN;
    }

    JSONObject toJson() {
        try {
            return toJsonChecked();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private JSONObject toJsonChecked() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("stepIndex", stepIndex);
        o.put("packageName", packageName);
        o.put("actionKind", actionKind.name());
        o.put("semanticTarget", semanticTarget);
        if (textInput != null) {
            o.put("textInput", textInput);
        }
        o.put("sensitiveField", sensitiveField);
        o.put("screenMarker", screenMarker);
        o.put("requiresRuntimeInput", requiresRuntimeInput);
        return o;
    }

    static DemoStep fromJson(JSONObject o) {
        try {
            return new DemoStep(
                    o.getInt("stepIndex"),
                    o.getString("packageName"),
                    ActionKind.valueOf(o.getString("actionKind")),
                    o.optString("semanticTarget", ""),
                    o.has("textInput") && !o.isNull("textInput") ? o.getString("textInput") : null,
                    o.optBoolean("sensitiveField", false),
                    o.optString("screenMarker", ""),
                    o.optBoolean("requiresRuntimeInput", false));
        } catch (JSONException e) {
            throw new IllegalArgumentException("malformed step: " + e.getMessage(), e);
        }
    }
}
