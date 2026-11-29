package com.vos.actuator;

import static com.vos.ipc.AgentMsg.Kind.PROGRESS;
import static com.vos.ipc.AgentMsg.Role.CONDUCTOR;
import static com.vos.ipc.AgentMsg.Role.OPERATOR;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentMsgWire;
import com.vos.ipc.AgentTeamBus;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Test;

/** Unit tests for {@link SessionAgentLink} bind/unbind lifecycle, locking, and main-looper safety. */
public class SessionAgentLinkTest {

    private static AgentMsg validMsg(String turnId) throws Exception {
        return new AgentMsg(OPERATOR, CONDUCTOR, "g-1", turnId, PROGRESS,
                new JSONObject("{\"step\":1}"), "role:operator");
    }

    private static String okResponseJson() {
        return "{\"outcome\":\"DELIVERED\",\"verdict\":\"delivered\"}";
    }

    @Test
    public void inlineOnConnectedDuringBindCompletesImmediatelyWithoutHoldingLock() throws Exception {
        AtomicReference<SessionAgentLink> ref = new AtomicReference<>();
        AtomicBoolean heldLockInBind = new AtomicBoolean(false);
        AtomicInteger binds = new AtomicInteger();

        SessionAgentLink link = new SessionAgentLink(new SessionAgentLink.Backend() {
            @Override
            public String bind() {
                binds.incrementAndGet();
                heldLockInBind.set(Thread.holdsLock(ref.get()));
                ref.get().onConnected(wire -> okResponseJson());
                return null;
            }

            @Override
            public void unbind() {
            }

            @Override
            public boolean isMainLooper() {
                return false;
            }
        }, 200L);
        ref.set(link);

        AgentMsgWire.WireResponse resp = link.sendAgentMsg(validMsg("t-inline-up"));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, resp.outcome());
        assertFalse("bind() must never run while holding SessionAgentLink lock", heldLockInBind.get());
        assertEquals(1, binds.get());
    }

    @Test
    public void inlineOnDisconnectedDuringBindDoesNotWedgeAndAllowsSubsequentRebind() throws Exception {
        AtomicReference<SessionAgentLink> ref = new AtomicReference<>();
        AtomicInteger binds = new AtomicInteger();
        AtomicInteger unbinds = new AtomicInteger();
        AtomicBoolean heldLockInUnbind = new AtomicBoolean(false);

        SessionAgentLink link = new SessionAgentLink(new SessionAgentLink.Backend() {
            @Override
            public String bind() {
                int n = binds.incrementAndGet();
                if (n == 1) {
                    ref.get().onDisconnected("handshake failed");
                } else {
                    ref.get().onConnected(wire -> okResponseJson());
                }
                return null;
            }

            @Override
            public void unbind() {
                unbinds.incrementAndGet();
                if (Thread.holdsLock(ref.get())) {
                    heldLockInUnbind.set(true);
                }
            }

            @Override
            public boolean isMainLooper() {
                return false;
            }
        }, 200L);
        ref.set(link);

        AgentMsgWire.WireResponse first = link.sendAgentMsg(validMsg("t-1"));
        assertTrue(first.refused());
        assertEquals(AgentMsgWire.VERDICT_REFUSED_WIRE, first.verdict());
        assertEquals(1, unbinds.get());
        assertFalse("unbind() must never run while holding SessionAgentLink lock", heldLockInUnbind.get());

        // Second send must rebind cleanly (not stay wedged with bound=true)
        AgentMsgWire.WireResponse second = link.sendAgentMsg(validMsg("t-2"));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, second.outcome());
        assertEquals(2, binds.get());
    }

    @Test
    public void timeoutClearsBindingAndUnbindsSoNextSendRebinds() throws Exception {
        AtomicReference<SessionAgentLink> ref = new AtomicReference<>();
        AtomicInteger binds = new AtomicInteger();
        AtomicInteger unbinds = new AtomicInteger();

        SessionAgentLink link = new SessionAgentLink(new SessionAgentLink.Backend() {
            @Override
            public String bind() {
                int n = binds.incrementAndGet();
                if (n == 2) {
                    ref.get().onConnected(wire -> okResponseJson());
                }
                return null;
            }

            @Override
            public void unbind() {
                unbinds.incrementAndGet();
            }

            @Override
            public boolean isMainLooper() {
                return false;
            }
        }, 50L);
        ref.set(link);

        AgentMsgWire.WireResponse timedOut = link.sendAgentMsg(validMsg("t-timeout"));
        assertTrue(timedOut.refused());
        assertEquals(1, binds.get());
        assertEquals(1, unbinds.get());

        AgentMsgWire.WireResponse recovered = link.sendAgentMsg(validMsg("t-recover"));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, recovered.outcome());
        assertEquals(2, binds.get());
    }

    @Test
    public void mainLooperRefusedOnBothColdAndHotSessions() throws Exception {
        AtomicBoolean main = new AtomicBoolean(true);
        AtomicInteger binds = new AtomicInteger();
        AtomicInteger rpcs = new AtomicInteger();
        SessionAgentLink link = new SessionAgentLink(new SessionAgentLink.Backend() {
            @Override
            public String bind() {
                binds.incrementAndGet();
                return null;
            }

            @Override
            public void unbind() {
            }

            @Override
            public boolean isMainLooper() {
                return main.get();
            }
        }, 100L);

        // Cold on main looper -> refused without binding
        AgentMsgWire.WireResponse cold = link.sendAgentMsg(validMsg("t-cold"));
        assertTrue(cold.refused());
        assertEquals(0, binds.get());

        // Hot (already connected) on main looper -> still refused without synchronous Binder RPC
        link.onConnected(wire -> {
            rpcs.incrementAndGet();
            return okResponseJson();
        });
        AgentMsgWire.WireResponse hot = link.sendAgentMsg(validMsg("t-hot"));
        assertTrue(hot.refused());
        assertEquals(0, rpcs.get());

        // Worker thread on hot session succeeds
        main.set(false);
        AgentMsgWire.WireResponse worker = link.sendAgentMsg(validMsg("t-worker"));
        assertEquals(AgentTeamBus.Outcome.DELIVERED, worker.outcome());
        assertEquals(1, rpcs.get());
    }

    @Test
    public void onDisconnectedFailsAllQueuedWaitersAndInterruptedPreservesFlag() throws Exception {
        CountDownLatch bindStarted = new CountDownLatch(1);
        SessionAgentLink link = new SessionAgentLink(new SessionAgentLink.Backend() {
            @Override
            public String bind() {
                bindStarted.countDown();
                return null;
            }

            @Override
            public void unbind() {
            }

            @Override
            public boolean isMainLooper() {
                return false;
            }
        }, 5_000L);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<AgentMsgWire.WireResponse> f1 = pool.submit(() -> link.sendAgentMsg(validMsg("t-q1")));
            Future<AgentMsgWire.WireResponse> f2 = pool.submit(() -> link.sendAgentMsg(validMsg("t-q2")));
            assertTrue(bindStarted.await(2, TimeUnit.SECONDS));
            Thread.sleep(30L);
            link.onDisconnected("peer died");
            assertTrue(f1.get(1, TimeUnit.SECONDS).refused());
            assertTrue(f2.get(1, TimeUnit.SECONDS).refused());
        } finally {
            pool.shutdownNow();
        }

        // Interrupting a blocked send preserves Thread.currentThread().isInterrupted()
        SessionAgentLink slowLink = new SessionAgentLink(new SessionAgentLink.Backend() {
            @Override
            public String bind() {
                return null;
            }

            @Override
            public void unbind() {
            }

            @Override
            public boolean isMainLooper() {
                return false;
            }
        }, 5_000L);
        AtomicBoolean flagPreserved = new AtomicBoolean(false);
        Thread t = new Thread(() -> {
            Thread.currentThread().interrupt();
            try {
                AgentMsgWire.WireResponse r = slowLink.sendAgentMsg(validMsg("t-int"));
                assertTrue(r.refused());
                flagPreserved.set(Thread.currentThread().isInterrupted());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        t.start();
        t.join(2_000L);
        assertTrue("InterruptedException must restore the thread interrupt flag", flagPreserved.get());
    }
}
