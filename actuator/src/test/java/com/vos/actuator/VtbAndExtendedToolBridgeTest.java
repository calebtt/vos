package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.locked.LockedCommandGate;
import com.vos.actuator.memory.OwnerMemory;
import com.vos.actuator.mode.ModeController;
import com.vos.actuator.mode.ModeSource;
import com.vos.actuator.sensors.CameraLookController;
import com.vos.actuator.sensors.TypedDataQueryEngine;
import com.vos.actuator.tools.Scratchpad;
import com.vos.vtb.LadderRouter;
import com.vos.vtb.PeerAgentDelegator;
import com.vos.vtb.VtbCallerIdentity;
import com.vos.vtb.VtbContract;
import com.vos.vtb.VtbDispatcher;
import com.vos.vtb.VtbEffectClass;
import com.vos.vtb.VtbInboundGate;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * End-to-end live-path integration tests for {@link VtbRuntimeBridge} and the extended
 * M3/M5 tools wired into {@link M2ToolBridge} ({@code scratchpad_*}, {@code device_query},
 * {@code camera_look}, {@code vtb_list}, {@code vtb_invoke}).
 */
public final class VtbAndExtendedToolBridgeTest {
    private static final String NOTES_PKG = "com.vos.ref.notes";
    private static final String NOTES_CERT =
            "1111111111111111111111111111111111111111111111111111111111111111";

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private ModeController modeController(AtomicReference<String> stored, List<Map<String, Object>> audit) {
        return new ModeController(
                new ModeController.ModeStore() {
                    @Override public String readModeWire() { return stored.get(); }
                    @Override public String writeModeWire(String w, String s) { stored.set(w); return null; }
                },
                () -> false,
                ModeController.Hooks.NOOP,
                () -> 1_000L,
                audit::add);
    }

    @Test
    public void extendedM3AndM5ToolsDispatchThroughModeLockAndAuditGates() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        AtomicReference<String> storedMode = new AtomicReference<>("full");
        AtomicBoolean auditWritable = new AtomicBoolean(true);
        AtomicLong clock = new AtomicLong(100_000L);
        ModeController mode = modeController(storedMode, audit);

        File ceDir = tmp.newFolder("ce_files");
        Scratchpad scratchpad = new Scratchpad(
                ceDir, clock::get, auditWritable::get, audit::add, List::of, Scratchpad.Limits.DEFAULT);

        TypedDataQueryEngine queryEngine = new TypedDataQueryEngine(new TypedDataQueryEngine.Platform() {
            @Override public int countPhotosBetween(long fromWallMs, long toWallMs) { return 7; }
            @Override public Boolean isBluetoothEnabled() { return Boolean.TRUE; }
            @Override public TypedDataQueryEngine.StorageStats readInternalStorage() {
                return new TypedDataQueryEngine.StorageStats(32L * 1024 * 1024 * 1024, 128L * 1024 * 1024 * 1024);
            }
            @Override public List<TypedDataQueryEngine.InstalledApp> listAppsInstalledSince(long sinceWallMs) {
                return List.of(new TypedDataQueryEngine.InstalledApp("org.example.app", "Example", 90_000L));
            }
        }, audit::add);

        CameraLookController camera = new CameraLookController(
                () -> new byte[] {1, 2, 3, 4},
                frame -> "EXP 2027-01",
                (turnId, m, target, frame, forbid) -> "A red ceramic mug on a desk.",
                null,
                new CameraLookController.Indicator() {
                    @Override public void onCameraStarted(String turnId) { }
                    @Override public void onCameraStopped(String turnId) { }
                },
                turnId -> "t-live".equals(turnId),
                mode::isPaused,
                auditWritable::get,
                audit::add);

        VtbCallerIdentity notesCaller = new VtbCallerIdentity(10200, NOTES_PKG, NOTES_CERT, true);
        VtbRuntimeBridge vtb = new VtbRuntimeBridge(
                mode,
                auditWritable::get,
                audit::add,
                clock::get,
                (tool, args) -> new VtbDispatcher.ExecutionReport(true, "{\"note_id\":\"n42\"}"),
                (tool, args, report) -> VtbDispatcher.OracleVerdict.PASS,
                (tool, args) -> true,
                uid -> uid == 10200 ? notesCaller : null);

        String manifestJson = "{\"schema_version\":1,\"tools\":["
                + "{\"tool_id\":\"notes.create\",\"description\":\"Create note\",\"effect_class\":\"reversible\",\"preferred_model_class\":\"fast_text\"},"
                + "{\"tool_id\":\"messages.send\",\"description\":\"Send message\",\"effect_class\":\"irreversible\"}"
                + "]}";
        assertTrue(vtb.installProviderJson(NOTES_PKG, NOTES_CERT, VtbContract.PERMISSION_BIND_PROVIDER, manifestJson).ok());
        assertEquals(LadderRouter.Rung.RUNG_2_VTB, vtb.routeCapability("notes.create").rung());
        assertEquals(LadderRouter.Rung.RUNG_8_UI_LOOP, vtb.routeCapability("missing.tool").rung());

        M2ToolBridge bridge = new M2ToolBridge(
                mode, null, null, null, null, null, null, null, null,
                auditWritable::get, new LockedCommandGate(audit::add))
                .withExtendedModules(new M2ToolBridge.ExtendedModules(scratchpad, queryEngine, camera, vtb));

        M2ToolBridge.CallContext unlocked = M2ToolBridge.CallContext.unlocked("t-live", 10001, false);

