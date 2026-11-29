package com.vos.actuator.wake;

import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.wake.WakeSettingsSchema.WakeSettings;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Acoustic echo cancellation on the wake-word stream while media or navigation plays
 * (M4-WAKE-02 #199, S-34).
 *
 * <p>Rules, in order:
 * <ol>
 *   <li>Agent mode not Full (Quiet, Paused, blank, unknown): {@link Status#STREAM_CLOSED}.</li>
 *   <li>{@code wake_stream_aec} on and hardware AEC present: {@link Status#AEC_HARDWARE_ACTIVE}.</li>
 *   <li>{@code wake_stream_aec} on, no hardware AEC: {@link Status#AEC_SOFTWARE_FALLBACK}, with a
 *       note saying hardware AEC is absent.</li>
 *   <li>{@code wake_stream_aec} off while media or navigation plays:
 *       {@link Status#AEC_DISABLED_USER_OVERRIDE}, with a false-reject and echo warning.</li>
 *   <li>{@code wake_stream_aec} off and nothing playing: {@link Status#AEC_DISABLED_IDLE}.</li>
 * </ol>
 * Every evaluation writes one {@value #AUDIT_EVENT} audit line.
 */
public final class WakeAecController {
    public static final String AUDIT_EVENT = "wake.aec_config";

    public static final String NOTE_STREAM_CLOSED =
            "Wake stream is closed outside Full mode, so no echo cancellation is configured.";
    public static final String NOTE_HARDWARE =
            "Hardware echo cancellation is active on the wake stream.";
    public static final String NOTE_SOFTWARE_FALLBACK =
            "This phone has no hardware echo cancellation, so VOS uses a software fallback on the wake stream. It is less effective, and wake-word accuracy may drop while media or navigation plays.";
    public static final String NOTE_USER_OVERRIDE =
            "Echo cancellation on the wake stream is off while media or navigation plays. The wake word may be missed, or playback audio may trigger it.";
    public static final String NOTE_IDLE =
            "Echo cancellation on the wake stream is off. Nothing is playing right now.";

    public enum Status {
        STREAM_CLOSED,
        AEC_HARDWARE_ACTIVE,
        AEC_SOFTWARE_FALLBACK,
        AEC_DISABLED_USER_OVERRIDE,
        AEC_DISABLED_IDLE
    }

    /**
     * @param settings             null means {@link WakeSettings#defaults()}
     * @param agentModeWire        {@code full}, {@code quiet}, or {@code paused}
     */
    public record AecInput(
            WakeSettings settings,
            boolean mediaOrNavPlaying,
            boolean hardwareAecAvailable,
            boolean bluetoothScoActive,
            String agentModeWire) { }

    public record AecDecision(Status status, boolean aecEnabled, String note, Map<String, Object> auditFields) {
        public AecDecision {
            if (status == null || note == null || auditFields == null) {
                throw new IllegalArgumentException("incomplete AEC decision");
            }
            boolean shouldEnable = status == Status.AEC_HARDWARE_ACTIVE || status == Status.AEC_SOFTWARE_FALLBACK;
            if (aecEnabled != shouldEnable) {
                throw new IllegalArgumentException("aecEnabled does not match status " + status);
            }
            auditFields = Collections.unmodifiableMap(new LinkedHashMap<>(auditFields));
        }

        public boolean streamOpen() {
            return status != Status.STREAM_CLOSED;
        }
    }

    private final Consumer<Map<String, Object>> audit;

    public WakeAecController(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public AecDecision evaluate(AecInput input) {
        Objects.requireNonNull(input, "input");
        WakeSettings settings = input.settings() == null ? WakeSettings.defaults() : input.settings();
        AgentMode mode = AgentMode.fromWire(input.agentModeWire());

        Status status;
        String note;
        if (mode != AgentMode.FULL) {
            status = Status.STREAM_CLOSED;
            note = NOTE_STREAM_CLOSED;
        } else if (settings.wakeStreamAec()) {
            if (input.hardwareAecAvailable()) {
                status = Status.AEC_HARDWARE_ACTIVE;
                note = NOTE_HARDWARE;
            } else {
                status = Status.AEC_SOFTWARE_FALLBACK;
                note = NOTE_SOFTWARE_FALLBACK;
            }
        } else if (input.mediaOrNavPlaying()) {
            status = Status.AEC_DISABLED_USER_OVERRIDE;
            note = NOTE_USER_OVERRIDE;
        } else {
            status = Status.AEC_DISABLED_IDLE;
            note = NOTE_IDLE;
        }
        boolean enabled = status == Status.AEC_HARDWARE_ACTIVE || status == Status.AEC_SOFTWARE_FALLBACK;

        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("event", AUDIT_EVENT);
        fields.put("status", status.name());
        fields.put("aec_enabled", enabled);
        fields.put("agent_mode", input.agentModeWire() == null ? "" : input.agentModeWire());
        fields.put("mode_recognized", mode != null);
        fields.put("settings_defaulted", input.settings() == null);
        fields.put("wake_stream_aec", settings.wakeStreamAec());
        fields.put("media_or_nav_playing", input.mediaOrNavPlaying());
        fields.put("hardware_aec_available", input.hardwareAecAvailable());
        fields.put("bluetooth_sco_active", input.bluetoothScoActive());
        fields.put("wake_mic_source", settings.wakeMicSource().wire());

        AecDecision decision = new AecDecision(status, enabled, note, fields);
        audit.accept(decision.auditFields());
        return decision;
    }
}
