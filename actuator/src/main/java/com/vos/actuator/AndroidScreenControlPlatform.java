package com.vos.actuator;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Context;
import android.os.PowerManager;
import android.provider.Settings;
import com.vos.actuator.screen.ScreenControl;

/**
 * Android platform adapter for {@link ScreenControl.Platform} (M2-SCREEN-01 #59/#60).
 *
 * <p>Decision 2 invariant: {@link #wakeScreen()} uses a short non-unlocking screen wake lock (never
 * requests keyguard dismissal), and {@link #sleepViaAccessibilityLock()} delegates to
 * {@link HandsService#performGlobalAction} with {@code GLOBAL_ACTION_LOCK_SCREEN}.
 */
final class AndroidScreenControlPlatform implements ScreenControl.Platform {
    private static final String WAKE_TAG = "vos:screen_wake";
    private static final String KEEP_AWAKE_TAG = "vos:keep_awake";

    private final Context context;
    private final PowerManager powerManager;
    private final KeyguardManager keyguardManager;
    private PowerManager.WakeLock keepAwakeLock;

    AndroidScreenControlPlatform(Context context) {
        this.context = context.getApplicationContext();
        this.powerManager = this.context.getSystemService(PowerManager.class);
        this.keyguardManager = this.context.getSystemService(KeyguardManager.class);
    }

    @Override
    public boolean isInteractive() {
        return powerManager != null && powerManager.isInteractive();
    }

    @Override
    public boolean isKeyguardLocked() {
        return keyguardManager == null || keyguardManager.isKeyguardLocked();
    }

    @Override
    @SuppressWarnings("deprecation")
    public boolean wakeScreen() {
        if (powerManager == null) {
            return false;
        }
        try {
            PowerManager.WakeLock wl = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    WAKE_TAG);
            wl.acquire(3_000L);
            if (wl.isHeld()) {
                wl.release();
            }
            return powerManager.isInteractive();
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public boolean sleepViaAccessibilityLock() {
        HandsService hands = HandsService.connected();
        return hands != null && hands.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
    }

    @Override
    @SuppressWarnings("deprecation")
    public synchronized boolean setKeepAwake(boolean enabled) {
        if (powerManager == null) {
            return false;
        }
        try {
            if (enabled) {
                if (keepAwakeLock == null) {
                    keepAwakeLock = powerManager.newWakeLock(
                            PowerManager.SCREEN_DIM_WAKE_LOCK, KEEP_AWAKE_TAG);
                    keepAwakeLock.setReferenceCounted(false);
                }
                if (!keepAwakeLock.isHeld()) {
                    keepAwakeLock.acquire(ScreenControl.MAX_KEEP_AWAKE_MS);
                }
                return keepAwakeLock.isHeld();
            } else {
                if (keepAwakeLock != null && keepAwakeLock.isHeld()) {
                    keepAwakeLock.release();
                }
                return true;
            }
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public synchronized boolean isKeepAwakeActive() {
        return keepAwakeLock != null && keepAwakeLock.isHeld();
    }

    @Override
    public int getBrightness() {
        try {
            return Settings.System.getInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS);
        } catch (Settings.SettingNotFoundException | RuntimeException e) {
            return -1;
        }
    }

    @Override
    public Boolean isAutoBrightness() {
        try {
            int mode = Settings.System.getInt(
                    context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE);
            return mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC;
        } catch (Settings.SettingNotFoundException | RuntimeException e) {
            return null;
        }
    }

    @Override
    public boolean setBrightness(int level) {
        if (!Settings.System.canWrite(context)) {
            throw new SecurityException("WRITE_SETTINGS not granted");
        }
        return Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, level);
    }

    @Override
    public boolean setAutoBrightness(boolean enabled) {
        if (!Settings.System.canWrite(context)) {
            throw new SecurityException("WRITE_SETTINGS not granted");
        }
        return Settings.System.putInt(
                context.getContentResolver(),
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                enabled ? Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                        : Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
    }

    @Override
    public long getScreenOffTimeoutMs() {
        try {
            return Settings.System.getLong(context.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT);
        } catch (Settings.SettingNotFoundException | RuntimeException e) {
            return -1L;
        }
    }

    @Override
    public boolean setScreenOffTimeoutMs(long timeoutMs) {
        if (!Settings.System.canWrite(context)) {
            throw new SecurityException("WRITE_SETTINGS not granted");
        }
        return Settings.System.putLong(context.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, timeoutMs);
    }
}
