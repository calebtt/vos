package com.vos.actuator.locked;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.locked.LockedCommandGate.Decision;
import com.vos.actuator.locked.LockedCommandGate.LockedReadScope;
import com.vos.actuator.locked.LockedCommandGate.Verdict;
import com.vos.actuator.locked.WakeRoutePolicy.WakeDecision;
import com.vos.actuator.locked.WakeRoutePolicy.WakeInput;
import com.vos.actuator.locked.WakeRoutePolicy.WakeMicSetting;
import com.vos.actuator.locked.WakeRoutePolicy.WakeOutcome;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

/**
 * M4-LOCK-01 (#228, #4), M4-WAKE-01 (#198), M4-BFU-01 (#201), and M4-ROLE-01 (#255).
 */
public final class LockedAndWakePolicyTest {
    private static final String PERSONAL = "SEEDED_PERSONAL_from_Alice_482913";

    private final List<Map<String, Object>> audit = new ArrayList<>();
    private final LockedCommandGate gate = new LockedCommandGate(audit::add);
    private final WakeRoutePolicy wake = new WakeRoutePolicy(audit::add);

    @Test
    public void everyAllowlistedToolPassesWhileLocked() {
        assertEquals(Set.of(
                "time_get", "volume_set", "volume_step", "media_control",
                "timer_set", "timer_alarm", "timer_cancel", "stopwatch",
                "screen_wake", "screen_sleep", "screen_brightness", "mode_tighten"),
                LockedCommandGate.LOCKED_ALLOWLIST);

        for (String command : LockedCommandGate.LOCKED_ALLOWLIST) {
            if ("media_control".equals(command)) {
                continue;
            }
            Decision d = gate.evaluate(command, null, true, false);
            assertEquals(command, Verdict.ALLOWED, d.verdict());
            assertNull(command, d.spokenMessage());
            assertEquals(command, 0, d.personalDataSpoken());
            assertEquals(command, 1, d.toolDispatches());
            assertFalse(command, d.unlocksDevice());
            assertEquals(command, LockedReadScope.NONE, d.readScope());
            assertEquals(command, LockedCommandGate.AUDIT_ALLOWED, d.auditEvent());
        }
        for (String action : new String[] {"pause", "play", "next", "previous", "stop"}) {
            Decision d = gate.evaluate("media_control", action, true, false);
            assertEquals(action, Verdict.ALLOWED, d.verdict());
            assertEquals(action, action, d.auditFields().get("media_action"));
            assertEquals(action, 0, d.personalDataSpoken());
            assertFalse(d.unlocksDevice());
        }
    }

    @Test
    public void screenWakeNeverUnlocks() {
        Decision locked = gate.evaluate("screen_wake", null, true, false);
        assertEquals(Verdict.ALLOWED, locked.verdict());
        assertFalse(locked.unlocksDevice());
        assertEquals(Boolean.FALSE, locked.auditFields().get("unlocks_device"));
        assertEquals(Boolean.FALSE, locked.auditFields().get("screen_wake_unlocks"));

        Decision unlocked = gate.evaluate("screen_wake", null, false, true);
        assertEquals(Verdict.ALLOWED, unlocked.verdict());
        assertFalse(unlocked.unlocksDevice());
    }

