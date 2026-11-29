package com.vos.session;

import static com.vos.ipc.AgentMsg.Kind.GOAL;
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

public class SessionTeamCrossUidTest {

    private static SessionTeamRuntime newRuntime(List<Map<String, Object>> audit) {
        return new SessionTeamRuntime(audit::add, () -> System.nanoTime() / 1_000_000L, Runnable::run);
    }

    @Test
    public void sendToActuatorDeliversOverWireAndDispatchesVerifiedVetoReplyToConductor() throws Exception {
        List<Map<String, Object>> sessionAudit = new CopyOnWriteArrayList<>();
        List<Map<String, Object>> actuatorAudit = new CopyOnWriteArrayList<>();
        SessionTeamRuntime sessionRt = newRuntime(sessionAudit);
        AgentTeamBus actuatorBus = new AgentTeamBus(actuatorAudit::add);

        List<AgentMsg> conductorGot = new ArrayList<>();
        sessionRt.register(CONDUCTOR, m -> {
            conductorGot.add(m);
            return null;
        });
        actuatorBus.registerRole(OPERATOR, m -> {
            try {
                return new AgentMsg(OPERATOR, CONDUCTOR, m.goalId, m.turnId, RESULT,
                        new JSONObject("{\"veto\":{\"reason\":\"blocked_area\",\"class\":\"ui\",\"actId\":\"a1\"}}"),
                        "role:operator");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        // Connect session -> actuator through the real AgentMsgWire codec
        sessionRt.routeCrossUidTo(msg -> {
            String raw = AgentMsgWire.handleFromSession(msg.toJson(), 10200, actuatorBus, actuatorAudit::add);
            return AgentMsgWire.parseResponse(raw, msg);
        });

        AgentMsg goal = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-1", GOAL,
                new JSONObject("{\"actId\":\"a1\",\"act_class\":\"reversible\"}"), "role:conductor");
        AgentMsgWire.WireResponse resp = sessionRt.sendToActuator(goal);

        assertEquals(AgentTeamBus.Outcome.DELIVERED, resp.outcome());
        assertFalse(resp.refused());
        assertNotNull(resp.reply());
        assertEquals(1, conductorGot.size());
        assertTrue(conductorGot.get(0).isVeto());
        assertTrue("session bus must record the actuator's veto lock", sessionRt.bus().isVetoed("t-1", "a1"));
        assertTrue(sessionAudit.stream()
                .anyMatch(e -> SessionTeamRuntime.VERDICT_OUTBOUND_CROSS_UID.equals(e.get("verdict"))));
    }

    @Test
    public void sendToActuatorRefusesCancelledTurnSpoofAndUnconfiguredTransport() throws Exception {
        List<Map<String, Object>> audit = new CopyOnWriteArrayList<>();
        SessionTeamRuntime rt = newRuntime(audit);
        AtomicInteger sent = new AtomicInteger();

        // Unconfigured transport fails closed
        AgentMsg valid = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-1", GOAL,
                new JSONObject("{\"actId\":\"a1\"}"), "role:conductor");
        AgentMsgWire.WireResponse noTx = rt.sendToActuator(valid);
        assertTrue(noTx.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, noTx.verdict());

        rt.routeCrossUidTo(msg -> {
            sent.incrementAndGet();
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.DELIVERED, "delivered", null, null);
        });

        // Null envelope fails closed and audits
        assertTrue(rt.sendToActuator(null).refused());

        // Spoofed actuator from_role or session target fails closed before crossing Binder
        AgentMsg spoofFrom = new AgentMsg(ANNOUNCER, OPERATOR, "g-1", "t-1", RESULT,
                new JSONObject("{\"ok\":true}"), "role:announcer");
        AgentMsgWire.WireResponse rSpoof = rt.sendToActuator(spoofFrom);
        assertTrue(rSpoof.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, rSpoof.verdict());

        AgentMsg wrongTarget = new AgentMsg(CONDUCTOR, PLANNER, "g-1", "t-1", GOAL,
                new JSONObject("{}"), "role:conductor");
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, rt.sendToActuator(wrongTarget).verdict());

        // Cancelled turn blocks send before crossing Binder
        rt.cancelTurn("t-cancel", "owner_stop");
        AgentMsg late = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-cancel", GOAL,
                new JSONObject("{\"actId\":\"a2\"}"), "role:conductor");
        AgentMsgWire.WireResponse rCancel = rt.sendToActuator(late);
        assertTrue(rCancel.refused());
        assertEquals(AgentTeamBus.VERDICT_TURN_CANCELLED, rCancel.verdict());
        assertEquals(0, sent.get());
    }

    @Test
    public void sendToActuatorRejectsSpoofedReplyAndStripsReplyRefusedByCancelledTurn() throws Exception {
        List<Map<String, Object>> audit = new CopyOnWriteArrayList<>();
        SessionTeamRuntime rt = newRuntime(audit);
        AtomicInteger conductorCalls = new AtomicInteger();
        rt.register(CONDUCTOR, m -> {
            conductorCalls.incrementAndGet();
            return null;
        });

        // Transport returns a spoofed reply claiming from=PLANNER -> must be rejected and never dispatched
        rt.routeCrossUidTo(msg -> {
            try {
                AgentMsg forged = new AgentMsg(PLANNER, CONDUCTOR, msg.goalId, msg.turnId, RESULT,
                        new JSONObject("{\"plan\":[\"hijack\"]}"), "role:planner");
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.DELIVERED, "delivered", null, forged);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        AgentMsg goal1 = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-1", GOAL,
                new JSONObject("{\"actId\":\"a1\"}"), "role:conductor");
        AgentMsgWire.WireResponse r1 = rt.sendToActuator(goal1);
        assertTrue(r1.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, r1.verdict());
        assertNull(r1.reply());
        assertEquals(0, conductorCalls.get());

        // Turn cancelled mid-flight -> reply is refused by local bus and stripped from WireResponse
        rt.routeCrossUidTo(msg -> {
            rt.cancelTurn(msg.turnId, "stop_midflight");
            try {
                AgentMsg lateReply = new AgentMsg(OPERATOR, CONDUCTOR, msg.goalId, msg.turnId, RESULT,
                        new JSONObject("{\"ok\":true}"), "role:operator");
                return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.DELIVERED, "delivered", null, lateReply);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        AgentMsg goal2 = new AgentMsg(CONDUCTOR, OPERATOR, "g-2", "t-mid", GOAL,
                new JSONObject("{\"actId\":\"a2\"}"), "role:conductor");
        AgentMsgWire.WireResponse r2 = rt.sendToActuator(goal2);
        assertTrue("reply refused by local cancelled bus must surface as REFUSED", r2.refused());
        assertEquals(AgentTeamBus.VERDICT_TURN_CANCELLED, r2.verdict());
        assertNull("reply refused by local cancelled bus must be stripped", r2.reply());
        assertEquals(0, conductorCalls.get());
    }
}
