package com.vos.actuator.wake;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.wake.AssistantRoleGuard.RoleObservation;
import com.vos.actuator.wake.AssistantRoleGuard.RoleState;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** M1-ROLE-01 (#259, decision 45, #4). */
public final class AssistantRoleGuardTest {
    private final List<Map<String, Object>> audit = new ArrayList<>();
    private final AssistantRoleGuard guard = new AssistantRoleGuard(audit::add);

    private long count(String event) {
        return audit.stream().filter(l -> event.equals(l.get("event"))).count();
    }

    @Test
    public void initialWithoutRoleNeedsSetup() {
        RoleObservation o = guard.observe(false);
        assertEquals(RoleState.NEEDS_SETUP, o.state());
        assertEquals("Set VOS as your default digital assistant to enable hardware and wake-word summon.",
                o.setupPrompt());
        assertNull(o.ownerNotice());
        assertFalse(o.summonAllowed());
        assertEquals(0, o.lostCount());

        RoleObservation again = guard.observe(false);
        assertEquals(RoleState.NEEDS_SETUP, again.state());
        assertEquals(AssistantRoleGuard.SETUP_PROMPT, again.setupPrompt());
        assertEquals(1, count(AssistantRoleGuard.AUDIT_NEEDS_SETUP));
        assertEquals(0, count(AssistantRoleGuard.AUDIT_LOST));
    }

    @Test
    public void setupThenGrantIsActiveNotRestored() {
        guard.observe(false);
        RoleObservation o = guard.observe(true);
        assertEquals(RoleState.ACTIVE, o.state());
        assertTrue(o.summonAllowed());
        assertEquals(1, count(AssistantRoleGuard.AUDIT_GRANTED));
        assertEquals(0, count(AssistantRoleGuard.AUDIT_RESTORED));
    }

    @Test
    public void initiallyHeldIsActiveWithoutAudit() {
        RoleObservation o = guard.observe(true);
        assertEquals(RoleState.ACTIVE, o.state());
        assertNull(o.setupPrompt());
        guard.observe(true);
        assertTrue(audit.isEmpty());
    }

    @Test
    public void lossNotifiesOnceAndDoesNotSpam() {
        guard.observe(true);
        RoleObservation lost = guard.observe(false);
        assertEquals(RoleState.LOST_ROLE, lost.state());
        assertTrue(lost.notifyOwner());
        assertEquals("VOS is no longer the default assistant. Hardware button and wake-word summon are paused until you restore it in Settings.",
                lost.ownerNotice());
        assertNull(lost.setupPrompt());
        assertFalse(lost.summonAllowed());
        assertEquals(1, lost.lostCount());

        for (int i = 0; i < 5; i++) {
            RoleObservation still = guard.observe(false);
            assertEquals(RoleState.LOST_ROLE, still.state());
            assertFalse(still.notifyOwner());
            assertEquals(1, still.lostCount());
        }
        assertEquals(1, count(AssistantRoleGuard.AUDIT_LOST));
        assertEquals(1, guard.lostCount());
    }

    @Test
    public void restoreThenLoseAgainCountsTwice() {
        guard.observe(true);
        guard.observe(false);
        RoleObservation restored = guard.observe(true);
        assertEquals(RoleState.ACTIVE, restored.state());
        assertTrue(restored.summonAllowed());
        assertEquals(1, count(AssistantRoleGuard.AUDIT_RESTORED));

        guard.observe(true);
        assertEquals(1, count(AssistantRoleGuard.AUDIT_RESTORED));

        RoleObservation second = guard.observe(false);
        assertTrue(second.notifyOwner());
        assertEquals(2, second.lostCount());
        assertEquals(2, count(AssistantRoleGuard.AUDIT_LOST));
    }

    @Test
    public void auditLinesCarryRoleAndCount() {
        guard.observe(true);
        guard.observe(false);
        Map<String, Object> line = audit.get(audit.size() - 1);
        assertEquals("role.assistant_lost", line.get("event"));
        assertEquals("ROLE_ASSISTANT", line.get("role"));
        assertEquals(1, line.get("lost_count"));
        guard.observe(true);
        assertEquals("role.assistant_restored", audit.get(audit.size() - 1).get("event"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void observationRejectsNoticeOutsideLost() {
        new RoleObservation(RoleState.ACTIVE, null, AssistantRoleGuard.LOST_NOTICE, 0);
    }

    @Test(expected = IllegalArgumentException.class)
    public void observationRequiresPromptForSetup() {
        new RoleObservation(RoleState.NEEDS_SETUP, null, null, 0);
    }

    @Test
    public void concurrentLossYieldsSingleNotice() throws Exception {
        guard.observe(true);
        int threads = 8;
        int[] notices = new int[1];
        Thread[] ts = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            ts[i] = new Thread(() -> {
                if (guard.observe(false).notifyOwner()) {
                    synchronized (notices) {
                        notices[0]++;
                    }
                }
            });
            ts[i].start();
        }
        for (Thread t : ts) {
            t.join();
        }
        assertEquals(1, notices[0]);
        assertEquals(1, guard.lostCount());
    }
}
