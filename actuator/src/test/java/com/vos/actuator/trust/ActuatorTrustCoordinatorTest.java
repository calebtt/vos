package com.vos.actuator.trust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.FastTools;
import com.vos.actuator.M2ToolBridge;
import com.vos.actuator.comms.NotificationPlatform;
import com.vos.actuator.comms.NotificationReader;
import com.vos.actuator.comms.NotificationReplier;
import com.vos.actuator.comms.NotificationSnapshot;
import com.vos.actuator.comms.resend.FailedTextResendManager;
import com.vos.actuator.comms.resend.ResendPlatform;
import com.vos.actuator.comms.resend.ResendStore;
import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.mode.ModeController;
import com.vos.actuator.mode.ModeSource;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Wave 21C tests for {@link ActuatorTrustCoordinator} (ADR-0005):
 * <ul>
 *   <li>Startup and live {@link ModeController} synchronization into the single app-wide
 *       {@link OriginGate} (including immediate turn closure on {@code PAUSED}).</li>
 *   <li>Actuator-minted exact-ID voice/typed turn registration, UID enforcement, and closed-turn
 *       anti-replay.</li>
 *   <li>Unified {@link TrustedPath} routing for both {@code notifications_reply} ({@code comms.reply})
 *       and {@link FailedTextResendManager} ({@code comms.send}), plus fail-closed refusal on
 *       unrouted tools.</li>
 * </ul>
 */
public class ActuatorTrustCoordinatorTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private static final int SESSION_UID = 10_211;

    @Test
    public void unifiedCoordinatorSyncsModeRoutesReplyAndResendAndFailsClosedOnUnroutedAndReplay()
            throws Exception {
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audit = new ArrayList<>();
        OwnerPresence presence = new OwnerPresence(clock::get, audit::add);
        presence.pinPhysicalPanel(7, "fts_panel");
        presence.onHumanUnlock();
        presence.onTouchEvent(7, "fts_panel", false, "test_touch");

        DeferQueue defer = new DeferQueue(clock::get, audit::add);
        AtomicReference<ActuatorTrustCoordinator> coordRef = new AtomicReference<>();

        // Start in persisted QUIET mode to verify startup sync.
        String[] modeStore = {AgentMode.QUIET.wireValue()};
        ModeController mode = new ModeController(
                new ModeController.ModeStore() {
                    @Override public String readModeWire() { return modeStore[0]; }
                    @Override public String writeModeWire(String w, String s) { modeStore[0] = w; return null; }
                },
                () -> false,
                new ModeController.Hooks() {
                    @Override public void releaseMicAndStopHotword(AgentMode newMode) { }
                    @Override public void abortActiveWorkForPause(String sourceAuditName) { }
                    @Override public void holdInternalTimers() { }
                    @Override public void releaseHeldInternalTimers() { }
                    @Override public void notifyQuietSuggestion(ModeController.QuietSuggestionReason r, String d) { }
                    @Override public void onModeChanged(AgentMode from, AgentMode to, String src) {
                        ActuatorTrustCoordinator tc = coordRef.get();
                        if (tc != null) {
                            tc.onModeChanged(to);
                        }
                    }
                },
                clock::get,
                audit::add);

        ActuatorTrustCoordinator coord = new ActuatorTrustCoordinator(
                mode.mode(),
                presence,
                defer,
                () -> true,
                audit::add,
                (text, modeTag) -> TrustedPath.SpeakOutcome.COMPLETED,
                new TrustedPath.SpeechInterruptMonitor() {
                    @Override public boolean isAvailable() { return true; }
                    @Override public boolean awaitGuardWindowInterrupted(long durationMs) { return false; }
                },
                timeoutMs -> true,
                null,
                TrustedPath.VerifiedEarcon.NOOP);
        coordRef.set(coord);

        // Startup sync: OriginGate starts in QUIET, refusing voice turns until owner returns to FULL.
        assertEquals(OriginGate.AgentMode.QUIET, coord.originGate().mode());
        assertNull(coord.registerVoiceTurn("voice-in-quiet", false, SESSION_UID, null, null));

        // Transition to FULL syncs into OriginGate automatically.
        assertTrue(mode.requestModeChange(AgentMode.FULL, ModeSource.QS_TILE, false).allowed());
        assertEquals(OriginGate.AgentMode.FULL, coord.originGate().mode());

        // Wire NotificationReplier (comms.reply) into M2ToolBridge using coord.trustedPath().
        AtomicBoolean replySent = new AtomicBoolean(false);
        NotificationSnapshot samNotif = new NotificationSnapshot(
                "notif-sam", "org.thoughtcrime.securesms", "Signal", "Sam", "Sam", "Are you close?",
                clock.get() - 5_000L, true, "reply_key", List.of("Are you close?"), "msg", false);
        NotificationPlatform notifPlat = new NotificationPlatform() {
            @Override public List<NotificationSnapshot> listActiveNotifications() {
                return replySent.get() ? List.of() : List.of(samNotif);
            }
            @Override public boolean sendRemoteInputReply(String key, String resultKey, String replyBody) {
                replySent.set("notif-sam".equals(key) && "On my way".equals(replyBody));
                return replySent.get();
            }
            @Override public NotificationSnapshot findNotificationByKey(String key) {
                return replySent.get() ? null : samNotif;
            }
            @Override public void sleep(long ms) { }
        };
        NotificationReplier replier = new NotificationReplier(notifPlat, () -> true, audit::add, 500L, 10L);
        coord.attachNotificationReplier(replier);

        // Wire FailedTextResendManager (comms.send) onto the SAME shared OriginGate + TrustedPath.
        AtomicInteger smsSent = new AtomicInteger(0);
        ResendStore resendStore = new ResendStore(new File(tmp.newFolder("resend"), "jobs.json"), audit::add);
        FailedTextResendManager resendMgr = new FailedTextResendManager(
                coord.originGate(),
                presence,
                resendStore,
                ResendPlatform.SmsProviderReader.EMPTY,
                () -> true,
                ResendPlatform.JobSchedulerPort.NOOP,
                ResendPlatform.OwnerNotifier.NOOP,
                (recipient, body, multipart, resendId) -> {
                    smsSent.incrementAndGet();
                    return new ResendPlatform.SendResult(true, "ok");
                },
                () -> true,
                audit::add,
                clock::get);
        coord.attachFailedTextResendManager(resendMgr);

        M2ToolBridge bridge = new M2ToolBridge(
                mode, null, null, null, null, null,
                new NotificationReader(notifPlat, () -> true, audit::add),
                replier,
                coord.trustedPath(),
                () -> true);

        // 1) Register exact actuator-minted voice turn and run notifications_reply end-to-end.
        assertNotNull(coord.registerVoiceTurn("turn-voice-1", false, SESSION_UID, null, null));
        M2ToolBridge.CallContext voiceCtx = M2ToolBridge.CallContext.unlocked("turn-voice-1", SESSION_UID, true);
        FastTools.Result replyRes = bridge.run(voiceCtx, "notifications_reply",
                "{\"sender\":\"Sam\",\"body\":\"On my way\"}");
        assertEquals(FastTools.Status.VERIFIED, replyRes.status);
        assertTrue("RemoteInput reply must have dispatched via unified TrustedPath", replySent.get());

        // 2) On the SAME turn, approve and dispatch a failed-text resend through the unified TrustedPath.
        var det = resendMgr.onVosSendFailed("send-1", "+15551234421", "Alex", "Running late", clock.get(), "no_service");
        var app = resendMgr.approveResend("turn-voice-1", SESSION_UID, det.candidate().candidateId());
        assertEquals(FailedTextResendManager.ApproveStatus.ARMED, app.status());
        assertEquals(FailedTextResendManager.WakeStatus.DISPATCHED_VERIFIED,
                resendMgr.onJobWake(app.record().resendId(), "turn-voice-1", SESSION_UID).status());
        assertEquals(1, smsSent.get());

        // 3) Unrouted tool name fails closed and audits trust.dispatch_unrouted.
        TrustedPath.Outcome unrouted = coord.trustedPath().execute(
                "turn-voice-1", SESSION_UID, "commerce.pay",
                new JSONObject().put("amount", "50").put("recipient", "Acme"),
                false, false, false, false);
        assertEquals(TrustedPath.Status.FAILED, unrouted.status());
        assertTrue(audit.stream().anyMatch(m -> "trust.dispatch_unrouted".equals(m.get("event"))
                && "commerce.pay".equals(m.get("tool"))));

        // 4) Closing the turn prevents replay of the same turnId.
        assertTrue(coord.closeTurn("turn-voice-1"));
        assertNull("Closed turnId must never be re-registered",
                coord.registerVoiceTurn("turn-voice-1", false, SESSION_UID, null, null));

        // 5) Entering PAUSED via ModeController immediately closes an active typed turn in OriginGate.
        assertNotNull(coord.registerTypedTurn("turn-typed-2", false, SESSION_UID));
        assertNotNull(coord.originGate().activeTurn("turn-typed-2"));
        assertTrue(mode.requestModeChange(AgentMode.PAUSED, ModeSource.QS_TILE, false).allowed());
        assertEquals(OriginGate.AgentMode.PAUSED, coord.originGate().mode());
        assertNull("Entering PAUSED must close active turns in OriginGate",
                coord.originGate().activeTurn("turn-typed-2"));
    }

    @Test
    public void handlesPublishRaceLockedChannelsNegativeUidNullAdaptersAndCorruptDeferFile() throws Exception {
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audit = new ArrayList<>();
        OwnerPresence presence = new OwnerPresence(clock::get, audit::add);
        presence.pinPhysicalPanel(7, "fts_panel");
        presence.onHumanUnlock();

        // Corrupt DeferQueue file fails closed to empty on startup.
        File deferFile = new File(tmp.newFolder("defer-corrupt"), "defer_queue.enc");
        java.nio.file.Files.write(deferFile.toPath(), new byte[] {1, 2, 3, 4});
        DeferQueue.Sealer failUnseal = new DeferQueue.Sealer() {
            @Override public byte[] seal(byte[] p) { return p; }
            @Override public byte[] unseal(byte[] c) throws java.io.IOException {
                throw new java.io.IOException("corrupt ciphertext");
            }
        };
        DeferQueue defer = new DeferQueue(deferFile, clock::get, audit::add,
                DeferQueue.DEFAULT_TTL_MS, "boot-7", failUnseal);
        assertEquals(0, defer.size());
        assertTrue(audit.stream().anyMatch(m -> "defer.load_failed".equals(m.get("event"))));

        // Simulate publish race: coordinator built with FULL while ModeController flips to PAUSED
        // before publish; atomic syncCurrentModeTo closes both missed-transition and stale-overwrite races.
        String[] raceStore = {AgentMode.PAUSED.wireValue()};
        ModeController pausedCtrl = new ModeController(
                new ModeController.ModeStore() {
                    @Override public String readModeWire() { return raceStore[0]; }
                    @Override public String writeModeWire(String w, String s) { raceStore[0] = w; return null; }
                },
                () -> false, ModeController.Hooks.NOOP, clock::get, audit::add);
        ActuatorTrustCoordinator coord = new ActuatorTrustCoordinator(
                AgentMode.FULL, presence, defer, () -> true, audit::add,
                null, null, null, null, TrustedPath.VerifiedEarcon.NOOP);
        pausedCtrl.syncCurrentModeTo(coord::onModeChanged);
        assertEquals(OriginGate.AgentMode.PAUSED, coord.originGate().mode());
        assertEquals(OriginGate.AgentMode.PAUSED, ActuatorTrustCoordinator.toGateMode(null));
        coord.onModeChanged(AgentMode.FULL);

        // Negative sessionUid fails closed.
        assertNull(coord.registerVoiceTurn("t-neg-v", false, -1, null, null));
        assertNull(coord.registerTypedTurn("t-neg-t", false, -1));
        assertNull(coord.registerDirectReplyTurn("t-neg-d", false, -1));

        // Locked TYPED is refused, while locked DIRECT_REPLY registers DIRECT_REPLY_LOCKED.
        assertNull(coord.registerTypedTurn("t-locked-typed", true, SESSION_UID));
        OriginGate.Turn directLocked = coord.registerDirectReplyTurn("t-locked-direct", true, SESSION_UID);
        assertNotNull(directLocked);
        assertEquals(OriginGate.Origin.DIRECT_REPLY_LOCKED, directLocked.origin());

        // With null TTS/VAD/UI adapters: absent owner defers; present owner fails closed (never dispatches).
        assertNotNull(coord.registerVoiceTurn("t-absent", false, SESSION_UID, null, null));
        TrustedPath.Outcome deferred = coord.trustedPath().execute(
                "t-absent", SESSION_UID, "comms.reply",
                new JSONObject().put("recipient_name", "Sam").put("body", "hi"),
                false, false, false, false);
        assertEquals(TrustedPath.Status.DEFERRED, deferred.status());
        assertEquals(1, defer.size());

        presence.onTouchEvent(7, "fts_panel", false, "touch");
        TrustedPath.Outcome failClosed = coord.trustedPath().execute(
                "t-absent", SESSION_UID, "comms.reply",
                new JSONObject().put("recipient_name", "Sam").put("body", "hi2"),
                false, false, false, false);
        assertEquals(TrustedPath.Status.FAILED, failClosed.status());
    }
}
