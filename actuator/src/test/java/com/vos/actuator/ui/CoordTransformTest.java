package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.Test;

/**
 * M3-COORD-01: all 34 coordinate-transform, snapping, and typed-rejection test cases specified in
 * {@code research/app-use-workflow-2026-10-18.md} §5.6. Pure JVM, runs in CI on every push.
 */
public class CoordTransformTest {
    private static final ScreenSnapshot.Insets PANTHER_INSETS = new ScreenSnapshot.Insets(118, 63, 0, 0);

    private static CoordTransform.Record.Builder fullPortrait(String id, CoordTransform.CoordMode mode) {
        return CoordTransform.Record.builder(id)
                .capturedUptimeMs(10_000L)
                .treeGen(41)
                .screenSig("sigA")
                .naturalSize(1080, 2400)
                .rotation(0)
                .displaySize(1080, 2400)
                .densityDpi(420)
                .crop(new UiRect(0, 0, 1080, 2400))
                .scale(450.0 / 1080.0, 1000.0 / 2400.0)
                .imageSize(450, 1000)
                .insets(PANTHER_INSETS)
                .coordMode(mode)
                .axisOrder(CoordTransform.AxisOrder.XY);
    }

    private static CoordTransform.Resolution resolvePt(CoordTransform.Record rec, double a, double b) {
        return CoordTransform.resolvePoint(Map.of(rec.imageId, rec), rec.imageId, rec.imageId,
                a, b, null, 11_000L, Set.of(), ScreenSnapshot.TreeTrust.TREE_BLIND);
    }

    @Test
    public void cases1to7_fullFrameBasicInsetsAndBounds() {
        // Case 1: full frame, image_px (225, 500) -> (540, 1200)
        CoordTransform.Record r1 = fullPortrait("i1", CoordTransform.CoordMode.IMAGE_PX).build();
        CoordTransform.Resolution res1 = resolvePt(r1, 225, 500);
        assertTrue(res1.ok);
        assertEquals(new CoordTransform.Point(540, 1200), res1.displayPoint);

        // Case 2: norm1000 (500, 500) -> (540, 1200)
        CoordTransform.Record r2 = fullPortrait("i2", CoordTransform.CoordMode.NORM1000).build();
        assertEquals(new CoordTransform.Point(540, 1200), resolvePt(r2, 500, 500).displayPoint);

        // Case 3: norm1000 (100, 50) -> (108, 120)
        assertEquals(new CoordTransform.Point(108, 120), resolvePt(r2, 100, 50).displayPoint);

        // Case 4: norm1000 (1000, 1000) -> clamp (1079, 2399) -> reject system_inset
        CoordTransform.Resolution res4 = resolvePt(r2, 1000, 1000);
        assertFalse(res4.ok);
        assertEquals(CoordTransform.Reject.SYSTEM_INSET, res4.reject);

        // Case 5: norm1000 (1001, 500) -> reject off_image
        assertEquals(CoordTransform.Reject.OFF_IMAGE, resolvePt(r2, 1001, 500).reject);

        // Case 6: image_px (-3, 10) -> reject off_image
        assertEquals(CoordTransform.Reject.OFF_IMAGE, resolvePt(r1, -3, 10).reject);

        // Case 7: norm1000 (500, 20) -> (540, 48) -> reject system_inset (Y < 118)
        assertEquals(CoordTransform.Reject.SYSTEM_INSET, resolvePt(r2, 500, 20).reject);
    }

