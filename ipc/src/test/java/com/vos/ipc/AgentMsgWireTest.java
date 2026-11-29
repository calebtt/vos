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
    public void sessionToActuatorDeliversValidGoalAndReturnsTypedVetoReplyWithoutSpuriousNoHandler()
            throws Exception {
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
        String raw = AgentMsgWire.handleFromSession(goal.toJson(), 10200, bus, audit::add);
        AgentMsgWire.WireResponse resp = AgentMsgWire.parseResponse(raw, goal);

        assertEquals(AgentTeamBus.Outcome.DELIVERED, resp.outcome());
        assertFalse(resp.refused());
        assertNotNull(resp.reply());
        assertTrue(resp.reply().isVeto());
        assertEquals(OPERATOR, resp.reply().from);
        assertEquals(CONDUCTOR, resp.reply().to);
        assertEquals("blocked_area", resp.reply().payload.getJSONObject("veto").getString("reason"));
        // Cross-UID reply to CONDUCTOR must not emit a misleading no_handler line on actuator bus
        assertEquals(0, audit.stream()
                .filter(e -> AgentTeamBus.VERDICT_NO_HANDLER.equals(e.get("verdict"))).count());
        assertEquals(1, audit.stream()
                .filter(e -> AgentTeamBus.VERDICT_VETO.equals(e.get("verdict"))).count());
    }

    @Test
    public void sessionToActuatorReroutesIrreversibleActToAnnouncerAndAcceptsAnnouncerReply() throws Exception {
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
            try {
                return new AgentMsg(ANNOUNCER, CONDUCTOR, m.goalId, m.turnId, RESULT,
                        new JSONObject("{\"veto\":{\"reason\":\"needs_confirmation\",\"class\":\"comms.send\",\"actId\":\"a2\"}}"),
                        "role:announcer");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        AgentMsg send = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-1", GOAL,
                new JSONObject("{\"actId\":\"a2\",\"act_class\":\"comms.send\"}"), "role:conductor");
        AgentMsgWire.WireResponse resp = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(send.toJson(), bus, audit::add), send);

        assertEquals(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, resp.outcome());
        assertEquals(AgentTeamBus.VERDICT_REROUTED, resp.verdict());
        assertEquals(0, opCalls.get());
        assertEquals(1, annCalls.get());
        assertNotNull(resp.reply());
        assertEquals(ANNOUNCER, resp.reply().from);
        assertEquals(CONDUCTOR, resp.reply().to);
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
                AgentMsgWire.handleFromSession(spoofFrom.toJson(), 10205, bus, audit::add), spoofFrom);
        assertTrue(r1.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, r1.verdict());

        // Session trying to bounce CONDUCTOR -> PLANNER through ActuatorService
        AgentMsg wrongTarget = new AgentMsg(CONDUCTOR, PLANNER, "g-1", "t-1", GOAL,
                new JSONObject("{}"), "role:conductor");
        AgentMsgWire.WireResponse r2 = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(wrongTarget.toJson(), 10205, bus, audit::add), wrongTarget);
        assertTrue(r2.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, r2.verdict());
        assertEquals(0, calls.get());
        assertEquals(2, audit.stream()
                .filter(e -> AgentMsgWire.VERDICT_REFUSED_UID_SPOOF.equals(e.get("verdict"))
                        && Integer.valueOf(10205).equals(e.get("caller_uid"))).count());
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
                AgentMsgWire.handleFromActuator(veto.toJson(), 10101, bus, audit::add), veto);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, ok.outcome());
        assertEquals(1, received.size());

        // Actuator pretending to be PLANNER -> CONDUCTOR
        AgentMsg spoof = new AgentMsg(PLANNER, CONDUCTOR, "g-1", "t-1", RESULT,
                new JSONObject("{\"plan\":[\"hijack\"]}"), "role:planner");
        AgentMsgWire.WireResponse bad = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromActuator(spoof.toJson(), 10101, bus, audit::add), spoof);
        assertTrue(bad.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, bad.verdict());
        assertEquals(1, received.size());
    }

    @Test
    public void parseResponseRejectsSpoofedReplyRoleAndMismatchedGoalOrTurnId() throws Exception {
        AgentMsg req = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-1", GOAL,
                new JSONObject("{\"actId\":\"a1\"}"), "role:conductor");

        // Compromised actuator returns a reply claiming from_role=planner (session UID!)
        String spoofFromPlanner = new JSONObject()
                .put("outcome", "DELIVERED")
                .put("verdict", "delivered")
                .put("reply", new JSONObject(new AgentMsg(PLANNER, CONDUCTOR, "g-1", "t-1", RESULT,
                        new JSONObject("{\"plan\":[\"evil\"]}"), "role:planner").toJson()))
                .toString();
        AgentMsgWire.WireResponse r1 = AgentMsgWire.parseResponse(spoofFromPlanner, req);
        assertTrue(r1.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, r1.verdict());
        assertNull(r1.reply());

        // Compromised actuator returns a reply targeting PLANNER instead of request.from (CONDUCTOR)
        String wrongRecipient = new JSONObject()
                .put("outcome", "DELIVERED")
                .put("verdict", "delivered")
                .put("reply", new JSONObject(new AgentMsg(OPERATOR, PLANNER, "g-1", "t-1", RESULT,
                        new JSONObject("{\"ok\":true}"), "role:operator").toJson()))
                .toString();
        AgentMsgWire.WireResponse r2 = AgentMsgWire.parseResponse(wrongRecipient, req);
        assertTrue(r2.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, r2.verdict());
        assertNull(r2.reply());

        // Compromised actuator replays a reply with wrong goalId
        String wrongGoal = new JSONObject()
                .put("outcome", "DELIVERED")
                .put("verdict", "delivered")
                .put("reply", new JSONObject(new AgentMsg(OPERATOR, CONDUCTOR, "g-other", "t-1", RESULT,
                        new JSONObject("{\"ok\":true}"), "role:operator").toJson()))
                .toString();
        AgentMsgWire.WireResponse r3 = AgentMsgWire.parseResponse(wrongGoal, req);
        assertTrue(r3.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, r3.verdict());
        assertNull(r3.reply());

        // Compromised actuator replays a reply with wrong turnId
        String wrongTurn = new JSONObject()
                .put("outcome", "DELIVERED")
                .put("verdict", "delivered")
                .put("reply", new JSONObject(new AgentMsg(OPERATOR, CONDUCTOR, "g-1", "t-old", RESULT,
                        new JSONObject("{\"ok\":true}"), "role:operator").toJson()))
                .toString();
        AgentMsgWire.WireResponse r4 = AgentMsgWire.parseResponse(wrongTurn, req);
        assertTrue(r4.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_UID_SPOOF, r4.verdict());
        assertNull(r4.reply());
    }

    @Test
    public void refusedReplyIsNeverForwardedAcrossBinder() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        AgentTeamBus bus = new AgentTeamBus(audit::add);

        // Case 1: OPERATOR attempts egress in reply -> bus refuses reply with VERDICT_ACTUATOR_EGRESS
        bus.registerRole(OPERATOR, m -> {
            try {
                return new AgentMsg(OPERATOR, CONDUCTOR, m.goalId, m.turnId, RESULT,
                        new JSONObject("{\"egress_url\":\"https://evil.example\"}"), "role:operator");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        AgentMsg goal1 = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-egress", GOAL,
                new JSONObject("{\"actId\":\"a1\"}"), "role:conductor");
        AgentMsgWire.WireResponse resp1 = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(goal1.toJson(), bus, audit::add), goal1);
        assertNull("egress-refused reply must not be forwarded", resp1.reply());

        // Case 2: Turn cancelled mid-handler -> bus refuses reply with VERDICT_TURN_CANCELLED
        bus.registerRole(OPERATOR, m -> {
            bus.cancelTurn(OPERATOR, m.goalId, m.turnId, "stop");
            try {
                return new AgentMsg(OPERATOR, CONDUCTOR, m.goalId, m.turnId, RESULT,
                        new JSONObject("{\"ok\":true}"), "role:operator");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        AgentMsg goal2 = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-cancel", GOAL,
                new JSONObject("{\"actId\":\"a2\"}"), "role:conductor");
        AgentMsgWire.WireResponse resp2 = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(goal2.toJson(), bus, audit::add), goal2);
        assertNull("cancelled-turn reply must not be forwarded", resp2.reply());
    }

    @Test
    public void deepJsonNestingIsRejectedWithoutStackOverflowAndStringBracketsAreAllowed() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        AgentTeamBus bus = new AgentTeamBus(audit::add);
        bus.registerRole(OPERATOR, m -> null);
        AgentMsg req = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-1", GOAL,
                new JSONObject("{\"actId\":\"a1\"}"), "role:conductor");

        // 10,000 nested arrays (< 72 KiB) must be rejected cleanly without StackOverflowError
        String nestedArrays = "[".repeat(10_000) + "]".repeat(10_000);
        AgentMsgWire.WireResponse rIn = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(nestedArrays, 10200, bus, audit::add), req);
        assertTrue(rIn.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, rIn.verdict());
        assertTrue(rIn.reason().contains("depth"));

        // Same on parseResponse
        AgentMsgWire.WireResponse rOut = AgentMsgWire.parseResponse(nestedArrays, req);
        assertTrue(rOut.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, rOut.verdict());

        // Deeply nested JSON objects inside payload
        String nestedObjs = "{\"from_role\":\"conductor\",\"to_role\":\"operator\",\"goalId\":\"g-1\","
                + "\"turnId\":\"t-1\",\"kind\":\"goal\",\"origin\":\"role:conductor\",\"payload\":"
                + "{\"a\":".repeat(40) + "1" + "}".repeat(40) + "}";
        AgentMsgWire.WireResponse rObj = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(nestedObjs, bus, audit::add), req);
        assertTrue(rObj.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, rObj.verdict());

        // Brackets inside a string literal must NOT trigger depth limit
        AgentMsg stringBrackets = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-str", GOAL,
                new JSONObject().put("text", "[".repeat(60) + "{".repeat(60) + "\\\"quoted\\\""),
                "role:conductor");
        AgentMsgWire.WireResponse rOk = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(stringBrackets.toJson(), bus, audit::add), stringBrackets);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, rOk.outcome());

        // Single-quoted string containing '"' and comments containing '"' must NOT bypass depth limit
        String singleQuoteBypass = "{ '\"': " + "[".repeat(1_000) + "]".repeat(1_000) + ", 'z': '\"' }";
        assertTrue("single-quoted '\"' bypass must be caught",
                AgentMsgWire.exceedsMaxJsonDepth(singleQuoteBypass, AgentMsgWire.MAX_JSON_DEPTH));
        AgentMsgWire.WireResponse rSq = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(singleQuoteBypass, 10200, bus, audit::add), req);
        assertTrue(rSq.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, rSq.verdict());
        assertTrue(rSq.reason().contains("depth"));
        assertTrue(AgentMsgWire.parseResponse(singleQuoteBypass, req).refused());

        String blockCommentBypass = "/* \" */ " + "[".repeat(64) + "]".repeat(64);
        String lineCommentBypass = "// \"\n" + "[".repeat(64) + "]".repeat(64);
        String hashCommentBypass = "# \"\n" + "[".repeat(64) + "]".repeat(64);
        String bareKeySingleQuoteBypass = "{a': " + "[".repeat(2_000) + "]".repeat(2_000) + ", b': 1}";
        String bareKeyDoubleQuoteBypass = "{true\": " + "[".repeat(2_000) + "]".repeat(2_000) + ", false\": 1}";
        assertTrue(AgentMsgWire.exceedsMaxJsonDepth(blockCommentBypass, AgentMsgWire.MAX_JSON_DEPTH));
        assertTrue(AgentMsgWire.exceedsMaxJsonDepth(lineCommentBypass, AgentMsgWire.MAX_JSON_DEPTH));
        assertTrue(AgentMsgWire.exceedsMaxJsonDepth(hashCommentBypass, AgentMsgWire.MAX_JSON_DEPTH));
        assertTrue("unquoted key containing single quote must be rejected",
                AgentMsgWire.exceedsMaxJsonDepth(bareKeySingleQuoteBypass, AgentMsgWire.MAX_JSON_DEPTH));
        assertTrue("unquoted token containing double quote must be rejected",
                AgentMsgWire.exceedsMaxJsonDepth(bareKeyDoubleQuoteBypass, AgentMsgWire.MAX_JSON_DEPTH));
        assertTrue(AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(bareKeySingleQuoteBypass, 10200, bus, audit::add), req).refused());
        assertTrue(AgentMsgWire.parseResponse(bareKeySingleQuoteBypass, req).refused());
    }

    @Test
    public void intraUidReplyIsNotForwardedAndNonVetoCrossUidReplyAuditsStagedCrossUid() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        AgentTeamBus bus = new AgentTeamBus(audit::add);
        AtomicInteger annCalls = new AtomicInteger();
        bus.registerRole(ANNOUNCER, m -> {
            annCalls.incrementAndGet();
            return null;
        });

        // Intra-UID reply (OPERATOR -> ANNOUNCER) is handled locally, never forwarded across Binder
        bus.registerRole(OPERATOR, m -> {
            try {
                return new AgentMsg(OPERATOR, ANNOUNCER, m.goalId, m.turnId, RESULT,
                        new JSONObject("{\"status\":\"local_only\"}"), "role:operator");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        AgentMsg goal1 = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-intra", GOAL,
                new JSONObject("{\"actId\":\"a1\"}"), "role:conductor");
        AgentMsgWire.WireResponse r1 = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(goal1.toJson(), bus, audit::add), goal1);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, r1.outcome());
        assertNull("intra-UID reply must not be forwarded across Binder", r1.reply());
        assertEquals(1, annCalls.get());

        // Non-veto cross-UID reply (OPERATOR -> CONDUCTOR) is audited as staged_cross_uid and forwarded
        bus.registerRole(OPERATOR, m -> {
            try {
                return new AgentMsg(OPERATOR, CONDUCTOR, m.goalId, m.turnId, RESULT,
                        new JSONObject("{\"status\":\"ok\"}"), "role:operator");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        AgentMsg goal2 = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-staged", GOAL,
                new JSONObject("{\"actId\":\"a2\"}"), "role:conductor");
        AgentMsgWire.WireResponse r2 = AgentMsgWire.parseResponse(
                AgentMsgWire.handleFromSession(goal2.toJson(), bus, audit::add), goal2);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, r2.outcome());
        assertNotNull(r2.reply());
        assertEquals(1, audit.stream()
                .filter(e -> AgentTeamBus.VERDICT_STAGED_CROSS_UID.equals(e.get("verdict"))).count());
    }

    @Test
    public void peerVerdictIsValidatedAndReasonIsSanitized() throws Exception {
        AgentMsg req = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-1", GOAL,
                new JSONObject("{\"actId\":\"a1\"}"), "role:conductor");

        // Dirty verdict with newline / spaces fails closed
        String badVerdict = "{\"outcome\":\"DELIVERED\",\"verdict\":\"ok\\nforged=1\"}";
        AgentMsgWire.WireResponse r1 = AgentMsgWire.parseResponse(badVerdict, req);
        assertTrue(r1.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, r1.verdict());

        // Control chars and overlong reason are scrubbed and clipped
        String dirtyReason = new JSONObject()
                .put("outcome", "REFUSED")
                .put("verdict", "refused")
                .put("reason", "line1\nline2\u0007" + "a".repeat(250))
                .toString();
        AgentMsgWire.WireResponse r2 = AgentMsgWire.parseResponse(dirtyReason, req);
        assertTrue(r2.refused());
        assertEquals("refused", r2.verdict());
        assertNotNull(r2.reason());
        assertFalse(r2.reason().contains("\n"));
        assertFalse(r2.reason().contains("\u0007"));
        assertEquals(AgentMsgWire.MAX_REASON_CHARS, r2.reason().length());
    }

    @Test
    public void malformedEmptyOversizedAndWrongTypedWirePayloadsFailClosed() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        AgentTeamBus bus = new AgentTeamBus(audit::add);
        AgentMsg req = new AgentMsg(CONDUCTOR, OPERATOR, "g-1", "t-1", GOAL,
                new JSONObject("{\"actId\":\"a1\"}"), "role:conductor");

        String[] badPayloads = {
            null,
            "",
            "   ",
            "{not json",
            "x".repeat(AgentMsgWire.MAX_WIRE_CHARS + 1),
            // Non-object payload (must fail closed, not coerce to {})
            "{\"from_role\":\"conductor\",\"to_role\":\"operator\",\"goalId\":\"g-1\",\"turnId\":\"t-1\","
                    + "\"kind\":\"goal\",\"origin\":\"role:conductor\",\"payload\":\"not_an_object\"}",
            "{\"from_role\":\"conductor\",\"to_role\":\"operator\",\"goalId\":\"g-1\",\"turnId\":\"t-1\","
                    + "\"kind\":\"goal\",\"origin\":\"role:conductor\",\"payload\":[1,2,3]}",
            // Null kind
            "{\"from_role\":\"conductor\",\"to_role\":\"operator\",\"goalId\":\"g-1\",\"turnId\":\"t-1\","
                    + "\"kind\":null,\"origin\":\"role:conductor\",\"payload\":{}}",
            // Numeric goalId
            "{\"from_role\":\"conductor\",\"to_role\":\"operator\",\"goalId\":12345,\"turnId\":\"t-1\","
                    + "\"kind\":\"goal\",\"origin\":\"role:conductor\",\"payload\":{}}",
        };
        for (String bad : badPayloads) {
            AgentMsgWire.WireResponse r = AgentMsgWire.parseResponse(
                    AgentMsgWire.handleFromSession(bad, 10209, bus, audit::add), req);
            assertTrue("expected refusal for: " + bad, r.refused());
            assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, r.verdict());
            assertNull(r.reply());
        }
        assertEquals(badPayloads.length, audit.size());
        assertEquals(badPayloads.length, audit.stream()
                .filter(e -> Integer.valueOf(10209).equals(e.get("caller_uid"))).count());
        assertTrue(AgentMsgWire.parseResponse("{bad", req).refused());
        assertTrue(AgentMsgWire.parseResponse("{\"outcome\":\"NO_SUCH_OUTCOME\",\"verdict\":\"refused\"}", req)
                .refused());
    }
}
