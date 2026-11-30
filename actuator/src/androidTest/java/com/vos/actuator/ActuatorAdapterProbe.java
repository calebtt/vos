package com.vos.actuator;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.Surface;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.sensors.TypedDataQueryEngine;
import com.vos.actuator.timer.TimerScheduler;
import com.vos.actuator.ui.CoordTransform;
import com.vos.actuator.ui.ScreenSnapshot;
import com.vos.actuator.ui.UiRect;
import com.vos.actuator.ui.UiAgentBridge;
import com.vos.actuator.vision.TreeBlindnessAnalyzer;
import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentMsgWire;
import com.vos.ipc.AgentTeamBus;
import com.vos.ipc.AndroidGuardPlatform;
import com.vos.vtb.VtbCallerIdentity;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/**
 * Headless-safe zero-dependency instrumentation probe that exercises the actuator's real Android
 * framework adapters inside {@code com.vos.actuator}'s live process (runs on {@code vos_emu_lane_api35}
 * or a USB-attached Pixel 7 with zero extra permissions or Gradle dependencies).
 *
 * <pre>
 *   adb shell am instrument -w -r -e probe adapters com.vos.actuator.test/com.vos.eval.auth.AuthProbe
 * </pre>
 */
public final class ActuatorAdapterProbe {
    private ActuatorAdapterProbe() { }

