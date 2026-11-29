package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.Test;

/**
 * M3-COORD-02 (#88): {@link CoordTransform} in portrait ({@code rotation=0}) and landscape
 * ({@code rotation=90}, {@code rotation=270}): display cutouts and system insets moving with the
 * rotation, letterboxed crops, sub-pixel round trips, and stale-rotation / stale-treeGen /
 * masked-region rejections. Panel: 1080x2400 natural, 420 dpi; a 118 px cutout/status band on the
 * panel's natural top edge and a 63 px navigation bar.
 */
public class CoordTransformRotationTest {
    private static final int NAT_W = 1080;
    private static final int NAT_H = 2400;
    private static final int CUTOUT = 118;
    private static final int NAV = 63;
    private static final long CAPTURED = 10_000L;
    private static final long NOW = 11_000L;

    /** Portrait: cutout at the top, nav bar at the bottom. Insets(top, bottom, left, right). */
    private static final ScreenSnapshot.Insets PORTRAIT_INSETS = new ScreenSnapshot.Insets(CUTOUT, NAV, 0, 0);
    /** rotation=90: the natural top edge (cutout) is on the left; nav stays at the bottom. */
    private static final ScreenSnapshot.Insets ROT90_INSETS = new ScreenSnapshot.Insets(0, NAV, CUTOUT, 0);
    /** rotation=270: the natural top edge (cutout) is on the right. */
    private static final ScreenSnapshot.Insets ROT270_INSETS = new ScreenSnapshot.Insets(0, NAV, 0, CUTOUT);

    /** A full-frame record at 1:1 scale in image pixels for {@code rotation}. */
    private static CoordTransform.Record.Builder full(String id, int rotation) {
        boolean landscape = rotation == 90 || rotation == 270;
        int dw = landscape ? NAT_H : NAT_W;
        int dh = landscape ? NAT_W : NAT_H;
        return CoordTransform.Record.builder(id)
                .capturedUptimeMs(CAPTURED)
                .treeGen(41)
                .naturalSize(NAT_W, NAT_H)
                .rotation(rotation)
                .displaySize(dw, dh)
                .densityDpi(420)
                .crop(new UiRect(0, 0, dw, dh))
                .scale(1.0, 1.0)
                .imageSize(dw, dh)
                .insets(ScreenSnapshot.Insets.ZERO)
                .coordMode(CoordTransform.CoordMode.IMAGE_PX);
    }

    private static CoordTransform.Resolution resolve(CoordTransform.Record rec, double a, double b) {
        return resolve(rec, a, b, null);
    }

    private static CoordTransform.Resolution resolve(CoordTransform.Record rec, double a, double b,
            ScreenSnapshot live) {
        return CoordTransform.resolvePoint(Map.of(rec.imageId, rec), rec.imageId, rec.imageId,
                a, b, live, NOW, Set.of(), ScreenSnapshot.TreeTrust.TREE_BLIND);
    }

    private static CoordTransform.Point pt(int x, int y) {
        return new CoordTransform.Point(x, y);
    }

    private static void assertRejected(CoordTransform.Reject want, CoordTransform.Resolution r) {
        assertFalse("expected " + want + " but resolved to " + r.displayPoint, r.ok);
        assertEquals(want, r.reject);
        assertNull(r.displayPoint);
        assertNull(r.naturalPoint);
    }

    // ------------------------------------------------------------------ portrait (rotation=0)

    @Test
    public void portraitCenterAndCornersMapIdenticallyToNatural() {
        CoordTransform.Record rec = full("p", 0).build();
        CoordTransform.Resolution c = resolve(rec, 540, 1200);
        assertTrue(c.ok);
        assertEquals(pt(540, 1200), c.displayPoint);
        assertEquals(pt(540, 1200), c.naturalPoint);

        assertEquals(pt(0, 0), resolve(rec, 0, 0).naturalPoint);
        // The far edge clamps to the last pixel inside the crop.
        assertEquals(pt(1079, 2399), resolve(rec, 1080, 2400).displayPoint);
    }

    @Test
    public void portraitNorm1000DownscaledImage() {
        CoordTransform.Record rec = full("pn", 0)
                .scale(450.0 / 1080.0, 1000.0 / 2400.0).imageSize(450, 1000)
                .coordMode(CoordTransform.CoordMode.NORM1000).build();
        assertEquals(pt(540, 1200), resolve(rec, 500, 500).displayPoint);
        assertEquals(pt(270, 600), resolve(rec, 250, 250).displayPoint);
        assertEquals(pt(810, 1800), resolve(rec, 750, 750).naturalPoint);
    }

