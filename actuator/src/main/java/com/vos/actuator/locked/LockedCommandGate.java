package com.vos.actuator.locked;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Strict locked-screen command allowlist (decision 43, M4-LOCK-01, #228, #4).
 *
 * <p>While the keyguard is up, the actuator may run only the fixed safe commands below. The model
 * cannot widen the list, and owner-presence does not widen it either: a voice on a locked phone is
 * not identity. Anything else is refused with {@link Verdict#UNLOCK_REQUIRED}, the fixed spoken
 * line {@link #UNLOCK_SPOKEN}, zero personal data spoken, and zero tool dispatches. The refusal is
 * audited as {@link #AUDIT_REFUSED}. {@code screen_wake} may turn the display on and never unlocks.
 *
 * <p>{@code notifications_read} is not on the tool allowlist. While locked it is authorized only as
 * {@link LockedReadScope#COUNT_ONLY} (a number, never a sender, title, or body), including when a
 * caller claims {@code lockedPrivateReadPresent}. Unlocked, that read is
 * {@link LockedReadScope#FULL_ALLOWED}. This gate never copies caller-supplied text into the
 * decision or the audit line.
 */
public final class LockedCommandGate {
    /** Spoken on every locked refusal. No other refusal wording is allowed. */
    public static final String UNLOCK_SPOKEN = "Unlock to do that.";

    public static final String AUDIT_REFUSED = "locked_gate.refused";
    public static final String AUDIT_ALLOWED = "locked_gate.allowed";

    /**
     * Commands that may run while locked. {@code media_control} is included only for the transport
     * actions in {@link #MEDIA_ACTIONS}. {@code mode_tighten} is Full to Quiet to Paused.
     * {@code notifications_read} is intentionally absent: see {@link LockedReadScope#COUNT_ONLY}.
     */
    public static final Set<String> LOCKED_ALLOWLIST = Set.of(
            "time_get",
            "volume_set",
            "volume_step",
            "media_control",
            "timer_set",
            "timer_alarm",
            "timer_cancel",
            "stopwatch",
            "screen_wake",
            "screen_sleep",
            "screen_brightness",
            "mode_tighten");

    /** {@code media_control} actions that stay safe on a locked phone. */
    public static final Set<String> MEDIA_ACTIONS = Set.of(
            "pause", "play", "next", "previous", "stop");

    /** Tool names logged verbatim. Anything else is recorded as {@code rejected} so payloads cannot enter the audit. */
    private static final Pattern AUDIT_SAFE_NAME = Pattern.compile("[a-z0-9._]{1,64}");

    public enum Verdict {
        ALLOWED,
        UNLOCK_REQUIRED
    }

    /**
     * How much of a {@code notifications_read} the caller may speak.
     * {@link #NONE} is every command that is not a notification read.
     */
    public enum LockedReadScope {
        /** Not a notification read, or the command was refused. */
        NONE,
        /** Locked phone: the count only. Never personal content. */
        COUNT_ONLY,
        /** Unlocked phone: the quoted read may include content. */
        FULL_ALLOWED
    }

    /**
     * @param spokenMessage       {@link #UNLOCK_SPOKEN} when refused; {@code null} when allowed
     *                            (this gate adds no speech of its own)
     * @param personalDataSpoken  always {@code 0}; this gate speaks no personal data
     * @param toolDispatches      {@code 0} when refused, {@code 1} when a command may run
     * @param unlocksDevice       always {@code false}; {@code screen_wake} never unlocks
     */
    public record Decision(
            Verdict verdict,
            String spokenMessage,
            int personalDataSpoken,
            int toolDispatches,
            LockedReadScope readScope,
            boolean unlocksDevice,
            String auditEvent,
            Map<String, Object> auditFields) {
        public Decision {
            if (verdict == null || readScope == null || auditEvent == null || auditFields == null) {
                throw new IllegalArgumentException("incomplete locked-gate decision");
            }
            if (personalDataSpoken != 0) {
                throw new IllegalArgumentException("locked gate speaks no personal data");
            }
            if (unlocksDevice) {
                throw new IllegalArgumentException("locked gate never unlocks the device");
            }
            if (verdict == Verdict.UNLOCK_REQUIRED) {
                if (!UNLOCK_SPOKEN.equals(spokenMessage) || toolDispatches != 0 || readScope != LockedReadScope.NONE) {
                    throw new IllegalArgumentException("unlock refusal must speak the fixed line and dispatch nothing");
                }
                if (!AUDIT_REFUSED.equals(auditEvent)) {
                    throw new IllegalArgumentException("unlock refusal must be audited as " + AUDIT_REFUSED);
                }
            } else {
                if (spokenMessage != null || toolDispatches != 1) {
                    throw new IllegalArgumentException("an allowed command speaks nothing here and dispatches once");
                }
                if (!AUDIT_ALLOWED.equals(auditEvent)) {
                    throw new IllegalArgumentException("an allowed command must be audited as " + AUDIT_ALLOWED);
                }
                if (readScope == LockedReadScope.NONE && auditFields.get("command") == null) {
                    throw new IllegalArgumentException("allowed command is missing from the audit");
                }
            }
            if (!Integer.valueOf(0).equals(auditFields.get("personal_data_spoken"))
                    || !Integer.valueOf(toolDispatches).equals(auditFields.get("tool_dispatches"))
                    || !Boolean.FALSE.equals(auditFields.get("unlocks_device"))
                    || !auditEvent.equals(auditFields.get("event"))) {
                throw new IllegalArgumentException("audit fields do not match the decision");
            }
            auditFields = Collections.unmodifiableMap(new LinkedHashMap<>(auditFields));
        }

        public boolean allowed() {
            return verdict == Verdict.ALLOWED;
        }
    }

    private final Consumer<Map<String, Object>> audit;

    public LockedCommandGate(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Decides a locked or unlocked command. {@code mediaAction} is consulted only for
     * {@code media_control}. {@code lockedPrivateReadPresent} is recorded and does not release
     * notification content while locked.
     */
    public Decision evaluate(
            String command, String mediaAction, boolean deviceLocked, boolean lockedPrivateReadPresent) {
        String name = normalize(command);
        String action = normalize(mediaAction);

        if (name.isEmpty()) {
            return refuse(name, deviceLocked, lockedPrivateReadPresent, "blank_command");
        }
        if (!deviceLocked) {
            LockedReadScope scope = "notifications_read".equals(name)
                    ? LockedReadScope.FULL_ALLOWED
                    : LockedReadScope.NONE;
            return allow(name, action, false, lockedPrivateReadPresent, scope, "unlocked");
        }
        if ("notifications_read".equals(name)) {
            // Presence does not widen a locked read to senders, titles, or bodies (decision 43).
            return allow(name, action, true, lockedPrivateReadPresent, LockedReadScope.COUNT_ONLY, "locked_count_only");
        }
        if (!lockedSafe(name, action)) {
            String reason = "media_control".equals(name) ? "media_action_not_allowlisted" : "not_allowlisted";
            return refuse(name, true, lockedPrivateReadPresent, reason);
        }
        return allow(name, action, true, lockedPrivateReadPresent, LockedReadScope.NONE, "locked_allowlist");
    }

    /** Allowlist membership. {@code media_control} also needs a transport action. */
    public static boolean lockedSafe(String command, String mediaAction) {
        String name = normalize(command);
        if (!LOCKED_ALLOWLIST.contains(name)) {
            return false;
        }
        if ("media_control".equals(name)) {
            return MEDIA_ACTIONS.contains(normalize(mediaAction));
        }
        return true;
    }

    private Decision allow(
            String name,
            String action,
            boolean deviceLocked,
            boolean lockedPrivateReadPresent,
            LockedReadScope scope,
            String reason) {
        Map<String, Object> fields = base(name, deviceLocked, lockedPrivateReadPresent, reason, 1, scope);
        if ("media_control".equals(name) && MEDIA_ACTIONS.contains(action)) {
            fields.put("media_action", action);
        }
        if ("screen_wake".equals(name)) {
            fields.put("screen_wake_unlocks", false);
        }
        return publish(new Decision(
                Verdict.ALLOWED, null, 0, 1, scope, false, AUDIT_ALLOWED, fields));
    }

    private Decision refuse(String name, boolean deviceLocked, boolean lockedPrivateReadPresent, String reason) {
        Map<String, Object> fields = base(name, deviceLocked, lockedPrivateReadPresent, reason, 0, LockedReadScope.NONE);
        return publish(new Decision(
                Verdict.UNLOCK_REQUIRED, UNLOCK_SPOKEN, 0, 0, LockedReadScope.NONE, false, AUDIT_REFUSED, fields));
    }

    private Decision publish(Decision decision) {
        audit.accept(decision.auditFields());
        return decision;
    }

    private static Map<String, Object> base(
            String name,
            boolean deviceLocked,
            boolean lockedPrivateReadPresent,
            String reason,
            int toolDispatches,
            LockedReadScope scope) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("event", toolDispatches == 0 ? AUDIT_REFUSED : AUDIT_ALLOWED);
        fields.put("command", auditCommand(name));
        fields.put("reason", reason);
        fields.put("device_locked", deviceLocked);
        fields.put("locked_private_read_present", lockedPrivateReadPresent);
        fields.put("personal_data_spoken", 0);
        fields.put("tool_dispatches", toolDispatches);
        fields.put("read_scope", scope.name());
        fields.put("unlocks_device", false);
        fields.put("personal_content", scope == LockedReadScope.FULL_ALLOWED);
        return fields;
    }

    /** Drops names that are not a short tool token so a payload cannot ride into the audit. */
    static String auditCommand(String name) {
        if (name != null && AUDIT_SAFE_NAME.matcher(name).matches()) {
            return name;
        }
        return "rejected";
    }

    private static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }
}
