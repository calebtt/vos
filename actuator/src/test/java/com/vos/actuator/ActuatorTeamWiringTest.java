package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentTeamBus;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

/** Live Operator / Announcer wiring on {@link ActuatorTeamRuntime} (Wave 9A, M1-TEAM-01/02/03). */
public class ActuatorTeamWiringTest {
    private static final String TURN = "t-9a";
    private static final String GOAL = "g-9a";
    private static final String SCREEN_SECRET = "Hidden balance 9,412";

    /** A scripted {@code UiAgentBridge.execute}: records calls and returns the next canned result. */
    private static final class FakeBridge implements ActuatorTeamWiring.UiExecutor {
        final List<String[]> calls = Collections.synchronizedList(new ArrayList<>());
        volatile String next = "{\"status\":\"VERIFIED\",\"actId\":\"TAP:e1\",\"detail\":\"tapped\"}";
        volatile Runnable during;

        @Override
        public String execute(String turnId, String actionJson, String scopeJson) {
            calls.add(new String[] {turnId, actionJson, scopeJson});
            Runnable r = during;
            if (r != null) {
                r.run();
            }
            return next;
        }
    }

    private final List<Map<String, Object>> audit = Collections.synchronizedList(new ArrayList<>());
    private final List<AgentMsg> conductorInbox = Collections.synchronizedList(new ArrayList<>());
    private ActuatorTeamRuntime rt;
    private FakeBridge bridge;
    private ActuatorTeamWiring wiring;

    @Before
    public void setUp() {
        rt = new ActuatorTeamRuntime(audit::add, () -> 0L, Runnable::run);
        bridge = new FakeBridge();
        wiring = ActuatorTeamWiring.install(rt, bridge, audit::add);
        rt.bus().registerRole(AgentMsg.Role.CONDUCTOR, msg -> {
            conductorInbox.add(msg);
            return null;
        });
    }

    private static AgentMsg uiGoal(String actId, String actClass, boolean selfConfirmed) throws Exception {
        JSONObject p = new JSONObject()
                .put("actId", actId)
                .put("ui_action", new JSONObject().put("action", "tap").put("id", "e1"))
                .put("scope", new JSONObject().put("apps", new org.json.JSONArray().put("com.example.app")));
        if (actClass != null) {
            p.put("act_class", actClass);
        }
        if (selfConfirmed) {
            p.put("confirmed_by_trusted_path", true);
        }
        return new AgentMsg(AgentMsg.Role.CONDUCTOR, AgentMsg.Role.OPERATOR, GOAL, TURN, AgentMsg.Kind.GOAL, p,
                "role:conductor");
    }

    private long verdicts(String verdict) {
        synchronized (audit) {
            return audit.stream().filter(l -> "agent.msg".equals(l.get("event")) && verdict.equals(l.get("verdict")))
                    .count();
        }
    }

    // ---------------------------------------------------------------- live execution

