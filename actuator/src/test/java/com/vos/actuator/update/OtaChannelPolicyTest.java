package com.vos.actuator.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.vos.actuator.update.OtaChannelPolicy.AcceptOutcome;
import com.vos.actuator.update.OtaChannelPolicy.ChannelHealth;
import com.vos.actuator.update.OtaChannelPolicy.HealthReport;
import com.vos.actuator.update.OtaChannelPolicy.RollbackDecision;
import com.vos.actuator.update.OtaChannelPolicy.RollbackOutcome;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Before;
import org.junit.Test;

/**
 * Unit tests for {@link OtaChannelPolicy} and {@link OtaReleaseManifest} (M4-IMG-03 #181,
 * M4-IMG-04 #182, decision 41).
 */
public final class OtaChannelPolicyTest {
    private static final String KEY = "vos-release-test-key";
    private static final long H = 3600L * 1000;
    private static final long T0 = 1_800_000_000_000L;
    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private final List<Map<String, Object>> audit = new ArrayList<>();
    private final AtomicLong now = new AtomicLong(T0);
    private OtaChannelPolicy policy;

    @Before
    public void setUp() {
        policy = new OtaChannelPolicy(KEY, audit::add, now::get);
    }

    private static OtaReleaseManifest release(long vc, long upstreamAt, long builtAt, String key, long minNoWipe) {
        return new OtaReleaseManifest(vc, "1." + vc, "2026110" + vc, upstreamAt, builtAt, SHA, key,
                "2026-11-05", minNoWipe);
    }

    private static OtaReleaseManifest release(long vc) {
        return release(vc, T0 + vc * H, T0 + vc * H + H, KEY, 0);
    }

    // ---- constants ----

    @Test
    public void decision41Constants() {
        assertEquals(3, OtaChannelPolicy.MAX_RETAINED_RELEASES);
        assertEquals(259_200_000L, OtaChannelPolicy.TARGET_LAG_MS);
    }

    // ---- manifest validation ----

    @Test
    public void manifestValidation() {
        assertRejects(() -> new OtaReleaseManifest(0, "v", "u", T0, T0, SHA, KEY, "2026-11-05", 0));
        assertRejects(() -> new OtaReleaseManifest(1, " ", "u", T0, T0, SHA, KEY, "2026-11-05", 0));
        assertRejects(() -> new OtaReleaseManifest(1, "v", "", T0, T0, SHA, KEY, "2026-11-05", 0));
        assertRejects(() -> new OtaReleaseManifest(1, "v", "u", T0, T0 - 1, SHA, KEY, "2026-11-05", 0));
        assertRejects(() -> new OtaReleaseManifest(1, "v", "u", T0, T0, SHA.toUpperCase(), KEY, "2026-11-05", 0));
        assertRejects(() -> new OtaReleaseManifest(1, "v", "u", T0, T0, SHA.substring(1), KEY, "2026-11-05", 0));
        assertRejects(() -> new OtaReleaseManifest(1, "v", "u", T0, T0, SHA, " ", "2026-11-05", 0));
        assertRejects(() -> new OtaReleaseManifest(1, "v", "u", T0, T0, SHA, KEY, "2026-13-05", 0));
        assertRejects(() -> new OtaReleaseManifest(1, "v", "u", T0, T0, SHA, KEY, "20261105", 0));
        assertRejects(() -> new OtaReleaseManifest(1, "v", "u", T0, T0, SHA, KEY, "2026-11-05", 2));
        new OtaReleaseManifest(1, "v", "u", T0, T0, SHA, KEY, "2026-11-05", 1);
    }

    // ---- retention & signing ----

    @Test
    public void retainsOnlyLastThreeNewestFirst() {
        for (long vc = 1; vc <= 5; vc++) {
            assertTrue(policy.accept(release(vc), true).accepted());
        }
        List<OtaReleaseManifest> r = policy.retainedReleases();
        assertEquals(3, r.size());
        assertEquals(5, r.get(0).versionCode());
        assertEquals(4, r.get(1).versionCode());
        assertEquals(3, r.get(2).versionCode());
    }

