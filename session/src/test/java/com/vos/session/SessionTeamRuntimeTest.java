package com.vos.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentTeamBus;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class SessionTeamRuntimeTest {
    private final List<Map<String, Object>> audit = new CopyOnWriteArrayList<>();
    private ExecutorService pool;
    private SessionTeamRuntime rt;

    private static final class Role implements AgentTeamBus.RoleHandler {
        final List<AgentMsg> got = new CopyOnWriteArrayList<>();
        final List<String> cancels = new CopyOnWriteArrayList<>();
        final List<Long> cancelAt = new CopyOnWriteArrayList<>();
        final CountDownLatch cancelled = new CountDownLatch(1);
        long sleepMs;

        @Override
        public AgentMsg onMessage(AgentMsg msg) {
            got.add(msg);
            return null;
        }

        @Override
        public void onCancel(String goalId, String turnId, String reason) {
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            cancels.add(turnId + "|" + reason);
            cancelAt.add(System.nanoTime());
            cancelled.countDown();
        }
    }

    @Before
    public void setUp() {
        pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "test-session-team");
            t.setDaemon(true);
            return t;
        });
        rt = new SessionTeamRuntime(audit::add, () -> System.nanoTime() / 1_000_000L, pool);
    }

    @After
    public void tearDown() throws Exception {
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
    }

    private static AgentMsg msg(AgentMsg.Role from, AgentMsg.Role to, AgentMsg.Kind kind, String payload)
            throws Exception {
        return new AgentMsg(from, to, "g-1", "turn-1", kind, payload == null ? null : new JSONObject(payload),
                "role:" + from.wire());
    }

    @Test
    public void onlySessionRolesRegisterHere() {
        for (AgentMsg.Role r : AgentMsg.Role.values()) {
            if (!r.actuator) {
                rt.register(r, new Role());
                assertTrue(rt.bus().isRegistered(r));
            } else {
                try {
                    rt.register(r, new Role());
                    fail(r + " is an actuator role");
                } catch (IllegalArgumentException expected) {
                    assertFalse(rt.bus().isRegistered(r));
                }
            }
        }
        rt.unregister(AgentMsg.Role.ROUTER);
        assertFalse(rt.bus().isRegistered(AgentMsg.Role.ROUTER));
    }

    @Test
    public void aClosedTurnCancelsEverySessionRoleOffTheCallersThread() throws Exception {
        Role cond = new Role();
        Role pl = new Role();
        Role vi = new Role();
        Role ro = new Role();
        rt.register(AgentMsg.Role.CONDUCTOR, cond);
        rt.register(AgentMsg.Role.PLANNER, pl);
        rt.register(AgentMsg.Role.VISION, vi);
        rt.register(AgentMsg.Role.ROUTER, ro);
        for (Role r : new Role[] {cond, pl, vi, ro}) {
            r.sleepMs = 300;
        }
        long t0 = System.nanoTime();
        AgentTeamBus.CancelReport rep = rt.cancelTurn("turn-1", "owner stop");
        assertTrue("returned without waiting", (System.nanoTime() - t0) / 1_000_000L < 200);
        assertEquals(List.of(AgentMsg.Role.PLANNER, AgentMsg.Role.VISION, AgentMsg.Role.ROUTER), rep.sessionCancelling);
        assertTrue(rep.awaitSession(5_000));
        assertTrue("the Conductor drops the turn too", cond.cancelled.await(5, TimeUnit.SECONDS));
        for (Role r : new Role[] {cond, pl, vi, ro}) {
            assertEquals(List.of("turn-1|owner stop"), r.cancels);
        }
        long lines = audit.stream().filter(l -> "cancel".equals(l.get("verdict")) && "agent.msg".equals(l.get("event")))
                .peek(l -> assertEquals("conductor", l.get("from_role")))
                .peek(l -> assertEquals("turn-1", l.get("turnId")))
                .count();
        assertEquals(3, lines);
    }

    @Test
    public void nothingLateIsDeliveredForAClosedTurn() throws Exception {
        Role cond = new Role();
        Role pl = new Role();
        rt.register(AgentMsg.Role.CONDUCTOR, cond);
        rt.register(AgentMsg.Role.PLANNER, pl);
        rt.cancelTurn("turn-1", null);
        AgentTeamBus.DispatchResult r = rt.dispatch(msg(AgentMsg.Role.PLANNER, AgentMsg.Role.CONDUCTOR,
                AgentMsg.Kind.RESULT, "{\"plan\":[\"tap\"]}"));
        assertEquals("refused_turn_cancelled", r.verdict);
        r = rt.dispatch(msg(AgentMsg.Role.CONDUCTOR, AgentMsg.Role.PLANNER, AgentMsg.Kind.GOAL, "{}"));
        assertEquals("refused_turn_cancelled", r.verdict);
        assertTrue(cond.got.isEmpty() && pl.got.isEmpty());
        assertEquals("conductor", audit.get(audit.size() - 1).get("from_role"));
    }

    @Test
    public void aBridgedActuatorRoleStopsWhilePlannerAndVisionStallForTwoSeconds() throws Exception {
        Role operator = new Role(); // the actuator's endpoint as seen from this bus
        Role pl = new Role();
        Role vi = new Role();
        pl.sleepMs = 2_000;
        vi.sleepMs = 2_000;
        rt.bus().registerRole(AgentMsg.Role.OPERATOR, operator);
        rt.register(AgentMsg.Role.PLANNER, pl);
        rt.register(AgentMsg.Role.VISION, vi);
        long t0 = System.nanoTime();
        AgentTeamBus.CancelReport rep = rt.cancelTurn("turn-1", "owner stop");
        long returned = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals(List.of(AgentMsg.Role.OPERATOR), rep.actuatorCancelled);
        assertTrue("operator stop " + rep.actuatorStopMs + " ms", rep.actuatorStopMs < 100);
        assertTrue((operator.cancelAt.get(0) - t0) / 1_000_000L < 100);
        assertTrue("returned in " + returned + " ms", returned < 100);
        assertTrue("planner and vision still stalled", pl.cancels.isEmpty() && vi.cancels.isEmpty());
        assertTrue(rep.awaitSession(5_000));
        assertTrue((pl.cancelAt.get(0) - operator.cancelAt.get(0)) / 1_000_000L >= 1_500);
    }

    @Test
    public void theConductorSettlesAndTheIrreversibleActGoesToTheAnnouncer() throws Exception {
        Role announcer = new Role();
        Role operator = new Role();
        rt.bus().registerRole(AgentMsg.Role.ANNOUNCER, announcer);
        rt.bus().registerRole(AgentMsg.Role.OPERATOR, operator);
        AgentMsg planner = msg(AgentMsg.Role.PLANNER, AgentMsg.Role.CONDUCTOR, AgentMsg.Kind.RESULT,
                "{\"plan\":[\"text mom\"]}");
        AgentMsg vision = msg(AgentMsg.Role.VISION, AgentMsg.Role.CONDUCTOR, AgentMsg.Kind.RESULT,
                "{\"plan\":[\"tap send\"]}");
        AgentMsg choice = msg(AgentMsg.Role.CONDUCTOR, AgentMsg.Role.OPERATOR, AgentMsg.Kind.GOAL,
                "{\"act_class\":\"comms.send\",\"actId\":\"a1\"}");
        AgentTeamBus.SettleResult s = rt.settle("g-1", "turn-1", List.of(planner, vision), choice);
        assertEquals(2, s.accepted.size());
        assertEquals(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, s.choice.outcome);
        assertTrue(operator.got.isEmpty());
        assertEquals(1, announcer.got.size());
        assertEquals("operator", announcer.got.get(0).payload.getString("rerouted_from"));
    }

    @Test
    public void escalationsAreCappedPerGoal() throws Exception {
        rt.register(AgentMsg.Role.CONDUCTOR, new Role());
        String esc = "{\"reason\":\"stuck\",\"wantClass\":\"plan_long:large\"}";
        for (int i = 0; i < AgentMsg.MAX_ESCALATIONS; i++) {
            assertEquals(AgentTeamBus.Outcome.DELIVERED,
                    rt.dispatch(msg(AgentMsg.Role.PLANNER, AgentMsg.Role.CONDUCTOR, AgentMsg.Kind.ESCALATE, esc)).outcome);
        }
        assertEquals("refused_max_escalations",
                rt.dispatch(msg(AgentMsg.Role.PLANNER, AgentMsg.Role.CONDUCTOR, AgentMsg.Kind.ESCALATE, esc)).verdict);
    }

    @Test
    public void aClosedTurnWithNoRolesOrNoIdIsSafe() {
        assertNull(rt.cancelTurn(null, "x"));
        assertNull(rt.cancelTurn("", "x"));
        AgentTeamBus.CancelReport rep = rt.cancelTurn("turn-1", "closed");
        assertFalse(rep.refused);
        assertTrue(audit.isEmpty());
        assertTrue(rt.cancelTurn("not a valid/turn", "x").refused);
        assertTrue(rt.cancelTurn("turn-1", "again").alreadyCancelled);
    }

    @Test
    public void auditLinesFollowTheInstalledSink() throws Exception {
        SessionTeamRuntime r = new SessionTeamRuntime(null, () -> 0L, pool);
        r.register(AgentMsg.Role.CONDUCTOR, new Role());
        r.dispatch(msg(AgentMsg.Role.PLANNER, AgentMsg.Role.CONDUCTOR, AgentMsg.Kind.RESULT, "{}")); // no sink: dropped
        List<Map<String, Object>> sink = new CopyOnWriteArrayList<>();
        r.auditTo(sink::add);
        r.dispatch(msg(AgentMsg.Role.PLANNER, AgentMsg.Role.CONDUCTOR, AgentMsg.Kind.RESULT, "{}"));
        assertEquals(1, sink.size());
        assertEquals("planner", sink.get(0).get("from_role"));
    }

    @Test
    public void sessionServiceOnTurnClosedHooksTheTeamCancel() throws Exception {
        String src = new String(Files.readAllBytes(Path.of("src/main/java/com/vos/session/SessionService.java")),
                StandardCharsets.UTF_8);
        int m = src.indexOf("public void onTurnClosed(String turnId, String reason)");
        assertTrue(m > 0);
        int guard = src.indexOf("guard.require", m);
        int hook = src.indexOf("SessionTeamRuntime.shared((SessionApp) getApplication()).cancelTurn(turnId, reason)", m);
        int next = src.indexOf("public void onTypedTurn", m);
        assertTrue("after the Binder guard", hook > guard);
        assertTrue("inside onTurnClosed", hook > 0 && hook < next);
    }
}