    @Test
    public void cases8to14_cropsZoomAndLetterbox() {
        // Case 8 & 9: crop (0,1440,1080,960), image 450x400
        CoordTransform.Record r8 = fullPortrait("i8", CoordTransform.CoordMode.IMAGE_PX)
                .crop(UiRect.xywh(0, 1440, 1080, 960))
                .scale(450.0 / 1080.0, 400.0 / 960.0)
                .imageSize(450, 400)
                .insets(ScreenSnapshot.Insets.ZERO)
                .build();
        assertEquals(new CoordTransform.Point(540, 1920), resolvePt(r8, 225, 200).displayPoint);

        CoordTransform.Record r9 = fullPortrait("i9", CoordTransform.CoordMode.NORM1000)
                .crop(UiRect.xywh(0, 1440, 1080, 960))
                .scale(450.0 / 1080.0, 400.0 / 960.0)
                .imageSize(450, 400)
                .insets(ScreenSnapshot.Insets.ZERO)
                .build();
        assertEquals(new CoordTransform.Point(270, 2160), resolvePt(r9, 250, 750).displayPoint);

        // Case 10: zoom crop at native 1.0x
        CoordTransform.Record r10 = fullPortrait("i10", CoordTransform.CoordMode.IMAGE_PX)
                .crop(UiRect.xywh(100, 300, 200, 100))
                .scale(1.0, 1.0)
                .imageSize(200, 100)
                .insets(ScreenSnapshot.Insets.ZERO)
                .build();
        assertEquals(new CoordTransform.Point(250, 350), resolvePt(r10, 150, 50).displayPoint);

        // Cases 11–14: letterbox crop (0,600,1080,1200) into 1000x1000, pad l=50, r=50
        CoordTransform.Record r11 = fullPortrait("i11", CoordTransform.CoordMode.IMAGE_PX)
                .crop(UiRect.xywh(0, 600, 1080, 1200))
                .scale(900.0 / 1080.0, 1000.0 / 1200.0)
                .pad(new CoordTransform.Padding(50, 0, 50, 0))
                .imageSize(1000, 1000)
                .insets(ScreenSnapshot.Insets.ZERO)
                .build();
        assertEquals(new CoordTransform.Point(540, 1200), resolvePt(r11, 500, 500).displayPoint);
        assertEquals(CoordTransform.Reject.OUT_OF_CROP, resolvePt(r11, 20, 500).reject);
        assertEquals(new CoordTransform.Point(0, 600), resolvePt(r11, 50, 0).displayPoint);

        CoordTransform.Record r14 = fullPortrait("i14", CoordTransform.CoordMode.NORM1000)
                .crop(UiRect.xywh(0, 600, 1080, 1200))
                .scale(900.0 / 1080.0, 1000.0 / 1200.0)
                .pad(new CoordTransform.Padding(50, 0, 50, 0))
                .imageSize(1000, 1000)
                .insets(ScreenSnapshot.Insets.ZERO)
                .build();
        assertEquals(new CoordTransform.Point(1079, 1799), resolvePt(r14, 950, 1000).displayPoint);
    }

