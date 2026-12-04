package com.vos.actuator.mode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Actuator-owned mode controller for Full / Quiet / Paused (decision 20, Shell Contract row 24,
 * §5.6 mode gate, M2-MODE-01 #66/#70).
 *
 * <p>Core invariants enforced here:
 * <ul>
 *   <li>Persisted via {@link ModeStore} (device-protected storage in {@code OwnerSettings}) so the
 *       mode survives reboot and is honored before the first unlock.</li>
 *   <li><b>Direction rule:</b> tightening ({@code FULL -> QUIET -> PAUSED}) works from the lock
 *       screen for any direct owner action. Loosening ({@code PAUSED -> QUIET/FULL},
 *       {@code QUIET -> FULL}) requires an unlocked phone AND a direct owner action.</li>
 *   <li><b>Second stop press:</b> a second stop press within {@link #SECOND_STOP_WINDOW_MS} (3 s)
 *       of a stop enters {@link AgentMode#PAUSED}, even while locked.</li>
 *   <li><b>Adaptive, owner-decides:</b> noisy mic, repeated misrecognition, or busy calendar yield
 *       a non-binding {@link #suggestQuiet} notification only. Owner auto-quiet rules may only move
 *       {@code FULL -> QUIET}. Nothing ever auto-enters {@link AgentMode#FULL} or leaves
 *       {@link AgentMode#PAUSED}; session calls ({@link ModeSource#SESSION_TOOL}) and untrusted
 *       text ({@link ModeSource#UNTRUSTED_TEXT}) are always refused and audited.</li>
 *   <li><b>Quiet:</b> mic and wake-word released immediately, no VOS TTS except optional
 *       earbuds-only output when {@code quiet_headset_speech} is enabled and an allowlisted headset
 *       is connected; typed chat and text-card trusted path remain active.</li>
 *   <li><b>Paused:</b> zero listening, turns, tool dispatches, UI gestures/injection, proactive
 *       output, or session egress (every attempt is refused and audited as {@code PAUSED}). Owner
 *       alarms ring as plain alarms (no house voice), {@code timer.internal} is held and re-armed
 *       on resume (overdue ones fire once), and auto-revert timers still fire.</li>
 * </ul>
 */
public final class ModeController {
    /** Second stop press within 3 seconds enters PAUSED (decision 20). */
    public static final long SECOND_STOP_WINDOW_MS = 3_000L;

    /** Minimum noisy/misrecognition threshold before suggesting Quiet (adaptive hint only). */
    public static final int MISRECOGNITION_SUGGEST_THRESHOLD = 3;

    /** Persistence seam backed by device-protected {@code OwnerSettings} in production. */
    public interface ModeStore {
        /** Returns the persisted mode wire value (e.g., "full", "quiet", "paused"), or null if absent. */
        String readModeWire();

        /**
         * Persists {@code mode.wireValue()} atomically to device-protected storage.
         * Returns {@code null} on success, or an error detail string on failure (fails closed).
         */
        String writeModeWire(String modeWire, String sourceAuditName);
    }

    /** Side-effect hooks invoked by the controller when mode transitions or suggestions occur. */
    public interface Hooks {
        /** Release mic / AudioRecord and stop HotwordDetectionService (<=500 ms bar in M2-MODE-01). */
        void releaseMicAndStopHotword(AgentMode newMode);

        /** Stop any active voice/typed turns, gestures, or pending model calls when entering PAUSED. */
        void abortActiveWorkForPause(String sourceAuditName);

        /** Hold agent-internal timers ({@code timer.internal}) while PAUSED. */
        void holdInternalTimers();

        /** Re-arm held internal timers on leaving PAUSED (overdue ones fire once). */
        void releaseHeldInternalTimers();

        /** Show a non-binding Quiet suggestion notification (never changes mode automatically). */
        void notifyQuietSuggestion(QuietSuggestionReason reason, String detail);

        /**
         * Notified synchronously after an authorized mode transition is durably committed, so
         * actuator trust gates (e.g., {@code OriginGate}) stay in lockstep with the live mode.
         */
        default void onModeChanged(AgentMode from, AgentMode to, String sourceAuditName) { }

        Hooks NOOP = new Hooks() {
            @Override public void releaseMicAndStopHotword(AgentMode newMode) { }
            @Override public void abortActiveWorkForPause(String sourceAuditName) { }
            @Override public void holdInternalTimers() { }
            @Override public void releaseHeldInternalTimers() { }
            @Override public void notifyQuietSuggestion(QuietSuggestionReason reason, String detail) { }
        };
    }

    public enum QuietSuggestionReason {
        NOISY_MIC("noisy_mic"),
        REPEATED_MISRECOGNITION("repeated_misrecognition"),
        CALENDAR_BUSY("calendar_busy"),
        OWNER_RULE("owner_rule");

        public final String wire;

        QuietSuggestionReason(String wire) {
            this.wire = wire;
        }
    }

    public enum TimerKind {
        OWNER_ALARM,
        AGENT_INTERNAL,
        AUTO_REVERT
    }

    public enum TimerBehavior {
        /** Full normal firing (including house voice if applicable). */
        FIRE_NORMAL,
        /** Plain alarm/notification without house voice (Quiet/Paused owner alarms). */
        FIRE_PLAIN_ALARM,
        /** Held while PAUSED; re-armed on resume and overdue timers fire once. */
        HOLD_UNTIL_RESUME,
        /** Auto-revert timers (keep-awake, brightness boost, DND-for-an-hour) always fire. */
        FIRE_AUTO_REVERT
    }

    /** Immutable outcome of a {@link #requestModeChange} call. */
    public record TransitionResult(boolean allowed, AgentMode from, AgentMode to, String reason) {
        public static TransitionResult ok(AgentMode from, AgentMode to, String reason) {
            return new TransitionResult(true, from, to, reason);
        }

        public static TransitionResult refused(AgentMode current, AgentMode requested, String reason) {
            return new TransitionResult(false, current, requested, reason);
        }
    }

    private final ModeStore store;
    private final BooleanSupplier quietHeadsetSpeechEnabled;
    private final Hooks hooks;
    private final LongSupplier uptimeMs;
    private final Consumer<Map<String, Object>> audit;

    private AgentMode mode;
    private long lastStopPressMs = Long.MIN_VALUE;
    private int consecutiveMisrecognitions = 0;

    public ModeController(
            ModeStore store,
            BooleanSupplier quietHeadsetSpeechEnabled,
            Hooks hooks,
            LongSupplier uptimeMs,
            Consumer<Map<String, Object>> audit) {
        this.store = Objects.requireNonNull(store, "store");
        this.quietHeadsetSpeechEnabled = Objects.requireNonNull(quietHeadsetSpeechEnabled, "quietHeadsetSpeechEnabled");
        this.hooks = hooks == null ? Hooks.NOOP : hooks;
        this.uptimeMs = Objects.requireNonNull(uptimeMs, "uptimeMs");
        this.audit = Objects.requireNonNull(audit, "audit");

        AgentMode loaded = AgentMode.fromWire(store.readModeWire());
        this.mode = loaded != null ? loaded : AgentMode.FULL;
        // Enforce non-FULL side effects immediately on boot / process start (honored before first unlock).
        if (this.mode == AgentMode.QUIET) {
            this.hooks.releaseMicAndStopHotword(AgentMode.QUIET);
        } else if (this.mode == AgentMode.PAUSED) {
            this.hooks.releaseMicAndStopHotword(AgentMode.PAUSED);
            this.hooks.holdInternalTimers();
        }
    }

    public synchronized AgentMode mode() {
        return mode;
    }

    /**
     * Atomically delivers the current authoritative mode to {@code consumer} while holding this
     * controller's monitor so concurrent transitions cannot interleave or overwrite a newer mode
     * with a stale read.
     */
    public synchronized void syncCurrentModeTo(Consumer<AgentMode> consumer) {
        Objects.requireNonNull(consumer, "consumer").accept(mode);
    }

    public synchronized boolean isFull() {
        return mode == AgentMode.FULL;
    }

    public synchronized boolean isQuiet() {
        return mode == AgentMode.QUIET;
    }

    public synchronized boolean isPaused() {
        return mode == AgentMode.PAUSED;
    }

    /**
     * Requests a mode change from {@code source}.
     *
     * @param target requested destination mode
     * @param source origin of the request
     * @param deviceLocked whether the device keyguard is currently locked
     */
    public synchronized TransitionResult requestModeChange(AgentMode target, ModeSource source, boolean deviceLocked) {
        AgentMode current = this.mode;
        if (target == null) {
            auditRefusal(current, null, source, deviceLocked, "null_target");
            return TransitionResult.refused(current, null, "null_target");
        }
        if (source == null) {
            auditRefusal(current, target, null, deviceLocked, "null_source");
            return TransitionResult.refused(current, target, "null_source");
        }

        // Untrusted text and session tools can never change mode (never enter Full or leave Paused).
        if (source == ModeSource.UNTRUSTED_TEXT) {
            auditRefusal(current, target, source, deviceLocked, "untrusted_source");
            return TransitionResult.refused(current, target, "untrusted_source");
        }
        if (source == ModeSource.SESSION_TOOL) {
            auditRefusal(current, target, source, deviceLocked, "session_cannot_change_mode");
            return TransitionResult.refused(current, target, "session_cannot_change_mode");
        }

        // Owner auto-quiet rules may ONLY move FULL -> QUIET; never enter FULL or leave PAUSED.
        if (source == ModeSource.OWNER_AUTO_QUIET_RULE) {
            if (current == AgentMode.FULL && target == AgentMode.QUIET) {
                return applyTransition(current, target, source, deviceLocked);
            }
            String reason = current == AgentMode.PAUSED
                    ? "auto_rule_cannot_leave_paused"
                    : target == AgentMode.FULL
                            ? "auto_rule_cannot_enter_full"
                            : "auto_rule_quiet_from_full_only";
            auditRefusal(current, target, source, deviceLocked, reason);
            return TransitionResult.refused(current, target, reason);
        }

        // Second stop press may only enter PAUSED.
        if (source == ModeSource.SECOND_STOP_PRESS && target != AgentMode.PAUSED) {
            auditRefusal(current, target, source, deviceLocked, "second_stop_only_pauses");
            return TransitionResult.refused(current, target, "second_stop_only_pauses");
        }

        // Voice turn cannot be used to leave PAUSED (mic is off in PAUSED; any such call is forged/stale).
        if (source == ModeSource.OWNER_VOICE_TURN && current == AgentMode.PAUSED) {
            auditRefusal(current, target, source, deviceLocked, "voice_cannot_leave_paused");
            return TransitionResult.refused(current, target, "voice_cannot_leave_paused");
        }
        if (source == ModeSource.OWNER_VOICE_TURN && current == AgentMode.QUIET && target == AgentMode.FULL) {
            auditRefusal(current, target, source, deviceLocked, "voice_cannot_leave_quiet");
            return TransitionResult.refused(current, target, "voice_cannot_leave_quiet");
        }

        // No-op transition (already in target mode).
        if (current == target) {
            return TransitionResult.ok(current, target, "unchanged");
        }

        // Direction rule: loosening requires unlocked phone + direct owner action.
        if (target.isLessRestrictiveThan(current)) {
            if (!source.isOwnerDirectAction()) {
                auditRefusal(current, target, source, deviceLocked, "owner_action_required_to_loosen");
                return TransitionResult.refused(current, target, "owner_action_required_to_loosen");
            }
            if (deviceLocked) {
                auditRefusal(current, target, source, true, "locked_cannot_loosen");
                return TransitionResult.refused(current, target, "locked_cannot_loosen");
            }
        }

        return applyTransition(current, target, source, deviceLocked);
    }

    /**
     * Records a stop-shortcut / F2-chord press. The first press records the timestamp; a second
     * press within {@link #SECOND_STOP_WINDOW_MS} (3 s) transitions to {@link AgentMode#PAUSED}
     * (allowed even while locked).
     */
    public synchronized TransitionResult recordStopPress(boolean deviceLocked) {
        long now = uptimeMs.getAsLong();
        if (lastStopPressMs != Long.MIN_VALUE && now >= lastStopPressMs
                && (now - lastStopPressMs) <= SECOND_STOP_WINDOW_MS) {
            lastStopPressMs = Long.MIN_VALUE;
            return requestModeChange(AgentMode.PAUSED, ModeSource.SECOND_STOP_PRESS, deviceLocked);
        }
        lastStopPressMs = now;
        return TransitionResult.ok(mode, mode, "first_stop_recorded");
    }

    /**
     * Cycles the lock-screen-safe "VOS mode" Quick Settings tile:
     * <ul>
     *   <li>While unlocked: {@code FULL -> QUIET -> PAUSED -> FULL}.</li>
     *   <li>While locked: {@code FULL -> QUIET -> PAUSED}, and from {@code PAUSED} refuses
     *       loosening ({@code locked_cannot_loosen}).</li>
     * </ul>
     */
    public synchronized TransitionResult cycleFromQsTile(boolean deviceLocked) {
        AgentMode next = switch (mode) {
            case FULL -> AgentMode.QUIET;
            case QUIET -> AgentMode.PAUSED;
            case PAUSED -> AgentMode.FULL;
        };
        return requestModeChange(next, ModeSource.QS_TILE, deviceLocked);
    }

    /**
     * Emits a non-binding Quiet suggestion (noisy mic, repeated misrecognition, busy calendar).
     * Never modifies the current mode; ignored when already in {@link AgentMode#QUIET} or
     * {@link AgentMode#PAUSED}.
     */
    public synchronized boolean suggestQuiet(QuietSuggestionReason reason, String detail) {
        Objects.requireNonNull(reason, "reason");
        if (mode != AgentMode.FULL) {
            return false;
        }
        String safeDetail = clip(detail);
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "mode.quiet_suggested");
        line.put("reason", reason.wire);
        if (safeDetail != null) {
            line.put("detail", safeDetail);
        }
        audit.accept(line);
        hooks.notifyQuietSuggestion(reason, safeDetail == null ? "" : safeDetail);
        return true;
    }

    /**
     * Records a speech misrecognition in {@link AgentMode#FULL}. After
     * {@link #MISRECOGNITION_SUGGEST_THRESHOLD} consecutive misrecognitions, suggests Quiet once
     * without changing the mode.
     */
    public synchronized boolean recordMisrecognition(String detail) {
        if (mode != AgentMode.FULL) {
            consecutiveMisrecognitions = 0;
            return false;
        }
        consecutiveMisrecognitions++;
        if (consecutiveMisrecognitions >= MISRECOGNITION_SUGGEST_THRESHOLD) {
            consecutiveMisrecognitions = 0;
            return suggestQuiet(QuietSuggestionReason.REPEATED_MISRECOGNITION, detail);
        }
        return false;
    }

    /** Resets the consecutive misrecognition counter after a clean recognition. */
    public synchronized void recordCleanRecognition() {
        consecutiveMisrecognitions = 0;
    }

    // ---- Mode enforcement gates (§5.6, M2-MODE-01) ----

    /** Whether wake-word listening and microphone capture are permitted. */
    public synchronized boolean allowMicAndWakeWord() {
        return mode == AgentMode.FULL;
    }

    /**
     * Whether VOS may emit spoken TTS output.
     *
     * <ul>
     *   <li>{@link AgentMode#FULL}: always allowed.</li>
     *   <li>{@link AgentMode#QUIET}: only when {@code quiet_headset_speech} is enabled (default off)
     *       AND an allowlisted headset is connected.</li>
     *   <li>{@link AgentMode#PAUSED}: never allowed.</li>
     * </ul>
     */
    public synchronized boolean allowSpokenOutput(boolean allowlistedHeadsetConnected) {
        return switch (mode) {
            case FULL -> true;
            case QUIET -> allowlistedHeadsetConnected && quietHeadsetSpeechEnabled.getAsBoolean();
            case PAUSED -> false;
        };
    }

    /** Whether trusted-path announcements should render as actuator-drawn text cards. */
    public synchronized boolean useTextCardTrustedPath() {
        return mode == AgentMode.QUIET;
    }

    /** Whether a new typed turn may open; refuses and audits {@code PAUSED} when paused. */
    public synchronized boolean allowTypedTurn(String source) {
        if (mode == AgentMode.PAUSED) {
            auditPausedRefusal("typed_turn", source, null);
            return false;
        }
        return true;
    }

    /** Whether a fast or M2 tool may dispatch; refuses and audits {@code PAUSED} when paused. */
    public synchronized boolean allowToolDispatch(String toolName, String turnId) {
        if (mode == AgentMode.PAUSED) {
            auditPausedRefusal("tool_dispatch", toolName, turnId);
            return false;
        }
        return true;
    }

    /** Whether a UI gesture or text injection may execute; refuses and audits {@code PAUSED} when paused. */
    public synchronized boolean allowUiGesture(String actionKind, String turnId) {
        if (mode == AgentMode.PAUSED) {
            auditPausedRefusal("ui_gesture", actionKind, turnId);
            return false;
        }
        return true;
    }

    /** Whether session cloud/network egress may run; refuses and audits {@code PAUSED} when paused. */
    public synchronized boolean allowSessionEgress(String kind, String turnId) {
        if (mode == AgentMode.PAUSED) {
            auditPausedRefusal("session_egress", kind, turnId);
            return false;
        }
        return true;
    }

    /** Returns how a firing timer of {@code kind} behaves in the current mode (decision 20). */
    public synchronized TimerBehavior timerBehavior(TimerKind kind) {
        Objects.requireNonNull(kind, "kind");
        if (kind == TimerKind.AUTO_REVERT) {
            return TimerBehavior.FIRE_AUTO_REVERT;
        }
        if (kind == TimerKind.OWNER_ALARM) {
            return mode == AgentMode.FULL ? TimerBehavior.FIRE_NORMAL : TimerBehavior.FIRE_PLAIN_ALARM;
        }
        // AGENT_INTERNAL (timer.internal)
        return mode == AgentMode.PAUSED ? TimerBehavior.HOLD_UNTIL_RESUME : TimerBehavior.FIRE_NORMAL;
    }

    private TransitionResult applyTransition(
            AgentMode current, AgentMode target, ModeSource source, boolean deviceLocked) {
        String saveError = store.writeModeWire(target.wireValue(), source.auditName());
        if (saveError != null) {
            auditRefusal(current, target, source, deviceLocked, "persist_failed: " + clip(saveError));
            return TransitionResult.refused(current, target, "persist_failed");
        }
        this.mode = target;
        this.consecutiveMisrecognitions = 0;

        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "mode.changed");
        line.put("from", current.wireValue());
        line.put("to", target.wireValue());
        line.put("source", source.auditName());
        line.put("locked", deviceLocked);
        audit.accept(line);

        // Enforce immediate side effects after durable state commit.
        if (target == AgentMode.QUIET || target == AgentMode.PAUSED) {
            hooks.releaseMicAndStopHotword(target);
        }
        if (target == AgentMode.PAUSED) {
            hooks.abortActiveWorkForPause(source.auditName());
            hooks.holdInternalTimers();
        } else if (current == AgentMode.PAUSED) {
            hooks.releaseHeldInternalTimers();
        }
        hooks.onModeChanged(current, target, source.auditName());
        return TransitionResult.ok(current, target, "changed");
    }

    private void auditRefusal(
            AgentMode current, AgentMode requested, ModeSource source, boolean deviceLocked, String reason) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "mode.change_refused");
        line.put("current", current.wireValue());
        line.put("requested", requested == null ? "null" : requested.wireValue());
        line.put("source", source == null ? "null" : source.auditName());
        line.put("locked", deviceLocked);
        line.put("reason", reason);
        audit.accept(line);
    }

    private void auditPausedRefusal(String operation, String detail, String turnId) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "mode.paused_refused");
        line.put("mode", AgentMode.PAUSED.wireValue());
        line.put("verdict", "PAUSED");
        line.put("operation", operation);
        if (detail != null) {
            line.put("detail", clip(detail));
        }
        if (turnId != null) {
            line.put("turn_id", clip(turnId));
        }
        audit.accept(line);
    }

    private static String clip(String s) {
        if (s == null) {
            return null;
        }
        String clean = s.replaceAll("[\\r\\n\\t]+", " ").trim();
        return clean.length() > 120 ? clean.substring(0, 120) : clean;
    }
}
