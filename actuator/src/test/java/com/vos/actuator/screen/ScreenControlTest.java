package com.vos.actuator.screen;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.FastTools;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class ScreenControlTest {
    private static final class FakePlatform implements ScreenControl.Platform {
        boolean interactive = false;
        boolean locked = true;
        boolean keepAwake = false;
        boolean autoBrightness = true;
        int brightness = 100;
        long timeoutMs = 60_000L;
        boolean wakeUnlocksBug = false;
        boolean throwSecurityOnWrite = false;
        boolean ignoreBrightnessWrite = false;

        @Override public boolean isInteractive() { return interactive; }
        @Override public boolean isKeyguardLocked() { return locked; }
        @Override public boolean wakeScreen() {
            interactive = true;
            if (wakeUnlocksBug) {
                locked = false;
            }
            return true;
        }
        @Override public boolean sleepViaAccessibilityLock() {
            interactive = false;
            locked = true;
            return true;
        }
        @Override public boolean setKeepAwake(boolean enabled) {
            keepAwake = enabled;
            return true;
        }
        @Override public boolean isKeepAwakeActive() { return keepAwake; }
        @Override public int getBrightness() { return brightness; }
        @Override public Boolean isAutoBrightness() { return autoBrightness; }
        @Override public boolean setBrightness(int level) {
            if (throwSecurityOnWrite) throw new SecurityException("no WRITE_SETTINGS");
            if (!ignoreBrightnessWrite) brightness = level;
            return true;
        }
        @Override public boolean setAutoBrightness(boolean enabled) {
            if (throwSecurityOnWrite) throw new SecurityException("no WRITE_SETTINGS");
            autoBrightness = enabled;
            return true;
        }
        @Override public long getScreenOffTimeoutMs() { return timeoutMs; }
        @Override public boolean setScreenOffTimeoutMs(long ms) {
            if (throwSecurityOnWrite) throw new SecurityException("no WRITE_SETTINGS");
            timeoutMs = ms;
            return true;
        }
    }

    private static final class FakeScheduler implements ScreenControl.RevertScheduler {
        final Map<String, Runnable> scheduled = new LinkedHashMap<>();

        @Override
        public void scheduleRevert(String token, long delayMs, Runnable onExpire) {
            scheduled.put(token, onExpire);
        }

        @Override
        public void cancelRevert(String token) {
            scheduled.remove(token);
        }

        void fire(String token) {
            Runnable r = scheduled.remove(token);
            if (r != null) {
                r.run();
            }
        }
    }

    @Test
    public void m2Screen01WakeNeverUnlocksSleepAndKeepAwakeRevert() {
        FakePlatform plat = new FakePlatform();
        FakeScheduler sched = new FakeScheduler();
        List<Map<String, Object>> audits = new ArrayList<>();
        ScreenControl ctrl = new ScreenControl(plat, sched, FastTools.AuditGate.OPEN, audits::add);

        // 1) Locked wake turns screen on, NEVER unlocks, verified by readback.
        ScreenControl.Outcome wakeLocked = ctrl.wake("t1");
        assertEquals(FastTools.Status.VERIFIED, wakeLocked.status());
        assertTrue(plat.interactive);
        assertTrue(plat.locked);

        // Keep-awake refused while locked.
        assertEquals(FastTools.Status.FAILED, ctrl.keepAwake("t1", 60_000L, "cook").status());
        assertFalse(plat.keepAwake);

        // If a broken platform unlocked during locked wake -> FAILED + violation audited.
        plat.interactive = false;
        plat.locked = true;
        plat.wakeUnlocksBug = true;
        assertEquals(FastTools.Status.FAILED, ctrl.wake("t1b").status());
        assertTrue(audits.stream().anyMatch(m -> "screen.locked_wake_violation".equals(m.get("event"))));
        plat.wakeUnlocksBug = false;

        // 2) Unlocked keep-awake ("keep it on while I cook") -> active, then reverts on timer.
        plat.locked = false;
        ScreenControl.Outcome ka = ctrl.keepAwake("t2", 120_000L, "cooking");
        assertEquals(FastTools.Status.VERIFIED, ka.status());
        assertTrue(plat.keepAwake);
        assertNotNull(ka.revertToken());
        sched.fire(ka.revertToken());
        assertFalse(plat.keepAwake);

        // 3) Sleep ("screen off") releases active keep-awake and confirms !interactive.
        ScreenControl.Outcome ka2 = ctrl.keepAwake("t3", 120_000L, "recipe");
        assertTrue(plat.keepAwake);
        ScreenControl.Outcome sleep = ctrl.sleep("t3");
        assertEquals(FastTools.Status.VERIFIED, sleep.status());
        assertFalse(plat.interactive);
        assertFalse(plat.keepAwake);
        assertFalse(sched.scheduled.containsKey(ka2.revertToken()));
    }

    @Test
    public void m2Screen01TemporaryBrightnessBoostAutoBrightnessTimeoutAndUndo() {
        FakePlatform plat = new FakePlatform();
        plat.locked = false;
        plat.interactive = true;
        plat.autoBrightness = true;
        plat.brightness = 90;
        plat.timeoutMs = 60_000L;

        FakeScheduler sched = new FakeScheduler();
        List<Map<String, Object>> audits = new ArrayList<>();
        ScreenControl ctrl = new ScreenControl(plat, sched, FastTools.AuditGate.OPEN, audits::add);

        // 1) "max brightness for a minute" -> disables auto, sets 255, reverts to auto=true & 90!
        ScreenControl.Outcome boost1 = ctrl.setBrightnessPercent("t1", 100, 60_000L);
        assertEquals(FastTools.Status.VERIFIED, boost1.status());
        assertEquals(255, plat.brightness);
        assertFalse(plat.autoBrightness);

        // Overlapping boost preserves ORIGINAL baseline (auto=true, 90), not 255!
        ScreenControl.Outcome boost2 = ctrl.setBrightnessPercent("t1", 80, 30_000L);
        assertEquals(FastTools.Status.VERIFIED, boost2.status());
        assertFalse(sched.scheduled.containsKey(boost1.revertToken()));
        sched.fire(boost2.revertToken());
        assertTrue(plat.autoBrightness);
        assertEquals(90, plat.brightness);

        // 2) "auto brightness off" + "screen timeout 5 minutes" + undo restores both!
        ScreenControl.Outcome autoOff = ctrl.setAutoBrightness("t2", false);
        assertEquals(FastTools.Status.VERIFIED, autoOff.status());
        assertFalse(plat.autoBrightness);

        ScreenControl.Outcome timeout5m = ctrl.setScreenTimeoutMs("t2", 300_000L);
        assertEquals(FastTools.Status.VERIFIED, timeout5m.status());
        assertEquals(300_000L, plat.timeoutMs);

        assertEquals(FastTools.Status.VERIFIED, ctrl.restorePrevious("t3", timeout5m.previousState()).status());
        assertEquals(60_000L, plat.timeoutMs);
        assertEquals(FastTools.Status.VERIFIED, ctrl.restorePrevious("t3", autoOff.previousState()).status());
        assertTrue(plat.autoBrightness);
    }

    @Test
    public void failsClosedOnAuditUnwritableSecurityExceptionRangeAndReadbackMismatch() {
        FakePlatform plat = new FakePlatform();
        plat.locked = false;
        plat.interactive = true;
        List<Map<String, Object>> audits = new ArrayList<>();

        // Unwritable audit fails closed without mutating brightness.
        ScreenControl closed = new ScreenControl(plat, ScreenControl.RevertScheduler.NOOP, () -> false, audits::add);
        assertEquals(FastTools.Status.FAILED, closed.setBrightnessPercent("t1", 50, 0L).status());
        assertEquals(100, plat.brightness);

        ScreenControl ctrl = new ScreenControl(plat, ScreenControl.RevertScheduler.NOOP, FastTools.AuditGate.OPEN, audits::add);
        // Out of range rejected.
        assertEquals(FastTools.Status.FAILED, ctrl.setBrightnessPercent("t1", 101, 0L).status());
        assertEquals(FastTools.Status.FAILED, ctrl.setScreenTimeoutMs("t1", 1_000L).status());

        // Missing WRITE_SETTINGS -> FAILED cleanly.
        plat.throwSecurityOnWrite = true;
        assertEquals(FastTools.Status.FAILED, ctrl.setBrightnessPercent("t1", 50, 0L).status());
        plat.throwSecurityOnWrite = false;

        // Oracle mismatch -> FAILED (P3 oracle over confession).
        plat.autoBrightness = false;
        plat.ignoreBrightnessWrite = true;
        assertEquals(FastTools.Status.FAILED, ctrl.setBrightnessPercent("t1", 100, 0L).status());
    }
}