    @Test
    public void refusesUnsignedForeignKeyAndNonMonotonic() {
        assertEquals(AcceptOutcome.REFUSED_UNSIGNED, policy.accept(release(1), false).outcome());
        assertEquals(AcceptOutcome.REFUSED_FOREIGN_KEY,
                policy.accept(release(1, T0, T0, "someone-else", 0), true).outcome());
        assertTrue(policy.accept(release(5), true).accepted());
        assertEquals(AcceptOutcome.REFUSED_NON_MONOTONIC, policy.accept(release(5), true).outcome());
        assertEquals(AcceptOutcome.REFUSED_NON_MONOTONIC, policy.accept(release(4), true).outcome());
        assertEquals(1, policy.retainedReleases().size());
        assertEquals(5, audit.size());
        assertEquals("ota.release_offer", audit.get(0).get("event"));
        assertEquals("REFUSED_UNSIGNED", audit.get(0).get("outcome"));
        assertEquals("REFUSED_FOREIGN_KEY", audit.get(1).get("outcome"));
    }

    @Test
    public void nonMonotonicRefusedEvenAfterOlderReleaseEvicted() {
        for (long vc = 1; vc <= 4; vc++) {
            policy.accept(release(vc), true);
        }
        // vc 1 was evicted, but must never be re-accepted.
        assertEquals(AcceptOutcome.REFUSED_NON_MONOTONIC, policy.accept(release(1), true).outcome());
    }

    @Test
    public void blankPinnedKeyRejected() {
        assertRejects(() -> new OtaChannelPolicy(" ", m -> { }, () -> T0));
    }

    // ---- miss rule (M4-IMG-03 #181) ----

    @Test
    public void builtWithin72hIsOnTimeAndNotAudited() {
        long upstream = T0 - 100 * H;
        policy.accept(release(1, upstream, upstream + 72 * H, KEY, 0), true);
        audit.clear();
        HealthReport r = policy.evaluateMissRule(upstream);
        assertEquals(ChannelHealth.ON_TIME, r.health());
        assertEquals(72 * H, r.lagMs());
        assertNull(r.ownerNotice());
        assertFalse(r.overTarget());
        assertTrue(audit.isEmpty());
    }

    @Test
    public void builtAfter72hIsDelayedWithNoticeAndAudit() {
        long upstream = T0 - 200 * H;
        policy.accept(release(1, upstream, upstream + 72 * H + 1, KEY, 0), true);
        audit.clear();
        HealthReport r = policy.evaluateMissRule(upstream);
        assertEquals(ChannelHealth.DELAYED_OVER_72H, r.health());
        assertTrue(r.ownerNotice().contains("72-hour target"));
        assertEquals(1, audit.size());
        assertEquals("ota.miss_rule", audit.get(0).get("event"));
        assertEquals("DELAYED_OVER_72H", audit.get(0).get("health"));
        assertEquals(1L, audit.get(0).get("version_code"));
    }

    @Test
    public void noBuildForNewUpstreamUnder72hIsOnTimePending() {
        policy.accept(release(1, T0 - 500 * H, T0 - 499 * H, KEY, 0), true);
        audit.clear();
        HealthReport r = policy.evaluateMissRule(T0 - 10 * H);
        assertEquals(ChannelHealth.ON_TIME, r.health());
        assertEquals(10 * H, r.lagMs());
        assertTrue(audit.isEmpty());
    }

    @Test
    public void noBuildForUpstreamOver72hIsMissedWithNoticeAndAudit() {
        policy.accept(release(1, T0 - 500 * H, T0 - 499 * H, KEY, 0), true);
        audit.clear();
        long upstream = T0 - 73 * H;
        HealthReport r = policy.evaluateMissRule(upstream);
        assertEquals(ChannelHealth.MISSED_UPSTREAM, r.health());
        assertEquals(73 * H, r.lagMs());
        assertTrue(r.ownerNotice().contains("73 hours ago"));
        assertTrue(r.ownerNotice().contains("72-hour"));
        assertEquals(1, audit.size());
        assertEquals("MISSED_UPSTREAM", audit.get(0).get("health"));
        assertEquals(upstream, audit.get(0).get("upstream_published_at_ms"));
    }

    @Test
    public void emptyChannelUsesWallClock() {
        now.set(T0 + 80 * H);
        assertEquals(ChannelHealth.MISSED_UPSTREAM, policy.evaluateMissRule(T0).health());
        now.set(T0 + 72 * H);
        assertEquals(ChannelHealth.ON_TIME, policy.evaluateMissRule(T0).health());
    }

