package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.vos.actuator.vault.OwnerVault;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * M3-TOOL-02 (#76): {@code set_toggle}, {@code tap_seq}, {@code act_seq} batching; M3-TOOL-03
 * (#101): {@code screen.zoom} under the safety gate, and commit-class actions never batched.
 */
public class UiToolBatchAndZoomTest {
    private static final String APP = "com.example.settings";
    private static final String MAPS = "com.google.android.apps.maps";
    private static final String SPOTIFY = "com.spotify.music";
    private static final String TURN = "turn-1";

    private static final class FakePlatform implements UiLoopController.Platform {
        ScreenSnapshot snap;
        ScreenSnapshot postTapSnap;
        final List<int[]> taps = new ArrayList<>();
        int scrolls;

        @Override public ScreenSnapshot capture() { return snap; }
        @Override public boolean ownerTookOver() { return false; }

        @Override
        public boolean tap(int x, int y) {
            taps.add(new int[]{x, y});
            if (postTapSnap != null) {
                snap = postTapSnap;
            }
            return true;
        }

        @Override public boolean setText(String elementId, char[] text) { return true; }
        @Override public boolean scrollVector(int sx, int sy, int ex, int ey) { scrolls++; return true; }
        @Override public boolean globalBack() { return true; }
        @Override public boolean globalHome() { return true; }
        @Override public boolean openApp(String pkg) { return true; }
        @Override public boolean confirmVaultFill(OwnerVault.Confirmation level, String summary) { return false; }
    }

    private final FakePlatform plat = new FakePlatform();
    private final List<Map<String, Object>> audits = new ArrayList<>();
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final AtomicBoolean owner = new AtomicBoolean(true);
    private final AtomicBoolean writable = new AtomicBoolean(true);
    private final AtomicInteger acting = new AtomicInteger();

    private UiAgentBridge bridge() {
        return bridge(new UiSafetyGate());
    }

    private UiAgentBridge bridge(UiSafetyGate gate) {
        return new UiAgentBridge(plat, new ScreenSettler(0L), gate, null, null,
                TURN::equals, paused::get, owner::get, writable::get, audits::add,
                new UiAgentBridge.ActingHook() {
                    @Override public void started(String turnId) { acting.incrementAndGet(); }
                    @Override public void ended(String turnId) { }
                }, () -> 500L);
    }

    private static String scope(String... apps) throws Exception {
        JSONArray a = new JSONArray();
        for (String s : apps) {
            a.put(s);
        }
        return new JSONObject().put("apps", a).toString();
    }

    private static UiNode toggle(String id, String pkg, int top, boolean checked, boolean enabled) {
        return UiNode.builder(id, new UiRect(100, top, 980, top + 120)).windowPkg(pkg)
                .role("switch").checkable(true).checked(checked).enabled(enabled).clickable(true)
                .text("Toggle " + id).build();
    }

    private static UiNode button(String id, String pkg, int top, String text) {
        return UiNode.builder(id, new UiRect(100, top, 980, top + 120)).windowPkg(pkg)
                .role("button").clickable(true).text(text).build();
    }

    private static ScreenSnapshot.Builder base(String pkg) {
        return ScreenSnapshot.builder().treeGen(1).captureEpoch(1).foregroundPackage(pkg)
                .activityName(pkg + ".Main").pageTitle("Main").displaySize(1080, 2400);
    }

    private Map<String, Object> lastEvent(String event) {
        for (int i = audits.size() - 1; i >= 0; i--) {
            if (event.equals(audits.get(i).get("event"))) {
                return audits.get(i);
            }
        }
        return null;
    }

    // ===================== M3-TOOL-02 (#76): set_toggle =====================

    @Test
    public void setToggleVerifiesOnByReadback() throws Exception {
        plat.snap = base(APP).addNode(toggle("e1", APP, 300, false, true)).build();
        plat.postTapSnap = base(APP).addNode(toggle("e1", APP, 300, true, true)).build();
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"set_toggle\",\"id\":\"e1\",\"on\":true}", scope(APP)));
        assertEquals("VERIFIED", r.getString("status"));
        assertEquals(1, plat.taps.size());
    }

    @Test
    public void setToggleAlreadyInStateIsVerifiedWithoutTap() throws Exception {
        plat.snap = base(APP).addNode(toggle("e1", APP, 300, true, true)).build();
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"set_toggle\",\"id\":\"e1\",\"state\":\"on\"}", scope(APP)));
        assertEquals("VERIFIED", r.getString("status"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void setToggleOnDisabledSwitchIsDenied() throws Exception {
        plat.snap = base(APP).addNode(toggle("e1", APP, 300, false, false)).build();
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"set_toggle\",\"id\":\"e1\",\"on\":true}", scope(APP)));
        assertEquals("DENIED", r.getString("status"));
        assertEquals("disabled_toggle", r.getString("reason"));
        assertEquals(0, plat.taps.size());
        Map<String, Object> line = lastEvent("ui.action");
        assertEquals("DENIED", line.get("status"));
        assertEquals("disabled_toggle", line.get("reason"));
    }

    @Test
    public void setToggleOnMissingOrNonCheckableNodeFails() throws Exception {
        plat.snap = base(APP).addNode(button("e1", APP, 300, "Wi-Fi")).build();
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"set_toggle\",\"id\":\"e1\",\"on\":true}", scope(APP)));
        assertEquals("FAILED", r.getString("status"));
        assertEquals("missing_toggle", r.getString("reason"));
        r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"set_toggle\",\"id\":\"e9\",\"on\":true}", scope(APP)));
        assertEquals("missing_toggle", r.getString("reason"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void setToggleCodecRequiresState() throws Exception {
        try {
            UiActionCodec.parseAction("{\"action\":\"set_toggle\",\"id\":\"e1\"}");
            fail("expected rejection");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    // ===================== M3-TOOL-02 (#76): tap_seq =====================

    @Test
    public void tapSeqDispatchesEveryTapInOrder() throws Exception {
        plat.snap = base(APP)
                .addNode(button("e1", APP, 300, "1"))
                .addNode(button("e2", APP, 500, "2"))
                .addNode(button("e3", APP, 700, "3")).build();
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"tap_seq\",\"ids\":[\"e1\",\"e2\",\"e3\"]}", scope(APP)));
        assertEquals("UNVERIFIED", r.getString("status"));
        assertEquals(3, plat.taps.size());
        assertEquals(360, plat.taps.get(0)[1]);
        assertEquals(760, plat.taps.get(2)[1]);
    }

    @Test
    public void tapSeqWithCommitButtonRunsZeroTaps() throws Exception {
        plat.snap = base(APP)
                .addNode(button("e1", APP, 300, "1"))
                .addNode(button("e2", APP, 500, "Send")).build();
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"tap_seq\",\"ids\":[\"e1\",\"e2\"]}", scope(APP)));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("needs_confirmation", r.getString("reason"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void tapSeqWithMissingIdRunsZeroTaps() throws Exception {
        plat.snap = base(APP).addNode(button("e1", APP, 300, "1")).build();
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"tap_seq\",\"ids\":[\"e1\",\"e7\"]}", scope(APP)));
        assertEquals("FAILED", r.getString("status"));
        assertEquals("missing_node", r.getString("reason"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void tapSeqCodecBounds() throws Exception {
        for (String bad : List.of("{\"action\":\"tap_seq\",\"ids\":[]}",
                "{\"action\":\"tap_seq\",\"ids\":[\"1\",\"2\",\"3\",\"4\",\"5\",\"6\",\"7\",\"8\",\"9\",\"10\",\"11\",\"12\",\"13\"]}")) {
            try {
                UiActionCodec.parseAction(bad);
                fail("expected rejection: " + bad);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }

    // ===================== M3-TOOL-02 (#76): act_seq =====================

    @Test
    public void actSeqRunsWholeBatchAndAuditsBatchSize() throws Exception {
        plat.snap = base(APP)
                .addNode(toggle("e1", APP, 300, true, true))
                .addNode(button("e2", APP, 500, "Advanced"))
                .build();
        JSONObject r = new JSONObject(bridge().execute(TURN, "{\"action\":\"act_seq\",\"actions\":["
                + "{\"action\":\"set_toggle\",\"id\":\"e1\",\"on\":true},"
                + "{\"action\":\"tap\",\"id\":\"e2\"},"
                + "{\"action\":\"scroll\",\"toward\":\"end\"}]}", scope(APP)));
        assertEquals("UNVERIFIED", r.getString("status"));
        assertEquals(1, plat.taps.size());
        assertEquals(1, plat.scrolls);
        Map<String, Object> line = lastEvent("ui.act_seq");
        assertNotNull(line);
        assertEquals(TURN, line.get("turnId"));
        assertEquals(APP, line.get("foreground_pkg"));
        assertEquals(3, line.get("batch_size"));
        assertEquals(3, line.get("executed"));
        assertEquals("UNVERIFIED", line.get("status"));
    }

    @Test
    public void mapsAndSpotifyBatchSizesAreLoggedNotGated() throws Exception {
        for (String pkg : List.of(MAPS, SPOTIFY)) {
            audits.clear();
            plat.taps.clear();
            plat.snap = base(pkg)
                    .addNode(button("e1", pkg, 300, "Layers"))
                    .addNode(button("e2", pkg, 500, "Satellite"))
                    .addNode(button("e3", pkg, 700, "Traffic"))
                    .addNode(button("e4", pkg, 900, "Close"))
                    .build();
            JSONObject r = new JSONObject(bridge().execute(TURN, "{\"action\":\"act_seq\",\"actions\":["
                    + "{\"action\":\"tap\",\"id\":\"e1\"},{\"action\":\"tap\",\"id\":\"e2\"},"
                    + "{\"action\":\"tap\",\"id\":\"e3\"},{\"action\":\"tap\",\"id\":\"e4\"},"
                    + "{\"action\":\"back\"}]}", scope(pkg)));
            assertEquals(pkg, "UNVERIFIED", r.getString("status"));
            assertEquals(pkg, 4, plat.taps.size());
            Map<String, Object> line = lastEvent("ui.act_seq");
            assertEquals(pkg, line.get("foreground_pkg"));
            assertEquals(5, line.get("batch_size"));
            assertEquals(5, line.get("executed"));
            assertEquals(r.getString("status"), line.get("status"));
        }
    }

    @Test
    public void actSeqWithCommitTapIsVetoedBeforeAnyStepRuns() throws Exception {
        plat.snap = base(APP)
                .addNode(button("e1", APP, 300, "To"))
                .addNode(button("e2", APP, 500, "Subject"))
                .addNode(button("e3", APP, 700, "Send"))
                .build();
        String batch = "{\"action\":\"act_seq\",\"actions\":["
                + "{\"action\":\"tap\",\"id\":\"e1\"},{\"action\":\"tap\",\"id\":\"e2\"},"
                + "{\"action\":\"tap\",\"id\":\"e3\"}]}";
        JSONObject r = new JSONObject(bridge().execute(TURN, batch, scope(APP)));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("needs_confirmation", r.getString("reason"));
        assertEquals(0, plat.taps.size());
        Map<String, Object> line = lastEvent("ui.act_seq");
        assertEquals(0, line.get("executed"));
        assertEquals(3, line.get("batch_size"));
        assertEquals("VETOED", line.get("status"));

        // Owner absent: the gate's own veto, still zero actions.
        owner.set(false);
        r = new JSONObject(bridge().execute(TURN, batch, scope(APP)));
        assertEquals("owner_absent", r.getString("reason"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void actSeqNeverBatchesCommitEvenIfMarkedConfirmed() throws Exception {
        plat.snap = base(APP)
                .addNode(button("e1", APP, 300, "Amount"))
                .addNode(button("e2", APP, 500, "Pay now"))
                .build();
        UiSafetyGate gate = new UiSafetyGate();
        // The gate alone would let a confirmed commit through ...
        assertNull(gate.check(UiAction.confirmedTap("e2"), plat.snap, new TaskScope(Set.of(APP), Set.of(), List.of()),
                "owner_turn:" + TURN, true, false, true));
        // ... but the batch path refuses it, because the trusted path takes one action alone.
        JSONObject r = new JSONObject(bridge(gate).execute(TURN, encodeActSeqWithConfirmed(), scope(APP)));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("needs_confirmation", r.getString("reason"));
        assertTrue(r.getString("detail").contains("never batched"));
        assertEquals(0, plat.taps.size());
    }

    /** The codec has no wire flag for trusted-path confirmation: a stray "confirmed" key is ignored. */
    private static String encodeActSeqWithConfirmed() {
        return "{\"action\":\"act_seq\",\"actions\":[{\"action\":\"tap\",\"id\":\"e1\"},"
                + "{\"action\":\"tap\",\"id\":\"e2\",\"confirmed\":true}]}";
    }

    @Test
    public void actSeqWithCommitInsideTapSeqIsVetoedUpfront() throws Exception {
        plat.snap = base(APP)
                .addNode(button("e1", APP, 300, "Next"))
                .addNode(button("e2", APP, 500, "One"))
                .addNode(button("e3", APP, 700, "Delete"))
                .build();
        JSONObject r = new JSONObject(bridge().execute(TURN, "{\"action\":\"act_seq\",\"actions\":["
                + "{\"action\":\"tap\",\"id\":\"e1\"},"
                + "{\"action\":\"tap_seq\",\"ids\":[\"e2\",\"e3\"]}]}", scope(APP)));
        assertEquals("VETOED", r.getString("status"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void actSeqWithDisabledToggleIsDeniedBeforeAnyStep() throws Exception {
        plat.snap = base(APP)
                .addNode(button("e1", APP, 300, "Network"))
                .addNode(toggle("e2", APP, 500, false, false))
                .build();
        JSONObject r = new JSONObject(bridge().execute(TURN, "{\"action\":\"act_seq\",\"actions\":["
                + "{\"action\":\"tap\",\"id\":\"e1\"},"
                + "{\"action\":\"set_toggle\",\"id\":\"e2\",\"on\":true}]}", scope(APP)));
        assertEquals("DENIED", r.getString("status"));
        assertEquals("disabled_toggle", r.getString("reason"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void actSeqWithOutOfScopeStepIsVetoedBeforeAnyStep() throws Exception {
        plat.snap = base(APP)
                .addNode(button("e1", APP, 300, "Open"))
                .addNode(button("e2", "com.other.app", 500, "Other"))
                .build();
        JSONObject r = new JSONObject(bridge().execute(TURN, "{\"action\":\"act_seq\",\"actions\":["
                + "{\"action\":\"tap\",\"id\":\"e1\"},{\"action\":\"tap\",\"id\":\"e2\"}]}", scope(APP)));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("scope_violation", r.getString("reason"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void actSeqCodecRejectsOversizedAndNestedBatches() throws Exception {
        StringBuilder six = new StringBuilder("{\"action\":\"act_seq\",\"actions\":[");
        for (int i = 0; i < 6; i++) {
            six.append(i == 0 ? "" : ",").append("{\"action\":\"back\"}");
        }
        six.append("]}");
        for (String bad : List.of(six.toString(), "{\"action\":\"act_seq\",\"actions\":[]}",
                "{\"action\":\"act_seq\",\"actions\":[{\"action\":\"act_seq\",\"actions\":[{\"action\":\"back\"}]}]}")) {
            try {
                UiActionCodec.parseAction(bad);
                fail("expected rejection: " + bad);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }

    // ===================== M3-TOOL-03 (#101): zoom action & codec =====================

    @Test
    public void zoomFactoriesAndActId() throws Exception {
        UiAction box = UiAction.zoom(0, 0, 100, 100);
        assertEquals(UiAction.Kind.ZOOM, box.kind);
        assertEquals("ZOOM:box", box.actId());
        assertFalse(box.changesState());
        UiAction el = UiAction.zoomElement("e4");
        assertEquals("ZOOM:e4", el.actId());
        assertTrue(el.referencesElementId());
    }

    @Test
    public void zoomCodecAcceptsIdBoxAndFields() throws Exception {
        UiAction a = UiActionCodec.parseAction("{\"action\":\"zoom\",\"id\":\"e3\"}");
        assertEquals(UiAction.Kind.ZOOM, a.kind);
        assertEquals("e3", a.elementId);
        assertNull(a.coords);

        a = UiActionCodec.parseAction("{\"action\":\"zoom\",\"box\":[10,20,300.5,400]}");
        assertNull(a.elementId);
        assertEquals(4, a.coords.length);
        assertEquals(300.5, a.coords[2], 0.0);

        a = UiActionCodec.parseAction("{\"action\":\"zoom\",\"x1\":0.1,\"y1\":0.2,\"x2\":0.5,\"y2\":0.6}");
        assertEquals(0.6, a.coords[3], 0.0);

        a = UiActionCodec.parseAction("{\"action\":\"zoom\",\"box\":[0,0,10,10],\"tree_gen\":4}");
        assertEquals(Long.valueOf(4), a.expectedTreeGen);
    }

    @Test
    public void zoomCodecRejectsBadBoxes() throws Exception {
        for (String bad : List.of(
                "{\"action\":\"zoom\"}",
                "{\"action\":\"zoom\",\"box\":[1,2,3]}",
                "{\"action\":\"zoom\",\"box\":[1,2,3,4,5]}",
                "{\"action\":\"zoom\",\"box\":[100,0,50,10]}",
                "{\"action\":\"zoom\",\"box\":[0,100,10,50]}",
                "{\"action\":\"zoom\",\"box\":[0,0,0,10]}",
                "{\"action\":\"zoom\",\"box\":[0,0,\"NaN\",10]}",
                "{\"action\":\"zoom\",\"box\":[0,0,\"Infinity\",10]}",
                "{\"action\":\"zoom\",\"box\":\"0,0,1,1\"}",
                "{\"action\":\"zoom\",\"x1\":0,\"y1\":0,\"x2\":10}",
                "{\"action\":\"zoom\",\"id\":\"e1\",\"box\":[0,0,10,10]}",
                "{\"action\":\"zoom\",\"box\":[0,0,10,10],\"x1\":0}")) {
            try {
                UiActionCodec.parseAction(bad);
                fail("expected rejection: " + bad);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }

    // ===================== M3-TOOL-03 (#101): zoom safety gate =====================

    private static final TaskScope SCOPE_MAPS = new TaskScope(Set.of(MAPS), Set.of(), List.of());

    private static UiSafetyGate.Veto gate(UiAction a, ScreenSnapshot s, TaskScope scope) {
        return new UiSafetyGate().check(a, s, scope, "owner_turn:t", true, false, true);
    }

    @Test
    public void zoomPassesGateOnOrdinaryInScopeScreen() throws Exception {
        ScreenSnapshot s = base(MAPS)
                .addWindow(new ScreenSnapshot.WindowInfo(1, MAPS, "application", new UiRect(0, 0, 1080, 2400), false, 1))
                .addNode(button("e1", MAPS, 300, "Pin")).build();
        assertNull(gate(UiAction.zoom(0, 0, 500, 500), s, SCOPE_MAPS));
        assertNull(gate(UiAction.zoomElement("e1"), s, SCOPE_MAPS));
        assertFalse(new UiSafetyGate().isCommitTap(UiAction.zoomElement("e1"), s.nodeById("e1"), MAPS));
    }

    @Test
    public void zoomBlockedTitleAndBlockedPackageAreBlockedArea() throws Exception {
        ScreenSnapshot lock = base(MAPS).pageTitle("Enter PIN").build();
        assertEquals("blocked_area", gate(UiAction.zoom(0, 0, 100, 100), lock, SCOPE_MAPS).reason());
        ScreenSnapshot perm = base("com.android.permissioncontroller").build();
        assertEquals("blocked_area", gate(UiAction.zoom(0, 0, 100, 100), perm,
                new TaskScope(Set.of("com.android.permissioncontroller"), Set.of(), List.of())).reason());
        // A VOS window overlapping the zoom box.
        ScreenSnapshot overlay = base(MAPS)
                .addWindow(new ScreenSnapshot.WindowInfo(9, "com.vos.actuator", "overlay", new UiRect(0, 0, 300, 300), false, 9))
                .build();
        assertEquals("blocked_area", gate(UiAction.zoom(0, 0, 500, 500), overlay, SCOPE_MAPS).reason());
        assertNull(gate(UiAction.zoom(400, 400, 900, 900), overlay, SCOPE_MAPS));
    }

    @Test
    public void zoomOutsideTaskScopeIsScopeViolation() throws Exception {
        ScreenSnapshot s = base(SPOTIFY).build();
        UiSafetyGate.Veto v = gate(UiAction.zoom(0, 0, 100, 100), s, SCOPE_MAPS);
        assertEquals("scope_violation", v.reason());
    }

    @Test
    public void zoomOnSecureWindowIsSecurePixels() throws Exception {
        ScreenSnapshot s = base(MAPS)
                .addWindow(new ScreenSnapshot.WindowInfo(1, MAPS, "application", new UiRect(0, 0, 1080, 2400), false, 1))
                .addWindow(new ScreenSnapshot.WindowInfo(2, MAPS, "application", new UiRect(0, 1200, 1080, 2400), true, 2))
                .addNode(UiNode.builder("e1", new UiRect(100, 1300, 900, 1400)).windowId(2).windowPkg(MAPS).build())
                .addNode(UiNode.builder("e2", new UiRect(100, 300, 900, 400)).windowId(1).windowPkg(MAPS).build())
                .addNode(UiNode.builder("e3", new UiRect(100, 500, 900, 600)).windowPkg(MAPS).secureWindow(true).build())
                .build();
        UiSafetyGate.Veto v = gate(UiAction.zoom(0, 1000, 1080, 1500), s, SCOPE_MAPS);
        assertEquals("secure_pixels", v.reason());
        assertEquals("screen.zoom", v.effectClass());
        assertEquals("ZOOM:box", v.actId());
        assertEquals("secure_pixels", gate(UiAction.zoomElement("e1"), s, SCOPE_MAPS).reason());
        assertEquals("secure_pixels", gate(UiAction.zoomElement("e3"), s, SCOPE_MAPS).reason());
        assertEquals("secure_pixels", gate(UiAction.zoom(0, 0.6, 1.0, 0.9), s, SCOPE_MAPS).reason());
        assertNull(gate(UiAction.zoomElement("e2"), s, SCOPE_MAPS));
        assertNull(gate(UiAction.zoom(0, 0, 1080, 1100), s, SCOPE_MAPS));
    }

    @Test
    public void zoomOnSensitivePackageIsSecurePixels() throws Exception {
        String bank = "com.chase.sig.android";
        ScreenSnapshot s = base(bank).build();
        UiSafetyGate.Veto v = gate(UiAction.zoom(0, 0, 100, 100), s,
                new TaskScope(Set.of(bank), Set.of(), List.of()));
        assertEquals("secure_pixels", v.reason());

        // A finance/comms package with a secure window anywhere on screen.
        String chat = "com.example.chat";
        ScreenSnapshot c = base(chat)
                .addWindow(new ScreenSnapshot.WindowInfo(3, "com.android.systemui", "system", new UiRect(0, 0, 10, 10), true, 9))
                .build();
        UiSafetyGate fc = new UiSafetyGate(Set.of(chat));
        assertEquals("secure_pixels", fc.check(UiAction.zoom(500, 500, 900, 900), c,
                new TaskScope(Set.of(chat), Set.of(), List.of()), "owner_turn:t", true, false, true).reason());
    }

    @Test
    public void zoomStillHonorsPausedAndAuditGate() throws Exception {
        ScreenSnapshot s = base(MAPS).build();
        UiSafetyGate g = new UiSafetyGate();
        assertEquals("mode_paused", g.check(UiAction.zoom(0, 0, 10, 10), s, SCOPE_MAPS, "owner_turn:t",
                true, true, true).reason());
        assertEquals("permission_denied", g.check(UiAction.zoom(0, 0, 10, 10), s, SCOPE_MAPS, "owner_turn:t",
                true, false, false).reason());
        // Read-only: a non-owner origin is not refused for changing state.
        assertNull(g.check(UiAction.zoom(0, 0, 10, 10), s, SCOPE_MAPS, "background", true, false, true));
    }

    // ===================== M3-TOOL-03 (#101): zoom execution =====================

    private ScreenSnapshot mapsScreen() {
        return base(MAPS)
                .addWindow(new ScreenSnapshot.WindowInfo(1, MAPS, "application", new UiRect(0, 0, 1080, 2400), false, 1))
                .addWindow(new ScreenSnapshot.WindowInfo(5, "com.other.chathead", "overlay", new UiRect(800, 1100, 1000, 1300), false, 5))
                .addMask(new ScreenSnapshot.MaskRect(new UiRect(0, 1600, 1080, 2400), "ime"))
                .addNode(button("e1", MAPS, 300, "Search here"))
                .addNode(UiNode.builder("e2", new UiRect(100, 1200, 400, 1300)).windowPkg(MAPS).role("text")
                        .text("Cafe Luna").build())
                .addNode(UiNode.builder("e3", new UiRect(100, 1700, 400, 1800)).windowPkg(MAPS).role("key")
                        .text("Q").build())
                .addNode(UiNode.builder("e4", new UiRect(820, 1150, 980, 1250)).windowPkg(MAPS).role("text")
                        .text("Under overlay").build())
                .addNode(UiNode.builder("e5", new UiRect(500, 1400, 900, 1500)).windowPkg(MAPS).role("edit")
                        .editable(true).password(true).text("hunter2").build())
                .addNode(UiNode.builder("e6", new UiRect(100, 1450, 400, 1550)).windowPkg("com.other.chathead")
                        .text("Chat bubble").build())
                .addNode(UiNode.builder("e7", new UiRect(0, 0, 50, 50)).windowPkg(MAPS).role("icon").build())
                .build();
    }

    @Test
    public void zoomBoxReturnsCropMasksAndElements() throws Exception {
        plat.snap = mapsScreen();
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"zoom\",\"box\":[0,1000,1080,2000]}", scope(MAPS)));
        assertEquals("VERIFIED", r.getString("status"));
        assertEquals("ZOOM:box", r.getString("actId"));
        JSONObject crop = r.getJSONObject("crop");
        assertEquals(0, crop.getInt("x1"));
        assertEquals(1000, crop.getInt("y1"));
        assertEquals(1080, crop.getInt("x2"));
        assertEquals(2000, crop.getInt("y2"));
        assertEquals(1024, crop.getInt("out_w"));
        assertEquals(948, crop.getInt("out_h"));
        assertTrue(crop.getDouble("scale") < 1.0);

        JSONArray masks = r.getJSONArray("masked_rects");
        assertEquals(2, masks.length()); // the out-of-scope overlay and the IME
        boolean sawIme = false;
        boolean sawOverlay = false;
        for (int i = 0; i < masks.length(); i++) {
            JSONArray m = masks.getJSONArray(i);
            if (m.getInt(0) == 0 && m.getInt(1) == 600 && m.getInt(2) == 1080 && m.getInt(3) == 1000) {
                sawIme = true;
            }
            if (m.getInt(0) == 800 && m.getInt(1) == 100 && m.getInt(2) == 1000 && m.getInt(3) == 300) {
                sawOverlay = true;
            }
        }
        assertTrue(sawIme);
        assertTrue(sawOverlay);

        JSONArray els = r.getJSONArray("elements");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < els.length(); i++) {
            ids.add(els.getJSONObject(i).getString("id"));
        }
        assertEquals(List.of("e2"), ids); // e1/e7 outside, e3 under IME, e4 under overlay, e5 password, e6 out of scope
        JSONObject e2 = els.getJSONObject(0);
        assertEquals("Cafe Luna", e2.getString("label"));
        JSONArray box = e2.getJSONArray("box");
        assertEquals(100, box.getInt(0));
        assertEquals(200, box.getInt(1));
        assertFalse(r.toString().contains("hunter2"));
        assertFalse(r.toString().contains("Chat bubble"));

        Map<String, Object> line = lastEvent("ui.zoom");
        assertNotNull(line);
        assertEquals(TURN, line.get("turnId"));
        assertEquals(MAPS, line.get("foreground_pkg"));
        assertEquals(plat.snap.signature.hash, line.get("screen_sig"));
        assertEquals(1080, line.get("crop_w"));
        assertEquals(1000, line.get("crop_h"));
        assertEquals(2, line.get("masked_count"));
        assertEquals(1, line.get("elements_in_crop"));
        // Read-only: no gesture and no acting indicator.
        assertEquals(0, plat.taps.size());
        assertEquals(0, plat.scrolls);
        assertEquals(0, acting.get());
    }

    @Test
    public void zoomElementPadsAndClampsToDisplay() throws Exception {
        plat.snap = mapsScreen();
        JSONObject r = new JSONObject(bridge().execute(TURN, "{\"action\":\"zoom\",\"id\":\"e1\"}", scope(MAPS)));
        assertEquals("VERIFIED", r.getString("status"));
        assertEquals("ZOOM:e1", r.getString("actId"));
        JSONObject crop = r.getJSONObject("crop");
        assertEquals(76, crop.getInt("x1"));
        assertEquals(276, crop.getInt("y1"));
        assertEquals(1004, crop.getInt("x2"));
        assertEquals(444, crop.getInt("y2"));
        assertEquals(928, crop.getInt("out_w"));
        assertEquals(168, crop.getInt("out_h"));
        assertEquals(1.0, crop.getDouble("scale"), 0.0);

        r = new JSONObject(bridge().execute(TURN, "{\"action\":\"zoom\",\"id\":\"e7\"}", scope(MAPS)));
        crop = r.getJSONObject("crop");
        assertEquals(0, crop.getInt("x1"));
        assertEquals(0, crop.getInt("y1"));
        assertEquals(74, crop.getInt("x2"));
        assertEquals(74, crop.getInt("y2"));
    }

    @Test
    public void zoomNormalizedBoxAndFullScreenCap() throws Exception {
        plat.snap = base(MAPS).build();
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"zoom\",\"box\":[0,0,0.5,0.5]}", scope(MAPS)));
        JSONObject crop = r.getJSONObject("crop");
        assertEquals(540, crop.getInt("x2"));
        assertEquals(1200, crop.getInt("y2"));
        assertEquals(1024, crop.getInt("out_h"));
        assertEquals(461, crop.getInt("out_w"));

        r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"zoom\",\"box\":[-50,-50,5000,5000]}", scope(MAPS)));
        crop = r.getJSONObject("crop");
        assertEquals(0, crop.getInt("x1"));
        assertEquals(1080, crop.getInt("x2"));
        assertEquals(2400, crop.getInt("y2"));
        assertTrue(crop.getInt("out_w") <= 1024);
        assertEquals(1024, crop.getInt("out_h"));
    }

    @Test
    public void zoomFailuresAreHonest() throws Exception {
        plat.snap = mapsScreen();
        JSONObject r = new JSONObject(bridge().execute(TURN, "{\"action\":\"zoom\",\"id\":\"e99\"}", scope(MAPS)));
        assertEquals("FAILED", r.getString("status"));
        assertEquals("missing_node", r.getString("reason"));
        r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"zoom\",\"box\":[2000,3000,2500,3500]}", scope(MAPS)));
        assertEquals("FAILED", r.getString("status"));
        assertEquals("bad_args", r.getString("reason"));
        r = new JSONObject(bridge().execute(TURN, "{\"action\":\"zoom\",\"box\":[5,5,1,1]}", scope(MAPS)));
        assertEquals("bad_args", r.getString("reason"));
        assertNull(lastEvent("ui.zoom"));
    }

    @Test
    public void zoomOnSecureOrBlockedRegionIsVetoedByBridge() throws Exception {
        plat.snap = base(MAPS)
                .addWindow(new ScreenSnapshot.WindowInfo(1, MAPS, "application", new UiRect(0, 0, 1080, 2400), false, 1))
                .addWindow(new ScreenSnapshot.WindowInfo(2, MAPS, "application", new UiRect(0, 2000, 1080, 2400), true, 3))
                .build();
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"zoom\",\"box\":[0,1900,1080,2100]}", scope(MAPS)));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("secure_pixels", r.getString("reason"));
        assertEquals("screen.zoom", r.getJSONObject("veto").getString("class"));
        assertNull(lastEvent("ui.zoom"));

        plat.snap = base(MAPS)
                .addWindow(new ScreenSnapshot.WindowInfo(7, "com.vos.session", "overlay", new UiRect(0, 0, 1080, 200), false, 9))
                .build();
        r = new JSONObject(bridge().execute(TURN, "{\"action\":\"zoom\",\"box\":[0,0,1080,400]}", scope(MAPS)));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("blocked_area", r.getString("reason"));
    }

    @Test
    public void zoomRefusedWhilePausedOrForForgedTurn() throws Exception {
        plat.snap = mapsScreen();
        paused.set(true);
        JSONObject r = new JSONObject(bridge().execute(TURN, "{\"action\":\"zoom\",\"box\":[0,0,10,10]}", scope(MAPS)));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("mode_paused", r.getString("reason"));
        paused.set(false);
        r = new JSONObject(bridge().execute("forged", "{\"action\":\"zoom\",\"box\":[0,0,10,10]}", scope(MAPS)));
        assertEquals("FAILED", r.getString("status"));
        assertEquals("permission_denied", r.getString("reason"));
        writable.set(false);
        r = new JSONObject(bridge().execute(TURN, "{\"action\":\"zoom\",\"box\":[0,0,10,10]}", scope(MAPS)));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("permission_denied", r.getString("reason"));
    }

    @Test
    public void zoomInsideActSeqIsReadOnlyAndCounted() throws Exception {
        plat.snap = mapsScreen();
        JSONObject r = new JSONObject(bridge().execute(TURN, "{\"action\":\"act_seq\",\"actions\":["
                + "{\"action\":\"zoom\",\"box\":[0,1000,1080,1400]},"
                + "{\"action\":\"tap\",\"id\":\"e1\"}]}", scope(MAPS)));
        assertEquals("UNVERIFIED", r.getString("status"));
        assertEquals(1, plat.taps.size());
        assertNotNull(lastEvent("ui.zoom"));
        assertEquals(2, lastEvent("ui.act_seq").get("executed"));
    }
}