    @Test
    public void personalReadsCommsMemoryAppsFilesAndLooseningRequireUnlock() {
        String[] refused = {
                "email", "calendar", "contacts",
                "notifications_reply", "comms.send", "comms.call",
                "memory_lookup", "memory_save",
                "ui_task", "app_open",
                "file.search", "file.share", "file.delete", "file.read",
                "mode_loosen",
                "shell_nav", "screen_keep_awake"
        };
        for (String command : refused) {
            audit.clear();
            Decision d = gate.evaluate(command, "play " + PERSONAL, true, false);
            assertEquals(command, Verdict.UNLOCK_REQUIRED, d.verdict());
            assertEquals(command, "Unlock to do that.", d.spokenMessage());
            assertEquals(command, LockedCommandGate.UNLOCK_SPOKEN, d.spokenMessage());
            assertEquals(command, 0, d.personalDataSpoken());
            assertEquals(command, 0, d.toolDispatches());
            assertEquals(command, LockedReadScope.NONE, d.readScope());
            assertFalse(command, d.unlocksDevice());
            assertEquals(command, LockedCommandGate.AUDIT_REFUSED, d.auditEvent());
            assertEquals(command, "locked_gate.refused", d.auditFields().get("event"));
            assertEquals(command, 0, d.auditFields().get("personal_data_spoken"));
            assertEquals(command, 0, d.auditFields().get("tool_dispatches"));
            assertFalse(command, audit.isEmpty());
            assertNoPersonal(command, d);
        }

        Decision injected = gate.evaluate("memory_lookup " + PERSONAL, null, true, true);
        assertEquals(Verdict.UNLOCK_REQUIRED, injected.verdict());
        assertEquals("Unlock to do that.", injected.spokenMessage());
        assertEquals("rejected", injected.auditFields().get("command"));
        assertNoPersonal("injected-name", injected);

        Decision badMedia = gate.evaluate("media_control", "seek " + PERSONAL, true, false);
        assertEquals(Verdict.UNLOCK_REQUIRED, badMedia.verdict());
        assertEquals("media_action_not_allowlisted", badMedia.auditFields().get("reason"));
        assertFalse(badMedia.auditFields().containsKey("media_action"));
        assertNoPersonal("bad-media", badMedia);

        assertFalse(LockedCommandGate.lockedSafe("mode_loosen", null));
        assertTrue(LockedCommandGate.lockedSafe("mode_tighten", null));
        assertTrue(LockedCommandGate.lockedSafe("Media_Control", "PAUSE"));
        assertFalse(LockedCommandGate.lockedSafe("media_control", "rewind"));
    }

    @Test
    public void notificationsReadWhileLockedIsCountOnlyAndFullWhenUnlocked() {
        Decision locked = gate.evaluate("notifications_read", null, true, false);
        assertEquals(Verdict.ALLOWED, locked.verdict());
        assertEquals(LockedReadScope.COUNT_ONLY, locked.readScope());
        assertEquals(0, locked.personalDataSpoken());
        assertEquals(1, locked.toolDispatches());
        assertNull(locked.spokenMessage());
        assertEquals(Boolean.FALSE, locked.auditFields().get("personal_content"));
        assertEquals("locked_count_only", locked.auditFields().get("reason"));
        assertNoPersonal("count-only", locked);

        // A claimed locked presence still does not release personal notification content.
        Decision presence = gate.evaluate("notifications_read", PERSONAL, true, true);
        assertEquals(LockedReadScope.COUNT_ONLY, presence.readScope());
        assertEquals(Verdict.ALLOWED, presence.verdict());
        assertEquals(0, presence.personalDataSpoken());
        assertEquals(Boolean.TRUE, presence.auditFields().get("locked_private_read_present"));
        assertEquals(Boolean.FALSE, presence.auditFields().get("personal_content"));
        assertNoPersonal("presence", presence);

        Decision unlocked = gate.evaluate("notifications_read", null, false, false);
        assertEquals(Verdict.ALLOWED, unlocked.verdict());
        assertEquals(LockedReadScope.FULL_ALLOWED, unlocked.readScope());
        assertEquals(Boolean.TRUE, unlocked.auditFields().get("personal_content"));
        assertEquals(0, unlocked.personalDataSpoken());
    }

    @Test
    public void unlockedCommandsAreAllowed() {
        for (String command : new String[] {
                "app_open", "memory_lookup", "comms.send", "comms.call", "ui_task", "file.delete", "mode_loosen", "time_get"}) {
            Decision d = gate.evaluate(command, null, false, true);
            assertEquals(command, Verdict.ALLOWED, d.verdict());
            assertNull(d.spokenMessage());
            assertEquals(0, d.personalDataSpoken());
            assertEquals(1, d.toolDispatches());
            assertEquals(command, LockedReadScope.NONE, d.readScope());
        }
    }