    @Test
    public void cases15to20_rotationsAndBoxes() {
        // Case 15: rotation 90 -> display (240, 120), natural (960, 240)
        CoordTransform.Record r15 = CoordTransform.Record.builder("i15")
                .capturedUptimeMs(10_000L).naturalSize(1080, 2400).rotation(90)
                .displaySize(2400, 1080).crop(new UiRect(0, 0, 2400, 1080))
                .scale(1000.0 / 2400.0, 450.0 / 1080.0).imageSize(1000, 450)
                .coordMode(CoordTransform.CoordMode.IMAGE_PX).build();
        CoordTransform.Resolution res15 = resolvePt(r15, 100, 50);
        assertTrue(res15.ok);
        assertEquals(new CoordTransform.Point(240, 120), res15.displayPoint);
        assertEquals(new CoordTransform.Point(960, 240), res15.naturalPoint);

        // Case 16: rotation 270 -> display (240, 120), natural (120, 2160)
        CoordTransform.Record r16 = CoordTransform.Record.builder("i16")
                .capturedUptimeMs(10_000L).naturalSize(1080, 2400).rotation(270)
                .displaySize(2400, 1080).crop(new UiRect(0, 0, 2400, 1080))
                .scale(1000.0 / 2400.0, 450.0 / 1080.0).imageSize(1000, 450)
                .coordMode(CoordTransform.CoordMode.IMAGE_PX).build();
        CoordTransform.Resolution res16 = resolvePt(r16, 100, 50);
        assertEquals(new CoordTransform.Point(240, 120), res16.displayPoint);
        assertEquals(new CoordTransform.Point(120, 2160), res16.naturalPoint);

        // Case 17: rotation 90 round trip
        CoordTransform.Point disp17 = CoordTransform.naturalToDisplay(90, 1080, 2400, 960, 240);
        assertEquals(new CoordTransform.Point(240, 120), disp17);
        assertEquals(new CoordTransform.Point(960, 240),
                CoordTransform.displayToNatural(90, 1080, 2400, disp17.x(), disp17.y()));

        // Case 18: box xy [100, 200, 300, 260] -> center (216, 552)
        CoordTransform.Record r18 = fullPortrait("i18", CoordTransform.CoordMode.NORM1000).build();
        CoordTransform.Resolution res18 = CoordTransform.resolveBox(Map.of("i18", r18), "i18", "i18",
                100, 200, 300, 260, null, 11_000L, Set.of(), ScreenSnapshot.TreeTrust.TREE_BLIND);
        assertEquals(new CoordTransform.Point(216, 552), res18.displayPoint);

        // Case 19: Gemini yx [200, 100, 260, 300] -> center (216, 552)
        CoordTransform.Record r19 = fullPortrait("i19", CoordTransform.CoordMode.NORM1000)
                .axisOrder(CoordTransform.AxisOrder.YX).build();
        CoordTransform.Resolution res19 = CoordTransform.resolveBox(Map.of("i19", r19), "i19", "i19",
                200, 100, 260, 300, null, 11_000L, Set.of(), ScreenSnapshot.TreeTrust.TREE_BLIND);
        assertEquals(new CoordTransform.Point(216, 552), res19.displayPoint);

        // Case 20: reversed corners [300, 260, 100, 200] -> sorted -> center (216, 552)
        CoordTransform.Resolution res20 = CoordTransform.resolveBox(Map.of("i18", r18), "i18", "i18",
                300, 260, 100, 200, null, 11_000L, Set.of(), ScreenSnapshot.TreeTrust.TREE_BLIND);
        assertEquals(new CoordTransform.Point(216, 552), res20.displayPoint);
    }

