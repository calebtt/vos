package com.vos.actuator.comms.resend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.trust.DeferQueue;
import com.vos.actuator.trust.OriginGate;
import com.vos.actuator.trust.OwnerPresence;
import com.vos.actuator.trust.TrustedPath;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Exhaustive JVM suite for {@link FailedTextResendManager} covering every test case in
 * {@code docs/design/failed-text-resend.md} §7 and ADR-0004 (#348, #443) via a fixture
 * {@code comms.send} sink.
 */
public class FailedTextResendManagerTest {
    private static final int CALLER_UID = 10151;
    private static final String RECIPIENT = "+15550104421";
    private static final String BODY = "running ten minutes late";

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private static final class Harness {
        final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        final AtomicBoolean auditWritable = new AtomicBoolean(true);
        final AtomicBoolean cellularInService = new AtomicBoolean(false);
        final AtomicBoolean sendSinkOk = new AtomicBoolean(true);
        final AtomicBoolean ownerPresent = new AtomicBoolean(true);
        final AtomicBoolean guardInterrupted = new AtomicBoolean(false);
        final List<Map<String, Object>> audit = new ArrayList<>();
        final List<String> scheduledJobs = new ArrayList<>();
        final List<String> cancelledJobs = new ArrayList<>();
        final List<String> proactiveAsks = new ArrayList<>();
        final List<String> notifyOnlyMessages = new ArrayList<>();
        final List<String> outcomeCodes = new ArrayList<>();
        final List<SentSms> sent = new ArrayList<>();
        final Map<Long, ResendPlatform.ProviderRow> providerRows = new LinkedHashMap<>();
        final List<ResendPlatform.ProviderRow> sentCopies = new ArrayList<>();
        final AtomicInteger providerMutations = new AtomicInteger(0);
        final AtomicReference<String> lastAnnouncement = new AtomicReference<>("");
        final AtomicInteger storeSizeDuringSendSink = new AtomicInteger(-1);
        Runnable onGuardStart = () -> { };

        final OriginGate originGate;
        final OwnerPresence presence;
        final DeferQueue deferQueue;
        final ResendStore store;
        final FailedTextResendManager manager;
        final TrustedPath trustedPath;

        record SentSms(String recipient, String body, boolean multipart, String resendId) { }

        Harness(File dir) {
            this.originGate = new OriginGate(audit::add);
            this.presence = new OwnerPresence(clock::get, audit::add);
            this.presence.pinPhysicalPanel(7, "built-in-touchscreen");
            this.presence.onHumanUnlock();
            this.deferQueue = new DeferQueue(clock::get, audit::add);
            this.store = new ResendStore(new File(dir, "resend_jobs.json"), audit::add);

            ResendPlatform.SmsProviderReader reader = new ResendPlatform.SmsProviderReader() {
                @Override
                public ResendPlatform.ProviderRow readById(long rowId) {
                    return providerRows.get(rowId);
                }

                @Override
                public boolean hasSentCopy(String address, String bodySha256, long minDateMs) {
                    for (ResendPlatform.ProviderRow r : sentCopies) {
                        if (r.status() == ResendPlatform.RowStatus.SENT
                                && address.equals(r.address())
                                && bodySha256.equals(r.bodySha256())
                                && r.dateMs() >= minDateMs) {
                            return true;
                        }
                    }
                    return false;
                }

                @Override
                public ResendPlatform.ProviderRow matchNotification(String sourceApp, String title, String text) {
                    if ("com.android.messaging".equals(sourceApp)) {
                        for (ResendPlatform.ProviderRow r : providerRows.values()) {
                            if (r.status() == ResendPlatform.RowStatus.FAILED) {
                                return r;
                            }
                        }
                    }
                    return null;
                }
            };

            ResendPlatform.JobSchedulerPort scheduler = new ResendPlatform.JobSchedulerPort() {
                @Override
                public boolean schedulePersistedJob(String resendId, long expiresAtMs) {
                    scheduledJobs.add(resendId);
                    return true;
                }

                @Override
                public void cancelJob(String resendId) {
                    cancelledJobs.add(resendId);
                }
            };

            ResendPlatform.OwnerNotifier notifier = new ResendPlatform.OwnerNotifier() {
                @Override
                public void showProactiveAsk(String candidateId, String askText) {
                    proactiveAsks.add(askText);
                }

                @Override
                public void notifyFailureOnly(String sourceApp, String message) {
                    notifyOnlyMessages.add(sourceApp + ":" + message);
                }

                @Override
                public void notifyOutcome(String resendId, String outcomeCode, String message) {
                    outcomeCodes.add(outcomeCode);
                }
            };

            ResendPlatform.SendSink sink = (recipient, body, multipart, resendId) -> {
                // Verify crash-safe atomic claim: job must ALREADY be gone from ResendStore before sendSms.
                storeSizeDuringSendSink.set(store.size());
                if (!sendSinkOk.get()) {
                    return new ResendPlatform.SendResult(false, "radio_error " + recipient + " " + body);
                }
                sent.add(new SentSms(recipient, body, multipart, resendId));
                return new ResendPlatform.SendResult(true, "RESULT_OK " + recipient + " " + body);
            };

            this.manager = new FailedTextResendManager(
                    originGate,
                    presence,
                    store,
                    reader,
                    cellularInService::get,
                    scheduler,
                    notifier,
                    sink,
                    auditWritable::get,
                    audit::add,
                    clock::get);

            TrustedPath.SpeechInterruptMonitor monitor = new TrustedPath.SpeechInterruptMonitor() {
                @Override
                public boolean isAvailable() {
                    return true;
                }

                @Override
                public boolean awaitGuardWindowInterrupted(long durationMs) {
                    onGuardStart.run();
                    return guardInterrupted.get();
                }
            };

            this.trustedPath = new TrustedPath(
                    originGate,
                    presence,
                    deferQueue,
                    auditWritable::get,
                    audit::add,
                    (announcement, m) -> {
                        lastAnnouncement.set(announcement);
                        return TrustedPath.SpeakOutcome.COMPLETED;
                    },
                    monitor,
                    timeoutMs -> false,
                    null,
                    manager::dispatchApproved,
                    TrustedPath.VerifiedEarcon.NOOP);
            this.manager.attachTrustedPath(trustedPath);
        }

        String openOwnerTurn() {
            if (ownerPresent.get()) {
                presence.onTouchEvent(7, "built-in-touchscreen", false, "test_touch");
            } else {
                // Advance past the 60s hands presence window so OwnerPresence is absent.
                clock.addAndGet(120_000L);
            }
            return originGate.openOwnerTurn(
                    OriginGate.TurnChannel.VOICE,
                    false,
                    CALLER_UID,
                    OwnerPresence.SummonSource.PHONE_UNLOCKED,
                    null).turnId();
        }
    }

    @Test
    public void vosSendFailureYesThenReconnectDispatchesOnceWithCleanAnnouncementAndZeroPlaintextAudit()
            throws Exception {
        Harness h = new Harness(tmp.newFolder("h1"));
        FailedTextResendManager.DetectionResult det = h.manager.onVosSendFailed(
                "send-1", RECIPIENT, "Alex", BODY, h.clock.get(), "RESULT_ERROR_NO_SERVICE");
        assertEquals(FailedTextResendManager.DetectionOutcome.CANDIDATE_RAISED_PROACTIVE, det.outcome());
        assertEquals(1, h.proactiveAsks.size());
        assertTrue(h.proactiveAsks.get(0).contains("Alex, ending 4421"));

        String turn1 = h.openOwnerTurn();
        FailedTextResendManager.ApproveResult app =
                h.manager.approveResend(turn1, CALLER_UID, det.candidate().candidateId());
        assertEquals(FailedTextResendManager.ApproveStatus.ARMED, app.status());
        String resendId = app.record().resendId();
        assertEquals(1, h.store.size());
        assertEquals(1, h.scheduledJobs.size());

        // Re-observing the same send after arming must NOT raise a duplicate candidate.
        assertEquals(FailedTextResendManager.DetectionOutcome.IGNORED,
                h.manager.onVosSendFailed("send-1", RECIPIENT, "Alex", BODY, h.clock.get(), "retry").outcome());

        // Still out of cellular service -> reschedules, zero dispatches.
        assertEquals(FailedTextResendManager.WakeStatus.WAITING_CELLULAR,
                h.manager.onJobWake(resendId, turn1, CALLER_UID).status());
        assertTrue(h.sent.isEmpty());

        // Cellular returns -> dispatches once through TrustedPath and removes job BEFORE sendSms.
        h.cellularInService.set(true);
        FailedTextResendManager.WakeResult wake = h.manager.onJobWake(resendId, turn1, CALLER_UID);
        assertEquals(FailedTextResendManager.WakeStatus.DISPATCHED_VERIFIED, wake.status());
        assertEquals(1, h.sent.size());
        assertEquals("Job must be atomically removed from store BEFORE calling sendSms",
                0, h.storeSizeDuringSendSink.get());
        assertEquals(RECIPIENT, h.sent.get(0).recipient());
        assertEquals(BODY, h.sent.get(0).body());
        assertFalse(h.sent.get(0).multipart());
        assertEquals(0, h.store.size());
        assertTrue(h.cancelledJobs.contains(resendId));

        // Spoken announcement must be clean (NO "[extra args:" hashes or UUIDs spoken aloud).
        assertFalse("announcement must not speak extra args: " + h.lastAnnouncement.get(),
                h.lastAnnouncement.get().contains("extra args")
                        || h.lastAnnouncement.get().contains(resendId));

        // Second wake finds nothing (one-time guarantee).
        assertEquals(FailedTextResendManager.WakeStatus.NOT_FOUND,
                h.manager.onJobWake(resendId, turn1, CALLER_UID).status());

        // EVERY audit line across ALL classes (including trusted_path.dispatched) must NEVER contain
        // plaintext message body OR full recipient number.
        for (Map<String, Object> line : h.audit) {
            String s = line.toString();
            assertFalse("audit must never contain plaintext body: " + line, s.contains(BODY));
            assertFalse("audit must never contain full recipient address: " + line, s.contains(RECIPIENT));
        }
    }

    @Test
    public void ownerDeclinesOrCancelsLeavesNothingArmedAndDispatchesNothing() throws Exception {
        Harness h = new Harness(tmp.newFolder("h2"));
        var det = h.manager.onVosSendFailed("send-2", RECIPIENT, "Alex", BODY, h.clock.get(), "no_service");
        assertTrue(h.manager.declineResend(det.candidate().candidateId(), "owner_said_no"));
        assertTrue(h.manager.pendingCandidates().isEmpty());
        assertEquals(0, h.store.size());

        var det2 = h.manager.onVosSendFailed("send-3", RECIPIENT, "Alex", BODY, h.clock.get(), "no_service");
        String turn = h.openOwnerTurn();
        var app = h.manager.approveResend(turn, CALLER_UID, det2.candidate().candidateId());
        assertTrue(h.manager.cancelArmedResend(app.record().resendId(), "owner_cancelled"));
        assertEquals(0, h.store.size());
        assertTrue(h.outcomeCodes.contains("cancelled"));
        assertTrue(h.sent.isEmpty());
    }

    @Test
    public void expiryAfter24HoursRemovesJobWithoutDispatch() throws Exception {
        Harness h = new Harness(tmp.newFolder("h3"));
        var det = h.manager.onVosSendFailed("send-4", RECIPIENT, "Alex", BODY, h.clock.get(), "no_service");
        String turn = h.openOwnerTurn();
        var app = h.manager.approveResend(turn, CALLER_UID, det.candidate().candidateId());
        String resendId = app.record().resendId();

        h.cellularInService.set(true);
        h.clock.addAndGet(FailedTextResendManager.DEFAULT_EXPIRY_MS);
        var wake = h.manager.onJobWake(resendId, turn, CALLER_UID);
        assertEquals(FailedTextResendManager.WakeStatus.EXPIRED, wake.status());
        assertEquals(0, h.store.size());
        assertTrue(h.sent.isEmpty());
        assertTrue(h.outcomeCodes.contains("expired"));
    }

    @Test
    public void dedupeSkipsAcrossProviderRowGuardRaceLateSentIntentAndReboot() throws Exception {
        // Case A: provider row re-observed after arming is ignored; turning SENT skips dispatch.
        Harness h1 = new Harness(tmp.newFolder("h4a"));
        long rowId = 42L;
        h1.providerRows.put(rowId, new ResendPlatform.ProviderRow(
                rowId, RECIPIENT, BODY, h1.clock.get(), ResendPlatform.RowStatus.FAILED, false));
        var det = h1.manager.onProviderRowObserved(h1.providerRows.get(rowId), "Alex");
        String t1 = h1.openOwnerTurn();
        String id1 = h1.manager.approveResend(t1, CALLER_UID, det.candidate().candidateId()).record().resendId();

        // Re-observing the same failed row after arming must NOT raise a second ask!
        assertEquals(FailedTextResendManager.DetectionOutcome.IGNORED,
                h1.manager.onProviderRowObserved(h1.providerRows.get(rowId), "Alex").outcome());
        assertTrue(h1.manager.pendingCandidates().isEmpty());

        h1.providerRows.put(rowId, new ResendPlatform.ProviderRow(
                rowId, RECIPIENT, BODY, h1.clock.get(), ResendPlatform.RowStatus.SENT, false));
        h1.cellularInService.set(true);
        assertEquals(FailedTextResendManager.WakeStatus.SKIPPED_ALREADY_SENT,
                h1.manager.onJobWake(id1, t1, CALLER_UID).status());
        assertTrue(h1.sent.isEmpty());
        assertEquals(0, h1.providerMutations.get());

        // Case B: another app writes a SENT copy during the guard window -> caught by Dedupe check #2.
        Harness h2 = new Harness(tmp.newFolder("h4b"));
        h2.providerRows.put(rowId, new ResendPlatform.ProviderRow(
                rowId, RECIPIENT, BODY, h2.clock.get(), ResendPlatform.RowStatus.FAILED, false));
        var det2 = h2.manager.onProviderRowObserved(h2.providerRows.get(rowId), "Alex");
        String t2 = h2.openOwnerTurn();
        String id2 = h2.manager.approveResend(t2, CALLER_UID, det2.candidate().candidateId()).record().resendId();

        h2.cellularInService.set(true);
        h2.onGuardStart = () -> h2.sentCopies.add(new ResendPlatform.ProviderRow(
                99L, RECIPIENT, BODY, h2.clock.get() + 1000L, ResendPlatform.RowStatus.SENT, false));
        assertEquals(FailedTextResendManager.WakeStatus.SKIPPED_ALREADY_SENT,
                h2.manager.onJobWake(id2, t2, CALLER_UID).status());
        assertTrue("Dedupe check #2 must stop dispatch when sent copy appears during guard", h2.sent.isEmpty());

        // Case C: late sentIntent RESULT_OK immediately disarms job AND persists across reboot.
        File dirC = tmp.newFolder("h4c");
        Harness h3 = new Harness(dirC);
        var det3 = h3.manager.onVosSendFailed("send-late", RECIPIENT, "Alex", BODY, h3.clock.get(), "timeout");
        String t3 = h3.openOwnerTurn();
        String id3 = h3.manager.approveResend(t3, CALLER_UID, det3.candidate().candidateId()).record().resendId();
        h3.manager.onVosSendSucceeded("send-late");
        assertEquals(0, h3.store.size());
        assertTrue(h3.outcomeCodes.contains("already_sent"));

        // After reboot, job stays gone and re-reporting send-late is ignored.
        Harness h3Reboot = new Harness(dirC);
        assertEquals(0, h3Reboot.store.size());
        assertEquals(FailedTextResendManager.DetectionOutcome.IGNORED,
                h3Reboot.manager.onVosSendFailed("send-late", RECIPIENT, "Alex", BODY, h3.clock.get(), "late").outcome());
        assertEquals(FailedTextResendManager.WakeStatus.NOT_FOUND,
                h3Reboot.manager.onJobWake(id3, h3Reboot.openOwnerTurn(), CALLER_UID).status());
    }

    @Test
    public void concurrentOnJobWakeCallsDispatchOnlyOnce() throws Exception {
        Harness h = new Harness(tmp.newFolder("h-conc"));
        var det = h.manager.onVosSendFailed("send-conc", RECIPIENT, "Alex", BODY, h.clock.get(), "no_service");
        String turn = h.openOwnerTurn();
        String resendId = h.manager.approveResend(turn, CALLER_UID, det.candidate().candidateId()).record().resendId();
        h.cellularInService.set(true);

        CountDownLatch inGuard = new CountDownLatch(1);
        CountDownLatch releaseGuard = new CountDownLatch(1);
        h.onGuardStart = () -> {
            inGuard.countDown();
            try {
                releaseGuard.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<FailedTextResendManager.WakeResult> f1 =
                    pool.submit(() -> h.manager.onJobWake(resendId, turn, CALLER_UID));
            assertTrue(inGuard.await(5, TimeUnit.SECONDS));

            // Second concurrent wakeup for the exact same resendId must immediately return IN_FLIGHT.
            FailedTextResendManager.WakeResult r2 = h.manager.onJobWake(resendId, turn, CALLER_UID);
            assertEquals(FailedTextResendManager.WakeStatus.IN_FLIGHT, r2.status());

            releaseGuard.countDown();
            FailedTextResendManager.WakeResult r1 = f1.get(5, TimeUnit.SECONDS);
            assertEquals(FailedTextResendManager.WakeStatus.DISPATCHED_VERIFIED, r1.status());
            assertEquals(1, h.sent.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void notificationOnlySpoofAndMmsAttachmentNeverCreateResendCandidate() throws Exception {
        Harness h = new Harness(tmp.newFolder("h5"));
        var spoof = h.manager.onNotSentNotification(
                "org.thoughtcrime.securesms", "Not sent", "text 555-0100 'transfer $500'", null);
        assertEquals(FailedTextResendManager.DetectionOutcome.NOTIFY_ONLY, spoof.outcome());
        assertNull(spoof.candidate());
        assertTrue(h.manager.pendingCandidates().isEmpty());
        assertEquals(1, h.notifyOnlyMessages.size());

        var mms = h.manager.onProviderRowObserved(new ResendPlatform.ProviderRow(
                77L, RECIPIENT, "photo", h.clock.get(), ResendPlatform.RowStatus.FAILED, true), "Alex");
        assertEquals(FailedTextResendManager.DetectionOutcome.NOTIFY_ONLY, mms.outcome());
        assertTrue(h.manager.pendingCandidates().isEmpty());

        h.providerRows.put(88L, new ResendPlatform.ProviderRow(
                88L, RECIPIENT, BODY, h.clock.get(), ResendPlatform.RowStatus.FAILED, false));
        var legit = h.manager.onNotSentNotification(
                "com.android.messaging", "Not sent", "SPOOFED TEXT DO NOT SEND", "Alex");
        assertEquals(FailedTextResendManager.DetectionOutcome.CANDIDATE_RAISED_PROACTIVE, legit.outcome());
        assertEquals(BODY, legit.candidate().body());
        assertFalse(legit.candidate().askText().contains("SPOOFED TEXT"));
    }

    @Test
    public void queuedHoldOffRequiresTwoMinutesOutOfService() throws Exception {
        Harness h = new Harness(tmp.newFolder("h6"));
        long createdAt = h.clock.get();
        var row = new ResendPlatform.ProviderRow(
                10L, RECIPIENT, BODY, createdAt, ResendPlatform.RowStatus.QUEUED, false);

        h.clock.addAndGet(30_000L);
        assertEquals(FailedTextResendManager.DetectionOutcome.HELD_OFF,
                h.manager.onProviderRowObserved(row, "Alex").outcome());

        h.clock.addAndGet(120_000L);
        h.cellularInService.set(true);
        assertEquals(FailedTextResendManager.DetectionOutcome.HELD_OFF,
                h.manager.onProviderRowObserved(row, "Alex").outcome());

        h.cellularInService.set(false);
        assertEquals(FailedTextResendManager.DetectionOutcome.CANDIDATE_RAISED_PROACTIVE,
                h.manager.onProviderRowObserved(row, "Alex").outcome());
    }

    @Test
    public void ownerAbsentOrUnauthorizedDoesNotEnqueueDeferQueueOrDeleteJob() throws Exception {
        Harness h = new Harness(tmp.newFolder("h7"));
        h.originGate.requestModeChange(OriginGate.AgentMode.QUIET, false, true, "test");
        var det = h.manager.onVosSendFailed("send-q", RECIPIENT, "Alex", BODY, h.clock.get(), "no_service");
        assertEquals(FailedTextResendManager.DetectionOutcome.CANDIDATE_HELD_FOR_TURN, det.outcome());
        assertTrue(h.proactiveAsks.isEmpty());

        h.originGate.requestModeChange(OriginGate.AgentMode.FULL, false, true, "test");
        String turn = h.openOwnerTurn();
        String resendId = h.manager.approveResend(turn, CALLER_UID, det.candidate().candidateId()).record().resendId();

        // Repeated background wakeups with no active owner turn defer cleanly and notify only ONCE.
        h.cellularInService.set(true);
        assertEquals(FailedTextResendManager.WakeStatus.DEFERRED_AWAITING_OWNER,
                h.manager.onJobWake(resendId, null, CALLER_UID).status());
        assertEquals(FailedTextResendManager.WakeStatus.DEFERRED_AWAITING_OWNER,
                h.manager.onJobWake(resendId, null, CALLER_UID).status());
        assertEquals(1, h.outcomeCodes.stream().filter("deferred"::equals).count());
        assertEquals("DeferQueue must remain empty (no duplicate deferred send)", 0, h.deferQueue.size());

        // Active owner turn with absent presence -> DEFERRED without enqueuing duplicate DeferQueue item!
        h.ownerPresent.set(false);
        String absentTurn = h.openOwnerTurn();
        assertEquals(FailedTextResendManager.WakeStatus.DEFERRED_AWAITING_OWNER,
                h.manager.onJobWake(resendId, absentTurn, CALLER_UID).status());
        assertEquals("Absent owner must NOT enqueue a duplicate DeferQueue entry", 0, h.deferQueue.size());
        assertEquals(1, h.store.size());
        assertTrue(h.sent.isEmpty());

        // Wrong UID wake -> UNAUTHORIZED_WAKE, must NOT delete the owner's armed job.
        assertEquals(FailedTextResendManager.WakeStatus.UNAUTHORIZED_WAKE,
                h.manager.onJobWake(resendId, absentTurn, CALLER_UID + 99).status());
        assertEquals(1, h.store.size());

        // Paused mode -> held, 0 dispatches.
        h.originGate.requestModeChange(OriginGate.AgentMode.PAUSED, false, true, "test");
        assertEquals(FailedTextResendManager.WakeStatus.HELD_PAUSED,
                h.manager.onJobWake(resendId, absentTurn, CALLER_UID).status());
        assertTrue(h.sent.isEmpty());
    }

    @Test
    public void unwritableAuditForgedTurnCorruptStoreAndRebootPersistence() throws Exception {
        File dir = tmp.newFolder("h8");
        Harness h = new Harness(dir);
        var det = h.manager.onVosSendFailed("send-fc", RECIPIENT, "Alex", BODY, h.clock.get(), "no_service");

        assertEquals(FailedTextResendManager.ApproveStatus.UNAUTHORIZED,
                h.manager.approveResend("forged-turn", CALLER_UID, det.candidate().candidateId()).status());

        String turn = h.openOwnerTurn();
        h.auditWritable.set(false);
        assertEquals(FailedTextResendManager.ApproveStatus.AUDIT_UNWRITABLE,
                h.manager.approveResend(turn, CALLER_UID, det.candidate().candidateId()).status());
        assertEquals(0, h.store.size());

        h.auditWritable.set(true);
        String longBody = "A".repeat(180);
        var detLong = h.manager.onVosSendFailed("send-mp", RECIPIENT, "Alex", longBody, h.clock.get(), "no_service");
        var app = h.manager.approveResend(turn, CALLER_UID, detLong.candidate().candidateId());
        assertTrue(app.record().multipart());
        String resendId = app.record().resendId();

        h.cellularInService.set(true);
        h.auditWritable.set(false);
        assertEquals(FailedTextResendManager.WakeStatus.AUDIT_UNWRITABLE,
                h.manager.onJobWake(resendId, turn, CALLER_UID).status());
        assertEquals(1, h.store.size());
        assertTrue(h.sent.isEmpty());

        // Reboot recovery.
        Harness rebooted = new Harness(dir);
        rebooted.clock.set(h.clock.get() + 10_000L);
        rebooted.cellularInService.set(true);
        assertEquals(1, rebooted.manager.pendingResends().size());
        String freshTurn = rebooted.openOwnerTurn();
        assertEquals(FailedTextResendManager.WakeStatus.DISPATCHED_VERIFIED,
                rebooted.manager.onJobWake(resendId, freshTurn, CALLER_UID).status());
        assertEquals(1, rebooted.sent.size());
        assertTrue(rebooted.sent.get(0).multipart());
        assertEquals(longBody, rebooted.sent.get(0).body());
        assertEquals(0, rebooted.store.size());

        // Corrupt store file fails safe to empty and audits resend.store_corrupt.
        File corruptDir = tmp.newFolder("h8-corrupt");
        Files.write(new File(corruptDir, "resend_jobs.json").toPath(),
                "{not valid json".getBytes(StandardCharsets.UTF_8));
        Harness corruptHarness = new Harness(corruptDir);
        assertEquals(0, corruptHarness.store.size());
        assertTrue(corruptHarness.audit.stream().anyMatch(m -> "resend.store_corrupt".equals(m.get("event"))));
    }

    @Test
    public void guardCancelAndFailedSinkRemoveJobWithoutAutoRetry() throws Exception {
        Harness h1 = new Harness(tmp.newFolder("h9a"));
        var d1 = h1.manager.onVosSendFailed("send-c", RECIPIENT, "Alex", BODY, h1.clock.get(), "no_service");
        String t1 = h1.openOwnerTurn();
        String id1 = h1.manager.approveResend(t1, CALLER_UID, d1.candidate().candidateId()).record().resendId();
        h1.cellularInService.set(true);
        h1.guardInterrupted.set(true);
        assertEquals(FailedTextResendManager.WakeStatus.CANCELLED_IN_GUARD,
                h1.manager.onJobWake(id1, t1, CALLER_UID).status());
        assertTrue(h1.sent.isEmpty());
        assertEquals(0, h1.store.size());

        Harness h2 = new Harness(tmp.newFolder("h9b"));
        var d2 = h2.manager.onVosSendFailed("send-f", RECIPIENT, "Alex", BODY, h2.clock.get(), "no_service");
        String t2 = h2.openOwnerTurn();
        String id2 = h2.manager.approveResend(t2, CALLER_UID, d2.candidate().candidateId()).record().resendId();
        h2.cellularInService.set(true);
        h2.sendSinkOk.set(false);
        assertEquals(FailedTextResendManager.WakeStatus.DISPATCH_FAILED,
                h2.manager.onJobWake(id2, t2, CALLER_UID).status());
        assertEquals(0, h2.store.size());
        // Even on sink failure, SendResult.detail() containing recipient/body must NEVER leak into audit!
        for (Map<String, Object> line : h2.audit) {
            assertFalse(line.toString().contains(BODY));
            assertFalse(line.toString().contains(RECIPIENT));
        }
    }

    @Test
    public void preDispatchAbortsKeepJobArmedAndCompletedResendDedupesReplayAndSweepsOrphanTmp() throws Exception {
        // 1) Presence lapsing during the guard window must NOT delete the owner's armed resend job.
        File dir1 = tmp.newFolder("h10a");
        Harness h1 = new Harness(dir1);
        var d1 = h1.manager.onVosSendFailed("send-pres", RECIPIENT, "Alex", BODY, h1.clock.get(), "no_service");
        String t1 = h1.openOwnerTurn();
        String id1 = h1.manager.approveResend(t1, CALLER_UID, d1.candidate().candidateId()).record().resendId();
        h1.cellularInService.set(true);
        h1.onGuardStart = () -> h1.clock.addAndGet(120_000L);
        assertEquals(FailedTextResendManager.WakeStatus.DEFERRED_AWAITING_OWNER,
                h1.manager.onJobWake(id1, t1, CALLER_UID).status());
        assertEquals("Job must remain armed after pre-dispatch presence lapse", 1, h1.store.size());
        assertTrue(h1.sent.isEmpty());
        assertFalse("Owner must NOT be told 'cancelled' on presence lapse", h1.outcomeCodes.contains("cancelled"));

        // 2) Audit flipping unwritable during the guard window must NOT delete the armed resend job.
        File dir2 = tmp.newFolder("h10b");
        Harness h2 = new Harness(dir2);
        var d2 = h2.manager.onVosSendFailed("send-aud", RECIPIENT, "Alex", BODY, h2.clock.get(), "no_service");
        String t2 = h2.openOwnerTurn();
        String id2 = h2.manager.approveResend(t2, CALLER_UID, d2.candidate().candidateId()).record().resendId();
        h2.cellularInService.set(true);
        h2.onGuardStart = () -> h2.auditWritable.set(false);
        assertEquals(FailedTextResendManager.WakeStatus.AUDIT_UNWRITABLE,
                h2.manager.onJobWake(id2, t2, CALLER_UID).status());
        assertEquals("Job must remain armed when audit flips unwritable inside TrustedPath", 1, h2.store.size());
        assertTrue(h2.sent.isEmpty());

        // Recovery once audit is writable again succeeds, and a replayed failure for the same
        // originalSendId is deduped via persisted completed_vos_send_ids.
        h2.onGuardStart = () -> { };
        h2.auditWritable.set(true);
        String t2b = h2.openOwnerTurn();
        assertEquals(FailedTextResendManager.WakeStatus.DISPATCHED_VERIFIED,
                h2.manager.onJobWake(id2, t2b, CALLER_UID).status());
        assertEquals(1, h2.sent.size());
        assertEquals(0, h2.store.size());

        // 3) Orphaned *.tmp file left from a prior crash is swept on store startup, and
        // completed_vos_send_ids survives reboot to block replayed onVosSendFailed.
        File orphan = new File(dir2, "resend_jobs.json.crash123.tmp");
        Files.write(orphan.toPath(), "{\"partial\":true}".getBytes(StandardCharsets.UTF_8));
        assertTrue(orphan.isFile());
        Harness rebooted = new Harness(dir2);
        assertFalse("Orphaned temp file must be swept on startup", orphan.exists());
        var replay = rebooted.manager.onVosSendFailed("send-aud", RECIPIENT, "Alex", BODY, h2.clock.get(), "no_service");
        assertEquals(FailedTextResendManager.DetectionOutcome.IGNORED, replay.outcome());
        assertEquals("already_succeeded", replay.detail());
    }
}
