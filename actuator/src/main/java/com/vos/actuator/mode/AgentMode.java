package com.vos.actuator.mode;

import java.util.Locale;

/**
 * Actuator-owned agent operating modes (decision 20, Shell Contract row 24, §5.6 mode gate).
 *
 * <p>Ordered strictly by restrictiveness: {@link #FULL} &lt; {@link #QUIET} &lt; {@link #PAUSED}.
 * Moving to a more restrictive mode works while locked; moving to a less restrictive mode always
 * requires an unlocked phone and an explicit owner action.
 */
public enum AgentMode {
    /** Voice, typed chat, tools, and spoken output active as normal (default). */
    FULL("full", 0),
    /** No wake word, no mic, no VOS speech (optional earbuds-only speech off by default); typed chat only. */
    QUIET("quiet", 1),
    /** No listening, turns, tools, gestures/injection, proactive output, or session egress; only Resume works. */
    PAUSED("paused", 2);

    private final String wireValue;
    private final int restrictiveness;

    AgentMode(String wireValue, int restrictiveness) {
        this.wireValue = wireValue;
        this.restrictiveness = restrictiveness;
    }

    /** Canonical value persisted in {@code OwnerSettings} ({@code agent_mode}). */
    public String wireValue() {
        return wireValue;
    }

    /** Monotonic restrictiveness rank ({@code 0 = FULL}, {@code 1 = QUIET}, {@code 2 = PAUSED}). */
    public int restrictiveness() {
        return restrictiveness;
    }

    public boolean isMoreRestrictiveThan(AgentMode other) {
        return other != null && this.restrictiveness > other.restrictiveness;
    }

    public boolean isLessRestrictiveThan(AgentMode other) {
        return other != null && this.restrictiveness < other.restrictiveness;
    }

    /**
     * Parses a wire value ({@code "full"}, {@code "quiet"}, {@code "paused"}). Returns {@code null}
     * for unknown or blank inputs so callers fail closed rather than silently entering {@link #FULL}.
     */
    public static AgentMode fromWire(String raw) {
        if (raw == null) {
            return null;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        for (AgentMode m : values()) {
            if (m.wireValue.equals(norm)) {
                return m;
            }
        }
        return null;
    }
}
