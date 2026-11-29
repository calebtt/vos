package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.vault.OwnerVault;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Wave 10A: {@code act_seq} and {@code tap_seq} batches use the gate's local on-device OCR commit
 * detection ({@link CommitButtonClassifier}), so an unlabeled icon commit button anywhere in a batch
 * refuses the whole batch before step 0 runs.
 */
public class UiBatchCommitOcrTest {
    private static final String APP = "com.example.shop";
    private static final String TURN = "turn-10a";

    private static final class FakePlatform implements UiLoopController.Platform {
        ScreenSnapshot snap;
        final List<int[]> taps = new ArrayList<>();

        @Override public ScreenSnapshot capture() { return snap; }
        @Override public boolean ownerTookOver() { return false; }
        @Override public boolean tap(int x, int y) { taps.add(new int[] {x, y}); return true; }
        @Override public boolean setText(String elementId, char[] text) { return true; }
        @Override public boolean scrollVector(int sx, int sy, int ex, int ey) { return true; }
        @Override public boolean globalBack() { return true; }
        @Override public boolean globalHome() { return true; }
        @Override public boolean openApp(String pkg) { return true; }
        @Override public boolean confirmVaultFill(OwnerVault.Confirmation level, String summary) { return false; }
    }

    /** Fake local OCR: node id → rendered glyph text. No network. */
    private static final class FakeOcr implements CommitButtonClassifier.OcrRegionReader {
        final Map<String, String> textById = new HashMap<>();
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public String readRegionText(ScreenSnapshot snap, UiNode target) {
            calls.incrementAndGet();
            return textById.get(target.id);
        }
    }

    private final FakePlatform plat = new FakePlatform();
    private final FakeOcr ocr = new FakeOcr();
    private final List<Map<String, Object>> audits = new ArrayList<>();
    private final AtomicBoolean owner = new AtomicBoolean(true);

    private UiAgentBridge bridge() {
        UiSafetyGate gate = new UiSafetyGate(Set.of(), new CommitButtonClassifier(Set.of(), ocr, audits::add));
        return new UiAgentBridge(plat, new ScreenSettler(0L), gate, null, null,
                TURN::equals, () -> false, owner::get, () -> true, audits::add, null, () -> 500L);
    }

    private static String scope() throws Exception {
        return new JSONObject().put("apps", new JSONArray().put(APP)).toString();
    }

    /** An interactive icon with no accessibility label: only OCR can tell what it does. */
    private static UiNode icon(String id, int row) {
        return UiNode.builder(id, new UiRect(100, 200 + row * 200, 400, 340 + row * 200))
                .windowPkg(APP).role("image").clickable(true).build();
    }

