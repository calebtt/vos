package com.vos.actuator;

import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentMsgWire;
import com.vos.ipc.AgentTeamBus;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The actuator UID's half of the agent team (§3.7): the Operator, Duplex, Files and Announcer roles
 * on one {@link AgentTeamBus}, audited to the actuator's own audit. {@link TurnService} calls
 * {@link #cancelTurn} when a voice turn ends or is stopped, so every active actuator role stops at
 * once, on that thread, without waiting on any session role (M1-TEAM-02, #146).
 *
 * <p>The stop comes from the actuator itself (the owner's stop, the turn's cap, a call), so the
 * fan-out goes out from the {@link #STOP_ROLE}; that role is stopped directly, first, since a role
 * does not message itself. With no role registered a cancel only marks the turn, so late envelopes
 * for it are still refused.
 */
public final class ActuatorTeamRuntime {
    /** The roles that run in the actuator's UID. */
    public static final Set<AgentMsg.Role> ROLES = EnumSet.of(AgentMsg.Role.OPERATOR, AgentMsg.Role.DUPLEX,
            AgentMsg.Role.FILES, AgentMsg.Role.ANNOUNCER);
    /** Whose name the actuator's stop fan-out goes out in: the owner-facing actuator role. */
    static final AgentMsg.Role STOP_ROLE = AgentMsg.Role.ANNOUNCER;

    /** Pluggable Binder transport for actuator → session envelopes ({@link SessionAgentLink#sendAgentMsg}). */
    public interface CrossUidTransport {
        AgentMsgWire.WireResponse send(AgentMsg msg);
    }

    public static final String VERDICT_OUTBOUND_CROSS_UID = "outbound_cross_uid";

    private static ActuatorTeamRuntime shared; // guarded by ActuatorTeamRuntime.class

    private final AgentTeamBus bus;
    private final Map<AgentMsg.Role, AgentTeamBus.RoleHandler> local = new ConcurrentHashMap<>();
    private final Consumer<Map<String, Object>> audit;
    private volatile CrossUidTransport crossUidTransport;

    ActuatorTeamRuntime(Consumer<Map<String, Object>> audit, LongSupplier clockMs, Executor sessionExecutor) {
        this.audit = audit;
        this.bus = sessionExecutor == null ? new AgentTeamBus(audit, clockMs)
                : new AgentTeamBus(audit, clockMs, sessionExecutor);
    }

    /** The app's one runtime, audited to its audit file. */
    static synchronized ActuatorTeamRuntime shared(ActuatorApp app) {
        if (shared == null) {
            shared = new ActuatorTeamRuntime(app.audit()::record, () -> System.nanoTime() / 1_000_000L, null);
        }
        return shared;
    }

    public AgentTeamBus bus() {
        return bus;
    }

    /** Registers an actuator role's endpoint; a session role does not run here. */
    public void register(AgentMsg.Role role, AgentTeamBus.RoleHandler handler) {
        if (role == null || !ROLES.contains(role)) {
            throw new IllegalArgumentException("not an actuator role: " + role);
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

    /** Installs (or clears when null) the cross-UID transport to {@code com.vos.session}. */
    public void routeCrossUidTo(CrossUidTransport transport) {
        this.crossUidTransport = transport;
    }

    /** An envelope from the session (across IVosActuator) or between actuator roles. */
    public AgentTeamBus.DispatchResult deliver(AgentMsg msg) {
        return bus.dispatch(msg);
    }

    /**
     * Sends an actuator → session envelope across {@code IVosSession.sendAgentMsg}, enforcing
     * UID direction, zero-egress, envelope invariants, and local turn cancellation before crossing
     * Binder. Any authenticated session reply is re-verified against the originating request and
     * dispatched into the local actuator bus.
     */
    public AgentMsgWire.WireResponse sendToSession(AgentMsg msg) {
        if (msg == null) {
            Map<String, Object> line = new java.util.LinkedHashMap<>();
            line.put("event", "agent.msg");
            line.put("from_role", null);
            line.put("cross_uid", true);
            line.put("verdict", AgentTeamBus.VERDICT_REFUSED);
            line.put("reason", "null envelope");
            audit.accept(line);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentTeamBus.VERDICT_REFUSED, "null envelope", null);
        }
        String bad = msg.check();
        if (bad != null) {
            auditRefusal(msg, AgentTeamBus.VERDICT_REFUSED, bad);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentTeamBus.VERDICT_REFUSED, bad, null);
        }
        if (!msg.from.actuator || msg.to.actuator) {
            String why = "actuator may only send from an actuator role to a session role";
            auditRefusal(msg, AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, why);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, why, null);
        }
        if (AgentTeamBus.attemptsEgress(msg.payload)) {
            String why = "an actuator role never reaches a cloud backend or egress";
            auditRefusal(msg, AgentTeamBus.VERDICT_ACTUATOR_EGRESS, why);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentTeamBus.VERDICT_ACTUATOR_EGRESS, why, null);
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
        audit.accept(msg.auditLine(VERDICT_OUTBOUND_CROSS_UID));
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
                    || reply.from.actuator
                    || reply.to != msg.from
                    || !msg.goalId.equals(reply.goalId)
                    || !msg.turnId.equals(reply.turnId)) {
                String why = "wire reply violates UID boundary or request ids";
                auditReplyRefusal(msg, reply, AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, why);
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                        AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, why, null);
            }
            if (AgentTeamBus.attemptsEgress(reply.payload)) {
                String why = "actuator return path refuses cloud egress payload";
                auditReplyRefusal(msg, reply, AgentTeamBus.VERDICT_ACTUATOR_EGRESS, why);
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                        AgentTeamBus.VERDICT_ACTUATOR_EGRESS, why, null);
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
        audit.accept(line);
    }

    /** Audits a rejected peer reply using only the local request's IDs plus the peer reply's enum roles. */
    private void auditReplyRefusal(AgentMsg request, AgentMsg reply, String verdict, String reason) {
        Map<String, Object> line = request.auditLine(verdict);
        line.put("reply_from_role", reply.from == null ? null : reply.from.wire());
        line.put("reply_to_role", reply.to == null ? null : reply.to.wire());
        line.put("reason", reason);
        audit.accept(line);
    }

    /**
     * The voice turn ended or was stopped: every registered actuator role stops now. The turn is
     * the goal scope here ({@code goalId = turnId}): the actuator knows turns, not the Conductor's
     * goals. Never throws (it runs inside TurnService's finish); null when there is no turn.
     */
    public AgentTeamBus.CancelReport cancelTurn(String turnId, String reason) {
        if (turnId == null || turnId.isEmpty()) {
            return null;
        }
        String why = reason == null ? "cancel" : reason;
        try {
            AgentTeamBus.CancelReport rep = bus.cancelTurn(STOP_ROLE, turnId, turnId, why);
            AgentTeamBus.RoleHandler self = local.get(STOP_ROLE);
            if (self != null && !rep.refused && !rep.alreadyCancelled) {
                try {
                    self.onCancel(turnId, turnId, why);
                } catch (RuntimeException e) {
                    auditSelfStopFailure(turnId, e);
                }
            }
            return rep;
        } catch (RuntimeException e) { // the turn still has to close
            auditSelfStopFailure(turnId, e);
            return null;
        }
    }

    private void auditSelfStopFailure(String turnId, RuntimeException e) {
        Map<String, Object> line = new java.util.LinkedHashMap<>();
        line.put("event", "agent.cancel_turn");
        line.put("from_role", STOP_ROLE.wire());
        line.put("turnId", turnId);
        line.put("verdict", AgentTeamBus.VERDICT_CANCEL_FAILED);
        line.put("error", e.getClass().getSimpleName());
        try {
            audit.accept(line);
        } catch (RuntimeException ignored) {
            // the audit's own failures are its to report
        }
    }
}