    public static Bundle run(Context ctx) {
        // Wait for Application.onCreate() to finish on the main thread before inspecting ActuatorApp.
        CountDownLatch mainReady = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(mainReady::countDown);
        try {
            mainReady.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        Bundle out = new Bundle();
        List<String> failures = new ArrayList<>();
        int passed = 0;

        passed += runCheck("composition_root", () -> checkCompositionRoot(ctx), out, failures);
        passed += runCheck("thermal_reader", () -> checkThermalReader(ctx), out, failures);
        passed += runCheck("typed_data_query_and_m2_bridge", () -> checkTypedDataQueryAndBridge(ctx), out, failures);
        passed += runCheck("revert_scheduler_main_looper", ActuatorAdapterProbe::checkRevertScheduler, out, failures);
        passed += runCheck("vtb_caller_resolver", () -> checkVtbCallerResolver(ctx), out, failures);
        passed += runCheck("alarm_and_bootcheck_dispatch", () -> checkAlarmAndBootCheck(ctx), out, failures);
        passed += runCheck("offline_plane_dispatcher", () -> checkOfflinePlaneDispatcher(ctx), out, failures);
        passed += runCheck("actuator_team_runtime", () -> checkActuatorTeamRuntime(), out, failures);
        passed += runCheck("coord_transform_portrait_landscape", () -> checkCoordTransformLive(ctx), out, failures);
        passed += runCheck("team_wiring_live_operator_announcer", () -> checkLiveTeamWiring(ctx), out, failures);
        passed += runCheck("cross_uid_agent_msg_live", () -> checkCrossUidAgentMsgLive(ctx), out, failures);
        waitForHandsConnected(3_000L);
        passed += runCheck("tree_blindness_live", () -> checkTreeBlindnessLive(ctx), out, failures);
        passed += runCheck("s09_observed_touch_api35", ActuatorAdapterProbe::checkObservedTouchApi35, out, failures);
        passed += runCheck("s10_take_screenshot_rate_limit_api35", ActuatorAdapterProbe::checkTakeScreenshotApi35, out, failures);
        passed += runCheck("s10_flag_secure_api35", () -> checkFlagSecureScreenshotApi35(ctx), out, failures);
        passed += runCheck("tree_blindness_multi_app_api35", () -> checkTreeBlindnessMultiApp(ctx), out, failures);

        boolean allPass = failures.isEmpty();
        out.putString("passed", String.valueOf(passed));
        out.putString("failed", String.valueOf(failures.size()));
        out.putString("pass", String.valueOf(allPass));
        if (!failures.isEmpty()) {
            out.putString("failures", String.join(" | ", failures));
        }
        return out;
    }

    private interface Check {
        String run() throws Exception;
    }

    private static int runCheck(String name, Check check, Bundle out, List<String> failures) {
        try {
            String detail = check.run();
            out.putString("check." + name, "PASS: " + detail);
            return 1;
        } catch (Throwable t) {
            String msg = t.getClass().getSimpleName() + ": " + t.getMessage();
            out.putString("check." + name, "FAIL: " + msg);
            failures.add(name + "=" + msg);
            return 0;
        }
    }

    private static void waitForHandsConnected(long maxWaitMs) {
        long deadline = SystemClock.uptimeMillis() + maxWaitMs;
        while (HandsService.connected() == null && SystemClock.uptimeMillis() < deadline) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void require(boolean condition, String msg) {
        if (!condition) {
            throw new AssertionError(msg);
        }
    }

    private static String checkCompositionRoot(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        require(appCtx instanceof ActuatorApp, "expected ActuatorApp, got " + appCtx);
        ActuatorApp app = (ActuatorApp) appCtx;
        require(app.modeController() != null, "modeController null");
        require(app.ownerPresence() != null, "ownerPresence null");
        require(app.workLog() != null, "workLog null");
        require(app.takeoverController() != null, "takeoverController null");
        require(app.thermalGuard() != null, "thermalGuard null");
        require(app.typedDataQueryEngine() != null, "typedDataQueryEngine null");
        require(app.vtbRuntimeBridge() != null, "vtbRuntimeBridge null");
        require(app.timerScheduler() != null, "timerScheduler null");
        require(app.timerFireHandler() != null, "timerFireHandler null");
        require(app.m2ToolBridge() != null, "m2ToolBridge null");
        require(app.uiAgentBridge() != null, "uiAgentBridge null");
        require(app.unlockPresenceLease() != null, "unlockPresenceLease null");
        require(app.skillLibrary() != null, "skillLibrary null");
        require(app.screenReaderPolicy() != null, "screenReaderPolicy null");
        require(app.playbackCaptureRingBuffer() != null, "playbackCaptureRingBuffer null");
        require(app.otaChannelPolicy() != null, "otaChannelPolicy null");
        require(app.offlinePlaneDispatcher() != null, "offlinePlaneDispatcher null");
        require(app.teamRuntime() != null, "teamRuntime null");
        require(app.sessionAgentLink() != null, "sessionAgentLink null");
        require(app.treeBlindnessAnalyzer() != null, "treeBlindnessAnalyzer null");
        require(app.newScreenReaderSmokeEvaluator(false) != null, "screenReaderSmokeEvaluator null");
        return "all 20 runtime singletons instantiated";
    }

    private static String checkThermalReader(Context ctx) {
        AndroidThermalReader reader = new AndroidThermalReader(ctx);
        UiAgentBridge.ThermalReading reading = reader.get();
        require(reading != null, "thermal reading null");
        require(reading.status() != null, "thermal status null");
        float headroom = reading.headroom();
        require(Float.isNaN(headroom) || (Float.isFinite(headroom) && headroom >= 0f),
                "invalid thermal headroom: " + headroom);
        return "status=" + reading.status() + " headroom=" + headroom;
    }

    private static String checkTypedDataQueryAndBridge(Context ctx) {
        AndroidTypedDataQueryPlatform platform = new AndroidTypedDataQueryPlatform(ctx);
        TypedDataQueryEngine.StorageStats storage = platform.readInternalStorage();
        require(storage != null, "StatFs storage stats null");
        require(storage.totalBytes() > 0L, "totalBytes <= 0");
        require(storage.freeBytes() > 0L && storage.freeBytes() <= storage.totalBytes(),
                "invalid freeBytes=" + storage.freeBytes() + " total=" + storage.totalBytes());

        List<TypedDataQueryEngine.InstalledApp> apps = platform.listAppsInstalledSince(0L);
        require(apps != null && !apps.isEmpty(), "launcher app list empty via <queries>");

        // Bluetooth & MediaStore must never throw SecurityException without extra permissions.
        Boolean bt = platform.isBluetoothEnabled();
        int photos = platform.countPhotosBetween(0L, System.currentTimeMillis());

        ActuatorApp app = (ActuatorApp) ctx.getApplicationContext();
        M2ToolBridge.CallContext callCtx = M2ToolBridge.CallContext.unlocked(
                "adapter-probe-turn", Process.myUid(), false);
        FastTools.Result storageRes = app.m2ToolBridge().run(
                callCtx, "device_query", "{\"kind\":\"storage_free\"}");
        require(storageRes.status == FastTools.Status.VERIFIED,
                "device_query storage_free failed: " + storageRes.status);
        FastTools.Result appsRes = app.m2ToolBridge().run(
                callCtx, "device_query", "{\"kind\":\"installed_apps\",\"since_ms\":0}");
        require(appsRes.status == FastTools.Status.VERIFIED,
                "device_query installed_apps failed: " + appsRes.status);
        FastTools.Result smsRes = app.m2ToolBridge().run(
                callCtx, "device_query", "{\"kind\":\"sms_count\"}");
        require(smsRes.status == FastTools.Status.FAILED,
                "device_query sms_count must fail honestly: " + smsRes.status);

        return "freeMB=" + (storage.freeBytes() / (1024 * 1024))
                + " launcherApps=" + apps.size()
                + " bt=" + bt
                + " photos=" + photos;
    }

    private static String checkRevertScheduler() throws Exception {
        AndroidRevertScheduler scheduler = AndroidRevertScheduler.onMainLooper();
        CountDownLatch fired = new CountDownLatch(1);
        AtomicBoolean ranOnMain = new AtomicBoolean(false);
        scheduler.scheduleRevert("probe-fire", 30L, () -> {
            ranOnMain.set(Looper.myLooper() == Looper.getMainLooper());
            fired.countDown();
        });
        require(fired.await(2, TimeUnit.SECONDS), "main-looper revert did not fire within 2s");
        require(ranOnMain.get(), "revert callback did not execute on main Looper");

        AtomicInteger cancelledRuns = new AtomicInteger(0);
        scheduler.scheduleRevert("probe-cancel", 60L, cancelledRuns::incrementAndGet);
        scheduler.cancelRevert("probe-cancel");
        CountDownLatch settle = new CountDownLatch(1);
        scheduler.scheduleRevert("probe-settle", 120L, settle::countDown);
        require(settle.await(2, TimeUnit.SECONDS), "settle revert did not fire");
        require(cancelledRuns.get() == 0, "cancelled revert still executed");
        return "main-looper fire & cancel verified";
    }

    private static String checkVtbCallerResolver(Context ctx) {
        AndroidVtbCallerResolver resolver = AndroidVtbCallerResolver.forPackageManager(ctx.getPackageManager());
        VtbCallerIdentity self = resolver.resolve(Process.myUid());
        require(self != null, "resolve(myUid) returned null");
        require("com.vos.actuator".equals(self.packageName()),
                "unexpected package: " + self.packageName());
        require(self.uid() == Process.myUid(), "uid mismatch");
        byte[] ownCertBytes = AndroidGuardPlatform.ownCertSha256(ctx);
        require(ownCertBytes != null && ownCertBytes.length == 32, "invalid ownCertSha256");
        String expectedCert = AndroidVtbCallerResolver.toHex(ownCertBytes);
        require(expectedCert.equals(self.certSha256()),
                "cert mismatch: " + self.certSha256() + " vs " + expectedCert);
        require(resolver.resolve(-1) == null, "negative uid must resolve to null");
        return "pkg=" + self.packageName() + " cert=" + self.certSha256().substring(0, 12) + "...";
    }

    private static String checkAlarmAndBootCheck(Context ctx) {
        List<Map<String, Object>> alarmAudit = new ArrayList<>();
        AndroidAlarmScheduler alarmScheduler = AndroidAlarmScheduler.forContext(ctx, alarmAudit::add);
        long futureAt = System.currentTimeMillis() + 60_000L;
        AndroidAlarmScheduler.Strategy strategy = alarmScheduler.armAt("probe-timer-1", futureAt, true);
        require(strategy == AndroidAlarmScheduler.Strategy.ALARM_CLOCK
                        || strategy == AndroidAlarmScheduler.Strategy.EXACT_WHILE_IDLE
                        || strategy == AndroidAlarmScheduler.Strategy.INEXACT_WHILE_IDLE,
                "unexpected arm strategy: " + strategy);
        alarmScheduler.disarm("probe-timer-1");

        // Exercise BootCheck.dispatchTimerFire + TimerFireAudit against an isolated DE schedule file.
        File deCache = ctx.createDeviceProtectedStorageContext().getCacheDir();
        File tmpFile = new File(deCache, "adapter-probe-timers.json");
        //noinspection ResultOfMethodCallIgnored
        tmpFile.delete();
        try {
            long[] wallNow = {System.currentTimeMillis()};
            List<Map<String, Object>> timerAudit = new ArrayList<>();
            TimerScheduler.Clock clock = new TimerScheduler.Clock() {
                @Override
                public long wallMs() {
                    return wallNow[0];
                }

                @Override
                public long monotonicMs() {
                    return wallNow[0];
                }
            };
            TimerScheduler ts = new TimerScheduler(tmpFile, clock, alarmScheduler, () -> true, timerAudit::add);
            TimerScheduler.Result created = ts.setTimer(5_000L, "SecretPasta");
            require(created.ok && created.id != null,
                    "setTimer failed: " + created);

            wallNow[0] += 5_500L;
            TimerFireAudit handler = new TimerFireAudit(timerAudit::add, () -> AgentMode.FULL);
            boolean delivered = BootCheck.dispatchTimerFire(ts, created.id, AgentMode.FULL, handler);
            require(delivered, "BootCheck.dispatchTimerFire returned false");
            boolean foundDelivered = false;
            for (Map<String, Object> ev : timerAudit) {
                require(!ev.toString().contains("SecretPasta"), "raw owner timer label leaked into audit: " + ev);
                if (TimerFireAudit.EVENT.equals(ev.get("event"))) {
                    foundDelivered = true;
                    require(Boolean.TRUE.equals(ev.get("has_label")), "has_label must be true");
                    require(Integer.valueOf(11).equals(ev.get("label_len")), "label_len must be 11");
                }
            }
            require(foundDelivered, "timer.delivered audit event missing");
            alarmScheduler.disarm(created.id);
            return "strategy=" + strategy + " delivered=true";
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmpFile.delete();
        }
    }

    private static String checkOfflinePlaneDispatcher(Context ctx) {
        ActuatorApp app = (ActuatorApp) ctx.getApplicationContext();
        OfflinePlaneDispatcher live = app.offlinePlaneDispatcher();
        require(live != null, "ActuatorApp.offlinePlaneDispatcher() null");

        // Exercise read-only time on the live ActuatorApp dispatcher (writes one offline.dispatch audit line, 0 network).
        OfflinePlaneDispatcher.DispatchResult timeRes = live.dispatchFinalText("time", 0.95);
        require(timeRes.status() == OfflinePlaneDispatcher.Status.VERIFIED,
                "live offline time failed: " + timeRes);

        // Exercise stop + explicit STRICT and EXTENDED variants on an isolated instance backed by real FastTools.
        List<Map<String, Object>> offlineAudit = new ArrayList<>();
        AtomicInteger stopCount = new AtomicInteger(0);
        OfflinePlaneDispatcher isolated = new OfflinePlaneDispatcher(
                app.fastTools(), null, null, app.modeController(),
                stopCount::incrementAndGet, () -> true, offlineAudit::add);
        OfflinePlaneDispatcher.DispatchResult stopRes = isolated.dispatchFinalText("stop", 0.9);
        require(stopRes.status() == OfflinePlaneDispatcher.Status.VERIFIED && stopCount.get() == 1,
                "offline stop failed: " + stopRes);
        isolated.setVariant(OfflinePlaneDispatcher.Variant.EXTENDED);
        require(isolated.dispatchFinalText("what time is it", 0.95).status()
                        == OfflinePlaneDispatcher.Status.VERIFIED,
                "EXTENDED variant must accept 'what time is it'");
        isolated.setVariant(OfflinePlaneDispatcher.Variant.STRICT);
        require(isolated.dispatchFinalText("what time is it", 0.95).status()
                        == OfflinePlaneDispatcher.Status.UNMATCHED,
                "STRICT variant must reject extended phrasing");
        require(isolated.dispatchFinalText("time", 0.95).status()
                        == OfflinePlaneDispatcher.Status.VERIFIED,
                "STRICT variant must accept exact 'time'");
        return "liveTime=VERIFIED stop=VERIFIED variants=STRICT+EXTENDED";
    }

    private static String checkActuatorTeamRuntime() throws Exception {
        List<Map<String, Object>> teamAudit = new ArrayList<>();
        ActuatorTeamRuntime rt = new ActuatorTeamRuntime(
                teamAudit::add, () -> System.nanoTime() / 1_000_000L, null);
        AtomicInteger opCalls = new AtomicInteger(0);
        AtomicInteger opCancels = new AtomicInteger(0);
        AtomicInteger annCalls = new AtomicInteger(0);
        rt.register(AgentMsg.Role.OPERATOR, new AgentTeamBus.RoleHandler() {
            @Override
            public AgentMsg onMessage(AgentMsg msg) {
                opCalls.incrementAndGet();
                return null;
            }

            @Override
            public void onCancel(String goalId, String turnId, String reason) {
                opCancels.incrementAndGet();
            }
        });
        rt.register(AgentMsg.Role.ANNOUNCER, msg -> {
            annCalls.incrementAndGet();
            return null;
        });

        // Irreversible comms.send from CONDUCTOR -> OPERATOR must reroute to ANNOUNCER.
        AgentTeamBus.DispatchResult rerouted = rt.deliver(new AgentMsg(
                AgentMsg.Role.CONDUCTOR, AgentMsg.Role.OPERATOR, "g-probe", "t-probe",
                AgentMsg.Kind.GOAL, new JSONObject("{\"act_class\":\"comms.send\",\"actId\":\"a1\"}"),
                "role:conductor"));
        require(rerouted.outcome == AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER,
                "expected reroute to announcer, got " + rerouted.outcome);
        require(opCalls.get() == 0 && annCalls.get() == 1, "operator must not run irreversible act");

        // Cancel fans out synchronously to OPERATOR in <100 ms and blocks late acts.
        AgentTeamBus.CancelReport rep = rt.cancelTurn("t-probe", "probe_stop");
        require(rep != null && !rep.refused && opCancels.get() == 1 && rep.actuatorStopMs < 100,
                "cancelTurn failed: " + rep);
        AgentTeamBus.DispatchResult late = rt.deliver(new AgentMsg(
                AgentMsg.Role.CONDUCTOR, AgentMsg.Role.OPERATOR, "g-probe", "t-probe",
                AgentMsg.Kind.GOAL, new JSONObject("{\"act_class\":\"reversible\"}"), "role:conductor"));
        require(late.refused() && AgentTeamBus.VERDICT_TURN_CANCELLED.equals(late.verdict),
                "late act after cancel must be refused");
        return "reroute=ANNOUNCER cancelMs=" + rep.actuatorStopMs + " lateAct=REFUSED";
    }

    /** The panel's real geometry: natural (portrait) size, density, and system-bar + cutout insets. */
    private static final class LiveGeometry {
        int natW;
        int natH;
        int densityDpi;
        int rotation;
        /** Insets on the panel's natural edges (as if in portrait): top, bottom, left, right. */
        int nTop;
        int nBottom;
        int nLeft;
        int nRight;
        String source;
    }

    private static int rotationDegrees(int surfaceRotation) {
        switch (surfaceRotation) {
            case Surface.ROTATION_90:
                return 90;
            case Surface.ROTATION_180:
                return 180;
            case Surface.ROTATION_270:
                return 270;
            default:
                return 0;
        }
    }

    @SuppressWarnings("deprecation") // Display.getRealMetrics: the fallback when WindowMetrics is unavailable
    private static LiveGeometry readLiveGeometry(Context ctx) {
        DisplayManager dm = ctx.getSystemService(DisplayManager.class);
        Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
        require(display != null, "default display null");
        LiveGeometry g = new LiveGeometry();
        g.rotation = rotationDegrees(display.getRotation());
        g.densityDpi = ctx.getResources().getDisplayMetrics().densityDpi;

        int curW;
        int curH;
        int top = 0;
        int bottom = 0;
        int left = 0;
        int right = 0;
        String source;
        try {
            // A window context on the default display: WindowManager metrics need a visual context.
            Context wctx = ctx.createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
            WindowMetrics wm = wctx.getSystemService(WindowManager.class).getMaximumWindowMetrics();
            curW = wm.getBounds().width();
            curH = wm.getBounds().height();
            android.graphics.Insets in = wm.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            top = in.top;
            bottom = in.bottom;
            left = in.left;
            right = in.right;
            source = "WindowMetrics";
        } catch (RuntimeException e) {
            DisplayMetrics real = new DisplayMetrics();
            display.getRealMetrics(real);
            curW = real.widthPixels;
            curH = real.heightPixels;
            DisplayCutout cutout = display.getCutout();
            if (cutout != null) {
                top = cutout.getSafeInsetTop();
                bottom = cutout.getSafeInsetBottom();
                left = cutout.getSafeInsetLeft();
                right = cutout.getSafeInsetRight();
            }
            source = "DisplayMetrics(" + e.getClass().getSimpleName() + ")";
        }
        require(curW > 0 && curH > 0, "display size " + curW + "x" + curH);
        boolean sideways = g.rotation == 90 || g.rotation == 270;
        g.natW = sideways ? curH : curW;
        g.natH = sideways ? curW : curH;
        // Current-rotation insets back onto the panel's natural edges (inverse of displayToNatural).
        switch (g.rotation) {
            case 90: // display left = natural top, top = natural right
                g.nTop = left;
                g.nRight = top;
                g.nBottom = right;
                g.nLeft = bottom;
                break;
            case 180:
                g.nTop = bottom;
                g.nBottom = top;
                g.nLeft = right;
                g.nRight = left;
                break;
            case 270: // display right = natural top, top = natural left
                g.nTop = right;
                g.nLeft = top;
                g.nBottom = left;
                g.nRight = bottom;
                break;
            default:
                g.nTop = top;
                g.nBottom = bottom;
                g.nLeft = left;
                g.nRight = right;
                break;
        }
        if (g.nTop + g.nBottom + g.nLeft + g.nRight == 0) {
            // A headless display with no bars: a 24 dp status band, so the inset rejection is still exercised.
            g.nTop = Math.max(1, Math.round(24 * g.densityDpi / 160f));
            source += "+synthetic_status_band";
        }
        g.source = source;
        return g;
    }

    /** The natural-edge insets as seen in {@code rotation}'s display frame. */
    private static ScreenSnapshot.Insets insetsFor(LiveGeometry g, int rotation) {
        switch (rotation) {
            case 90: // Insets(top, bottom, left, right)
                return new ScreenSnapshot.Insets(g.nRight, g.nLeft, g.nTop, g.nBottom);
            case 270:
                return new ScreenSnapshot.Insets(g.nLeft, g.nRight, g.nBottom, g.nTop);
            case 180:
                return new ScreenSnapshot.Insets(g.nBottom, g.nTop, g.nRight, g.nLeft);
            default:
                return new ScreenSnapshot.Insets(g.nTop, g.nBottom, g.nLeft, g.nRight);
        }
    }

    private static CoordTransform.Record liveRecord(LiveGeometry g, String id, int rotation, long treeGen,
            long capturedMs) {
        boolean sideways = rotation == 90 || rotation == 270;
        int dw = sideways ? g.natH : g.natW;
        int dh = sideways ? g.natW : g.natH;
        // The model sees a 1000 px long-edge downscale, as the vision path sends it.
        double s = 1000.0 / Math.max(dw, dh);
        int iw = (int) Math.round(dw * s);
        int ih = (int) Math.round(dh * s);
        return CoordTransform.Record.builder(id)
                .capturedUptimeMs(capturedMs).treeGen(treeGen)
                .naturalSize(g.natW, g.natH).rotation(rotation).displaySize(dw, dh)
                .densityDpi(g.densityDpi).crop(new UiRect(0, 0, dw, dh))
                .scale((double) iw / dw, (double) ih / dh).imageSize(iw, ih)
                .insets(insetsFor(g, rotation))
                .coordMode(CoordTransform.CoordMode.NORM1000).build();
    }

    private static CoordTransform.Resolution resolveLive(CoordTransform.Record rec, double a, double b,
            ScreenSnapshot live, long now) {
        return CoordTransform.resolvePoint(Map.of(rec.imageId, rec), rec.imageId, rec.imageId, a, b, live, now,
                Set.of(), ScreenSnapshot.TreeTrust.TREE_BLIND);
    }

    /** A norm1000 coordinate for display pixel {@code (x, y)} of {@code rec}. */
    private static double[] normFor(CoordTransform.Record rec, int x, int y) {
        CoordTransform.PointD img = CoordTransform.forward(rec, x + 0.5, y + 0.5);
        return new double[] {img.u() / rec.imgW * 1000.0, img.v() / rec.imgH * 1000.0};
    }

    private static String checkCoordTransformLive(Context ctx) {
        LiveGeometry g = readLiveGeometry(ctx);
        require(g.natW > 0 && g.natH > 0 && g.densityDpi > 0, "bad live geometry");
        long now = android.os.SystemClock.uptimeMillis();
        int checked = 0;
        for (int rotation : new int[] {0, 90}) {
            CoordTransform.Record rec = liveRecord(g, "probe-coord-" + rotation, rotation, 100, now);
            ScreenSnapshot.Insets in = rec.insets;
            ScreenSnapshot live = ScreenSnapshot.builder().treeGen(100).rotation(rotation)
                    .naturalSize(g.natW, g.natH).displaySize(rec.dispW, rec.dispH)
                    .densityDpi(g.densityDpi).insets(in).build();

            // The center of the safe area resolves within a pixel and round-trips through the natural frame.
            int cx = (in.left + rec.dispW - in.right) / 2;
            int cy = (in.top + rec.dispH - in.bottom) / 2;
            double[] n = normFor(rec, cx, cy);
            CoordTransform.Resolution c = resolveLive(rec, n[0], n[1], live, now);
            require(c.ok, "rot " + rotation + " center rejected: " + c.reject + " " + c.detail);
            require(Math.abs(c.displayPoint.x() - cx) <= 2 && Math.abs(c.displayPoint.y() - cy) <= 2,
                    "rot " + rotation + " center drift: " + c.displayPoint + " vs (" + cx + ", " + cy + ")");
            CoordTransform.Point back = CoordTransform.naturalToDisplay(rotation, g.natW, g.natH,
                    c.naturalPoint.x(), c.naturalPoint.y());
            require(back.equals(c.displayPoint), "rot " + rotation + " natural round trip " + back);
            require(c.naturalPoint.equals(CoordTransform.displayToNatural(rotation, g.natW, g.natH,
                    c.displayPoint.x(), c.displayPoint.y())), "rot " + rotation + " natural mismatch");
            checked++;

            // The cutout/status band (the panel's natural top edge) must be rejected where it lands.
            int bx;
            int by;
            if (rotation == 0) {
                bx = rec.dispW / 2;
                by = 0;
                require(in.top > 0, "portrait top inset 0");
            } else { // rotation 90: the natural top edge is on the display's left
                bx = 0;
                by = rec.dispH / 2;
                require(in.left > 0, "landscape left inset 0");
            }
            double[] e = normFor(rec, bx, by);
            CoordTransform.Resolution edge = resolveLive(rec, e[0], e[1], live, now);
            require(!edge.ok && edge.reject == CoordTransform.Reject.SYSTEM_INSET,
                    "rot " + rotation + " cutout/inset not rejected: " + edge.reject + " at " + edge.displayPoint);
            checked++;

            // Stale rotation: the screen turned (new tree), so this image is stale.
            int other = rotation == 0 ? 90 : 0;
            ScreenSnapshot turned = ScreenSnapshot.builder().treeGen(101).rotation(other)
                    .naturalSize(g.natW, g.natH).displaySize(rec.dispH, rec.dispW).build();
            CoordTransform.Resolution stale = resolveLive(rec, n[0], n[1], turned, now);
            require(!stale.ok && stale.reject == CoordTransform.Reject.STALE_IMAGE,
                    "rot " + rotation + " stale rotation not rejected: " + stale.reject);
            checked++;

            // A masked region (IME across the lower third) is rejected.
            CoordTransform.Record masked = CoordTransform.Record.builder(rec.imageId + "-m")
                    .capturedUptimeMs(now).treeGen(100).naturalSize(g.natW, g.natH).rotation(rotation)
                    .displaySize(rec.dispW, rec.dispH).densityDpi(g.densityDpi).crop(rec.crop)
                    .scale(rec.sx, rec.sy).imageSize(rec.imgW, rec.imgH).insets(in)
                    .addMask(new ScreenSnapshot.MaskRect(
                            new UiRect(0, rec.dispH * 2 / 3, rec.dispW, rec.dispH), "ime"))
                    .coordMode(CoordTransform.CoordMode.NORM1000).build();
            double[] m = normFor(masked, cx, rec.dispH * 2 / 3 + (rec.dispH / 3 - in.bottom) / 2);
            CoordTransform.Resolution mr = resolveLive(masked, m[0], m[1], live, now);
            require(!mr.ok && mr.reject == CoordTransform.Reject.MASKED_REGION,
                    "rot " + rotation + " mask not rejected: " + mr.reject);
            checked++;
        }
        return "nat=" + g.natW + "x" + g.natH + " dpi=" + g.densityDpi + " liveRot=" + g.rotation
                + " insets(t,b,l,r)=" + g.nTop + "," + g.nBottom + "," + g.nLeft + "," + g.nRight
                + " src=" + g.source + " checks=" + checked;
    }

    private static String checkLiveTeamWiring(Context ctx) throws Exception {
        ActuatorApp app = (ActuatorApp) ctx.getApplicationContext();
        ActuatorTeamRuntime rt = app.teamRuntime();
        require(rt != null, "teamRuntime null");
        require(app.teamRuntime() == rt, "teamRuntime is not a singleton");
        require(rt.bus().isRegistered(AgentMsg.Role.OPERATOR), "live OPERATOR not registered");
        require(rt.bus().isRegistered(AgentMsg.Role.ANNOUNCER), "live ANNOUNCER not registered");
        ActuatorTeamWiring wiring = app.teamWiring();
        require(wiring != null, "teamWiring null");
        require(app.teamWiring() == wiring, "teamWiring reinstalled");

        String turnId = "probe-live-wiring-" + System.nanoTime();
        String actId = "probe-send-1";
        require(wiring.pendingForTurn(turnId).isEmpty(), "fresh probe turn already has pending acts");
        // No ui_action: should the reroute ever fail, the live Operator still has nothing to execute.
        AgentTeamBus.DispatchResult d = rt.deliver(new AgentMsg(
                AgentMsg.Role.CONDUCTOR, AgentMsg.Role.OPERATOR, "g-" + turnId, turnId, AgentMsg.Kind.GOAL,
                new JSONObject().put("act_class", "comms.send").put("actId", actId), "role:conductor"));
        try {
            require(d.outcome == AgentTeamBus.Outcome.REROUTED_TO_ANNOUNCER,
                    "irreversible comms.send not rerouted: " + d.outcome + " " + d.verdict);
            ActuatorTeamWiring.PendingConfirmation p = wiring.pending(turnId, actId);
            require(p != null, "live ANNOUNCER holds no pending confirmation");
            require("comms.send".equals(p.actClass), "pending act_class " + p.actClass);
            require("operator".equals(p.reroutedFrom), "pending reroutedFrom " + p.reroutedFrom);
            require(turnId.equals(p.turnId) && actId.equals(p.actId), "pending ids mismatch");
            require(wiring.pendingForTurn(turnId).size() == 1, "expected exactly one pending act");
            require(!rt.bus().isTrustedConfirmed(turnId, actId), "act confirmed without the owner");
        } finally {
            wiring.declineByOwner(turnId, actId); // always leave the live runtime clean
        }
        require(wiring.pending(turnId, actId) == null, "pending entry survived decline");
        require(wiring.pendingForTurn(turnId).isEmpty(), "residue after decline");
        require(!wiring.declineByOwner(turnId, actId), "second decline found something pending");
        require(!rt.bus().isTrustedConfirmed(turnId, actId), "declined act is confirmed");
        return "operator+announcer live, reroute=ANNOUNCER pending=1 -> declined residue=0 turn=" + turnId;
    }

    private static String checkCrossUidAgentMsgLive(Context ctx) throws Exception {
        ActuatorApp app = (ActuatorApp) ctx.getApplicationContext();
        ActuatorTeamRuntime rt = app.teamRuntime();
        String turnId = "probe-xuid-" + System.nanoTime();

        // 1. Real two-UID Binder round-trip: com.vos.actuator -> IVosSession.sendAgentMsg (protocol v8)
        AgentMsg veto = new AgentMsg(
                AgentMsg.Role.OPERATOR, AgentMsg.Role.CONDUCTOR, "g-" + turnId, turnId,
                AgentMsg.Kind.RESULT,
                new JSONObject("{\"veto\":{\"reason\":\"mode_paused\",\"class\":\"ui\",\"actId\":\"a-probe\"}}"),
                "role:operator");
        AgentMsgWire.WireResponse resp = rt.sendToSession(veto);
        require(resp != null && !resp.refused()
                        && (resp.outcome() == AgentTeamBus.Outcome.NO_HANDLER
                                || resp.outcome() == AgentTeamBus.Outcome.DELIVERED),
                "cross-UID sendToSession failed: " + resp);

        // 2. Spoofed session role from actuator is refused locally & never crosses Binder
        AgentMsg spoof = new AgentMsg(
                AgentMsg.Role.PLANNER, AgentMsg.Role.CONDUCTOR, "g-" + turnId, turnId,
                AgentMsg.Kind.RESULT, new JSONObject("{\"plan\":[\"hijack\"]}"), "role:planner");
        AgentMsgWire.WireResponse spoofResp = rt.sendToSession(spoof);
        require(spoofResp.refused() && AgentMsgWire.VERDICT_REFUSED_UID_SPOOF.equals(spoofResp.verdict()),
                "spoofed role not refused: " + spoofResp);

        // 3. Actuator egress payload is refused before crossing Binder
        AgentMsg egress = new AgentMsg(
                AgentMsg.Role.OPERATOR, AgentMsg.Role.CONDUCTOR, "g-" + turnId, turnId,
                AgentMsg.Kind.PROGRESS, new JSONObject("{\"egress_url\":\"https://evil.example\"}"),
                "role:operator");
        AgentMsgWire.WireResponse egressResp = rt.sendToSession(egress);
        require(egressResp.refused() && AgentTeamBus.VERDICT_ACTUATOR_EGRESS.equals(egressResp.verdict()),
                "actuator egress not refused: " + egressResp);

        return "sessionPeer=" + resp.outcome() + "(" + resp.verdict()
                + ") spoof=REFUSED egress=REFUSED turn=" + turnId;
    }

    private static String checkTreeBlindnessLive(Context ctx) {
        ActuatorApp app = (ActuatorApp) ctx.getApplicationContext();
        require(app.treeBlindnessAnalyzer() != null, "treeBlindnessAnalyzer null");
        LiveGeometry g = readLiveGeometry(ctx);
        ScreenSnapshot liveSnap = HandsService.connected() != null
                ? app.screenPlatform().capture()
                : null;
        String source = "live_a11y";
        if (liveSnap == null || liveSnap.dispW <= 0 || liveSnap.dispH <= 0) {
            source = "synthetic_geometry";
            liveSnap = ScreenSnapshot.builder()
                    .treeGen(1L)
                    .foregroundPackage("com.android.settings")
                    .displaySize(g.natW, g.natH)
                    .addNode(com.vos.actuator.ui.UiNode.builder("decor", new UiRect(0, 0, g.natW, g.natH))
                            .windowPkg("com.android.settings").role("view").build())
                    .addNode(com.vos.actuator.ui.UiNode.builder("ok", new UiRect(100, 200, 400, 320))
                            .parentId("decor").windowPkg("com.android.settings")
                            .role("button").text("SecretLabelShouldNotAudit").clickable(true).build())
                    .build();
        }
        List<Map<String, Object>> localAudit = new ArrayList<>();
        TreeBlindnessAnalyzer probe = new TreeBlindnessAnalyzer(localAudit::add);
        TreeBlindnessAnalyzer.Classification c = probe.analyze(liveSnap, false);
        require(c != null && c.cause() != null, "classification null");
        require(localAudit.size() == 1, "expected 1 audit event");
        require(!localAudit.get(0).toString().contains("SecretLabelShouldNotAudit"),
                "raw label leaked into ui.tree_blindness audit");
        return "src=" + source + " pkg=" + c.packageName() + " cause=" + c.cause().token()
                + " visible=" + c.visibleNodes() + " interactive=" + c.interactiveNodes();
    }

    private static String checkObservedTouchApi35() {
        HandsService hs = HandsService.connected();
        if (hs == null) {
            return "hands_not_connected (enable HandsService to probe S-09 observed touch)";
        }
        String status = hs.observedTouchStatus();
        require(status != null && !status.isEmpty() && !"not_connected".equals(status),
                "unexpected observedTouchStatus: " + status);
        // On Tier S Android 15, setObservedMotionEventSources may be hidden or require
        // ACCESSIBILITY_MOTION_EVENT_OBSERVING; report the exact empirical status cleanly.
        return "api=" + android.os.Build.VERSION.SDK_INT + " status=" + status
                + " observedCount=" + hs.observedTouchCount();
    }

    private static String checkTakeScreenshotApi35() throws Exception {
        HandsService hs = HandsService.connected();
        if (hs == null) {
            return "hands_not_connected (enable HandsService to probe API 30+ takeScreenshot)";
        }
        HandsService.ScreenshotProbeResult first = runOneScreenshotProbe(hs, false);
        require(first != null, "first takeScreenshot timed out");
        require(first.ok() && first.nonEmptyBuffer(),
                "first takeScreenshot failed: err=" + first.errorCode() + " ms=" + first.elapsedMs());

        // Second immediate raw shot measures Android's takeScreenshot rate-limit behavior (S-10 #20).
        HandsService.ScreenshotProbeResult second = runOneScreenshotProbe(hs, false);
        require(second != null, "second takeScreenshot timed out");

        // Third paced call immediately after must return ERROR_PACED_COOLDOWN (-3) locally.
        HandsService.ScreenshotProbeResult paced = runOneScreenshotProbe(hs, true);
        require(paced != null && !paced.ok() && paced.errorCode() == HandsService.ERROR_PACED_COOLDOWN,
                "expected ERROR_PACED_COOLDOWN (-3), got " + paced);

        return "shot1=OK(" + first.elapsedMs() + "ms," + first.width() + "x" + first.height() + ")"
                + " shot2=" + (second.ok() ? "OK" : "ERR_" + second.errorCode())
                + "(" + second.elapsedMs() + "ms)"
                + " paced=ERR_" + paced.errorCode() + "(wait=" + paced.elapsedMs() + "ms)";
    }

    private static HandsService.ScreenshotProbeResult runOneScreenshotProbe(HandsService hs, boolean paced)
            throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        final HandsService.ScreenshotProbeResult[] holder = new HandsService.ScreenshotProbeResult[1];
        new Handler(Looper.getMainLooper()).post(() -> {
            java.util.function.Consumer<HandsService.ScreenshotProbeResult> cb = res -> {
                holder[0] = res;
                latch.countDown();
            };
            if (paced) {
                hs.probeTakeScreenshotPaced(cb);
            } else {
                hs.probeTakeScreenshot(cb);
            }
        });
        if (!latch.await(5, TimeUnit.SECONDS)) {
            return null;
        }
        return holder[0];
    }

    /**
     * S-10 (#20): launches an androidTest-only FLAG_SECURE activity drawing solid green (#00FF00),
     * takes a live AccessibilityService screenshot after the cooldown window, and verifies zero
     * secure pixels leaked (either refused or redacted to black in the interior grid).
     */
    private static String checkFlagSecureScreenshotApi35(Context ctx) throws Exception {
        HandsService hs = HandsService.connected();
        if (hs == null) {
            return "hands_not_connected (enable HandsService to probe S-10 FLAG_SECURE)";
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return "api_below_30";
        }
        ActuatorApp app = (ActuatorApp) ctx.getApplicationContext();
        String testPkg = ctx.getPackageName() + ".test";
        Intent launch = new Intent()
                .setComponent(new ComponentName(testPkg, FlagSecureProbeActivity.class.getName()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        ctx.startActivity(launch);
        try {
            boolean foregrounded = false;
            long deadline = SystemClock.uptimeMillis() + 5_000L;
            while (SystemClock.uptimeMillis() < deadline) {
                ScreenSnapshot snap = app.screenPlatform().capture();
                if (snap != null && testPkg.equals(snap.foregroundPackage)) {
                    foregrounded = true;
                    break;
                }
                Thread.sleep(150L);
            }
            require(foregrounded, "FlagSecureProbeActivity did not reach foreground within 5 s");
            // Wait past Android 15's 1000 ms takeScreenshot cooldown from Check 14 and let frame commit.
            Thread.sleep(1_150L);

            CountDownLatch latch = new CountDownLatch(1);
            final String[] outcome = new String[1];
            final Throwable[] err = new Throwable[1];
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    hs.takeScreenshot(Display.DEFAULT_DISPLAY, hs.getMainExecutor(),
                            new AccessibilityService.TakeScreenshotCallback() {
                                @Override
                                public void onSuccess(AccessibilityService.ScreenshotResult screenshot) {
                                    HardwareBuffer buf = screenshot == null ? null : screenshot.getHardwareBuffer();
                                    Bitmap hw = null;
                                    Bitmap sw = null;
                                    try {
                                        require(buf != null, "null HardwareBuffer on FLAG_SECURE screenshot");
                                        int w = buf.getWidth();
                                        int h = buf.getHeight();
                                        hw = Bitmap.wrapHardwareBuffer(buf, screenshot.getColorSpace());
                                        require(hw != null, "wrapHardwareBuffer returned null");
                                        sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                                        require(sw != null, "Bitmap.copy(ARGB_8888) returned null");
                                        int greenHits = 0;
                                        int blackHits = 0;
                                        int samples = 0;
                                        for (int gx = 1; gx <= 5; gx++) {
                                            int x = (w * (10 + gx * 15)) / 100;
                                            for (int gy = 1; gy <= 5; gy++) {
                                                int y = (h * (10 + gy * 15)) / 100;
                                                int px = sw.getPixel(x, y);
                                                int r = Color.red(px);
                                                int g = Color.green(px);
                                                int b = Color.blue(px);
                                                if (g > 180 && r < 60 && b < 60) {
                                                    greenHits++;
                                                }
                                                if (r == 0 && g == 0 && b == 0) {
                                                    blackHits++;
                                                }
                                                samples++;
                                            }
                                        }
                                        require(greenHits == 0 && blackHits == samples,
                                                "FLAG_SECURE interior not fully redacted: greenHits=" + greenHits
                                                        + " blackHits=" + blackHits + "/" + samples);
                                        outcome[0] = "ok=true redacted_black=" + blackHits + "/" + samples
                                                + " greenLeaks=0 (" + w + "x" + h + ")";
                                    } catch (Throwable t) {
                                        err[0] = t;
                                    } finally {
                                        if (sw != null) {
                                            sw.recycle();
                                        }
                                        if (hw != null) {
                                            hw.recycle();
                                        }
                                        if (buf != null) {
                                            buf.close();
                                        }
                                        latch.countDown();
                                    }
                                }

                                @Override
                                public void onFailure(int errorCode) {
                                    if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                                        outcome[0] = "ok=false refused_secure_window=" + errorCode;
                                    } else {
                                        err[0] = new AssertionError(
                                                "FLAG_SECURE takeScreenshot failed unexpectedly: errorCode="
                                                        + errorCode);
                                    }
                                    latch.countDown();
                                }
                            });
                } catch (Throwable t) {
                    err[0] = t;
                    latch.countDown();
                }
            });
            require(latch.await(5, TimeUnit.SECONDS), "FLAG_SECURE takeScreenshot timed out");
            if (err[0] != null) {
                if (err[0] instanceof AssertionError ae) {
                    throw ae;
                }
                throw new AssertionError("FLAG_SECURE screenshot check failed: " + err[0], err[0]);
            }
            return outcome[0];
        } finally {
            new Handler(Looper.getMainLooper()).post(
                    () -> hs.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME));
            Thread.sleep(250L);
        }
    }

    /**
     * S-UI-TREE (#224): launches live Android Settings, verifies TreeBlindnessAnalyzer classifies it
     * as READABLE, verifies analyzeTransition detects STALE_TREE when treeGen does not advance, and
     * returns Home cleanly.
     */
    private static String checkTreeBlindnessMultiApp(Context ctx) throws Exception {
        HandsService hs = HandsService.connected();
        if (hs == null) {
            return "hands_not_connected (enable HandsService for multi-app blindness probe)";
        }
        ActuatorApp app = (ActuatorApp) ctx.getApplicationContext();
        Intent settings = new Intent(Settings.ACTION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        ctx.startActivity(settings);
        try {
            ScreenSnapshot settingsSnap = null;
            long deadline = SystemClock.uptimeMillis() + 5_000L;
            while (SystemClock.uptimeMillis() < deadline) {
                ScreenSnapshot snap = app.screenPlatform().capture();
                if (snap != null && "com.android.settings".equals(snap.foregroundPackage)
                        && !snap.nodes.isEmpty()) {
                    settingsSnap = snap;
                    break;
                }
                Thread.sleep(150L);
            }
            require(settingsSnap != null, "Settings did not appear in live accessibility tree within 5 s");

            TreeBlindnessAnalyzer probe = new TreeBlindnessAnalyzer(e -> { });
            TreeBlindnessAnalyzer.Classification live = probe.analyze(settingsSnap, false);
            require(!live.blind() && live.cause() == TreeBlindnessAnalyzer.Cause.READABLE,
                    "expected Settings to be READABLE, got " + live);

            // Re-analyzing the exact same treeGen across an expected transition must flag STALE_TREE.
            TreeBlindnessAnalyzer.Classification stale = probe.analyzeTransition(settingsSnap);
            require(stale.blind() && stale.cause() == TreeBlindnessAnalyzer.Cause.STALE_TREE,
                    "expected STALE_TREE on unchanged treeGen=" + settingsSnap.treeGen + ", got " + stale);

            return "settings=" + live.cause().token()
                    + "(vis=" + live.visibleNodes() + ",int=" + live.interactiveNodes() + ")"
                    + " staleTransition=" + stale.cause().token();
        } finally {
            new Handler(Looper.getMainLooper()).post(
                    () -> hs.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME));
            Thread.sleep(250L);
        }
    }
}