    @Test
    public void missRuleUsesEarliestCoveringBuild() {
        long upstream = T0 - 300 * H;
        policy.accept(release(1, upstream, upstream + 100 * H, KEY, 0), true); // late
        policy.accept(release(2, upstream, upstream + 120 * H, KEY, 0), true); // respin
        HealthReport r = policy.evaluateMissRule(upstream);
        assertEquals(ChannelHealth.DELAYED_OVER_72H, r.health());
        assertEquals(100 * H, r.lagMs());
    }

    // ---- rollback (M4-IMG-04 #182) ----

    private void acceptThree() {
        policy.accept(release(10), true);
        policy.accept(release(11), true);
        policy.accept(release(12, T0 + 12 * H, T0 + 13 * H, KEY, 10), true);
        audit.clear();
    }

    @Test
    public void rollbackWithinWindowCompatibleIsNoWipe() {
        acceptThree();
        RollbackDecision d = policy.evaluateRollback(12, 11, true);
        assertEquals(RollbackOutcome.PERMITTED_NO_WIPE, d.outcome());
        assertFalse(d.wipeRequired());
        assertTrue(d.permitted());
        assertEquals(RollbackOutcome.PERMITTED_NO_WIPE, policy.evaluateRollback(12, 10, true).outcome());
        assertEquals(2, audit.size());
        assertEquals("ota.rollback_check", audit.get(0).get("event"));
        assertEquals("PERMITTED_NO_WIPE", audit.get(0).get("outcome"));
    }

    @Test
    public void rollbackOlderThanThreeBuildWindowRefused() {
        policy.accept(release(9), true);
        acceptThree(); // 9 evicted
        RollbackDecision d = policy.evaluateRollback(12, 9, true);
        assertEquals(RollbackOutcome.REFUSED_OUTSIDE_WINDOW, d.outcome());
        assertFalse(d.permitted());
        assertEquals(RollbackOutcome.REFUSED_OUTSIDE_WINDOW, policy.evaluateRollback(12, 9, true, true).outcome());
        assertEquals(2, audit.size());
    }

    @Test
    public void incompatibleRollbackRefusedUnlessWipeAccepted() {
        acceptThree();
        RollbackDecision refused = policy.evaluateRollback(12, 11, false);
        assertEquals(RollbackOutcome.REFUSED_REQUIRES_WIPE, refused.outcome());
        assertTrue(refused.wipeRequired());
        assertFalse(refused.permitted());

        RollbackDecision withWipe = policy.evaluateRollback(12, 11, false, true);
        assertEquals(RollbackOutcome.PERMITTED_WITH_WIPE, withWipe.outcome());
        assertTrue(withWipe.wipeRequired());
        assertTrue(withWipe.permitted());
        assertEquals(Boolean.TRUE, audit.get(1).get("owner_accepts_wipe"));
    }

    @Test
    public void dataMigrationFloorForcesWipe() {
        policy.accept(release(10), true);
        policy.accept(release(11), true);
        policy.accept(release(12, T0 + 12 * H, T0 + 13 * H, KEY, 11), true); // data format bump at 11
        assertEquals(RollbackOutcome.PERMITTED_NO_WIPE, policy.evaluateRollback(12, 11, true).outcome());
        assertEquals(RollbackOutcome.REFUSED_REQUIRES_WIPE, policy.evaluateRollback(12, 10, true).outcome());
    }

    @Test
    public void rollbackToSameOrNewerRefused() {
        acceptThree();
        assertEquals(RollbackOutcome.REFUSED_NOT_OLDER, policy.evaluateRollback(11, 11, true).outcome());
        assertEquals(RollbackOutcome.REFUSED_NOT_OLDER, policy.evaluateRollback(11, 12, true).outcome());
    }

    @Test
    public void unknownCurrentBuildRefused() {
        acceptThree();
        assertEquals(RollbackOutcome.REFUSED_UNKNOWN_CURRENT, policy.evaluateRollback(99, 11, true).outcome());
    }

    @Test
    public void everyRollbackCheckIsAudited() {
        acceptThree();
        policy.evaluateRollback(12, 11, true);
        policy.evaluateRollback(12, 1, true);
        policy.evaluateRollback(12, 11, false);
        policy.evaluateRollback(11, 12, true);
        assertEquals(4, audit.size());
        for (Map<String, Object> e : audit) {
            assertEquals("ota.rollback_check", e.get("event"));
            assertTrue(e.containsKey("outcome"));
            assertTrue(e.containsKey("reason"));
            assertEquals(T0, e.get("at_ms"));
        }
    }

    private static void assertRejects(Runnable r) {
        try {
            r.run();
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }
}
