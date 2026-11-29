package com.vos.ipc;

import static com.vos.ipc.AgentMsg.Kind.CANCEL;
import static com.vos.ipc.AgentMsg.Kind.ESCALATE;
import static com.vos.ipc.AgentMsg.Kind.GOAL;
import static com.vos.ipc.AgentMsg.Kind.PROGRESS;
import static com.vos.ipc.AgentMsg.Kind.RESULT;
import static com.vos.ipc.AgentMsg.Role.ANNOUNCER;
import static com.vos.ipc.AgentMsg.Role.CONDUCTOR;
import static com.vos.ipc.AgentMsg.Role.DUPLEX;
import static com.vos.ipc.AgentMsg.Role.FILES;
import static com.vos.ipc.AgentMsg.Role.OPERATOR;
import static com.vos.ipc.AgentMsg.Role.PLANNER;
import static com.vos.ipc.AgentMsg.Role.ROUTER;
import static com.vos.ipc.AgentMsg.Role.VISION;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class AgentTeamBusTest {
    private final List<Map<String, Object>> audit = new CopyOnWriteArrayList<>();
    private ExecutorService sessionPool;
    private AgentTeamBus bus;

    /** A handler that records what it got and answers with {@code reply}. */
    private static final class Recorder implements AgentTeamBus.RoleHandler {
        final List<AgentMsg> got = new CopyOnWriteArrayList<>();
        final List<String> cancels = new CopyOnWriteArrayList<>();
        final List<Long> cancelAtNanos = new CopyOnWriteArrayList<>();
        Function<AgentMsg, AgentMsg> reply = m -> null;
        long cancelSleepMs;

        @Override
        public AgentMsg onMessage(AgentMsg msg) {
            got.add(msg);
            return reply.apply(msg);
        }

        @Override
        public void onCancel(String goalId, String turnId, String reason) {
            if (cancelSleepMs > 0) {
                try {
                    Thread.sleep(cancelSleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            cancels.add(goalId + "|" + turnId + "|" + reason);
            cancelAtNanos.add(System.nanoTime());
        }
    }

    @Before
    public void setUp() {
        sessionPool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "test-session-cancel");
            t.setDaemon(true);
            return t;
        });
        bus = new AgentTeamBus(audit::add, () -> System.nanoTime() / 1_000_000L, sessionPool);
    }

    @After
    public void tearDown() throws Exception {
        sessionPool.shutdownNow();
        assertTrue(sessionPool.awaitTermination(5, TimeUnit.SECONDS));
    }

    private static AgentMsg msg(AgentMsg.Role from, AgentMsg.Role to, AgentMsg.Kind kind, String payload)
            throws Exception {
        return msg(from, to, kind, "turn-1", payload);
    }

    private static AgentMsg msg(AgentMsg.Role from, AgentMsg.Role to, AgentMsg.Kind kind, String turnId,
            String payload) throws Exception {
        return new AgentMsg(from, to, "g-1", turnId, kind, payload == null ? null : new JSONObject(payload),
                "role:" + (from == null ? "?" : from.wire()));
    }

    private Recorder register(AgentMsg.Role r) {
        Recorder h = new Recorder();
        bus.registerRole(r, h);
        return h;
    }

    private Map<String, Object> last() {
        return audit.get(audit.size() - 1);
    }

    private long countVerdict(String verdict) {
        return audit.stream().filter(l -> verdict.equals(l.get("verdict"))).count();
    }

    // ------------------------------------------------------------ basics

    @Test
    public void aWellFormedEnvelopeIsAuditedThenDelivered() throws Exception {
        Recorder op = register(OPERATOR);
        AgentMsg m = msg(CONDUCTOR, OPERATOR, GOAL, "{\"text\":\"open the clock app\",\"act_class\":\"reversible\"}");
        AgentTeamBus.DispatchResult r = bus.dispatch(m);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, r.outcome);
        assertEquals(1, r.handlerCalls);
        assertSame(m, r.delivered);
        assertEquals(List.of(m), op.got);
        assertEquals(1, audit.size());
        assertEquals("conductor", last().get("from_role"));
        assertEquals("operator", last().get("to_role"));
        assertEquals("delivered", last().get("verdict"));
        assertEquals(true, last().get("cross_uid"));
        assertFalse("the audit never carries payload text", last().toString().contains("clock app"));
    }

    @Test
    public void nullAndInvalidEnvelopesAreRefusedWithZeroHandlerCalls() throws Exception {
        Recorder op = register(OPERATOR);
        Recorder pl = register(PLANNER);
        AgentTeamBus.DispatchResult r = bus.dispatch(null);
        assertTrue(r.refused());
        assertEquals(0, r.handlerCalls);
        assertTrue(last().containsKey("from_role"));
        assertEquals("refused", last().get("verdict"));

        AgentMsg[] bad = {
            msg(PLANNER, OPERATOR, GOAL, "{}"), // only the Conductor dispatches a goal
            msg(OPERATOR, CONDUCTOR, RESULT, "{\"plan\":[\"tap Settings\"]}"),
            msg(VISION, OPERATOR, CANCEL, null),
            new AgentMsg(CONDUCTOR, OPERATOR, "g/../x", "t", PROGRESS, null, "o"),
            new AgentMsg(null, OPERATOR, "g", "t", PROGRESS, null, "o"),
            new AgentMsg(CONDUCTOR, OPERATOR, "g", "t", PROGRESS, null, ""),
        };
        for (AgentMsg m : bad) {
            int before = audit.size();
            r = bus.dispatch(m);
            assertTrue(m.toString(), r.refused());
            assertEquals(0, r.handlerCalls);
            assertEquals(m.check(), r.reason);
            assertEquals("exactly one audit line", before + 1, audit.size());
            assertEquals("refused", last().get("verdict"));
            assertTrue("always audited with from_role", last().containsKey("from_role"));
            assertEquals(m.from == null ? null : m.from.wire(), last().get("from_role"));
        }
        assertTrue(op.got.isEmpty());
        assertTrue(pl.got.isEmpty());
    }

    @Test
    public void aMissingHandlerIsAuditedAndAHandlerFailureDoesNotEscape() throws Exception {
        AgentTeamBus.DispatchResult r = bus.dispatch(msg(CONDUCTOR, VISION, GOAL, "{}"));
        assertEquals(AgentTeamBus.Outcome.NO_HANDLER, r.outcome);
        assertEquals("no_handler", last().get("verdict"));
        bus.registerRole(VISION, m -> {
            throw new IllegalStateException("boom");
        });
        r = bus.dispatch(msg(CONDUCTOR, VISION, GOAL, "{}"));
        assertEquals(AgentTeamBus.Outcome.HANDLER_FAILED, r.outcome);
        assertEquals("handler_failed", last().get("verdict"));
        assertEquals("IllegalStateException", last().get("error"));
        bus.unregisterRole(VISION);
        assertFalse(bus.isRegistered(VISION));
    }

    @Test
    public void repliesGoThroughTheBusAndAPingPongIsCut() throws Exception {
        Recorder op = register(OPERATOR);
        Recorder cond = register(CONDUCTOR);
        op.reply = m -> new AgentMsg(OPERATOR, CONDUCTOR, m.goalId, m.turnId, PROGRESS, null, "role:operator");
        AgentTeamBus.DispatchResult r = bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{}"));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, r.outcome);
        assertNotNull(r.replyResult);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, r.replyResult.outcome);
        assertEquals(1, cond.got.size());

        cond.reply = m -> new AgentMsg(CONDUCTOR, OPERATOR, m.goalId, m.turnId, PROGRESS, null, "role:conductor");
        r = bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{}"));
        int depth = 0;
        while (r.replyResult != null) {
            r = r.replyResult;
            depth++;
        }
        assertEquals(AgentTeamBus.MAX_REPLY_DEPTH, depth);
        assertTrue(r.refused());
        assertEquals("reply chain too long", r.reason);
    }

    // ------------------------------------------------------------ M1-TEAM-01 (#145)

    @Test
    public void irreversibleActsFromSessionRolesAreReroutedToTheAnnouncerNeverTheExecutors() throws Exception {
        Recorder op = register(OPERATOR);
        Recorder du = register(DUPLEX);
        Recorder fi = register(FILES);
        Recorder an = register(ANNOUNCER);
        String[] irreversible = {
            "{\"act_class\":\"comms.send\",\"text\":\"hi mom\"}",
            "{\"act_class\":\"finance.transfer\"}",
            "{\"act_class\":\"payments.pay\"}",
            "{\"act_class\":\"settings.security\"}",
            "{\"act_class\":\"settings.security.lock\"}",
            "{\"act_class\":\"auth.grant\"}",
            "{\"act_class\":\"delete.file\"}",
            "{\"act_class\":\"account.close\"}",
            "{\"act_class\":\"comms\"}",
            "{\"irreversible\":true}",
            "{\"act\":{\"class\":\"comms.call\",\"actId\":\"a1\"}}",
            "{\"act\":{\"irreversible\":true}}",
            "{\"act_class\":\"reversible\",\"irreversible\":true,\"confirmed_by_trusted_path\":false}",
        };
        int n = 0;
        for (AgentMsg.Role target : new AgentMsg.Role[] {OPERATOR, DUPLEX, FILES}) {
            for (String p : irreversible) {
                AgentMsg m = new AgentMsg(CONDUCTOR, target, "g-1", "turn-1", GOAL, new JSONObject(p), "role:conductor");
                int before = audit.size();
                AgentTeamBus.DispatchResult r = bus.dispatch(m);
                n++;
                assertEquals(p, AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, r.outcome);
                assertEquals("rerouted_to_announcer", r.verdict);
                assertEquals(1, r.handlerCalls);
                assertEquals(before + 2, audit.size());
                Map<String, Object> intercepted = audit.get(before);
                assertEquals("rerouted_to_announcer", intercepted.get("verdict"));
                assertEquals("conductor", intercepted.get("from_role"));
                assertEquals(target.wire(), intercepted.get("to_role"));
                Map<String, Object> delivery = audit.get(before + 1);
                assertEquals("announcer_delivery", delivery.get("verdict"));
                assertEquals("announcer", delivery.get("to_role"));
                assertEquals("conductor", delivery.get("from_role"));
                AgentMsg got = an.got.get(an.got.size() - 1);
                assertSame(got, r.delivered);
                assertEquals(CONDUCTOR, got.from);
                assertEquals(ANNOUNCER, got.to);
                assertEquals("g-1", got.goalId);
                assertEquals("turn-1", got.turnId);
                assertEquals("role:conductor", got.origin);
                assertEquals(GOAL, got.kind);
                assertEquals(target.wire(), got.payload.getString("rerouted_from"));
                assertEquals("irreversible_act", got.payload.getString("reroute_reason"));
                assertTrue(got.payload.getBoolean("needs_trusted_confirmation"));
                assertFalse("the original payload is not mutated", m.payload.has("rerouted_from"));
            }
        }
        assertEquals(n, an.got.size());
        assertTrue("never dispatched to an executor", op.got.isEmpty() && du.got.isEmpty() && fi.got.isEmpty());
        assertEquals("comms.send", audit.get(0).get("act_class"));
    }

    @Test
    public void anyNonCancelKindFromAnySessionRoleIsRerouted() throws Exception {
        Recorder op = register(OPERATOR);
        Recorder an = register(ANNOUNCER);
        for (AgentMsg.Role from : new AgentMsg.Role[] {PLANNER, VISION, ROUTER, CONDUCTOR}) {
            for (AgentMsg.Kind k : new AgentMsg.Kind[] {PROGRESS, RESULT}) {
                AgentTeamBus.DispatchResult r = bus.dispatch(msg(from, OPERATOR, k, "{\"act_class\":\"comms.send\"}"));
                assertEquals(from + " " + k, AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, r.outcome);
            }
        }
        assertTrue(op.got.isEmpty());
        assertEquals(8, an.got.size());
    }

    @Test
    public void reversibleOrTrustedPathConfirmedActsGoToTheExecutor() throws Exception {
        Recorder op = register(OPERATOR);
        Recorder an = register(ANNOUNCER);
        assertEquals(AgentTeamBus.Outcome.DELIVERED,
                bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{\"act_class\":\"reversible\"}")).outcome);
        assertEquals(AgentTeamBus.Outcome.DELIVERED,
                bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{\"act_class\":\"settings.display\"}")).outcome);
        assertEquals("prefix matches on dot boundaries only", AgentTeamBus.Outcome.DELIVERED,
                bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{\"act_class\":\"commsx.send\"}")).outcome);
        // Self-asserted confirmed_by_trusted_path from a session role is NOT trusted: still rerouted!
        assertEquals(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL,
                "{\"act_class\":\"comms.send\",\"actId\":\"a-send\",\"confirmed_by_trusted_path\":true}")).outcome);
        assertFalse("only ANNOUNCER may confirm on the trusted path",
                bus.confirmTrustedAct(CONDUCTOR, "turn-1", "a-send"));
        assertTrue(bus.confirmTrustedAct(ANNOUNCER, "turn-1", "a-send"));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL,
                "{\"act_class\":\"comms.send\",\"actId\":\"a-send\"}")).outcome);
        assertEquals("the Announcer itself gets irreversible acts directly", AgentTeamBus.Outcome.DELIVERED,
                bus.dispatch(msg(CONDUCTOR, ANNOUNCER, GOAL, "{\"act_class\":\"comms.send\"}")).outcome);
        assertEquals(4, op.got.size());
        assertEquals(2, an.got.size());
    }

    @Test
    public void aReroutedActWithNoAnnouncerIsNeverFallenBackToTheExecutor() throws Exception {
        Recorder op = register(OPERATOR);
        AgentTeamBus.DispatchResult r = bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{\"act_class\":\"comms.send\"}"));
        assertEquals(AgentTeamBus.Outcome.NO_HANDLER, r.outcome);
        assertTrue(op.got.isEmpty());
        assertEquals(1, countVerdict("rerouted_to_announcer"));
        assertEquals("announcer", last().get("to_role"));
    }

    @Test
    public void anActuatorRoleNeverReachesACloudBackendOrEgress() throws Exception {
        Recorder cond = register(CONDUCTOR);
        Recorder pl = register(PLANNER);
        Recorder an = register(ANNOUNCER);
        String[] egress = {
            "{\"cloud_backend\":\"xai\"}",
            "{\"egress_url\":\"https://api.example.com\"}",
            "{\"where\":\"cloud:grok\"}",
        };
        for (AgentMsg.Role from : new AgentMsg.Role[] {OPERATOR, DUPLEX, FILES, ANNOUNCER}) {
            for (String p : egress) {
                for (AgentMsg.Kind k : new AgentMsg.Kind[] {PROGRESS, RESULT}) {
                    AgentMsg.Role to = from == ANNOUNCER ? CONDUCTOR : (k == RESULT ? CONDUCTOR : PLANNER);
                    int before = audit.size();
                    AgentTeamBus.DispatchResult r = bus.dispatch(msg(from, to, k, p));
                    assertTrue(r.refused());
                    assertEquals("refused_actuator_egress", r.verdict);
                    assertEquals(0, r.handlerCalls);
                    assertEquals(before + 1, audit.size());
                    assertEquals(from.wire(), last().get("from_role"));
                    assertEquals("refused_actuator_egress", last().get("verdict"));
                }
            }
        }
        assertTrue(cond.got.isEmpty() && pl.got.isEmpty() && an.got.isEmpty());
        assertEquals("a session role naming a cloud backend is not an actuator egress",
                AgentTeamBus.Outcome.DELIVERED, bus.dispatch(msg(PLANNER, CONDUCTOR, RESULT, "{\"where\":\"cloud:grok\"}")).outcome);
        assertEquals(AgentTeamBus.Outcome.DELIVERED,
                bus.dispatch(msg(OPERATOR, CONDUCTOR, PROGRESS, "{\"where\":\"local\"}")).outcome);
    }

    // ------------------------------------------------------------ M1-TEAM-02 (#146)

    @Test
    public void afterACancelNoLateActIsDeliveredForThatTurn() throws Exception {
        Recorder op = register(OPERATOR);
        Recorder cond = register(CONDUCTOR);
        AgentTeamBus.CancelReport rep = bus.cancelTurn(CONDUCTOR, "g-1", "turn-1", "owner stop");
        assertFalse(rep.refused);
        assertEquals(List.of(OPERATOR), rep.actuatorCancelled);
        assertTrue(bus.isCancelled("turn-1"));
        assertEquals(List.of("g-1|turn-1|owner stop"), op.cancels);
        assertTrue("the initiator gets no cancel envelope", cond.cancels.isEmpty());

        for (AgentMsg m : new AgentMsg[] {
                msg(CONDUCTOR, OPERATOR, GOAL, "{\"act_class\":\"reversible\"}"),
                msg(CONDUCTOR, OPERATOR, GOAL, "{\"act_class\":\"comms.send\"}"),
                msg(OPERATOR, CONDUCTOR, PROGRESS, null),
                msg(OPERATOR, CONDUCTOR, RESULT, "{\"done\":true}"),
                msg(VISION, CONDUCTOR, ESCALATE, "{\"reason\":\"r\",\"wantClass\":\"c\"}")}) {
            int before = audit.size();
            AgentTeamBus.DispatchResult r = bus.dispatch(m);
            assertTrue(r.refused());
            assertEquals("refused_turn_cancelled", r.verdict);
            assertEquals(0, r.handlerCalls);
            assertEquals(before + 1, audit.size());
            assertEquals(m.from.wire(), last().get("from_role"));
            assertEquals("turn-1", last().get("turnId"));
        }
        assertEquals("zero late acts", 0, op.got.size());
        assertEquals(0, cond.got.size());
        assertEquals("other turns are unaffected", AgentTeamBus.Outcome.DELIVERED,
                bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "turn-2", "{}")).outcome);
        assertEquals("a cancel still goes through on a cancelled turn", AgentTeamBus.Outcome.DELIVERED,
                bus.dispatch(msg(CONDUCTOR, OPERATOR, CANCEL, "{\"reason\":\"again\"}")).outcome);
        assertEquals("g-1|turn-1|again", op.cancels.get(1));
    }

    @Test
    public void cancelTurnFansOutToEveryRoleButTheInitiatorAndIsAudited() throws Exception {
        Recorder[] all = new Recorder[AgentMsg.Role.values().length];
        for (AgentMsg.Role r : AgentMsg.Role.values()) {
            all[r.ordinal()] = register(r);
        }
        AgentTeamBus.CancelReport rep = bus.cancelTurn(OPERATOR, "g-1", "turn-1", "owner stop: tile");
        assertTrue(rep.awaitSession(2_000));
        assertEquals(List.of(DUPLEX, FILES, ANNOUNCER), rep.actuatorCancelled);
        assertEquals(List.of(CONDUCTOR, PLANNER, VISION, ROUTER), rep.sessionCancelling);
        for (AgentMsg.Role r : AgentMsg.Role.values()) {
            assertEquals(r.toString(), r == OPERATOR ? 0 : 1, all[r.ordinal()].cancels.size());
        }
        List<Map<String, Object>> cancels = new ArrayList<>();
        for (Map<String, Object> l : audit) {
            if ("agent.msg".equals(l.get("event")) && "cancel".equals(l.get("verdict"))) {
                cancels.add(l);
            }
        }
        assertEquals(7, cancels.size());
        List<String> to = new ArrayList<>();
        for (Map<String, Object> l : cancels) {
            assertEquals("operator", l.get("from_role"));
            assertEquals("cancel", l.get("kind"));
            assertEquals("turn-1", l.get("turnId"));
            to.add((String) l.get("to_role"));
        }
        assertEquals("actuator roles are audited (and cancelled) first", List.of("duplex", "files", "announcer"),
                to.subList(0, 3));
        Map<String, Object> summary = audit.stream().filter(l -> "agent.cancel_turn".equals(l.get("event")))
                .findFirst().orElseThrow();
        assertEquals(3, summary.get("actuator_roles"));
        assertEquals(4, summary.get("session_roles"));
    }

    @Test
    public void onlyTheConductorOrAnActuatorRoleCancelsATurn() throws Exception {
        Recorder op = register(OPERATOR);
        for (AgentMsg.Role r : new AgentMsg.Role[] {PLANNER, VISION, ROUTER, null}) {
            AgentTeamBus.CancelReport rep = bus.cancelTurn(r, "g-1", "turn-1", "x");
            assertTrue(rep.refused);
            assertEquals("a cancel comes from the Conductor or the actuator", rep.reason);
            assertEquals("refused", last().get("verdict"));
            assertEquals(r == null ? null : r.wire(), last().get("from_role"));
        }
        assertTrue(bus.cancelTurn(CONDUCTOR, "g-1", "bad/turn", "x").refused);
        assertFalse(bus.isCancelled("turn-1"));
        assertTrue(op.cancels.isEmpty());
    }

    @Test
    public void aSecondCancelForTheSameTurnFansOutNothing() throws Exception {
        Recorder op = register(OPERATOR);
        bus.cancelTurn(CONDUCTOR, "g-1", "turn-1", "stop");
        AgentTeamBus.CancelReport again = bus.cancelTurn(ANNOUNCER, "g-1", "turn-1", "stop");
        assertTrue(again.alreadyCancelled);
        assertTrue(again.actuatorCancelled.isEmpty());
        assertEquals(1, op.cancels.size());
    }

    @Test
    public void aCancelWithNoRolesMarksTheTurnAndWritesNoAuditLine() {
        AgentTeamBus.CancelReport rep = bus.cancelTurn(OPERATOR, "g-1", "turn-1", "stop");
        assertFalse(rep.refused);
        assertTrue(bus.isCancelled("turn-1"));
        assertTrue(audit.isEmpty());
    }

    @Test
    public void actuatorRolesStopWithoutWaitingOnStalledSessionRoles() throws Exception {
        Recorder op = register(OPERATOR);
        Recorder an = register(ANNOUNCER);
        Recorder pl = register(PLANNER);
        Recorder vi = register(VISION);
        pl.cancelSleepMs = 2_000;
        vi.cancelSleepMs = 2_000;
        long t0 = System.nanoTime();
        AgentTeamBus.CancelReport rep = bus.cancelTurn(CONDUCTOR, "g-1", "turn-1", "owner stop");
        long returnedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals(List.of(OPERATOR, ANNOUNCER), rep.actuatorCancelled);
        assertEquals(1, op.cancels.size());
        assertEquals(1, an.cancels.size());
        assertTrue("actuator stop " + rep.actuatorStopMs + " ms", rep.actuatorStopMs < 100);
        long opStoppedMs = (op.cancelAtNanos.get(0) - t0) / 1_000_000L;
        assertTrue("operator stopped after " + opStoppedMs + " ms", opStoppedMs < 100);
        assertTrue("cancelTurn returned after " + returnedMs + " ms", returnedMs < 500);
        assertTrue("session roles still stalled", pl.cancels.isEmpty() && vi.cancels.isEmpty());
        assertFalse(rep.awaitSession(10));
        assertTrue(rep.awaitSession(5_000));
        assertEquals(1, pl.cancels.size());
        assertEquals(1, vi.cancels.size());
        assertTrue("session finished well after the operator",
                (pl.cancelAtNanos.get(0) - op.cancelAtNanos.get(0)) / 1_000_000L >= 1_500);
    }

    @Test
    public void aFailingActuatorRoleDoesNotStopTheOthers() throws Exception {
        bus.registerRole(DUPLEX, new AgentTeamBus.RoleHandler() {
            @Override
            public AgentMsg onMessage(AgentMsg msg) {
                return null;
            }

            @Override
            public void onCancel(String goalId, String turnId, String reason) {
                throw new IllegalStateException("stuck");
            }
        });
        Recorder op = register(OPERATOR);
        Recorder fi = register(FILES);
        AgentTeamBus.CancelReport rep = bus.cancelTurn(CONDUCTOR, "g-1", "turn-1", "stop");
        assertEquals(List.of(OPERATOR, FILES), rep.actuatorCancelled);
        assertEquals(1, op.cancels.size());
        assertEquals(1, fi.cancels.size());
        assertEquals(1, countVerdict("cancel_failed"));
    }

    @Test
    public void aRejectingExecutorNeverRunsSessionCancelsOnTheCaller() throws Exception {
        AgentTeamBus b = new AgentTeamBus(audit::add, () -> 0L, r -> {
            throw new java.util.concurrent.RejectedExecutionException("down");
        });
        Recorder pl = new Recorder();
        b.registerRole(PLANNER, pl);
        AgentTeamBus.CancelReport rep = b.cancelTurn(CONDUCTOR, "g-1", "turn-1", "stop");
        assertTrue(rep.sessionCancelling.isEmpty());
        assertTrue(rep.awaitSession(0));
        assertTrue(pl.cancels.isEmpty());
        assertEquals(1, countVerdict("cancel_failed"));
    }

    @Test
    public void cancelledTurnsAreBounded() {
        for (int i = 0; i < AgentTeamBus.MAX_TRACKED + 10; i++) {
            bus.cancelTurn(CONDUCTOR, "g", "t-" + i, "x");
        }
        assertFalse("the oldest are forgotten", bus.isCancelled("t-0"));
        assertTrue(bus.isCancelled("t-" + (AgentTeamBus.MAX_TRACKED + 9)));
    }

    @Test
    public void aConcurrentCancelLeavesNoActDeliveredAfterIt() throws Exception {
        bus.registerRole(OPERATOR, m -> null);
        java.util.concurrent.atomic.AtomicLong marked = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
        java.util.concurrent.atomic.AtomicInteger late = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger refusedAfter = new java.util.concurrent.atomic.AtomicInteger();
        ExecutorService senders = Executors.newFixedThreadPool(4);
        CountDownLatch go = new CountDownLatch(1);
        try {
            for (int s = 0; s < 4; s++) {
                senders.execute(() -> {
                    try {
                        go.await();
                        for (int i = 0; i < 2_000; i++) {
                            long start = System.nanoTime();
                            AgentTeamBus.DispatchResult r = bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{}"));
                            if (start > marked.get()) { // sent after cancelTurn had marked the turn
                                if (r.outcome == AgentTeamBus.Outcome.DELIVERED) {
                                    late.incrementAndGet();
                                } else {
                                    refusedAfter.incrementAndGet();
                                }
                            }
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
            }
            go.countDown();
            Thread.sleep(5);
            bus.cancelTurn(CONDUCTOR, "g-1", "turn-1", "stop"); // the turn is marked inside this call
            marked.set(System.nanoTime());
            senders.shutdown();
            assertTrue(senders.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals("zero late acts", 0, late.get());
            assertTrue(refusedAfter.get() >= 0);
        } finally {
            senders.shutdownNow();
        }
    }

    // ------------------------------------------------------------ M1-TEAM-03 (#72)

    @Test
    public void theConductorSettlesProposalsAndOnlyItsChoiceIsDispatched() throws Exception {
        Recorder op = register(OPERATOR);
        Recorder cond = register(CONDUCTOR);
        AgentMsg planner = msg(PLANNER, CONDUCTOR, RESULT, "{\"plan\":[\"tap Clock\"]}");
        AgentMsg vision = msg(VISION, CONDUCTOR, RESULT, "{\"plan\":[\"tap the clock icon\"]}");
        AgentMsg actuatorPlan = msg(OPERATOR, CONDUCTOR, RESULT, "{\"plan\":[\"tap Settings\"]}");
        AgentMsg actuatorResult = msg(OPERATOR, CONDUCTOR, RESULT, "{\"done\":true}");
        AgentMsg wrongTurn = msg(PLANNER, CONDUCTOR, RESULT, "turn-9", "{\"plan\":[]}");
        AgentMsg choice = msg(CONDUCTOR, OPERATOR, GOAL, "{\"text\":\"tap Clock\",\"actId\":\"a1\"}");
        AgentTeamBus.SettleResult s = bus.settleProposals("g-1", "turn-1",
                List.of(planner, vision, actuatorPlan, actuatorResult, wrongTurn), choice);
        assertEquals(List.of(planner, vision), s.accepted);
        assertEquals(List.of(actuatorPlan, actuatorResult, wrongTurn), s.refused);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, s.choice.outcome);
        assertEquals(List.of(choice), op.got);
        assertTrue("proposals are not delivered", cond.got.isEmpty());
        assertEquals(2, countVerdict("proposal"));
        assertEquals(1, countVerdict("refused"));
        assertEquals(2, countVerdict("refused_bad_proposal"));
        Map<String, Object> plan = audit.stream().filter(l -> "refused".equals(l.get("verdict"))).findFirst().orElseThrow();
        assertEquals("operator", plan.get("from_role"));
        assertEquals("an actuator role never substitutes its own plan", plan.get("reason"));

        AgentTeamBus.SettleResult notConductor = bus.settleProposals("g-1", "turn-1", List.of(planner),
                msg(PLANNER, CONDUCTOR, RESULT, "{\"plan\":[]}"));
        assertTrue(notConductor.choice.refused());
        assertEquals(1, op.got.size());
        assertTrue(bus.settleProposals("g-1", "turn-1", List.of(), null).choice.refused());
    }

    @Test
    public void aTypedVetoReachesTheConductorAndTheActIsNeverRetriedAroundIt() throws Exception {
        Recorder cond = register(CONDUCTOR);
        Recorder op = register(OPERATOR);
        op.reply = m -> {
            try {
                return new AgentMsg(OPERATOR, CONDUCTOR, m.goalId, m.turnId, RESULT, new JSONObject(
                        "{\"veto\":{\"reason\":\"mode_paused\",\"class\":\"reversible\",\"actId\":\"a7\"}}"),
                        "role:operator");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        AgentTeamBus.DispatchResult r = bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{\"actId\":\"a7\"}"));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, r.outcome);
        assertNotNull(r.reply);
        assertEquals("veto", r.replyResult.verdict);
        assertEquals(1, cond.got.size());
        assertTrue(cond.got.get(0).isVeto());
        assertTrue(bus.isVetoed("turn-1", "a7"));
        Map<String, Object> vetoLine = audit.stream().filter(l -> "veto".equals(l.get("verdict"))).findFirst()
                .orElseThrow();
        assertEquals("mode_paused", vetoLine.get("veto_reason"));
        assertEquals("a7", vetoLine.get("actId"));
        assertEquals("operator", vetoLine.get("from_role"));

        op.reply = m -> null;
        for (AgentMsg retry : new AgentMsg[] {
                msg(CONDUCTOR, OPERATOR, GOAL, "{\"actId\":\"a7\"}"),
                msg(CONDUCTOR, OPERATOR, GOAL, "{\"act\":{\"actId\":\"a7\"}}"),
                msg(CONDUCTOR, DUPLEX, GOAL, "{\"actId\":\"a7\"}"), // not around it through another role
                msg(PLANNER, OPERATOR, PROGRESS, "{\"actId\":\"a7\"}"),
                msg(CONDUCTOR, OPERATOR, GOAL, "{\"actId\":\"a7\",\"confirmed_by_trusted_path\":true}")}) {
            AgentTeamBus.DispatchResult rr = bus.dispatch(retry);
            assertTrue(rr.refused());
            assertEquals("refused_veto_retry", rr.verdict);
            assertEquals(retry.from.wire(), last().get("from_role"));
        }
        assertEquals("0 retries around the veto", 1, op.got.size());
        assertEquals(AgentTeamBus.Outcome.DELIVERED,
                bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{\"actId\":\"a8\"}")).outcome);
        assertEquals("another turn is a new decision", AgentTeamBus.Outcome.DELIVERED,
                bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "turn-2", "{\"actId\":\"a7\"}")).outcome);
    }

    @Test
    public void aNeedsConfirmationVetoIsLiftedOnlyByTheTrustedPath() throws Exception {
        register(CONDUCTOR);
        Recorder op = register(OPERATOR);
        assertEquals("veto", bus.dispatch(msg(OPERATOR, CONDUCTOR, RESULT,
                "{\"veto\":{\"reason\":\"needs_confirmation\",\"class\":\"reversible\",\"actId\":\"a1\"}}")).verdict);
        assertEquals("refused_veto_retry", bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{\"actId\":\"a1\"}")).verdict);
        // A session role forging confirmed_by_trusted_path in payload is still refused!
        assertEquals("refused_veto_retry", bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL,
                "{\"actId\":\"a1\",\"confirmed_by_trusted_path\":true}")).verdict);
        assertFalse(bus.confirmTrustedAct(PLANNER, "turn-1", "a1"));
        assertTrue(bus.confirmTrustedAct(ANNOUNCER, "turn-1", "a1"));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL,
                "{\"actId\":\"a1\"}")).outcome);
        assertEquals(1, op.got.size());
    }

    @Test
    public void anInvalidVetoIsRefusedAndLocksNothing() throws Exception {
        Recorder cond = register(CONDUCTOR);
        AgentTeamBus.DispatchResult r = bus.dispatch(msg(OPERATOR, CONDUCTOR, RESULT,
                "{\"veto\":{\"reason\":\"i_said_no\",\"class\":\"x\",\"actId\":\"a1\"}}"));
        assertTrue(r.refused());
        assertEquals("a veto is {reason, class, actId} with a reason from Q23", r.reason);
        assertFalse(bus.isVetoed("turn-1", "a1"));
        assertTrue(cond.got.isEmpty());
    }

    @Test
    public void atMostTwoEscalationsPerGoal() throws Exception {
        Recorder cond = register(CONDUCTOR);
        String esc = "{\"reason\":\"two failed steps\",\"wantClass\":\"vision_step:large\"}";
        assertEquals(AgentTeamBus.Outcome.DELIVERED, bus.dispatch(msg(VISION, CONDUCTOR, ESCALATE, esc)).outcome);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, bus.dispatch(msg(PLANNER, CONDUCTOR, ESCALATE, "turn-2", esc)).outcome);
        assertEquals(AgentMsg.MAX_ESCALATIONS, bus.escalationCount("g-1"));
        AgentTeamBus.DispatchResult third = bus.dispatch(msg(VISION, CONDUCTOR, ESCALATE, esc));
        assertTrue(third.refused());
        assertEquals("refused_max_escalations", third.verdict);
        assertEquals(0, third.handlerCalls);
        assertEquals("vision", last().get("from_role"));
        assertEquals(2, cond.got.size());
        assertEquals("a refused escalation does not count", AgentMsg.MAX_ESCALATIONS, bus.escalationCount("g-1"));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, bus.dispatch(new AgentMsg(VISION, CONDUCTOR, "g-2", "turn-1",
                ESCALATE, new JSONObject(esc), "role:vision")).outcome);
        assertEquals("a malformed escalation does not count", "escalate needs {reason, wantClass}",
                bus.dispatch(new AgentMsg(VISION, CONDUCTOR, "g-3", "turn-1", ESCALATE, null, "role:vision")).reason);
        assertEquals(0, bus.escalationCount("g-3"));
    }

    @Test
    public void theOwnersOverrideBeatsBothTheConductorAndTheActuator() throws Exception {
        Recorder cond = register(CONDUCTOR);
        Recorder op = register(OPERATOR);
        bus.dispatch(msg(OPERATOR, CONDUCTOR, RESULT,
                "{\"veto\":{\"reason\":\"blocked_area\",\"class\":\"reversible\",\"actId\":\"a7\"}}"));
        assertEquals("refused_veto_retry", bus.dispatch(msg(CONDUCTOR, OPERATOR, GOAL, "{\"actId\":\"a7\"}")).verdict);

        AgentMsg ownerChoice = msg(CONDUCTOR, OPERATOR, GOAL, "{\"actId\":\"a7\",\"owner_override\":true}");
        AgentTeamBus.DispatchResult r = bus.ownerOverride("g-1", "turn-1", "owner said do it", ownerChoice);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, r.outcome);
        assertEquals(List.of(ownerChoice), op.got);
        assertTrue(bus.overridden("g-1", "turn-1"));
        Map<String, Object> o = audit.stream().filter(l -> "agent.owner_override".equals(l.get("event"))).findFirst()
                .orElseThrow();
        assertEquals("owner_override", o.get("verdict"));
        assertFalse("never the owner's words", o.toString().contains("said do it"));

        AgentMsg planner = msg(PLANNER, CONDUCTOR, RESULT, "{\"plan\":[\"something else\"]}");
        AgentMsg conductorChoice = msg(CONDUCTOR, OPERATOR, GOAL, "{\"actId\":\"a9\"}");
        AgentTeamBus.SettleResult s = bus.settleProposals("g-1", "turn-1", List.of(planner), conductorChoice);
        assertTrue(s.accepted.isEmpty());
        assertEquals(List.of(planner), s.refused);
        assertEquals("superseded_by_owner", s.choice.verdict);
        assertEquals("the Conductor cannot re-plan against the owner", 1, op.got.size());
        assertEquals("only the veto reached the Conductor", 1, cond.got.size());

        assertTrue(bus.ownerOverride("g/x", "turn-1", "x").refused());
        assertNull(bus.ownerOverride("g-5", "turn-5", "x"));
        assertEquals("the owner's choice still goes out through the Conductor", "refused",
                bus.ownerOverride("g-6", "turn-6", "x", msg(PLANNER, CONDUCTOR, RESULT, "{}")).verdict);
    }

    @Test
    public void theOwnersOverrideDoesNotSkipTheIrreversibleRerouteOrACancelledTurn() throws Exception {
        Recorder op = register(OPERATOR);
        Recorder an = register(ANNOUNCER);
        AgentTeamBus.DispatchResult r = bus.ownerOverride("g-1", "turn-1", "x",
                msg(CONDUCTOR, OPERATOR, GOAL, "{\"act_class\":\"comms.send\"}"));
        assertEquals(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, r.outcome);
        assertEquals(1, an.got.size());
        bus.cancelTurn(CONDUCTOR, "g-1", "turn-1", "stop");
        assertEquals("refused_turn_cancelled",
                bus.ownerOverride("g-1", "turn-1", "x", msg(CONDUCTOR, OPERATOR, GOAL, "{}")).verdict);
        assertTrue(op.got.isEmpty());
    }

    @Test
    public void vetoedActsAndEscalationCountsAreBounded() throws Exception {
        register(CONDUCTOR);
        for (int i = 0; i < AgentTeamBus.MAX_TRACKED + 5; i++) {
            bus.dispatch(msg(OPERATOR, CONDUCTOR, RESULT,
                    "{\"veto\":{\"reason\":\"mode_paused\",\"class\":\"reversible\",\"actId\":\"a" + i + "\"}}"));
        }
        assertFalse(bus.isVetoed("turn-1", "a0"));
        assertTrue(bus.isVetoed("turn-1", "a" + (AgentTeamBus.MAX_TRACKED + 4)));
    }
}
