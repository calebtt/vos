package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.ui.ScrollDisplacementVerifier.Result;
import com.vos.actuator.ui.ScrollDisplacementVerifier.Status;
import com.vos.actuator.ui.UiAction.PanReveal;
import com.vos.actuator.ui.UiAction.ScrollToward;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.Test;

/** M3-SCROLL-01 (#169): displacement-sign verification of content-intent scrolls and map pans. */
public class ScrollDisplacementVerifierTest {
    private static final String APP = "com.example.app";
    private final ScrollDisplacementVerifier v = new ScrollDisplacementVerifier();

    // --- Fixtures ------------------------------------------------------------------------------

    private static ScreenSnapshot snap(List<UiNode> nodes) {
        ScreenSnapshot.Builder b = ScreenSnapshot.builder().foregroundPackage(APP).displaySize(1080, 2400)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application",
                        new UiRect(0, 0, 1080, 2400), false, 0));
        nodes.forEach(b::addNode);
        return b.build();
    }

    private static UiNode row(String id, String text, int x, int y) {
        // Recycled list rows share a resource id; only the text identifies them.
        return UiNode.builder(id, UiRect.xywh(x, y, 1000, 120)).windowPkg(APP).role("text")
                .resourceId(APP + ":id/title").text(text).build();
    }

    private static UiNode list(String id, boolean rtl, boolean reverse) {
        return UiNode.builder(id, new UiRect(0, 200, 1080, 2200)).windowPkg(APP).role("list")
                .scrollable(true).rtl(rtl).reverseLayout(reverse).build();
    }

    /** A vertical list with rows "Item first..first+n-1" whose top row starts at {@code y0}. */
    private static ScreenSnapshot vertical(int first, int n, int y0, boolean reverse) {
        return vertical(first, n, y0, reverse, true);
    }

    private static ScreenSnapshot vertical(int first, int n, int y0, boolean reverse, boolean toolbar) {
        List<UiNode> nodes = new ArrayList<>();
        nodes.add(list("list", false, reverse));
        if (toolbar) {
            nodes.add(UiNode.builder("toolbar", new UiRect(0, 0, 1080, 180)).windowPkg(APP).role("text")
                    .resourceId(APP + ":id/toolbar_title").text("Inbox").build());
        }
        for (int i = 0; i < n; i++) {
            nodes.add(row("r" + (first + i), "Item " + (first + i), 40, y0 + i * 150));
        }
        return snap(nodes);
    }

    /** A horizontal shelf with cards "Card first..." whose first card is at {@code x0}. */
    private static ScreenSnapshot shelf(int first, int n, int x0, boolean rtl) {
        List<UiNode> nodes = new ArrayList<>();
        nodes.add(list("shelf", rtl, false));
        for (int i = 0; i < n; i++) {
            int k = first + i;
            nodes.add(UiNode.builder("c" + k, UiRect.xywh(x0 + (rtl ? -i : i) * 300, 800, 280, 400))
                    .windowPkg(APP).role("image").resourceId(APP + ":id/poster")
                    .contentDesc("Card " + k).build());
        }
        return snap(nodes);
    }

    /** Map labels offset by (ox, oy). */
    private static ScreenSnapshot map(int ox, int oy) {
        String[] names = {"Main St", "Oak Ave", "City Park", "Museum", "Harbor"};
        int[][] at = {{100, 300}, {500, 900}, {300, 1500}, {800, 600}, {200, 2000}};
        List<UiNode> nodes = new ArrayList<>();
        nodes.add(UiNode.builder("map", new UiRect(0, 0, 1080, 2400)).windowPkg(APP).role("map")
                .scrollable(true).build());
        for (int i = 0; i < names.length; i++) {
            nodes.add(UiNode.builder("m" + i, UiRect.xywh(at[i][0] + ox, at[i][1] + oy, 160, 60))
                    .windowPkg(APP).role("label").text(names[i]).build());
        }
        // Fixed chrome that never moves with the map.
        nodes.add(UiNode.builder("search", new UiRect(40, 60, 1040, 160)).windowPkg(APP).role("edit")
                .resourceId(APP + ":id/search").editable(true).build());
        return snap(nodes);
    }

    // --- Vertical lists -----------------------------------------------------------------------

    @Test
    public void normalVerticalEndMovesItemsUp() {
        // END reveals Item 2..: rows shift up by two rows (300 px).
        Result r = v.verifyScroll(vertical(0, 10, 300, false), vertical(2, 10, 300, false),
                ScrollToward.END, false, false);
        assertEquals(r.reason(), Status.VERIFIED_DISPLACEMENT, r.status());
        assertEquals(-300.0, r.medianDy(), 1e-9);
        assertEquals(0.0, r.medianDx(), 1e-9);
        // Item 2..9 plus the fixed toolbar; the toolbar's 0 px is out-voted by the median.
        assertEquals(9, r.matchedAnchors());
        assertTrue(r.verified());
    }

    @Test
    public void normalVerticalStartMovesItemsDown() {
        Result r = v.verifyScroll(vertical(2, 10, 300, false), vertical(0, 10, 300, false),
                ScrollToward.START, false, false);
        assertEquals(r.reason(), Status.VERIFIED_DISPLACEMENT, r.status());
        assertEquals(300.0, r.medianDy(), 1e-9);
    }

    @Test
    public void reverseLayoutVerticalFlipsTheExpectedSign() {
        // reverseLayout (chat): END moves items DOWN, START moves items UP.
        ScreenSnapshot up = vertical(2, 10, 300, true);
        ScreenSnapshot down = vertical(0, 10, 300, true);
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyScroll(up, down, ScrollToward.END, false, true).status());
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyScroll(down, up, ScrollToward.START, false, true).status());
        assertEquals(Status.WRONG_DIRECTION, v.verifyScroll(down, up, ScrollToward.END, false, true).status());
        assertEquals(Status.WRONG_DIRECTION, v.verifyScroll(up, down, ScrollToward.START, false, true).status());
    }

    @Test
    public void verifyActionReadsRtlAndReverseLayoutFromTheTargetContainer() {
        ScreenSnapshot before = vertical(2, 10, 300, true);
        ScreenSnapshot after = vertical(0, 10, 300, true);
        assertEquals(Status.VERIFIED_DISPLACEMENT,
                v.verify(before, after, UiAction.scroll("list", ScrollToward.END)).status());
        // No container named: normal layout, so the same movement is the wrong direction for END.
        assertEquals(Status.WRONG_DIRECTION,
                v.verify(before, after, UiAction.scroll(null, ScrollToward.END)).status());
        assertThrows(IllegalArgumentException.class, () -> v.verify(before, after, UiAction.tap("list")));
        assertThrows(IllegalArgumentException.class, () -> v.verify(before, after, null));
    }

    // --- Horizontal shelves -------------------------------------------------------------------

    @Test
    public void ltrShelfNextMovesItemsLeftAndPrevMovesRight() {
        ScreenSnapshot a = shelf(0, 6, 40, false);
        ScreenSnapshot b = shelf(2, 6, 40, false); // Card 2 now where Card 0 was: shift -600 px
        Result next = v.verifyScroll(a, b, ScrollToward.NEXT, false, false);
        assertEquals(next.reason(), Status.VERIFIED_DISPLACEMENT, next.status());
        assertEquals(-600.0, next.medianDx(), 1e-9);
        assertEquals(4, next.matchedAnchors());
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyScroll(b, a, ScrollToward.PREV, false, false).status());
    }

    @Test
    public void rtlShelfNextMovesItemsRightAndPrevMovesLeft() {
        ScreenSnapshot a = shelf(0, 6, 800, true);
        ScreenSnapshot b = shelf(2, 6, 800, true); // RTL: later cards enter from the left
        Result next = v.verifyScroll(a, b, ScrollToward.NEXT, true, false);
        assertEquals(next.reason(), Status.VERIFIED_DISPLACEMENT, next.status());
        assertEquals(600.0, next.medianDx(), 1e-9);
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyScroll(b, a, ScrollToward.PREV, true, false).status());
        // Treating the RTL shelf as LTR would call the correct scroll wrong.
        assertEquals(Status.WRONG_DIRECTION, v.verifyScroll(a, b, ScrollToward.NEXT, false, false).status());
    }

    @Test
    public void reverseLayoutDoesNotAffectHorizontalAndRtlDoesNotAffectVertical() {
        ScreenSnapshot a = shelf(0, 6, 40, false);
        ScreenSnapshot b = shelf(2, 6, 40, false);
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyScroll(a, b, ScrollToward.NEXT, false, true).status());
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyScroll(vertical(0, 10, 300, false),
                vertical(2, 10, 300, false), ScrollToward.END, true, false).status());
    }

    // --- Edge of list, inverted swipe ---------------------------------------------------------

    @Test
    public void edgeOfListIsNoMovement() {
        ScreenSnapshot bottom = vertical(20, 10, 300, false);
        Result r = v.verifyScroll(bottom, vertical(20, 10, 300, false), ScrollToward.END, false, false);
        assertEquals(Status.NO_MOVEMENT, r.status());
        assertEquals(0.0, r.medianDy(), 1e-9);
        // Overscroll glow / settle jitter within minPx is still no movement.
        Result jitter = v.verifyScroll(bottom, vertical(20, 10, 294, false), ScrollToward.END, false, false);
        assertEquals(Status.NO_MOVEMENT, jitter.status());
        // Movement only on the cross axis is no movement along the scroll axis.
        Result cross = v.verifyScroll(vertical(0, 10, 300, false), vertical(2, 10, 300, false),
                ScrollToward.NEXT, false, false);
        assertEquals(Status.NO_MOVEMENT, cross.status());
    }

    @Test
    public void invertedSwipeIsWrongDirection() {
        // Asked for END, but the swipe went the wrong way and revealed earlier rows.
        Result r = v.verifyScroll(vertical(5, 10, 300, false), vertical(3, 10, 300, false),
                ScrollToward.END, false, false);
        assertEquals(Status.WRONG_DIRECTION, r.status());
        assertTrue(r.medianDy() > 0);
        assertTrue(r.reason(), r.reason().contains("expected content to move up"));
        assertEquals(Status.WRONG_DIRECTION, v.verifyScroll(shelf(2, 6, 40, false), shelf(0, 6, 40, false),
                ScrollToward.NEXT, false, false).status());
    }

    // --- Anchor matching ----------------------------------------------------------------------

    @Test
    public void duplicateLabelsAreNeverUsedAsAnchors() {
        // Every row says "Reply" (a recycled button): those must never be matched, else the median
        // would be a coin flip. Unique rows still verify the real displacement.
        List<UiNode> before = new ArrayList<>();
        List<UiNode> after = new ArrayList<>();
        before.add(list("list", false, false));
        after.add(list("list", false, false));
        for (int i = 0; i < 8; i++) {
            before.add(row("b" + i, "Msg " + i, 40, 300 + i * 200));
            before.add(UiNode.builder("rb" + i, UiRect.xywh(900, 300 + i * 200, 120, 80)).windowPkg(APP)
                    .role("button").resourceId(APP + ":id/reply").text("Reply").build());
        }
        for (int i = 0; i < 8; i++) {
            // Scrolled one row toward END; the Reply buttons are re-bound in place (would look static).
            after.add(row("a" + i, "Msg " + (i + 1), 40, 300 + i * 200));
            after.add(UiNode.builder("ra" + i, UiRect.xywh(900, 300 + i * 200, 120, 80)).windowPkg(APP)
                    .role("button").resourceId(APP + ":id/reply").text("Reply").build());
        }
        ScreenSnapshot b = snap(before);
        ScreenSnapshot a = snap(after);
        List<UiNode[]> pairs = ScrollDisplacementVerifier.matchAnchors(b, a);
        assertEquals(7, pairs.size());
        for (UiNode[] p : pairs) {
            assertFalse(p[0].text.equals("Reply"));
            assertEquals(p[0].text, p[1].text);
        }
        Result r = v.verifyScroll(b, a, ScrollToward.END, false, false);
        assertEquals(r.reason(), Status.VERIFIED_DISPLACEMENT, r.status());
        assertEquals(-200.0, r.medianDy(), 1e-9);
    }

    @Test
    public void uniqueResourceIdWinsAndSameTextDifferentRoleIsDistinct() {
        // A uniquely identified header matches by resource id even though its text changed.
        List<UiNode> before = List.of(
                UiNode.builder("h", UiRect.xywh(0, 500, 1080, 100)).role("text")
                        .resourceId(APP + ":id/section_header").text("Today").build(),
                UiNode.builder("t", UiRect.xywh(0, 700, 500, 100)).role("text").text("Settings").build(),
                UiNode.builder("btn", UiRect.xywh(500, 700, 500, 100)).role("button").text("Settings").build());
        List<UiNode> after = List.of(
                UiNode.builder("h2", UiRect.xywh(0, 200, 1080, 100)).role("text")
                        .resourceId(APP + ":id/section_header").text("Yesterday").build(),
                UiNode.builder("t2", UiRect.xywh(0, 400, 500, 100)).role("text").text("Settings").build(),
                UiNode.builder("btn2", UiRect.xywh(500, 400, 500, 100)).role("button").text("Settings").build());
        List<UiNode[]> pairs = ScrollDisplacementVerifier.matchAnchors(snap(before), snap(after));
        assertEquals(3, pairs.size());
        for (UiNode[] p : pairs) {
            assertEquals(p[0].role, p[1].role);
        }
        assertEquals(Status.VERIFIED_DISPLACEMENT,
                v.verifyScroll(snap(before), snap(after), ScrollToward.END, false, false).status());
    }

    @Test
    public void degenerateInvisibleAndScrollableNodesAreIgnored() {
        List<UiNode> before = List.of(
                UiNode.builder("z", new UiRect(10, 10, 10, 10)).text("Zero").build(),
                UiNode.builder("i", UiRect.xywh(0, 500, 100, 100)).text("Hidden").visible(false).build(),
                UiNode.builder("s", UiRect.xywh(0, 0, 1080, 2000)).resourceId(APP + ":id/list")
                        .scrollable(true).build());
        List<UiNode> after = List.of(
                UiNode.builder("z", new UiRect(10, 900, 10, 900)).text("Zero").build(),
                UiNode.builder("i", UiRect.xywh(0, 100, 100, 100)).text("Hidden").visible(false).build(),
                UiNode.builder("s", UiRect.xywh(0, 0, 1080, 2000)).resourceId(APP + ":id/list")
                        .scrollable(true).build());
        assertEquals(0, ScrollDisplacementVerifier.matchAnchors(snap(before), snap(after)).size());
        Result r = v.verifyScroll(snap(before), snap(after), ScrollToward.END, false, false);
        assertEquals(Status.INSUFFICIENT_ANCHORS, r.status());
        assertEquals(0, r.matchedAnchors());
    }

    @Test
    public void insufficientAnchors() {
        // Page jump with no overlap: no shared anchors.
        Result none = v.verifyScroll(vertical(0, 10, 300, false, false), vertical(50, 10, 300, false, false),
                ScrollToward.END, false, false);
        assertEquals(Status.INSUFFICIENT_ANCHORS, none.status());
        assertEquals(0, none.matchedAnchors());
        assertEquals(0.0, none.medianDx(), 0);
        assertEquals(0.0, none.medianDy(), 0);
        // One shared anchor is below the default minimum of two.
        Result one = v.verifyScroll(vertical(0, 10, 300, false, false), vertical(9, 10, 300, false, false),
                ScrollToward.END, false, false);
        assertEquals(Status.INSUFFICIENT_ANCHORS, one.status());
        assertEquals(1, one.matchedAnchors());
        // ...but suffices when configured.
        assertEquals(Status.VERIFIED_DISPLACEMENT, new ScrollDisplacementVerifier(8, 1)
                .verifyScroll(vertical(0, 10, 300, false, false), vertical(9, 10, 300, false, false),
                        ScrollToward.END, false, false).status());
        // Null snapshots.
        Result nb = v.verifyScroll(null, vertical(0, 3, 300, false), ScrollToward.END, false, false);
        assertEquals(Status.INSUFFICIENT_ANCHORS, nb.status());
        assertTrue(nb.reason().contains("before"));
        Result na = v.verifyPan(vertical(0, 3, 300, false), null, 1, 0);
        assertEquals(Status.INSUFFICIENT_ANCHORS, na.status());
        assertTrue(na.reason().contains("after"));
        assertEquals(Status.INSUFFICIENT_ANCHORS,
                v.verify(null, null, UiAction.scroll("list", ScrollToward.END)).status());
        // Empty snapshots.
        assertEquals(Status.INSUFFICIENT_ANCHORS,
                v.verifyScroll(snap(List.of()), snap(List.of()), ScrollToward.NEXT, true, false).status());
    }

    // --- Maps pan -----------------------------------------------------------------------------

    @Test
    public void mapPanVerifiesTheDisplacementVector() {
        ScreenSnapshot a = map(0, 0);
        // Reveal north-west: content moves down-right.
        Result ok = v.verifyPan(a, map(250, 400), 250, 400);
        assertEquals(ok.reason(), Status.VERIFIED_DISPLACEMENT, ok.status());
        assertEquals(250.0, ok.medianDx(), 1e-9);
        assertEquals(400.0, ok.medianDy(), 1e-9);
        // Five labels plus the fixed search box (unique resource id, 0 px, out-voted by the median).
        assertEquals(6, ok.matchedAnchors());
        // A diagonal intent tolerates a smaller-than-intended but same-direction move.
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyPan(a, map(100, 120), 300, 300).status());
        // Fully inverted.
        Result inv = v.verifyPan(a, map(-250, -400), 250, 400);
        assertEquals(Status.WRONG_DIRECTION, inv.status());
        // Positive dot product but one axis inverted (mirrored Y): still wrong.
        Result mirrored = v.verifyPan(a, map(400, -60), 250, 400);
        assertEquals(mirrored.reason(), Status.WRONG_DIRECTION, mirrored.status());
        assertTrue(mirrored.reason().contains("axis inverted"));
        // Perpendicular movement.
        Result off = v.verifyPan(a, map(0, 500), 300, 0);
        assertEquals(Status.WRONG_DIRECTION, off.status());
        assertTrue(off.reason().contains("off-axis"));
        // Did not move.
        assertEquals(Status.NO_MOVEMENT, v.verifyPan(a, map(3, -4), 250, 400).status());
    }

    @Test
    public void mapPanRevealDirections() {
        ScreenSnapshot a = map(0, 0);
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyPan(a, map(0, 300), PanReveal.N).status());
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyPan(a, map(0, -300), PanReveal.S).status());
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyPan(a, map(-300, 0), PanReveal.E).status());
        assertEquals(Status.VERIFIED_DISPLACEMENT, v.verifyPan(a, map(300, 0), PanReveal.W).status());
        assertEquals(Status.WRONG_DIRECTION, v.verifyPan(a, map(0, -300), PanReveal.N).status());
        assertEquals(Status.WRONG_DIRECTION, v.verifyPan(a, map(300, 0), PanReveal.E).status());
    }

    @Test
    public void numericSafety() {
        ScreenSnapshot a = map(0, 0);
        // Extreme intent components neither overflow nor produce NaN.
        Result r = v.verifyPan(a, map(300, 0), Integer.MAX_VALUE, 0);
        assertEquals(Status.VERIFIED_DISPLACEMENT, r.status());
        Result m = v.verifyPan(a, map(-300, 0), Integer.MIN_VALUE, Integer.MIN_VALUE);
        assertEquals(m.reason(), Status.VERIFIED_DISPLACEMENT, m.status());
        assertEquals(Status.WRONG_DIRECTION,
                v.verifyPan(a, map(300, 300), Integer.MIN_VALUE, Integer.MIN_VALUE).status());
        assertTrue(Double.isFinite(m.medianDx()) && Double.isFinite(m.medianDy()));
        assertThrows(IllegalArgumentException.class, () -> v.verifyPan(a, a, 0, 0));
        // Even-count median averages the two middle values exactly.
        assertEquals(2.5, ScrollDisplacementVerifier.median(new double[] {4, 1, 3, 2}), 0);
        assertEquals(0.0, ScrollDisplacementVerifier.median(new double[0]), 0);
        // Result never carries NaN.
        Result nan = new Result(Status.NO_MOVEMENT, -1, Double.NaN, Double.POSITIVE_INFINITY, null);
        assertEquals(0.0, nan.medianDx(), 0);
        assertEquals(0.0, nan.medianDy(), 0);
        assertEquals(0, nan.matchedAnchors());
        assertEquals("", nan.reason());
        // Invalid configuration is rejected up front.
        assertThrows(IllegalArgumentException.class, () -> new ScrollDisplacementVerifier(Double.NaN, 2));
        assertThrows(IllegalArgumentException.class, () -> new ScrollDisplacementVerifier(-1, 2));
        assertThrows(IllegalArgumentException.class, () -> new ScrollDisplacementVerifier(8, 0));
        // Odd-pixel boxes use exact (fractional) centers.
        List<UiNode> b = List.of(UiNode.builder("p", new UiRect(0, 0, 3, 3)).text("P").build(),
                UiNode.builder("q", new UiRect(0, 100, 3, 103)).text("Q").build());
        List<UiNode> af = List.of(UiNode.builder("p", new UiRect(0, 0, 3, 14)).text("P").build(),
                UiNode.builder("q", new UiRect(0, 100, 3, 114)).text("Q").build());
        assertEquals(5.5, new ScrollDisplacementVerifier(1, 2)
                .verifyScroll(snap(b), snap(af), ScrollToward.START, false, false).medianDy(), 1e-9);
    }

    // --- Codec: raw finger directions never pass ----------------------------------------------

    @Test
    public void codecRejectsEveryRawFingerDirection() {
        int passed = 0;
        for (String raw : new String[] {"up", "down", "left", "right", "UP", "Down", "LEFT", "Right"}) {
            try {
                UiActionCodec.parseAction("{\"action\":\"scroll\",\"id\":\"list\",\"toward\":\"" + raw + "\"}");
                passed++;
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("raw finger direction")
                        || expected.getMessage().contains("invalid scroll toward"));
            }
        }
        assertEquals("raw finger directions passed the codec", 0, passed);
        // Only the four content-intent directions parse, and each verifies against its own sign.
        for (ScrollToward t : ScrollToward.values()) {
            UiAction a = UiActionCodec.parseAction(
                    "{\"action\":\"scroll\",\"id\":\"list\",\"toward\":\"" + t.name().toLowerCase(Locale.ROOT) + "\"}");
            assertEquals(t, a.scrollToward);
        }
    }
}
