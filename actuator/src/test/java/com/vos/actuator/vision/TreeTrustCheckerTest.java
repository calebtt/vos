package com.vos.actuator.vision;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.ui.ScreenSnapshot;
import com.vos.actuator.ui.UiNode;
import com.vos.actuator.ui.UiRect;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Unit tests for {@link TreeTrustChecker} and {@link TreeTrustReport} (decision 38, §3.12,
 * M3-TREE-01 #102, M3-DISTRUST-01 #168).
 */
public final class TreeTrustCheckerTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private static UiNode node(String id, String pkg, String role, String text, UiRect bounds, boolean clickable) {
        return UiNode.builder(id, bounds)
                .windowPkg(pkg)
                .role(role)
                .text(text)
                .clickable(clickable)
                .visible(true)
                .build();
    }

    @Test
    public void settingsScreenAgreementReturnsTreeOkTextOnlyAndCachesSecondVisit() throws Exception {
        String pkg = "com.android.settings";
        ScreenSnapshot settings = ScreenSnapshot.builder()
                .foregroundPackage(pkg)
                .pageTitle("Display")
                .addNode(node("n1", pkg, "text", "Display", new UiRect(40, 80, 400, 160), false))
                .addNode(node("n2", pkg, "switch", "Dark theme", new UiRect(40, 500, 900, 620), true))
                .addNode(node("n3", pkg, "button", "Brightness level", new UiRect(40, 700, 900, 820), true))
                .addNode(node("n4", pkg, "button", "Screen timeout", new UiRect(40, 900, 900, 1020), true))
                .build();

        AtomicInteger ocrCalls = new AtomicInteger(0);
        OcrEngine ocr = snap -> {
            ocrCalls.incrementAndGet();
            return new OcrEngine.OcrResult(List.of(
                    new OcrEngine.OcrBox("Display", new UiRect(45, 85, 390, 155)),
                    new OcrEngine.OcrBox("Dark theme", new UiRect(45, 510, 600, 610)),
                    new OcrEngine.OcrBox("Brightness level", new UiRect(45, 710, 650, 810)),
                    new OcrEngine.OcrBox("Screen timeout", new UiRect(45, 910, 650, 1010))));
        };

        File cacheFile = new File(new File(tmp.getRoot(), "vision"), "tree_trust.json");
        List<Map<String, Object>> audit = new ArrayList<>();
        TreeTrustChecker checker = new TreeTrustChecker(ocr, audit::add, cacheFile);

        // First visit runs on-device OCR and yields TREE_OK -> TEXT_ONLY
        TreeTrustReport first = checker.check(settings, "15.0");
        assertEquals(1, ocrCalls.get());
        assertFalse(first.fromCache);
        assertEquals(ScreenSnapshot.TreeTrust.TREE_OK, first.overallVerdict);
        assertEquals(TreeTrustReport.Route.TEXT_ONLY, first.overallRoute);
        assertTrue(first.tapTrustworthy("n2", new UiRect(40, 500, 900, 620)));

        // Second visit reuses cache with ZERO OCR calls
        TreeTrustReport second = checker.check(settings, "15.0");
        assertEquals(1, ocrCalls.get());
        assertTrue(second.fromCache);
        assertEquals(ScreenSnapshot.TreeTrust.TREE_OK, second.overallVerdict);

        // Reloading from disk preserves cache -> still 0 OCR calls
        TreeTrustChecker reloaded = new TreeTrustChecker(ocr, audit::add, cacheFile);
        TreeTrustReport fromDisk = reloaded.check(settings, "15.0");
        assertEquals(1, ocrCalls.get());
        assertTrue(fromDisk.fromCache);
        assertEquals(ScreenSnapshot.TreeTrust.TREE_OK, fromDisk.overallVerdict);
    }

    @Test
    public void contradictingTreeLabelIsNeverTrustedForTap() {
        String pkg = "com.example.shop";
        UiRect payBounds = new UiRect(100, 1000, 900, 1140);
        ScreenSnapshot snap = ScreenSnapshot.builder()
                .foregroundPackage(pkg)
                .pageTitle("Checkout")
                .addNode(node("hdr", pkg, "text", "Checkout", new UiRect(40, 80, 400, 160), false))
                .addNode(node("btn_stale", pkg, "button", "Cancel", payBounds, true)) // STALE/CONTRADICTING label!
                .addNode(node("item", pkg, "text", "Subtotal $42", new UiRect(40, 500, 800, 600), false))
                .build();

        OcrEngine ocr = s -> new OcrEngine.OcrResult(List.of(
                new OcrEngine.OcrBox("Checkout", new UiRect(45, 85, 390, 155)),
                new OcrEngine.OcrBox("Subtotal $42", new UiRect(45, 505, 790, 595)),
                new OcrEngine.OcrBox("Pay Now", new UiRect(120, 1010, 880, 1130))));

        TreeTrustChecker checker = new TreeTrustChecker(ocr, line -> { });
        TreeTrustReport report = checker.check(snap, "2.1");

        assertTrue(report.contradictingNodeIds.contains("btn_stale"));
        // Decision 38: a tree node that contradicts the pixels is NEVER trusted for a tap!
        assertFalse(report.tapTrustworthy("btn_stale", payBounds));
        assertTrue(report.overallVerdict != ScreenSnapshot.TreeTrust.TREE_OK);
    }

    @Test
    public void customDrawnListAndCanvasReturnTreeBlindPixelsOrWireframe() {
        String pkg = "com.spotify.music";
        ScreenSnapshot customList = ScreenSnapshot.builder()
                .foregroundPackage(pkg)
                .pageTitle("Search")
                .addNode(node("root", pkg, "view", "", new UiRect(0, 0, 1080, 2400), false))
                .addNode(node("canvas", pkg, "SurfaceView", "", new UiRect(0, 400, 1080, 2000), false))
                .build();

        OcrEngine ocr = s -> new OcrEngine.OcrResult(List.of(
                new OcrEngine.OcrBox("AI Daily Brief", new UiRect(60, 500, 800, 580)),
                new OcrEngine.OcrBox("Hard Fork", new UiRect(60, 700, 800, 780)),
                new OcrEngine.OcrBox("Play Episode", new UiRect(60, 900, 800, 980))));

        TreeTrustChecker checker = new TreeTrustChecker(ocr, line -> { });
        TreeTrustReport report = checker.check(customList, "8.9.1");

        assertEquals(ScreenSnapshot.TreeTrust.TREE_BLIND, report.overallVerdict);
        assertEquals(TreeTrustReport.Route.PIXELS_OR_WIREFRAME, report.overallRoute);
        assertFalse(report.tapTrustworthy("canvas", new UiRect(60, 500, 800, 580)));
    }

    @Test
    public void flagSecureWindowNeverInvokesOcrAndReturnsWireframeOnly() {
        String pkg = "com.chase.sig.android";
        ScreenSnapshot secureSnap = ScreenSnapshot.builder()
                .foregroundPackage(pkg)
                .pageTitle("Transfer")
                .addWindow(new ScreenSnapshot.WindowInfo(
                        1, pkg, "application", new UiRect(0, 0, 1080, 2400), true, 10))
                .addNode(UiNode.builder("n1", new UiRect(100, 600, 900, 720))
                        .windowPkg(pkg).role("button").secureWindow(true).visible(true).clickable(true).build())
                .build();

        AtomicInteger ocrCalls = new AtomicInteger(0);
        OcrEngine forbiddenOcr = s -> {
            ocrCalls.incrementAndGet();
            throw new AssertionError("OCR must NEVER run on a FLAG_SECURE screen");
        };

        List<Map<String, Object>> audit = new ArrayList<>();
        TreeTrustChecker checker = new TreeTrustChecker(forbiddenOcr, audit::add);
        TreeTrustReport report = checker.check(secureSnap, "4.0");

        assertEquals(0, ocrCalls.get());
        assertTrue(report.secureWindow);
        assertEquals(ScreenSnapshot.TreeTrust.TREE_BLIND, report.overallVerdict);
        assertEquals(TreeTrustReport.Route.WIREFRAME_ONLY, report.overallRoute);
        assertFalse(report.tapTrustworthy("n1", new UiRect(100, 600, 900, 720)));
        assertEquals(0, checker.cacheSize()); // secure screens never cached
        assertTrue(audit.stream().anyMatch(m -> "tree_trust.secure_skip".equals(m.get("event"))));
    }

    @Test
    public void appVersionChangeSignatureChangeAndActionFailureInvalidateCache() {
        String pkg = "com.android.deskclock";
        ScreenSnapshot clockV1 = ScreenSnapshot.builder()
                .foregroundPackage(pkg)
                .pageTitle("Alarm")
                .addNode(node("a1", pkg, "text", "Alarm", new UiRect(40, 80, 300, 160), false))
                .addNode(node("a2", pkg, "switch", "6:30 AM", new UiRect(40, 500, 900, 620), true))
                .build();
        ScreenSnapshot clockOtherScreen = ScreenSnapshot.builder()
                .foregroundPackage(pkg)
                .pageTitle("Timer")
                .addNode(node("t1", pkg, "text", "Timer", new UiRect(40, 80, 300, 160), false))
                .addNode(node("t2", pkg, "button", "Start", new UiRect(40, 500, 900, 620), true))
                .build();

        AtomicInteger ocrCalls = new AtomicInteger(0);
        OcrEngine ocr = s -> {
            ocrCalls.incrementAndGet();
            return new OcrEngine.OcrResult(List.of(
                    new OcrEngine.OcrBox(s.pageTitle, new UiRect(45, 85, 290, 155))));
        };

        List<Map<String, Object>> audit = new ArrayList<>();
        TreeTrustChecker checker = new TreeTrustChecker(ocr, audit::add);

        // Initial check -> 1 OCR call
        checker.check(clockV1, "7.0");
        assertEquals(1, ocrCalls.get());

        // Same version & signature -> cache hit (still 1)
        checker.check(clockV1, "7.0");
        assertEquals(1, ocrCalls.get());

        // App version bump -> re-checks with OCR (2)
        checker.check(clockV1, "7.1");
        assertEquals(2, ocrCalls.get());

        // Different screen signature -> re-checks with OCR (3)
        checker.check(clockOtherScreen, "7.1");
        assertEquals(3, ocrCalls.get());

        // Distrust loop (#168): action failure invalidates cached verdict -> next visit re-runs OCR (4)
        assertTrue(checker.invalidateOnActionFailure(pkg, "7.1", clockV1.signature.hash, "tap_no_effect"));
        TreeTrustReport afterFail = checker.check(clockV1, "7.1");
        assertEquals(4, ocrCalls.get());
        assertFalse(afterFail.fromCache);
        assertTrue(audit.stream().anyMatch(m -> "tree_trust.invalidated_on_failure".equals(m.get("event"))));
    }
}
