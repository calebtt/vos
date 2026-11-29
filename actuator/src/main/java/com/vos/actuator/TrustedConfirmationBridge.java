package com.vos.actuator;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The spoken trusted-path confirmation (§5.5 step 6): connects what the offline engine hears in the
 * confirm window ({@link OfflineGrammar#confirm}) to the Announcer's owner verdict
 * ({@link ActuatorTeamWiring#confirmByOwner} / {@link ActuatorTeamWiring#declineByOwner}).
 *
 * <ul>
 *   <li><b>One window at a time.</b> {@link #openWindow} refuses while another window is open, so
 *       the owner's "yes" can never be credited to a different act than the one announced.</li>
 *   <li><b>Only a strict "yes" confirms.</b> {@link OfflineGrammar.Command#YES} calls
 *       {@code confirmByOwner}; every other verdict ({@code CANCEL}: "stop", "no", "yeah",
 *       "yes please", "yes?", a low-confidence "yes", a negation in any alternative, silence, a
 *       timeout) calls {@code declineByOwner}. A partial with no fail-safe word keeps listening.</li>
 *   <li><b>The first verdict closes the window</b>, atomically, before the wiring is called; any
 *       recognition after that (a late final from {@link OfflineRecognizer#stop}) is
 *       {@link Decision#IGNORED} and never confirms.</li>
 * </ul>
 *
 * <p>Pure Java (no {@code android.*}), thread-safe. Audit lines carry ids, the act class and the
 * verdict only, never recognized speech or screen text.
 */
public final class TrustedConfirmationBridge {
    /** What one recognition (or the timeout) did to the window. */
    public enum Decision {
        /** No window was open: the recognition was dropped and nothing was confirmed. */
        IGNORED,
        /** A partial with no fail-safe word: the window stays open. */
        KEEP_LISTENING,
        /** A strict "yes": the owner's confirmation was granted on the bus. */
        CONFIRMED,
        /** Anything else, or a "yes" the wiring could not honour (turn cancelled, nothing pending). */
        DECLINED
    }

    private final ActuatorTeamWiring wiring;
    private final Consumer<Map<String, Object>> audit;

    // Guarded by this.
    private ActuatorTeamWiring.PendingConfirmation active;

    public TrustedConfirmationBridge(ActuatorTeamWiring wiring, Consumer<Map<String, Object>> audit) {
        if (wiring == null || audit == null) {
            throw new IllegalArgumentException("wiring and audit are required");
        }
        this.wiring = wiring;
        this.audit = audit;
    }

    /**
     * Opens the confirm window for the pending act {@code (turnId, actId)}. False when nothing is
     * pending for it or another window is already open (never replaced).
     */
    public boolean openWindow(String turnId, String actId) {
        if (turnId == null || actId == null) {
            emit("trusted_confirm.refused", null, "bad_ids");
            return false;
        }
        ActuatorTeamWiring.PendingConfirmation p = wiring.pending(turnId, actId);
        if (p == null) {
            emit("trusted_confirm.refused", null, "nothing_pending", turnId, actId);
            return false;
        }
        synchronized (this) {
            if (active != null) {
                emit("trusted_confirm.refused", p, "window_busy");
                return false;
            }
            active = p;
        }
        emit("trusted_confirm.opened", p, null);
        return true;
    }

    /**
     * Feeds one recognition heard in the window ({@code null} means silence, timeout or engine
     * error, which always declines).
     */
    public Decision onRecognition(OfflineRecognizer.Recognition r) {
        OfflineGrammar.Command c;
        ActuatorTeamWiring.PendingConfirmation p;
        synchronized (this) {
            if (active == null) {
                return Decision.IGNORED; // no window, or a late result after it closed
            }
            c = OfflineGrammar.confirm(r);
            if (c == null) {
                return Decision.KEEP_LISTENING;
            }
            p = active;
            active = null; // closed before the wiring runs: nothing after this can count
        }
        if (c == OfflineGrammar.Command.YES) {
            boolean ok = wiring.confirmByOwner(p.turnId, p.actId);
            emit("trusted_confirm.decided", p, ok ? "confirmed" : "confirm_failed");
            return ok ? Decision.CONFIRMED : Decision.DECLINED;
        }
        wiring.declineByOwner(p.turnId, p.actId);
        emit("trusted_confirm.decided", p, "declined");
        return Decision.DECLINED;
    }

    /** The confirm window timed out: silence never means yes, so this declines. */
    public Decision onTimeout() {
        return onRecognition(null);
    }

    public synchronized boolean isOpen() {
        return active != null;
    }

    /** The act the open window is asking about, or null. */
    public synchronized ActuatorTeamWiring.PendingConfirmation active() {
        return active;
    }

    private void emit(String event, ActuatorTeamWiring.PendingConfirmation p, String verdict) {
        emit(event, p, verdict, p == null ? null : p.turnId, p == null ? null : p.actId);
    }

    private void emit(String event, ActuatorTeamWiring.PendingConfirmation p, String verdict,
            String turnId, String actId) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        if (turnId != null) {
            line.put("turnId", safeId(turnId));
        }
        if (actId != null) {
            line.put("actId", safeId(actId));
        }
        if (p != null && p.actClass != null) {
            line.put("act_class", p.actClass);
        }
        if (verdict != null) {
            line.put("verdict", verdict);
        }
        try {
            audit.accept(line);
        } catch (RuntimeException ignored) {
            // the audit's own failures are its to report; a verdict is never undone by them
        }
    }

    private static String safeId(String s) {
        return s.matches("[A-Za-z0-9_.:-]{1,128}") ? s : "(invalid)";
    }
}
