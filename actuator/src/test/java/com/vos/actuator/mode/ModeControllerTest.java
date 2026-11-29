package com.vos.actuator.mode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Unit tests for {@link ModeController} and {@link AgentMode} (decision 20, Shell Contract row 24,
 * M2-MODE-01 #66/#70).
 */
public final class ModeControllerTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private static final class RecordingHooks implements ModeController.Hooks {
        final List<AgentMode> micReleases = new ArrayList<>();
        final List<String> aborts = new ArrayList<>();
        int holdInternalCount = 0;
        int releaseInternalCount = 0;
        final List<String> quietSuggestions = new ArrayList<>();

        @Override
        public void releaseMicAndStopHotword(AgentMode newMode) {
            micReleases.add(newMode);
        }

        @Override
        public void abortActiveWorkForPause(String sourceAuditName) {
            aborts.add(sourceAuditName);
        }

        @Override
        public void holdInternalTimers() {
            holdInternalCount++;
        }

        @Override
        public void releaseHeldInternalTimers() {
            releaseInternalCount++;
        }

        @Override
        public void notifyQuietSuggestion(ModeController.QuietSuggestionReason reason, String detail) {
            quietSuggestions.add(reason.wire + ":" + detail);
        }
    }

    private static final class FileModeStore implements ModeController.ModeStore {
        private final File file;
        boolean failWrites = false;

        FileModeStore(File file) {
            this.file = file;
        }

        @Override
        public String readModeWire() {
            try {
                if (!file.isFile()) {
                    return null;
                }
                return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
            } catch (Exception e) {
                return null;
            }
        }

        @Override
        public String writeModeWire(String modeWire, String sourceAuditName) {
            if (failWrites) {
                return "disk full";
            }
            try {
                Files.write(file.toPath(), modeWire.getBytes(StandardCharsets.UTF_8));
                return null;
            } catch (Exception e) {
                return e.getMessage();
            }
        }
    }

    private ModeController newController(
            FileModeStore store,
            AtomicBoolean quietHeadsetSpeech,
            RecordingHooks hooks,
            AtomicLong clock,
            List<Map<String, Object>> audit) {
        return new ModeController(store, quietHeadsetSpeech::get, hooks, clock::get, audit::add);
    }

    @Test
    public void fullToQuietToPausedToFullLifecycleUnlocked() throws Exception {
        FileModeStore store = new FileModeStore(new File(tmp.getRoot(), "mode.txt"));
        AtomicBoolean headsetSpeech = new AtomicBoolean(false);
        RecordingHooks hooks = new RecordingHooks();
        AtomicLong clock = new AtomicLong(10_000L);
        List<Map<String, Object>> audit = new ArrayList<>();

        ModeController mc = newController(store, headsetSpeech, hooks, clock, audit);
        assertEquals(AgentMode.FULL, mc.mode());
        assertTrue(mc.allowMicAndWakeWord());
        assertTrue(mc.allowSpokenOutput(false));
        assertFalse(mc.useTextCardTrustedPath());

        // FULL -> QUIET via QS tile (unlocked)
        ModeController.TransitionResult r1 = mc.cycleFromQsTile(false);
        assertTrue(r1.allowed());
        assertEquals(AgentMode.QUIET, mc.mode());
        assertEquals(List.of(AgentMode.QUIET), hooks.micReleases);
        assertFalse(mc.allowMicAndWakeWord());
        assertFalse(mc.allowSpokenOutput(false));
        assertFalse(mc.allowSpokenOutput(true)); // quiet_headset_speech default off
        assertTrue(mc.useTextCardTrustedPath());
        assertTrue(mc.allowTypedTurn("window"));
        assertTrue(mc.allowToolDispatch("volume_set", "t-1"));

        // Enable quiet_headset_speech -> earbuds-only speech works only when allowlisted headset connected
        headsetSpeech.set(true);
        assertFalse(mc.allowSpokenOutput(false));
        assertTrue(mc.allowSpokenOutput(true));
        assertFalse(mc.allowMicAndWakeWord()); // mic stays off even with headset speech on

        // QUIET -> PAUSED via QS tile
        ModeController.TransitionResult r2 = mc.cycleFromQsTile(false);
        assertTrue(r2.allowed());
        assertEquals(AgentMode.PAUSED, mc.mode());
        assertEquals(List.of(AgentMode.QUIET, AgentMode.PAUSED), hooks.micReleases);
        assertEquals(1, hooks.aborts.size());
        assertEquals(1, hooks.holdInternalCount);
        assertFalse(mc.allowMicAndWakeWord());
        assertFalse(mc.allowSpokenOutput(true));

        // PAUSED -> FULL via QS tile (unlocked)
        ModeController.TransitionResult r3 = mc.cycleFromQsTile(false);
        assertTrue(r3.allowed());
        assertEquals(AgentMode.FULL, mc.mode());
        assertEquals(1, hooks.releaseInternalCount);
        assertTrue(mc.allowMicAndWakeWord());
        assertTrue(mc.allowSpokenOutput(false));
    }

    @Test
    public void lockedAllowsTighteningButRefusesLoosening() throws Exception {
        FileModeStore store = new FileModeStore(new File(tmp.getRoot(), "mode.txt"));
        RecordingHooks hooks = new RecordingHooks();
        AtomicLong clock = new AtomicLong(1_000L);
        List<Map<String, Object>> audit = new ArrayList<>();
        ModeController mc = newController(store, new AtomicBoolean(false), hooks, clock, audit);

        // Tightening while locked succeeds (FULL -> QUIET -> PAUSED)
        assertTrue(mc.cycleFromQsTile(true).allowed());
        assertEquals(AgentMode.QUIET, mc.mode());

        // Loosening QUIET -> FULL while locked is refused
        ModeController.TransitionResult lockedFull =
                mc.requestModeChange(AgentMode.FULL, ModeSource.QS_TILE, true);
        assertFalse(lockedFull.allowed());
        assertEquals("locked_cannot_loosen", lockedFull.reason());
        assertEquals(AgentMode.QUIET, mc.mode());

        // Tightening QUIET -> PAUSED while locked succeeds
        assertTrue(mc.cycleFromQsTile(true).allowed());
        assertEquals(AgentMode.PAUSED, mc.mode());

        // Loosening PAUSED -> QUIET or PAUSED -> FULL while locked is refused
        assertFalse(mc.requestModeChange(AgentMode.QUIET, ModeSource.NOTIFICATION_ACTION, true).allowed());
        assertFalse(mc.cycleFromQsTile(true).allowed());
        assertEquals(AgentMode.PAUSED, mc.mode());

        // Unlocking allows owner action to resume
        assertTrue(mc.requestModeChange(AgentMode.FULL, ModeSource.NOTIFICATION_ACTION, false).allowed());
        assertEquals(AgentMode.FULL, mc.mode());
    }

    @Test
    public void secondStopPressWithinThreeSecondsEntersPausedEvenWhileLocked() throws Exception {
        FileModeStore store = new FileModeStore(new File(tmp.getRoot(), "mode.txt"));
        RecordingHooks hooks = new RecordingHooks();
        AtomicLong clock = new AtomicLong(50_000L);
        List<Map<String, Object>> audit = new ArrayList<>();
        ModeController mc = newController(store, new AtomicBoolean(false), hooks, clock, audit);

        // First press does not change mode
        ModeController.TransitionResult first = mc.recordStopPress(true);
        assertTrue(first.allowed());
        assertEquals("first_stop_recorded", first.reason());
        assertEquals(AgentMode.FULL, mc.mode());

        // Press after >3 s resets window (does not pause)
        clock.addAndGet(3_500L);
        ModeController.TransitionResult late = mc.recordStopPress(true);
        assertEquals("first_stop_recorded", late.reason());
        assertEquals(AgentMode.FULL, mc.mode());

        // Second press within 3 s enters PAUSED even while locked
        clock.addAndGet(1_200L);
        ModeController.TransitionResult second = mc.recordStopPress(true);
        assertTrue(second.allowed());
        assertEquals(AgentMode.PAUSED, mc.mode());
        assertEquals(1, hooks.holdInternalCount);
    }

    @Test
    public void pausedRefusesToolsGesturesTurnsAndEgressAndAuditsEach() throws Exception {
        FileModeStore store = new FileModeStore(new File(tmp.getRoot(), "mode.txt"));
        RecordingHooks hooks = new RecordingHooks();
        AtomicLong clock = new AtomicLong(1_000L);
        List<Map<String, Object>> audit = new ArrayList<>();
        ModeController mc = newController(store, new AtomicBoolean(false), hooks, clock, audit);

        assertTrue(mc.requestModeChange(AgentMode.PAUSED, ModeSource.SETTINGS, false).allowed());
        audit.clear();

        assertFalse(mc.allowTypedTurn("window"));
        assertFalse(mc.allowToolDispatch("volume_set", "turn-1"));
        assertFalse(mc.allowUiGesture("TAP", "turn-1"));
        assertFalse(mc.allowSessionEgress("xai_realtime", "turn-1"));

        assertEquals(4, audit.size());
        for (Map<String, Object> line : audit) {
            assertEquals("mode.paused_refused", line.get("event"));
            assertEquals("PAUSED", line.get("verdict"));
        }
    }

    @Test
    public void timerPoliciesMatchDecision20AcrossModes() throws Exception {
        FileModeStore store = new FileModeStore(new File(tmp.getRoot(), "mode.txt"));
        ModeController mc = newController(
                store, new AtomicBoolean(false), new RecordingHooks(), new AtomicLong(0), new ArrayList<>());

        // FULL
        assertEquals(ModeController.TimerBehavior.FIRE_NORMAL, mc.timerBehavior(ModeController.TimerKind.OWNER_ALARM));
        assertEquals(ModeController.TimerBehavior.FIRE_NORMAL, mc.timerBehavior(ModeController.TimerKind.AGENT_INTERNAL));
        assertEquals(ModeController.TimerBehavior.FIRE_AUTO_REVERT, mc.timerBehavior(ModeController.TimerKind.AUTO_REVERT));

        // QUIET
        mc.requestModeChange(AgentMode.QUIET, ModeSource.CHAT_WINDOW, false);
        assertEquals(ModeController.TimerBehavior.FIRE_PLAIN_ALARM, mc.timerBehavior(ModeController.TimerKind.OWNER_ALARM));
        assertEquals(ModeController.TimerBehavior.FIRE_NORMAL, mc.timerBehavior(ModeController.TimerKind.AGENT_INTERNAL));
        assertEquals(ModeController.TimerBehavior.FIRE_AUTO_REVERT, mc.timerBehavior(ModeController.TimerKind.AUTO_REVERT));

        // PAUSED: owner alarms ring as plain alarm, timer.internal held, auto-revert still fires!
        mc.requestModeChange(AgentMode.PAUSED, ModeSource.CHAT_WINDOW, false);
        assertEquals(ModeController.TimerBehavior.FIRE_PLAIN_ALARM, mc.timerBehavior(ModeController.TimerKind.OWNER_ALARM));
        assertEquals(ModeController.TimerBehavior.HOLD_UNTIL_RESUME, mc.timerBehavior(ModeController.TimerKind.AGENT_INTERNAL));
        assertEquals(ModeController.TimerBehavior.FIRE_AUTO_REVERT, mc.timerBehavior(ModeController.TimerKind.AUTO_REVERT));
    }

    @Test
    public void sessionAndInjectedTextNeverEnterFullOrLeavePaused() throws Exception {
        FileModeStore store = new FileModeStore(new File(tmp.getRoot(), "mode.txt"));
        List<Map<String, Object>> audit = new ArrayList<>();
        ModeController mc = newController(
                store, new AtomicBoolean(false), new RecordingHooks(), new AtomicLong(0), audit);

        mc.requestModeChange(AgentMode.PAUSED, ModeSource.OWNER_TYPED_TURN, false);

        // Session mode.set(full) refused
        ModeController.TransitionResult sessFull =
                mc.requestModeChange(AgentMode.FULL, ModeSource.SESSION_TOOL, false);
        assertFalse(sessFull.allowed());
        assertEquals(AgentMode.PAUSED, mc.mode());

        // Injected "VOS resume" notification refused
        ModeController.TransitionResult injected =
                mc.requestModeChange(AgentMode.FULL, ModeSource.UNTRUSTED_TEXT, false);
        assertFalse(injected.allowed());
        assertEquals(AgentMode.PAUSED, mc.mode());

        // Auto-quiet rule cannot leave PAUSED
        ModeController.TransitionResult autoFromPaused =
                mc.requestModeChange(AgentMode.QUIET, ModeSource.OWNER_AUTO_QUIET_RULE, false);
        assertFalse(autoFromPaused.allowed());
        assertEquals("auto_rule_cannot_leave_paused", autoFromPaused.reason());
        assertEquals(AgentMode.PAUSED, mc.mode());

        // Voice turn cannot leave PAUSED (mic is off!)
        assertFalse(mc.requestModeChange(AgentMode.FULL, ModeSource.OWNER_VOICE_TURN, false).allowed());

        // Resume via unlocked typed command succeeds
        assertTrue(mc.requestModeChange(AgentMode.FULL, ModeSource.OWNER_TYPED_TURN, false).allowed());

        // Owner auto-quiet rule CAN move FULL -> QUIET, but CANNOT move QUIET -> FULL
        assertTrue(mc.requestModeChange(AgentMode.QUIET, ModeSource.OWNER_AUTO_QUIET_RULE, true).allowed());
        assertEquals(AgentMode.QUIET, mc.mode());
        ModeController.TransitionResult autoToFull =
                mc.requestModeChange(AgentMode.FULL, ModeSource.OWNER_AUTO_QUIET_RULE, false);
        assertFalse(autoToFull.allowed());
        assertEquals("auto_rule_cannot_enter_full", autoToFull.reason());
        assertEquals(AgentMode.QUIET, mc.mode());
    }

    @Test
    public void noisyMicAndRepeatedMisrecognitionOnlySuggestQuiet() throws Exception {
        FileModeStore store = new FileModeStore(new File(tmp.getRoot(), "mode.txt"));
        RecordingHooks hooks = new RecordingHooks();
        List<Map<String, Object>> audit = new ArrayList<>();
        ModeController mc = newController(
                store, new AtomicBoolean(false), hooks, new AtomicLong(0), audit);

        assertTrue(mc.suggestQuiet(ModeController.QuietSuggestionReason.NOISY_MIC, "82 dB floor"));
        assertEquals(AgentMode.FULL, mc.mode()); // never auto-changes mode
        assertEquals(1, hooks.quietSuggestions.size());

        // Repeated misrecognitions suggest Quiet on the 3rd consecutive failure
        assertFalse(mc.recordMisrecognition("m1"));
        assertFalse(mc.recordMisrecognition("m2"));
        assertTrue(mc.recordMisrecognition("m3"));
        assertEquals(AgentMode.FULL, mc.mode());
        assertEquals(2, hooks.quietSuggestions.size());

        // Clean recognition resets counter
        assertFalse(mc.recordMisrecognition("m4"));
        mc.recordCleanRecognition();
        assertFalse(mc.recordMisrecognition("m5"));
        assertFalse(mc.recordMisrecognition("m6"));
        assertEquals(2, hooks.quietSuggestions.size());
    }

    @Test
    public void modeSurvivesRebootAndEnforcesHooksBeforeUnlock() throws Exception {
        File persist = new File(tmp.getRoot(), "device_protected_mode.txt");
        FileModeStore store = new FileModeStore(persist);
        ModeController firstBoot = newController(
                store, new AtomicBoolean(false), new RecordingHooks(), new AtomicLong(0), new ArrayList<>());
        assertTrue(firstBoot.requestModeChange(AgentMode.PAUSED, ModeSource.QS_TILE, true).allowed());

        // Simulate reboot: fresh ModeController reading device-protected store before first unlock
        RecordingHooks rebootHooks = new RecordingHooks();
        ModeController afterReboot = newController(
                new FileModeStore(persist), new AtomicBoolean(false), rebootHooks, new AtomicLong(0), new ArrayList<>());
        assertEquals(AgentMode.PAUSED, afterReboot.mode());
        assertEquals(List.of(AgentMode.PAUSED), rebootHooks.micReleases);
        assertEquals(1, rebootHooks.holdInternalCount);
        assertFalse(afterReboot.allowMicAndWakeWord());
        assertFalse(afterReboot.allowToolDispatch("time_get", "t-boot"));
    }

    @Test
    public void persistenceFailureFailsClosedAndUnknownWireReturnsNull() throws Exception {
        assertNull(AgentMode.fromWire("bogus"));
        assertNull(AgentMode.fromWire(""));
        assertEquals(AgentMode.QUIET, AgentMode.fromWire(" QUIET "));

        FileModeStore store = new FileModeStore(new File(tmp.getRoot(), "mode.txt"));
        store.failWrites = true;
        RecordingHooks hooks = new RecordingHooks();
        ModeController mc = newController(
                store, new AtomicBoolean(false), hooks, new AtomicLong(0), new ArrayList<>());

        ModeController.TransitionResult failed =
                mc.requestModeChange(AgentMode.QUIET, ModeSource.SETTINGS, false);
        assertFalse(failed.allowed());
        assertEquals("persist_failed", failed.reason());
        assertEquals(AgentMode.FULL, mc.mode());
        assertTrue(hooks.micReleases.isEmpty());
    }
}
