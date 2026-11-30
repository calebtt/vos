package com.vos.actuator;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.res.Resources;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import com.vos.vtb.LadderRouter;
import com.vos.vtb.VtbCallerIdentity;
import com.vos.vtb.VtbContract;
import com.vos.vtb.VtbDispatcher;
import com.vos.vtb.VtbEffectClass;
import com.vos.vtb.VtbInboundGate;
import com.vos.vtb.VtbRegistry;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/**
 * Live cross-APK VTB v0 auth, cert-pinning, and Binder transport pre-check
 * (partial M5-VTB-01 pre-check, {@code eval/m5/vtb-smoke.sh}).
 *
 * <p><b>Scope &amp; limits:</b> This probe exercises real Android cross-UID discovery, remote
 * {@code vtb_tools.json} loading, OS UID/SHA-256 cert pinning via {@link AndroidVtbCallerResolver},
 * Binder {@code transact} into a separate UID via a probe-local invoker, foreign-UID spoof refusal,
 * and {@code SIGNER_CHANGED} refusal. Production {@link ActuatorApp#vtbRuntimeBridge()} discovery,
 * {@code com.vos.permission.BIND_VTB_PROVIDER} manifest declaration (TARGET-PLAN §3.4/§5.3), and
 * live Binder executor wiring remain M5 work; a PASS here proves cross-UID auth/pinning/transport
 * mechanics only, not full end-to-end M5-VTB-01 acceptance.
 *
 * <p>Runs inside {@code com.vos.actuator}'s instrumentation process against the two eval-only
 * fixture APKs ({@code com.vos.fixture.vtb} and {@code com.vos.fixture.vtb.foreign}):
 * <ol>
 *   <li>Discovers both services via {@link PackageManager#queryIntentServices} for
 *       {@link VtbContract#ACTION_PROVIDER}.</li>
 *   <li>Reads remote {@code res/raw/vtb_tools.json} via {@code getResourcesForApplication}.</li>
 *   <li>Resolves real OS UIDs and distinct SHA-256 signer pins via {@link AndroidVtbCallerResolver}.</li>
 *   <li>Verifies wrong bind permission is refused by {@link VtbRuntimeBridge#installProviderJson}.</li>
 *   <li>Binds {@code com.vos.fixture.vtb/.VtbFixtureService} over Android Binder, invokes
 *       {@code fixture.echo} through a probe-local {@link VtbRuntimeBridge} invoker, and confirms
 *       {@code VERIFIED} with {@code remote_uid != Process.myUid()}.</li>
 *   <li>Verifies {@code VtbBinderAuth} accepts the pinned UID, refuses {@code foreign} spoofing
 *       {@code com.vos.fixture.vtb}, and refuses {@code SIGNER_CHANGED} re-registration.</li>
 * </ol>
 */
public final class VtbLiveProbe {
    private static final String VALID_PKG = "com.vos.fixture.vtb";
    private static final String FOREIGN_PKG = "com.vos.fixture.vtb.foreign";
    private static final String FIXTURE_DESCRIPTOR = "com.vos.fixture.vtb.IVtbFixture";
    private static final int FIXTURE_TRANSACTION_INVOKE = IBinder.FIRST_CALL_TRANSACTION;

    private VtbLiveProbe() { }