    @Test
    public void cases21to26_snappingAndAmbiguity() {
        ScreenSnapshot snap = ScreenSnapshot.builder()
                .treeGen(41).foregroundPackage("com.android.settings")
                .addNode(UiNode.builder("N1", new UiRect(0, 1000, 1080, 1160))
                        .windowPkg("com.android.settings").clickable(true).build())
                .addNode(UiNode.builder("N2", new UiRect(900, 1040, 1040, 1120))
                        .parentId("N1").windowPkg("com.android.settings").clickable(true).build())
                .addNode(UiNode.builder("N3", new UiRect(42, 1040, 600, 1120))
                        .parentId("N1").windowPkg("com.android.settings").clickable(false).text("Dark theme").build())
                .addNode(UiNode.builder("N4", new UiRect(100, 1300, 300, 1400))
                        .windowPkg("com.android.settings").clickable(true).build())
                .addNode(UiNode.builder("N5", new UiRect(330, 1300, 530, 1400))
                        .windowPkg("com.android.settings").clickable(true).build())
                .build();
        CoordTransform.Record rec = fullPortrait("i21", CoordTransform.CoordMode.IMAGE_PX)
                .scale(1.0, 1.0).imageSize(1080, 2400).screenSig(snap.signature.hash).build();
        Map<String, CoordTransform.Record> map = Map.of("i21", rec);

        // Case 21: label N3 -> ancestor N1, tap (300, 1080)
        CoordTransform.Resolution r21 = CoordTransform.resolvePoint(map, "i21", "i21",
                300, 1080, snap, 11_000L, Set.of("com.android.settings"), ScreenSnapshot.TreeTrust.TREE_OK);
        assertTrue(r21.ok);
        assertEquals("N1", r21.snappedNode.id);
        assertEquals(new CoordTransform.Point(300, 1080), r21.displayPoint);

        // Case 22: switch N2 inside N1 -> smallest clickable N2
        CoordTransform.Resolution r22 = CoordTransform.resolvePoint(map, "i21", "i21",
                950, 1080, snap, 11_000L, Set.of("com.android.settings"), ScreenSnapshot.TreeTrust.TREE_OK);
        assertEquals("N2", r22.snappedNode.id);

        // Case 23: 15 px below N1 (within 8 dp = 21 px) -> snap N1 center (540, 1080)
        CoordTransform.Resolution r23 = CoordTransform.resolvePoint(map, "i21", "i21",
                540, 1175, snap, 11_000L, Set.of("com.android.settings"), ScreenSnapshot.TreeTrust.TREE_OK);
        assertTrue(r23.ok);
        assertEquals("N1", r23.snappedNode.id);
        assertEquals(new CoordTransform.Point(540, 1080), r23.displayPoint);

        // Case 24: 40 px away in TREE_OK -> reject no_element
        CoordTransform.Resolution r24 = CoordTransform.resolvePoint(map, "i21", "i21",
                540, 1200, snap, 11_000L, Set.of("com.android.settings"), ScreenSnapshot.TreeTrust.TREE_OK);
        assertFalse(r24.ok);
        assertEquals(CoordTransform.Reject.NO_ELEMENT, r24.reject);

        // Case 25: 40 px away in TREE_BLIND -> raw tap (540, 1200)
        CoordTransform.Resolution r25 = CoordTransform.resolvePoint(map, "i21", "i21",
                540, 1200, snap, 11_000L, Set.of("com.android.settings"), ScreenSnapshot.TreeTrust.TREE_BLIND);
        assertTrue(r25.ok);
        assertTrue(r25.rawTap);
        assertEquals(new CoordTransform.Point(540, 1200), r25.displayPoint);

        // Case 26: equidistant between N4 and N5 -> reject ambiguous_snap
        CoordTransform.Resolution r26 = CoordTransform.resolvePoint(map, "i21", "i21",
                315, 1350, snap, 11_000L, Set.of("com.android.settings"), ScreenSnapshot.TreeTrust.TREE_OK);
        assertFalse(r26.ok);
        assertEquals(CoordTransform.Reject.AMBIGUOUS_SNAP, r26.reject);
    }

