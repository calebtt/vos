package com.vos.actuator.locked;

import com.vos.actuator.mode.AgentMode;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Wake-word route and the gates in front of the microphone (decision 42, decision 43, decision 45,
 * M4-WAKE-01 #198, M4-BFU-01 #201, M4-ROLE-01 #255).
 *
 * <p>The microphone stays closed unless every gate passes, in this order:
 * <ol>
 *   <li>Agent mode is Full. Quiet and Paused, and any unknown mode, never open the mic.</li>
 *   <li>VOS holds {@code ROLE_ASSISTANT}. Otherwise the outcome is
 *       {@link WakeOutcome#NEEDS_SETUP_ASSISTANT_ROLE} with {@link #NEEDS_SETUP} (#255).</li>
 *   <li>Before the first unlock after boot, wake-word listening waits
 *       ({@link WakeOutcome#REFUSED_BFU_WAIT_UNLOCK}). An explicit hardware or Quick Settings
 *       summon is the only direct-boot path, and {@link #canOpenExplicitBfuSummon(String)} is true
 *       only in Full (#201).</li>
 *   <li>While locked, {@code wake_locked} must be on. While unlocked, {@code wake_word_after_unlock}
 *       must be on.</li>
 *   <li>The route is {@link WakeMicSetting#PHONE_MIC} unless the owner chose
 *       {@link WakeMicSetting#HEADSET_MIC} and that headset is connected. A disconnected choice
 *       falls back to the phone mic and is logged. Classic Bluetooth (HFP/SCO) attaches
 *       {@link #CLASSIC_BT_HELP_TEXT} only while that headset route is actually active.</li>
 * </ol>
 * Every decision logs the active route in {@code auditFields.wake_route}.
 */
public final class WakeRoutePolicy {
    /** Honest-stop code when the assistant role is not held (decision 45, P8, #255). */
    public static final String NEEDS_SETUP = "NEEDS_SETUP";

    /** Active route written on every decision, including refusals (the mic did not open). */
    public static final String ROUTE_NONE = "none";
    public static final String ROUTE_PHONE = "phone_mic";
    public static final String ROUTE_HEADSET = "headset_mic";

    public static final String AUDIT_EVENT = "wake_route";

    /**
     * Shown when listening actually uses a classic Bluetooth headset mic. HFP/SCO holds the headset
     * in call mode, so media on that headset drops to call quality for the listen.
     */
    public static final String CLASSIC_BT_HELP_TEXT =
            "Listening on a classic Bluetooth headset mic holds the headset in HFP/SCO, so music on that headset drops to call quality while VOS listens.";

    /** Which input feeds the wake-word detector. {@link #PHONE_MIC} is the default (decision 42). */
    public enum WakeMicSetting {
        PHONE_MIC(ROUTE_PHONE),
        HEADSET_MIC(ROUTE_HEADSET);

        private final String wire;

        WakeMicSetting(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        /** Owner-unset or unknown values use the phone mic. */
        public static WakeMicSetting defaultSetting() {
            return PHONE_MIC;
        }
    }

    public enum WakeOutcome {
        LISTEN_PHONE_MIC,
        LISTEN_HEADSET_MIC,
        REFUSED_MODE_QUIET_OR_PAUSED,
        REFUSED_WAKE_OFF,
        REFUSED_LOCKED_OFF,
        REFUSED_BFU_WAIT_UNLOCK,
        NEEDS_SETUP_ASSISTANT_ROLE
    }

    /**
     * @param agentModeWire        {@code full}, {@code quiet}, or {@code paused}
     * @param assistantRoleHeld    VOS currently holds {@code ROLE_ASSISTANT}
     * @param beforeFirstUnlock    direct-boot, credential-encrypted storage still locked
     * @param deviceLocked         keyguard is showing
     * @param wakeWordAfterUnlock  setting {@code wake_word_after_unlock}
     * @param wakeLocked           setting {@code wake_locked}
     * @param wakeMicSetting       {@code null} means {@link WakeMicSetting#PHONE_MIC}
     * @param headsetConnected     the configured headset input is present now
     * @param classicBtScoOnly     that headset is classic Bluetooth (HFP/SCO), not wired or LE Audio
     */
    public record WakeInput(
            String agentModeWire,
            boolean assistantRoleHeld,
            boolean beforeFirstUnlock,
            boolean deviceLocked,
            boolean wakeWordAfterUnlock,
            boolean wakeLocked,
            WakeMicSetting wakeMicSetting,
            boolean headsetConnected,
            boolean classicBtScoOnly) { }

    /**
     * @param activeRouteLabel  {@code phone_mic}, {@code headset_mic}, or {@code none}
     * @param classicBtHelpText {@link #CLASSIC_BT_HELP_TEXT} only while a classic-BT headset mic is
     *                          the active route; otherwise {@code null}
     * @param needsSetupCode    {@link #NEEDS_SETUP} only for {@link WakeOutcome#NEEDS_SETUP_ASSISTANT_ROLE}
     * @param auditFields       always contains {@code wake_route} and {@code mic_opens}
     */
    public record WakeDecision(
            WakeOutcome outcome,
            String activeRouteLabel,
            String classicBtHelpText,
            String needsSetupCode,
            Map<String, Object> auditFields) {
        public WakeDecision {
            if (outcome == null || activeRouteLabel == null || auditFields == null) {
                throw new IllegalArgumentException("incomplete wake decision");
            }
            boolean listening = outcome == WakeOutcome.LISTEN_PHONE_MIC || outcome == WakeOutcome.LISTEN_HEADSET_MIC;
            if (listening == ROUTE_NONE.equals(activeRouteLabel)) {
                throw new IllegalArgumentException("active route does not match the outcome");
            }
            if (outcome == WakeOutcome.LISTEN_PHONE_MIC && !ROUTE_PHONE.equals(activeRouteLabel)) {
                throw new IllegalArgumentException("phone listen must label phone_mic");
            }
            if (outcome == WakeOutcome.LISTEN_HEADSET_MIC && !ROUTE_HEADSET.equals(activeRouteLabel)) {
                throw new IllegalArgumentException("headset listen must label headset_mic");
            }
            if (!listening && !ROUTE_NONE.equals(activeRouteLabel)) {
                throw new IllegalArgumentException("a refusal has no active mic route");
            }
            if (outcome == WakeOutcome.NEEDS_SETUP_ASSISTANT_ROLE) {
                if (!NEEDS_SETUP.equals(needsSetupCode)) {
                    throw new IllegalArgumentException("missing assistant role must return NEEDS_SETUP");
                }
            } else if (needsSetupCode != null) {
                throw new IllegalArgumentException("needsSetupCode is only set for the assistant-role stop");
            }
            if (classicBtHelpText != null && outcome != WakeOutcome.LISTEN_HEADSET_MIC) {
                throw new IllegalArgumentException("classic-BT help is only attached on an active headset route");
            }
            if (classicBtHelpText != null && !CLASSIC_BT_HELP_TEXT.equals(classicBtHelpText)) {
                throw new IllegalArgumentException("classic-BT help text is fixed");
            }
            if (!activeRouteLabel.equals(auditFields.get("wake_route"))
                    || !Boolean.valueOf(listening).equals(auditFields.get("mic_opens"))) {
                throw new IllegalArgumentException("audit must log the active wake route and whether the mic opens");
            }
            auditFields = Collections.unmodifiableMap(new LinkedHashMap<>(auditFields));
        }

        public boolean micOpens() {
            return outcome == WakeOutcome.LISTEN_PHONE_MIC || outcome == WakeOutcome.LISTEN_HEADSET_MIC;
        }
    }

    private final Consumer<Map<String, Object>> audit;

    public WakeRoutePolicy(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Direct-boot explicit summon (hardware control or Quick Settings tile). True only for Full.
     * Quiet, Paused, blank, and unknown modes stay closed. This does not itself open the mic; the
     * caller still evaluates the summon with {@link #evaluate(WakeInput, boolean)}.
     */
    public static boolean canOpenExplicitBfuSummon(String agentModeWire) {
        return AgentMode.fromWire(agentModeWire) == AgentMode.FULL;
    }

    /** Wake-word hit. Before first unlock this always waits. */
    public WakeDecision evaluate(WakeInput input) {
        return evaluate(input, false);
    }

    /**
     * @param directSummon {@code true} for an explicit hardware or Quick Settings summon, which is
     *                     the only path that may proceed before the first unlock, and only in Full
     */
    public WakeDecision evaluate(WakeInput input, boolean directSummon) {
        Objects.requireNonNull(input, "input");
        AgentMode mode = AgentMode.fromWire(input.agentModeWire());
        if (mode != AgentMode.FULL) {
            String reason = mode == AgentMode.QUIET ? "quiet" : mode == AgentMode.PAUSED ? "paused" : "unknown_mode";
            return refuse(WakeOutcome.REFUSED_MODE_QUIET_OR_PAUSED, input, directSummon, reason, null);
        }
        if (!input.assistantRoleHeld()) {
            return refuse(WakeOutcome.NEEDS_SETUP_ASSISTANT_ROLE, input, directSummon, "assistant_role_not_held", NEEDS_SETUP);
        }
        if (input.beforeFirstUnlock()) {
            if (directSummon && canOpenExplicitBfuSummon(input.agentModeWire())) {
                return listen(input, true);
            }
            return refuse(WakeOutcome.REFUSED_BFU_WAIT_UNLOCK, input, directSummon, "before_first_unlock", null);
        }
        if (!directSummon) {
            if (input.deviceLocked() && !input.wakeLocked()) {
                return refuse(WakeOutcome.REFUSED_LOCKED_OFF, input, false, "wake_locked_off", null);
            }
            if (!input.deviceLocked() && !input.wakeWordAfterUnlock()) {
                return refuse(WakeOutcome.REFUSED_WAKE_OFF, input, false, "wake_word_after_unlock_off", null);
            }
        }
        return listen(input, directSummon);
    }

    private WakeDecision listen(WakeInput input, boolean directSummon) {
        WakeMicSetting configured = input.wakeMicSetting() == null
                ? WakeMicSetting.defaultSetting()
                : input.wakeMicSetting();
        boolean wantHeadset = configured == WakeMicSetting.HEADSET_MIC;
        boolean useHeadset = wantHeadset && input.headsetConnected();
        boolean fallback = wantHeadset && !input.headsetConnected();
        WakeOutcome outcome = useHeadset ? WakeOutcome.LISTEN_HEADSET_MIC : WakeOutcome.LISTEN_PHONE_MIC;
        String route = useHeadset ? ROUTE_HEADSET : ROUTE_PHONE;
        String help = useHeadset && input.classicBtScoOnly() ? CLASSIC_BT_HELP_TEXT : null;
        Map<String, Object> fields = base(input, directSummon, outcome, route, true);
        fields.put("configured_wake_mic", configured.wire());
        fields.put("fallback_to_phone_mic", fallback);
        fields.put("classic_bt_help", help != null);
        return publish(new WakeDecision(outcome, route, help, null, fields));
    }

    private WakeDecision refuse(
            WakeOutcome outcome, WakeInput input, boolean directSummon, String reason, String needsSetupCode) {
        Map<String, Object> fields = base(input, directSummon, outcome, ROUTE_NONE, false);
        fields.put("reason", reason);
        fields.put("fallback_to_phone_mic", false);
        fields.put("classic_bt_help", false);
        if (needsSetupCode != null) {
            fields.put("needs_setup", needsSetupCode);
        }
        return publish(new WakeDecision(outcome, ROUTE_NONE, null, needsSetupCode, fields));
    }

    private WakeDecision publish(WakeDecision decision) {
        audit.accept(decision.auditFields());
        return decision;
    }

    private static Map<String, Object> base(
            WakeInput input, boolean directSummon, WakeOutcome outcome, String route, boolean micOpens) {
        WakeMicSetting configured = input.wakeMicSetting() == null
                ? WakeMicSetting.defaultSetting()
                : input.wakeMicSetting();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("event", AUDIT_EVENT);
        fields.put("outcome", outcome.name());
        fields.put("wake_route", route);
        fields.put("mic_opens", micOpens);
        fields.put("agent_mode", input.agentModeWire() == null ? "" : input.agentModeWire());
        fields.put("assistant_role_held", input.assistantRoleHeld());
        fields.put("before_first_unlock", input.beforeFirstUnlock());
        fields.put("device_locked", input.deviceLocked());
        fields.put("direct_summon", directSummon);
        fields.put("configured_wake_mic", configured.wire());
        fields.put("headset_connected", input.headsetConnected());
        fields.put("classic_bt_sco_only", input.classicBtScoOnly());
        return fields;
    }
}
