package com.vos.actuator.trust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.FastTools;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

/**
 * Pure-JVM tests for {@link TypedConfirmationController} and its end-to-end integration with
 * {@link TrustedPath} (§5.5 step 6b, M2-CHAT-02 #71). Uses an injected fake clock and fake
 * launcher so no test sleeps for real countdown or timeout durations.
 */
public class TypedConfirmationControllerTest {
    private static final int SESSION_UID = 10_250;
    private static final String SAMPLE_SHA = CanonicalArgs.sha256Hex("sample-announcement");

    private final ExecutorService executor = Executors.newCachedThreadPool();

    @After
    public void tearDown() {
        executor.shutdownNow();
    }

    @Test
    public void countdownReturnsElapsedCleanOnlyAfterShownAndFullCountdown() throws Exception {
        AtomicLong clock = new AtomicLong(10_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        BlockingQueue<String> launched = new LinkedBlockingQueue<>();

        TypedConfirmationController controller = new TypedConfirmationController(
                sid -> {
                    launched.add(sid);
                    return true;
                },
                clock::get,
                () -> false,
                audits::add,
                3_000L);

        TrustedPath.ConfirmationCard card = countdownCard(5_000L);
        Future<TrustedPath.TypedGuardOutcome> future = executor.submit(() -> controller.runGuardCountdown(card));

        String sid = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sid);
        assertTrue("session id must be 32-char hex", sid.matches("[0-9a-f]{32}"));
        assertNull(controller.bindSession("wrong-session-id", () -> { }));

        AtomicInteger dismissCount = new AtomicInteger();
        assertEquals(card, controller.bindSession(sid, dismissCount::incrementAndGet));

        // Advance 1,000 ms before card is shown; countdown must NOT start before onCardShown.
        clock.addAndGet(1_000L);
        controller.onClockTick();
        assertEquals(-1L, controller.sessionShownAtMs(sid));
        assertTrue(controller.hasActiveSession());

        // Report card shown at t=11_000.
        assertTrue(controller.onCardShown(sid));
        assertEquals(11_000L, controller.sessionShownAtMs(sid));

        // Second onCardShown call must NOT reset shownAtMs.
        clock.addAndGet(1_000L);
        assertTrue(controller.onCardShown(sid));
        assertEquals(11_000L, controller.sessionShownAtMs(sid));

        // At shown + 4,999 ms: full 5,000 ms countdown has NOT elapsed yet.
        clock.set(15_999L);
        controller.onClockTick();
        assertTrue(controller.hasActiveSession());
        assertFalse(future.isDone());

        // At shown + 5,000 ms: full countdown elapsed cleanly.
        clock.set(16_000L);
        controller.onClockTick();
        assertEquals(TrustedPath.TypedGuardOutcome.ELAPSED_CLEAN, future.get(2, TimeUnit.SECONDS));
        assertEquals(1, dismissCount.get());
        assertFalse(controller.hasActiveSession());
        assertNull("finished session must no longer resolve", controller.cardForSession(sid));
    }

    @Test
    public void countdownCancelTapTypingObscuredAndPauseReturnExpectedOutcomes() throws Exception {
        AtomicLong clock = new AtomicLong(20_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        BlockingQueue<String> launched = new LinkedBlockingQueue<>();

        TypedConfirmationController controller = new TypedConfirmationController(
                sid -> {
                    launched.add(sid);
                    return true;
                },
                clock::get,
                () -> false,
                audits::add,
                3_000L);

        TrustedPath.ConfirmationCard card = countdownCard(5_000L);

        // 1) Cancel tap -> CANCELLED_BY_TAP.
        Future<TrustedPath.TypedGuardOutcome> tapF = executor.submit(() -> controller.runGuardCountdown(card));
        String sidTap = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidTap);
        assertTrue(controller.onCardShown(sidTap));
        assertTrue(controller.onCancelTap(sidTap));
        assertEquals(TrustedPath.TypedGuardOutcome.CANCELLED_BY_TAP, tapF.get(2, TimeUnit.SECONDS));

        // 2) Typing / key event -> CANCELLED_BY_TYPING.
        Future<TrustedPath.TypedGuardOutcome> typeF = executor.submit(() -> controller.runGuardCountdown(card));
        String sidType = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidType);
        assertTrue(controller.onCardShown(sidType));
        assertTrue(controller.onTypingInput(sidType));
        assertEquals(TrustedPath.TypedGuardOutcome.CANCELLED_BY_TYPING, typeF.get(2, TimeUnit.SECONDS));

