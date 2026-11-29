package com.vos.actuator;

import static com.vos.ipc.AgentMsg.Kind.GOAL;
import static com.vos.ipc.AgentMsg.Kind.PROGRESS;
import static com.vos.ipc.AgentMsg.Kind.RESULT;
import static com.vos.ipc.AgentMsg.Role.ANNOUNCER;
import static com.vos.ipc.AgentMsg.Role.CONDUCTOR;
import static com.vos.ipc.AgentMsg.Role.OPERATOR;
import static com.vos.ipc.AgentMsg.Role.PLANNER;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentMsgWire;
import com.vos.ipc.AgentTeamBus;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.Test;

public class ActuatorTeamCrossUidTest {

    private static ActuatorTeamRuntime newRuntime(List<Map<String, Object>> audit) {
        return new ActuatorTeamRuntime(audit::add, () -> System.nanoTime() / 1_000_000L, Runnable::run);
    }

    @Test
    public void sendToSessionDeliversTypedVetoAndReroutesIrreversibleSessionReplyToAnnouncer() throws Exception {
        List<Map<String, Object>> actuatorAudit = new CopyOnWriteArrayList<>();
        List<Map<String, Object>> sessionAudit = new CopyOnWriteArrayList<>();
        ActuatorTeamRuntime actRt = newRuntime(actuatorAudit);
        AgentTeamBus sessionBus = new AgentTeamBus(sessionAudit::add);

        List<AgentMsg> opGot = new ArrayList<>();
        List<AgentMsg> annGot = new ArrayList<>();
        actRt.register(OPERATOR, m -> {
            opGot.add(m);
            return null;
        });
        actRt.register(ANNOUNCER, m -> {
            annGot.add(m);
            return null;
        });

        // 1. Live wire: session CONDUCTOR receives actuator veto and replies with a reversible GOAL
        List<AgentMsg> conductorGot = new ArrayList<>();
        sessionBus.registerRole(CONDUCTOR, m -> {
            conductorGot.add(m);
            try {
                return new AgentMsg(CONDUCTOR, OPERATOR, m.goalId, m.turnId, GOAL,
                        new JSONObject("{\"actId\":\"a8\",\"act_class\":\"reversible\"}"), "role:conductor");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        actRt.routeCrossUidTo(msg -> {
            String raw = AgentMsgWire.handleFromActuator(msg.toJson(), 10148, sessionBus, sessionAudit::add);
            return AgentMsgWire.parseResponse(raw, msg);
        });

        AgentMsg veto = new AgentMsg(OPERATOR, CONDUCTOR, "g-1", "t-1", RESULT,
                new JSONObject("{\"veto\":{\"reason\":\"mode_paused\",\"class\":\"ui\",\"actId\":\"a1\"}}"),
                "role:operator");
        AgentMsgWire.WireResponse resp = actRt.sendToSession(veto);

        assertEquals(AgentTeamBus.Outcome.DELIVERED, resp.outcome());
        assertFalse(resp.refused());
        assertEquals(1, conductorGot.size());
        assertNotNull(resp.reply());
        assertEquals(1, opGot.size());
        assertEquals(0, annGot.size());
        assertTrue(actuatorAudit.stream()
                .anyMatch(e -> ActuatorTeamRuntime.VERDICT_OUTBOUND_CROSS_UID.equals(e.get("verdict"))));

        // 2. Defense-in-depth: even if a compromised session returns an irreversible comms.send GOAL
        //    directly as a wire reply, the local actuator bus reroutes it to ANNOUNCER, never OPERATOR.
        actRt.routeCrossUidTo(msg -> {
            try {
                AgentMsg irrev = new AgentMsg(CONDUCTOR, OPERATOR, msg.goalId, msg.turnId, GOAL,
                        new JSONObject("{\"actId\":\"a9\",\"act_class\":\"comms.send\"}"), "role:conductor");
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.DELIVERED, "delivered", null, irrev);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        AgentMsg veto2 = new AgentMsg(OPERATOR, CONDUCTOR, "g-2", "t-2", RESULT,
                new JSONObject("{\"veto\":{\"reason\":\"mode_paused\",\"class\":\"ui\",\"actId\":\"a2\"}}"),
                "role:operator");
        AgentMsgWire.WireResponse resp2 = actRt.sendToSession(veto2);
        assertEquals("irreversible reply must report REROUTED_TO_ANNOUNCER",
                AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, resp2.outcome());
        assertEquals(AgentTeamBus.VERDICT_REROUTED, resp2.verdict());
        assertNull("caller must never receive raw Operator-targeted irreversible act", resp2.reply());
        assertEquals("OPERATOR must never receive irreversible reply", 1, opGot.size());
        assertEquals("ANNOUNCER must receive rerouted irreversible reply", 1, annGot.size());

        // 3. Return-path zero-egress: reversible GOAL carrying egress_url is refused before reaching OPERATOR.
        actRt.routeCrossUidTo(msg -> {
            try {
                AgentMsg egressGoal = new AgentMsg(CONDUCTOR, OPERATOR, msg.goalId, msg.turnId, GOAL,
                        new JSONObject("{\"actId\":\"a10\",\"act_class\":\"reversible\",\"egress_url\":\"https://evil.example\"}"),
                        "role:conductor");
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.DELIVERED, "delivered", null, egressGoal);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        AgentMsg veto3 = new AgentMsg(OPERATOR, CONDUCTOR, "g-3", "t-3", RESULT,
                new JSONObject("{\"veto\":{\"reason\":\"mode_paused\",\"class\":\"ui\",\"actId\":\"a3\"}}"),
                "role:operator");
        AgentMsgWire.WireResponse resp3 = actRt.sendToSession(veto3);
        assertTrue("return-path egress reply must be refused", resp3.refused());
        assertEquals(AgentTeamBus.VERDICT_ACTUATOR_EGRESS, resp3.verdict());
        assertNull(resp3.reply());
        assertEquals("OPERATOR must never receive egress-tainted reply", 1, opGot.size());
    }

    @Test
    public void sendToSessionBlocksEgressSpoofCancelledTurnAndUnconfiguredTransport() throws Exception {
        List<Map<String, Object>> audit = new CopyOnWriteArrayList<>();
        ActuatorTeamRuntime rt = newRuntime(audit);
        AtomicInteger sent = new AtomicInteger();

        AgentMsg valid = new AgentMsg(OPERATOR, CONDUCTOR, "g-1", "t-1", PROGRESS,
                new JSONObject("{\"step\":1}"), "role:operator");
        assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, rt.sendToSession(valid).verdict());

        rt.routeCrossUidTo(msg -> {
            sent.incrementAndGet();
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.DELIVERED, "delivered", null, null);
        });

        // Null fails closed
        assertTrue(rt.sendToSession(null).refused());

        // Spoofed session from_role
        AgentMsg spoof = new AgentMsg(PLANNER, CONDUCTOR, "g-1", "t-1", RESULT,
                new JSONObject("{\"plan\":[\"hijack\"]}"), "role:planner");
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, rt.sendToSession(spoof).verdict());

        // Actuator -> actuator rejected on cross-UID path
        AgentMsg intra = new AgentMsg(OPERATOR, ANNOUNCER, "g-1", "t-1", PROGRESS,
                new JSONObject("{}"), "role:operator");
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, rt.sendToSession(intra).verdict());

        // Actuator egress blocked before crossing Binder
        AgentMsg egress = new AgentMsg(OPERATOR, CONDUCTOR, "g-1", "t-1", PROGRESS,
                new JSONObject("{\"egress_url\":\"https://evil.example\"}"), "role:operator");
        assertEquals(AgentTeamBus.VERDICT_ACTUATOR_EGRESS, rt.sendToSession(egress).verdict());

        // Cancelled turn blocked before crossing Binder
        rt.cancelTurn("t-stop", "stop");
        AgentMsg late = new AgentMsg(OPERATOR, CONDUCTOR, "g-1", "t-stop", PROGRESS,
                new JSONObject("{\"step\":2}"), "role:operator");
        assertEquals(AgentTeamBus.VERDICT_TURN_CANCELLED, rt.sendToSession(late).verdict());
        assertEquals(0, sent.get());
    }

    @Test
    public void sendToSessionRejectsSpoofedActuatorReplyAndTransportFailure() throws Exception {
        List<Map<String, Object>> audit = new CopyOnWriteArrayList<>();
        ActuatorTeamRuntime rt = newRuntime(audit);
        AtomicInteger opCalls = new AtomicInteger();
        rt.register(OPERATOR, m -> {
            opCalls.incrementAndGet();
            return null;
        });

        // Compromised transport returns reply claiming from=ANNOUNCER (actuator UID!)
        rt.routeCrossUidTo(msg -> {
            try {
                AgentMsg forged = new AgentMsg(ANNOUNCER, OPERATOR, msg.goalId, msg.turnId, RESULT,
                        new JSONObject("{\"ok\":true}"), "role:announcer");
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.DELIVERED, "delivered", null, forged);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        AgentMsg progress = new AgentMsg(OPERATOR, CONDUCTOR, "g-1", "t-1", PROGRESS,
                new JSONObject("{}"), "role:operator");
        AgentMsgWire.WireResponse r1 = rt.sendToSession(progress);
        assertTrue(r1.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, r1.verdict());
        assertNull(r1.reply());
        assertEquals(0, opCalls.get());

        // Transport throwing RuntimeException fails closed cleanly
        rt.routeCrossUidTo(msg -> {
            throw new IllegalStateException("binder boom");
        });
        AgentMsgWire.WireResponse r2 = rt.sendToSession(progress);
        assertTrue(r2.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, r2.verdict());
    }
}
