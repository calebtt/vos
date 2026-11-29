package com.vos.session;

import android.util.Log;
import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentMsgWire;
import com.vos.ipc.AgentTeamBus;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The session UID's half of the agent team (§3.7): the Conductor, Planner, Vision and Router roles
 * on one {@link AgentTeamBus}. {@link SessionService#onTurnClosed} calls {@link #cancelTurn} when
 * the actuator closes a turn, so every session role drops the turn and nothing late for it is
 * delivered (M1-TEAM-02, #146). Session roles are cancelled on the bus's executor, never on the
 * Binder thread.
 *
 * <p>The fan-out goes out from the Conductor; the Conductor's own endpoint, which a role does not
 * message, is stopped directly on the same executor.
 *
 * <p>Audit: lines go to the sink installed with {@link #auditTo} (the app's audit). Until one is
 * installed, a debug build mirrors them to logcat and a release build drops them; the lines carry
 * ids and verdicts only, never payload text.
 */
public final class SessionTeamRuntime {
    public static final Set<AgentMsg.Role> ROLES = EnumSet.of(AgentMsg.Role.CONDUCTOR, AgentMsg.Role.PLANNER,
            AgentMsg.Role.VISION, AgentMsg.Role.ROUTER);
    static final String TAG = "VOS_TEAM";

    /** Pluggable Binder transport for session → actuator envelopes ({@link ActuatorLink#sendAgentMsg}). */
    public interface CrossUidTransport {
        AgentMsgWire.WireResponse send(AgentMsg msg);
    }

    public static final String VERDICT_OUTBOUND_CROSS_UID = "outbound_cross_uid";

    private static SessionTeamRuntime shared; // guarded by SessionTeamRuntime.class

    private final AgentTeamBus bus;
    private final Executor executor;
    private final Map<AgentMsg.Role, AgentTeamBus.RoleHandler> local = new ConcurrentHashMap<>();
    private volatile Consumer<Map<String, Object>> sink;
    private volatile CrossUidTransport crossUidTransport;

    SessionTeamRuntime(Consumer<Map<String, Object>> audit, LongSupplier clockMs, Executor executor) {
        this.sink = audit;
        this.executor = executor;
        this.bus = new AgentTeamBus(this::audit, clockMs, executor);
    }

    /** The app's one runtime. */
    static synchronized SessionTeamRuntime shared(SessionApp app) {
        if (shared == null) {
            shared = new SessionTeamRuntime(null, () -> System.nanoTime() / 1_000_000L,
                    java.util.concurrent.Executors.newCachedThreadPool(r -> {
                        Thread t = new Thread(r, "vos-session-team");
                        t.setDaemon(true);
                        return t;
                    }));
        }
        return shared;
    }

    /** Where the team's audit lines go from now on (the app's audit). */
    public void auditTo(Consumer<Map<String, Object>> audit) {
        this.sink = audit;
    }

    private void audit(Map<String, Object> line) {
        Consumer<Map<String, Object>> s = sink;
        if (s != null) {
            s.accept(line);
        } else if (BuildConfig.DEBUG) {
            Log.i(TAG, line.toString());
        }
    }

    public AgentTeamBus bus() {
        return bus;
    }

    /** Registers a session role's endpoint; an actuator role does not run here. */
    public void register(AgentMsg.Role role, AgentTeamBus.RoleHandler handler) {
        if (role == null || !ROLES.contains(role)) {
            throw new IllegalArgumentException("not a session role: " + role);
        }
        if (handler == null) {
            throw new IllegalArgumentException("handler is required");
        }
        local.put(role, handler);
        bus.registerRole(role, handler);
    }

    public void unregister(AgentMsg.Role role) {
        if (role != null) {
            local.remove(role);
            bus.unregisterRole(role);
        }
    }

    /** Installs (or clears when null) the cross-UID transport to {@code com.vos.actuator}. */
    public void routeCrossUidTo(CrossUidTransport transport) {
        this.crossUidTransport = transport;
    }

    public AgentTeamBus.DispatchResult dispatch(AgentMsg msg) {
        return bus.dispatch(msg);
    }

    /**
     * Sends a session → actuator envelope across {@code IVosActuator.sendAgentMsg}, enforcing
     * UID direction, envelope invariants, and local turn cancellation before crossing Binder.
     * Any authenticated actuator reply is re-verified against the originating request and
     * dispatched into the local session bus (so the Conductor receives typed vetoes/results).
     */
    public AgentMsgWire.WireResponse sendToActuator(AgentMsg msg) {
        if (msg == null) {
            Map<String, Object> line = new java.util.LinkedHashMap<>();
            line.put("event", "agent.msg");
            line.put("from_role", null);
            line.put("cross_uid", true);
            line.put("verdict", AgentTeamBus.VERDICT_REFUSED);
            line.put("reason", "null envelope");
            audit(line);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentTeamBus.VERDICT_REFUSED, "null envelope", null);
        }
        String bad = msg.check();
        if (bad != null) {
            auditRefusal(msg, AgentTeamBus.VERDICT_REFUSED, bad);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentTeamBus.VERDICT_REFUSED, bad, null);
        }
        if (msg.from.actuator || !msg.to.actuator) {
            String why = "session may only send from a session role to an actuator role";
            auditRefusal(msg, AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, why);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, why, null);
        }
        if (msg.kind != AgentMsg.Kind.CANCEL && bus.isCancelled(msg.turnId)) {
            String why = "the turn was cancelled";
            auditRefusal(msg, AgentTeamBus.VERDICT_TURN_CANCELLED, why);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentTeamBus.VERDICT_TURN_CANCELLED, why, null);
        }
        CrossUidTransport tx = crossUidTransport;
        if (tx == null) {
            String why = "cross-UID transport not configured";
            auditRefusal(msg, AgentMsgWire.VERDICT_REFUSED_WIRE, why);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_WIRE, why, null);
        }
        audit(msg.auditLine(VERDICT_OUTBOUND_CROSS_UID));
        AgentMsgWire.WireResponse resp;
        try {
            resp = tx.send(msg);
        } catch (RuntimeException e) {
            String why = "cross-UID transport failed: " + e.getClass().getSimpleName();
            auditRefusal(msg, AgentMsgWire.VERDICT_REFUSED_WIRE, why);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_WIRE, why, null);
        }
        if (resp == null) {
            String why = "null wire response";
            auditRefusal(msg, AgentMsgWire.VERDICT_REFUSED_WIRE, why);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_WIRE, why, null);
        }
        AgentMsg reply = resp.reply();
        if (reply != null) {
            if (resp.refused()) {
                String why = "refused response must not carry reply";
                auditRefusal(msg, AgentMsgWire.VERDICT_REFUSED_WIRE, why);
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                        AgentMsgWire.VERDICT_REFUSED_WIRE, why, null);
            }
            if (reply.check() != null
                    || !reply.from.actuator
                    || reply.to != msg.from
                    || !msg.goalId.equals(reply.goalId)
                    || !msg.turnId.equals(reply.turnId)) {
                String why = "wire reply violates UID boundary or request ids";
                auditReplyRefusal(msg, reply, AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, why);
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                        AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, why, null);
            }
            AgentTeamBus.DispatchResult replyRes = bus.dispatch(reply);
            if (replyRes.refused()) {
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                        replyRes.verdict, replyRes.reason, null);
            }
            if (replyRes.outcome == AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER) {
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER,
                        AgentTeamBus.VERDICT_REROUTED,
                        "reply rerouted to announcer for trusted confirmation", null);
            }
            if (replyRes.outcome == AgentTeamBus.Outcome.HANDLER_FAILED) {
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.HANDLER_FAILED,
                        replyRes.verdict, replyRes.reason, null);
            }
        }
        return resp;
    }

    private void auditRefusal(AgentMsg msg, String verdict, String reason) {
        Map<String, Object> line = msg.auditLine(verdict);
        line.put("reason", reason);
        audit(line);
    }

    /** Audits a rejected peer reply using only the local request's IDs plus the peer reply's enum roles. */
    private void auditReplyRefusal(AgentMsg request, AgentMsg reply, String verdict, String reason) {
        Map<String, Object> line = request.auditLine(verdict);
        line.put("reply_from_role", reply.from == null ? null : reply.from.wire());
        line.put("reply_to_role", reply.to == null ? null : reply.to.wire());
        line.put("reason", reason);
        audit(line);
    }

    /** The Conductor settles its roles' proposals (M1-TEAM-03, #72). */
    public AgentTeamBus.SettleResult settle(String goalId, String turnId, List<AgentMsg> proposals,
            AgentMsg conductorChoice) {
        return bus.settleProposals(goalId, turnId, proposals, conductorChoice);
    }

    /**
     * The actuator closed the turn (or the owner stopped it): every session role drops it. Returns
     * without waiting on any role. Never throws (it runs on a Binder thread); null when there is no
     * turn.
     */
    public AgentTeamBus.CancelReport cancelTurn(String turnId, String reason) {
        if (turnId == null || turnId.isEmpty()) {
            return null;
        }
        String why = reason == null ? "turn closed" : reason;
        try {
            AgentTeamBus.RoleHandler conductor = local.get(AgentMsg.Role.CONDUCTOR);
            boolean fresh = !bus.isCancelled(turnId);
            AgentTeamBus.CancelReport rep = bus.cancelTurn(AgentMsg.Role.CONDUCTOR, turnId, turnId, why);
            if (conductor != null && fresh && !rep.refused && !rep.alreadyCancelled) {
                executor.execute(() -> {
                    try {
                        conductor.onCancel(turnId, turnId, why);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "conductor cancel failed: " + e.getClass().getSimpleName());
                    }
                });
            }
            return rep;
        } catch (RuntimeException e) {
            Log.w(TAG, "team cancel failed: " + e.getClass().getSimpleName());
            return null;
        }
    }
}
