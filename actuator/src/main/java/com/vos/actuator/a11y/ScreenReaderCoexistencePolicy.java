package com.vos.actuator.a11y;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Screen-reader coexistence and accessibility label hygiene policy (M6-A11Y-01 #220, refs #7).
 *
 * <p>Ensures screen-reader users (TalkBack, BrailleBack, or any touch-exploration service) receive
 * non-colliding voice turns, preserved accessibility focus, and properly labeled VOS UI surfaces:
 * <ul>
 *   <li><b>Speech de-confliction:</b> when a screen reader is actively speaking, non-urgent VOS
 *       announcements yield (defer) up to {@link #MAX_YIELD_WAIT_MS} instead of speaking over the
 *       screen reader; urgent safety / stop alerts still speak immediately.</li>
 *   <li><b>Focus preservation:</b> background or read-only VOS tasks never steal accessibility
 *       focus ({@code preserveFocus = true}), while visible state-changing / confirmation prompts
 *       emit explicit accessibility announcements.</li>
 *   <li><b>Label hygiene gate:</b> audits VOS-owned surface controls to catch missing labels or raw
 *       internal resource identifiers (e.g. {@code btn_confirm_1}) before shipping.</li>
 * </ul>
 */
public final class ScreenReaderCoexistencePolicy {
    /** Maximum time VOS yields for an in-flight TalkBack utterance before queuing/announcing. */
    public static final long MAX_YIELD_WAIT_MS = 2_500L;

    /** Raw resource-id style names that should never appear verbatim as user-facing labels. */
    private static final Pattern RAW_ID_LABEL = Pattern.compile("^[a-z]+(_[a-z0-9]+)+$");

    public enum UtterancePriority {
        /** Routine status, progress, or readouts: yield while screen reader is speaking. */
        ROUTINE,
        /** Confirmation prompts or owner-turn replies: wait briefly if screen reader is speaking. */
        INTERACTIVE,
        /** Emergency stop or safety warning: speak immediately without waiting. */
        URGENT_SAFETY
    }

    public enum SpeechAction {
        SPEAK_NOW,
        YIELD_AND_QUEUE,
        ANNOUNCE_VIA_ACCESSIBILITY
    }

    /** Snapshot of the device's accessibility / screen-reader state. */
    public record ScreenReaderState(
            boolean screenReaderEnabled,
            boolean touchExplorationEnabled,
            boolean screenReaderSpeaking,
            long speakingElapsedMs,
            String activeServiceId) { }

    /** Decision for one VOS speech or UI update event. */
    public record CoexistenceDecision(
            SpeechAction speechAction,
            boolean preserveFocus,
            boolean emitAccessibilityAnnouncement,
            long suggestedYieldMs,
            String reason) { }

    /** One VOS-owned UI element audited for screen-reader label hygiene. */
    public record VosSurfaceElement(
            String elementId,
            String role,
            String contentDescription,
            boolean clickable,
            String stateDescription) { }

    /** Result of auditing a VOS UI surface for M6-A11Y-01 label compliance. */
    public record LabelAuditReport(boolean passed, List<String> violations) {
        public LabelAuditReport {
            violations = List.copyOf(violations);
        }
    }

    private final Consumer<Map<String, Object>> audit;

    public ScreenReaderCoexistencePolicy(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Decides how VOS should deliver a spoken utterance or UI prompt without colliding with an
     * active screen reader.
     */
    public CoexistenceDecision evaluateSpeech(
            ScreenReaderState state,
            UtterancePriority priority,
            boolean modifiesVisibleUi) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(priority, "priority");

        if (!state.screenReaderEnabled()) {
            return record(state, priority, new CoexistenceDecision(
                    SpeechAction.SPEAK_NOW, false, false, 0L, "no_screen_reader"));
        }

        boolean preserveFocus = !modifiesVisibleUi;
        boolean announceUi = modifiesVisibleUi || priority == UtterancePriority.URGENT_SAFETY;

        if (priority == UtterancePriority.URGENT_SAFETY) {
            return record(state, priority, new CoexistenceDecision(
                    SpeechAction.SPEAK_NOW, preserveFocus, announceUi, 0L, "urgent_safety_override"));
        }

        if (state.screenReaderSpeaking()) {
            long elapsed = Math.max(0L, state.speakingElapsedMs());
            if (elapsed < MAX_YIELD_WAIT_MS) {
                long remaining = MAX_YIELD_WAIT_MS - elapsed;
                return record(state, priority, new CoexistenceDecision(
                        SpeechAction.YIELD_AND_QUEUE,
                        true,
                        false,
                        remaining,
                        "yield_for_screen_reader"));
            }
            // Past the bounded yield ceiling: route routine status via accessibility announcement
            // rather than talking over TalkBack with a second competing TTS stream.
            SpeechAction action = priority == UtterancePriority.ROUTINE
                    ? SpeechAction.ANNOUNCE_VIA_ACCESSIBILITY
                    : SpeechAction.SPEAK_NOW;
            return record(state, priority, new CoexistenceDecision(
                    action, preserveFocus, true, 0L, "yield_window_elapsed"));
        }

        return record(state, priority, new CoexistenceDecision(
                SpeechAction.SPEAK_NOW, preserveFocus, announceUi, 0L, "screen_reader_idle"));
    }

    /**
     * Audits a list of VOS-owned UI controls so every clickable/interactive surface has a clear,
     * human-readable label for screen-reader users.
     */
    public static LabelAuditReport auditSurfaceLabels(List<VosSurfaceElement> elements) {
        Objects.requireNonNull(elements, "elements");
        List<String> violations = new ArrayList<>();
        for (VosSurfaceElement el : elements) {
            if (el == null) {
                violations.add("null_element");
                continue;
            }
            String id = el.elementId() == null ? "<unnamed>" : el.elementId().trim();
            String desc = el.contentDescription() == null ? "" : el.contentDescription().trim();
            String role = el.role() == null ? "" : el.role().trim().toLowerCase(Locale.ROOT);
            if (el.clickable() && desc.isEmpty()) {
                violations.add(id + ":missing_content_description");
            } else if (!desc.isEmpty() && RAW_ID_LABEL.matcher(desc).matches()) {
                violations.add(id + ":raw_identifier_label:" + desc);
            }
            if (("switch".equals(role) || "checkbox".equals(role) || "toggle".equals(role))
                    && (el.stateDescription() == null || el.stateDescription().isBlank())) {
                violations.add(id + ":missing_state_description");
            }
        }
        return new LabelAuditReport(violations.isEmpty(), violations);
    }

    private CoexistenceDecision record(
            ScreenReaderState state, UtterancePriority priority, CoexistenceDecision decision) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("event", "a11y.coexistence");
        fields.put("screen_reader_enabled", state.screenReaderEnabled());
        fields.put("screen_reader_speaking", state.screenReaderSpeaking());
        fields.put("priority", priority.name());
        fields.put("speech_action", decision.speechAction().name());
        fields.put("preserve_focus", decision.preserveFocus());
        fields.put("emit_a11y_announcement", decision.emitAccessibilityAnnouncement());
        fields.put("suggested_yield_ms", decision.suggestedYieldMs());
        fields.put("reason", decision.reason());
        audit.accept(Collections.unmodifiableMap(fields));
        return decision;
    }
}
