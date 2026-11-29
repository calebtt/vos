package com.vos.actuator.sessionguard;

import com.vos.actuator.mode.AgentMode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Computer Control / VirtualAudioDevice probe policy (M4-AUD-10, #196, S-29/S-30, refs #4).
 *
 * <p>Decides whether VOS may route Computer Control audio through a virtual audio device, or must
 * fall back to the ordinary speaker path. Evaluation order (first match wins):
 *
 * <ol>
 *   <li>Quiet, Paused, or an unknown mode: {@link Status#REFUSED_MODE_RESTRICTED}.
 *   <li>An active voice call: {@link Status#REFUSED_IN_CALL}. VOS never injects audio into a call.
 *   <li>{@link OsTier#TIER_F} with the virtual device manager and the audio injection permission:
 *       {@link Status#AVAILABLE_VIRTUAL_AUDIO}.
 *   <li>Anything else: {@link Status#FALLBACK_SPEAKER_PATH} with an honest plain-language notice.
 * </ol>
 *
 * <p>Every result is audited. The policy holds no state and is safe to share across threads.
 */
public final class VirtualAudioProbePolicy {
    public static final String AUDIT_EVENT = "virtual_audio.probe";

    public static final String NOTICE_MODE_RESTRICTED =
            "VOS is in Quiet or Paused mode, so it won't play any Computer Control audio.";
    public static final String NOTICE_IN_CALL =
            "You're on a call, so VOS won't send any audio into it. It will wait until the call ends.";
    public static final String NOTICE_TIER_UNSUPPORTED =
            "Virtual audio routing isn't available on this version of Android, so VOS will play "
                    + "Computer Control sound through the phone's normal speaker path instead.";
    public static final String NOTICE_NO_VDM =
            "This device doesn't offer virtual audio routing, so VOS will play Computer Control "
                    + "sound through the phone's normal speaker path instead.";
    public static final String NOTICE_NO_PERMISSION =
            "VOS doesn't have permission to route audio to a virtual device, so it will play "
                    + "Computer Control sound through the phone's normal speaker path instead.";

    /** Platform capability tiers; only {@link #TIER_F} has VirtualAudioDevice support. */
    public enum OsTier {
        TIER_S,
        TIER_P,
        TIER_F
    }

    public enum Status {
        AVAILABLE_VIRTUAL_AUDIO,
        FALLBACK_SPEAKER_PATH,
        REFUSED_IN_CALL,
        REFUSED_MODE_RESTRICTED
    }

    public record ProbeInput(
            OsTier osTier,
            boolean virtualDeviceManagerAvailable,
            boolean audioInjectionPermissionGranted,
            String agentModeWire,
            boolean activeVoiceCall) {}

    /**
     * @param honestNotice plain-language explanation for the owner; {@code null} only when available
     */
    public record ProbeResult(
            Status status,
            boolean supportsComputerControlAudio,
            String honestNotice,
            Map<String, Object> auditFields) {
        public ProbeResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(auditFields, "auditFields");
            if (supportsComputerControlAudio != (status == Status.AVAILABLE_VIRTUAL_AUDIO)) {
                throw new IllegalArgumentException("only AVAILABLE_VIRTUAL_AUDIO supports Computer Control audio");
            }
            if (status != Status.AVAILABLE_VIRTUAL_AUDIO && (honestNotice == null || honestNotice.isBlank())) {
                throw new IllegalArgumentException("every non-available result needs an honest notice");
            }
            auditFields = Collections.unmodifiableMap(new LinkedHashMap<>(auditFields));
        }
    }

    private final Consumer<Map<String, Object>> audit;

    public VirtualAudioProbePolicy(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public ProbeResult evaluate(ProbeInput input) {
        Objects.requireNonNull(input, "input");
        AgentMode mode = AgentMode.fromWire(input.agentModeWire());
        if (mode != AgentMode.FULL) {
            return publish(input, mode, Status.REFUSED_MODE_RESTRICTED, NOTICE_MODE_RESTRICTED,
                    mode == null ? "unknown_mode" : mode.wireValue());
        }
        if (input.activeVoiceCall()) {
            return publish(input, mode, Status.REFUSED_IN_CALL, NOTICE_IN_CALL, "active_voice_call");
        }
        if (input.osTier() != OsTier.TIER_F) {
            return publish(input, mode, Status.FALLBACK_SPEAKER_PATH, NOTICE_TIER_UNSUPPORTED,
                    input.osTier() == null ? "unknown_tier" : "tier_unsupported");
        }
        if (!input.virtualDeviceManagerAvailable()) {
            return publish(input, mode, Status.FALLBACK_SPEAKER_PATH, NOTICE_NO_VDM, "no_virtual_device_manager");
        }
        if (!input.audioInjectionPermissionGranted()) {
            return publish(input, mode, Status.FALLBACK_SPEAKER_PATH, NOTICE_NO_PERMISSION,
                    "no_audio_injection_permission");
        }
        return publish(input, mode, Status.AVAILABLE_VIRTUAL_AUDIO, null, "available");
    }

    private ProbeResult publish(ProbeInput input, AgentMode mode, Status status, String notice, String reason) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("event", AUDIT_EVENT);
        fields.put("status", status.name());
        fields.put("reason", reason);
        fields.put("os_tier", input.osTier() == null ? "unknown" : input.osTier().name());
        fields.put("agent_mode", mode == null ? "unknown" : mode.wireValue());
        fields.put("vdm_available", input.virtualDeviceManagerAvailable());
        fields.put("audio_injection_permission", input.audioInjectionPermissionGranted());
        fields.put("active_voice_call", input.activeVoiceCall());
        fields.put("injects_into_call", false);
        ProbeResult result = new ProbeResult(status, status == Status.AVAILABLE_VIRTUAL_AUDIO, notice, fields);
        audit.accept(result.auditFields());
        return result;
    }
}
