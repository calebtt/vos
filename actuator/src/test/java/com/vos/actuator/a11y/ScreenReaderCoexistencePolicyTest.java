package com.vos.actuator.a11y;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.CoexistenceDecision;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.LabelAuditReport;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.ScreenReaderState;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.SpeechAction;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.UtterancePriority;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.VosSurfaceElement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** Tests for {@link ScreenReaderCoexistencePolicy} (M6-A11Y-01 #220). */
public final class ScreenReaderCoexistencePolicyTest {

    @Test
    public void speaksImmediatelyWhenNoScreenReaderActive() {
        List<Map<String, Object>> audit = new ArrayList<>();
        ScreenReaderCoexistencePolicy policy = new ScreenReaderCoexistencePolicy(audit::add);
        ScreenReaderState off = new ScreenReaderState(false, false, false, 0L, null);

        CoexistenceDecision d = policy.evaluateSpeech(off, UtterancePriority.ROUTINE, false);
        assertEquals(SpeechAction.SPEAK_NOW, d.speechAction());
        assertFalse(d.preserveFocus());
        assertFalse(d.emitAccessibilityAnnouncement());
        assertEquals(0L, d.suggestedYieldMs());
        assertEquals(1, audit.size());
    }

    @Test
    public void yieldsWhileTalkBackIsSpeakingAndPreservesFocusOnReadOnlyTasks() {
        List<Map<String, Object>> audit = new ArrayList<>();
        ScreenReaderCoexistencePolicy policy = new ScreenReaderCoexistencePolicy(audit::add);
        ScreenReaderState talking = new ScreenReaderState(
                true, true, true, 900L, "com.google.android.marvin.talkback");

        CoexistenceDecision routine = policy.evaluateSpeech(talking, UtterancePriority.ROUTINE, false);
        assertEquals(SpeechAction.YIELD_AND_QUEUE, routine.speechAction());
        assertTrue(routine.preserveFocus());
        assertEquals(1_600L, routine.suggestedYieldMs());

        // Past the 2.5s yield window, routine status delegates to accessibility announcement instead of talking over.
        ScreenReaderState longTalk = new ScreenReaderState(
                true, true, true, 3_000L, "com.google.android.marvin.talkback");
        CoexistenceDecision afterYield = policy.evaluateSpeech(longTalk, UtterancePriority.ROUTINE, false);
        assertEquals(SpeechAction.ANNOUNCE_VIA_ACCESSIBILITY, afterYield.speechAction());
        assertTrue(afterYield.preserveFocus());
        assertTrue(afterYield.emitAccessibilityAnnouncement());

        // Urgent safety / stop alerts override immediately even while TalkBack speaks.
        CoexistenceDecision urgent = policy.evaluateSpeech(talking, UtterancePriority.URGENT_SAFETY, true);
        assertEquals(SpeechAction.SPEAK_NOW, urgent.speechAction());
        assertTrue(urgent.emitAccessibilityAnnouncement());
        assertEquals("urgent_safety_override", urgent.reason());
    }

    @Test
    public void idleTalkBackAllowsSpeechWithFocusPreservedWhenUiUnchanged() {
        List<Map<String, Object>> audit = new ArrayList<>();
        ScreenReaderCoexistencePolicy policy = new ScreenReaderCoexistencePolicy(audit::add);
        ScreenReaderState idle = new ScreenReaderState(
                true, true, false, 0L, "com.google.android.marvin.talkback");

        CoexistenceDecision readOnly = policy.evaluateSpeech(idle, UtterancePriority.INTERACTIVE, false);
        assertEquals(SpeechAction.SPEAK_NOW, readOnly.speechAction());
        assertTrue(readOnly.preserveFocus());
        assertFalse(readOnly.emitAccessibilityAnnouncement());

        CoexistenceDecision uiChange = policy.evaluateSpeech(idle, UtterancePriority.INTERACTIVE, true);
        assertEquals(SpeechAction.SPEAK_NOW, uiChange.speechAction());
        assertFalse(uiChange.preserveFocus());
        assertTrue(uiChange.emitAccessibilityAnnouncement());
    }

    @Test
    public void labelAuditAcceptsAccessibleControlsAndFlagsMissingOrRawLabels() {
        LabelAuditReport good = ScreenReaderCoexistencePolicy.auditSurfaceLabels(List.of(
                new VosSurfaceElement("confirm_btn", "button", "Confirm sending message", true, null),
                new VosSurfaceElement("mode_switch", "switch", "Agent mode toggle", true, "Full mode"),
                new VosSurfaceElement("status_text", "text", "VOS is ready", false, null)));
        assertTrue(good.passed());
        assertTrue(good.violations().isEmpty());

        LabelAuditReport bad = ScreenReaderCoexistencePolicy.auditSurfaceLabels(List.of(
                new VosSurfaceElement("ok_btn", "button", "   ", true, null),
                new VosSurfaceElement("cancel_btn", "button", "btn_cancel_action", true, null),
                new VosSurfaceElement("quiet_toggle", "toggle", "Quiet mode", true, "")));
        assertFalse(bad.passed());
        assertEquals(3, bad.violations().size());
        assertTrue(bad.violations().contains("ok_btn:missing_content_description"));
        assertTrue(bad.violations().contains("cancel_btn:raw_identifier_label:btn_cancel_action"));
        assertTrue(bad.violations().contains("quiet_toggle:missing_state_description"));
    }
}
