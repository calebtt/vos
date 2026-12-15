package com.vos.actuator.trust;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Pure-Java controller implementing {@link TrustedPath.TypedConfirmationUi} for the actuator-owned
 * typed / Quiet confirmation card ({@code docs/TARGET-PLAN.md} §5.5 step 6b, M2-CHAT-02 #71).
 *
 * <p>Security invariants (every gate fails closed):
 * <ul>
 *   <li><b>No main-thread blocking:</b> calls on the UI thread fail closed immediately without
 *       launching a card, preventing deadlock.</li>
 *   <li><b>One card at a time:</b> a concurrent request while a card is open is refused immediately
 *       ({@link TrustedPath.TypedGuardOutcome#OBSCURED_OR_ERROR} or {@code null}) and never
 *       replaces the open card.</li>
 *   <li><b>Unguessable process-local session IDs:</b> only the 128-bit session ID crosses the
 *       Android {@code Intent}; the card reads its {@link TrustedPath.ConfirmationCard} from this
 *       controller via {@link #bindSession}. Stale or wrong session IDs are ignored.</li>
 *   <li><b>First verdict wins:</b> late callbacks after a session completes are ignored.</li>
 *   <li><b>Shown + full countdown required:</b> {@link TrustedPath.TypedGuardOutcome#ELAPSED_CLEAN}
 *       is returned ONLY after the card reported visible+focused ({@link #onCardShown}) and the
 *       full {@link TrustedPath.ConfirmationCard#guardCountdownMs()} elapsed monotonically from
 *       that shown timestamp with no cancel, typing, obscured touch, pause, or error.</li>
 *   <li><b>Redacted audit:</b> audit records carry event name, session ID, mode, outcome/reason,
 *       and {@code announcement_sha256} only — never announcement text, typed text, or args.</li>
 * </ul>
 *
 * <p><b>Foreground launch limitation:</b> On Android, {@code TrustedConfirmActivity} currently
 * shows only when an actuator activity (for example {@code ChatActivity} typed chat) is already
 * resumed in the foreground. Typed/Quiet confirmations started while another app is in front fail
 * closed fast ({@code launch_failed} / {@code background_start_not_allowed}) until a sanctioned
 * background launch path is chosen; {@code showTimeoutMs} remains as a backstop if Android still
 * suppresses a foreground launch.
 */
public final class TypedConfirmationController implements TrustedPath.TypedConfirmationUi {
    /** Default bounded wait for the launched card Activity to become visible and focused. */
    public static final long DEFAULT_SHOW_TIMEOUT_MS = 5_000L;

    private static final int SESSION_ID_BYTES = 16;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /** Result of a card launch attempt, carrying an optional sanitized failure reason for audit. */
    public record LaunchResult(boolean launched, String failureReason) {
        public static final LaunchResult OK = new LaunchResult(true, null);

        public static LaunchResult failed(String reason) {
            return new LaunchResult(false, reason);
        }
    }

    /** Launches the actuator confirmation card UI carrying only the opaque {@code sessionId}. */
    @FunctionalInterface
    public interface CardLauncher {
        /**
         * Starts the confirmation card for {@code sessionId}.
         *
         * @return {@code true} if launch succeeded; {@code false} (or throwing) fails closed.
         */
        boolean launch(String sessionId);

        /**
         * Detailed variant allowing the launcher to report a specific failure reason (for example
         * {@code "background_start_not_allowed"}) while remaining a functional interface.
         */
        default LaunchResult launchDetailed(String sessionId) {
            return launch(sessionId) ? LaunchResult.OK : LaunchResult.failed("launch_failed");
        }
    }

    private enum Mode {
        COUNTDOWN("countdown"),
        TYPED_YES("typed_yes");

        final String wire;

        Mode(String wire) {
            this.wire = wire;
        }
    }

    private static final class Session {
        final String sessionId;
        final TrustedPath.ConfirmationCard card;
        final Mode mode;
        final long launchedAtMs;
        final long timeoutMs;

        boolean shown;
        long shownAtMs = -1L;
        boolean done;
        TrustedPath.TypedGuardOutcome countdownOutcome;
        TrustedPath.TypedYesProof typedYesProof;
        String outcomeReason;
        String launchFailureReason;
        Runnable dismissCallback;

        Session(
                String sessionId,
                TrustedPath.ConfirmationCard card,
                Mode mode,
                long launchedAtMs,
                long timeoutMs) {
            this.sessionId = sessionId;
            this.card = card;
            this.mode = mode;
            this.launchedAtMs = launchedAtMs;
            this.timeoutMs = timeoutMs;
        }

        boolean finishCountdown(TrustedPath.TypedGuardOutcome outcome, String reason) {
            if (done) {
                return false;
            }
            done = true;
            countdownOutcome = outcome == null ? TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR : outcome;
            outcomeReason = sanitizeReason(reason);
            return true;
        }

        boolean finishTypedYes(TrustedPath.TypedYesProof proof, String reason) {
            if (done) {
                return false;
            }
            done = true;
            typedYesProof = proof;
            outcomeReason = sanitizeReason(reason);
            return true;
        }
    }

    private final CardLauncher launcher;
    private final LongSupplier clockMs;
    private final BooleanSupplier isMainThread;
    private final Consumer<Map<String, Object>> audit;
    private final long showTimeoutMs;
    private final SecureRandom rng = new SecureRandom();
    private final Object lock = new Object();

    // Guarded by lock.
    private Session activeSession;

    public TypedConfirmationController(
            CardLauncher launcher,
            LongSupplier clockMs,
            BooleanSupplier isMainThread,
            Consumer<Map<String, Object>> audit) {
        this(launcher, clockMs, isMainThread, audit, DEFAULT_SHOW_TIMEOUT_MS);
    }

    public TypedConfirmationController(
            CardLauncher launcher,
            LongSupplier clockMs,
            BooleanSupplier isMainThread,
            Consumer<Map<String, Object>> audit,
            long showTimeoutMs) {
        this.launcher = Objects.requireNonNull(launcher, "launcher");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.isMainThread = Objects.requireNonNull(isMainThread, "isMainThread");
        this.audit = Objects.requireNonNull(audit, "audit");
        if (showTimeoutMs <= 0L) {
            throw new IllegalArgumentException("showTimeoutMs must be positive");
        }
        this.showTimeoutMs = showTimeoutMs;
    }

    @Override
    public TrustedPath.TypedGuardOutcome runGuardCountdown(TrustedPath.ConfirmationCard card) {
        String sha = safeSha(card);
        if (safeIsMainThread()) {
            auditRefused(Mode.COUNTDOWN, "main_thread", sha);
            return TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR;
        }
        if (card == null || sha.isEmpty() || card.guardCountdownMs() <= 0L) {
            auditRefused(Mode.COUNTDOWN, "invalid_card", sha);
            return TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR;
        }
        if (card.catastrophicRequiresTypedYes()) {
            auditRefused(Mode.COUNTDOWN, "catastrophic_requires_typed_yes", sha);
            return TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR;
        }

        Session session = openSession(card, Mode.COUNTDOWN, card.guardCountdownMs());
        if (session == null) {
            auditRefused(Mode.COUNTDOWN, "card_already_open", sha);
            return TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR;
        }
        auditLaunched(session);

        Runnable dismiss = null;
        try {
            if (!invokeLauncher(session)) {
                return TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR;
            }
            synchronized (lock) {
                waitUntilShownLocked(session, showTimeoutMs);
                if (!session.done && session.shown) {
                    waitCountdownLocked(session, card.guardCountdownMs());
                }
                if (!session.done) {
                    session.finishCountdown(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR, "unexpected_state");
                }
                return session.countdownOutcome == null
                        ? TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR
                        : session.countdownOutcome;
            }
        } catch (RuntimeException e) {
            synchronized (lock) {
                session.finishCountdown(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR, "controller_exception");
            }
            return TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR;
        } finally {
            dismiss = closeSession(session);
            auditCompleted(session);
            invokeDismiss(dismiss);
        }
    }

    @Override
    public TrustedPath.TypedYesProof awaitTypedYes(TrustedPath.ConfirmationCard card, long timeoutMs) {
        String sha = safeSha(card);
        if (safeIsMainThread()) {
            auditRefused(Mode.TYPED_YES, "main_thread", sha);
            return null;
        }
        if (card == null || sha.isEmpty() || timeoutMs <= 0L) {
            auditRefused(Mode.TYPED_YES, "invalid_card_or_timeout", sha);
            return null;
        }

        Session session = openSession(card, Mode.TYPED_YES, timeoutMs);
        if (session == null) {
            auditRefused(Mode.TYPED_YES, "card_already_open", sha);
            return null;
        }
        auditLaunched(session);

        Runnable dismiss = null;
        try {
            if (!invokeLauncher(session)) {
                return null;
            }
            long effectiveShowTimeoutMs = Math.min(showTimeoutMs, timeoutMs);
            synchronized (lock) {
                waitUntilShownLocked(session, effectiveShowTimeoutMs);
                if (!session.done && session.shown) {
                    waitTypedYesLocked(session, timeoutMs);
                }
                if (!session.done) {
                    session.finishTypedYes(null, "unexpected_state");
                }
                return session.typedYesProof;
            }
        } catch (RuntimeException e) {
            synchronized (lock) {
                session.finishTypedYes(null, "controller_exception");
            }
            return null;
        } finally {
            dismiss = closeSession(session);
            auditCompleted(session);
            invokeDismiss(dismiss);
        }
    }

    /**
     * Binds the UI Activity to {@code sessionId}, returning the {@link TrustedPath.ConfirmationCard}
     * to render and registering {@code onDismiss} so the controller can close the card when the
     * session finishes. Returns {@code null} for unknown, stale, or already-finished session IDs.
     */
    public TrustedPath.ConfirmationCard bindSession(String sessionId, Runnable onDismiss) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        synchronized (lock) {
            Session s = activeSession;
            if (s == null || s.done || !s.sessionId.equals(sessionId)) {
                return null;
            }
            s.dismissCallback = onDismiss;
            return s.card;
        }
    }

    /** Read-only lookup of the active card for {@code sessionId}, or {@code null} if unknown/stale. */
    public TrustedPath.ConfirmationCard cardForSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        synchronized (lock) {
            Session s = activeSession;
            if (s == null || s.done || !s.sessionId.equals(sessionId)) {
                return null;
            }
            return s.card;
        }
    }

    /**
     * Marks the card as actually visible and focused (e.g., Activity {@code onResume} AND
     * {@code onWindowFocusChanged(true)}). Subsequent calls for the same session do not reset the
     * shown timestamp. Stale/wrong session IDs are ignored.
     *
     * @return {@code true} iff {@code sessionId} matched the live, undecided session.
     */
    public boolean onCardShown(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        boolean newlyShown = false;
        String sha = "";
        synchronized (lock) {
            Session s = activeSession;
            if (s == null || s.done || !s.sessionId.equals(sessionId)) {
                return false;
            }
            if (!s.shown) {
                long now;
                try {
                    now = clockMs.getAsLong();
                } catch (RuntimeException e) {
                    failClosedLocked(s, "clock_error");
                    lock.notifyAll();
                    return false;
                }
                s.shown = true;
                s.shownAtMs = now;
                sha = s.card.announcementSha256();
                newlyShown = true;
                lock.notifyAll();
            }
        }
        if (newlyShown) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", "typed_confirm.shown");
            line.put("session_id", sessionId);
            line.put("announcement_sha256", sha);
            emitAudit(line);
        }
        return true;
    }

    /** Returns the controller-recorded shown timestamp for {@code sessionId}, or {@code -1L}. */
    public long sessionShownAtMs(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return -1L;
        }
        synchronized (lock) {
            Session s = activeSession;
            if (s == null || !s.sessionId.equals(sessionId) || !s.shown) {
                return -1L;
            }
            return s.shownAtMs;
        }
    }

    /** Returns the confirmation timeout in ms for the active {@code sessionId}, or {@code -1L}. */
    public long sessionTimeoutMs(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return -1L;
        }
        synchronized (lock) {
            Session s = activeSession;
            if (s == null || s.done || !s.sessionId.equals(sessionId)) {
                return -1L;
            }
            return s.timeoutMs;
        }
    }

    /** Reports that the owner tapped the Cancel button on the card. First verdict wins. */
    public boolean onCancelTap(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        synchronized (lock) {
            Session s = activeSession;
            if (s == null || s.done || !s.sessionId.equals(sessionId)) {
                return false;
            }
            boolean changed = s.mode == Mode.COUNTDOWN
                    ? s.finishCountdown(TrustedPath.TypedGuardOutcome.CANCELLED_BY_TAP, "cancel_tap")
                    : s.finishTypedYes(null, "cancel_tap");
            if (changed) {
                lock.notifyAll();
            }
            return changed;
        }
    }

    /** Reports that a key event or text input reached the card (cancels countdown with typing). */
    public boolean onTypingInput(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        synchronized (lock) {
            Session s = activeSession;
            if (s == null || s.done || !s.sessionId.equals(sessionId)) {
                return false;
            }
            boolean changed = s.mode == Mode.COUNTDOWN
                    ? s.finishCountdown(TrustedPath.TypedGuardOutcome.CANCELLED_BY_TYPING, "typing_input")
                    : s.finishTypedYes(null, "typing_input");
            if (changed) {
                lock.notifyAll();
            }
            return changed;
        }
    }

    /** Reports an obscured-window touch on the card (fails closed immediately). */
    public boolean onObscuredTouch(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        synchronized (lock) {
            Session s = activeSession;
            if (s == null || s.done || !s.sessionId.equals(sessionId)) {
                return false;
            }
            boolean changed = failClosedLocked(s, "window_obscured");
            if (changed) {
                lock.notifyAll();
            }
            return changed;
        }
    }

    /** Reports card pause, stop, focus loss, back press, early destroy, or UI error (fails closed). */
    public boolean onCardClosedOrError(String sessionId, String reason) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        synchronized (lock) {
            Session s = activeSession;
            if (s == null || s.done || !s.sessionId.equals(sessionId)) {
                return false;
            }
            boolean changed = failClosedLocked(s, reason == null ? "card_closed" : reason);
            if (changed) {
                lock.notifyAll();
            }
            return changed;
        }
    }

    /**
     * Submits a catastrophic {@link TrustedPath.TypedYesProof} captured by the card.
     * Ignored for stale/wrong session IDs or if a verdict was already recorded. Fails closed if
     * called before {@link #onCardShown(String)} or during a countdown session.
     */
    public boolean submitTypedYes(String sessionId, TrustedPath.TypedYesProof proof) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        synchronized (lock) {
            Session s = activeSession;
            if (s == null || s.done || !s.sessionId.equals(sessionId)) {
                return false;
            }
            boolean changed;
            if (s.mode != Mode.TYPED_YES) {
                changed = s.finishCountdown(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR, "unexpected_typed_yes");
            } else if (!s.shown) {
                changed = s.finishTypedYes(null, "submitted_before_shown");
            } else if (proof == null) {
                changed = s.finishTypedYes(null, "null_proof");
            } else {
                changed = s.finishTypedYes(proof, classifyTypedYesProofReason(proof));
            }
            if (changed) {
                lock.notifyAll();
            }
            return changed;
        }
    }

    /** Wakes any thread blocked on the injected clock (used by deterministic fake-clock tests). */
    public void onClockTick() {
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    /** True while a confirmation card session is currently active and undecided. */
    public boolean hasActiveSession() {
        synchronized (lock) {
            return activeSession != null && !activeSession.done;
        }
    }

    private Session openSession(TrustedPath.ConfirmationCard card, Mode mode, long timeoutMs) {
        synchronized (lock) {
            if (activeSession != null) {
                return null;
            }
            long launchedAt;
            try {
                launchedAt = clockMs.getAsLong();
            } catch (RuntimeException e) {
                return null;
            }
            Session s = new Session(mintSessionId(), card, mode, launchedAt, timeoutMs);
            activeSession = s;
            return s;
        }
    }

    private boolean invokeLauncher(Session session) {
        LaunchResult result;
        try {
            result = launcher.launchDetailed(session.sessionId);
        } catch (RuntimeException e) {
            synchronized (lock) {
                session.launchFailureReason = "launch_exception";
                failClosedLocked(session, "launch_exception");
            }
            auditLaunchFailed(session, "launch_exception");
            return false;
        }
        if (result == null || !result.launched()) {
            String detail = sanitizeReason(
                    result == null || result.failureReason() == null ? "launch_failed" : result.failureReason());
            synchronized (lock) {
                session.launchFailureReason = detail;
                failClosedLocked(session, "launch_failed");
            }
            auditLaunchFailed(session, detail);
            return false;
        }
        return true;
    }

    private void waitUntilShownLocked(Session session, long maxWaitMs) {
        while (!session.done && !session.shown) {
            long now = clockMs.getAsLong();
            long elapsed = now - session.launchedAtMs;
            if (elapsed < 0L) {
                failClosedLocked(session, "clock_regression");
                return;
            }
            long remaining = maxWaitMs - elapsed;
            if (remaining <= 0L) {
                failClosedLocked(session, "show_timeout");
                return;
            }
            try {
                lock.wait(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failClosedLocked(session, "interrupted");
                return;
            }
        }
    }

    private void waitCountdownLocked(Session session, long countdownMs) {
        while (!session.done) {
            long now = clockMs.getAsLong();
            long elapsed = now - session.shownAtMs;
            if (elapsed < 0L) {
                session.finishCountdown(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR, "clock_regression");
                return;
            }
            long remaining = countdownMs - elapsed;
            if (remaining <= 0L) {
                session.finishCountdown(TrustedPath.TypedGuardOutcome.ELAPSED_CLEAN, "elapsed_clean");
                return;
            }
            try {
                lock.wait(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                session.finishCountdown(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR, "interrupted");
                return;
            }
        }
    }

    private void waitTypedYesLocked(Session session, long timeoutMs) {
        while (!session.done) {
            long now = clockMs.getAsLong();
            long elapsed = now - session.shownAtMs;
            if (elapsed < 0L) {
                session.finishTypedYes(null, "clock_regression");
                return;
            }
            long remaining = timeoutMs - elapsed;
            if (remaining <= 0L) {
                session.finishTypedYes(null, "timeout");
                return;
            }
            try {
                lock.wait(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                session.finishTypedYes(null, "interrupted");
                return;
            }
        }
    }

    private Runnable closeSession(Session session) {
        synchronized (lock) {
            if (!session.done) {
                failClosedLocked(session, "unexpected_exit");
            }
            if (activeSession == session) {
                activeSession = null;
            }
            Runnable dismiss = session.dismissCallback;
            session.dismissCallback = null;
            return dismiss;
        }
    }

    private static boolean failClosedLocked(Session session, String reason) {
        return session.mode == Mode.COUNTDOWN
                ? session.finishCountdown(TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR, reason)
                : session.finishTypedYes(null, reason);
    }

    private boolean safeIsMainThread() {
        try {
            return isMainThread.getAsBoolean();
        } catch (RuntimeException e) {
            return true; // fail closed if thread check itself fails
        }
    }

    private String mintSessionId() {
        byte[] bytes = new byte[SESSION_ID_BYTES];
        rng.nextBytes(bytes);
        char[] out = new char[SESSION_ID_BYTES * 2];
        for (int i = 0; i < SESSION_ID_BYTES; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    private void auditRefused(Mode mode, String outcome, String announcementSha256) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "typed_confirm.refused");
        line.put("mode", mode.wire);
        line.put("outcome", sanitizeReason(outcome));
        if (!announcementSha256.isEmpty()) {
            line.put("announcement_sha256", announcementSha256);
        }
        emitAudit(line);
    }

    private void auditLaunched(Session session) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "typed_confirm.launched");
        line.put("session_id", session.sessionId);
        line.put("mode", session.mode.wire);
        line.put("announcement_sha256", session.card.announcementSha256());
        emitAudit(line);
    }

    private void auditLaunchFailed(Session session, String reason) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "typed_confirm.launch_failed");
        line.put("session_id", session.sessionId);
        line.put("mode", session.mode.wire);
        line.put("reason", sanitizeReason(reason));
        line.put("announcement_sha256", session.card.announcementSha256());
        emitAudit(line);
    }

    private void auditCompleted(Session session) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "typed_confirm.completed");
        line.put("session_id", session.sessionId);
        line.put("mode", session.mode.wire);
        String outcome;
        if (session.mode == Mode.COUNTDOWN) {
            TrustedPath.TypedGuardOutcome o = session.countdownOutcome == null
                    ? TrustedPath.TypedGuardOutcome.OBSCURED_OR_ERROR
                    : session.countdownOutcome;
            outcome = o.name();
        } else {
            outcome = classifyTypedYesProofOutcome(session.typedYesProof);
        }
        line.put("outcome", outcome);
        line.put("reason", session.outcomeReason == null ? "unknown" : session.outcomeReason);
        if (session.launchFailureReason != null && !"launch_failed".equals(session.launchFailureReason)) {
            line.put("launch_reason", session.launchFailureReason);
        }
        line.put("announcement_sha256", session.card.announcementSha256());
        emitAudit(line);
    }

    private static String classifyTypedYesProofOutcome(TrustedPath.TypedYesProof proof) {
        if (proof == null) {
            return "CANCELLED_OR_TIMEOUT";
        }
        if (proof.windowObscured()) {
            return "PROOF_SUBMITTED_OBSCURED";
        }
        if (proof.inputSource() != TrustedPath.TypedInputSource.IME_SINGLE_CHAR_COMMITS
                || proof.singleCharCommitCount() <= 0) {
            return "PROOF_SUBMITTED_TAINTED";
        }
        return "PROOF_SUBMITTED";
    }

    private static String classifyTypedYesProofReason(TrustedPath.TypedYesProof proof) {
        if (proof == null) {
            return "null_proof";
        }
        if (proof.windowObscured()) {
            return "proof_submitted_obscured";
        }
        if (proof.inputSource() != TrustedPath.TypedInputSource.IME_SINGLE_CHAR_COMMITS
                || proof.singleCharCommitCount() <= 0) {
            return "proof_submitted_tainted";
        }
        return "proof_submitted";
    }

    private void emitAudit(Map<String, Object> line) {
        try {
            audit.accept(line);
        } catch (RuntimeException ignored) {
            // Audit sink failures never undo a fail-closed verdict or leak an active session.
        }
    }

    private static void invokeDismiss(Runnable dismiss) {
        if (dismiss != null) {
            try {
                dismiss.run();
            } catch (RuntimeException ignored) {
                // Best-effort UI close; verdict is already finalized.
            }
        }
    }

    private static String safeSha(TrustedPath.ConfirmationCard card) {
        if (card == null || card.announcementSha256() == null) {
            return "";
        }
        return card.announcementSha256().trim();
    }

    private static String sanitizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "unknown";
        }
        String lower = reason.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(Math.min(lower.length(), 48));
        for (int i = 0; i < lower.length() && sb.length() < 48; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.') {
                sb.append(c);
            }
        }
        return sb.length() == 0 ? "unknown" : sb.toString();
    }
}