    @Test
    public void cases27to33_masksScopeStaleAndNonUniformClamp() {
        // Case 27: IME mask rect -> masked_region
        CoordTransform.Record r27 = fullPortrait("i27", CoordTransform.CoordMode.IMAGE_PX)
                .scale(1.0, 1.0).imageSize(1080, 2400)
                .addMask(new ScreenSnapshot.MaskRect(UiRect.xywh(0, 1500, 1080, 837), "ime"))
                .build();
        assertEquals(CoordTransform.Reject.MASKED_REGION, resolvePt(r27, 540, 1800).reject);

        // Case 28: overlay window outside scope -> scope_violation
        CoordTransform.Record r28 = fullPortrait("i28", CoordTransform.CoordMode.IMAGE_PX)
                .scale(1.0, 1.0).imageSize(1080, 2400)
                .addWindow(new ScreenSnapshot.WindowInfo(1, "com.android.settings", "application",
                        new UiRect(0, 0, 1080, 2400), false, 1))
                .addWindow(new ScreenSnapshot.WindowInfo(2, "com.example.overlay", "overlay",
                        new UiRect(0, 800, 1080, 1400), false, 10))
                .build();
        CoordTransform.Resolution res28 = CoordTransform.resolvePoint(Map.of("i28", r28), "i28", "i28",
                540, 1000, null, 11_000L, Set.of("com.android.settings"), ScreenSnapshot.TreeTrust.TREE_BLIND);
        assertEquals(CoordTransform.Reject.SCOPE_VIOLATION, res28.reject);

        // Case 29: unattributed window -> scope_violation
        CoordTransform.Record r29 = fullPortrait("i29", CoordTransform.CoordMode.IMAGE_PX)
                .scale(1.0, 1.0).imageSize(1080, 2400)
                .addWindow(new ScreenSnapshot.WindowInfo(2, null, "overlay",
                        new UiRect(0, 800, 1080, 1400), false, 10))
                .build();
        CoordTransform.Resolution res29 = CoordTransform.resolvePoint(Map.of("i29", r29), "i29", "i29",
                540, 1000, null, 11_000L, Set.of("com.android.settings"), ScreenSnapshot.TreeTrust.TREE_BLIND);
        assertEquals(CoordTransform.Reject.SCOPE_VIOLATION, res29.reject);

        // Case 30: tree_gen changed -> stale_image
        ScreenSnapshot newerSnap = ScreenSnapshot.builder().treeGen(43).foregroundPackage("com.android.settings").build();
        CoordTransform.Record r30 = fullPortrait("i30", CoordTransform.CoordMode.IMAGE_PX)
                .scale(1.0, 1.0).imageSize(1080, 2400).treeGen(41).build();
        CoordTransform.Resolution res30 = CoordTransform.resolvePoint(Map.of("i30", r30), "i30", "i30",
                540, 1000, newerSnap, 11_000L, Set.of("com.android.settings"), ScreenSnapshot.TreeTrust.TREE_BLIND);
        assertEquals(CoordTransform.Reject.STALE_IMAGE, res30.reject);

        // Case 31: captured 31 s ago -> stale_image
        CoordTransform.Resolution res31 = CoordTransform.resolvePoint(Map.of("i30", r30), "i30", "i30",
                540, 1000, null, 41_001L, Set.of(), ScreenSnapshot.TreeTrust.TREE_BLIND);
        assertEquals(CoordTransform.Reject.STALE_IMAGE, res31.reject);

        // Case 32: earlier image_id -> stale_image; unknown image_id -> unknown_image
        CoordTransform.Record r32b = fullPortrait("i32b", CoordTransform.CoordMode.IMAGE_PX).build();
        Map<String, CoordTransform.Record> two = Map.of("i30", r30, "i32b", r32b);
        assertEquals(CoordTransform.Reject.STALE_IMAGE,
                CoordTransform.resolvePoint(two, "i32b", "i30", 540, 1000, null, 11_000L, Set.of(),
                        ScreenSnapshot.TreeTrust.TREE_BLIND).reject);
        assertEquals(CoordTransform.Reject.UNKNOWN_IMAGE,
                CoordTransform.resolvePoint(two, "i32b", "nope", 540, 1000, null, 11_000L, Set.of(),
                        ScreenSnapshot.TreeTrust.TREE_BLIND).reject);

        // Case 33: non-uniform scale clamp (crop 0,1400,1080,800 -> image 450x333)
        CoordTransform.Record r33 = fullPortrait("i33", CoordTransform.CoordMode.IMAGE_PX)
                .crop(UiRect.xywh(0, 1400, 1080, 800))
                .scale(450.0 / 1080.0, 333.0 / 800.0)
                .imageSize(450, 333)
                .insets(ScreenSnapshot.Insets.ZERO)
                .build();
        assertEquals(new CoordTransform.Point(540, 2199), resolvePt(r33, 225, 333).displayPoint);
    }

    @Test
    public void case34_forwardInversePropertyOver1000RandomPoints() {
        CoordTransform.Record rec = fullPortrait("i34", CoordTransform.CoordMode.IMAGE_PX)
                .crop(UiRect.xywh(40, 200, 1000, 1800))
                .scale(400.0 / 1000.0, 720.0 / 1800.0)
                .pad(new CoordTransform.Padding(20, 10, 20, 10))
                .imageSize(440, 740)
                .insets(ScreenSnapshot.Insets.ZERO)
                .build();
        Random rng = new Random(20261128L);
        for (int i = 0; i < 1000; i++) {
            int dx = 40 + rng.nextInt(1000);
            int dy = 200 + rng.nextInt(1800);
            CoordTransform.PointD img = CoordTransform.forward(rec, dx, dy);
            CoordTransform.Resolution back = resolvePt(rec, img.u(), img.v());
            assertTrue(back.ok);
            assertTrue("x drift > 1", Math.abs(back.displayPoint.x() - dx) <= 1);
            assertTrue("y drift > 1", Math.abs(back.displayPoint.y() - dy) <= 1);
        }
    }
}
