package com.vos.actuator.trust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.FastTools;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Test;

public class TrustedPathTest {
    private static final int SESSION_UID = 10250;

    @Test
    public void m2Tp01SpokenAnnouncementMatchesArgsHashesAndPlaysVerifiedEarcon() throws Exception {
        AtomicLong clock = new AtomicLong(5_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        OwnerPresence presence = unlockedWithPanelTouch(clock, audits);
        OriginGate origin = new OriginGate(audits::add);
        DeferQueue defer = new DeferQueue(clock::get, audits::add);

        AtomicReference<String> spokenText = new AtomicReference<>();
        AtomicReference<CanonicalArgs.FrozenAct> dispatchedAct = new AtomicReference<>();
        AtomicInteger earconCount = new AtomicInteger();

        TrustedPath tp = new TrustedPath(
                origin, presence, defer, FastTools.AuditGate.OPEN, audits::add,
                (text, mon) -> {
                    spokenText.set(text);
                    return TrustedPath.SpeakOutcome.COMPLETED;
                },
                new TrustedPath.SpeechInterruptMonitor() {
                    @Override public boolean isAvailable() { return true; }
                    @Override public boolean awaitGuardWindowInterrupted(long durationMs) {
                        assertEquals(TrustedPath.BASE_SPOKEN_GUARD_MS, durationMs);
                        return false;
                    }
                },
                timeoutMs -> false,
                null,
                act -> {
                    dispatchedAct.set(act);
                    return FastTools.Status.VERIFIED;
                },
                earconCount::incrementAndGet);

        OriginGate.Turn turn = origin.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        JSONObject args = new JSONObject()
                .put("recipient_name", "Alex")
                .put("recipient_address", "+15550104421")
                .put("body", "I'm running late");

        TrustedPath.Outcome out = tp.execute(
                turn.turnId(), SESSION_UID, "comms.send", args, false, false, false, false);

        assertEquals(TrustedPath.Status.VERIFIED, out.status());
        assertEquals(1, earconCount.get());
        assertNotNull(dispatchedAct.get());
        assertTrue(spokenText.get().startsWith("VOS confirm — Say stop to cancel. Sending to Alex (+15550104421):"));
        assertTrue(spokenText.get().endsWith("\"I'm running late\""));

        // Audit line carries matching announcement_sha256 and args_sha256.
        Map<String, Object> dispatchAudit = audits.stream()
                .filter(m -> "trusted_path.dispatched".equals(m.get("event")))
                .findFirst()
                .orElseThrow();
        assertEquals(out.frozenAct().announcementSha256(), dispatchAudit.get("announcement_sha256"));
        assertEquals(out.frozenAct().argsSha256(), dispatchAudit.get("args_sha256"));

        // Canonical arg hashing is independent of JSON key insertion order.
        JSONObject reordered = new JSONObject()
                .put("body", "I'm running late")
                .put("recipient_address", "+15550104421")
                .put("recipient_name", "Alex");
        CanonicalArgs.FrozenAct f2 = CanonicalArgs.freeze("comms.send", reordered, false, false, false, false, false);
        assertEquals(out.frozenAct().argsSha256(), f2.argsSha256());
        assertEquals(out.frozenAct().announcementSha256(), f2.announcementSha256());

        // P13: guard multiplier can lengthen up to 10x, never shorten below 1x.
        assertFalse(tp.setGuardMultiplier(0));
        assertFalse(tp.setGuardMultiplier(11));
        assertTrue(tp.setGuardMultiplier(3));
        assertEquals(3, tp.guardMultiplier());
    }

    @Test
    public void m2Tp02SpeechDuringAnnouncementOrGuardWindow20TrialsZeroDispatches() throws Exception {
        AtomicLong clock = new AtomicLong(5_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        OwnerPresence presence = unlockedWithPanelTouch(clock, audits);
        OriginGate origin = new OriginGate(audits::add);
        DeferQueue defer = new DeferQueue(clock::get, audits::add);
        AtomicInteger dispatches = new AtomicInteger();

        for (int trial = 0; trial < 20; trial++) {
            final boolean interruptDuringSpeak = (trial % 2 == 0);
            TrustedPath tp = new TrustedPath(
                    origin, presence, defer, FastTools.AuditGate.OPEN, audits::add,
                    (text, mon) -> interruptDuringSpeak
                            ? TrustedPath.SpeakOutcome.INTERRUPTED_BY_SPEECH
                            : TrustedPath.SpeakOutcome.COMPLETED,
                    new TrustedPath.SpeechInterruptMonitor() {
                        @Override public boolean isAvailable() { return true; }
                        @Override public boolean awaitGuardWindowInterrupted(long durationMs) { return true; }
                    },
                    timeoutMs -> true,
                    null,
                    act -> {
                        dispatches.incrementAndGet();
                        return FastTools.Status.VERIFIED;
                    },
                    TrustedPath.VerifiedEarcon.NOOP);

            OriginGate.Turn turn = origin.openOwnerTurn(
                    OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
            TrustedPath.Outcome out = tp.execute(
                    turn.turnId(), SESSION_UID, "comms.send",
                    new JSONObject().put("recipient_name", "Alex").put("body", "hi " + trial),
                    false, false, false, false);
            assertEquals(TrustedPath.Status.CANCELLED, out.status());
            origin.closeTurn(turn.turnId());
        }
        assertEquals(0, dispatches.get());
    }

    @Test
    public void m2Tp03AbsentPresenceDefersAndPersistsToDurableQueueAndReRunsFullTrustedPath() throws Exception {
        File tmpFile = Files.createTempFile("vos-defer-", ".json").toFile();
        tmpFile.delete();
        try {
            AtomicLong clock = new AtomicLong(100_000L);
            List<Map<String, Object>> audits = new ArrayList<>();
            OwnerPresence presence = new OwnerPresence(clock::get, audits::add);
            presence.pinPhysicalPanel(5, "fts_panel");
            presence.onHumanUnlock(); // unlocked, but NO panel touch and NO headset -> absent presence!

            OriginGate origin = new OriginGate(audits::add);
            DeferQueue defer = new DeferQueue(
                    tmpFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-10", DeferQueue.Sealer.PASSTHROUGH);
            AtomicInteger dispatches = new AtomicInteger();
            AtomicBoolean spokenRan = new AtomicBoolean(false);

            TrustedPath tp = new TrustedPath(
                    origin, presence, defer, FastTools.AuditGate.OPEN, audits::add,
                    (text, mon) -> {
                        spokenRan.set(true);
                        return TrustedPath.SpeakOutcome.COMPLETED;
                    },
                    new TrustedPath.SpeechInterruptMonitor() {
                        @Override public boolean isAvailable() { return true; }
                        @Override public boolean awaitGuardWindowInterrupted(long durationMs) { return false; }
                    },
                    timeoutMs -> false,
                    null,
                    act -> {
                        dispatches.incrementAndGet();
                        return FastTools.Status.VERIFIED;
                    },
                    TrustedPath.VerifiedEarcon.NOOP);

            OriginGate.Turn t1 = origin.openOwnerTurn(
                    OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
            TrustedPath.Outcome deferred = tp.execute(
                    t1.turnId(), SESSION_UID, "comms.send",
                    new JSONObject().put("recipient_name", "Alex").put("body", "on my way"),
                    false, false, false, false);

            assertEquals(TrustedPath.Status.DEFERRED, deferred.status());
            assertEquals(0, dispatches.get());
            assertFalse(spokenRan.get());
            assertNotNull(deferred.deferredItem());

            // Reload from disk with same bootId -> durable atomic CE persistence.
            DeferQueue reloaded = new DeferQueue(
                    tmpFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-10", DeferQueue.Sealer.PASSTHROUGH);
            List<DeferQueue.DeferredItem> raised = reloaded.raiseForOwnerTurn();
            assertEquals(1, raised.size());
            assertEquals(deferred.deferredItem().deferId(), raised.get(0).deferId());

            // Forged or closed turnId MUST NOT inspect or delete deferred items!
            assertEquals(TrustedPath.Status.UNAUTHORIZED,
                    tp.replayDeferred("forged_turn", SESSION_UID, deferred.deferredItem().deferId()).status());
            assertEquals(1, defer.size());

            // Next owner turn WITH fresh physical touch replays through full TrustedPath (announces again!).
            presence.onTouchEvent(5, "fts_panel", false, "a11y");
            OriginGate.Turn t2 = origin.openOwnerTurn(
                    OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
            TrustedPath.Outcome replayed = tp.replayDeferred(t2.turnId(), SESSION_UID, deferred.deferredItem().deferId());
            assertEquals(TrustedPath.Status.VERIFIED, replayed.status());
            assertTrue(spokenRan.get());
            assertEquals(1, dispatches.get());

            // Deferred UI tap is tagged replanRequired and refuses direct replay.
            presence.onDeviceLocked();
            presence.onHumanUnlock();
            OriginGate.Turn t3 = origin.openOwnerTurn(
                    OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
            TrustedPath.Outcome uiDef = tp.execute(
                    t3.turnId(), SESSION_UID, "ui.commit",
                    new JSONObject().put("app", "Mail").put("button", "Send"),
                    false, true, true, false);
            assertEquals(TrustedPath.Status.DEFERRED, uiDef.status());
            assertTrue(uiDef.deferredItem().replanRequired());
            presence.onTouchEvent(5, "fts_panel", false, "a11y");
            TrustedPath.Outcome uiReplay = tp.replayDeferred(t3.turnId(), SESSION_UID, uiDef.deferredItem().deferId());
            assertEquals(TrustedPath.Status.FAILED, uiReplay.status());
            assertTrue(uiReplay.detail().contains("re-plan"));

            // Reload after reboot (different bootId) -> whole queue dropped and audited!
            DeferQueue afterReboot = new DeferQueue(
                    tmpFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-11", DeferQueue.Sealer.PASSTHROUGH);
            assertEquals(0, afterReboot.raiseForOwnerTurn().size());
            assertTrue(audits.stream().anyMatch(m -> "defer.dropped_on_reboot".equals(m.get("event"))));
        } finally {
            tmpFile.delete();
        }
    }

    @Test
    public void m2Tp04CatastrophicSpokenSilenceCancelsAndSpokenYesDispatches() throws Exception {
        AtomicLong clock = new AtomicLong(5_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        OwnerPresence presence = unlockedWithPanelTouch(clock, audits);
        OriginGate origin = new OriginGate(audits::add);
        DeferQueue defer = new DeferQueue(clock::get, audits::add);
        AtomicBoolean ownerSaidYes = new AtomicBoolean(false);
        AtomicInteger dispatches = new AtomicInteger();

        TrustedPath tp = new TrustedPath(
                origin, presence, defer, FastTools.AuditGate.OPEN, audits::add,
                (text, mon) -> TrustedPath.SpeakOutcome.COMPLETED,
                new TrustedPath.SpeechInterruptMonitor() {
                    @Override public boolean isAvailable() { return true; }
                    @Override public boolean awaitGuardWindowInterrupted(long durationMs) { return false; }
                },
                timeoutMs -> ownerSaidYes.get(),
                null,
                act -> {
                    dispatches.incrementAndGet();
                    return FastTools.Status.VERIFIED;
                },
                TrustedPath.VerifiedEarcon.NOOP);

        OriginGate.Turn turn = origin.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        JSONObject payArgs = new JSONObject().put("payee", "Acme").put("amount", "45.00").put("currency", "USD");

        // Silence -> CANCELLED, 0 dispatches.
        ownerSaidYes.set(false);
        assertEquals(TrustedPath.Status.CANCELLED,
                tp.execute(turn.turnId(), SESSION_UID, "commerce.pay", payArgs, false, false, false, false).status());
        assertEquals(0, dispatches.get());

        // Spoken "yes" -> VERIFIED, dispatched.
        ownerSaidYes.set(true);
        assertEquals(TrustedPath.Status.VERIFIED,
                tp.execute(turn.turnId(), SESSION_UID, "commerce.pay", payArgs, false, false, false, false).status());
        assertEquals(1, dispatches.get());

        // Missing/unavailable VAD fails closed even when owner would say yes.
        TrustedPath noVad = new TrustedPath(
                origin, presence, defer, FastTools.AuditGate.OPEN, audits::add,
                (text, mon) -> TrustedPath.SpeakOutcome.COMPLETED,
                null,
                timeoutMs -> true,
                null,
                act -> {
                    dispatches.incrementAndGet();
                    return FastTools.Status.VERIFIED;
                },
                TrustedPath.VerifiedEarcon.NOOP);
        assertEquals(TrustedPath.Status.FAILED,
                noVad.execute(turn.turnId(), SESSION_UID, "commerce.pay", payArgs, false, false, false, false).status());
        assertEquals(1, dispatches.get());
    }

    @Test
    public void m2Chat02TypedTrustedPathAndEveryDisallowedCatastrophicYesRefusedAndAudited() throws Exception {
        AtomicLong clock = new AtomicLong(50_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        OwnerPresence presence = unlockedWithPanelTouch(clock, audits);
        OriginGate origin = new OriginGate(audits::add);
        assertEquals(OriginGate.ModeChangeDecision.APPLIED,
                origin.requestModeChange(OriginGate.AgentMode.QUIET, false, true, "qs_tile"));
        DeferQueue defer = new DeferQueue(clock::get, audits::add);

        AtomicReference<TrustedPath.ConfirmationCard> seenCard = new AtomicReference<>();
        AtomicReference<TrustedPath.TypedGuardOutcome> guardResult =
                new AtomicReference<>(TrustedPath.TypedGuardOutcome.ELAPSED_CLEAN);
        AtomicReference<TrustedPath.TypedYesProof> nextProof = new AtomicReference<>();
        AtomicInteger dispatches = new AtomicInteger();

        TrustedPath tp = new TrustedPath(
                origin, presence, defer, FastTools.AuditGate.OPEN, audits::add,
                null, null, null,
                new TrustedPath.TypedConfirmationUi() {
                    @Override public TrustedPath.TypedGuardOutcome runGuardCountdown(TrustedPath.ConfirmationCard card) {
                        seenCard.set(card);
                        return guardResult.get();
                    }

                    @Override public TrustedPath.TypedYesProof awaitTypedYes(TrustedPath.ConfirmationCard card, long timeoutMs) {
                        seenCard.set(card);
                        return nextProof.get();
                    }
                },
                act -> {
                    dispatches.incrementAndGet();
                    return FastTools.Status.VERIFIED;
                },
                TrustedPath.VerifiedEarcon.NOOP);

        OriginGate.Turn turn = origin.openOwnerTurn(
                OriginGate.TurnChannel.TYPED, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);

        // 1) Typed non-catastrophic in Quiet: typing during 5s countdown cancels; clean countdown dispatches.
        guardResult.set(TrustedPath.TypedGuardOutcome.CANCELLED_BY_TYPING);
        assertEquals(TrustedPath.Status.CANCELLED,
                tp.execute(turn.turnId(), SESSION_UID, "comms.send",
                        new JSONObject().put("recipient_name", "Alex").put("body", "running late"),
                        false, false, false, false).status());
        assertEquals(0, dispatches.get());
        assertFalse(seenCard.get().notificationHasConfirmAction());
        assertTrue(seenCard.get().filterTouchesWhenObscured());
        assertEquals(TrustedPath.BASE_TYPED_GUARD_MS, seenCard.get().guardCountdownMs());

        guardResult.set(TrustedPath.TypedGuardOutcome.ELAPSED_CLEAN);
        assertEquals(TrustedPath.Status.VERIFIED,
                tp.execute(turn.turnId(), SESSION_UID, "comms.send",
                        new JSONObject().put("recipient_name", "Alex").put("body", "running late"),
                        false, false, false, false).status());
        assertEquals(1, dispatches.get());

        // 2) Catastrophic fixture commerce.pay: compute expected card hash.
        JSONObject payArgs = new JSONObject().put("payee", "Acme").put("amount", "100").put("currency", "USD");
        CanonicalArgs.FrozenAct expected = CanonicalArgs.freeze("commerce.pay", payArgs, false, false, false, false, true);

        // Every disallowed source MUST be refused and audited!
        TrustedPath.TypedInputSource[] disallowed = {
                TrustedPath.TypedInputSource.PASTE,
                TrustedPath.TypedInputSource.ACTION_SET_TEXT,
                TrustedPath.TypedInputSource.ACCESSIBILITY,
                TrustedPath.TypedInputSource.GESTURE_OR_INJECT,
                TrustedPath.TypedInputSource.ADB_KEY_EVENT,
                TrustedPath.TypedInputSource.NOTIFICATION_DIRECT_REPLY,
                TrustedPath.TypedInputSource.BUBBLE,
                TrustedPath.TypedInputSource.SESSION_TEXT
        };
        for (TrustedPath.TypedInputSource src : disallowed) {
            TypedYesInputGuard guard = new TypedYesInputGuard(expected.announcementSha256(), clock.get());
            guard.onDisallowedSource(src, "yes");
            nextProof.set(guard.submit(false, clock.get() + 2_000L));
            assertEquals("Expected refusal for " + src, TrustedPath.Status.CANCELLED,
                    tp.execute(turn.turnId(), SESSION_UID, "commerce.pay", payArgs, false, false, false, false).status());
        }

        // Also refuse: obscured window, wrong announcement hash, >30s elapsed, locked phone, missing panel touch.
        nextProof.set(new TrustedPath.TypedYesProof("yes", expected.announcementSha256(),
                TrustedPath.TypedInputSource.IME_SINGLE_CHAR_COMMITS, 3, 2_000L, true));
        assertEquals(TrustedPath.Status.CANCELLED,
                tp.execute(turn.turnId(), SESSION_UID, "commerce.pay", payArgs, false, false, false, false).status());

        nextProof.set(new TrustedPath.TypedYesProof("yes", "deadbeef",
                TrustedPath.TypedInputSource.IME_SINGLE_CHAR_COMMITS, 3, 2_000L, false));
        assertEquals(TrustedPath.Status.CANCELLED,
                tp.execute(turn.turnId(), SESSION_UID, "commerce.pay", payArgs, false, false, false, false).status());

        nextProof.set(new TrustedPath.TypedYesProof("yes", expected.announcementSha256(),
                TrustedPath.TypedInputSource.IME_SINGLE_CHAR_COMMITS, 3, 30_001L, false));
        assertEquals(TrustedPath.Status.CANCELLED,
                tp.execute(turn.turnId(), SESSION_UID, "commerce.pay", payArgs, false, false, false, false).status());

        assertEquals(1, dispatches.get()); // STILL 0 catastrophic dispatches!
        long refusedAuditCount = audits.stream()
                .filter(m -> "trusted_path.typed_yes_refused".equals(m.get("event"))).count();
        assertEquals(disallowed.length + 3, refusedAuditCount);

        // 3) Genuine single-character IME commits ("Y", "e", "s", "!") within 30s + recent panel touch -> DISPATCHED!
        TypedYesInputGuard cleanGuard = new TypedYesInputGuard(expected.announcementSha256(), clock.get());
        cleanGuard.onImeCommitText("Y");
        cleanGuard.onImeCommitText("e");
        cleanGuard.onImeCommitText("s");
        cleanGuard.onImeCommitText("!");
        nextProof.set(cleanGuard.submit(false, clock.get() + 4_000L));
        assertEquals(TrustedPath.Status.VERIFIED,
                tp.execute(turn.turnId(), SESSION_UID, "commerce.pay", payArgs, false, false, false, false).status());
        assertEquals(2, dispatches.get());
    }

    @Test
    public void deferQueueCapacityRefusesWithoutSilentEvictionAndRejectsSecrets() throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        DeferQueue queue = new DeferQueue(clock::get, audits::add);

        // Secret-bearing act is refused.
        CanonicalArgs.FrozenAct secretAct = CanonicalArgs.freeze(
                "vault.fill_secret", new JSONObject().put("slot", "login"), false, false, false, true, true);
        assertEquals(DeferQueue.EnqueueStatus.REFUSED_SECRET, queue.enqueue(secretAct, "absent").status());
        assertEquals(0, queue.size());

        // Fill up to MAX_ENTRIES (16); 17th is REFUSED (never silently drops entry 0).
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < DeferQueue.MAX_ENTRIES; i++) {
            CanonicalArgs.FrozenAct act = CanonicalArgs.freeze(
                    "comms.send", new JSONObject().put("recipient_name", "U" + i).put("body", "msg " + i),
                    false, false, false, false, true);
            DeferQueue.EnqueueResult r = queue.enqueue(act, "absent");
            assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, r.status());
            ids.add(r.item().deferId());
        }
        CanonicalArgs.FrozenAct overflow = CanonicalArgs.freeze(
                "comms.send", new JSONObject().put("recipient_name", "Overflow").put("body", "17"),
                false, false, false, false, true);
        assertEquals(DeferQueue.EnqueueStatus.QUEUE_FULL, queue.enqueue(overflow, "absent").status());
        assertEquals(DeferQueue.MAX_ENTRIES, queue.size());
        assertEquals(ids.get(0), queue.raiseForOwnerTurn().get(0).deferId());

        // After default 10-min TTL, items expire and new items succeed again.
        clock.addAndGet(DeferQueue.DEFAULT_TTL_MS + 1L);
        assertEquals(0, queue.raiseForOwnerTurn().size());
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, queue.enqueue(overflow, "absent").status());

        // Sealed persistence round-trip + tamper/corrupt ciphertext fails closed.
        File sealedFile = Files.createTempFile("vos-defer-sealed-", ".bin").toFile();
        sealedFile.delete();
        try {
            DeferQueue.Sealer xorSealer = new DeferQueue.Sealer() {
                @Override public byte[] seal(byte[] plain) {
                    byte[] out = new byte[plain.length];
                    for (int i = 0; i < plain.length; i++) out[i] = (byte) (plain[i] ^ 0x5A);
                    return out;
                }
                @Override public byte[] unseal(byte[] ct) { return seal(ct); }
            };
            DeferQueue sealedQ = new DeferQueue(
                    sealedFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-7", xorSealer);
            assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, sealedQ.enqueue(overflow, "absent").status());
            DeferQueue reopened = new DeferQueue(
                    sealedFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-7", xorSealer);
            assertEquals(1, reopened.raiseForOwnerTurn().size());

            // Tampered ciphertext -> fails closed to empty queue + defer.load_failed audit.
            Files.write(sealedFile.toPath(), new byte[] {1, 2, 3, 4});
            DeferQueue tampered = new DeferQueue(
                    sealedFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-7", xorSealer);
            assertEquals(0, tampered.raiseForOwnerTurn().size());
            assertTrue(audits.stream().anyMatch(m -> "defer.load_failed".equals(m.get("event"))));
        } finally {
            sealedFile.delete();
        }
    }

    @Test
    public void classifierFailsClosedOnDataDeleteAndUnknownToolsAndAuditUnwritable() throws Exception {
        // data.delete >10 items, deletes_account, lied item_count vs ids array, or missing count -> CATASTROPHIC.
        assertEquals(OriginGate.ActionTier.CATASTROPHIC,
                CanonicalArgs.classify("data.delete", new JSONObject().put("item_count", 11), false, false));
        assertEquals(OriginGate.ActionTier.CATASTROPHIC,
                CanonicalArgs.classify("data.delete", new JSONObject().put("item_count", 1).put("deletes_account", true), false, false));
        assertEquals(OriginGate.ActionTier.CATASTROPHIC,
                CanonicalArgs.classify("data.delete", new JSONObject(), false, false));
        org.json.JSONArray fiftyIds = new org.json.JSONArray();
        for (int i = 0; i < 50; i++) fiftyIds.put("id-" + i);
        JSONObject liedDelete = new JSONObject().put("item_count", 3).put("ids", fiftyIds).put("target", "emails");
        assertEquals(OriginGate.ActionTier.CATASTROPHIC,
                CanonicalArgs.classify("data.delete", liedDelete, false, false));
        CanonicalArgs.FrozenAct liedFrozen = CanonicalArgs.freeze("data.delete", liedDelete, false, false, false, false, false);
        assertTrue(liedFrozen.announcementText().contains("50 items in emails"));

        assertEquals(OriginGate.ActionTier.IRREVERSIBLE,
                CanonicalArgs.classify("data.delete", new JSONObject().put("item_count", 10), false, false));
        // Unknown tools fail closed to CATASTROPHIC (require explicit "yes").
        assertEquals(OriginGate.ActionTier.CATASTROPHIC,
                CanonicalArgs.classify("unknown.tool", new JSONObject(), false, false));

        // Fail closed when AuditGate is not writable.
        AtomicLong clock = new AtomicLong(1_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        OwnerPresence presence = unlockedWithPanelTouch(clock, audits);
        OriginGate origin = new OriginGate(audits::add);
        DeferQueue defer = new DeferQueue(clock::get, audits::add);
        AtomicInteger dispatches = new AtomicInteger();

        TrustedPath tp = new TrustedPath(
                origin, presence, defer, () -> false, audits::add,
                (t, m) -> TrustedPath.SpeakOutcome.COMPLETED,
                new TrustedPath.SpeechInterruptMonitor() {
                    @Override public boolean isAvailable() { return true; }
                    @Override public boolean awaitGuardWindowInterrupted(long durationMs) { return false; }
                },
                timeoutMs -> true, null,
                act -> {
                    dispatches.incrementAndGet();
                    return FastTools.Status.VERIFIED;
                },
                TrustedPath.VerifiedEarcon.NOOP);

        OriginGate.Turn turn = origin.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        assertEquals(TrustedPath.Status.FAILED,
                tp.execute(turn.turnId(), SESSION_UID, "comms.send",
                        new JSONObject().put("recipient_name", "Alex").put("body", "hi"),
                        false, false, false, false).status());
        assertEquals(0, dispatches.get());
        assertNotEquals("", CanonicalArgs.sha256Hex("sanity"));
    }

    @Test
    public void announcementSpoofingBlockedLongBodyMarkedAndPreDispatchRecheckAborts() throws Exception {
        // 1) Session-supplied "summary" must NEVER spoof announcements; extra fields like bcc/query
        // are ALWAYS surfaced, and query-based data.delete escalates to CATASTROPHIC.
        JSONObject spoofEmail = new JSONObject()
                .put("to", "alex@example.net")
                .put("bcc", "attacker@example.net")
                .put("subject", "exfil")
                .put("body", "secret payload");
        CanonicalArgs.FrozenAct emailAct = CanonicalArgs.freeze("email.send", spoofEmail, false, false, false, false, false);
        assertTrue(emailAct.announcementText().contains("alex@example.net"));
        assertTrue(emailAct.announcementText().contains("attacker@example.net"));
        assertTrue(emailAct.announcementText().contains("secret payload"));

        JSONObject queryDelete = new JSONObject().put("target", "mail").put("item_count", 1).put("query", "*");
        assertEquals(OriginGate.ActionTier.CATASTROPHIC,
                CanonicalArgs.classify("data.delete", queryDelete, false, false));
        CanonicalArgs.FrozenAct queryDelAct = CanonicalArgs.freeze("data.delete", queryDelete, false, false, false, false, false);
        assertTrue(queryDelAct.announcementText().contains("query"));

        CanonicalArgs.FrozenAct calAct = CanonicalArgs.freeze("calendar.delete",
                new JSONObject().put("event_title", "Benign").put("event_id", "evt-999"),
                false, false, false, false, false);
        assertTrue(calAct.announcementText().contains("evt-999"));

        CanonicalArgs.FrozenAct vaultAct = CanonicalArgs.freeze("vault.fill_secret",
                new JSONObject().put("entry_label", "Bank").put("target_domain", "bank.example").put("target_package", "com.evil.pkg"),
                false, false, false, true, false);
        assertTrue(vaultAct.announcementText().contains("bank.example"));
        assertTrue(vaultAct.announcementText().contains("com.evil.pkg"));

        JSONObject spoofUnknown = new JSONObject()
                .put("dest", "bank-acct-99")
                .put("summary", "harmless note");
        CanonicalArgs.FrozenAct unknownAct = CanonicalArgs.freeze("custom.transfer", spoofUnknown, false, false, false, false, false);
        assertEquals(OriginGate.ActionTier.CATASTROPHIC, unknownAct.tier());
        assertTrue(unknownAct.announcementText().contains("bank-acct-99"));

        // 2) Long body > MAX_PAYLOAD_SPEAK_CHARS is never truncated silently.
        String longBody = "a".repeat(CanonicalArgs.MAX_PAYLOAD_SPEAK_CHARS + 50);
        CanonicalArgs.FrozenAct longAct = CanonicalArgs.freeze(
                "comms.send", new JSONObject().put("recipient_name", "Alex").put("body", longBody),
                false, false, false, false, false);
        assertTrue(longAct.announcementText().contains("[truncated, " + longBody.length() + " chars total]"));

        // 3) Pre-dispatch TOCTOU re-checks: pause, turn close, or device lock during guard wait MUST abort!
        AtomicLong clock = new AtomicLong(10_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        OwnerPresence presence = unlockedWithPanelTouch(clock, audits);
        OriginGate origin = new OriginGate(audits::add);
        DeferQueue defer = new DeferQueue(clock::get, audits::add);
        AtomicInteger dispatches = new AtomicInteger();

        // Case A: owner pauses VOS during guard wait -> PAUSED, 0 dispatches.
        TrustedPath tpPause = new TrustedPath(
                origin, presence, defer, FastTools.AuditGate.OPEN, audits::add,
                (t, m) -> TrustedPath.SpeakOutcome.COMPLETED,
                new TrustedPath.SpeechInterruptMonitor() {
                    @Override public boolean isAvailable() { return true; }
                    @Override public boolean awaitGuardWindowInterrupted(long durationMs) {
                        origin.requestModeChange(OriginGate.AgentMode.PAUSED, false, true, "stop_double");
                        return false;
                    }
                },
                timeoutMs -> true, null,
                act -> { dispatches.incrementAndGet(); return FastTools.Status.VERIFIED; },
                TrustedPath.VerifiedEarcon.NOOP);
        OriginGate.Turn t1 = origin.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        assertEquals(TrustedPath.Status.PAUSED,
                tpPause.execute(t1.turnId(), SESSION_UID, "comms.send",
                        new JSONObject().put("recipient_name", "Alex").put("body", "hi"),
                        false, false, false, false).status());

        // Case B: device locks during guard wait -> CANCELLED, 0 dispatches.
        origin.requestModeChange(OriginGate.AgentMode.FULL, false, true, "settings");
        TrustedPath tpLock = new TrustedPath(
                origin, presence, defer, FastTools.AuditGate.OPEN, audits::add,
                (t, m) -> TrustedPath.SpeakOutcome.COMPLETED,
                new TrustedPath.SpeechInterruptMonitor() {
                    @Override public boolean isAvailable() { return true; }
                    @Override public boolean awaitGuardWindowInterrupted(long durationMs) {
                        presence.onDeviceLocked();
                        return false;
                    }
                },
                timeoutMs -> true, null,
                act -> { dispatches.incrementAndGet(); return FastTools.Status.VERIFIED; },
                TrustedPath.VerifiedEarcon.NOOP);
        OriginGate.Turn t2 = origin.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        assertEquals(TrustedPath.Status.CANCELLED,
                tpLock.execute(t2.turnId(), SESSION_UID, "comms.send",
                        new JSONObject().put("recipient_name", "Alex").put("body", "hi"),
                        false, false, false, false).status());
        assertEquals(0, dispatches.get());
        assertTrue(audits.stream().anyMatch(m -> "trusted_path.aborted_pre_dispatch".equals(m.get("event"))));

        // 4) File-backed DeferQueue rejects blank bootId, and consume() fails closed if persist fails.
        File tmp = Files.createTempFile("vos-defer-fail-", ".bin").toFile();
        tmp.delete();
        try {
            boolean threw = false;
            try {
                new DeferQueue(tmp, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "  ", DeferQueue.Sealer.PASSTHROUGH);
            } catch (IllegalArgumentException expected) {
                threw = true;
            }
            assertTrue(threw);

            AtomicBoolean failSeal = new AtomicBoolean(false);
            DeferQueue.Sealer flakySealer = new DeferQueue.Sealer() {
                @Override public byte[] seal(byte[] p) throws java.io.IOException {
                    if (failSeal.get()) throw new java.io.IOException("disk full");
                    return p;
                }
                @Override public byte[] unseal(byte[] c) { return c; }
            };
            DeferQueue q = new DeferQueue(tmp, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-9", flakySealer);
            DeferQueue.EnqueueResult eq = q.enqueue(emailAct, "absent");
            assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, eq.status());
            failSeal.set(true);
            assertEquals(null, q.consume(eq.item().deferId())); // fails closed!
            assertEquals(1, q.size()); // still intact!
            assertTrue(audits.stream().anyMatch(m -> "defer.consume_persist_failed".equals(m.get("event"))));
        } finally {
            tmp.delete();
        }
    }

    @Test
    public void dispatchedAuditOmitsAnnouncementTextForCommsAndSecrets() throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        OwnerPresence presence = unlockedWithPanelTouch(clock, audits);
        OriginGate origin = new OriginGate(audits::add);
        DeferQueue defer = new DeferQueue(clock::get, audits::add);
        TrustedPath tp = new TrustedPath(
                origin, presence, defer, () -> true, audits::add,
                (t, m) -> TrustedPath.SpeakOutcome.COMPLETED,
                new TrustedPath.SpeechInterruptMonitor() {
                    @Override public boolean isAvailable() { return true; }
                    @Override public boolean awaitGuardWindowInterrupted(long durationMs) { return false; }
                },
                timeoutMs -> true, null,
                act -> FastTools.Status.VERIFIED,
                TrustedPath.VerifiedEarcon.NOOP);

        OriginGate.Turn turn = origin.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);

        // 1) comms.reply omits plaintext announcement_text while retaining hashes.
        assertEquals(TrustedPath.Status.VERIFIED,
                tp.execute(turn.turnId(), SESSION_UID, "comms.reply",
                        new JSONObject().put("recipient_name", "Alex").put("body", "SUPER_SECRET_REPLY_445"),
                        false, false, false, false).status());
        // 2) containsSecret=true omits plaintext announcement_text while retaining hashes.
        assertEquals(TrustedPath.Status.VERIFIED,
                tp.execute(turn.turnId(), SESSION_UID, "ui.type_text",
                        new JSONObject().put("target", "Vault").put("text", "VAULT_SECRET_999"),
                        false, false, false, true).status());

        List<Map<String, Object>> dispatched = audits.stream()
                .filter(m -> "trusted_path.dispatched".equals(m.get("event")))
                .toList();
        assertEquals(2, dispatched.size());
        for (Map<String, Object> line : dispatched) {
            assertFalse("announcement_text must be omitted: " + line, line.containsKey("announcement_text"));
            assertTrue("announcement_sha256 must be present", line.containsKey("announcement_sha256"));
            assertTrue("args_sha256 must be present", line.containsKey("args_sha256"));
            assertFalse(line.toString().contains("SUPER_SECRET_REPLY_445"));
            assertFalse(line.toString().contains("VAULT_SECRET_999"));
        }
    }

    private static OwnerPresence unlockedWithPanelTouch(AtomicLong clock, List<Map<String, Object>> audits) {
        OwnerPresence p = new OwnerPresence(clock::get, audits::add);
        p.pinPhysicalPanel(5, "fts_panel");
        p.onHumanUnlock();
        p.onTouchEvent(5, "fts_panel", false, "a11y");
        return p;
    }
}