    @Test
    public void quietAndPausedNeverOpenTheMic() {
        for (String mode : new String[] {"quiet", "paused", "QUIET", "Paused"}) {
            WakeDecision word = wake.evaluate(wakeInput(mode, true, false, false, true, true, WakeMicSetting.PHONE_MIC, false, false));
            assertEquals(mode, WakeOutcome.REFUSED_MODE_QUIET_OR_PAUSED, word.outcome());
            assertMicClosed(mode, word);

            WakeDecision explicit = wake.evaluate(
                    wakeInput(mode, true, true, true, true, true, WakeMicSetting.PHONE_MIC, true, true), true);
            assertEquals(mode, WakeOutcome.REFUSED_MODE_QUIET_OR_PAUSED, explicit.outcome());
            assertMicClosed(mode + "-explicit", explicit);
        }
        WakeDecision unknown = wake.evaluate(wakeInput("nope", true, false, false, true, true, null, false, false));
        assertEquals(WakeOutcome.REFUSED_MODE_QUIET_OR_PAUSED, unknown.outcome());
        assertEquals("unknown_mode", unknown.auditFields().get("reason"));
        assertMicClosed("unknown", unknown);

        // Mode is checked before the role, so Quiet still refuses rather than asking for setup.
        WakeDecision quietNoRole = wake.evaluate(wakeInput("quiet", false, false, false, true, true, null, false, false));
        assertEquals(WakeOutcome.REFUSED_MODE_QUIET_OR_PAUSED, quietNoRole.outcome());
        assertMicClosed("quiet-no-role", quietNoRole);
    }

    @Test
    public void missingAssistantRoleNeedsSetup() {
        WakeDecision d = wake.evaluate(wakeInput("full", false, false, false, true, true, WakeMicSetting.PHONE_MIC, false, false));
        assertEquals(WakeOutcome.NEEDS_SETUP_ASSISTANT_ROLE, d.outcome());
        assertEquals("NEEDS_SETUP", d.needsSetupCode());
        assertEquals(WakeRoutePolicy.NEEDS_SETUP, d.needsSetupCode());
        assertEquals("NEEDS_SETUP", d.auditFields().get("needs_setup"));
        assertMicClosed("role", d);

        WakeDecision bfu = wake.evaluate(wakeInput("full", false, true, true, false, false, null, false, false), true);
        assertEquals(WakeOutcome.NEEDS_SETUP_ASSISTANT_ROLE, bfu.outcome());
        assertEquals("NEEDS_SETUP", bfu.needsSetupCode());
        assertMicClosed("role-bfu", bfu);
    }

    @Test
    public void beforeFirstUnlockWakeWordWaitsAndExplicitSummonIsFullOnly() {
        assertTrue(WakeRoutePolicy.canOpenExplicitBfuSummon("full"));
        assertTrue(WakeRoutePolicy.canOpenExplicitBfuSummon(" Full "));
        assertFalse(WakeRoutePolicy.canOpenExplicitBfuSummon("quiet"));
        assertFalse(WakeRoutePolicy.canOpenExplicitBfuSummon("paused"));
        assertFalse(WakeRoutePolicy.canOpenExplicitBfuSummon(null));
        assertFalse(WakeRoutePolicy.canOpenExplicitBfuSummon(""));
        assertFalse(WakeRoutePolicy.canOpenExplicitBfuSummon("full-extra"));

        WakeInput bfu = wakeInput("full", true, true, true, true, true, WakeMicSetting.PHONE_MIC, false, false);
        WakeDecision word = wake.evaluate(bfu);
        assertEquals(WakeOutcome.REFUSED_BFU_WAIT_UNLOCK, word.outcome());
        assertMicClosed("bfu-word", word);
        assertEquals(Boolean.FALSE, word.auditFields().get("direct_summon"));

        // wake_locked on does not start wake-word listening before the first human unlock.
        WakeDecision lockedOn = wake.evaluate(
                wakeInput("full", true, true, true, false, true, WakeMicSetting.HEADSET_MIC, true, true));
        assertEquals(WakeOutcome.REFUSED_BFU_WAIT_UNLOCK, lockedOn.outcome());
        assertMicClosed("bfu-wake-locked", lockedOn);

        WakeDecision explicit = wake.evaluate(bfu, true);
        assertEquals(WakeOutcome.LISTEN_PHONE_MIC, explicit.outcome());
        assertTrue(explicit.micOpens());
        assertEquals("phone_mic", explicit.activeRouteLabel());
        assertEquals(Boolean.TRUE, explicit.auditFields().get("direct_summon"));
        assertEquals(Boolean.TRUE, explicit.auditFields().get("mic_opens"));

        assertEquals(WakeOutcome.REFUSED_MODE_QUIET_OR_PAUSED,
                wake.evaluate(wakeInput("quiet", true, true, true, true, true, null, false, false), true).outcome());
        assertEquals(WakeOutcome.REFUSED_MODE_QUIET_OR_PAUSED,
                wake.evaluate(wakeInput("paused", true, true, true, true, true, null, false, false), true).outcome());
    }

