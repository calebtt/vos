package com.vos.actuator.wake;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.locked.WakeRoutePolicy.WakeMicSetting;
import com.vos.actuator.wake.WakeAecController.AecDecision;
import com.vos.actuator.wake.WakeAecController.AecInput;
import com.vos.actuator.wake.WakeAecController.Status;
import com.vos.actuator.wake.WakeSettingsSchema.WakeSettings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** M4-WAKE-02 (#199, S-34, #4). */
public final class WakeAecControllerTest {
    private static final WakeSettings AEC_ON = WakeSettings.defaults();
    private static final WakeSettings AEC_OFF = new WakeSettings(true, false, false, WakeMicSetting.PHONE_MIC);

    private final List<Map<String, Object>> audit = new ArrayList<>();
    private final WakeAecController aec = new WakeAecController(audit::add);

    private AecDecision eval(WakeSettings s, boolean playing, boolean hw, boolean sco, String mode) {
        return aec.evaluate(new AecInput(s, playing, hw, sco, mode));
    }

    @Test
    public void nonFullModesCloseTheStream() {
        for (String mode : new String[] {"quiet", "paused", "", null, "turbo", "QUIET"}) {
            AecDecision d = eval(AEC_ON, true, true, false, mode);
            assertEquals("mode " + mode, Status.STREAM_CLOSED, d.status());
            assertFalse(d.aecEnabled());
            assertFalse(d.streamOpen());
        }
        assertEquals(6, audit.size());
    }

    @Test
    public void unknownModeIsAuditedAsUnrecognized() {
        eval(AEC_ON, false, true, false, "turbo");
        assertEquals(false, audit.get(0).get("mode_recognized"));
        assertEquals("turbo", audit.get(0).get("agent_mode"));
    }

    @Test
    public void hardwareAecActiveRegardlessOfPlayback() {
        for (boolean playing : new boolean[] {true, false}) {
            AecDecision d = eval(AEC_ON, playing, true, false, "full");
            assertEquals(Status.AEC_HARDWARE_ACTIVE, d.status());
            assertTrue(d.aecEnabled());
            assertEquals(WakeAecController.NOTE_HARDWARE, d.note());
        }
    }

    @Test
    public void softwareFallbackIsHonestAboutMissingHardware() {
        AecDecision d = eval(AEC_ON, true, false, false, "Full");
        assertEquals(Status.AEC_SOFTWARE_FALLBACK, d.status());
        assertTrue(d.aecEnabled());
        assertTrue(d.note().contains("no hardware echo cancellation"));
        assertEquals(false, d.auditFields().get("hardware_aec_available"));
    }

    @Test
    public void userOverrideDuringPlaybackWarns() {
        AecDecision d = eval(AEC_OFF, true, true, false, "full");
        assertEquals(Status.AEC_DISABLED_USER_OVERRIDE, d.status());
        assertFalse(d.aecEnabled());
        assertTrue(d.note().contains("missed"));
        assertTrue(d.note().contains("trigger"));
    }

    @Test
    public void disabledIdle() {
        AecDecision d = eval(AEC_OFF, false, true, false, "full");
        assertEquals(Status.AEC_DISABLED_IDLE, d.status());
        assertFalse(d.aecEnabled());
        assertEquals(WakeAecController.NOTE_IDLE, d.note());
    }

    @Test
    public void nullSettingsUseDefaultsWhichEnableAec() {
        AecDecision d = eval(null, true, false, false, "full");
        assertEquals(Status.AEC_SOFTWARE_FALLBACK, d.status());
        assertEquals(true, d.auditFields().get("settings_defaulted"));
    }

    @Test
    public void everyEvaluationIsAuditedWithFullContext() {
        AecDecision d = eval(new WakeSettings(true, false, true, WakeMicSetting.HEADSET_MIC), true, true, true, "full");
        assertEquals(1, audit.size());
        Map<String, Object> line = audit.get(0);
        assertSame(d.auditFields(), line);
        assertEquals(WakeAecController.AUDIT_EVENT, line.get("event"));
        assertEquals("wake.aec_config", line.get("event"));
        assertEquals("AEC_HARDWARE_ACTIVE", line.get("status"));
        assertEquals(true, line.get("aec_enabled"));
        assertEquals(true, line.get("bluetooth_sco_active"));
        assertEquals(true, line.get("media_or_nav_playing"));
        assertEquals("headset_mic", line.get("wake_mic_source"));
        assertEquals(false, line.get("settings_defaulted"));
    }

    @Test(expected = UnsupportedOperationException.class)
    public void auditFieldsImmutable() {
        eval(AEC_ON, false, true, false, "full").auditFields().put("x", 1);
    }

    @Test(expected = IllegalArgumentException.class)
    public void decisionRejectsInconsistentEnabledFlag() {
        new AecDecision(Status.AEC_DISABLED_IDLE, true, "n", Map.of());
    }

    @Test(expected = IllegalArgumentException.class)
    public void decisionRejectsEnabledOnClosedStream() {
        new AecDecision(Status.STREAM_CLOSED, true, "n", Map.of());
    }

    @Test(expected = NullPointerException.class)
    public void nullAuditRejected() {
        new WakeAecController(null);
    }
}