    public static Bundle run(Context ctx) {
        Bundle out = new Bundle();
        List<String> failures = new ArrayList<>();
        int passed = 0;

        PackageManager pm = ctx.getPackageManager();
        AndroidVtbCallerResolver resolver = AndroidVtbCallerResolver.forPackageManager(pm);
        Map<String, ResolveInfo> discovered = new LinkedHashMap<>();

        passed += runCheck("vtb_discovery_and_manifest", () -> {
            List<ResolveInfo> services = pm.queryIntentServices(
                    new Intent(VtbContract.ACTION_PROVIDER), PackageManager.GET_META_DATA);
            for (ResolveInfo ri : services) {
                if (ri.serviceInfo != null) {
                    discovered.put(ri.serviceInfo.packageName, ri);
                }
            }
            require(discovered.containsKey(VALID_PKG),
                    "valid fixture not discovered via " + VtbContract.ACTION_PROVIDER + ": " + discovered.keySet());
            require(discovered.containsKey(FOREIGN_PKG),
                    "foreign fixture not discovered via " + VtbContract.ACTION_PROVIDER + ": " + discovered.keySet());

            String json = loadRemoteToolsJson(pm, discovered.get(VALID_PKG).serviceInfo);
            require(json.contains("fixture.echo") && json.contains("fixture.note_write"),
                    "unexpected remote vtb_tools.json: " + json.length() + " bytes");
            return "discovered=" + discovered.size() + " validJsonBytes=" + json.length();
        }, out, failures);

        final VtbCallerIdentity[] validIdHolder = new VtbCallerIdentity[1];
        final VtbCallerIdentity[] foreignIdHolder = new VtbCallerIdentity[1];
        passed += runCheck("vtb_os_caller_resolver_distinct_certs", () -> {
            int validUid = pm.getApplicationInfo(VALID_PKG, 0).uid;
            int foreignUid = pm.getApplicationInfo(FOREIGN_PKG, 0).uid;
            require(validUid != Process.myUid(), "valid fixture must run in separate UID");
            require(foreignUid != Process.myUid() && foreignUid != validUid,
                    "foreign fixture must have distinct UID");

            VtbCallerIdentity validId = resolver.resolve(validUid);
            VtbCallerIdentity foreignId = resolver.resolve(foreignUid);
            require(validId != null && VALID_PKG.equals(validId.packageName()),
                    "resolver failed for valid fixture: " + validId);
            require(foreignId != null && FOREIGN_PKG.equals(foreignId.packageName()),
                    "resolver failed for foreign fixture: " + foreignId);
            require(!validId.certSha256().equals(foreignId.certSha256()),
                    "valid and foreign fixtures must have distinct signer certs");
            validIdHolder[0] = validId;
            foreignIdHolder[0] = foreignId;
            return "validUid=" + validUid + " foreignUid=" + foreignUid
                    + " validCert=" + validId.certSha256().substring(0, 12) + "..."
                    + " foreignCert=" + foreignId.certSha256().substring(0, 12) + "...";
        }, out, failures);

        passed += runCheck("vtb_cross_uid_bind_invoke_and_spoof_refusal", () -> {
            require(validIdHolder[0] != null && foreignIdHolder[0] != null, "resolver step failed");
            ResolveInfo validRi = discovered.get(VALID_PKG);
            require(validRi != null && validRi.serviceInfo != null, "valid ResolveInfo missing");
            String manifestJson = loadRemoteToolsJson(pm, validRi.serviceInfo);

            // Bind the real cross-UID VtbFixtureService once for this test invocation.
            AtomicReference<IBinder> remoteBinder = new AtomicReference<>();
            CountDownLatch bound = new CountDownLatch(1);
            ServiceConnection conn = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder service) {
                    remoteBinder.set(service);
                    bound.countDown();
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    remoteBinder.set(null);
                }
            };
            Intent bindIntent = new Intent(VtbContract.ACTION_PROVIDER)
                    .setComponent(new ComponentName(VALID_PKG, validRi.serviceInfo.name));
            boolean bindOk = ctx.bindService(bindIntent, conn, Context.BIND_AUTO_CREATE);
            require(bindOk, "bindService returned false for " + bindIntent.getComponent());
            try {
                require(bound.await(5, TimeUnit.SECONDS) && remoteBinder.get() != null,
                        "timed out waiting for VtbFixtureService bind");

                List<Map<String, Object>> audit = new ArrayList<>();
                VtbRuntimeBridge bridge = new VtbRuntimeBridge(
                        null,
                        () -> true,
                        audit::add,
                        System::currentTimeMillis,
                        (tool, argsJson) -> invokeRemoteFixture(remoteBinder.get(), tool.toolId(), argsJson),
                        null,
                        null,
                        resolver);

                // 1. Raw Tier S ACTUATOR permission (not BIND_VTB_PROVIDER) must be rejected by manifest parser.
                VtbRegistry.Result wrongPerm = bridge.installProviderJson(
                        VALID_PKG, validIdHolder[0].certSha256(),
                        validRi.serviceInfo.permission, manifestJson);
                require(!wrongPerm.ok() && wrongPerm.status() == VtbRegistry.Status.INVALID_MANIFEST,
                        "expected INVALID_MANIFEST for wrong bind permission, got " + wrongPerm.status());

                // 2. Register with Tier P BIND_VTB_PROVIDER + real OS cert pin & remote vtb_tools.json.
                VtbRegistry.Result reg = bridge.installProviderJson(
                        VALID_PKG, validIdHolder[0].certSha256(),
                        VtbContract.PERMISSION_BIND_PROVIDER, manifestJson);
                require(reg.ok() && reg.status() == VtbRegistry.Status.REGISTERED,
                        "expected REGISTERED, got " + reg.status() + " (" + reg.reason() + ")");

                // 3. Ladder routes fixture.echo to VTB rung 2.
                LadderRouter.Decision route = bridge.routeCapability("fixture.echo");
                require(route.rung() == LadderRouter.Rung.RUNG_2_VTB,
                        "expected RUNG_2_VTB, got " + route.rung());

                // 4. Invoke fixture.echo across Binder into the fixture's separate UID.
                FastTools.Result invoke = bridge.invokeTool("turn-vtb-live", "fixture.echo", "{\"ping\":1}");
                require(invoke.status == FastTools.Status.VERIFIED,
                        "expected VERIFIED, got " + invoke.status + " " + invoke.json);
                JSONObject payload = new JSONObject(invoke.json.optString("output", "{}"));
                int remoteUid = payload.getInt("remote_uid");
                require(remoteUid == validIdHolder[0].uid() && remoteUid != Process.myUid(),
                        "expected execution in remote UID " + validIdHolder[0].uid() + ", got " + remoteUid);
                require(VALID_PKG.equals(payload.getString("remote_pkg")),
                        "unexpected remote_pkg: " + payload);

                // 5. Inbound goal from pinned valid UID accepted; foreign UID spoofing VALID_PKG rejected!
                VtbInboundGate.Decision validInbound = bridge.submitInboundGoal(
                        validIdHolder[0].uid(), VALID_PKG, "fixture.echo", VtbEffectClass.READ);
                require(validInbound.status() == VtbInboundGate.Status.ALLOWED,
                        "valid pinned UID inbound goal refused: " + validInbound.status());

                VtbInboundGate.Decision spoofInbound = bridge.submitInboundGoal(
                        foreignIdHolder[0].uid(), VALID_PKG, "fixture.echo", VtbEffectClass.READ);
                require(spoofInbound.status() == VtbInboundGate.Status.UNKNOWN_PROVIDER,
                        "foreign UID spoofing valid provider must be refused: " + spoofInbound.status());

                // 6. Re-registering VALID_PKG with foreign cert must be refused (SIGNER_CHANGED).
                VtbRegistry.Result signerChanged = bridge.installProviderJson(
                        VALID_PKG, foreignIdHolder[0].certSha256(),
                        VtbContract.PERMISSION_BIND_PROVIDER, manifestJson);
                require(!signerChanged.ok() && signerChanged.status() == VtbRegistry.Status.SIGNER_CHANGED,
                        "expected SIGNER_CHANGED, got " + signerChanged.status());

                return "remoteUid=" + remoteUid + " actuatorUid=" + Process.myUid()
                        + " rung=" + route.rung() + " spoof=REFUSED signerChanged=REFUSED";
            } finally {
                try {
                    ctx.unbindService(conn);
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
        }, out, failures);

        boolean allPass = failures.isEmpty();
        out.putString("passed", String.valueOf(passed));
        out.putString("failed", String.valueOf(failures.size()));
        out.putString("pass", String.valueOf(allPass));
        if (!failures.isEmpty()) {
            out.putString("failures", String.join(" | ", failures));
        }
        return out;
    }

