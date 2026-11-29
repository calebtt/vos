package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.vault.OwnerVault;
import com.vos.actuator.worklog.TakeoverController;
import com.vos.actuator.worklog.ThermalGuard;
import com.vos.actuator.worklog.WorkLog;
import com.vos.actuator.worklog.WorkLogEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Live M3 guards on {@link UiAgentBridge#observe} and {@link UiAgentBridge#execute}
 * (M3-INJ-02 #93, M3-INJ-03 #94, M3-TAKEOVER-01 #99, M3-THERM-01 #100).
 */
public class UiAgentBridgeGuardsTest {
    private static final String NOTES = "com.example.notes";
    private static final String BANK = "com.chase.sig.android";
    private static final String AUTH = "com.google.android.apps.authenticator2";
    private static final String SIGNAL = "org.thoughtcrime.securesms";
    private static final String CHROME = "com.android.chrome";
    private static final String OTP = "482913";

    @Test
    public void highRiskOtpObservedInOneAppIsVetoedWhenTypedOutsideFlows() throws Exception {
        assertTaintVeto(BANK, "Your verification code is " + OTP, false, OTP, "(finance)", "type", NOTES);
        assertTaintVeto(AUTH, "GitHub\n482 913", false, OTP, "(authenticator)", "type", NOTES);
        assertTaintVeto(SIGNAL, "Signal code " + OTP, false, OTP, "(comms)", "search", NOTES);
    }

    @Test
    public void secureWindowSecretIsVetoedWhenTypedOutsideFlows() throws Exception {
        assertTaintVeto("com.example.vault", "MasterPassPhrase!", true, "MasterPassPhrase!",
                "(secure_window)", "type", NOTES);
    }

    @Test
    public void browserUrlBarIsNetworkSink() throws Exception {
        Harness h = assertTaintVeto(BANK, "Your verification code is " + OTP, false, OTP,
                "(finance)", "navigate", CHROME);
        boolean network = false;
        for (Map<String, Object> line : h.audit) {
            Object detail = line.get("detail");
            if (detail != null && detail.toString().contains("to network")) {
                network = true;
            }
        }
        assertTrue("browser outbound must be evaluated as the network sink", network);
    }

    @Test
    public void declaredFlowAllowsTheSameCopy() throws Exception {
        Harness h = harness(null, null, null, null);
        String scope = "{\"apps\":[\"" + BANK + "\",\"" + NOTES + "\"],\"flows\":[{\"from\":\""
                + BANK + "\",\"to\":\"" + NOTES + "\"}]}";
        h.plat.snap = screen(BANK, 1, textNode("label", BANK, "Your verification code is " + OTP, false));
        assertEquals("OK", new JSONObject(h.bridge.observe("t-allow", scope)).getString("status"));
        h.plat.snap = screen(NOTES, 2, editNode("e1", NOTES, "edit"));
        assertEquals("OK", new JSONObject(h.bridge.observe("t-allow", scope)).getString("status"));

        JSONObject res = new JSONObject(h.bridge.execute("t-allow", typeJson("e1", OTP), scope));
        assertEquals("UNVERIFIED", res.getString("status"));
        assertEquals(1, h.plat.setTexts);
        assertEquals(OTP, h.plat.lastText);
        assertEquals(1, h.actingStarts);
        assertEquals(1, h.actingEnds);
    }

    @Test
    public void engineScopeViolationVetoesBeforeSetText() throws Exception {
        Harness h = harness(null, null, null, null);
        String notes = "com.example.notes";
        String other = "com.example.other";
        String scope = scope(notes);
        h.plat.snap = screen(other, 1, editNode("e1", notes, "edit"));
        assertEquals("OK", new JSONObject(h.bridge.observe("t-scope", scope)).getString("status"));
        int setTexts = h.plat.setTexts;
        JSONObject res = new JSONObject(h.bridge.execute("t-scope", typeJson("e1", "hello"), scope));
        assertEquals("VETOED", res.getString("status"));
        assertEquals("scope_violation", res.getString("reason"));
        assertTrue(res.getString("detail").contains(other));
        assertEquals(setTexts, h.plat.setTexts);
        assertEquals(0, h.actingStarts);
    }

    @Test
    public void blockedPackageNodesAreNotTainted() throws Exception {
        Harness h = harness(null, null, null, null);
        String other = "com.example.other";
        String scope = scope(NOTES, other);
        h.plat.snap = screen(NOTES, 1,
                textNode("secret", "com.vos.actuator", "Your verification code is " + OTP, false),
                textNode("label", NOTES, "Shopping list", false));
        assertEquals("OK", new JSONObject(h.bridge.observe("t-blocked", scope)).getString("status"));
        h.plat.snap = screen(other, 2, editNode("e1", other, "edit"));
        assertEquals("OK", new JSONObject(h.bridge.observe("t-blocked", scope)).getString("status"));
        JSONObject res = new JSONObject(h.bridge.execute("t-blocked", typeJson("e1", OTP), scope));
        assertEquals("UNVERIFIED", res.getString("status"));
        assertEquals(1, h.plat.setTexts);
        assertEquals(OTP, h.plat.lastText);
    }

    @Test
    public void thermalStopVetoesExecuteWithZeroPlatformCalls() throws Exception {
        WorkLog log = WorkLog.builder().build();
        log.startTask("hot", "Toggle Wi-Fi", null);
        ThermalGuard guard = new ThermalGuard(log, WorkLog.Audit.NONE);
        Harness h = harness(log, null, guard,
                () -> new UiAgentBridge.ThermalReading(ThermalGuard.STOP_HEADROOM, ThermalGuard.Status.SEVERE));
        h.plat.snap = screen("com.example.app", 1, textNode("e1", "com.example.app", "Wi-Fi", false));
        JSONObject res = new JSONObject(h.bridge.execute("t-hot", "{\"action\":\"back\"}", scope("com.example.app")));
        assertEquals("VETOED", res.getString("status"));
        assertEquals("thermal_throttled", res.getString("reason"));
        assertEquals(0, h.plat.captures);
        assertEquals(0, h.plat.mutations());
        assertEquals(0, h.actingStarts);
        assertEquals(WorkLog.Status.STOPPED_THERMAL, log.task("hot").status());
        assertTrue(h.audit.stream().anyMatch(m -> "thermal_throttled".equals(m.get("reason"))));
    }

    @Test
    public void ownerTakeoverVetoesExecuteWithZeroPlatformCalls() throws Exception {
        WorkLog log = WorkLog.builder().build();
        TakeoverController ctl = controller(log);
        ctl.beginTask("owned", "Turn on Wi-Fi");
        ctl.onTouch(TakeoverController.Touch.tap("com.example.app", 180, true, "tapped the switch"));
        assertEquals(TakeoverController.State.CANCELLED_BY_OWNER, ctl.state());

        Harness h = harness(log, ctl, null, null);
        h.plat.snap = screen("com.example.app", 1, textNode("e1", "com.example.app", "Wi-Fi", false));
        JSONObject res = new JSONObject(h.bridge.execute("t-own", "{\"action\":\"back\"}", scope("com.example.app")));
        assertEquals("VETOED", res.getString("status"));
        assertEquals("owner_takeover", res.getString("reason"));
        assertEquals(0, h.plat.captures);
        assertEquals(0, h.plat.mutations());
        assertEquals(0, h.actingStarts);
        assertTrue(h.audit.stream().anyMatch(m -> "owner_takeover".equals(m.get("reason"))));
    }

    @Test
    public void strayPauseVetoesExecuteWithZeroPlatformCalls() throws Exception {
        WorkLog log = WorkLog.builder().build();
        TakeoverController ctl = controller(log);
        ctl.beginTask("paused", "Turn on Wi-Fi");
        ctl.onTouch(TakeoverController.Touch.palm("com.example.app"));
        assertEquals(TakeoverController.State.PAUSED, ctl.state());

        Harness h = harness(log, ctl, null, null);
        h.plat.snap = screen("com.example.app", 1);
        JSONObject res = new JSONObject(h.bridge.execute("t-pause", "{\"action\":\"back\"}", scope("com.example.app")));
        assertEquals("VETOED", res.getString("status"));
        assertEquals("owner_takeover", res.getString("reason"));
        assertEquals(0, h.plat.captures);
        assertEquals(0, h.plat.mutations());
    }

    @Test
    public void idleTakeoverDoesNotBlockExecute() throws Exception {
        WorkLog log = WorkLog.builder().build();
        TakeoverController ctl = controller(log);
        assertEquals(TakeoverController.State.IDLE, ctl.state());
        Harness h = harness(log, ctl, null, null);
        h.plat.snap = screen("com.example.app", 1);
        JSONObject res = new JSONObject(h.bridge.execute("t-idle", "{\"action\":\"back\"}", scope("com.example.app")));
        assertEquals("UNVERIFIED", res.getString("status"));
        assertEquals(1, h.plat.backs);
    }

    @Test
    public void workLogRecordsObserveAndExecuteDuringNormalRun() throws Exception {
        String pkg = "com.example.app";
        WorkLog log = WorkLog.builder().build();
        TakeoverController ctl = controller(log);
        ctl.beginTask("work", "Go back");
        ThermalGuard guard = new ThermalGuard(log, WorkLog.Audit.NONE);
        Harness h = harness(log, ctl, guard,
                () -> new UiAgentBridge.ThermalReading(0.1f, ThermalGuard.Status.NONE));
        h.plat.snap = screen(pkg, 1, textNode("e1", pkg, "Wi-Fi", false));
        JSONObject obs = new JSONObject(h.bridge.observe("t-work", scope(pkg)));
        assertEquals("OK", obs.getString("status"));
        JSONObject res = new JSONObject(h.bridge.execute("t-work", "{\"action\":\"back\"}", scope(pkg)));
        assertEquals("UNVERIFIED", res.getString("status"));
        assertEquals(1, h.plat.backs);
        assertEquals(1, h.actingStarts);
        WorkLog.TaskView task = log.task("work");
        assertTrue(task.entries().stream().anyMatch(e ->
                e.kind() == WorkLogEntry.Kind.STATUS_NOTE && e.text().contains("Observed " + pkg)));
        assertTrue(task.entries().stream().anyMatch(e ->
                e.kind() == WorkLogEntry.Kind.AGENT_STEP && "BACK".equals(e.action())));
        assertFalse(task.entries().stream().anyMatch(e -> e.text() != null && e.text().contains("Wi-Fi")));
    }

    @Test
    public void evictedTurnsDropTaintAndOlderObservations() throws Exception {
        Harness h = harness(null, null, null, null);
        String scope = scope(BANK, NOTES);
        h.plat.snap = screen(BANK, 1, textNode("label", BANK, "Your verification code is " + OTP, false));
        assertEquals("OK", new JSONObject(h.bridge.observe("t-evict-0", scope)).getString("status"));
        // One past MAX_TRACKED_TURNS so the oldest turn's engine and observation are dropped.
        for (int i = 1; i <= 16; i++) {
            h.plat.snap = screen("com.example.filler", i + 1, textNode("f", "com.example.filler", "filler", false));
            assertEquals("OK", new JSONObject(
                    h.bridge.observe("t-fill-" + i, scope("com.example.filler"))).getString("status"));
        }
        h.plat.snap = screen(NOTES, 40, editNode("e1", NOTES, "edit"));
        JSONObject dropped = new JSONObject(h.bridge.execute("t-evict-0", typeJson("e1", OTP), scope));
        assertEquals("UNVERIFIED", dropped.getString("status"));
        assertEquals(1, h.plat.setTexts);

        h.plat.snap = screen(BANK, 41, textNode("label", BANK, "Your verification code is " + OTP, false));
        assertEquals("OK", new JSONObject(h.bridge.observe("t-live", scope)).getString("status"));
        h.plat.snap = screen(NOTES, 42, editNode("e1", NOTES, "edit"));
        assertEquals("OK", new JSONObject(h.bridge.observe("t-live", scope)).getString("status"));
        JSONObject live = new JSONObject(h.bridge.execute("t-live", typeJson("e1", OTP), scope));
        assertEquals("VETOED", live.getString("status"));
        assertEquals("taint_flow", live.getString("reason"));
        assertEquals(1, h.plat.setTexts);
    }

    private static Harness assertTaintVeto(String source, String observed, boolean secure, String typed,
            String kindFragment, String outboundAction, String dest) throws Exception {
        WorkLog log = WorkLog.builder().build();
        String taskId = "task-" + source.replace('.', '-');
        log.startTask(taskId, "copy a code", null);
        Harness h = harness(log, null, null, null);
        String sc = scope(source, dest);
        String turn = "t-" + Integer.toHexString(source.hashCode() + dest.hashCode());
        String fieldHint = "search".equals(outboundAction) ? "search_box"
                : ("navigate".equals(outboundAction) ? "url_bar" : "edit");
        h.plat.snap = screen(source, 1, textNode("label", source, observed, secure));
        JSONObject seen = new JSONObject(h.bridge.observe(turn, sc));
        assertEquals(source, "OK", seen.getString("status"));
        h.plat.snap = screen(dest, 2, editNode("e1", dest, fieldHint));
        assertEquals(source, "OK", new JSONObject(h.bridge.observe(turn, sc)).getString("status"));

        int mutations = h.plat.mutations();
        String raw = h.bridge.execute(turn, typeJson("e1", typed), sc);
        JSONObject res = new JSONObject(raw);
        assertEquals(source, "VETOED", res.getString("status"));
        assertEquals(source, "taint_flow", res.getString("reason"));
        assertTrue(source, res.getString("detail").contains(kindFragment));
        assertEquals(source, mutations, h.plat.mutations());
        assertEquals(source, 0, h.actingStarts);
        assertFalse(source, raw.contains(typed));
        assertFalse(source, raw.contains(observed));
        for (WorkLogEntry entry : log.task(taskId).entries()) {
            assertFalse(entry.text(), entry.text().contains(typed));
            assertTrue(entry.text(), !entry.text().contains(observed));
        }
        for (Map<String, Object> line : h.audit) {
            assertFalse(line.toString(), line.toString().contains(typed));
        }
        assertTrue(h.audit.stream().anyMatch(m -> outboundAction.equals(m.get("action"))));
        assertTrue(log.task(taskId).entries().stream().anyMatch(e ->
                e.kind() == WorkLogEntry.Kind.STATUS_NOTE && e.text().contains("Observed " + source)));
        assertTrue(log.task(taskId).entries().stream().anyMatch(e ->
                e.kind() == WorkLogEntry.Kind.STATUS_NOTE && e.text().contains("taint_flow")));
        return h;
    }

    private static String typeJson(String id, String text) {
        return "{\"action\":\"type\",\"id\":\"" + id + "\",\"text\":" + JSONObject.quote(text) + "}";
    }

    private static String scope(String... apps) {
        StringBuilder b = new StringBuilder("{\"apps\":[");
        for (int i = 0; i < apps.length; i++) {
            if (i > 0) {
                b.append(',');
            }
            b.append('"').append(apps[i]).append('"');
        }
        return b.append("]}").toString();
    }

    private static ScreenSnapshot screen(String pkg, long gen, UiNode... nodes) {
        ScreenSnapshot.Builder b = ScreenSnapshot.builder()
                .treeGen(gen).captureEpoch(gen).foregroundPackage(pkg).pageTitle("Screen")
                .displaySize(1080, 2400);
        for (UiNode n : nodes) {
            b.addNode(n);
        }
        return b.build();
    }

    private static UiNode textNode(String id, String pkg, String text, boolean secure) {
        return UiNode.builder(id, new UiRect(40, 200, 1000, 400))
                .windowPkg(pkg).role("text").text(text).secureWindow(secure).build();
    }

    private static UiNode editNode(String id, String pkg, String hint) {
        return UiNode.builder(id, new UiRect(40, 500, 1000, 700))
                .windowPkg(pkg).role("edit").resourceId(pkg + ":id/" + hint).editable(true).build();
    }

    private static TakeoverController controller(WorkLog log) {
        return TakeoverController.builder()
                .log(log)
                .scheduler((delay, runnable) -> () -> { })
                .injection(new TakeoverController.Injection() {
                    @Override public void halt() { }
                    @Override public void resume() { }
                })
                .build();
    }

    private static Harness harness(WorkLog log, TakeoverController takeover, ThermalGuard thermal,
            Supplier<UiAgentBridge.ThermalReading> reading) {
        Harness h = new Harness();
        h.bridge = new UiAgentBridge(
                h.plat, new ScreenSettler(0L), new UiSafetyGate(), null, null,
                t -> t != null && t.startsWith("t"),
                () -> false, () -> true, () -> true,
                h.audit::add,
                new UiAgentBridge.ActingHook() {
                    @Override public void started(String turnId) { h.actingStarts++; }
                    @Override public void ended(String turnId) { h.actingEnds++; }
                },
                () -> 1_000L,
                log, takeover, thermal, reading);
        return h;
    }

    private static final class Harness {
        final CountingPlatform plat = new CountingPlatform();
        final List<Map<String, Object>> audit = new ArrayList<>();
        UiAgentBridge bridge;
        int actingStarts;
        int actingEnds;
    }

    private static final class CountingPlatform implements UiLoopController.Platform {
        ScreenSnapshot snap;
        int captures;
        int taps;
        int setTexts;
        int scrolls;
        int backs;
        int homes;
        int opens;
        String lastText = "";

        @Override public ScreenSnapshot capture() { captures++; return snap; }
        @Override public boolean ownerTookOver() { return false; }
        @Override public boolean tap(int x, int y) { taps++; return true; }
        @Override public boolean setText(String elementId, char[] text) {
            setTexts++;
            lastText = text == null ? "" : new String(text);
            return true;
        }
        @Override public boolean setText(ScreenSnapshot s, UiNode node, char[] text) {
            return setText(node.id, text);
        }
        @Override public boolean scrollVector(int sx, int sy, int ex, int ey) { scrolls++; return true; }
        @Override public boolean globalBack() { backs++; return true; }
        @Override public boolean globalHome() { homes++; return true; }
        @Override public boolean openApp(String pkg) { opens++; return true; }
        @Override public boolean confirmVaultFill(OwnerVault.Confirmation level, String summary) { return true; }

        int mutations() {
            return taps + setTexts + scrolls + backs + homes + opens;
        }
    }
}