    /** Four unlabeled icons e0..e3; OCR reads {@code glyphs[i]} for {@code e<i>}. */
    private void screen(String... glyphs) {
        ScreenSnapshot.Builder b = ScreenSnapshot.builder().treeGen(1).captureEpoch(1)
                .foregroundPackage(APP).activityName(APP + ".Main").pageTitle("Checkout")
                .displaySize(1080, 2400)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application",
                        new UiRect(0, 0, 1080, 2400), false, 0));
        for (int i = 0; i < glyphs.length; i++) {
            b.addNode(icon("e" + i, i));
            ocr.textById.put("e" + i, glyphs[i]);
        }
        plat.snap = b.build();
    }

    private static String actSeqTaps(int n) {
        StringBuilder s = new StringBuilder("{\"action\":\"act_seq\",\"actions\":[");
        for (int i = 0; i < n; i++) {
            s.append(i == 0 ? "" : ",").append("{\"action\":\"tap\",\"id\":\"e").append(i).append("\"}");
        }
        return s.append("]}").toString();
    }

    private Map<String, Object> lastEvent(String event) {
        for (int i = audits.size() - 1; i >= 0; i--) {
            if (event.equals(audits.get(i).get("event"))) {
                return audits.get(i);
            }
        }
        return null;
    }

    private void assertNoRawOcrTextAudited(String... raw) {
        for (Map<String, Object> line : audits) {
            if ("ui.commit_ocr".equals(line.get("event"))) {
                for (Object v : line.values()) {
                    for (String r : raw) {
                        assertFalse(String.valueOf(v).contains(r));
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- act_seq

    @Test
    public void actSeqWithOcrSendAtStepTwoNeedsConfirmationAndRunsZeroTaps() throws Exception {
        screen("←", "Search", "Send");
        JSONObject r = new JSONObject(bridge().execute(TURN, actSeqTaps(3), scope()));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("needs_confirmation", r.getString("reason"));
        // The batch's own commit veto (the OCR-aware isCommitTap), not just the gate's single-tap veto.
        assertTrue(r.toString(), r.toString().contains("never batched"));
        assertEquals(0, plat.taps.size());
        Map<String, Object> line = lastEvent("ui.act_seq");
        assertNotNull(line);
        assertEquals(0, line.get("executed"));
        assertEquals("VETOED", line.get("status"));
    }

    @Test
    public void actSeqWithOcrPayAtStepTwoOwnerAbsentRunsZeroTaps() throws Exception {
        owner.set(false);
        screen("←", "Next", "Pay $49.99");
        JSONObject r = new JSONObject(bridge().execute(TURN, actSeqTaps(3), scope()));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("owner_absent", r.getString("reason"));
        assertEquals(0, plat.taps.size());
        assertEquals(0, lastEvent("ui.act_seq").get("executed"));
        assertNoRawOcrTextAudited("$49.99");
    }

    @Test
    public void actSeqWithOcrPayOwnerPresentRunsZeroTaps() throws Exception {
        screen("←", "Next", "Pay");
        JSONObject r = new JSONObject(bridge().execute(TURN, actSeqTaps(3), scope()));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("needs_confirmation", r.getString("reason"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void actSeqWithNestedTapSeqHoldingOcrCommitRunsZeroTaps() throws Exception {
        screen("←", "Search", "Delete");
        JSONObject r = new JSONObject(bridge().execute(TURN, "{\"action\":\"act_seq\",\"actions\":["
                + "{\"action\":\"tap\",\"id\":\"e0\"},"
                + "{\"action\":\"tap_seq\",\"ids\":[\"e1\",\"e2\"]}]}", scope()));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("needs_confirmation", r.getString("reason"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void actSeqWithBenignUnlabeledIconsSucceeds() throws Exception {
        screen("←", "Search", "Next");
        JSONObject r = new JSONObject(bridge().execute(TURN, actSeqTaps(3), scope()));
        assertEquals(r.toString(), "UNVERIFIED", r.getString("status"));
        assertEquals(3, plat.taps.size());
        assertEquals(3, lastEvent("ui.act_seq").get("executed"));
        assertTrue("OCR consulted for the unlabeled icons", ocr.calls.get() >= 3);
    }

    // ---------------------------------------------------------------- tap_seq

    @Test
    public void tapSeqWithOcrDeleteAtStepTwoRunsZeroTaps() throws Exception {
        screen("←", "Search", "Delete");
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"tap_seq\",\"ids\":[\"e0\",\"e1\",\"e2\"]}", scope()));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("needs_confirmation", r.getString("reason"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void tapSeqWithOcrPayOwnerAbsentRunsZeroTaps() throws Exception {
        owner.set(false);
        screen("←", "Next", "Pay");
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"tap_seq\",\"ids\":[\"e0\",\"e1\",\"e2\"]}", scope()));
        assertEquals("VETOED", r.getString("status"));
        assertEquals("owner_absent", r.getString("reason"));
        assertEquals(0, plat.taps.size());
    }

    @Test
    public void tapSeqWithBenignUnlabeledIconsSucceeds() throws Exception {
        screen("←", "Search", "Next");
        JSONObject r = new JSONObject(bridge().execute(TURN,
                "{\"action\":\"tap_seq\",\"ids\":[\"e0\",\"e1\",\"e2\"]}", scope()));
        assertEquals("UNVERIFIED", r.getString("status"));
        assertEquals(3, plat.taps.size());
    }

    // ---------------------------------------------------------------- without OCR

    @Test
    public void withoutOcrReaderUnlabeledIconsAreNotFlagged() throws Exception {
        screen("←", "Search", "Send");
        UiSafetyGate gate = new UiSafetyGate(Set.of(), new CommitButtonClassifier(Set.of()));
        UiAgentBridge b = new UiAgentBridge(plat, new ScreenSettler(0L), gate, null, null,
                TURN::equals, () -> false, owner::get, () -> true, audits::add, null, () -> 500L);
        JSONObject r = new JSONObject(b.execute(TURN, actSeqTaps(3), scope()));
        // Labels-only gate cannot see the glyph: documents why the OCR classifier must be attached.
        assertEquals("UNVERIFIED", r.getString("status"));
        assertEquals(3, plat.taps.size());
    }
}
