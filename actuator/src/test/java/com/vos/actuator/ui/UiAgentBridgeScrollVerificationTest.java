package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.vault.OwnerVault;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Wave 12A (M3-SCROLL-01, refs #169): live displacement-sign verification wired directly into
 * {@link UiAgentBridge} for both {@code SCROLL} (including RTL and {@code reverseLayout}) and
 * 2D {@code PAN} actions.
 */
public class UiAgentBridgeScrollVerificationTest {
    private static final String APP = "com.example.media";
    private static final String TURN = "turn-12a";

    private static final class SteppingPlatform implements UiLoopController.Platform {
        ScreenSnapshot current;
        ScreenSnapshot nextAfterScroll;
        final List<int[]> vectors = new ArrayList<>();
        boolean scrollResult = true;

        @Override public ScreenSnapshot capture() { return current; }
        @Override public boolean ownerTookOver() { return false; }
        @Override public boolean tap(int x, int y) { return true; }
        @Override public boolean setText(String elementId, char[] text) { return true; }
        @Override
        public boolean scrollVector(int sx, int sy, int ex, int ey) {
            vectors.add(new int[] {sx, sy, ex, ey});
            if (scrollResult && nextAfterScroll != null) {
                current = nextAfterScroll;
            }
            return scrollResult;
        }
        @Override public boolean globalBack() { return true; }
        @Override public boolean globalHome() { return true; }
        @Override public boolean openApp(String pkg) { return true; }
        @Override public boolean confirmVaultFill(OwnerVault.Confirmation level, String summary) { return false; }
    }

    private final SteppingPlatform plat = new SteppingPlatform();
    private final List<Map<String, Object>> audits = new ArrayList<>();

    private UiAgentBridge bridge() {
        return new UiAgentBridge(plat, new ScreenSettler(0L), new UiSafetyGate(Set.of()), null, null,
                TURN::equals, () -> false, () -> true, () -> true, audits::add, null, () -> 500L);
    }

    private static String scope() throws Exception {
        return new JSONObject().put("apps", new JSONArray().put(APP)).toString();
    }

    private static ScreenSnapshot listSnap(int first, int y0, boolean reverseLayout) {
        ScreenSnapshot.Builder b = ScreenSnapshot.builder()
                .treeGen(1).captureEpoch(1).foregroundPackage(APP).displaySize(1080, 2400)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application",
                        new UiRect(0, 0, 1080, 2400), false, 0));
        b.addNode(UiNode.builder("list", new UiRect(0, 200, 1080, 2200))
                .windowPkg(APP).role("list").scrollable(true).reverseLayout(reverseLayout).build());
        for (int i = 0; i < 6; i++) {
            int k = first + i;
            b.addNode(UiNode.builder("r" + k, UiRect.xywh(40, y0 + i * 200, 1000, 140))
                    .windowPkg(APP).role("text").text("Episode " + k).build());
        }
        return b.build();
    }

    private static ScreenSnapshot mapSnap(int ox, int oy) {
        String[] labels = {"Main St", "Oak Ave", "River Rd", "Park"};
        int[][] pos = {{200, 400}, {600, 800}, {300, 1300}, {700, 1700}};
        ScreenSnapshot.Builder b = ScreenSnapshot.builder()
                .treeGen(1).captureEpoch(1).foregroundPackage(APP).displaySize(1080, 2400)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application",
                        new UiRect(0, 0, 1080, 2400), false, 0));
        b.addNode(UiNode.builder("map", new UiRect(0, 0, 1080, 2400))
                .windowPkg(APP).role("map").scrollable(true).build());
        for (int i = 0; i < labels.length; i++) {
            b.addNode(UiNode.builder("m" + i, UiRect.xywh(pos[i][0] + ox, pos[i][1] + oy, 180, 60))
                    .windowPkg(APP).role("label").text(labels[i]).build());
        }
        return b.build();
    }

    @Test
    public void scrollTowardEndVerifiesUpwardAnchorDisplacementAndAuditsMetrics() throws Exception {
        plat.current = listSnap(0, 300, false);
        plat.nextAfterScroll = listSnap(2, 300, false); // Episode 2..5 shift up by -400 px
        UiAgentBridge bridge = bridge();

        String raw = bridge.execute(TURN, "{\"action\":\"scroll\",\"id\":\"list\",\"toward\":\"end\"}", scope());
        JSONObject out = new JSONObject(raw);

        assertEquals("VERIFIED", out.getString("status"));
        JSONObject disp = out.getJSONObject("scroll_displacement");
        assertEquals("VERIFIED_DISPLACEMENT", disp.getString("status"));
        assertEquals(4, disp.getInt("matched_anchors"));
        assertEquals(-400.0, disp.getDouble("median_dy"), 1e-6);
        assertEquals(1, plat.vectors.size());
        assertTrue("finger must swipe upward (sy > ey) for normal END",
                plat.vectors.get(0)[1] > plat.vectors.get(0)[3]);

        Map<String, Object> auditLine = audits.get(audits.size() - 1);
        assertEquals("VERIFIED_DISPLACEMENT", auditLine.get("scroll_displacement_status"));
        assertEquals(4, auditLine.get("scroll_matched_anchors"));
        assertFalse("audit must not carry raw screen text", auditLine.toString().contains("Episode"));
    }

    @Test
    public void scrollWrongDirectionFailsClosedInsteadOfVerifying() throws Exception {
        // Asked for END, but content moved DOWN (+400 px) -> direction mix-up caught!
        plat.current = listSnap(2, 300, false);
        plat.nextAfterScroll = listSnap(0, 300, false);
        UiAgentBridge bridge = bridge();

        JSONObject out = new JSONObject(bridge.execute(
                TURN, "{\"action\":\"scroll\",\"id\":\"list\",\"toward\":\"end\"}", scope()));

        assertEquals("FAILED", out.getString("status"));
        assertEquals("wrong_scroll_direction", out.getString("reason"));
        assertEquals("WRONG_DIRECTION", out.getJSONObject("scroll_displacement").getString("status"));
        assertTrue(out.getJSONObject("scroll_displacement").getDouble("median_dy") > 0);
    }

    @Test
    public void scrollAtListEdgeReturnsUnverifiedWithNoScrollMovement() throws Exception {
        plat.current = listSnap(10, 300, false);
        plat.nextAfterScroll = listSnap(10, 300, false);
        UiAgentBridge bridge = bridge();

        JSONObject out = new JSONObject(bridge.execute(
                TURN, "{\"action\":\"scroll\",\"id\":\"list\",\"toward\":\"end\"}", scope()));

        assertEquals("UNVERIFIED", out.getString("status"));
        assertEquals("no_scroll_movement", out.getString("reason"));
        assertEquals("NO_MOVEMENT", out.getJSONObject("scroll_displacement").getString("status"));
    }

    @Test
    public void mapPanRevealNorthAndEastVerifyDisplacementAndCatchMixUp() throws Exception {
        UiAgentBridge bridge = bridge();

        // Pan reveal N: finger drags down (sy < ey), map labels move down (dy > 0)
        plat.current = mapSnap(0, 0);
        plat.nextAfterScroll = mapSnap(0, 320);
        JSONObject northOk = new JSONObject(bridge.execute(
                TURN, "{\"action\":\"pan\",\"reveal\":\"n\"}", scope()));
        assertEquals("VERIFIED", northOk.getString("status"));
        assertEquals("VERIFIED_DISPLACEMENT", northOk.getJSONObject("scroll_displacement").getString("status"));
        assertTrue("finger must drag downward (sy < ey) to reveal north",
                plat.vectors.get(0)[1] < plat.vectors.get(0)[3]);

        // Pan reveal E with inverted displacement (labels moved right instead of left) -> FAILED
        plat.current = mapSnap(0, 0);
        plat.nextAfterScroll = mapSnap(280, 0);
        JSONObject eastWrong = new JSONObject(bridge.execute(
                TURN, "{\"action\":\"pan\",\"reveal\":\"e\"}", scope()));
        assertEquals("FAILED", eastWrong.getString("status"));
        assertEquals("wrong_scroll_direction", eastWrong.getString("reason"));
        assertNotNull(eastWrong.optJSONObject("scroll_displacement"));
    }
}
