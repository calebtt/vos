package com.vos.actuator;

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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ActuatorTeamRuntimeTest {
    private final List<Map<String, Object>> audit = new CopyOnWriteArrayList<>();
    private ExecutorService pool;
    private ActuatorTeamRuntime rt;

    private static final class Role implements AgentTeamBus.RoleHandler {
        final List<AgentMsg> got = new CopyOnWriteArrayList<>();
        final List<String> cancels = new CopyOnWriteArrayList<>();
        final List<Long> cancelAt = new CopyOnWriteArrayList<>();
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
        }
    }

    @Before
    public void setUp() {
        pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "test-session");
            t.setDaemon(true);
            return t;
        });
        rt = new ActuatorTeamRuntime(audit::add, () -> System.nanoTime() / 1_000_000L, pool);
    }

    @After
    public void tearDown() throws Exception {
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
    }

    @Test
    public void onlyActuatorRolesRegisterHere() {
        for (AgentMsg.Role r : AgentMsg.Role.values()) {
            if (r.actuator) {
                rt.register(r, new Role());
                assertTrue(rt.bus().isRegistered(r));
            } else {
                try {
                    rt.register(r, new Role());
                    fail(r + " is a session role");
                } catch (IllegalArgumentException expected) {
                    assertFalse(rt.bus().isRegistered(r));
                }
            }
        }
        assertEquals(ActuatorTeamRuntime.ROLES.size(), 4);
        rt.unregister(AgentMsg.Role.FILES);
        assertFalse(rt.bus().isRegistered(AgentMsg.Role.FILES));
    }

    @Test
    public void aTurnStopCancelsEveryActiveActuatorRoleImmediately() {
        Role op = new Role();
        Role du = new Role();
        Role fi = new Role();
        Role an = new Role();
        rt.register(AgentMsg.Role.OPERATOR, op);
        rt.register(AgentMsg.Role.DUPLEX, du);
        rt.register(AgentMsg.Role.FILES, fi);
        rt.register(AgentMsg.Role.ANNOUNCER, an);
        AgentTeamBus.CancelReport rep = rt.cancelTurn("turn-7", "owner stop: tile");
        assertFalse(rep.refused);
        assertEquals(List.of(AgentMsg.Role.OPERATOR, AgentMsg.Role.DUPLEX, AgentMsg.Role.FILES), rep.actuatorCancelled);
        assertTrue(rep.actuatorStopMs < 100);
        for (Role r : new Role[] {op, du, fi, an}) {
            assertEquals(List.of("turn-7|owner stop: tile"), r.cancels);
        }
        assertTrue("bus marked cancelled and fanned out before self-stop", op.cancelAt.get(0) <= an.cancelAt.get(0));
        long cancelLines = audit.stream().filter(l -> "cancel".equals(l.get("verdict")) && "agent.msg".equals(l.get("event")))
                .peek(l -> assertEquals("announcer", l.get("from_role")))
                .count();
        assertEquals(3, cancelLines);
        assertTrue(rt.bus().isCancelled("turn-7"));
    }

    @Test
    public void lateActsForAStoppedTurnAreRefused() throws Exception {
        Role op = new Role();
        rt.register(AgentMsg.Role.OPERATOR, op);
        rt.cancelTurn("turn-1", "max turn length");
        AgentTeamBus.DispatchResult r = rt.deliver(new AgentMsg(AgentMsg.Role.CONDUCTOR, AgentMsg.Role.OPERATOR,
                "g-1", "turn-1", AgentMsg.Kind.GOAL, new JSONObject("{\"text\":\"tap\"}"), "role:conductor"));
        assertTrue(r.refused());
        assertEquals("refused_turn_cancelled", r.verdict);
        assertTrue(op.got.isEmpty());
        assertEquals("conductor", audit.get(audit.size() - 1).get("from_role"));
    }

    @Test
    public void actuatorStopDoesNotWaitOnSlowSessionEndpointsOnTheSameBus() {
        Role op = new Role();
        Role planner = new Role();
        Role vision = new Role();
        planner.sleepMs = 2_000;
        vision.sleepMs = 2_000;
        rt.register(AgentMsg.Role.OPERATOR, op);
        rt.bus().registerRole(AgentMsg.Role.PLANNER, planner); // a session-side proxy, if one is ever bridged here
        rt.bus().registerRole(AgentMsg.Role.VISION, vision);
        long t0 = System.nanoTime();
        AgentTeamBus.CancelReport rep = rt.cancelTurn("turn-1", "owner stop");
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        assertTrue("returned in " + ms + " ms", ms < 100);
        assertEquals(1, op.cancels.size());
        assertTrue((op.cancelAt.get(0) - t0) / 1_000_000L < 100);
        assertEquals(List.of(AgentMsg.Role.PLANNER, AgentMsg.Role.VISION), rep.sessionCancelling);
        assertTrue(planner.cancels.isEmpty());
    }

    @Test
    public void aStopWithNoRolesOrNoTurnIsSafe() {
        assertNull(rt.cancelTurn(null, "x"));
        assertNull(rt.cancelTurn("", "x"));
        AgentTeamBus.CancelReport rep = rt.cancelTurn("turn-1", null);
        assertFalse(rep.refused);
        assertTrue(rep.actuatorCancelled.isEmpty());
        assertTrue("nothing to fan out, nothing written", audit.isEmpty());
        assertTrue(rt.cancelTurn("bad/turn id", "x").refused);
        Role an = new Role();
        rt.register(AgentMsg.Role.ANNOUNCER, an);
        assertTrue(rt.cancelTurn("bad/turn id", "x").refused);
        assertTrue("invalid turnId must not invoke announcer onCancel", an.cancels.isEmpty());
    }

    @Test
    public void aThrowingStopRoleDoesNotKeepTheOthersRunning() {
        Role op = new Role();
        rt.register(AgentMsg.Role.ANNOUNCER, new AgentTeamBus.RoleHandler() {
            @Override
            public AgentMsg onMessage(AgentMsg msg) {
                return null;
            }

            @Override
            public void onCancel(String goalId, String turnId, String reason) {
                throw new IllegalStateException("tts stuck");
            }
        });
        rt.register(AgentMsg.Role.OPERATOR, op);
        AgentTeamBus.CancelReport rep = rt.cancelTurn("turn-1", "stop");
        assertEquals(List.of(AgentMsg.Role.OPERATOR), rep.actuatorCancelled);
        assertEquals(1, op.cancels.size());
        assertTrue(audit.stream().anyMatch(l -> "cancel_failed".equals(l.get("verdict"))));
    }

    @Test
    public void aSecondStopForTheSameTurnDoesNotStopTheRolesAgain() {
        Role op = new Role();
        Role an = new Role();
        rt.register(AgentMsg.Role.OPERATOR, op);
        rt.register(AgentMsg.Role.ANNOUNCER, an);
        rt.cancelTurn("turn-1", "owner stop");
        assertTrue(rt.cancelTurn("turn-1", "service destroyed").alreadyCancelled);
        assertEquals(1, op.cancels.size());
        assertEquals(1, an.cancels.size());
    }

    @Test
    public void turnServiceFinishFansOutTheStopBeforeClosingTheTurn() throws Exception {
        String src = new String(Files.readAllBytes(Path.of("src/main/java/com/vos/actuator/TurnService.java")),
                StandardCharsets.UTF_8);
        int finish = src.indexOf("private void finish(String reason)");
        assertTrue(finish > 0);
        int hook = src.indexOf("ActuatorTeamRuntime.shared(app).cancelTurn(t.turnId, reason)", finish);
        int close = src.indexOf("t.close(reason)", finish);
        assertTrue("finish hooks the team stop", hook > finish);
        assertTrue("before the turn's I/O closes", hook < close);
    }
}