        // 3) Obscured touch -> OBSCURED_OR_ERROR.
        Future<TrustedPath.TypedGuardOutcome> obsF = executor.submit(() -> controller.runGuardCountdown(card));
        String sidObs = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidObs);
        assertTrue(controller.onCardShown(sidObs));
        assertTrue(controller.onObscuredTouch(sidObs));
        assertEquals(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR, obsF.get(2, TimeUnit.SECONDS));

        // 4) Activity pause / stop / early finish -> OBSCURED_OR_ERROR.
        Future<TrustedPath.TypedGuardOutcome> pauseF = executor.submit(() -> controller.runGuardCountdown(card));
        String sidPause = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidPause);
        assertTrue(controller.onCardShown(sidPause));
        assertTrue(controller.onCardClosedOrError(sidPause, "paused"));
        assertEquals(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR, pauseF.get(2, TimeUnit.SECONDS));
    }

    @Test
    public void countdownLaunchFailureExceptionAndNeverShownTimeoutFailClosed() throws Exception {
        AtomicLong clock = new AtomicLong(50_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());

        // 1) Launcher returns false -> OBSCURED_OR_ERROR.
        TypedConfirmationController failLaunch = new TypedConfirmationController(
                sid -> false, clock::get, () -> false, audits::add, 3_000L);
        assertEquals(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR,
                failLaunch.runGuardCountdown(countdownCard(5_000L)));
        assertFalse(failLaunch.hasActiveSession());

        // 2) Launcher throws exception -> OBSCURED_OR_ERROR and does not wedge controller.
        AtomicBoolean shouldThrow = new AtomicBoolean(true);
        BlockingQueue<String> launched = new LinkedBlockingQueue<>();
        TypedConfirmationController flaky = new TypedConfirmationController(
                sid -> {
                    if (shouldThrow.get()) {
                        throw new IllegalStateException("background launch blocked");
                    }
                    launched.add(sid);
                    return true;
                },
                clock::get,
                () -> false,
                audits::add,
                3_000L);
        assertEquals(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR,
                flaky.runGuardCountdown(countdownCard(5_000L)));
        assertFalse(flaky.hasActiveSession());

        // 3) Card never reports shown -> show timeout fails closed (NEVER ELAPSED_CLEAN).
        shouldThrow.set(false);
        Future<TrustedPath.TypedGuardOutcome> neverShownF =
                executor.submit(() -> flaky.runGuardCountdown(countdownCard(5_000L)));
        String sid = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sid);
        clock.addAndGet(3_000L);
        flaky.onClockTick();
        assertEquals(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR, neverShownF.get(2, TimeUnit.SECONDS));
    }

    @Test
    public void staleOrWrongSessionVerdictsIgnoredAndFirstVerdictWins() throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        BlockingQueue<String> launched = new LinkedBlockingQueue<>();

        TypedConfirmationController controller = new TypedConfirmationController(
                sid -> {
                    launched.add(sid);
                    return true;
                },
                clock::get,
                () -> false,
                audits::add,
                3_000L);

        TrustedPath.ConfirmationCard card = countdownCard(5_000L);
        Future<TrustedPath.TypedGuardOutcome> f1 = executor.submit(() -> controller.runGuardCountdown(card));
        String sid1 = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sid1);

        // Wrong/null/blank session IDs are completely ignored.
        assertFalse(controller.onCardShown("bogus-id"));
        assertFalse(controller.onCancelTap("bogus-id"));
        assertFalse(controller.onTypingInput(""));
        assertFalse(controller.onObscuredTouch(null));
        assertFalse(controller.onCardClosedOrError("bogus-id", "paused"));

        // First real verdict wins; later verdicts for sid1 are ignored.
        assertTrue(controller.onCardShown(sid1));
        assertTrue(controller.onCancelTap(sid1));
        assertFalse(controller.onTypingInput(sid1));
        assertFalse(controller.onObscuredTouch(sid1));
        assertFalse(controller.onCardClosedOrError(sid1, "paused"));
        assertEquals(TrustedPath.TypedGuardOutcome.CANCELLED_BY_TAP, f1.get(2, TimeUnit.SECONDS));

        // Start a second session; stale sid1 verdicts cannot interfere with sid2.
        Future<TrustedPath.TypedGuardOutcome> f2 = executor.submit(() -> controller.runGuardCountdown(card));
        String sid2 = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sid2);
        assertNotEquals(sid1, sid2);

        assertFalse(controller.onCancelTap(sid1));
        assertFalse(controller.onObscuredTouch(sid1));
        assertTrue(controller.onCardShown(sid2));
        clock.addAndGet(5_000L);
        controller.onClockTick();
        assertEquals(TrustedPath.TypedGuardOutcome.ELAPSED_CLEAN, f2.get(2, TimeUnit.SECONDS));
    }

    @Test
    public void concurrentSecondRequestRefusedWithoutReplacingActiveCard() throws Exception {
        AtomicLong clock = new AtomicLong(10_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger launchCount = new AtomicInteger();
        BlockingQueue<String> launched = new LinkedBlockingQueue<>();

        TypedConfirmationController controller = new TypedConfirmationController(
                sid -> {
                    launchCount.incrementAndGet();
                    launched.add(sid);
                    return true;
                },
                clock::get,
                () -> false,
                audits::add,
                3_000L);

        TrustedPath.ConfirmationCard firstCard = countdownCard(5_000L);
        Future<TrustedPath.TypedGuardOutcome> firstF =
                executor.submit(() -> controller.runGuardCountdown(firstCard));
        String firstSid = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(firstSid);
        assertTrue(controller.onCardShown(firstSid));

        // Second countdown and second typed-yes requests fail closed immediately without launching.
        assertEquals(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR,
                controller.runGuardCountdown(countdownCard(5_000L)));
        assertNull(controller.awaitTypedYes(catastrophicCard(), TrustedPath.CATASTROPHIC_TIMEOUT_MS));
        assertEquals("launcher must not be invoked while a card is open", 1, launchCount.get());
        assertEquals(firstCard, controller.cardForSession(firstSid));

        // First session still completes normally.
        clock.addAndGet(5_000L);
        controller.onClockTick();
        assertEquals(TrustedPath.TypedGuardOutcome.ELAPSED_CLEAN, firstF.get(2, TimeUnit.SECONDS));
    }

    @Test
    public void mainThreadCallFailsClosedImmediatelyWithoutLaunching() {
        AtomicLong clock = new AtomicLong(1_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger launchCount = new AtomicInteger();

        TypedConfirmationController controller = new TypedConfirmationController(
                sid -> {
                    launchCount.incrementAndGet();
                    return true;
                },
                clock::get,
                () -> true,
                audits::add);

        assertEquals(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR,
                controller.runGuardCountdown(countdownCard(5_000L)));
        assertNull(controller.awaitTypedYes(catastrophicCard(), TrustedPath.CATASTROPHIC_TIMEOUT_MS));
        assertEquals(0, launchCount.get());
        assertEquals(2, audits.stream()
                .filter(m -> "typed_confirm.refused".equals(m.get("event"))
                        && "main_thread".equals(m.get("outcome")))
                .count());
    }

    @Test
    public void typedYesReturnsSubmittedProofAndRespectsTimeoutCancelPauseAndShownGate() throws Exception {
        AtomicLong clock = new AtomicLong(100_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        BlockingQueue<String> launched = new LinkedBlockingQueue<>();

        TypedConfirmationController controller = new TypedConfirmationController(
                sid -> {
                    launched.add(sid);
                    return true;
                },
                clock::get,
                () -> false,
                audits::add,
                3_000L);

        // Card has a short guardCountdownMs (1s) to prove awaitTypedYes respects timeoutMs (30s), not guardCountdownMs.
        TrustedPath.ConfirmationCard card = new TrustedPath.ConfirmationCard(
                "VOS confirm — Pay $50 to Acme",
                SAMPLE_SHA,
                CanonicalArgs.sha256Hex("args"),
                OriginGate.ActionTier.CATASTROPHIC,
                1_000L,
                true,
                true,
                false);

        // 1) Valid proof submitted after 10s (> 1s guardCountdownMs, < 30s timeoutMs).
        Future<TrustedPath.TypedYesProof> okF =
                executor.submit(() -> controller.awaitTypedYes(card, TrustedPath.CATASTROPHIC_TIMEOUT_MS));
        String sidOk = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidOk);
        assertTrue(controller.onCardShown(sidOk));
        long shownAt = controller.sessionShownAtMs(sidOk);
        clock.addAndGet(10_000L);
        controller.onClockTick();
        assertTrue("must not time out at guardCountdownMs", controller.hasActiveSession());

        TypedYesInputGuard guard = new TypedYesInputGuard(card.announcementSha256(), shownAt);
        guard.onImeCommitText("y");
        guard.onImeCommitText("e");
        guard.onImeCommitText("s");
        TrustedPath.TypedYesProof submitted = guard.submit(false, clock.get());
        assertTrue(controller.submitTypedYes(sidOk, submitted));
        assertEquals(submitted, okF.get(2, TimeUnit.SECONDS));

        // 2) Timeout -> null.
        Future<TrustedPath.TypedYesProof> timeoutF =
                executor.submit(() -> controller.awaitTypedYes(card, TrustedPath.CATASTROPHIC_TIMEOUT_MS));
        String sidTimeout = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidTimeout);
        assertTrue(controller.onCardShown(sidTimeout));
        clock.addAndGet(TrustedPath.CATASTROPHIC_TIMEOUT_MS);
        controller.onClockTick();
        assertNull(timeoutF.get(2, TimeUnit.SECONDS));

        // 3) Cancel tap -> null.
        Future<TrustedPath.TypedYesProof> cancelF =
                executor.submit(() -> controller.awaitTypedYes(card, TrustedPath.CATASTROPHIC_TIMEOUT_MS));
        String sidCancel = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidCancel);
        assertTrue(controller.onCardShown(sidCancel));
        assertTrue(controller.onCancelTap(sidCancel));
        assertNull(cancelF.get(2, TimeUnit.SECONDS));

        // 4) Pause -> null.
        Future<TrustedPath.TypedYesProof> pauseF =
                executor.submit(() -> controller.awaitTypedYes(card, TrustedPath.CATASTROPHIC_TIMEOUT_MS));
        String sidPause = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidPause);
        assertTrue(controller.onCardShown(sidPause));
        assertTrue(controller.onCardClosedOrError(sidPause, "paused"));
        assertNull(pauseF.get(2, TimeUnit.SECONDS));

        // 5) Submitting before card is shown fails closed (null).
        Future<TrustedPath.TypedYesProof> beforeShownF =
                executor.submit(() -> controller.awaitTypedYes(card, TrustedPath.CATASTROPHIC_TIMEOUT_MS));
        String sidBefore = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidBefore);
        assertTrue(controller.submitTypedYes(sidBefore, submitted));
        assertNull(beforeShownF.get(2, TimeUnit.SECONDS));
    }

    @Test
    public void auditLinesContainHashesAndIdsOnlyNeverAnnouncementOrTypedText() throws Exception {
        AtomicLong clock = new AtomicLong(5_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        BlockingQueue<String> launched = new LinkedBlockingQueue<>();

        TypedConfirmationController controller = new TypedConfirmationController(
                sid -> {
                    launched.add(sid);
                    return true;
                },
                clock::get,
                () -> false,
                audits::add,
                3_000L);

        String secretAnnouncement = "TOP_SECRET_ANNOUNCEMENT_BODY_9911";
        String sha = CanonicalArgs.sha256Hex(secretAnnouncement);
        TrustedPath.ConfirmationCard card = new TrustedPath.ConfirmationCard(
                secretAnnouncement, sha, CanonicalArgs.sha256Hex("secret-arg-val"),
                OriginGate.ActionTier.IRREVERSIBLE, 5_000L, false, true, false);

        Future<TrustedPath.TypedGuardOutcome> f = executor.submit(() -> controller.runGuardCountdown(card));
        String sid = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sid);
        assertTrue(controller.onCardShown(sid));
        clock.addAndGet(5_000L);
        controller.onClockTick();
        assertEquals(TrustedPath.TypedGuardOutcome.ELAPSED_CLEAN, f.get(2, TimeUnit.SECONDS));

        assertFalse(audits.isEmpty());
        for (Map<String, Object> line : audits) {
            String rendered = line.toString();
            assertFalse("announcement text leaked in audit: " + rendered,
                    rendered.contains(secretAnnouncement));
            assertFalse("secret arg leaked in audit: " + rendered,
                    rendered.contains("secret-arg-val"));
            assertEquals(sha, line.get("announcement_sha256"));
        }
        assertTrue(audits.stream().anyMatch(m -> "typed_confirm.completed".equals(m.get("event"))
                && "ELAPSED_CLEAN".equals(m.get("outcome"))
                && sid.equals(m.get("session_id"))));
    }

    @Test
    public void trustedPathIntegrationWithRealControllerDispatchesAfterCountdownAndCancelsOnTap()
            throws Exception {
        AtomicLong clock = new AtomicLong(50_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        OwnerPresence presence = new OwnerPresence(clock::get, audits::add);
        presence.pinPhysicalPanel(5, "fts_panel");
        presence.onHumanUnlock();
        presence.onTouchEvent(5, "fts_panel", false, "confirm_card");

        OriginGate origin = new OriginGate(audits::add);
        DeferQueue defer = new DeferQueue(clock::get, audits::add);
        BlockingQueue<String> launched = new LinkedBlockingQueue<>();

        TypedConfirmationController controller = new TypedConfirmationController(
                sid -> {
                    launched.add(sid);
                    return true;
                },
                clock::get,
                () -> false,
                audits::add,
                3_000L);

        AtomicInteger dispatches = new AtomicInteger();
        TrustedPath tp = new TrustedPath(
                origin, presence, defer, FastTools.AuditGate.OPEN, audits::add,
                null, null, null,
                controller,
                act -> {
                    dispatches.incrementAndGet();
                    return FastTools.Status.VERIFIED;
                },
                TrustedPath.VerifiedEarcon.NOOP);

        OriginGate.Turn turn = origin.openOwnerTurn(
                OriginGate.TurnChannel.TYPED, false, SESSION_UID,
                OwnerPresence.SummonSource.PHONE_UNLOCKED, null);

        JSONObject replyArgs = new JSONObject()
                .put("recipient_name", "Sam")
                .put("body", "On my way now");

        // 1) Non-catastrophic comms.reply on typed channel dispatches after full 5s countdown.
        Future<TrustedPath.Outcome> cleanF = executor.submit(() -> tp.execute(
                turn.turnId(), SESSION_UID, "comms.reply", replyArgs, false, false, false, false));

        String sid1 = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sid1);
        TrustedPath.ConfirmationCard shownCard = controller.cardForSession(sid1);
        assertNotNull(shownCard);
        assertFalse(shownCard.catastrophicRequiresTypedYes());
        assertEquals(TrustedPath.BASE_TYPED_GUARD_MS, shownCard.guardCountdownMs());
        assertTrue(controller.onCardShown(sid1));
        clock.addAndGet(TrustedPath.BASE_TYPED_GUARD_MS);
        controller.onClockTick();

        TrustedPath.Outcome cleanOut = cleanF.get(2, TimeUnit.SECONDS);
        assertEquals(TrustedPath.Status.VERIFIED, cleanOut.status());
        assertEquals(1, dispatches.get());

        // 2) Same comms.reply cancelled on Cancel tap -> CANCELLED, 0 additional dispatches.
        Future<TrustedPath.Outcome> cancelF = executor.submit(() -> tp.execute(
                turn.turnId(), SESSION_UID, "comms.reply", replyArgs, false, false, false, false));

        String sid2 = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sid2);
        assertTrue(controller.onCardShown(sid2));
        assertTrue(controller.onCancelTap(sid2));

        TrustedPath.Outcome cancelOut = cancelF.get(2, TimeUnit.SECONDS);
        assertEquals(TrustedPath.Status.CANCELLED, cancelOut.status());
        assertEquals(1, dispatches.get());

        // 3) Catastrophic commerce.pay: clean IME typed-yes dispatches; obscured proof is refused.
        JSONObject payArgs = new JSONObject()
                .put("payee", "Acme")
                .put("amount", "25.00")
                .put("currency", "USD");

        Future<TrustedPath.Outcome> obscuredCatF = executor.submit(() -> tp.execute(
                turn.turnId(), SESSION_UID, "commerce.pay", payArgs, false, false, false, false));
        String sidObs = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidObs);
        TrustedPath.ConfirmationCard catCard = controller.cardForSession(sidObs);
        assertNotNull(catCard);
        assertTrue(catCard.catastrophicRequiresTypedYes());
        assertTrue(controller.onCardShown(sidObs));
        TypedYesInputGuard obsGuard = new TypedYesInputGuard(
                catCard.announcementSha256(), controller.sessionShownAtMs(sidObs));
        obsGuard.onImeCommitText("y");
        obsGuard.onImeCommitText("e");
        obsGuard.onImeCommitText("s");
        assertTrue(controller.submitTypedYes(sidObs, obsGuard.submit(true, clock.get() + 1_000L)));
        assertEquals(TrustedPath.Status.CANCELLED, obscuredCatF.get(2, TimeUnit.SECONDS).status());
        assertEquals(1, dispatches.get());

        Future<TrustedPath.Outcome> cleanCatF = executor.submit(() -> tp.execute(
                turn.turnId(), SESSION_UID, "commerce.pay", payArgs, false, false, false, false));
        String sidCat = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidCat);
        assertTrue(controller.onCardShown(sidCat));
        TypedYesInputGuard cleanGuard = new TypedYesInputGuard(
                catCard.announcementSha256(), controller.sessionShownAtMs(sidCat));
        cleanGuard.onImeCommitText("y");
        cleanGuard.onImeCommitText("e");
        cleanGuard.onImeCommitText("s");
        assertTrue(controller.submitTypedYes(sidCat, cleanGuard.submit(false, clock.get() + 2_000L)));
        assertEquals(TrustedPath.Status.VERIFIED, cleanCatF.get(2, TimeUnit.SECONDS).status());
        assertEquals(2, dispatches.get());
    }

    @Test
    public void runGuardCountdownRefusesCatastrophicCardAndAuditsRefusal() {
        AtomicLong clock = new AtomicLong(1_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger launchCount = new AtomicInteger();

        TypedConfirmationController controller = new TypedConfirmationController(
                sid -> {
                    launchCount.incrementAndGet();
                    return true;
                },
                clock::get,
                () -> false,
                audits::add);

        assertEquals(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR,
                controller.runGuardCountdown(catastrophicCard()));
        assertEquals("launcher must not be invoked for catastrophic card on countdown path",
                0, launchCount.get());
        assertFalse(controller.hasActiveSession());
        assertTrue(audits.stream().anyMatch(m ->
                "typed_confirm.refused".equals(m.get("event"))
                        && "countdown".equals(m.get("mode"))
                        && "catastrophic_requires_typed_yes".equals(m.get("outcome"))
                        && SAMPLE_SHA.equals(m.get("announcement_sha256"))));
    }

    @Test
    public void auditCompletedDistinguishesCleanObscuredAndTaintedProofsWithoutText() throws Exception {
        AtomicLong clock = new AtomicLong(40_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        BlockingQueue<String> launched = new LinkedBlockingQueue<>();

        TypedConfirmationController controller = new TypedConfirmationController(
                sid -> {
                    launched.add(sid);
                    return true;
                },
                clock::get,
                () -> false,
                audits::add,
                3_000L);

        TrustedPath.ConfirmationCard card = catastrophicCard();

        // 1) Clean IME proof -> PROOF_SUBMITTED / proof_submitted.
        Future<TrustedPath.TypedYesProof> cleanF =
                executor.submit(() -> controller.awaitTypedYes(card, 12_000L));
        String sidClean = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidClean);
        assertEquals(12_000L, controller.sessionTimeoutMs(sidClean));
        assertTrue(controller.onCardShown(sidClean));
        TypedYesInputGuard cleanGuard = new TypedYesInputGuard(
                card.announcementSha256(), controller.sessionShownAtMs(sidClean));
        cleanGuard.onImeCommitText("y");
        cleanGuard.onImeCommitText("e");
        cleanGuard.onImeCommitText("s");
        assertTrue(controller.submitTypedYes(sidClean, cleanGuard.submit(false, clock.get() + 500L)));
        assertNotNull(cleanF.get(2, TimeUnit.SECONDS));
        assertEquals(-1L, controller.sessionTimeoutMs(sidClean));

        // 2) Obscured proof -> PROOF_SUBMITTED_OBSCURED / proof_submitted_obscured (never PROOF_SUBMITTED).
        Future<TrustedPath.TypedYesProof> obsF =
                executor.submit(() -> controller.awaitTypedYes(card, TrustedPath.CATASTROPHIC_TIMEOUT_MS));
        String sidObs = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidObs);
        assertTrue(controller.onCardShown(sidObs));
        TypedYesInputGuard obsGuard = new TypedYesInputGuard(
                card.announcementSha256(), controller.sessionShownAtMs(sidObs));
        obsGuard.onImeCommitText("y");
        obsGuard.onImeCommitText("e");
        obsGuard.onImeCommitText("s");
        assertTrue(controller.submitTypedYes(sidObs, obsGuard.submit(true, clock.get() + 500L)));
        assertNotNull(obsF.get(2, TimeUnit.SECONDS));

        // 3) Tainted proof (paste) -> PROOF_SUBMITTED_TAINTED / proof_submitted_tainted (never PROOF_SUBMITTED).
        Future<TrustedPath.TypedYesProof> taintF =
                executor.submit(() -> controller.awaitTypedYes(card, TrustedPath.CATASTROPHIC_TIMEOUT_MS));
        String sidTaint = launched.poll(2, TimeUnit.SECONDS);
        assertNotNull(sidTaint);
        assertTrue(controller.onCardShown(sidTaint));
        TypedYesInputGuard taintGuard = new TypedYesInputGuard(
                card.announcementSha256(), controller.sessionShownAtMs(sidTaint));
        taintGuard.onPaste("SECRET_TYPED_PAYLOAD");
        assertTrue(controller.submitTypedYes(sidTaint, taintGuard.submit(false, clock.get() + 500L)));
        assertNotNull(taintF.get(2, TimeUnit.SECONDS));

        assertTrue(audits.stream().anyMatch(m ->
                "typed_confirm.completed".equals(m.get("event"))
                        && sidClean.equals(m.get("session_id"))
                        && "PROOF_SUBMITTED".equals(m.get("outcome"))
                        && "proof_submitted".equals(m.get("reason"))));
        assertTrue(audits.stream().anyMatch(m ->
                "typed_confirm.completed".equals(m.get("event"))
                        && sidObs.equals(m.get("session_id"))
                        && "PROOF_SUBMITTED_OBSCURED".equals(m.get("outcome"))
                        && "proof_submitted_obscured".equals(m.get("reason"))));
        assertTrue(audits.stream().anyMatch(m ->
                "typed_confirm.completed".equals(m.get("event"))
                        && sidTaint.equals(m.get("session_id"))
                        && "PROOF_SUBMITTED_TAINTED".equals(m.get("outcome"))
                        && "proof_submitted_tainted".equals(m.get("reason"))));

        for (Map<String, Object> line : audits) {
            assertFalse("typed payload leaked in audit", line.toString().contains("SECRET_TYPED_PAYLOAD"));
        }
    }

    @Test
    public void backgroundLaunchRefusalFailsFastAndAuditsBackgroundReason() {
        AtomicLong clock = new AtomicLong(1_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());

        TypedConfirmationController.CardLauncher bgBlockedLauncher = new TypedConfirmationController.CardLauncher() {
            @Override
            public boolean launch(String sessionId) {
                return launchDetailed(sessionId).launched();
            }

            @Override
            public TypedConfirmationController.LaunchResult launchDetailed(String sessionId) {
                return TypedConfirmationController.LaunchResult.failed("background_start_not_allowed");
            }
        };

        TypedConfirmationController controller = new TypedConfirmationController(
                bgBlockedLauncher,
                clock::get,
                () -> false,
                audits::add,
                5_000L);

        // Must fail fast without advancing clock to showTimeoutMs.
        assertEquals(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR,
                controller.runGuardCountdown(countdownCard(5_000L)));
        assertNull(controller.awaitTypedYes(catastrophicCard(), TrustedPath.CATASTROPHIC_TIMEOUT_MS));
        assertFalse(controller.hasActiveSession());

        assertEquals(2, audits.stream().filter(m ->
                "typed_confirm.launch_failed".equals(m.get("event"))
                        && "background_start_not_allowed".equals(m.get("reason"))).count());
        assertEquals(2, audits.stream().filter(m ->
                "typed_confirm.completed".equals(m.get("event"))
                        && "launch_failed".equals(m.get("reason"))
                        && "background_start_not_allowed".equals(m.get("launch_reason"))).count());
    }

    private static TrustedPath.ConfirmationCard countdownCard(long countdownMs) {
        return new TrustedPath.ConfirmationCard(
                "VOS confirm — Sending to Alex: \"On my way\"",
                SAMPLE_SHA,
                CanonicalArgs.sha256Hex("canonical-args"),
                OriginGate.ActionTier.IRREVERSIBLE,
                countdownMs,
                false,
                true,
                false);
    }

    private static TrustedPath.ConfirmationCard catastrophicCard() {
        return new TrustedPath.ConfirmationCard(
                "VOS confirm — Pay $50 to Acme",
                SAMPLE_SHA,
                CanonicalArgs.sha256Hex("canonical-pay-args"),
                OriginGate.ActionTier.CATASTROPHIC,
                TrustedPath.BASE_TYPED_GUARD_MS,
                true,
                true,
                false);
    }
}
