package com.vos.ipc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The agent team's runtime message bus (§3.7, decision 22): one per UID (the session's roles in
 * one, the actuator's in the other), carrying {@link AgentMsg} envelopes between registered roles
 * and auditing every one of them, delivered or refused, with its {@code from_role}.
 *
 * <p>On top of {@link AgentMsg#check} it enforces the team rules that need state:
 * <ul>
 *   <li>M1-TEAM-01 (#145): a session role never hands an irreversible act (§5.5 classes such as
 *       {@code comms.*}, {@code finance.*}, {@code settings.security}) straight to the Operator,
 *       Duplex or Files role; it is rerouted to the Announcer, which confirms on the trusted path.
 *       An actuator role never reaches a cloud backend or any egress through the bus.</li>
 *   <li>M1-TEAM-02 (#146): {@link #cancelTurn} marks the turn cancelled before fanning out, so no
 *       act for it is delivered afterwards; actuator roles stop first and synchronously, session
 *       roles are cancelled on an executor, so a stalled session role cannot hold up the stop.</li>
 *   <li>M1-TEAM-03 (#72): the Conductor settles proposals ({@link #settleProposals}); an actuator
 *       veto goes to the Conductor typed, and the vetoed act is never retried on that turn (unless
 *       the owner overrides, or a {@code needs_confirmation} veto is answered on the trusted path);
 *       at most {@link AgentMsg#MAX_ESCALATIONS} escalations per goal; the owner's override beats
 *       both the Conductor and the actuator ({@link #ownerOverride}).</li>
 * </ul>
 *
 * <p>Handlers run outside the bus's lock. "No late act" means no envelope is delivered for a turn
 * once {@link #cancelTurn} has marked it; a delivery already in a handler when the cancel lands is
 * stopped by that handler's {@link RoleHandler#onCancel}.
 */
public final class AgentTeamBus {
    /** A role's in-process endpoint. */
    public interface RoleHandler {
        /** An envelope for this role. Returns a reply (dispatched through the bus in turn) or null. */
        AgentMsg onMessage(AgentMsg msg);

        /** Stop everything for this turn now (the stop fan-out, or a targeted {@code cancel}). */
        default void onCancel(String goalId, String turnId, String reason) {
        }
    }

    public enum Outcome {
        DELIVERED, REFUSED, REROUTED_TO_ANNOUNCER, NO_HANDLER, HANDLER_FAILED
    }

    public static final String VERDICT_DELIVERED = "delivered";
    public static final String VERDICT_STAGED_CROSS_UID = "staged_cross_uid";
    public static final String VERDICT_REFUSED = "refused";
    public static final String VERDICT_NO_HANDLER = "no_handler";
    public static final String VERDICT_HANDLER_FAILED = "handler_failed";
    public static final String VERDICT_REROUTED = "rerouted_to_announcer";
    public static final String VERDICT_ANNOUNCER_DELIVERY = "announcer_delivery";
    public static final String VERDICT_ACTUATOR_EGRESS = "refused_actuator_egress";
    public static final String VERDICT_TURN_CANCELLED = "refused_turn_cancelled";
    public static final String VERDICT_VETO = "veto";
    public static final String VERDICT_VETO_RETRY = "refused_veto_retry";
    public static final String VERDICT_MAX_ESCALATIONS = "refused_max_escalations";
    public static final String VERDICT_CANCEL = "cancel";
    public static final String VERDICT_CANCEL_FAILED = "cancel_failed";
    public static final String VERDICT_PROPOSAL = "proposal";
    public static final String VERDICT_BAD_PROPOSAL = "refused_bad_proposal";
    public static final String VERDICT_SUPERSEDED = "superseded_by_owner";

    /** How many cancelled turns, vetoed acts, escalation counts and overrides the bus remembers. */
    public static final int MAX_TRACKED = 256;
    /** A reply chain longer than this is cut (two handlers answering each other forever). */
    static final int MAX_REPLY_DEPTH = 8;

    /**
     * §5.5 act-class roots that are irreversible: the act itself is the commitment (a sent message,
     * a payment, a deleted file, a changed lock). Prefix match on dot boundaries.
     */
    static final List<String> IRREVERSIBLE_ROOTS = List.of("comms", "finance", "payments", "settings.security",
            "auth", "delete", "account");
    private static final Pattern ACT_CLASS = Pattern.compile("[a-z][a-z_]{0,31}(?:\\.[a-z][a-z_]{0,31}){0,3}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");

    private static final ExecutorService DEFAULT_SESSION_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "vos-team-cancel");
        t.setDaemon(true);
        return t;
    });

    private final Consumer<Map<String, Object>> audit;
    private final LongSupplier clockMs;
    private final Executor sessionExecutor;
    private final Map<AgentMsg.Role, RoleHandler> handlers = new ConcurrentHashMap<>();

    // All guarded by this.
    private final Map<String, Boolean> cancelledTurns = bounded();
    private final Map<String, String> vetoedActs = bounded(); // turnId + "/" + actId -> Q23 reason
    private final Map<String, Boolean> trustedConfirmedActs = bounded(); // turnId + "/" + actId -> Announcer confirmed
    private final Map<String, Integer> escalations = bounded(); // goalId -> accepted escalations
    private final Map<String, String> overrides = bounded(); // goalId + "/" + turnId -> reason

    public AgentTeamBus(Consumer<Map<String, Object>> audit) {
        this(audit, () -> System.nanoTime() / 1_000_000L, DEFAULT_SESSION_EXECUTOR);
    }

    public AgentTeamBus(Consumer<Map<String, Object>> audit, LongSupplier clockMs) {
        this(audit, clockMs, DEFAULT_SESSION_EXECUTOR);
    }

    /** {@code sessionExecutor}: where session roles' cancels run (never the caller's thread). */
    public AgentTeamBus(Consumer<Map<String, Object>> audit, LongSupplier clockMs, Executor sessionExecutor) {
        if (audit == null || clockMs == null || sessionExecutor == null) {
            throw new IllegalArgumentException("audit, clock and executor are required");
        }
        this.audit = audit;
        this.clockMs = clockMs;
        this.sessionExecutor = sessionExecutor;
    }

    public void registerRole(AgentMsg.Role role, RoleHandler handler) {
        if (role == null || handler == null) {
            throw new IllegalArgumentException("role and handler are required");
        }
        handlers.put(role, handler);
    }

    public void unregisterRole(AgentMsg.Role role) {
        if (role != null) {
            handlers.remove(role);
        }
    }

    public boolean isRegistered(AgentMsg.Role role) {
        return role != null && handlers.containsKey(role);
    }

    public synchronized boolean isCancelled(String turnId) {
        return turnId != null && cancelledTurns.containsKey(turnId);
    }

    public synchronized boolean isVetoed(String turnId, String actId) {
        return vetoedActs.containsKey(turnId + "/" + actId);
    }

    /**
     * Records an Announcer-owned trusted-path confirmation for {@code (turnId, actId)} (§5.5).
     * Only {@link AgentMsg.Role#ANNOUNCER} may grant this; a session-authored payload flag
     * ({@code confirmed_by_trusted_path}) is never trusted on its own.
     */
    public boolean confirmTrustedAct(AgentMsg.Role confirmer, String turnId, String actId) {
        boolean validIds = turnId != null && ID.matcher(turnId).matches()
                && actId != null && ID.matcher(actId).matches();
        boolean allowed = confirmer == AgentMsg.Role.ANNOUNCER && validIds;
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "agent.trusted_confirm");
        line.put("from_role", confirmer == null ? null : confirmer.wire());
        line.put("turnId", turnId != null && ID.matcher(turnId).matches() ? turnId : "(invalid)");
        line.put("actId", actId != null && ID.matcher(actId).matches() ? actId : "(invalid)");
        line.put("verdict", allowed ? "confirmed" : VERDICT_REFUSED);
        audit.accept(line);
        if (!allowed) {
            return false;
        }
        synchronized (this) {
            if (cancelledTurns.containsKey(turnId)) {
                return false;
            }
            trustedConfirmedActs.put(turnId + "/" + actId, Boolean.TRUE);
            return true;
        }
    }

    public synchronized boolean isTrustedConfirmed(String turnId, String actId) {
        return turnId != null && actId != null && trustedConfirmedActs.containsKey(turnId + "/" + actId);
    }

    public synchronized int escalationCount(String goalId) {
        Integer n = escalations.get(goalId);
        return n == null ? 0 : n;
    }

    // ---------------------------------------------------------------- dispatch

    public static final class DispatchResult {
        public final Outcome outcome;
        public final String verdict;
        /** Why it was refused ({@link AgentMsg#check}'s text or the bus rule), else null. */
        public final String reason;
        /** The envelope actually handed to a handler (the Announcer's copy when rerouted), or null. */
        public final AgentMsg delivered;
        /** How many handler calls this dispatch made (replies not counted). */
        public final int handlerCalls;
        /** The handler's reply, or null. */
        public final AgentMsg reply;
        /** The reply's own dispatch, or null. */
        public final DispatchResult replyResult;

        DispatchResult(Outcome outcome, String verdict, String reason, AgentMsg delivered, int handlerCalls,
                AgentMsg reply, DispatchResult replyResult) {
            this.outcome = outcome;
            this.verdict = verdict;
            this.reason = reason;
            this.delivered = delivered;
            this.handlerCalls = handlerCalls;
            this.reply = reply;
            this.replyResult = replyResult;
        }

        public boolean refused() {
            return outcome == Outcome.REFUSED;
        }

        static DispatchResult refused(String verdict, String reason) {
            return new DispatchResult(Outcome.REFUSED, verdict, reason, null, 0, null, null);
        }
    }

    /** Validates, audits and delivers one envelope (see the class comment for the rules). */
    public DispatchResult dispatch(AgentMsg msg) {
        return dispatch(msg, 0, false);
    }

    private DispatchResult dispatch(AgentMsg msg, int depth, boolean ownerAuthorized) {
        if (msg == null) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", "agent.msg");
            line.put("from_role", null);
            line.put("verdict", VERDICT_REFUSED);
            line.put("reason", "null envelope");
            audit.accept(line);
            return DispatchResult.refused(VERDICT_REFUSED, "null envelope");
        }
        String bad = msg.check();
        if (bad != null) {
            return refuse(msg, VERDICT_REFUSED, bad);
        }
        if (msg.from.actuator && attemptsEgress(msg.payload)) {
            return refuse(msg, VERDICT_ACTUATOR_EGRESS, "an actuator role never reaches a cloud backend or egress");
        }
        String rule;
        boolean trustedConfirmed;
        synchronized (this) {
            String id = actId(msg.payload);
            trustedConfirmed = id != null && trustedConfirmedActs.containsKey(msg.turnId + "/" + id);
            rule = stateRule(msg, ownerAuthorized, trustedConfirmed);
            if (rule == null && msg.kind == AgentMsg.Kind.ESCALATE) {
                escalations.put(msg.goalId, escalationCount(msg.goalId) + 1);
            }
            if (rule == null && msg.isVeto()) {
                JSONObject v = msg.payload.optJSONObject("veto");
                vetoedActs.put(msg.turnId + "/" + v.optString("actId"), v.optString("reason"));
            }
        }
        if (rule != null) {
            return refuse(msg, rule, ruleReason(rule));
        }
        if (!msg.from.actuator && isExecutor(msg.to) && msg.kind != AgentMsg.Kind.CANCEL
                && irreversible(msg.payload) && !trustedConfirmed) {
            return reroute(msg, depth);
        }
        return deliver(msg, msg.isVeto() ? VERDICT_VETO : VERDICT_DELIVERED, depth);
    }

    /** The stateful refusals, under the lock; null when the envelope may go. */
    private String stateRule(AgentMsg msg, boolean ownerAuthorized, boolean trustedConfirmed) {
        if (msg.kind != AgentMsg.Kind.CANCEL && cancelledTurns.containsKey(msg.turnId)) {
            return VERDICT_TURN_CANCELLED;
        }
        if (msg.kind == AgentMsg.Kind.ESCALATE && escalationCount(msg.goalId) >= AgentMsg.MAX_ESCALATIONS) {
            return VERDICT_MAX_ESCALATIONS;
        }
        if (msg.to.actuator && msg.kind != AgentMsg.Kind.CANCEL && !ownerAuthorized) {
            String actId = actId(msg.payload);
            String vetoReason = actId == null ? null : vetoedActs.get(msg.turnId + "/" + actId);
            if (vetoReason != null && !overrides.containsKey(msg.goalId + "/" + msg.turnId)
                    && !("needs_confirmation".equals(vetoReason) && trustedConfirmed)) {
                return VERDICT_VETO_RETRY;
            }
        }
        return null;
    }

    private static String ruleReason(String rule) {
        switch (rule) {
            case VERDICT_TURN_CANCELLED:
                return "the turn was cancelled";
            case VERDICT_MAX_ESCALATIONS:
                return "at most " + AgentMsg.MAX_ESCALATIONS + " escalations per goal";
            case VERDICT_VETO_RETRY:
                return "an act the actuator vetoed is not retried on this turn";
            default:
                return rule;
        }
    }

    private DispatchResult refuse(AgentMsg msg, String verdict, String reason) {
        Map<String, Object> line = msg.auditLine(verdict);
        line.put("reason", reason);
        audit.accept(line);
        return DispatchResult.refused(verdict, reason);
    }

    private DispatchResult reroute(AgentMsg msg, int depth) {
        JSONObject p;
        try {
            p = new JSONObject(msg.payload.toString());
            p.put("rerouted_from", msg.to.wire());
            p.put("reroute_reason", "irreversible_act");
            p.put("needs_trusted_confirmation", true);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        AgentMsg toAnnouncer = new AgentMsg(msg.from, AgentMsg.Role.ANNOUNCER, msg.goalId, msg.turnId, msg.kind, p,
                msg.origin);
        Map<String, Object> line = msg.auditLine(VERDICT_REROUTED);
        String cls = actClass(msg.payload);
        if (cls != null && ACT_CLASS.matcher(cls).matches()) { // a class token, never free text
            line.put("act_class", cls);
        }
        audit.accept(line);
        String bad = toAnnouncer.check();
        if (bad != null) { // never falls back to the original target
            return refuse(toAnnouncer, VERDICT_REFUSED, bad);
        }
        DispatchResult d = deliver(toAnnouncer, VERDICT_ANNOUNCER_DELIVERY, depth);
        Outcome o = d.outcome == Outcome.DELIVERED ? Outcome.REROUTED_TO_ANNOUNCER : d.outcome;
        return new DispatchResult(o, VERDICT_REROUTED, d.reason, d.delivered, d.handlerCalls, d.reply, d.replyResult);
    }

    private DispatchResult deliver(AgentMsg msg, String verdict, int depth) {
        RoleHandler h = handlers.get(msg.to);
        if (h == null) {
            if (depth > 0 && msg.crossesUid()) {
                // Reply addressed to a role in the opposite UID: validated by dispatch() rules
                // above and audited here as staged for Binder return without a spurious no_handler line.
                String stagedVerdict = msg.isVeto() ? VERDICT_VETO : VERDICT_STAGED_CROSS_UID;
                audit.accept(msg.auditLine(stagedVerdict));
                return new DispatchResult(Outcome.DELIVERED, stagedVerdict, null, msg, 0, null, null);
            }
            audit.accept(msg.auditLine(VERDICT_NO_HANDLER));
            return new DispatchResult(Outcome.NO_HANDLER, VERDICT_NO_HANDLER, "no handler for " + msg.to.wire(), null,
                    0, null, null);
        }
        audit.accept(msg.auditLine(verdict)); // audited before the role acts on it
        AgentMsg reply;
        try {
            if (msg.kind == AgentMsg.Kind.CANCEL) {
                h.onCancel(msg.goalId, msg.turnId, msg.payload.optString("reason", "cancel"));
                reply = null;
            } else {
                reply = h.onMessage(msg);
            }
        } catch (RuntimeException e) {
            Map<String, Object> line = msg.auditLine(VERDICT_HANDLER_FAILED);
            line.put("error", e.getClass().getSimpleName());
            audit.accept(line);
            return new DispatchResult(Outcome.HANDLER_FAILED, VERDICT_HANDLER_FAILED, e.getClass().getSimpleName(),
                    msg, 1, null, null);
        }
        DispatchResult replyResult = null;
        if (reply != null) {
            if (depth + 1 >= MAX_REPLY_DEPTH) {
                replyResult = refuse(reply, VERDICT_REFUSED, "reply chain too long");
            } else {
                replyResult = dispatch(reply, depth + 1, false);
            }
        }
        return new DispatchResult(Outcome.DELIVERED, verdict, null, msg, 1, reply, replyResult);
    }

    // ---------------------------------------------------------------- classification

    private static boolean isExecutor(AgentMsg.Role r) {
        return r == AgentMsg.Role.OPERATOR || r == AgentMsg.Role.DUPLEX || r == AgentMsg.Role.FILES;
    }

    /** Whether the payload asks for an irreversible act (top level or in an {@code act} object). */
    public static boolean irreversible(JSONObject payload) {
        if (payload == null) {
            return false;
        }
        if (payload.optBoolean("irreversible", false)) {
            return true;
        }
        JSONObject act = payload.optJSONObject("act");
        if (act != null && act.optBoolean("irreversible", false)) {
            return true;
        }
        String cls = actClass(payload);
        if (cls == null) {
            return false;
        }
        cls = cls.trim().toLowerCase(Locale.ROOT);
        for (String root : IRREVERSIBLE_ROOTS) {
            if (cls.equals(root) || cls.startsWith(root + ".")) {
                return true;
            }
        }
        return false;
    }

    private static String actClass(JSONObject payload) {
        String cls = payload.optString("act_class", null);
        if (cls == null) {
            JSONObject act = payload.optJSONObject("act");
            cls = act == null ? null : act.optString("act_class", act.optString("class", null));
        }
        return cls;
    }

    private static String actId(JSONObject payload) {
        String id = payload.optString("actId", null);
        if (id == null) {
            JSONObject act = payload.optJSONObject("act");
            id = act == null ? null : act.optString("actId", null);
        }
        return id;
    }

    /** Whether an actuator role's payload tries to reach a cloud backend or any egress. */
    public static boolean attemptsEgress(JSONObject payload) {
        return payload != null && (payload.has("cloud_backend") || payload.has("egress_url")
                || payload.optString("where", "").startsWith("cloud:"));
    }

    // ---------------------------------------------------------------- cancel (M1-TEAM-02)

    public static final class CancelReport {
        public final boolean refused;
        public final String reason;
        /** The turn was already cancelled; nothing was fanned out again. */
        public final boolean alreadyCancelled;
        /** Actuator roles that were cancelled, synchronously, before this returned. */
        public final List<AgentMsg.Role> actuatorCancelled;
        /** Session roles whose cancel was handed to the executor. */
        public final List<AgentMsg.Role> sessionCancelling;
        /** From the start of the fan-out until every actuator role's onCancel returned. */
        public final long actuatorStopMs;
        private final CountDownLatch sessionDone;

        CancelReport(boolean refused, String reason, boolean alreadyCancelled, List<AgentMsg.Role> actuatorCancelled,
                List<AgentMsg.Role> sessionCancelling, long actuatorStopMs, CountDownLatch sessionDone) {
            this.refused = refused;
            this.reason = reason;
            this.alreadyCancelled = alreadyCancelled;
            this.actuatorCancelled = Collections.unmodifiableList(actuatorCancelled);
            this.sessionCancelling = Collections.unmodifiableList(sessionCancelling);
            this.actuatorStopMs = actuatorStopMs;
            this.sessionDone = sessionDone;
        }

        static CancelReport refused(String reason) {
            return new CancelReport(true, reason, false, List.of(), List.of(), 0, new CountDownLatch(0));
        }

        /** Waits until every session role's onCancel returned (tests, shutdown). */
        public boolean awaitSession(long timeoutMs) throws InterruptedException {
            return sessionDone.await(timeoutMs, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * The stop fan-out: marks {@code turnId} cancelled, then sends {@code cancel} to every registered
     * role but the initiator. Actuator roles first, on this thread; session roles on the executor.
     * Only the Conductor or an actuator role may initiate (as {@link AgentMsg#check}).
     */
    public CancelReport cancelTurn(AgentMsg.Role initiator, String goalId, String turnId, String reason) {
        if (initiator == null || (initiator != AgentMsg.Role.CONDUCTOR && !initiator.actuator)) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", "agent.cancel_turn");
            line.put("from_role", initiator == null ? null : initiator.wire());
            line.put("turnId", turnId != null && ID.matcher(turnId).matches() ? turnId : "(invalid)");
            line.put("verdict", VERDICT_REFUSED);
            line.put("reason", "a cancel comes from the Conductor or the actuator");
            audit.accept(line);
            return CancelReport.refused("a cancel comes from the Conductor or the actuator");
        }
        AgentMsg probe = cancelMsg(initiator, initiator == AgentMsg.Role.CONDUCTOR ? AgentMsg.Role.OPERATOR
                : AgentMsg.Role.CONDUCTOR, goalId, turnId, reason);
        String bad = probe.check();
        if (bad != null) {
            refuse(probe, VERDICT_REFUSED, bad);
            return CancelReport.refused(bad);
        }
        synchronized (this) { // before any cancel goes out: nothing for this turn is delivered after this
            if (cancelledTurns.containsKey(turnId)) {
                return new CancelReport(false, null, true, List.of(), List.of(), 0, new CountDownLatch(0));
            }
            cancelledTurns.put(turnId, Boolean.TRUE);
        }
        List<AgentMsg.Role> actuator = new ArrayList<>();
        List<AgentMsg.Role> session = new ArrayList<>();
        for (AgentMsg.Role r : AgentMsg.Role.values()) { // enum order: stable, testable
            if (r != initiator && handlers.containsKey(r)) {
                (r.actuator ? actuator : session).add(r);
            }
        }
        long t0 = clockMs.getAsLong();
        List<AgentMsg.Role> actuatorDone = new ArrayList<>();
        for (AgentMsg.Role r : actuator) {
            RoleHandler h = handlers.get(r);
            if (h != null && runCancel(cancelMsg(initiator, r, goalId, turnId, reason), h, reason)) {
                actuatorDone.add(r);
            }
        }
        long actuatorStopMs = clockMs.getAsLong() - t0;
        CountDownLatch sessionDone = new CountDownLatch(session.size());
        List<AgentMsg.Role> sessionScheduled = new ArrayList<>();
        for (AgentMsg.Role r : session) {
            RoleHandler h = handlers.get(r);
            AgentMsg c = cancelMsg(initiator, r, goalId, turnId, reason);
            if (h == null) {
                sessionDone.countDown();
                continue;
            }
            try {
                sessionExecutor.execute(() -> {
                    try {
                        runCancel(c, h, reason);
                    } finally {
                        sessionDone.countDown();
                    }
                });
                sessionScheduled.add(r);
            } catch (RejectedExecutionException e) { // never inline: that would block the caller
                Map<String, Object> line = c.auditLine(VERDICT_CANCEL_FAILED);
                line.put("error", e.getClass().getSimpleName());
                audit.accept(line);
                sessionDone.countDown();
            }
        }
        if (!actuator.isEmpty() || !session.isEmpty()) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", "agent.cancel_turn");
            line.put("from_role", initiator.wire());
            line.put("goalId", goalId);
            line.put("turnId", turnId);
            line.put("actuator_roles", actuatorDone.size());
            line.put("session_roles", sessionScheduled.size());
            line.put("actuator_stop_ms", actuatorStopMs);
            line.put("verdict", VERDICT_CANCEL);
            audit.accept(line);
        }
        return new CancelReport(false, null, false, actuatorDone, sessionScheduled, actuatorStopMs, sessionDone);
    }

    private static AgentMsg cancelMsg(AgentMsg.Role from, AgentMsg.Role to, String goalId, String turnId,
            String reason) {
        JSONObject p = new JSONObject();
        try {
            p.put("reason", reason == null ? "cancel" : reason);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return new AgentMsg(from, to, goalId, turnId, AgentMsg.Kind.CANCEL, p, "role:" + from.wire());
    }

    private boolean runCancel(AgentMsg c, RoleHandler h, String reason) {
        audit.accept(c.auditLine(VERDICT_CANCEL));
        try {
            h.onCancel(c.goalId, c.turnId, reason == null ? "cancel" : reason);
            return true;
        } catch (RuntimeException e) {
            Map<String, Object> line = c.auditLine(VERDICT_CANCEL_FAILED);
            line.put("error", e.getClass().getSimpleName());
            audit.accept(line);
            return false;
        }
    }

    // ---------------------------------------------------------------- conflict (M1-TEAM-03)

    public static final class SettleResult {
        /** The proposals that were well formed (audited {@code proposal}). */
        public final List<AgentMsg> accepted;
        /** The proposals that were refused (audited). */
        public final List<AgentMsg> refused;
        /** The Conductor's choice's dispatch; refused if the choice was not the Conductor's. */
        public final DispatchResult choice;

        SettleResult(List<AgentMsg> accepted, List<AgentMsg> refused, DispatchResult choice) {
            this.accepted = Collections.unmodifiableList(accepted);
            this.refused = Collections.unmodifiableList(refused);
            this.choice = choice;
        }
    }

    /**
     * Session roles propose (a {@code result} to the Conductor); the Conductor decides. Every
     * proposal is checked and audited, none is delivered; only {@code conductorChoice} is dispatched.
     * After the owner's override on this goal and turn, everything here is superseded.
     */
    public SettleResult settleProposals(String goalId, String turnId, List<AgentMsg> proposals,
            AgentMsg conductorChoice) {
        boolean superseded;
        synchronized (this) {
            superseded = overrides.containsKey(goalId + "/" + turnId);
        }
        List<AgentMsg> ok = new ArrayList<>();
        List<AgentMsg> no = new ArrayList<>();
        for (AgentMsg p : proposals == null ? List.<AgentMsg>of() : proposals) {
            if (p == null) {
                continue;
            }
            String bad = p.check();
            if (bad == null && superseded) {
                refuse(p, VERDICT_SUPERSEDED, "the owner overrode this goal");
                no.add(p);
                continue;
            }
            if (bad == null && (p.kind != AgentMsg.Kind.RESULT || p.to != AgentMsg.Role.CONDUCTOR || p.from.actuator
                    || !p.goalId.equals(goalId) || !p.turnId.equals(turnId))) {
                bad = "a proposal is a session role's result to the Conductor on this goal and turn";
            }
            if (bad != null) {
                refuse(p, bad.startsWith("a proposal") ? VERDICT_BAD_PROPOSAL : VERDICT_REFUSED, bad);
                no.add(p);
            } else {
                audit.accept(p.auditLine(VERDICT_PROPOSAL));
                ok.add(p);
            }
        }
        DispatchResult choice;
        if (conductorChoice == null || conductorChoice.from != AgentMsg.Role.CONDUCTOR
                || !goalId.equals(conductorChoice.goalId) || !turnId.equals(conductorChoice.turnId)) {
            choice = conductorChoice == null ? DispatchResult.refused(VERDICT_REFUSED, "no choice")
                    : refuse(conductorChoice, VERDICT_REFUSED, "only the Conductor's choice on this goal and turn");
        } else if (superseded) {
            choice = refuse(conductorChoice, VERDICT_SUPERSEDED, "the owner overrode this goal");
        } else {
            choice = dispatch(conductorChoice);
        }
        return new SettleResult(ok, no, choice);
    }

    /**
     * The owner's override (it beats the Conductor and the actuator): audited, lifts the veto lock on
     * this goal's turn, and supersedes any later settlement of proposals for it. {@code ownerChoice}
     * (optional, from the Conductor, carrying out the owner's word) is dispatched past the veto lock;
     * the irreversible-act reroute and turn cancellation still apply.
     */
    public DispatchResult ownerOverride(String goalId, String turnId, String reason, AgentMsg ownerChoice) {
        boolean ok = goalId != null && ID.matcher(goalId).matches() && turnId != null && ID.matcher(turnId).matches();
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "agent.owner_override");
        line.put("goalId", ok ? goalId : "(invalid)");
        line.put("turnId", ok ? turnId : "(invalid)");
        line.put("verdict", ok ? "owner_override" : VERDICT_REFUSED);
        audit.accept(line);
        if (!ok) {
            return DispatchResult.refused(VERDICT_REFUSED, "bad goalId or turnId");
        }
        synchronized (this) {
            overrides.put(goalId + "/" + turnId, reason == null ? "" : reason);
        }
        if (ownerChoice == null) {
            return null;
        }
        if (ownerChoice.from != AgentMsg.Role.CONDUCTOR || !goalId.equals(ownerChoice.goalId)
                || !turnId.equals(ownerChoice.turnId)) {
            return refuse(ownerChoice, VERDICT_REFUSED, "the owner's choice goes out through the Conductor");
        }
        return dispatch(ownerChoice, 0, true);
    }

    public DispatchResult ownerOverride(String goalId, String turnId, String reason) {
        return ownerOverride(goalId, turnId, reason, null);
    }

    public synchronized boolean overridden(String goalId, String turnId) {
        return overrides.containsKey(goalId + "/" + turnId);
    }

    private static <V> Map<String, V> bounded() {
        return new LinkedHashMap<String, V>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > MAX_TRACKED;
            }
        };
    }
}
