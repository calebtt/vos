package com.vos.ipc;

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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.Test;

public class AgentMsgWireTest {

    @Test
    public void sessionToActuatorDeliversValidGoalAndReturnsTypedVetoReply() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        AgentTeamBus bus = new AgentTeamBus(audit::add);
        bus.registerRole(OPERATOR, msg -> {
            try {
                return new AgentMsg(OPERATOR, CONDUCTOR, msg.goalId, msg.turnId, RESULT,
                        new JSONObject("{\"veto\":{\"reason\":\"blocked_area\",\"class\":\"ui\",\"actId\":\"a1\"}}"),
                        "role:operator");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        AgentMsg goal = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-1", GOAL,
                new JSONObject("{\"actId\":\"a1\",\"act_class\":\"reversible\"}"), "role:conductor");
        String raw = AgentMsgWire.handleFromSession(goal.toJson(), bus, audit::add);
        AgentMsgWire.WireResponse resp = AgentMsgWire.parseResponse(raw);

        assertEquals(AgentTeamBus.Outcome.DELIVERED, resp.outcome());
        assertFalse(resp.refused());
        assertNotNull(resp.reply());
        assertTrue(resp.reply().isVeto());
        assertEquals(OPERATOR, resp.reply().from);
        assertEquals(CONDUCTOR, resp.reply().to);
        assertEquals("blocked_area", resp.reply().payload.getJSONObject("veto").getString("reason"));
    }

    @Test
    public void sessionToActuatorReroutesIrreversibleActToAnnouncer() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        AgentTeamBus bus = new AgentTeamBus(audit::add);
        AtomicInteger opCalls = new AtomicInteger();
        AtomicInteger annCalls = new AtomicInteger();
        bus.registerRole(OPERATOR, m -> {
            opCalls.incrementAndGet();
            return null;
        });
        bus.registerRole(ANNOUNCER, m -> {
            annCalls.incrementAndGet();
            return null;
        });

        AgentMsg send = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-1", GOAL,
                new JSONObject("{\"actId\":\"a2\",\"act_class\":\"comms.send\"}"), "role:conductor");
        AgentMsgWire.WireResponse resp = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(send.toJson(), bus, audit::add));

        assertEquals(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, resp.outcome());
        assertEquals(AgentTeamBus.VERDICT_REROUTED, resp.verdict());
        assertEquals(0, opCalls.get());
        assertEquals(1, annCalls.get());
    }

    @Test
    public void compromisedSessionCannotSpoofActuatorFromRoleOrTargetSessionRole() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        AgentTeamBus bus = new AgentTeamBus(audit::add);
        AtomicInteger calls = new AtomicInteger();
        bus.registerRole(OPERATOR, m -> {
            calls.incrementAndGet();
            return null;
        });
        bus.registerRole(PLANNER, m -> {
            calls.incrementAndGet();
            return null;
        });

        // Session pretending to be ANNOUNCER -> OPERATOR
        AgentMsg spoofFrom = new AgentMsg(ANNOUNCER, OPERATOR, "g-1", "t-1", RESULT,
                new JSONObject("{\"status\":\"ok\"}"), "role:announcer");
        AgentMsgWire.WireResponse r1 = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(spoofFrom.toJson(), bus, audit::add));
        assertTrue(r1.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, r1.verdict());

        // Session trying to bounce CONDUCTOR -> PLANNER through ActuatorService
        AgentMsg wrongTarget = new AgentMsg(CONDUCTOR, PLANNER, "g-1", "t-1", GOAL,
                new JSONObject("{}"), "role:conductor");
        AgentMsgWire.WireResponse r2 = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(wrongTarget.toJson(), bus, audit::add));
        assertTrue(r2.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, r2.verdict());
        assertEquals(0, calls.get());
        assertEquals(2, audit.stream()
                .filter(e -> AgentMsgWire.VERDICT_REFUSED_UID_SPOOF.equals(e.get("verdict"))).count());
    }

    @Test
    public void actuatorToSessionDeliversVetoAndRejectsSpoofedSessionFromRole() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        AgentTeamBus bus = new AgentTeamBus(audit::add);
        List<AgentMsg> received = new ArrayList<>();
        bus.registerRole(CONDUCTOR, m -> {
            received.add(m);
            return null;
        });

        AgentMsg veto = new AgentMsg(OPERATOR, CONDUCTOR, "g-1", "t-1", RESULT,
                new JSONObject("{\"veto\":{\"reason\":\"mode_paused\",\"class\":\"ui\",\"actId\":\"a9\"}}"),
                "role:operator");
        AgentMsgWire.WireResponse ok = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromActuator(veto.toJson(), bus, audit::add));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, ok.outcome());
        assertEquals(1, received.size());

        // Actuator pretending to be PLANNER -> CONDUCTOR
        AgentMsg spoof = new AgentMsg(PLANNER, CONDUCTOR, "g-1", "t-1", RESULT,
                new JSONObject("{\"plan\":[\"hijack\"]}"), "role:planner");
        AgentMsgWire.WireResponse bad = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromActuator(spoof.toJson(), bus, audit::add));
        assertTrue(bad.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, bad.verdict());
        assertEquals(1, received.size());
    }

    @Test
    public void malformedEmptyAndOversizedWirePayloadsFailClosed() {
        List<Map<String, Object>> audit = new ArrayList<>();
        AgentTeamBus bus = new AgentTeamBus(audit::add);

        for (String bad : new String[] {null, "", "   ", "{not json", "x".repeat(AgentMsgWire.MAX_WIRE_CHARS + 1)}) {
            AgentMsgWire.WireResponse r = AgentMsgWire.parseResponse(
                    AgentMsgWire.handleFromSession(bad, bus, audit::add));
            assertTrue(r.refused());
            assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, r.verdict());
            assertNull(r.reply());
        }
        assertEquals(5, audit.size());
        assertTrue(AgentMsgWire.parseResponse("{bad").refused());
        assertTrue(AgentMsgWire.parseResponse("{\"outcome\":\"NO_SUCH_OUTCOME\"}").refused());
    }
}
