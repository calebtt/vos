package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.OfflineRecognizer.Hypothesis;
import com.vos.actuator.OfflineRecognizer.Recognition;
import com.vos.actuator.TrustedConfirmationBridge.Decision;
import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentTeamBus;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

/** Wave 10A: the spoken trusted-path "yes" ({@link OfflineGrammar#confirm}) wired to the Announcer. */
public class TrustedConfirmationBridgeTest {
    private static final String TURN = "t-10a";
    private static final String GOAL = "g-10a";

    private static final class FakeBridge implements ActuatorTeamWiring.UiExecutor {
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());

        @Override
        public String execute(String turnId, String actionJson, String scopeJson) {
            calls.add(actionJson);
            return "{\"status\":\"VERIFIED\",\"actId\":\"TAP:e1\",\"detail\":\"sent\"}";
        }
    }

    private final List<Map<String, Object>> audit = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> confirmAudit = Collections.synchronizedList(new ArrayList<>());
    private final List<AgentMsg> conductorInbox = Collections.synchronizedList(new ArrayList<>());
    private ActuatorTeamRuntime rt;
    private FakeBridge executor;
    private ActuatorTeamWiring wiring;
    private TrustedConfirmationBridge confirm;

    @Before
    public void setUp() {
        rt = new ActuatorTeamRuntime(audit::add, () -> 0L, Runnable::run);
        executor = new FakeBridge();
        wiring = ActuatorTeamWiring.install(rt, executor, audit::add);
        rt.bus().registerRole(AgentMsg.Role.CONDUCTOR, msg -> {
            conductorInbox.add(msg);
            return null;
        });
        confirm = new TrustedConfirmationBridge(wiring, confirmAudit::add);
    }

    private static AgentMsg sendGoal(String actId) throws Exception {
        JSONObject p = new JSONObject()
                .put("actId", actId)
                .put("act_class", "comms.send")
                .put("ui_action", new JSONObject().put("action", "tap").put("id", "e1"))
                .put("scope", new JSONObject().put("apps", new JSONArray().put("org.thoughtcrime.securesms")));
        return new AgentMsg(AgentMsg.Role.CONDUCTOR, AgentMsg.Role.OPERATOR, GOAL, TURN, AgentMsg.Kind.GOAL, p,
                "role:conductor");
    }

    /** Delivers an irreversible comms.send and asserts it was held by the Announcer. */
    private void reroute(String actId) throws Exception {
        AgentTeamBus.DispatchResult d = rt.deliver(sendGoal(actId));
        assertEquals(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, d.outcome);
        assertNotNull(wiring.pending(TURN, actId));
    }

    private static Recognition fin(String text, double conf) {
        return new Recognition(List.of(new Hypothesis(text, conf)), true);
    }

    private static Recognition partial(String text, double conf) {
        return new Recognition(List.of(new Hypothesis(text, conf)), false);
    }

    private void assertOperatorStillBlocked(String actId) throws Exception {
        assertFalse(rt.bus().isTrustedConfirmed(TURN, actId));
        AgentTeamBus.DispatchResult again = rt.deliver(sendGoal(actId));
        assertEquals(AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER, again.outcome);
        assertEquals(0, executor.calls.size());
    }

    private List<Map<String, Object>> events(String event) {
        synchronized (confirmAudit) {
            return confirmAudit.stream().filter(l -> event.equals(l.get("event"))).toList();
        }
    }

    // ---------------------------------------------------------------- end to end

    @Test
    public void strictYesUnlocksOperatorEndToEnd() throws Exception {
        reroute("send-1");
        assertEquals(0, executor.calls.size());

        assertTrue(confirm.openWindow(TURN, "send-1"));
        assertTrue(confirm.isOpen());
        assertEquals("send-1", confirm.active().actId);
        Map<String, Object> opened = events("trusted_confirm.opened").get(0);
        assertEquals(TURN, opened.get("turnId"));
        assertEquals("send-1", opened.get("actId"));
        assertEquals("comms.send", opened.get("act_class"));

        assertEquals(Decision.KEEP_LISTENING, confirm.onRecognition(partial("ye", 0.6)));
        assertTrue(confirm.isOpen());
        assertFalse(rt.bus().isTrustedConfirmed(TURN, "send-1"));

        assertEquals(Decision.CONFIRMED, confirm.onRecognition(fin("yes", 0.95)));
        assertFalse(confirm.isOpen());
        assertNull(confirm.active());
        assertTrue(rt.bus().isTrustedConfirmed(TURN, "send-1"));
        assertNull(wiring.pending(TURN, "send-1"));
        assertEquals("confirmed", events("trusted_confirm.decided").get(0).get("verdict"));

        AgentTeamBus.DispatchResult go = rt.deliver(sendGoal("send-1"));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, go.outcome);
        assertEquals(AgentMsg.Role.OPERATOR, go.delivered.to);
        assertEquals(1, executor.calls.size());
        assertEquals("VERIFIED", conductorInbox.get(conductorInbox.size() - 1).payload.getString("status"));
    }

    // ---------------------------------------------------------------- declines

    @Test
    public void everythingButAStrictYesDeclinesAndKeepsOperatorBlocked() throws Exception {
        List<Recognition> notYes = List.of(
                fin("yeah", 0.99),
                fin("yes please", 0.99),
                fin("yes?", 0.99),
                fin("yes", 0.85),
                new Recognition(List.of(new Hypothesis("yes", 0.97), new Hypothesis("no", 0.4)), true),
                partial("stop", 0.6),
                fin("no", 0.99),
                fin("no yes", 0.99),
                new Recognition(List.of(), true));
        int i = 0;
        for (Recognition r : notYes) {
            String actId = "send-d" + i++;
            reroute(actId);
            assertTrue(confirm.openWindow(TURN, actId));
            assertEquals("case " + r, Decision.DECLINED, confirm.onRecognition(r));
            assertFalse(confirm.isOpen());
            assertNull("declineByOwner dropped the pending act", wiring.pending(TURN, actId));
            assertOperatorStillBlocked(actId);
        }
        List<Map<String, Object>> decided = events("trusted_confirm.decided");
        assertEquals(notYes.size(), decided.size());
        for (Map<String, Object> line : decided) {
            assertEquals("declined", line.get("verdict"));
        }
        long announcerDeclines;
        synchronized (audit) {
            announcerDeclines = audit.stream().filter(l -> "announcer.declined".equals(l.get("event"))
                    && "declined".equals(l.get("verdict"))).count();
        }
        assertEquals(notYes.size(), announcerDeclines);
    }

    @Test
    public void timeoutDeclinesNeverConfirms() throws Exception {
        reroute("send-t");
        assertTrue(confirm.openWindow(TURN, "send-t"));
        assertEquals(Decision.KEEP_LISTENING, confirm.onRecognition(partial("ye", 0.9)));
        assertEquals(Decision.DECLINED, confirm.onTimeout());
        assertFalse(confirm.isOpen());
        assertOperatorStillBlocked("send-t");
    }

    // ---------------------------------------------------------------- late results

    @Test
    public void lateYesAfterTimeoutIsIgnored() throws Exception {
        reroute("send-l1");
        assertTrue(confirm.openWindow(TURN, "send-l1"));
        assertEquals(Decision.DECLINED, confirm.onTimeout());
        // The engine's stop() delivers one last final: it must not count.
        assertEquals(Decision.IGNORED, confirm.onRecognition(fin("yes", 0.99)));
        assertEquals(Decision.IGNORED, confirm.onTimeout());
        assertFalse(rt.bus().isTrustedConfirmed(TURN, "send-l1"));
        assertEquals(1, events("trusted_confirm.decided").size());
        assertOperatorStillBlocked("send-l1");
    }

    @Test
    public void lateYesAfterStopIsIgnoredAndWithoutWindowNothingConfirms() throws Exception {
        reroute("send-l2");
        assertEquals("no window yet", Decision.IGNORED, confirm.onRecognition(fin("yes", 0.99)));
        assertNotNull("an unopened window never touches the pending act", wiring.pending(TURN, "send-l2"));

        assertTrue(confirm.openWindow(TURN, "send-l2"));
        assertEquals(Decision.DECLINED, confirm.onRecognition(partial("stop", 0.7)));
        assertEquals(Decision.IGNORED, confirm.onRecognition(fin("yes", 0.99)));
        assertFalse(rt.bus().isTrustedConfirmed(TURN, "send-l2"));
        assertOperatorStillBlocked("send-l2");
    }

    // ---------------------------------------------------------------- window rules

    @Test
    public void secondWindowIsRefusedWhileOneIsOpen() throws Exception {
        reroute("send-a");
        reroute("send-b");
        assertTrue(confirm.openWindow(TURN, "send-a"));
        assertFalse(confirm.openWindow(TURN, "send-b"));
        assertFalse("re-opening the same act is refused too", confirm.openWindow(TURN, "send-a"));
        assertEquals("send-a", confirm.active().actId);
        assertEquals("window_busy", events("trusted_confirm.refused").get(0).get("verdict"));

        // The "yes" goes to the announced act only.
        assertEquals(Decision.CONFIRMED, confirm.onRecognition(fin("yes", 0.95)));
        assertTrue(rt.bus().isTrustedConfirmed(TURN, "send-a"));
        assertFalse(rt.bus().isTrustedConfirmed(TURN, "send-b"));
        assertNotNull(wiring.pending(TURN, "send-b"));

        // Once closed, the next act can get its own window.
        assertTrue(confirm.openWindow(TURN, "send-b"));
    }

    @Test
    public void windowNeedsAPendingAct() {
        assertFalse(confirm.openWindow(TURN, "nothing-here"));
        assertFalse(confirm.openWindow(null, "x"));
        assertFalse(confirm.openWindow(TURN, null));
        assertFalse(confirm.isOpen());
        assertEquals(3, events("trusted_confirm.refused").size());
        assertTrue(events("trusted_confirm.opened").isEmpty());
    }

    @Test
    public void concurrentOpenWindowGrantsExactlyOne() throws Exception {
        int n = 16;
        for (int i = 0; i < n; i++) {
            reroute("send-c" + i);
        }
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String actId = "send-c" + i;
            results.add(pool.submit(() -> {
                go.await();
                return confirm.openWindow(TURN, actId);
            }));
        }
        go.countDown();
        int opened = 0;
        for (Future<Boolean> f : results) {
            if (f.get(5, TimeUnit.SECONDS)) {
                opened++;
            }
        }
        pool.shutdownNow();
        assertEquals(1, opened);
    }

    @Test
    public void concurrentYesConfirmsAtMostOnce() throws Exception {
        reroute("send-r");
        assertTrue(confirm.openWindow(TURN, "send-r"));
        int n = 16;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Decision>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            results.add(pool.submit(() -> {
                go.await();
                return confirm.onRecognition(fin("yes", 0.95));
            }));
        }
        go.countDown();
        int confirmed = 0;
        int ignored = 0;
        for (Future<Decision> f : results) {
            Decision d = f.get(5, TimeUnit.SECONDS);
            if (d == Decision.CONFIRMED) {
                confirmed++;
            } else if (d == Decision.IGNORED) {
                ignored++;
            }
        }
        pool.shutdownNow();
        assertEquals(1, confirmed);
        assertEquals(n - 1, ignored);
    }

    // ---------------------------------------------------------------- cancel

    @Test
    public void yesCannotConfirmACancelledTurn() throws Exception {
        reroute("send-x");
        assertTrue(confirm.openWindow(TURN, "send-x"));
        assertNotNull(rt.cancelTurn(TURN, "owner stop"));

        assertEquals(Decision.DECLINED, confirm.onRecognition(fin("yes", 0.99)));
        assertFalse(confirm.isOpen());
        assertFalse(rt.bus().isTrustedConfirmed(TURN, "send-x"));
        assertEquals("confirm_failed", events("trusted_confirm.decided").get(0).get("verdict"));
        assertEquals(0, executor.calls.size());
        assertFalse(rt.bus().confirmTrustedAct(AgentMsg.Role.ANNOUNCER, TURN, "send-x"));
    }

    // ---------------------------------------------------------------- audit hygiene

    @Test
    public void auditCarriesIdsAndVerdictsOnlyNeverSpeech() throws Exception {
        reroute("send-h");
        assertTrue(confirm.openWindow(TURN, "send-h"));
        confirm.onRecognition(fin("yes please send the secret", 0.99));
        for (Map<String, Object> line : confirmAudit) {
            for (Map.Entry<String, Object> e : line.entrySet()) {
                assertTrue(e.getKey(), List.of("event", "turnId", "actId", "act_class", "verdict")
                        .contains(e.getKey()));
                assertFalse(String.valueOf(e.getValue()).contains("secret"));
                assertFalse(String.valueOf(e.getValue()).contains("please"));
            }
        }
    }

    @Test
    public void throwingAuditNeverBlocksAVerdict() throws Exception {
        TrustedConfirmationBridge b = new TrustedConfirmationBridge(wiring, line -> {
            throw new IllegalStateException("disk full");
        });
        reroute("send-z");
        assertTrue(b.openWindow(TURN, "send-z"));
        assertEquals(Decision.DECLINED, b.onTimeout());
        assertNull(wiring.pending(TURN, "send-z"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void requiresWiring() {
        new TrustedConfirmationBridge(null, l -> { });
    }
}