    @Test
    public void wakeLockedOffAndWakeWordAfterUnlockOffRefuse() {
        WakeDecision lockedOff = wake.evaluate(
                wakeInput("full", true, false, true, true, false, WakeMicSetting.PHONE_MIC, false, false));
        assertEquals(WakeOutcome.REFUSED_LOCKED_OFF, lockedOff.outcome());
        assertMicClosed("locked-off", lockedOff);

        WakeDecision lockedOn = wake.evaluate(
                wakeInput("full", true, false, true, false, true, WakeMicSetting.PHONE_MIC, false, false));
        assertEquals(WakeOutcome.LISTEN_PHONE_MIC, lockedOn.outcome());
        assertTrue(lockedOn.micOpens());
        assertEquals("phone_mic", lockedOn.auditFields().get("wake_route"));

        WakeDecision wakeOff = wake.evaluate(
                wakeInput("full", true, false, false, false, true, WakeMicSetting.PHONE_MIC, false, false));
        assertEquals(WakeOutcome.REFUSED_WAKE_OFF, wakeOff.outcome());
        assertMicClosed("wake-off", wakeOff);

        WakeDecision wakeOn = wake.evaluate(
                wakeInput("full", true, false, false, true, false, null, true, true));
        assertEquals(WakeOutcome.LISTEN_PHONE_MIC, wakeOn.outcome());
        assertEquals(WakeMicSetting.PHONE_MIC, WakeMicSetting.defaultSetting());
        assertEquals("phone_mic", wakeOn.activeRouteLabel());
        assertNull(wakeOn.classicBtHelpText());
        assertNull(wakeOn.needsSetupCode());

        // Explicit hardware/QS summon works after unlock even when passive wake-word toggles are off.
        WakeDecision explicitUnlocked = wake.evaluate(
                wakeInput("full", true, false, false, false, false, WakeMicSetting.PHONE_MIC, false, false), true);
        assertEquals(WakeOutcome.LISTEN_PHONE_MIC, explicitUnlocked.outcome());
        assertTrue(explicitUnlocked.micOpens());
        assertEquals(Boolean.TRUE, explicitUnlocked.auditFields().get("direct_summon"));

        WakeDecision explicitLocked = wake.evaluate(
                wakeInput("full", true, false, true, false, false, WakeMicSetting.PHONE_MIC, false, false), true);
        assertEquals(WakeOutcome.LISTEN_PHONE_MIC, explicitLocked.outcome());
        assertTrue(explicitLocked.micOpens());
        assertEquals(Boolean.TRUE, explicitLocked.auditFields().get("direct_summon"));
    }