    @Test
    public void conductorGoalRunsOnOperatorAndVerifiedResultReturnsToConductor() throws Exception {
        bridge.next = "{\"status\":\"VERIFIED\",\"actId\":\"TAP:e1\",\"detail\":\"" + SCREEN_SECRET + "\"}";

        AgentTeamBus.DispatchResult d = rt.deliver(uiGoal("act-1", null, false));

        assertEquals(AgentTeamBus.Outcome.DELIVERED, d.outcome);
        assertEquals(1, bridge.calls.size());
        assertEquals(TURN, bridge.calls.get(0)[0]);
        assertEquals("tap", new JSONObject(bridge.calls.get(0)[1]).getString("action"));
        assertTrue(bridge.calls.get(0)[2].contains("com.example.app"));

        assertNotNull(d.reply);
        assertEquals(AgentMsg.Kind.RESULT, d.reply.kind);
        assertEquals(AgentMsg.Role.CONDUCTOR, d.reply.to);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, d.replyResult.outcome);
        assertEquals(1, conductorInbox.size());
        JSONObject p = conductorInbox.get(0).payload;
        assertEquals("VERIFIED", p.getString("status"));
        assertEquals("act-1", p.getString("actId"));
        assertEquals(2, p.length());
        assertFalse(p.has("plan"));
        assertFalse("screen text leaked into the result", p.toString().contains(SCREEN_SECRET));
        assertFalse("screen text leaked into the audit", audit.toString().contains(SCREEN_SECRET));
    }

    @Test
    public void goalWithoutUiActionIsIgnored() throws Exception {
        AgentMsg m = new AgentMsg(AgentMsg.Role.CONDUCTOR, AgentMsg.Role.OPERATOR, GOAL, TURN, AgentMsg.Kind.GOAL,
                new JSONObject().put("actId", "x"), "role:conductor");
        AgentTeamBus.DispatchResult d = rt.deliver(m);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, d.outcome);
        assertNull(d.reply);
        assertEquals(0, bridge.calls.size());
    }

    // ---------------------------------------------------------------- typed veto + retry lock

    @Test
    public void everyQ23BridgeVetoReachesConductorTypedAndBlocksRetry() throws Exception {
        String[][] cases = {
            {"blocked_area", "security"},
            {"mode_paused", "mode"},
            {"needs_confirmation", "ui.commit"},
            {"scope_violation", "app"},
        };
        for (String[] c : cases) {
            String actId = "act-" + c[0];
            bridge.next = "{\"status\":\"VETOED\",\"actId\":\"OPEN_APP:x\",\"reason\":\"" + c[0]
                    + "\",\"detail\":\"" + SCREEN_SECRET + "\",\"veto\":{\"reason\":\"" + c[0]
                    + "\",\"class\":\"" + c[1] + "\",\"actId\":\"OPEN_APP:x\"}}";
            int before = bridge.calls.size();
            conductorInbox.clear();

            AgentTeamBus.DispatchResult d = rt.deliver(uiGoal(actId, null, false));

            assertEquals(before + 1, bridge.calls.size());
            assertNotNull(d.reply);
            assertTrue(d.reply.isVeto());
            assertNull(d.reply.check());
            assertEquals(AgentTeamBus.VERDICT_VETO, d.replyResult.verdict);
            assertEquals(1, conductorInbox.size());
            JSONObject v = conductorInbox.get(0).payload.getJSONObject("veto");
            assertEquals(c[0], v.getString("reason"));
            assertEquals(c[1], v.getString("class"));
            assertEquals(actId, v.getString("actId"));
            assertFalse(conductorInbox.get(0).payload.toString().contains(SCREEN_SECRET));
            assertTrue(rt.bus().isVetoed(TURN, actId));

            AgentTeamBus.DispatchResult retry = rt.deliver(uiGoal(actId, null, false));
            assertTrue(retry.refused());
            assertEquals(AgentTeamBus.VERDICT_VETO_RETRY, retry.verdict);
            assertEquals("a retried veto never reaches the bridge", before + 1, bridge.calls.size());
        }
        assertEquals(4, verdicts(AgentTeamBus.VERDICT_VETO_RETRY));
        assertFalse(audit.toString().contains(SCREEN_SECRET));
    }

    @Test
    public void bridgeReasonOutsideQ23MapsToPermissionDenied() throws Exception {
        bridge.next = "{\"status\":\"VETOED\",\"actId\":\"TAP:e1\",\"reason\":\"thermal_throttled\","
                + "\"detail\":\"hot\"}";
        AgentTeamBus.DispatchResult d = rt.deliver(uiGoal("act-hot", null, false));
        JSONObject v = d.reply.payload.getJSONObject("veto");
        assertEquals("permission_denied", v.getString("reason"));
        assertEquals("ui", v.getString("class"));
        assertEquals(AgentTeamBus.VERDICT_VETO, d.replyResult.verdict);
        assertEquals(1, conductorInbox.size());
        assertEquals("permission_denied", ActuatorTeamWiring.vetoReason(null));
        assertEquals("taint_flow", ActuatorTeamWiring.vetoReason("taint_flow"));
    }

    @Test
    public void malformedBridgeResultIsFailedResultNotACrash() throws Exception {
        bridge.next = "not json";
        AgentTeamBus.DispatchResult d = rt.deliver(uiGoal("act-bad", null, false));
        assertEquals("FAILED", d.reply.payload.getString("status"));
        assertFalse(d.reply.isVeto());
    }

    // ---------------------------------------------------------------- irreversible -> Announcer

    @Test
    public void irreversibleCommsSendWaitsForOwnersTrustedConfirmation() throws Exception {
        AgentTeamBus.DispatchResult first = rt.deliver(uiGoal("send-1", "comms.send", false));

        assertEquals(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, first.outcome);
        assertEquals(0, bridge.calls.size());
        ActuatorTeamWiring.PendingConfirmation p = wiring.pending(TURN, "send-1");
        assertNotNull(p);
        assertEquals("comms.send", p.actClass);
        assertEquals("operator", p.reroutedFrom);
        assertEquals(GOAL, p.goalId);
        assertEquals(1, wiring.pendingForTurn(TURN).size());

        // A session-authored flag is not a confirmation.
        AgentTeamBus.DispatchResult selfAsserted = rt.deliver(uiGoal("send-1", "comms.send", true));
        assertEquals(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, selfAsserted.outcome);
        assertEquals(0, bridge.calls.size());
        assertFalse(rt.bus().isTrustedConfirmed(TURN, "send-1"));
        // Nor is any other role's grant.
        assertFalse(rt.bus().confirmTrustedAct(AgentMsg.Role.CONDUCTOR, TURN, "send-1"));
        assertFalse(rt.bus().isTrustedConfirmed(TURN, "send-1"));

        assertTrue(wiring.confirmByOwner(TURN, "send-1"));
        assertTrue(rt.bus().isTrustedConfirmed(TURN, "send-1"));
        assertNull(wiring.pending(TURN, "send-1"));
        assertFalse("a confirmation is used once", wiring.confirmByOwner(TURN, "send-1"));

        bridge.next = "{\"status\":\"VERIFIED\",\"actId\":\"TAP:e1\",\"detail\":\"sent\"}";
        AgentTeamBus.DispatchResult go = rt.deliver(uiGoal("send-1", "comms.send", false));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, go.outcome);
        assertEquals(AgentMsg.Role.OPERATOR, go.delivered.to);
        assertEquals(1, bridge.calls.size());
        assertEquals("VERIFIED", conductorInbox.get(conductorInbox.size() - 1).payload.getString("status"));

        boolean confirmAudited;
        synchronized (audit) {
            confirmAudited = audit.stream().anyMatch(l -> "agent.trusted_confirm".equals(l.get("event"))
                    && "announcer".equals(l.get("from_role")) && "confirmed".equals(l.get("verdict")));
        }
        assertTrue(confirmAudited);
    }

    @Test
    public void ownerDeclineDropsPendingAndActStaysRerouted() throws Exception {
        rt.deliver(uiGoal("send-2", "comms.send", false));
        assertTrue(wiring.declineByOwner(TURN, "send-2"));
        assertNull(wiring.pending(TURN, "send-2"));
        assertFalse(wiring.declineByOwner(TURN, "send-2"));
        assertFalse(rt.bus().isTrustedConfirmed(TURN, "send-2"));
        boolean declined;
        synchronized (audit) {
            declined = audit.stream().anyMatch(l -> "announcer.declined".equals(l.get("event"))
                    && "declined".equals(l.get("verdict")));
        }
        assertTrue(declined);

        AgentTeamBus.DispatchResult again = rt.deliver(uiGoal("send-2", "comms.send", false));
        assertEquals(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, again.outcome);
        assertEquals(0, bridge.calls.size());
    }

    @Test
    public void pendingConfirmationsAreBounded() throws Exception {
        for (int i = 0; i < ActuatorTeamWiring.MAX_PENDING + 10; i++) {
            rt.deliver(uiGoal("send-" + i, "comms.send", false));
        }
        assertEquals(ActuatorTeamWiring.MAX_PENDING, wiring.pendingForTurn(TURN).size());
        assertNull(wiring.pending(TURN, "send-0"));
        assertNotNull(wiring.pending(TURN, "send-" + (ActuatorTeamWiring.MAX_PENDING + 9)));
    }

    // ---------------------------------------------------------------- cancel

    @Test
    public void cancelTurnClearsAnnouncerPendingAndStopsOperator() throws Exception {
        rt.deliver(uiGoal("send-c1", "comms.send", false));
        rt.deliver(uiGoal("send-c2", "comms.send", false));
        assertEquals(2, wiring.pendingForTurn(TURN).size());

        AgentTeamBus.CancelReport rep = rt.cancelTurn(TURN, "owner stop");
        assertNotNull(rep);
        assertTrue(rep.actuatorCancelled.contains(AgentMsg.Role.OPERATOR));

        assertTrue(wiring.pendingForTurn(TURN).isEmpty());
        assertFalse("nothing to confirm after the stop", wiring.confirmByOwner(TURN, "send-c1"));
        assertFalse(rt.bus().confirmTrustedAct(AgentMsg.Role.ANNOUNCER, TURN, "send-c1"));

        AgentTeamBus.DispatchResult late = rt.deliver(uiGoal("act-late", null, false));
        assertEquals(AgentTeamBus.VERDICT_TURN_CANCELLED, late.verdict);
        // Even handed straight to the Operator (a delivery already past the bus), it does not act.
        assertNull(wiring.operatorHandler().onMessage(uiGoal("act-late2", null, false)));
        assertEquals(0, bridge.calls.size());
    }

    @Test
    public void cancelDuringExecutionDropsTheInFlightResult() throws Exception {
        bridge.during = () -> rt.cancelTurn(TURN, "owner stop");
        AgentTeamBus.DispatchResult d = rt.deliver(uiGoal("act-inflight", null, false));
        assertEquals(1, bridge.calls.size());
        assertNull("nothing goes back for a cancelled turn", d.reply);
        assertTrue(conductorInbox.isEmpty());
    }

    @Test
    public void operatorLocalAbortHaltsEvenWithoutBusCancel() throws Exception {
        wiring.operatorHandler().onCancel(GOAL, TURN, "targeted cancel");
        AgentTeamBus.DispatchResult d = rt.deliver(uiGoal("act-x", null, false));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, d.outcome);
        assertNull(d.reply);
        assertEquals(0, bridge.calls.size());
        // Other turns are unaffected.
        AgentMsg other = new AgentMsg(AgentMsg.Role.CONDUCTOR, AgentMsg.Role.OPERATOR, GOAL, "t-other",
                AgentMsg.Kind.GOAL, uiGoal("act-y", null, false).payload, "role:conductor");
        assertNotNull(rt.deliver(other).reply);
        assertEquals(1, bridge.calls.size());
    }

    @Test
    public void installRegistersOperatorAndAnnouncer() {
        assertTrue(rt.bus().isRegistered(AgentMsg.Role.OPERATOR));
        assertTrue(rt.bus().isRegistered(AgentMsg.Role.ANNOUNCER));
        AtomicReference<Throwable> err = new AtomicReference<>();
        try {
            ActuatorTeamWiring.install(rt, null, audit::add);
        } catch (IllegalArgumentException e) {
            err.set(e);
        }
        assertNotNull(err.get());
    }
}
