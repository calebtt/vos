package com.vos.actuator.sessionguard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Before;
import org.junit.Test;

public class UnlockPresenceLeaseTest {
    private final List<String> hostCalls = new ArrayList<>();
    private final List<Map<String, Object>> audits = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong(1_000L);
    private UnlockPresenceLease lease;

    private final UnlockPresenceLease.WakeLockHost host = new UnlockPresenceLease.WakeLockHost() {
        @Override
        public void acquireHold(String reason) {
            hostCalls.add("acquire:" + reason);
        }

        @Override
        public void releaseHold(String reason) {
            hostCalls.add("release:" + reason);
        }
    };

    @Before
    public void setUp() {
        lease = new UnlockPresenceLease(host, clock::get, audits::add);
    }

    private UnlockPresenceLease.Outcome requestFull() {
        return lease.requestHold(true, true, true, "full");
    }

    private long releases() {
        return hostCalls.stream().filter(c -> c.startsWith("release:")).count();
    }

    private Map<String, Object> lastAudit() {
        return audits.get(audits.size() - 1);
    }

    @Test
    public void acquiresOnlyWhenAllConditionsHold() {
        assertEquals(UnlockPresenceLease.Outcome.ACQUIRED, requestFull());
        assertTrue(lease.isHeld());
        assertEquals(List.of("acquire:" + UnlockPresenceLease.HOLD_REASON), hostCalls);
        assertEquals(UnlockPresenceLease.AUDIT_ACQUIRED, lastAudit().get("event"));
        assertEquals(UnlockPresenceLease.MAX_LEASE_MS, lastAudit().get("max_lease_ms"));
    }

    @Test
    public void repeatedRequestDoesNotReacquire() {
        requestFull();
        assertEquals(UnlockPresenceLease.Outcome.ALREADY_HELD, requestFull());
        assertEquals(1, hostCalls.size());
    }

    @Test
    public void refusesInQuietPausedAndUnknownModes() {
        for (String mode : new String[] {"quiet", "paused", "bogus", null, ""}) {
            assertEquals(UnlockPresenceLease.Outcome.REFUSED_MODE_RESTRICTED,
                    lease.requestHold(true, true, true, mode));
            assertEquals(UnlockPresenceLease.AUDIT_REFUSED, lastAudit().get("event"));
        }
        assertTrue(hostCalls.isEmpty());
        assertFalse(lease.isHeld());
    }

    @Test
    public void acceptsFullModeCaseInsensitively() {
        assertEquals(UnlockPresenceLease.Outcome.ACQUIRED, lease.requestHold(true, true, true, " FULL "));
    }

    @Test
    public void refusesWithoutTaskPresenceOrUnlock() {
        assertEquals(UnlockPresenceLease.Outcome.REFUSED_NO_ACTIVE_TASK, lease.requestHold(false, true, true, "full"));
        assertEquals(UnlockPresenceLease.Outcome.REFUSED_NO_PRESENCE, lease.requestHold(true, false, true, "full"));
        assertEquals(UnlockPresenceLease.Outcome.REFUSED_DEVICE_LOCKED, lease.requestHold(true, true, false, "full"));
        assertTrue(hostCalls.isEmpty());
    }

    @Test
    public void headsetOffReleasesExactlyOnce() {
        requestFull();
        clock.addAndGet(5_000L);
        lease.onHeadsetOff();
        lease.onHeadsetOff();
        lease.onPresenceLost();
        lease.onTaskFinished();
        assertEquals(1, releases());
        assertEquals("release:" + UnlockPresenceLease.REASON_HEADSET_OFF, hostCalls.get(1));
        long releaseAudits = audits.stream()
                .filter(a -> UnlockPresenceLease.AUDIT_RELEASED.equals(a.get("event"))).count();
        assertEquals(1, releaseAudits);
        Map<String, Object> rel = audits.stream()
                .filter(a -> UnlockPresenceLease.AUDIT_RELEASED.equals(a.get("event"))).findFirst().get();
        assertEquals(UnlockPresenceLease.REASON_HEADSET_OFF, rel.get("reason"));
        assertEquals(5_000L, rel.get("held_ms"));
        assertFalse(lease.isHeld());
    }

    @Test
    public void presenceLostReleases() {
        requestFull();
        lease.onPresenceLost();
        assertFalse(lease.isHeld());
        assertEquals("release:" + UnlockPresenceLease.REASON_PRESENCE_LOST, hostCalls.get(1));
    }

    @Test
    public void taskFinishedReleasesAndAllowsNewLease() {
        requestFull();
        lease.onTaskFinished();
        assertEquals("release:" + UnlockPresenceLease.REASON_TASK_FINISHED, hostCalls.get(1));
        assertEquals(UnlockPresenceLease.Outcome.ACQUIRED, requestFull());
    }

    @Test
    public void modeChangeToQuietOrPausedReleases() {
        requestFull();
        lease.onModeChanged("full");
        assertTrue(lease.isHeld());
        lease.onModeChanged("quiet");
        assertFalse(lease.isHeld());
        assertEquals("release:" + UnlockPresenceLease.REASON_MODE_CHANGED, hostCalls.get(1));

        requestFull();
        lease.onModeChanged("paused");
        assertFalse(lease.isHeld());

        requestFull();
        lease.onModeChanged("garbage");
        assertFalse(lease.isHeld());
        assertEquals(3, releases());
    }

