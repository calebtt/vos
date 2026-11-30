package com.vos.actuator;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.ImageView;
import com.vos.actuator.worklog.TakeoverController;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Hands (§3.1): global actions for shell_nav (FastTools), and the active window its oracle reads;
 * gestures, set-text and screenshots arrive in M3. It also draws the
 * generating / acting indicator (Shell Contract row 13) as an accessibility overlay, a window type
 * only an enabled accessibility service can add, so an app cannot remove it or draw over it as that
 * type. Main thread only.
 */
public final class HandsService extends AccessibilityService {
    static final String TAG = "VOS_INDICATOR";
    /** The connected service, or null while accessibility is off for VOS. */
    private static volatile HandsService connected;

    /** Status of S-09 observed-touch registration (API 34+ setObservedMotionEventSources). */
    private volatile String observedTouchStatus = "not_connected";
    private volatile String lastActivePackage = "(unknown)";
    private final AtomicInteger observedTouchEvents = new AtomicInteger(0);
    private long touchDownEventTimeMs = -1L;
    private boolean touchEscalatedForGesture;
    /** Single-thread off-looper worker for InputDevice.getDevice() lookups on ACTION_DOWN. */
    private final ExecutorService touchPresenceExecutor = newTouchPresenceExecutor();

    private static ExecutorService newTouchPresenceExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 1, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(16),
                r -> {
                    Thread t = new Thread(r, "vos-touch-presence");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.DiscardOldestPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    /** Minimum interval between paced takeScreenshot calls (S-10 #20 rate-limit guard). */
    static final long DEFAULT_SCREENSHOT_COOLDOWN_MS = 1_000L;
    static final int ERROR_PACED_COOLDOWN = -3;
    private long lastScreenshotUptimeMs = Long.MIN_VALUE;

    /** Metadata-only result of one S-10 AccessibilityService.takeScreenshot probe (never retains pixels). */
    public record ScreenshotProbeResult(
            boolean ok,
            int errorCode,
            long elapsedMs,
            int width,
            int height,
            boolean nonEmptyBuffer) { }

    private ImageView chip;
    private WindowManager.LayoutParams chipLayout;
    private boolean spinning;
    /** The spin's step: 20 a second is smooth enough for a 32 dp chip and redraws far less than every frame. */
    static final long SPIN_STEP_MS = 50;
    /**
     * The spin, one turn a second. Not an Animator: those follow the system animation scale, and with
     * "Remove animations" on they would never turn, while the indicator must keep moving to tell a
     * slow model from a hung one.
     */
    private final Runnable spinStep = new Runnable() {
        @Override
        public void run() {
            if (chip != null && spinning) {
                chip.setRotation((SystemClock.uptimeMillis() % 1000) * 0.36f);
                chip.postDelayed(this, SPIN_STEP_MS);
            }
        }
    };
    /** The state to log as drawn at the chip's next frame, or null; one listener, so changes while the screen is off do not pile up. */
    private Indicator.State drawPending;
    private final ViewTreeObserver.OnPreDrawListener drawLogger = new ViewTreeObserver.OnPreDrawListener() {
        @Override
        public boolean onPreDraw() {
            if (chip != null) {
                chip.getViewTreeObserver().removeOnPreDrawListener(this);
            }
            if (drawPending != null) {
                long now = SystemClock.uptimeMillis();
                if (drawPending == Indicator.State.ACTING && actingSetAt != 0 && actingShownAt == 0) {
                    actingShownAt = now;
                }
                Log.i(TAG, "indicator drawn state=" + drawPending + " t_up=" + now);
                drawPending = null;
            }
            return true;
        }
    };
    /**
     * ACTING stays on screen at least this long after its first frame, so even a tool that returns
     * within a frame is seen. Any state after it waits for the rest of that time, IDLE included (mid-
     * turn, no call is open while a tool runs); the owner's stop then still clears well inside
     * M1-IND-01's 300 ms.
     */
    static final long ACTING_MIN_MS = 100;
    private final Handler main = new Handler(Looper.getMainLooper());
    private long actingSetAt; // uptime ACTING was put on the chip, 0 while the chip is not ACTING
    private long actingShownAt; // uptime of ACTING's first drawn frame, 0 if none yet
    private Indicator.State held; // the state waiting for ACTING's minimum time, or null
    private final Runnable release = () -> {
        Indicator.State s = held;
        held = null;
        if (s != null) {
            show(s); // re-checks: ACTING's first frame may have come after the hold began
        }
    };

    static HandsService connected() {
        return connected;
    }

    /**
     * The active (focused) window's package, or null (shell_nav's oracle); a heads-up never has focus.
     * Note: {@code AccessibilityNodeInfo.recycle()} is deprecated since API 33 and a no-op on API 34+
     * ({@code minSdk = 34}), so the returned node is intentionally left to GC.
     */
    String activePackage() {
        android.view.accessibility.AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return null;
        }
        CharSequence pkg = root.getPackageName();
        return pkg == null ? null : pkg.toString();
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        connected = this;
        armObservedTouch();
        show(((ActuatorApp) getApplication()).indicator().state()); // a turn may already be open
    }

