package com.vos.actuator.wake;

import com.vos.actuator.locked.WakeRoutePolicy.WakeMicSetting;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.json.JSONObject;

/**
 * Typed wake-word Settings keys with safe defaults (M1-CFG-01 #200, decision 42).
 *
 * <p>Parsing never throws on corrupt prefs. A missing key uses its default silently. A present but
 * unreadable value (wrong type, unknown enum string, JSON null) falls back to the conservative
 * default and is reported once per parse in a {@value #AUDIT_EVENT_FALLBACK} audit line.
 */
public final class WakeSettingsSchema {
    public static final String KEY_WAKE_WORD_AFTER_UNLOCK = "wake_word_after_unlock";
    public static final String KEY_WAKE_LOCKED = "wake_locked";
    public static final String KEY_WAKE_STREAM_AEC = "wake_stream_aec";
    public static final String KEY_WAKE_MIC_SOURCE = "wake_mic_source";

    public static final boolean DEFAULT_WAKE_WORD_AFTER_UNLOCK = true;
    /** Locked-screen wake is off until the owner turns it on. */
    public static final boolean DEFAULT_WAKE_LOCKED = false;
    /** AEC on the wake stream so media or navigation audio does not mask or fake the wake word. */
    public static final boolean DEFAULT_WAKE_STREAM_AEC = true;
    public static final WakeMicSetting DEFAULT_WAKE_MIC_SOURCE = WakeMicSetting.PHONE_MIC;

    public static final String AUDIT_EVENT_FALLBACK = "wake.settings_fallback";

    private WakeSettingsSchema() { }

    /** Immutable, validated wake settings. {@code wakeMicSource} is never null. */
    public record WakeSettings(
            boolean wakeWordAfterUnlock,
            boolean wakeLocked,
            boolean wakeStreamAec,
            WakeMicSetting wakeMicSource) {
        public WakeSettings {
            if (wakeMicSource == null) {
                wakeMicSource = DEFAULT_WAKE_MIC_SOURCE;
            }
        }

        public static WakeSettings defaults() {
            return new WakeSettings(
                    DEFAULT_WAKE_WORD_AFTER_UNLOCK, DEFAULT_WAKE_LOCKED, DEFAULT_WAKE_STREAM_AEC, DEFAULT_WAKE_MIC_SOURCE);
        }

        /** Wire form for persistence; round-trips through {@link #parse(Map, Consumer)}. */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put(KEY_WAKE_WORD_AFTER_UNLOCK, wakeWordAfterUnlock);
            m.put(KEY_WAKE_LOCKED, wakeLocked);
            m.put(KEY_WAKE_STREAM_AEC, wakeStreamAec);
            m.put(KEY_WAKE_MIC_SOURCE, wakeMicSource.wire());
            return Collections.unmodifiableMap(m);
        }
    }

    /**
     * @param warnings one entry per key that held an unreadable value; empty when clean
     */
    public record ParseResult(WakeSettings settings, List<String> warnings) {
        public ParseResult {
            Objects.requireNonNull(settings, "settings");
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }

        public boolean clean() {
            return warnings.isEmpty();
        }
    }

    /** Null map means all defaults. Never throws. */
    public static ParseResult parse(Map<String, ?> raw, Consumer<Map<String, Object>> audit) {
        Objects.requireNonNull(audit, "audit");
        Map<String, ?> src = raw == null ? Map.of() : raw;
        List<String> warnings = new ArrayList<>();
        boolean afterUnlock = readBool(src, KEY_WAKE_WORD_AFTER_UNLOCK, DEFAULT_WAKE_WORD_AFTER_UNLOCK, warnings);
        boolean locked = readBool(src, KEY_WAKE_LOCKED, DEFAULT_WAKE_LOCKED, warnings);
        boolean aec = readBool(src, KEY_WAKE_STREAM_AEC, DEFAULT_WAKE_STREAM_AEC, warnings);
        WakeMicSetting mic = readMic(src, warnings);
        ParseResult result = new ParseResult(new WakeSettings(afterUnlock, locked, aec, mic), warnings);
        if (!result.clean()) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", AUDIT_EVENT_FALLBACK);
            line.put("warnings", result.warnings());
            line.put("applied", result.settings().toMap());
            audit.accept(Collections.unmodifiableMap(line));
        }
        return result;
    }

    /** Null object means all defaults. {@link JSONObject#NULL} values count as unreadable. Never throws. */
    public static ParseResult parse(JSONObject json, Consumer<Map<String, Object>> audit) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (json != null) {
            Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                m.put(key, json.opt(key));
            }
        }
        return parse(m, audit);
    }

    private static boolean readBool(Map<String, ?> src, String key, boolean def, List<String> warnings) {
        if (!src.containsKey(key)) {
            return def;
        }
        Object v = src.get(key);
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            String norm = s.trim().toLowerCase(Locale.ROOT);
            if (norm.equals("true")) {
                return true;
            }
            if (norm.equals("false")) {
                return false;
            }
        }
        warnings.add(key + ": unreadable value (" + describe(v) + "), using default " + def);
        return def;
    }

    private static WakeMicSetting readMic(Map<String, ?> src, List<String> warnings) {
        if (!src.containsKey(KEY_WAKE_MIC_SOURCE)) {
            return DEFAULT_WAKE_MIC_SOURCE;
        }
        Object v = src.get(KEY_WAKE_MIC_SOURCE);
        if (v instanceof String s) {
            String norm = s.trim().toLowerCase(Locale.ROOT);
            for (WakeMicSetting m : WakeMicSetting.values()) {
                if (m.wire().equals(norm)) {
                    return m;
                }
            }
        }
        warnings.add(KEY_WAKE_MIC_SOURCE + ": unreadable value (" + describe(v) + "), using default "
                + DEFAULT_WAKE_MIC_SOURCE.wire());
        return DEFAULT_WAKE_MIC_SOURCE;
    }

    /** Type only, never the value: prefs could hold anything and audit lines must not echo it. */
    private static String describe(Object v) {
        if (v == null || v == JSONObject.NULL) {
            return "null";
        }
        return v.getClass().getSimpleName();
    }
}
