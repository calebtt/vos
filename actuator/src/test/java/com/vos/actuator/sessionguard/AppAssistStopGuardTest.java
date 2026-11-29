package com.vos.actuator.sessionguard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

public class AppAssistStopGuardTest {
    private final AtomicLong clock = new AtomicLong(100L);
    private final List<Map<String, Object>> audits = new CopyOnWriteArrayList<>();
    private final List<String> aborts = new CopyOnWriteArrayList<>();

    private AppAssistStopGuard guard(AppAssistStopGuard.AbortHook hook) {
        return new AppAssistStopGuard(clock::get, hook, audits::add);
    }

    private AppAssistStopGuard guard() {
        return guard((id, reason) -> aborts.add(id + ":" + reason));
    }

    private List<Map<String, Object>> events(String name) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : audits) {
            if (name.equals(a.get("event"))) {
                out.add(a);
            }
        }
        return out;
    }

    @Test
    public void beginReturnsTokenWithIncreasingSessionIds() {
        AppAssistStopGuard g = guard();
        AppAssistStopGuard.AssistToken t1 = g.beginAppAssist("turn-1", "com.example.app");
        g.finish(t1);
        AppAssistStopGuard.AssistToken t2 = g.beginAppAssist("turn-2", "com.example.app");
        assertTrue(t2.sessionId() > t1.sessionId());
        assertEquals("turn-2", t2.turnId());
        assertEquals(t2.sessionId(), g.activeSessionId());
        assertEquals(2, events(AppAssistStopGuard.AUDIT_STARTED).size());
    }

    @Test
    public void canExecuteUntilStop() {
        AppAssistStopGuard g = guard();
        AppAssistStopGuard.AssistToken t = g.beginAppAssist("turn-1", "com.example.app");
        assertTrue(g.canExecuteStep(t));
        AppAssistStopGuard.StopResult r = g.requestStop("voice_barge_in");
        assertTrue(r.stopped());
        assertFalse(r.alreadyStopped());
        assertEquals(t.sessionId(), r.sessionId());
        assertFalse(g.canExecuteStep(t));
        assertEquals(0L, g.activeSessionId());
        assertEquals(List.of(t.sessionId() + ":voice_barge_in"), aborts);
    }

    @Test
    public void stopAuditsLatencyFromRequestToAbortReturn() {
        AppAssistStopGuard g = guard((id, reason) -> clock.addAndGet(7L));
        g.beginAppAssist("turn-1", "com.example.app");
        AppAssistStopGuard.StopResult r = g.requestStop("hardware_stop");
        assertEquals(7L, r.stopLatencyMs());
        Map<String, Object> a = events(AppAssistStopGuard.AUDIT_STOPPED).get(0);
        assertEquals(7L, a.get("stop_latency_ms"));
        assertEquals("hardware_stop", a.get("reason"));
        assertEquals("com.example.app", a.get("target_package"));
        assertEquals("turn-1", a.get("turn_id"));
        assertEquals(true, a.get("abort_hook"));
        assertEquals(false, a.get("abort_hook_error"));
    }

    @Test
    public void stopDropsQueuedSteps() {
        AppAssistStopGuard g = guard();
        AppAssistStopGuard.AssistToken t = g.beginAppAssist("turn-1", "com.example.app");
        AtomicInteger ran = new AtomicInteger();
        assertTrue(g.enqueueStep(t, ran::incrementAndGet));
        assertTrue(g.enqueueStep(t, ran::incrementAndGet));
        assertTrue(g.enqueueStep(t, ran::incrementAndGet));
        assertEquals(3, g.pendingCount());
        AppAssistStopGuard.StopResult r = g.requestStop("ui_button");
        assertEquals(3, r.droppedSteps());
        assertEquals(3, events(AppAssistStopGuard.AUDIT_STOPPED).get(0).get("dropped_steps"));
        assertEquals(0, g.pendingCount());
        assertNull(g.pollStep(t));
        assertFalse(g.enqueueStep(t, ran::incrementAndGet));
        assertEquals(0, ran.get());
    }

    @Test
    public void pollStepReturnsQueuedStepsInOrder() {
        AppAssistStopGuard g = guard();
        AppAssistStopGuard.AssistToken t = g.beginAppAssist("turn-1", "com.example.app");
        Runnable a = () -> {};
        Runnable b = () -> {};
        g.enqueueStep(t, a);
        g.enqueueStep(t, b);
        assertSame(a, g.pollStep(t));
        assertSame(b, g.pollStep(t));
        assertNull(g.pollStep(t));
    }

    @Test
    public void staleTokenFromEarlierSessionIsRejected() {
        AppAssistStopGuard g = guard();
        AppAssistStopGuard.AssistToken old = g.beginAppAssist("turn-1", "com.example.app");
        g.requestStop("voice_barge_in");
        AppAssistStopGuard.AssistToken fresh = g.beginAppAssist("turn-2", "com.example.app");
        assertFalse(g.canExecuteStep(old));
        assertTrue(g.canExecuteStep(fresh));
        assertFalse(g.enqueueStep(old, () -> {}));
        assertNull(g.pollStep(old));
        assertFalse(g.finish(old));
        // A forged token with the same turn id but old session id is still stale.
        assertFalse(g.canExecuteStep(new AppAssistStopGuard.AssistToken(old.sessionId(), "turn-2")));
        assertFalse(g.canExecuteStep(null));
    }

    @Test
    public void beginSupersedesActiveSession() {
        AppAssistStopGuard g = guard();
        AppAssistStopGuard.AssistToken first = g.beginAppAssist("turn-1", "com.example.one");
        g.enqueueStep(first, () -> {});
        AppAssistStopGuard.AssistToken second = g.beginAppAssist("turn-2", "com.example.two");
        assertFalse(g.canExecuteStep(first));
        assertTrue(g.canExecuteStep(second));
        assertEquals(List.of(first.sessionId() + ":" + AppAssistStopGuard.REASON_SUPERSEDED), aborts);
        Map<String, Object> stopped = events(AppAssistStopGuard.AUDIT_STOPPED).get(0);
        assertEquals(AppAssistStopGuard.REASON_SUPERSEDED, stopped.get("reason"));
        assertEquals(1, stopped.get("dropped_steps"));
        assertEquals(0, g.pendingCount());
    }

    @Test
    public void stopWithNoSessionIsNoop() {
        AppAssistStopGuard g = guard();
        AppAssistStopGuard.StopResult r = g.requestStop("voice_barge_in");
        assertFalse(r.stopped());
        assertFalse(r.alreadyStopped());
        assertEquals(0L, r.sessionId());
        assertTrue(aborts.isEmpty());
        assertTrue(audits.isEmpty());
    }

    @Test
    public void secondStopIsIdempotent() {
        AppAssistStopGuard g = guard();
        g.beginAppAssist("turn-1", "com.example.app");
        assertTrue(g.requestStop("voice_barge_in").stopped());
        AppAssistStopGuard.StopResult again = g.requestStop("ui_button");
        assertFalse(again.stopped());
        assertEquals(1, aborts.size());
        assertEquals(1, events(AppAssistStopGuard.AUDIT_STOPPED).size());
    }

    @Test
    public void finishEndsSessionAndBlocksFurtherSteps() {
        AppAssistStopGuard g = guard();
        AppAssistStopGuard.AssistToken t = g.beginAppAssist("turn-1", "com.example.app");
        clock.addAndGet(50L);
        assertTrue(g.finish(t));
        assertFalse(g.canExecuteStep(t));
        assertFalse(g.finish(t));
        assertFalse(g.requestStop("voice_barge_in").stopped());
        assertTrue(aborts.isEmpty());
        assertEquals(50L, events(AppAssistStopGuard.AUDIT_FINISHED).get(0).get("duration_ms"));
    }

    @Test
    public void nullHookIsAllowed() {
        AppAssistStopGuard g = guard(null);
        AppAssistStopGuard.AssistToken t = g.beginAppAssist("turn-1", "com.example.app");
        AppAssistStopGuard.StopResult r = g.requestStop("voice_barge_in");
        assertTrue(r.stopped());
        assertFalse(g.canExecuteStep(t));
        assertEquals(false, events(AppAssistStopGuard.AUDIT_STOPPED).get(0).get("abort_hook"));
    }

    @Test
    public void throwingHookStillCancelsAndAudits() {
        AppAssistStopGuard g = guard((id, reason) -> {
            throw new IllegalStateException("gesture already gone");
        });
        AppAssistStopGuard.AssistToken t = g.beginAppAssist("turn-1", "com.example.app");
        assertTrue(g.requestStop("voice_barge_in").stopped());
        assertFalse(g.canExecuteStep(t));
        assertEquals(true, events(AppAssistStopGuard.AUDIT_STOPPED).get(0).get("abort_hook_error"));
    }

    @Test
    public void cancelFlagIsVisibleBeforeAbortHookRuns() {
        AtomicBoolean sawExecutable = new AtomicBoolean(true);
        AppAssistStopGuard[] holder = new AppAssistStopGuard[1];
        AppAssistStopGuard.AssistToken[] token = new AppAssistStopGuard.AssistToken[1];
        holder[0] = guard((id, reason) -> sawExecutable.set(holder[0].canExecuteStep(token[0])));
        token[0] = holder[0].beginAppAssist("turn-1", "com.example.app");
        holder[0].requestStop("voice_barge_in");
        assertFalse(sawExecutable.get());
    }

    @Test
    public void unsafeAuditValuesAreRedacted() {
        AppAssistStopGuard g = guard();
        g.beginAppAssist("turn with spaces & secrets", "not a package!");
        g.requestStop("Owner said: stop reading my email");
        Map<String, Object> a = events(AppAssistStopGuard.AUDIT_STOPPED).get(0);
        assertEquals("rejected", a.get("turn_id"));
        assertEquals("rejected", a.get("target_package"));
        assertEquals("other", a.get("reason"));
        assertEquals(List.of("1:other"), aborts);
    }

    @Test
    public void concurrentStopsHaveExactlyOneWinner() throws Exception {
        int threads = 16;
        for (int round = 0; round < 200; round++) {
            audits.clear();
            aborts.clear();
            AppAssistStopGuard g = guard();
            AppAssistStopGuard.AssistToken t = g.beginAppAssist("turn-" + round, "com.example.app");
            for (int i = 0; i < 5; i++) {
                g.enqueueStep(t, () -> {});
            }
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Future<AppAssistStopGuard.StopResult>> futures = new ArrayList<>();
            String[] sources = {"voice_barge_in", "hardware_stop", "ui_button"};
            for (int i = 0; i < threads; i++) {
                String reason = sources[i % sources.length];
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return g.requestStop(reason);
                }));
            }
            int winners = 0;
            int dropped = 0;
            for (Future<AppAssistStopGuard.StopResult> f : futures) {
                AppAssistStopGuard.StopResult r = f.get(5, TimeUnit.SECONDS);
                if (r.stopped()) {
                    winners++;
                    dropped += r.droppedSteps();
                } else {
                    assertTrue(r.alreadyStopped() || r.sessionId() == 0L);
                }
            }
            pool.shutdownNow();
            assertEquals(1, winners);
            assertEquals(5, dropped);
            assertEquals(1, aborts.size());
            assertEquals(1, events(AppAssistStopGuard.AUDIT_STOPPED).size());
            assertFalse(g.canExecuteStep(t));
        }
    }

    @Test
    public void noStepExecutesAfterConcurrentStop() throws Exception {
        for (int round = 0; round < 50; round++) {
            AppAssistStopGuard g = guard();
            AppAssistStopGuard.AssistToken t = g.beginAppAssist("turn-1", "com.example.app");
            AtomicBoolean stopReturned = new AtomicBoolean(false);
            AtomicInteger postStopSteps = new AtomicInteger();
            AtomicInteger stepsRun = new AtomicInteger();
            CountDownLatch started = new CountDownLatch(1);

            Thread executor = new Thread(() -> {
                started.countDown();
                while (true) {
                    g.enqueueStep(t, () -> {});
                    // Read "stop has returned" BEFORE the gate: if stop already completed, the
                    // gate must refuse, so any step that passes here with afterStop=true is a bug.
                    boolean afterStop = stopReturned.get();
                    Runnable step = g.pollStep(t);
                    if (step == null || !g.canExecuteStep(t)) {
                        if (!g.canExecuteStep(t)) {
                            return;
                        }
                        continue;
                    }
                    if (afterStop) {
                        postStopSteps.incrementAndGet();
                    }
                    step.run();
                    stepsRun.incrementAndGet();
                }
            });
            executor.start();
            started.await();
            Thread.sleep(1);
            AppAssistStopGuard.StopResult r = g.requestStop("voice_barge_in");
            stopReturned.set(true);
            executor.join(5_000);
            assertFalse("executor must exit after stop", executor.isAlive());
            assertTrue(r.stopped());
            assertEquals(0, postStopSteps.get());
            assertFalse(g.canExecuteStep(t));
        }
    }

    @Test
    public void concurrentBeginsProduceUniqueIdsAndOneActive() throws Exception {
        AppAssistStopGuard g = guard();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<AppAssistStopGuard.AssistToken>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String turn = "turn-" + i;
            futures.add(pool.submit(() -> {
                barrier.await();
                return g.beginAppAssist(turn, "com.example.app");
            }));
        }
        List<AppAssistStopGuard.AssistToken> tokens = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        for (Future<AppAssistStopGuard.AssistToken> f : futures) {
            AppAssistStopGuard.AssistToken t = f.get(5, TimeUnit.SECONDS);
            assertFalse(ids.contains(t.sessionId()));
            ids.add(t.sessionId());
            tokens.add(t);
        }
        int executable = 0;
        for (AppAssistStopGuard.AssistToken t : tokens) {
            if (g.canExecuteStep(t)) {
                executable++;
            }
        }
        pool.shutdownNow();
        assertEquals(1, executable);
        assertEquals(threads - 1, events(AppAssistStopGuard.AUDIT_STOPPED).size());
        assertNotEquals(0L, g.activeSessionId());
    }
}
