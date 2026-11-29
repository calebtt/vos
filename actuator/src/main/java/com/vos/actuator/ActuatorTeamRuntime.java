package com.vos.actuator;

import com.vos.ipc.AgentMsg;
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

    private static ActuatorTeamRuntime shared; // guarded by ActuatorTeamRuntime.class

    private final AgentTeamBus bus;
    private final Map<AgentMsg.Role, AgentTeamBus.RoleHandler> local = new ConcurrentHashMap<>();
    private final Consumer<Map<String, Object>> audit;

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

    /** An envelope from the session (across IVosActuator) or between actuator roles. */
    public AgentTeamBus.DispatchResult deliver(AgentMsg msg) {
        return bus.dispatch(msg);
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