    @Test
    public void requestWithLostConditionReleasesHeldLease() {
        requestFull();
        assertEquals(UnlockPresenceLease.Outcome.REFUSED_NO_PRESENCE, lease.requestHold(true, false, true, "full"));
        assertFalse(lease.isHeld());
        assertEquals("release:" + UnlockPresenceLease.REASON_PRESENCE_LOST, hostCalls.get(1));

        requestFull();
        assertEquals(UnlockPresenceLease.Outcome.REFUSED_DEVICE_LOCKED, lease.requestHold(true, true, false, "full"));
        assertEquals("release:" + UnlockPresenceLease.REASON_DEVICE_LOCKED, hostCalls.get(3));

        requestFull();
        assertEquals(UnlockPresenceLease.Outcome.REFUSED_MODE_RESTRICTED, lease.requestHold(true, true, true, "paused"));
        assertEquals("release:" + UnlockPresenceLease.REASON_MODE_CHANGED, hostCalls.get(5));
    }

    @Test
    public void tickBeforeCeilingKeepsLease() {
        requestFull();
        clock.addAndGet(UnlockPresenceLease.MAX_LEASE_MS - 1);
        assertTrue(lease.tick());
        assertEquals(0, releases());
    }

    @Test
    public void ceilingAutoExpiresOnTick() {
        requestFull();
        clock.addAndGet(UnlockPresenceLease.MAX_LEASE_MS);
        assertFalse(lease.tick());
        assertEquals("release:" + UnlockPresenceLease.REASON_LEASE_TIMEOUT, hostCalls.get(1));
        assertEquals(UnlockPresenceLease.REASON_LEASE_TIMEOUT, lastAudit().get("reason"));
        assertEquals(UnlockPresenceLease.MAX_LEASE_MS, lastAudit().get("held_ms"));
        assertFalse(lease.tick());
        assertEquals(1, releases());
    }

    @Test
    public void ceilingAutoExpiresOnIsHeldAndRequest() {
        requestFull();
        clock.addAndGet(UnlockPresenceLease.MAX_LEASE_MS + 1);
        assertFalse(lease.isHeld());
        assertEquals(1, releases());
    }

    @Test
    public void expiredTaskCannotReacquireUntilTaskBoundary() {
        requestFull();
        clock.addAndGet(UnlockPresenceLease.MAX_LEASE_MS);
        assertEquals(UnlockPresenceLease.Outcome.REFUSED_LEASE_EXPIRED, requestFull());
        assertFalse(lease.isHeld());
        assertEquals(1, hostCalls.stream().filter(c -> c.startsWith("acquire:")).count());

        lease.onTaskFinished();
        assertEquals(UnlockPresenceLease.Outcome.ACQUIRED, requestFull());
    }

    @Test
    public void inactiveTaskRequestAlsoResetsExpiry() {
        requestFull();
        clock.addAndGet(UnlockPresenceLease.MAX_LEASE_MS);
        lease.tick();
        lease.requestHold(false, true, true, "full");
        assertEquals(UnlockPresenceLease.Outcome.ACQUIRED, requestFull());
    }

    @Test
    public void clockGoingBackwardsReleasesFailClosed() {
        requestFull();
        clock.addAndGet(-10L);
        assertFalse(lease.tick());
        assertEquals("release:" + UnlockPresenceLease.REASON_CLOCK_SKEW, hostCalls.get(1));
    }

    @Test
    public void throwingReleaseStillDropsLeaseAndAudits() {
        UnlockPresenceLease.WakeLockHost bad = new UnlockPresenceLease.WakeLockHost() {
            @Override
            public void acquireHold(String reason) {}

            @Override
            public void releaseHold(String reason) {
                throw new IllegalStateException("boom");
            }
        };
        UnlockPresenceLease l = new UnlockPresenceLease(bad, clock::get, audits::add);
        l.requestHold(true, true, true, "full");
        try {
            l.onHeadsetOff();
            fail("expected exception");
        } catch (IllegalStateException expected) {
            // propagated
        }
        assertFalse(l.isHeld());
        assertEquals(UnlockPresenceLease.AUDIT_RELEASED, lastAudit().get("event"));
        l.onHeadsetOff(); // no second release attempt
    }

    @Test
    public void throwingAcquireLeavesLeaseUnheld() {
        UnlockPresenceLease.WakeLockHost bad = new UnlockPresenceLease.WakeLockHost() {
            @Override
            public void acquireHold(String reason) {
                throw new IllegalStateException("no wakelock");
            }

            @Override
            public void releaseHold(String reason) {
                fail("must not release a hold that was never acquired");
            }
        };
        UnlockPresenceLease l = new UnlockPresenceLease(bad, clock::get, audits::add);
        try {
            l.requestHold(true, true, true, "full");
            fail("expected exception");
        } catch (IllegalStateException expected) {
            // propagated
        }
        assertFalse(l.isHeld());
        l.onTaskFinished();
    }

    @Test
    public void auditNeverContainsUnexpectedKeys() {
        requestFull();
        lease.onHeadsetOff();
        lease.requestHold(true, true, true, "quiet");
        for (Map<String, Object> a : audits) {
            for (String k : a.keySet()) {
                assertTrue("unexpected key " + k,
                        List.of("event", "max_lease_ms", "reason", "held_ms", "outcome", "agent_mode").contains(k));
            }
        }
    }

    @Test(expected = NullPointerException.class)
    public void rejectsNullHost() {
        new UnlockPresenceLease(null, clock::get, audits::add);
    }
}