        // 1. Scratchpad write -> read -> clear
        FastTools.Result sw = bridge.run(unlocked, "scratchpad_write",
                "{\"goal_id\":\"g1\",\"kind\":\"breadcrumb\",\"text\":\"Tried settings tab\"}");
        assertEquals(FastTools.Status.VERIFIED, sw.status);
        FastTools.Result sr = bridge.run(unlocked, "scratchpad_read", "{\"goal_id\":\"g1\"}");
        assertEquals(FastTools.Status.VERIFIED, sr.status);
        assertEquals(1, sr.json.getInt("count"));
        assertEquals(FastTools.Status.VERIFIED,
                bridge.run(unlocked, "scratchpad_clear", "{\"goal_id\":\"g1\"}").status);

        // 2. Typed device/data queries (0 rung-7 steps, honest UNSUPPORTED for SMS)
        FastTools.Result bt = bridge.run(unlocked, "device_query", "{\"kind\":\"bluetooth_state\"}");
        assertEquals(FastTools.Status.VERIFIED, bt.status);
        assertEquals(0, bt.json.getInt("rung7_steps"));
        assertEquals(0, bt.json.getInt("cloud_images"));
        FastTools.Result sms = bridge.run(unlocked, "device_query", "{\"kind\":\"sms_count\"}");
        assertEquals(FastTools.Status.FAILED, sms.status);
        assertEquals("UNSUPPORTED", sms.json.getString("query_status"));

        // 3. Ephemeral camera_look (offline READ, frame_kept=false)
        FastTools.Result camRes = bridge.run(unlocked, "camera_look", "{\"mode\":\"read\"}");
        assertEquals(FastTools.Status.VERIFIED, camRes.status);
        assertFalse(camRes.json.getBoolean("frame_kept"));
        assertEquals(CameraLookController.FRAME_NOT_KEPT, camRes.json.getString("record_note"));
        assertEquals("EXP 2027-01", camRes.json.getString("answer"));

        // 4. VTB list + oracle-verified invoke
        FastTools.Result listed = bridge.run(unlocked, "vtb_list", "{}");
        assertEquals(FastTools.Status.VERIFIED, listed.status);
        assertEquals(2, listed.json.getInt("count"));

        FastTools.Result invoked = bridge.run(unlocked, "vtb_invoke",
                "{\"tool_id\":\"notes.create\",\"args\":{\"title\":\"milk\"}}");
        assertEquals(FastTools.Status.VERIFIED, invoked.status);
        assertEquals("VERIFIED", invoked.json.getString("vtb_status"));
        assertEquals("{\"note_id\":\"n42\"}", invoked.json.getString("output"));

        // 5. Inbound provider deferral + owner block + peer delegation
        VtbInboundGate.Decision deferred = vtb.submitInboundGoal(
                10200, NOTES_PKG, "messages.send", VtbEffectClass.REVERSIBLE);
        assertEquals(VtbInboundGate.Status.DEFERRED, deferred.status());
        assertTrue(vtb.blockInboundProvider(NOTES_PKG));
        assertEquals(VtbInboundGate.Status.BLOCKED_BY_OWNER,
                vtb.submitInboundGoal(10200, NOTES_PKG, "notes.create", VtbEffectClass.REVERSIBLE).status());

        PeerAgentDelegator.DelegationResult del = vtb.delegateToPeer("t-live",
                new PeerAgentDelegator.DelegationRequest(
                        "d1", notesCaller, "notes.create", "Make note: milk",
                        "{\"title\":\"milk\"}", VtbEffectClass.REVERSIBLE, 0, 5));
        assertEquals(PeerAgentDelegator.Status.VERIFIED, del.status());

        // 6. Locked screen refuses all extended tools with "Unlock to do that."
        M2ToolBridge.CallContext locked = new M2ToolBridge.CallContext(
                "t-live", 10001, true, false, false, true,
                OwnerMemory.Origin.OWNER_TURN, ModeSource.SESSION_TOOL);
        for (String tool : new String[] {"scratchpad_write", "device_query", "camera_look", "vtb_invoke"}) {
            FastTools.Result r = bridge.run(locked, tool, "{}");
            assertEquals(tool, FastTools.Status.FAILED, r.status);
            assertEquals(tool, "unlock_required", r.json.optString("detail"));
            assertEquals(tool, "Unlock to do that.", r.json.optString("spoken"));
        }

        // 7. Unwritable audit refuses state-changing extended tools fail-closed
        auditWritable.set(false);
        FastTools.Result blockedAudit = bridge.run(unlocked, "vtb_invoke",
                "{\"tool_id\":\"notes.create\",\"args\":{}}");
        assertEquals(FastTools.Status.FAILED, blockedAudit.status);
        assertEquals(FastTools.AUDIT_REFUSED, blockedAudit.json.optString("detail"));

        // 8. PAUSED mode refuses all extended tools
        auditWritable.set(true);
        storedMode.set("paused");
        ModeController pausedMode = modeController(storedMode, audit);
        M2ToolBridge pausedBridge = new M2ToolBridge(
                pausedMode, null, null, null, null, null, null, null, null,
                auditWritable::get, new LockedCommandGate(audit::add))
                .withExtendedModules(new M2ToolBridge.ExtendedModules(scratchpad, queryEngine, camera, vtb));
        assertEquals("mode_paused",
                pausedBridge.run(unlocked, "device_query", "{\"kind\":\"bluetooth_state\"}").json.optString("detail"));
    }
}
