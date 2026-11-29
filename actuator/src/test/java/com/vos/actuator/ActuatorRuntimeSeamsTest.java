package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.mode.ModeController;
import com.vos.actuator.mode.ModeSource;
import com.vos.actuator.trust.OwnerPresence;
import com.vos.vtb.VtbBinderAuth;
import com.vos.vtb.VtbCallerIdentity;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Pure-JVM coverage for the ActuatorApp runtime seams: {@link AndroidRevertScheduler},
 * {@link AndroidVtbCallerResolver}, {@link AndroidAlarmScheduler}, the {@link ModeController.Hooks} audit
 * lines and {@link ActuatorApp#evaluateOwnerPresence}. The Android calls stay behind each adapter's seam.
 */
public class ActuatorRuntimeSeamsTest {

    // ---- AndroidRevertScheduler ----------------------------------------------------------------

    private static final class FakePoster implements AndroidRevertScheduler.Poster {
        final List<Runnable> posted = new ArrayList<>();
        final List<Long> delays = new ArrayList<>();
        final List<Runnable> removed = new ArrayList<>();

        @Override
        public void postDelayed(Runnable r, long delayMs) {
            posted.add(r);
            delays.add(delayMs);
        }

        @Override
        public void removeCallbacks(Runnable r) {
            removed.add(r);
            posted.remove(r);
        }
    }

    @Test
    public void revertSchedulerPostsAndRunsOnce() {
        FakePoster poster = new FakePoster();
        AndroidRevertScheduler s = new AndroidRevertScheduler(poster);
        int[] runs = {0};
        s.scheduleRevert("boost", 60_000L, () -> runs[0]++);
        assertEquals(1, poster.posted.size());
        assertEquals(Long.valueOf(60_000L), poster.delays.get(0));
        assertEquals(1, s.pendingCount());

        Runnable r = poster.posted.get(0);
        r.run();
        assertEquals(1, runs[0]);
        assertEquals(0, s.pendingCount());
        r.run(); // a stale second delivery is ignored
        assertEquals(1, runs[0]);
    }

    @Test
    public void revertSchedulerReplacesSameTokenAndKeepsOthers() {
        FakePoster poster = new FakePoster();
        AndroidRevertScheduler s = new AndroidRevertScheduler(poster);
        List<String> ran = new ArrayList<>();
        s.scheduleRevert("boost", 1_000L, () -> ran.add("first"));
        Runnable first = poster.posted.get(0);
        s.scheduleRevert("boost", 2_000L, () -> ran.add("second"));
        s.scheduleRevert("awake", 3_000L, () -> ran.add("awake"));

        assertTrue(poster.removed.contains(first));
        assertEquals(2, s.pendingCount());
        first.run(); // the replaced runnable must not fire even if the Handler already dequeued it
        assertTrue(ran.isEmpty());

        for (Runnable r : new ArrayList<>(poster.posted)) {
            r.run();
        }
        assertEquals(List.of("second", "awake"), ran);
    }

    @Test
    public void revertSchedulerCancelRemovesAndIgnoresUnknownOrNull() {
        FakePoster poster = new FakePoster();
        AndroidRevertScheduler s = new AndroidRevertScheduler(poster);
        int[] runs = {0};
        s.scheduleRevert("awake", 5_000L, () -> runs[0]++);
        Runnable r = poster.posted.get(0);
        s.cancelRevert("awake");
        s.cancelRevert("unknown");
        s.cancelRevert(null);
        assertEquals(0, s.pendingCount());
        assertEquals(List.of(r), poster.removed);
        r.run();
        assertEquals(0, runs[0]);

        s.scheduleRevert(null, 1L, () -> runs[0]++);
        s.scheduleRevert("x", 1L, null);
        assertEquals(0, s.pendingCount());
    }

    @Test
    public void revertSchedulerClampsNegativeDelay() {
        assertEquals(0L, AndroidRevertScheduler.clampDelay(-5L));
        assertEquals(0L, AndroidRevertScheduler.clampDelay(0L));
        assertEquals(7L, AndroidRevertScheduler.clampDelay(7L));
        FakePoster poster = new FakePoster();
        new AndroidRevertScheduler(poster).scheduleRevert("t", -100L, () -> { });
        assertEquals(Long.valueOf(0L), poster.delays.get(0));
    }

    // ---- AndroidVtbCallerResolver --------------------------------------------------------------

    private static final byte[] CERT = "fake-der-signing-cert".getBytes(StandardCharsets.US_ASCII);

    private static String sha256Hex(byte[] b) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) {
            sb.append(String.format("%02x", x));
        }
        return sb.toString();
    }

    private static AndroidVtbCallerResolver.Lookup lookup(
            String[] packages, byte[][] signers, boolean permission) {
        return new AndroidVtbCallerResolver.Lookup() {
            @Override
            public String[] packagesForUid(int uid) {
                return packages;
            }

            @Override
            public byte[][] apkSigners(String packageName) {
                return signers;
            }

            @Override
            public boolean bindPermissionGranted(String packageName) {
                return permission;
            }
        };
    }

    @Test
    public void certHexIsLowercaseSha256OfTheSingleSigner() throws Exception {
        String hex = AndroidVtbCallerResolver.certSha256Hex(new byte[][] {CERT});
        assertEquals(sha256Hex(CERT), hex);
        assertEquals(64, hex.length());
        assertTrue(hex.matches("[0-9a-f]{64}"));
        assertEquals("00ff7f80", AndroidVtbCallerResolver.toHex(new byte[] {0, (byte) 0xff, 0x7f, (byte) 0x80}));
    }

    @Test
    public void certHexRefusesZeroOrMultipleOrEmptySigners() {
        assertNull(AndroidVtbCallerResolver.certSha256Hex(null));
        assertNull(AndroidVtbCallerResolver.certSha256Hex(new byte[0][]));
        assertNull(AndroidVtbCallerResolver.certSha256Hex(new byte[][] {CERT, CERT}));
        assertNull(AndroidVtbCallerResolver.certSha256Hex(new byte[][] {null}));
        assertNull(AndroidVtbCallerResolver.certSha256Hex(new byte[][] {new byte[0]}));
    }

    @Test
    public void singlePackageRefusesSharedOrMissingUid() {
        assertEquals("com.example.tool", AndroidVtbCallerResolver.singlePackage(new String[] {"com.example.tool"}));
        assertNull(AndroidVtbCallerResolver.singlePackage(null));
        assertNull(AndroidVtbCallerResolver.singlePackage(new String[0]));
        assertNull(AndroidVtbCallerResolver.singlePackage(new String[] {"a.b", "c.d"}));
        assertNull(AndroidVtbCallerResolver.singlePackage(new String[] {" "}));
        assertNull(AndroidVtbCallerResolver.singlePackage(new String[] {null}));
    }

    @Test
    public void resolverBuildsIdentityFromPackageCertAndPermission() throws Exception {
        VtbCallerIdentity id = new AndroidVtbCallerResolver(
                lookup(new String[] {"com.example.tool"}, new byte[][] {CERT}, true)).resolve(10123);
        assertNotNull(id);
        assertEquals(10123, id.uid());
        assertEquals("com.example.tool", id.packageName());
        assertEquals(sha256Hex(CERT), id.certSha256());
        assertTrue(id.bindPermissionGranted());

        VtbCallerIdentity noPerm = AndroidVtbCallerResolver.resolveWith(
                10124, lookup(new String[] {"com.example.tool"}, new byte[][] {CERT}, false));
        assertFalse(noPerm.bindPermissionGranted());
    }

    @Test
    public void resolverReturnsNullOnEveryFailure() {
        byte[][] one = {CERT};
        assertNull(AndroidVtbCallerResolver.resolveWith(1, lookup(null, one, true)));
        assertNull(AndroidVtbCallerResolver.resolveWith(1, lookup(new String[] {"a.b", "c.d"}, one, true)));
        assertNull(AndroidVtbCallerResolver.resolveWith(1, lookup(new String[] {"a.b"}, null, true)));
        assertNull(AndroidVtbCallerResolver.resolveWith(1, lookup(new String[] {"a.b"}, new byte[][] {CERT, CERT}, true)));
        assertNull(AndroidVtbCallerResolver.resolveWith(-1, lookup(new String[] {"a.b"}, one, true)));
        assertNull(AndroidVtbCallerResolver.resolveWith(1, null));

        AndroidVtbCallerResolver.Lookup throwing = new AndroidVtbCallerResolver.Lookup() {
            @Override
            public String[] packagesForUid(int uid) {
                return new String[] {"a.b"};
            }

            @Override
            public byte[][] apkSigners(String packageName) throws Exception {
                throw new Exception("NameNotFoundException");
            }

            @Override
            public boolean bindPermissionGranted(String packageName) {
                return true;
            }
        };
        assertNull(AndroidVtbCallerResolver.resolveWith(1, throwing));
        AndroidVtbCallerResolver.Lookup throwingUid = lookup(null, one, true);
        assertNull(new AndroidVtbCallerResolver(new AndroidVtbCallerResolver.Lookup() {
            @Override
            public String[] packagesForUid(int uid) {
                throw new SecurityException("no");
            }

            @Override
            public byte[][] apkSigners(String packageName) throws Exception {
                return throwingUid.apkSigners(packageName);
            }

            @Override
            public boolean bindPermissionGranted(String packageName) {
                return true;
            }
        }).resolve(1));
    }

    @Test
    public void resolvedIdentityPassesBinderAuthAgainstAPinnedCert() throws Exception {
        String cert = sha256Hex(CERT);
        AndroidVtbCallerResolver resolver = new AndroidVtbCallerResolver(
                lookup(new String[] {"com.example.agent"}, new byte[][] {CERT}, true));
        VtbBinderAuth auth = VtbBinderAuth.forOsAgent("com.example.agent", cert, resolver, (e, f) -> { });
        assertEquals(VtbBinderAuth.Status.OK, auth.authorize(10200, "com.example.agent"));
        assertEquals(VtbBinderAuth.Status.PACKAGE_MISMATCH, auth.authorize(10200, "com.example.other"));

        AndroidVtbCallerResolver foreign = new AndroidVtbCallerResolver(lookup(
                new String[] {"com.example.agent"},
                new byte[][] {"other".getBytes(StandardCharsets.US_ASCII)}, true));
        VtbBinderAuth auth2 = VtbBinderAuth.forOsAgent("com.example.agent", cert, foreign, (e, f) -> { });
        assertEquals(VtbBinderAuth.Status.FOREIGN_SIGNATURE, auth2.authorize(10200, "com.example.agent"));

        AndroidVtbCallerResolver shared = new AndroidVtbCallerResolver(
                lookup(new String[] {"com.example.agent", "com.example.x"}, new byte[][] {CERT}, true));
        VtbBinderAuth auth3 = VtbBinderAuth.forOsAgent("com.example.agent", cert, shared, (e, f) -> { });
        assertEquals(VtbBinderAuth.Status.UNKNOWN_CALLER, auth3.authorize(10200, "com.example.agent"));
    }

    // ---- AndroidAlarmScheduler -----------------------------------------------------------------

    private static final class FakeAlarms implements AndroidAlarmScheduler.Backend {
        boolean available = true;
        boolean canExact = true;
        boolean exactThrows = false;
        boolean canExactThrows = false;
        final List<String> calls = new ArrayList<>();

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public boolean canScheduleExact() {
            if (canExactThrows) {
                throw new IllegalStateException("boom");
            }
            return canExact;
        }

        @Override
        public void setAlarmClock(String id, long atWallMs) {
            if (exactThrows) {
                throw new SecurityException("exact");
            }
            calls.add("clock:" + id + "@" + atWallMs);
        }

        @Override
        public void setExactAndAllowWhileIdle(String id, long atWallMs) {
            if (exactThrows) {
                throw new SecurityException("exact");
            }
            calls.add("exact:" + id + "@" + atWallMs);
        }

        @Override
        public void setAndAllowWhileIdle(String id, long atWallMs) {
            calls.add("inexact:" + id + "@" + atWallMs);
        }

        @Override
        public void cancel(String id) {
            calls.add("cancel:" + id);
        }
    }

    @Test
    public void alarmStrategyTable() {
        assertEquals(AndroidAlarmScheduler.Strategy.UNAVAILABLE, AndroidAlarmScheduler.chooseStrategy(false, true, true));
        assertEquals(AndroidAlarmScheduler.Strategy.ALARM_CLOCK, AndroidAlarmScheduler.chooseStrategy(true, true, true));
        assertEquals(AndroidAlarmScheduler.Strategy.EXACT_WHILE_IDLE, AndroidAlarmScheduler.chooseStrategy(true, true, false));
        assertEquals(AndroidAlarmScheduler.Strategy.INEXACT_WHILE_IDLE, AndroidAlarmScheduler.chooseStrategy(true, false, true));
        assertEquals(AndroidAlarmScheduler.Strategy.INEXACT_WHILE_IDLE, AndroidAlarmScheduler.chooseStrategy(true, false, false));
    }

    @Test
    public void alarmArmsExactWhenGrantedWithoutAudit() {
        FakeAlarms fake = new FakeAlarms();
        List<Map<String, Object>> audit = new ArrayList<>();
        AndroidAlarmScheduler s = new AndroidAlarmScheduler(fake, audit::add);
        assertEquals(AndroidAlarmScheduler.Strategy.ALARM_CLOCK, s.armAt("t1", 1000L, true));
        assertEquals(AndroidAlarmScheduler.Strategy.EXACT_WHILE_IDLE, s.armAt("i1", 2000L, false));
        assertEquals(List.of("clock:t1@1000", "exact:i1@2000"), fake.calls);
        assertTrue(audit.isEmpty());
    }

    @Test
    public void alarmFallsBackToInexactWithoutGrantAndAudits() {
        FakeAlarms fake = new FakeAlarms();
        fake.canExact = false;
        List<Map<String, Object>> audit = new ArrayList<>();
        AndroidAlarmScheduler s = new AndroidAlarmScheduler(fake, audit::add);
        assertEquals(AndroidAlarmScheduler.Strategy.INEXACT_WHILE_IDLE, s.armAt("t1", 1000L, true));
        assertEquals(List.of("inexact:t1@1000"), fake.calls);
        assertEquals(1, audit.size());
        assertEquals("timer.arm_inexact", audit.get(0).get("event"));
        assertEquals("exact_not_granted", audit.get(0).get("reason"));
        assertEquals(true, audit.get(0).get("alarm_clock"));
        assertEquals("t1", audit.get(0).get("id"));

        fake.canExact = true;
        fake.canExactThrows = true;
        assertEquals(AndroidAlarmScheduler.Strategy.INEXACT_WHILE_IDLE, s.armAt("t2", 5L, false));
    }

    @Test
    public void alarmFallsBackToInexactOnSecurityException() {
        FakeAlarms fake = new FakeAlarms();
        fake.exactThrows = true;
        List<Map<String, Object>> audit = new ArrayList<>();
        AndroidAlarmScheduler s = new AndroidAlarmScheduler(fake, audit::add);
        assertEquals(AndroidAlarmScheduler.Strategy.INEXACT_WHILE_IDLE, s.armAt("t1", 1000L, true));
        assertEquals(AndroidAlarmScheduler.Strategy.INEXACT_WHILE_IDLE, s.armAt("i1", 2000L, false));
        assertEquals(List.of("inexact:t1@1000", "inexact:i1@2000"), fake.calls);
        assertEquals("exact_security_exception", audit.get(0).get("reason"));
        assertEquals("exact_security_exception", audit.get(1).get("reason"));
    }

    @Test
    public void alarmWithoutAlarmManagerThrowsSoSchedulerRefusesAndDisarmIsNoop() {
        FakeAlarms fake = new FakeAlarms();
        fake.available = false;
        AndroidAlarmScheduler s = new AndroidAlarmScheduler(fake, null);
        try {
            s.armAt("t1", 1000L, true);
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertEquals("alarm_manager_unavailable", expected.getMessage());
        }
        s.disarm("t1");
        assertTrue(fake.calls.isEmpty());

        FakeAlarms ok = new FakeAlarms();
        AndroidAlarmScheduler s2 = new AndroidAlarmScheduler(ok, null);
        s2.disarm("t1");
        s2.disarm(null);
        assertEquals(List.of("cancel:t1"), ok.calls);
    }

    @Test
    public void alarmKeysAreStablePerId() {
        assertEquals("vos-timer://fire/t-1", AndroidAlarmScheduler.dataUri("t-1"));
        assertEquals("vos-timer://fire/a%3Ab", AndroidAlarmScheduler.dataUri("a:b"));
        assertEquals("vos-timer://fire/", AndroidAlarmScheduler.dataUri(null));
        assertEquals(AndroidAlarmScheduler.requestCode("t-1"), AndroidAlarmScheduler.requestCode("t-1"));
        assertEquals(0, AndroidAlarmScheduler.requestCode(null));
        assertEquals("invalid", AndroidAlarmScheduler.inexactAuditLine("bad id!", false, null).get("id"));
        assertEquals("", AndroidAlarmScheduler.inexactAuditLine("ok", false, null).get("reason"));
    }

    // ---- ModeController hooks ------------------------------------------------------------------

    private static ModeController controller(AtomicReference<String> stored, List<Map<String, Object>> audit) {
        ModeController.Hooks hooks = new ModeController.Hooks() {
            @Override public void releaseMicAndStopHotword(AgentMode newMode) { }
            @Override public void abortActiveWorkForPause(String sourceAuditName) { }

            @Override
            public void holdInternalTimers() {
                audit.add(ActuatorApp.modeTimersAuditLine(true));
            }

            @Override
            public void releaseHeldInternalTimers() {
                audit.add(ActuatorApp.modeTimersAuditLine(false));
            }

            @Override
            public void notifyQuietSuggestion(ModeController.QuietSuggestionReason reason, String detail) {
                audit.add(ActuatorApp.quietSuggestionAuditLine(reason, detail));
            }
        };
        return new ModeController(new ModeController.ModeStore() {
            @Override
            public String readModeWire() {
                return stored.get();
            }

            @Override
            public String writeModeWire(String modeWire, String sourceAuditName) {
                stored.set(modeWire);
                return null;
            }
        }, () -> false, hooks, () -> 0L, audit::add);
    }

    private static List<Object> events(List<Map<String, Object>> audit) {
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> m : audit) {
            out.add(m.get("event"));
        }
        return out;
    }

    @Test
    public void modeTimerAuditLines() {
        Map<String, Object> held = ActuatorApp.modeTimersAuditLine(true);
        assertEquals("mode.timers_held", held.get("event"));
        assertEquals("mode", held.get("audit_class"));
        assertEquals("mode.timers_released", ActuatorApp.modeTimersAuditLine(false).get("event"));
    }

    @Test
    public void quietSuggestionAuditLineCarriesReasonAndCleanDetail() {
        Map<String, Object> line = ActuatorApp.quietSuggestionAuditLine(
                ModeController.QuietSuggestionReason.NOISY_MIC, "  loud\ncafe  ");
        assertEquals("mode.quiet_suggestion", line.get("event"));
        assertEquals("noisy_mic", line.get("reason"));
        assertEquals("loud cafe", line.get("detail"));

        Map<String, Object> empty = ActuatorApp.quietSuggestionAuditLine(null, null);
        assertEquals("unknown", empty.get("reason"));
        assertEquals("", empty.get("detail"));

        String longDetail = "x".repeat(500);
        assertEquals(ActuatorApp.QUIET_DETAIL_MAX,
                ((String) ActuatorApp.quietSuggestionAuditLine(
                        ModeController.QuietSuggestionReason.OWNER_RULE, longDetail).get("detail")).length());
    }

    @Test
    public void modeHooksAuditOnPauseResumeAndQuietSuggestion() {
        AtomicReference<String> stored = new AtomicReference<>(null);
        List<Map<String, Object>> audit = new ArrayList<>();
        ModeController mc = controller(stored, audit);

        assertTrue(mc.suggestQuiet(ModeController.QuietSuggestionReason.CALENDAR_BUSY, "meeting"));
        assertTrue(events(audit).contains("mode.quiet_suggestion"));
        Map<String, Object> suggestion = null;
        for (Map<String, Object> m : audit) {
            if ("mode.quiet_suggestion".equals(m.get("event"))) {
                suggestion = m;
            }
        }
        assertEquals("calendar_busy", suggestion.get("reason"));
        assertEquals("meeting", suggestion.get("detail"));

        audit.clear();
        assertTrue(mc.requestModeChange(AgentMode.PAUSED, ModeSource.SETTINGS, false).allowed());
        assertTrue(events(audit).contains("mode.timers_held"));
        assertFalse(events(audit).contains("mode.timers_released"));

        audit.clear();
        assertTrue(mc.requestModeChange(AgentMode.FULL, ModeSource.SETTINGS, false).allowed());
        assertTrue(events(audit).contains("mode.timers_released"));
        assertFalse(events(audit).contains("mode.timers_held"));
    }

    @Test
    public void modeHooksHoldTimersWhenBootingIntoPaused() {
        AtomicReference<String> stored = new AtomicReference<>(AgentMode.PAUSED.wireValue());
        List<Map<String, Object>> audit = new ArrayList<>();
        controller(stored, audit);
        assertEquals(List.of("mode.timers_held"), events(audit));
    }

    // ---- evaluateOwnerPresence -----------------------------------------------------------------

    private static final int PANEL_ID = 3;
    private static final String PANEL_DESC = "fts_ts_panel";
    private static final String HEADSET = "AA:BB:CC:DD:EE:FF";

    @Test
    public void nullPresenceFailsClosed() {
        assertFalse(ActuatorApp.evaluateOwnerPresence(null, false, true));
        assertFalse(ActuatorApp.evaluateOwnerPresence(null, true, true));
    }

    @Test
    public void unwiredPresenceAllowsUnlockedInteractiveOnly() {
        OwnerPresence p = new OwnerPresence(() -> 0L, m -> { });
        assertTrue(ActuatorApp.evaluateOwnerPresence(p, false, true));
        assertFalse(ActuatorApp.evaluateOwnerPresence(p, false, false));
        assertFalse(ActuatorApp.evaluateOwnerPresence(p, true, true));
        assertFalse(ActuatorApp.evaluateOwnerPresence(p, true, false));
    }

    @Test
    public void pinnedPanelRequiresRecentPhysicalTouchWhenUnlocked() {
        AtomicLong clock = new AtomicLong(1_000L);
        OwnerPresence p = new OwnerPresence(clock::get, m -> { });
        assertTrue(p.pinPhysicalPanel(PANEL_ID, PANEL_DESC));
        assertTrue(p.isPanelPinned());
        p.onHumanUnlock();

        // Pinned but no touch yet: unlocked + interactive is no longer enough.
        assertFalse(ActuatorApp.evaluateOwnerPresence(p, false, true));

        assertTrue(p.onTouchEvent(PANEL_ID, PANEL_DESC, false, "a11y"));
        assertTrue(ActuatorApp.evaluateOwnerPresence(p, false, true));

        clock.addAndGet(OwnerPresence.HANDS_WINDOW_MS + 1);
        assertFalse(ActuatorApp.evaluateOwnerPresence(p, false, true));

        // An injected touch never refreshes presence.
        assertFalse(p.onTouchEvent(PANEL_ID, PANEL_DESC, true, "vos-inject"));
        assertFalse(ActuatorApp.evaluateOwnerPresence(p, false, true));
    }

    @Test
    public void allowlistedHeadsetRequiresUnbrokenAclWhenUnlocked() {
        OwnerPresence p = new OwnerPresence(() -> 5_000L, m -> { });
        p.setAllowlistedHeadsets(Set.of(HEADSET));
        // Allowlisted but never connected before a human unlock: required check fails.
        p.onHumanUnlock();
        assertFalse(ActuatorApp.evaluateOwnerPresence(p, false, true));

        // Connected before the human unlock: unbroken since unlock, so present.
        p.onAclConnected(HEADSET);
        p.onHumanUnlock();
        assertTrue(p.hasAnyUnbrokenHeadsetAcl());
        assertTrue(ActuatorApp.evaluateOwnerPresence(p, false, true));

        p.onAclDisconnected(HEADSET);
        p.onAclConnected(HEADSET); // reconnect after unlock does not restore leg (a)
        assertFalse(ActuatorApp.evaluateOwnerPresence(p, false, true));
    }

    @Test
    public void lockedPhoneFailsClosedEvenWithTrustedHeadsetOrPanel() {
        OwnerPresence p = new OwnerPresence(() -> 1L, m -> { });
        p.setAllowlistedHeadsets(Set.of(HEADSET));
        p.pinPhysicalPanel(PANEL_ID, PANEL_DESC);
        p.onAclConnected(HEADSET);
        p.onHumanUnlock();
        p.onTouchEvent(PANEL_ID, PANEL_DESC, false, "a11y");
        assertTrue(ActuatorApp.evaluateOwnerPresence(p, false, true));

        p.onDeviceLocked();
        assertTrue(p.hasAnyUnbrokenHeadsetAcl());
        assertFalse(p.check(OwnerPresence.SummonSource.PHONE_LOCKED, null).present());
        assertFalse(ActuatorApp.evaluateOwnerPresence(p, true, true));
        assertFalse(ActuatorApp.evaluateOwnerPresence(p, true, false));
    }

    @Test
    public void refusedVirtualPanelPinLeavesFallbackInPlace() {
        OwnerPresence p = new OwnerPresence(() -> 0L, m -> { });
        assertFalse(p.pinPhysicalPanel(PANEL_ID, "uinput-virtual"));
        assertFalse(p.isPanelPinned());
        assertTrue(ActuatorApp.evaluateOwnerPresence(p, false, true));
    }
}