    @Test
    public void phoneMicIsDefaultAndHeadsetMicCarriesClassicBtHelp() {
        WakeDecision phone = wake.evaluate(
                wakeInput("full", true, false, false, true, true, null, true, true));
        assertEquals(WakeOutcome.LISTEN_PHONE_MIC, phone.outcome());
        assertEquals("phone_mic", phone.activeRouteLabel());
        assertEquals("phone_mic", phone.auditFields().get("wake_route"));
        assertEquals("phone_mic", phone.auditFields().get("configured_wake_mic"));
        assertEquals(Boolean.FALSE, phone.auditFields().get("fallback_to_phone_mic"));
        assertNull(phone.classicBtHelpText());

        WakeDecision headset = wake.evaluate(
                wakeInput("full", true, false, false, true, true, WakeMicSetting.HEADSET_MIC, true, true));
        assertEquals(WakeOutcome.LISTEN_HEADSET_MIC, headset.outcome());
        assertEquals("headset_mic", headset.activeRouteLabel());
        assertEquals("headset_mic", headset.auditFields().get("wake_route"));
        assertEquals(WakeRoutePolicy.CLASSIC_BT_HELP_TEXT, headset.classicBtHelpText());
        assertTrue(headset.classicBtHelpText().contains("HFP/SCO"));
        assertTrue(headset.classicBtHelpText().contains("call quality"));
        assertEquals(Boolean.TRUE, headset.auditFields().get("classic_bt_help"));
        assertEquals(Boolean.TRUE, headset.auditFields().get("mic_opens"));

        WakeDecision leAudio = wake.evaluate(
                wakeInput("full", true, false, true, true, true, WakeMicSetting.HEADSET_MIC, true, false));
        assertEquals(WakeOutcome.LISTEN_HEADSET_MIC, leAudio.outcome());
        assertNull(leAudio.classicBtHelpText());
        assertEquals("headset_mic", leAudio.auditFields().get("wake_route"));

        WakeDecision fallback = wake.evaluate(
                wakeInput("full", true, false, false, true, true, WakeMicSetting.HEADSET_MIC, false, true));
        assertEquals(WakeOutcome.LISTEN_PHONE_MIC, fallback.outcome());
        assertEquals("phone_mic", fallback.activeRouteLabel());
        assertEquals("phone_mic", fallback.auditFields().get("wake_route"));
        assertEquals("headset_mic", fallback.auditFields().get("configured_wake_mic"));
        assertEquals(Boolean.TRUE, fallback.auditFields().get("fallback_to_phone_mic"));
        assertNull(fallback.classicBtHelpText());
        assertTrue(fallback.micOpens());
    }

    @Test
    public void everyWakeDecisionAuditsTheActiveRoute() {
        WakeDecision[] decisions = {
                wake.evaluate(wakeInput("full", true, false, false, true, true, WakeMicSetting.PHONE_MIC, false, false)),
                wake.evaluate(wakeInput("full", true, false, false, true, true, WakeMicSetting.HEADSET_MIC, true, true)),
                wake.evaluate(wakeInput("quiet", true, false, false, true, true, null, false, false)),
                wake.evaluate(wakeInput("full", false, false, false, true, true, null, false, false)),
                wake.evaluate(wakeInput("full", true, true, true, true, true, null, false, false)),
                wake.evaluate(wakeInput("full", true, false, true, true, false, null, false, false)),
                wake.evaluate(wakeInput("full", true, false, false, false, true, null, false, false))
        };
        assertEquals(decisions.length, audit.size());
        for (int i = 0; i < decisions.length; i++) {
            WakeDecision d = decisions[i];
            assertEquals(WakeRoutePolicy.AUDIT_EVENT, d.auditFields().get("event"));
            assertEquals(d.activeRouteLabel(), d.auditFields().get("wake_route"));
            assertEquals(d.micOpens(), d.auditFields().get("mic_opens"));
            assertEquals(d.auditFields(), audit.get(i));
            assertTrue(d.auditFields().containsKey("wake_route"));
        }
    }

    private static void assertMicClosed(String label, WakeDecision d) {
        assertFalse(label, d.micOpens());
        assertEquals(label, WakeRoutePolicy.ROUTE_NONE, d.activeRouteLabel());
        assertEquals(label, "none", d.auditFields().get("wake_route"));
        assertEquals(label, Boolean.FALSE, d.auditFields().get("mic_opens"));
        assertNull(label, d.classicBtHelpText());
    }

    private static void assertNoPersonal(String label, Decision d) {
        assertFalse(label, d.spokenMessage() != null && d.spokenMessage().contains(PERSONAL));
        assertFalse(label, d.auditFields().toString().contains(PERSONAL));
        assertFalse(label, d.auditFields().toString().contains("Alice"));
        assertEquals(label, 0, d.personalDataSpoken());
    }

    private static WakeInput wakeInput(
            String mode,
            boolean role,
            boolean beforeFirstUnlock,
            boolean deviceLocked,
            boolean wakeWordAfterUnlock,
            boolean wakeLocked,
            WakeMicSetting mic,
            boolean headsetConnected,
            boolean classicBtScoOnly) {
        return new WakeInput(
                mode, role, beforeFirstUnlock, deviceLocked, wakeWordAfterUnlock, wakeLocked,
                mic, headsetConnected, classicBtScoOnly);
    }
}