    @Test
    public void portraitCutoutAndNavInsetsAreRejectedAtTheirExactEdges() {
        CoordTransform.Record rec = full("pi", 0).insets(PORTRAIT_INSETS).build();
        // Cutout band: y in [0, 118).
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, 540, 0));
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, 540, CUTOUT - 1));
        assertTrue(resolve(rec, 540, CUTOUT).ok);
        // Nav bar: y in [2400-63, 2400).
        assertTrue(resolve(rec, 540, NAT_H - NAV - 1).ok);
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, 540, NAT_H - NAV));
        // Side edges are free in portrait.
        assertTrue(resolve(rec, 0, 1200).ok);
        assertTrue(resolve(rec, NAT_W - 1, 1200).ok);
    }

    @Test
    public void portraitZoomCropContainingTheCutoutStillRejectsIt() {
        // A 2x zoom on the top-left corner: the crop includes the cutout band, which stays untappable.
        CoordTransform.Record rec = full("pz", 0)
                .crop(UiRect.xywh(0, 0, 540, 600)).scale(2.0, 2.0).imageSize(1080, 1200)
                .insets(PORTRAIT_INSETS).build();
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, 600, 100)); // display (300, 50)
        CoordTransform.Resolution ok = resolve(rec, 600, 400); // display (300, 200)
        assertTrue(ok.ok);
        assertEquals(pt(300, 200), ok.displayPoint);
    }

    @Test
    public void portraitPillarboxLetterbox() {
        // A wide crop (1080x600 at y=900) letterboxed into a 1000x1000 square: content 1000x556, pad 222/222.
        double s = 1000.0 / 1080.0;
        CoordTransform.Record rec = full("pl", 0)
                .crop(UiRect.xywh(0, 900, 1080, 600)).scale(s, s)
                .pad(new CoordTransform.Padding(0, 222, 0, 222)).imageSize(1000, 1000)
                .insets(PORTRAIT_INSETS).build();
        assertRejected(CoordTransform.Reject.OUT_OF_CROP, resolve(rec, 500, 100));
        assertRejected(CoordTransform.Reject.OUT_OF_CROP, resolve(rec, 500, 900));
        assertRejected(CoordTransform.Reject.OFF_IMAGE, resolve(rec, 500, 1001));
        assertEquals(pt(540, 900), resolve(rec, 500, 222).displayPoint);
        CoordTransform.Resolution mid = resolve(rec, 500, 500);
        assertEquals(540, mid.displayPoint.x());
        assertTrue(Math.abs(mid.displayPoint.y() - 1200) <= 1);
    }

    // ------------------------------------------------------------------ landscape (rotation=90)

    @Test
    public void landscape90CenterAndNaturalFrame() {
        CoordTransform.Record rec = full("l90", 90).build();
        CoordTransform.Resolution c = resolve(rec, 1200, 540);
        assertTrue(c.ok);
        assertEquals(pt(1200, 540), c.displayPoint);
        assertEquals(pt(NAT_W - 540, 1200), c.naturalPoint); // (natW - y, x)

        // Display top-left is the panel's natural top-right corner.
        assertEquals(pt(NAT_W, 0), resolve(rec, 0, 0).naturalPoint);
        // Display bottom-left is the panel's natural top-left corner.
        assertEquals(pt(1, 0), resolve(rec, 0, 1080).naturalPoint); // clamped to y=1079
    }

    @Test
    public void landscape90CutoutMovesToTheLeftEdge() {
        CoordTransform.Record rec = full("l90i", 90).insets(ROT90_INSETS).build();
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, 0, 540));
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, CUTOUT - 1, 540));
        CoordTransform.Resolution edge = resolve(rec, CUTOUT, 540);
        assertTrue(edge.ok);
        assertEquals(pt(540, CUTOUT), edge.naturalPoint); // just below the natural cutout band
        // The portrait cutout band (display y < 118) is free in landscape.
        assertTrue(resolve(rec, 1200, 10).ok);
        // Nav at the bottom.
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, 1200, 1080 - NAV));
        assertTrue(resolve(rec, 1200, 1080 - NAV - 1).ok);
    }

    @Test
    public void landscape90LetterboxIntoSquare() {
        // 2400x1080 into 1000x1000: s = 1000/2400, content 1000x450, pad top/bottom 275.
        double s = 1000.0 / 2400.0;
        CoordTransform.Record rec = full("l90b", 90)
                .scale(s, s).pad(new CoordTransform.Padding(0, 275, 0, 275)).imageSize(1000, 1000)
                .coordMode(CoordTransform.CoordMode.NORM1000).build();
        assertRejected(CoordTransform.Reject.OUT_OF_CROP, resolve(rec, 500, 200));
        assertRejected(CoordTransform.Reject.OUT_OF_CROP, resolve(rec, 500, 800));
        assertRejected(CoordTransform.Reject.OFF_IMAGE, resolve(rec, -1, 500));
        CoordTransform.Resolution c = resolve(rec, 500, 500);
        assertEquals(pt(1200, 540), c.displayPoint);
        assertEquals(pt(540, 1200), c.naturalPoint);
        assertEquals(pt(0, 0), resolve(rec, 0, 275).displayPoint);
        assertEquals(pt(2399, 1079), resolve(rec, 1000, 725).displayPoint);
    }

    @Test
    public void landscape90SubCropLetterbox() {
        // Right half of the landscape screen (1200x1080 at x=1200) into 1000x1000: s=1000/1200, content
        // 1000x900, pad top/bottom 50.
        double s = 1000.0 / 1200.0;
        CoordTransform.Record rec = full("l90c", 90)
                .crop(UiRect.xywh(1200, 0, 1200, 1080)).scale(s, s)
                .pad(new CoordTransform.Padding(0, 50, 0, 50)).imageSize(1000, 1000)
                .insets(ROT90_INSETS).build();
        assertRejected(CoordTransform.Reject.OUT_OF_CROP, resolve(rec, 500, 20));
        CoordTransform.Resolution c = resolve(rec, 500, 500);
        assertEquals(pt(1800, 540), c.displayPoint);
        assertEquals(pt(540, 1800), c.naturalPoint);
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, 500, 949)); // display y=1079 in nav
    }

    // ------------------------------------------------------------------ landscape (rotation=270)

    @Test
    public void landscape270CenterAndNaturalFrame() {
        CoordTransform.Record rec = full("l270", 270).build();
        CoordTransform.Resolution c = resolve(rec, 1200, 540);
        assertEquals(pt(1200, 540), c.displayPoint);
        assertEquals(pt(540, NAT_H - 1200), c.naturalPoint); // (y, natH - x)
        // Display top-left is the panel's natural bottom-left corner.
        assertEquals(pt(0, NAT_H), resolve(rec, 0, 0).naturalPoint);
    }

    @Test
    public void landscape270CutoutMovesToTheRightEdge() {
        CoordTransform.Record rec = full("l270i", 270).insets(ROT270_INSETS).build();
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, NAT_H - 1, 540));
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, NAT_H - CUTOUT, 540));
        CoordTransform.Resolution edge = resolve(rec, NAT_H - CUTOUT - 1, 540);
        assertTrue(edge.ok);
        assertEquals(pt(540, CUTOUT + 1), edge.naturalPoint);
        // The rot-90 cutout edge (left) is free at 270.
        assertTrue(resolve(rec, 10, 540).ok);
    }

    @Test
    public void landscape270MaskedImeRegion() {
        CoordTransform.Record rec = full("l270m", 270).insets(ROT270_INSETS)
                .addMask(new ScreenSnapshot.MaskRect(UiRect.xywh(0, 600, 2400, 417), "ime")).build();
        CoordTransform.Resolution r = resolve(rec, 1200, 800);
        assertRejected(CoordTransform.Reject.MASKED_REGION, r);
        assertTrue(r.detail.contains("ime"));
        assertTrue(resolve(rec, 1200, 599).ok);
        // The inset check runs before the mask check.
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, 1200, 1080 - NAV));
    }

    @Test
    public void landscape90MaskedSecureRegionAndPortraitMaskDoesNotRotate() {
        // A secure window drawn on the right third of the landscape screen.
        CoordTransform.Record rec = full("l90m", 90)
                .addMask(new ScreenSnapshot.MaskRect(UiRect.xywh(1600, 0, 800, 1080), "secure")).build();
        assertRejected(CoordTransform.Reject.MASKED_REGION, resolve(rec, 2000, 540));
        assertTrue(resolve(rec, 1599, 540).ok);
        // Masks are in display coordinates of their own capture: a portrait mask is not applied rotated.
        CoordTransform.Record portrait = full("p_m", 0)
                .addMask(new ScreenSnapshot.MaskRect(UiRect.xywh(0, 1600, 1080, 800), "ime")).build();
        assertRejected(CoordTransform.Reject.MASKED_REGION, resolve(portrait, 540, 2000));
        assertTrue(resolve(rec, 540, 1000).ok); // same numbers, landscape record, no mask there
    }

    // ------------------------------------------------------------------ stale rotation / treeGen

    @Test
    public void staleRotationRejectsAPortraitImageAfterTheScreenTurned() {
        CoordTransform.Record portrait = full("before", 0).treeGen(41).screenSig("sigPortrait").build();
        // Rotation is a new tree: the live snapshot is landscape with a later treeGen.
        ScreenSnapshot rotated = ScreenSnapshot.builder().treeGen(42).rotation(90)
                .naturalSize(NAT_W, NAT_H).displaySize(NAT_H, NAT_W).build();
        assertRejected(CoordTransform.Reject.STALE_IMAGE, resolve(portrait, 540, 1200, rotated));

        // Even if the tree counter did not move, a different screen signature is stale.
        ScreenSnapshot sameGen = ScreenSnapshot.builder().treeGen(41).rotation(90)
                .naturalSize(NAT_W, NAT_H).displaySize(NAT_H, NAT_W).pageTitle("landscape").build();
        assertRejected(CoordTransform.Reject.STALE_IMAGE, resolve(portrait, 540, 1200, sameGen));

        // Once a landscape image is issued, an answer on the old portrait image is stale.
        CoordTransform.Record landscape = full("after", 90).treeGen(42).build();
        Map<String, CoordTransform.Record> issued = Map.of("before", portrait, "after", landscape);
        assertRejected(CoordTransform.Reject.STALE_IMAGE, CoordTransform.resolvePoint(issued, "after", "before",
                540, 1200, null, NOW, Set.of(), ScreenSnapshot.TreeTrust.TREE_BLIND));
        CoordTransform.Resolution fresh = CoordTransform.resolvePoint(issued, "after", "after",
                1200, 540, rotated, NOW, Set.of(), ScreenSnapshot.TreeTrust.TREE_BLIND);
        assertTrue(fresh.ok);
        assertEquals(pt(540, 1200), fresh.naturalPoint);
    }

    @Test
    public void staleTreeGenRejectsInEveryRotation() {
        for (int rotation : new int[] {0, 90, 270}) {
            CoordTransform.Record rec = full("tg" + rotation, rotation).treeGen(7).build();
            ScreenSnapshot same = ScreenSnapshot.builder().treeGen(7).rotation(rotation).build();
            ScreenSnapshot newer = ScreenSnapshot.builder().treeGen(8).rotation(rotation).build();
            ScreenSnapshot older = ScreenSnapshot.builder().treeGen(6).rotation(rotation).build();
            assertTrue("rotation " + rotation, resolve(rec, 500, 500, same).ok);
            assertRejected(CoordTransform.Reject.STALE_IMAGE, resolve(rec, 500, 500, newer));
            assertRejected(CoordTransform.Reject.STALE_IMAGE, resolve(rec, 500, 500, older));
            // And the age cap applies whatever the rotation.
            assertRejected(CoordTransform.Reject.STALE_IMAGE, CoordTransform.resolvePoint(Map.of(rec.imageId, rec),
                    rec.imageId, rec.imageId, 500, 500, null, CAPTURED + CoordTransform.MAX_AGE_MS + 1,
                    Set.of(), ScreenSnapshot.TreeTrust.TREE_BLIND));
        }
    }

    @Test
    public void staleCheckRunsBeforeInsetAndMaskChecks() {
        CoordTransform.Record rec = full("order", 90).treeGen(3).insets(ROT90_INSETS)
                .addMask(new ScreenSnapshot.MaskRect(UiRect.xywh(1000, 0, 400, 1080), "notif")).build();
        ScreenSnapshot newer = ScreenSnapshot.builder().treeGen(4).rotation(90).build();
        assertRejected(CoordTransform.Reject.STALE_IMAGE, resolve(rec, 10, 540, newer)); // in the cutout
        assertRejected(CoordTransform.Reject.STALE_IMAGE, resolve(rec, 1200, 540, newer)); // in the mask
        ScreenSnapshot same = ScreenSnapshot.builder().treeGen(3).rotation(90).build();
        assertRejected(CoordTransform.Reject.SYSTEM_INSET, resolve(rec, 10, 540, same));
        assertRejected(CoordTransform.Reject.MASKED_REGION, resolve(rec, 1200, 540, same));
    }

    // ------------------------------------------------------------------ sub-pixel accuracy

    @Test
    public void naturalDisplayRoundTripIsExactForEveryRotation() {
        for (int rotation : new int[] {0, 90, 180, 270}) {
            for (int nx = 0; nx <= NAT_W; nx += 27) {
                for (int ny = 0; ny <= NAT_H; ny += 40) {
                    CoordTransform.Point d = CoordTransform.naturalToDisplay(rotation, NAT_W, NAT_H, nx, ny);
                    assertEquals("rotation " + rotation, pt(nx, ny),
                            CoordTransform.displayToNatural(rotation, NAT_W, NAT_H, d.x(), d.y()));
                }
            }
        }
    }

    @Test
    public void subPixelForwardInverseStaysWithinHalfAPixelInEveryRotation() {
        Random rng = new Random(20261129L);
        for (int rotation : new int[] {0, 90, 270}) {
            boolean landscape = rotation != 0;
            int dw = landscape ? NAT_H : NAT_W;
            int dh = landscape ? NAT_W : NAT_H;
            // A letterboxed, non-integer downscale of a sub-crop.
            UiRect crop = landscape ? UiRect.xywh(300, 60, 1800, 960) : UiRect.xywh(40, 200, 1000, 1800);
            double s = landscape ? 1000.0 / 1800.0 : 720.0 / 1800.0;
            int contentW = (int) Math.round(crop.width() * s);
            int contentH = (int) Math.round(crop.height() * s);
            CoordTransform.Padding pad = landscape ? new CoordTransform.Padding(0, 37, 0, 37)
                    : new CoordTransform.Padding(23, 0, 23, 0);
            for (CoordTransform.CoordMode mode : CoordTransform.CoordMode.values()) {
                CoordTransform.Record rec = full("sp" + rotation + mode, rotation)
                        .displaySize(dw, dh).crop(crop).scale(s, s).pad(pad)
                        .imageSize(contentW + pad.left() + pad.right(), contentH + pad.top() + pad.bottom())
                        .coordMode(mode).build();
                for (int i = 0; i < 1000; i++) {
                    double dx = crop.left + rng.nextDouble() * (crop.width() - 1);
                    double dy = crop.top + rng.nextDouble() * (crop.height() - 1);
                    CoordTransform.PointD img = CoordTransform.forward(rec, dx, dy);
                    double a = mode == CoordTransform.CoordMode.NORM1000 ? img.u() / rec.imgW * 1000.0 : img.u();
                    double b = mode == CoordTransform.CoordMode.NORM1000 ? img.v() / rec.imgH * 1000.0 : img.v();
                    CoordTransform.Resolution back = resolve(rec, a, b);
                    assertTrue(back.ok);
                    assertTrue("x drift at rot " + rotation, Math.abs(back.displayPoint.x() - dx) <= 0.5 + 1e-6);
                    assertTrue("y drift at rot " + rotation, Math.abs(back.displayPoint.y() - dy) <= 0.5 + 1e-6);
                    CoordTransform.Point nat = back.naturalPoint;
                    assertEquals(back.displayPoint,
                            CoordTransform.naturalToDisplay(rotation, NAT_W, NAT_H, nat.x(), nat.y()));
                }
            }
        }
    }

    @Test
    public void samePhysicalPointResolvesToTheSameNaturalPointInEveryRotation() {
        int[][] naturalPoints = {{540, 1200}, {200, 300}, {900, 2000}, {1, CUTOUT + 5}};
        for (int[] n : naturalPoints) {
            for (int rotation : new int[] {0, 90, 270}) {
                CoordTransform.Record rec = full("phys" + rotation, rotation)
                        .scale(0.5, 0.5)
                        .imageSize(rotation == 0 ? NAT_W / 2 : NAT_H / 2, rotation == 0 ? NAT_H / 2 : NAT_W / 2)
                        .build();
                CoordTransform.Point d = CoordTransform.naturalToDisplay(rotation, NAT_W, NAT_H, n[0], n[1]);
                CoordTransform.PointD img = CoordTransform.forward(rec, d.x(), d.y());
                CoordTransform.Resolution r = resolve(rec, img.u(), img.v());
                assertTrue(r.ok);
                assertEquals("rotation " + rotation, pt(n[0], n[1]), r.naturalPoint);
            }
        }
    }
}