    /**
     * S-09 (#19): attempts non-consuming passive touchscreen observation via
     * {@code AccessibilityServiceInfo.setObservedMotionEventSources(SOURCE_TOUCHSCREEN)} (never
     * calling the consuming {@code setMotionEventSources}, which would swallow owner touches).
     * Reports the exact runtime availability ({@code armed_observed_touchscreen},
     * {@code unavailable:*}, or {@code denied:*}) without crashing on Tier S Android 15.
     */
    private void armObservedTouch() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            observedTouchStatus = "api_lt_34";
            return;
        }
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) {
            observedTouchStatus = "service_info_null";
            return;
        }
        try {
            java.lang.reflect.Method setter = AccessibilityServiceInfo.class.getMethod(
                    "setObservedMotionEventSources", int.class);
            setter.invoke(info, InputDevice.SOURCE_TOUCHSCREEN);
            setServiceInfo(info);
            observedTouchStatus = "armed_observed_touchscreen";
        } catch (NoSuchMethodException e) {
            observedTouchStatus = "unavailable:no_public_observed_api";
            Log.i(TAG, "S-09 setObservedMotionEventSources not present on API " + Build.VERSION.SDK_INT);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            observedTouchStatus = "denied:" + cause.getClass().getSimpleName();
            Log.i(TAG, "S-09 setObservedMotionEventSources rejected: " + observedTouchStatus);
        } catch (ReflectiveOperationException | RuntimeException e) {
            observedTouchStatus = "denied:" + e.getClass().getSimpleName();
            Log.i(TAG, "S-09 setObservedMotionEventSources failed: " + observedTouchStatus);
        }
    }

    String observedTouchStatus() {
        return observedTouchStatus;
    }

    int observedTouchCount() {
        return observedTouchEvents.get();
    }

    /**
     * Pure-JVM testable S-09 panel-only touch filter (§5.7): accepts only real touchscreen panel
     * events ({@code deviceId > 0}, {@code SOURCE_TOUCHSCREEN}), never virtual/injected devices
     * ({@code deviceId <= 0}).
     */
    static boolean isPanelTouchscreenEvent(int source, int deviceId) {
        return deviceId > 0
                && (source & InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN;
    }

    /**
     * Pure-JVM testable mapping from a real panel gesture's action + elapsed duration to a
     * {@link TakeoverController.Touch} (decision 34): {@code ACTION_CANCEL} maps to palm (stray),
     * {@code ACTION_UP} with {@code durationMs < STRAY_MAX_DURATION_MS} maps to a stray graze
     * (1.5 s pause), and {@code ACTION_UP}/{@code ACTION_MOVE} with
     * {@code durationMs >= STRAY_MAX_DURATION_MS} maps to a real owner takeover (cancels task).
     * Returns {@code null} when no dispatch should occur yet (e.g. initial {@code ACTION_DOWN} or
     * short {@code ACTION_MOVE}).
     */
    static TakeoverController.Touch classifyPanelTouch(int actionMasked, long durationMs, String pkg) {
        String safePkg = pkg == null || pkg.isBlank() ? "(unknown)" : pkg;
        long d = Math.max(0L, durationMs);
        if (actionMasked == MotionEvent.ACTION_CANCEL) {
            return TakeoverController.Touch.palm(safePkg);
        }
        if (actionMasked == MotionEvent.ACTION_UP) {
            boolean real = d >= TakeoverController.STRAY_MAX_DURATION_MS;
            return TakeoverController.Touch.tap(safePkg, d, real, "panel_touch");
        }
        if (actionMasked == MotionEvent.ACTION_MOVE && d >= TakeoverController.STRAY_MAX_DURATION_MS) {
            return TakeoverController.Touch.tap(safePkg, d, true, "panel_touch");
        }
        return null;
    }

    @Override
    public void onMotionEvent(MotionEvent event) {
        if (event == null || !isPanelTouchscreenEvent(event.getSource(), event.getDeviceId())) {
            return;
        }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            touchDownEventTimeMs = event.getEventTime();
            touchEscalatedForGesture = false;
            final int deviceId = event.getDeviceId();
            if (getApplication() instanceof ActuatorApp app && !touchPresenceExecutor.isShutdown()) {
                try {
                    touchPresenceExecutor.execute(() -> {
                        try {
                            InputDevice dev = InputDevice.getDevice(deviceId);
                            String desc = dev == null ? "" : dev.getDescriptor();
                            boolean virtual = dev != null && dev.isVirtual();
                            app.ownerPresence().onTouchEvent(deviceId, desc, virtual, "a11y_observed");
                        } catch (RuntimeException e) {
                            Log.w(TAG, "S-09 OwnerPresence touch forwarding failed: "
                                    + e.getClass().getSimpleName());
                        }
                    });
                } catch (RuntimeException e) {
                    Log.w(TAG, "S-09 OwnerPresence touch dispatch rejected: " + e.getClass().getSimpleName());
                }
            }
            return;
        }
        if (touchEscalatedForGesture) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                touchDownEventTimeMs = -1L;
                touchEscalatedForGesture = false;
            }
            return;
        }
        long durationMs = touchDownEventTimeMs >= 0L
                ? Math.max(0L, event.getEventTime() - touchDownEventTimeMs)
                : 0L;
        TakeoverController.Touch touch = classifyPanelTouch(action, durationMs, lastActivePackage);
        if (touch == null) {
            return;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            touchEscalatedForGesture = true;
        } else {
            touchDownEventTimeMs = -1L;
            touchEscalatedForGesture = false;
        }
        observedTouchEvents.incrementAndGet();
        try {
            ((ActuatorApp) getApplication()).takeoverController().onTouch(touch);
        } catch (RuntimeException e) {
            Log.w(TAG, "S-09 onMotionEvent forwarding failed: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Pure-JVM testable S-10 rate-limit pacer: returns remaining cooldown milliseconds ({@code 0}
     * when a new {@code takeScreenshot} call is permitted).
     */
    static long screenshotCooldownRemainingMs(long nowUptimeMs, long lastShotUptimeMs, long cooldownMs) {
        if (cooldownMs <= 0L || lastShotUptimeMs == Long.MIN_VALUE) {
            return 0L;
        }
        long elapsed = nowUptimeMs - lastShotUptimeMs;
        if (elapsed < 0L) {
            return 0L;
        }
        return elapsed >= cooldownMs ? 0L : (cooldownMs - elapsed);
    }

    /**
     * Paced S-10 wrapper around {@link #probeTakeScreenshot(Consumer)}: enforces
     * {@link #DEFAULT_SCREENSHOT_COOLDOWN_MS} so callers do not trip Android 15's
     * {@code ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT (3)} on back-to-back steps.
     */
    void probeTakeScreenshotPaced(Consumer<ScreenshotProbeResult> callback) {
        long wait;
        synchronized (this) {
            long now = SystemClock.elapsedRealtime();
            wait = screenshotCooldownRemainingMs(now, lastScreenshotUptimeMs, DEFAULT_SCREENSHOT_COOLDOWN_MS);
            if (wait == 0L) {
                lastScreenshotUptimeMs = now;
            }
        }
        if (wait > 0L) {
            callback.accept(new ScreenshotProbeResult(false, ERROR_PACED_COOLDOWN, wait, 0, 0, false));
            return;
        }
        probeTakeScreenshot(callback);
    }

    /**
     * S-10 (#20): invokes {@link AccessibilityService#takeScreenshot} and reports metadata only
     * (latency, dimensions, error code); immediately closes the {@link HardwareBuffer} and never
     * stores or transmits pixels.
     */
    void probeTakeScreenshot(Consumer<ScreenshotProbeResult> callback) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callback.accept(new ScreenshotProbeResult(false, -1, 0L, 0, 0, false));
            return;
        }
        final long startMs;
        synchronized (this) {
            startMs = SystemClock.elapsedRealtime();
            lastScreenshotUptimeMs = startMs;
        }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult screenshot) {
                    long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - startMs);
                    int w = 0;
                    int h = 0;
                    boolean nonEmpty = false;
                    HardwareBuffer buf = screenshot == null ? null : screenshot.getHardwareBuffer();
                    if (buf != null) {
                        try {
                            w = buf.getWidth();
                            h = buf.getHeight();
                            nonEmpty = w > 0 && h > 0;
                        } finally {
                            buf.close();
                        }
                    }
                    callback.accept(new ScreenshotProbeResult(true, 0, elapsed, w, h, nonEmpty));
                }

                @Override
                public void onFailure(int errorCode) {
                    long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - startMs);
                    callback.accept(new ScreenshotProbeResult(false, errorCode, elapsed, 0, 0, false));
                }
            });
        } catch (RuntimeException e) {
            long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - startMs);
            callback.accept(new ScreenshotProbeResult(false, -2, elapsed, 0, 0, false));
        }
    }

    @Override
    public boolean onUnbind(Intent intent) {
        // Accessibility turned off: the window token goes with the binding, so stop drawing now.
        if (connected == this) {
            connected = null;
        }
        remove();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (connected == this) { // a quick rebind may already have connected a new instance
            connected = null;
        }
        touchPresenceExecutor.shutdownNow();
        remove();
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        com.vos.actuator.ui.ScreenSettler settler = ((ActuatorApp) getApplication()).screenSettler();
        String pkg = event.getPackageName() == null ? "" : event.getPackageName().toString();
        long now = SystemClock.uptimeMillis();
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (!pkg.isEmpty() && !"com.android.systemui".equals(pkg)) {
                lastActivePackage = pkg;
            }
            settler.onWindowStateChanged(pkg, now);
        } else if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            // Ignore background SystemUI status-bar ticks (clock/signal/battery) so they do not
            // bump treeGeneration or starve quiescence while another app is in the foreground.
            if ("com.android.systemui".equals(pkg)) {
                return;
            }
            String region = event.getClassName() == null ? pkg : pkg + ":" + event.getClassName();
            settler.onContentChanged(pkg, region, now);
        }
    }

    @Override
    public void onInterrupt() {
    }

    /**
     * Draws the indicator's state: nothing when IDLE, else the chip, spinning while GENERATING. The
     * "indicator drawn" line (the eval's timing) is logged when the chip's next frame is about to be
     * drawn, or when its window is removed; a call that changes nothing logs nothing.
     */
    void show(Indicator.State state) {
        if (state != Indicator.State.ACTING && actingSetAt != 0) {
            long wait = (actingShownAt != 0 ? actingShownAt : actingSetAt) + ACTING_MIN_MS - SystemClock.uptimeMillis();
            if (wait > 0) {
                if (held == null) {
                    main.postDelayed(release, wait);
                }
                held = state;
                return;
            }
        }
        held = null;
        main.removeCallbacks(release);
        draw(state);
    }

    private void draw(Indicator.State state) {
        if (state == Indicator.State.IDLE) {
            if (remove()) {
                Log.i(TAG, "indicator drawn state=IDLE t_up=" + SystemClock.uptimeMillis());
            }
        } else {
            if (chip == null && !add()) {
                return; // the overlay cannot be drawn now; the notification title still carries the state
            }
            boolean generating = state == Indicator.State.GENERATING;
            if (generating) {
                actingSetAt = 0;
                actingShownAt = 0;
            } else if (actingSetAt == 0) {
                actingSetAt = SystemClock.uptimeMillis();
            }
            chip.setImageResource(generating ? R.drawable.ic_vos_generating : R.drawable.ic_vos_acting);
            chip.setContentDescription(getString(generating ? R.string.indicator_generating : R.string.indicator_acting));
            if (generating && !spinning) {
                spinning = true;
                chip.post(spinStep);
            } else if (!generating) {
                stopSpin();
            }
            logNextFrame(state);
        }
    }

    /** Logs "indicator drawn" just before the chip's next frame, for the latest state only. */
    private void logNextFrame(Indicator.State state) {
        if (drawPending == null) {
            chip.getViewTreeObserver().addOnPreDrawListener(drawLogger);
        }
        drawPending = state;
        chip.invalidate();
    }

    /** Adds the chip window; false (nothing added) if the system refuses, e.g. the service was just unbound. */
    private boolean add() {
        int size = Math.round(32 * getResources().getDisplayMetrics().density);
        int pad = size / 6;
        chip = new ImageView(this);
        chip.setBackgroundResource(R.drawable.bg_indicator);
        chip.setPadding(pad, pad, pad, pad);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.RIGHT;
        WindowManager wm = getSystemService(WindowManager.class);
        place(wm, lp);
        lp.setTitle("VOS indicator"); // what eval/m1/indicator.sh looks for in dumpsys window
        try {
            wm.addView(chip, lp);
        } catch (RuntimeException e) { // WindowManager.BadTokenException and the like: never crash the actuator
            Log.w(TAG, "indicator overlay not added: " + e.getClass().getSimpleName());
            chip = null;
            return false;
        }
        chipLayout = lp;
        return true;
    }

    /**
     * Just below the status bar and left of a navigation bar or cutout on the right (landscape), as
     * they are now.
     */
    private static void place(WindowManager wm, WindowManager.LayoutParams lp) {
        Insets in = wm.getCurrentWindowMetrics().getWindowInsets().getInsets(WindowInsets.Type.statusBars()
                | WindowInsets.Type.navigationBars() | WindowInsets.Type.displayCutout());
        lp.x = in.right + lp.width / 2;
        lp.y = in.top + lp.height / 4;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (chip != null) { // rotation moves the status bar, the navigation bar and the cutout
            WindowManager wm = getSystemService(WindowManager.class);
            place(wm, chipLayout);
            try {
                wm.updateViewLayout(chip, chipLayout);
            } catch (IllegalArgumentException ignored) {
                // the window went with the service
            }
        }
    }

    private void stopSpin() {
        spinning = false;
        if (chip != null) {
            chip.removeCallbacks(spinStep);
            chip.setRotation(0);
        }
    }

    /** Removes the chip's window; false if there was none. */
    private boolean remove() {
        if (chip == null) {
            return false;
        }
        stopSpin();
        drawPending = null; // the listener goes with the removed view; the next chip gets its own
        actingSetAt = 0;
        actingShownAt = 0;
        held = null;
        main.removeCallbacks(release);
        try {
            getSystemService(WindowManager.class).removeView(chip);
        } catch (IllegalArgumentException ignored) {
            // already gone with the service's windows
        }
        chip = null;
        chipLayout = null;
        return true;
    }
}