    private static VtbDispatcher.ExecutionReport invokeRemoteFixture(
            IBinder binder, String toolId, String argsJson) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(FIXTURE_DESCRIPTOR);
            data.writeString(toolId);
            data.writeString(argsJson);
            boolean ok = binder.transact(FIXTURE_TRANSACTION_INVOKE, data, reply, 0);
            if (!ok) {
                return new VtbDispatcher.ExecutionReport(false, "{\"error\":\"transact_false\"}");
            }
            reply.readException();
            String res = reply.readString();
            return new VtbDispatcher.ExecutionReport(res != null && !res.isEmpty(), res == null ? "{}" : res);
        } catch (Exception e) {
            return new VtbDispatcher.ExecutionReport(
                    false, "{\"error\":\"" + e.getClass().getSimpleName() + "\"}");
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static String loadRemoteToolsJson(PackageManager pm, ServiceInfo si) throws Exception {
        require(si.metaData != null, "service missing meta-data");
        int resId = si.metaData.getInt(VtbContract.META_DATA_TOOLS, 0);
        require(resId != 0, "missing meta-data " + VtbContract.META_DATA_TOOLS);
        Resources res = pm.getResourcesForApplication(si.packageName);
        try (InputStream in = res.openRawResource(resId)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                baos.write(buf, 0, n);
            }
            return baos.toString(StandardCharsets.UTF_8);
        }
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

    private static void require(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }
}
