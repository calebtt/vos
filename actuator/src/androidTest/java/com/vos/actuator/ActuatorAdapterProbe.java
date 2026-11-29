package com.vos.actuator;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.sensors.TypedDataQueryEngine;
import com.vos.actuator.timer.TimerScheduler;
import com.vos.actuator.ui.UiAgentBridge;
import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentTeamBus;
import com.vos.ipc.AndroidGuardPlatform;
import com.vos.vtb.VtbCallerIdentity;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
        return "all 17 runtime singletons instantiated";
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
}
