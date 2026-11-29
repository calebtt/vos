package com.vos.actuator.vision;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.ui.ScreenSnapshot;
import com.vos.actuator.ui.UiNode;
import com.vos.actuator.ui.UiRect;
import com.vos.actuator.vision.TreeBlindnessAnalyzer.Cause;
import com.vos.actuator.vision.TreeBlindnessAnalyzer.Classification;
import com.vos.actuator.vision.TreeBlindnessAnalyzer.SummaryReport;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Test;

public class TreeBlindnessAnalyzerTest {

    private static ScreenSnapshot snap(String pkg, long treeGen, List<UiNode> nodes) {
        ScreenSnapshot.Builder b = ScreenSnapshot.builder()
                .treeGen(treeGen)
                .foregroundPackage(pkg)
                .displaySize(1080, 2400)
                .addWindow(new ScreenSnapshot.WindowInfo(1, pkg, "application",
                        new UiRect(0, 0, 1080, 2400), false, 0));
        for (UiNode n : nodes) {
            b.addNode(n);
        }
        return b.build();
    }

    @Test
    public void classifiesOpaqueSubtreeBesideToolbarAndNormalOneButtonDialogAccurately() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        TreeBlindnessAnalyzer analyzer = new TreeBlindnessAnalyzer(audit::add);

        // 1. Normal Android 1-button dialog (decor -> content -> OK button) must stay READABLE!
        ScreenSnapshot oneButtonDialog = snap("com.android.settings", 1L, List.of(
                UiNode.builder("decor", new UiRect(0, 0, 1080, 2400)).windowPkg("com.android.settings")
                        .role("view").build(),
                UiNode.builder("content", new UiRect(0, 80, 1080, 2320)).parentId("decor")
                        .windowPkg("com.android.settings").role("view").build(),
                UiNode.builder("ok", new UiRect(300, 1100, 780, 1240)).parentId("content")
                        .windowPkg("com.android.settings").role("button").text("OK").clickable(true).build()));
        Classification c1 = analyzer.analyze(oneButtonDialog, false);
        assertFalse("1-button dialog (decor->content->button) must be READABLE", c1.blind());
        assertEquals(Cause.READABLE, c1.cause());

        // 2. Maps screen with 2 interactive toolbar buttons PLUS an opaque >=60% MapView child -> BLIND!
        ScreenSnapshot mapsWithToolbar = snap("com.google.android.apps.maps", 1L, List.of(
                UiNode.builder("root", new UiRect(0, 0, 1080, 2400))
                        .windowPkg("com.google.android.apps.maps").role("view").build(),
                UiNode.builder("search", new UiRect(40, 60, 800, 160)).parentId("root")
                        .windowPkg("com.google.android.apps.maps").role("edit").text("Search")
                        .editable(true).clickable(true).build(),
                UiNode.builder("menu", new UiRect(840, 60, 1040, 160)).parentId("root")
                        .windowPkg("com.google.android.apps.maps").role("button").contentDesc("Menu")
                        .clickable(true).build(),
                UiNode.builder("map_surface", new UiRect(0, 200, 1080, 2200)).parentId("root")
                        .windowPkg("com.google.android.apps.maps").role("view").contentDesc("Map canvas")
                        .scrollable(true).build()));
        Classification c2 = analyzer.analyze(mapsWithToolbar, false);
        assertTrue("opaque MapView >=60% must be classified blind even with 2 toolbar controls", c2.blind());
        assertEquals(Cause.MERGED_OPAQUE_CONTAINER, c2.cause());
        assertTrue(c2.maxOpaqueContainerAreaRatio() > 0.75);

        // 2b. Clickable non-scrolling WebView/canvas leaf (>=60%, 0 children) beside toolbar -> BLIND!
        ScreenSnapshot clickableWebView = snap("com.example.webview", 1L, List.of(
                UiNode.builder("decor", new UiRect(0, 0, 1080, 2400))
                        .windowPkg("com.example.webview").role("view").build(),
                UiNode.builder("back", new UiRect(20, 60, 140, 160)).parentId("decor")
                        .windowPkg("com.example.webview").role("button").contentDesc("Back")
                        .clickable(true).build(),
                UiNode.builder("canvas", new UiRect(0, 200, 1080, 2200)).parentId("decor")
                        .windowPkg("com.example.webview").role("view").contentDesc("Web canvas")
                        .clickable(true).build()));
        Classification c2b = analyzer.analyze(clickableWebView, false);
        assertTrue("clickable leaf WebView >=60% with 0 descendants must be classified blind", c2b.blind());
        assertEquals(Cause.MERGED_OPAQUE_CONTAINER, c2b.cause());

        // 3. Empty tree on custom canvas app
        Classification c3 = analyzer.analyze(snap("com.custom.canvas", 1L, List.of()), false);
        assertTrue(c3.blind());
        assertEquals(Cause.EMPTY_TREE, c3.cause());

        // 4. Stale transition detected automatically when treeGen does not advance
        Classification c4 = analyzer.analyzeTransition(oneButtonDialog);
        assertTrue("unchanged treeGen=1 across transition must be STALE_TREE", c4.blind());
        assertEquals(Cause.STALE_TREE, c4.cause());

        SummaryReport rep = analyzer.report();
        assertEquals(5, rep.totalScreens());
        assertEquals(4, rep.blindScreens());
        assertEquals(0.80, rep.aggregateBlindRate(), 1e-9);
        assertTrue(rep.detectorRecommended());

        // Audit lines contain structured metadata only (zero raw label/screen text)
        for (Map<String, Object> ev : audit) {
            assertEquals(Set.of("event", "packageName", "blind", "cause", "visibleNodes", "interactiveNodes"),
                    ev.keySet());
            assertFalse(ev.toString().contains("Search"));
            assertFalse(ev.toString().contains("Map canvas"));
            assertFalse(ev.toString().contains("Web canvas"));
        }
        JSONObject json = rep.toJson();
        assertEquals(TreeBlindnessAnalyzer.SCHEMA, json.getString("schema"));
        assertTrue(json.getBoolean("detectorRecommended"));
    }

    @Test
    public void offScreenContainerDoesNotInflateViewportCoveragePastThreshold() {
        TreeBlindnessAnalyzer analyzer = new TreeBlindnessAnalyzer(e -> { });
        // Container is 1080x2000 but mostly scrolled off-screen: only 1080x200 (<10% of 1080x2400) is visible!
        ScreenSnapshot offscreen = snap("com.example.browser", 2L, List.of(
                UiNode.builder("root", new UiRect(0, 0, 1080, 2400)).windowPkg("com.example.browser")
                        .role("view").build(),
                UiNode.builder("btn1", new UiRect(40, 60, 400, 160)).parentId("root")
                        .windowPkg("com.example.browser").role("button").text("Home").clickable(true).build(),
                UiNode.builder("offscreen_webview", new UiRect(0, 2200, 1080, 4200)).parentId("root")
                        .windowPkg("com.example.browser").role("view").contentDesc("Offscreen").build()));

        Classification c = analyzer.analyze(offscreen, false);
        assertFalse("mostly off-screen container must not inflate viewport coverage", c.blind());
        assertEquals(Cause.READABLE, c.cause());
        assertEquals(0.0, c.maxOpaqueContainerAreaRatio(), 1e-9);
    }

    @Test
    public void passiveBackgroundScrimBehindInteractiveSiblingsIsReadableWhilePassiveAndScrollableCanvasesRemainBlind() {
        TreeBlindnessAnalyzer analyzer = new TreeBlindnessAnalyzer(e -> { });

        // 1. Launcher-style explicit scrim sibling behind interactive app icons -> READABLE
        ScreenSnapshot launcherScrim = snap("com.android.launcher3", 1L, List.of(
                UiNode.builder("root", new UiRect(0, 0, 1080, 2400)).windowPkg("com.android.launcher3")
                        .role("view").build(),
                UiNode.builder("scrim", new UiRect(0, 0, 1080, 2400)).parentId("root")
                        .windowPkg("com.android.launcher3").role("view")
                        .resourceId("com.android.launcher3:id/scrim_view").build(),
                UiNode.builder("icon1", new UiRect(60, 400, 260, 620)).parentId("root")
                        .windowPkg("com.android.launcher3").role("button").text("Clock").clickable(true).build(),
                UiNode.builder("icon2", new UiRect(300, 400, 500, 620)).parentId("root")
                        .windowPkg("com.android.launcher3").role("button").text("Files").clickable(true).build()));
        Classification cLauncher = analyzer.analyze(launcherScrim, false);
        assertFalse("launcher scrim_view behind >=2 interactive sibling icons must be READABLE",
                cLauncher.blind());
        assertEquals(Cause.READABLE, cLauncher.cause());

        // 2. Generic passive unlabeled backdrop (no resourceId) with interactive siblings distributed
        // across upper/middle/lower bands so no >=60% bare band remains -> READABLE
        ScreenSnapshot distributedBackdrop = snap("com.android.launcher3", 2L, List.of(
                UiNode.builder("root", new UiRect(0, 0, 1080, 2400)).windowPkg("com.android.launcher3")
                        .role("view").build(),
                UiNode.builder("bg", new UiRect(0, 0, 1080, 2400)).parentId("root")
                        .windowPkg("com.android.launcher3").role("view").build(),
                UiNode.builder("top_icon", new UiRect(60, 200, 260, 420)).parentId("root")
                        .windowPkg("com.android.launcher3").role("button").text("Calendar").clickable(true).build(),
                UiNode.builder("mid_icon", new UiRect(60, 1100, 260, 1320)).parentId("root")
                        .windowPkg("com.android.launcher3").role("button").text("Clock").clickable(true).build(),
                UiNode.builder("dock_icon", new UiRect(60, 2000, 260, 2220)).parentId("root")
                        .windowPkg("com.android.launcher3").role("button").text("Phone").clickable(true).build()));
        Classification cDist = analyzer.analyze(distributedBackdrop, false);
        assertFalse("generic passive backdrop behind distributed interactive siblings must be READABLE",
                cDist.blind());
        assertEquals(Cause.READABLE, cDist.cause());

        // 2b. AOSP Launcher3 live shape: passive View with contentDesc="Home" (text="", no resourceId)
        // behind Search bar (top), Gallery (lower-middle), and Hotseat icons (bottom) -> READABLE!
        ScreenSnapshot launcherHomePane = snap("com.android.launcher3", 3L, List.of(
                UiNode.builder("drag_layer", new UiRect(0, 0, 1080, 2400)).windowPkg("com.android.launcher3")
                        .role("view").resourceId("com.android.launcher3:id/drag_layer").build(),
                UiNode.builder("scrim", new UiRect(0, 0, 1080, 2400)).parentId("drag_layer")
                        .windowPkg("com.android.launcher3").role("view")
                        .resourceId("com.android.launcher3:id/scrim_view").build(),
                UiNode.builder("home_pane", new UiRect(0, 136, 1080, 2274)).parentId("drag_layer")
                        .windowPkg("com.android.launcher3").role("view").contentDesc("Home").build(),
                UiNode.builder("search", new UiRect(174, 294, 1021, 408)).parentId("drag_layer")
                        .windowPkg("com.android.launcher3").role("text").clickable(true).build(),
                UiNode.builder("gallery", new UiRect(230, 1664, 437, 2039)).parentId("drag_layer")
                        .windowPkg("com.android.launcher3").role("text").text("Gallery").clickable(true).build(),
                UiNode.builder("phone", new UiRect(23, 2106, 230, 2272)).parentId("drag_layer")
                        .windowPkg("com.android.launcher3").role("text").text("Phone").clickable(true).build()));
        Classification cHomePane = analyzer.analyze(launcherHomePane, false);
        assertFalse("AOSP Launcher3 passive contentDesc=Home pane behind distributed icons must be READABLE",
                cHomePane.blind());
        assertEquals(Cause.READABLE, cHomePane.cause());

        // 2c. Passive view with opaque-surface contentDesc ("Map canvas") even under distributed controls -> BLIND!
        ScreenSnapshot labeledMapCanvas = snap("com.example.maps", 1L, List.of(
                UiNode.builder("root", new UiRect(0, 0, 1080, 2400)).windowPkg("com.example.maps")
                        .role("view").build(),
                UiNode.builder("canvas", new UiRect(0, 0, 1080, 2400)).parentId("root")
                        .windowPkg("com.example.maps").role("view").contentDesc("Map canvas").build(),
                UiNode.builder("top_btn", new UiRect(40, 200, 240, 320)).parentId("root")
                        .windowPkg("com.example.maps").role("button").text("Search").clickable(true).build(),
                UiNode.builder("mid_btn", new UiRect(40, 1100, 240, 1220)).parentId("root")
                        .windowPkg("com.example.maps").role("button").text("Recenter").clickable(true).build(),
                UiNode.builder("bot_btn", new UiRect(40, 2000, 240, 2120)).parentId("root")
                        .windowPkg("com.example.maps").role("button").text("Go").clickable(true).build()));
        Classification cLabeledCanvas = analyzer.analyze(labeledMapCanvas, false);
        assertTrue("passive view with contentDesc='Map canvas' must remain MERGED_OPAQUE_CONTAINER",
                cLabeledCanvas.blind());
        assertEquals(Cause.MERGED_OPAQUE_CONTAINER, cLabeledCanvas.cause());

        // 3. Passive full-screen canvas (role=view, !scrollable, !clickable, unlabeled) behind a
        // 2-control top toolbar AND bottom nav bar leaves an uncovered >60% middle band -> STILL BLIND!
        ScreenSnapshot passiveCanvasWithToolbar = snap("com.example.canvas", 1L, List.of(
                UiNode.builder("root", new UiRect(0, 0, 1080, 2400)).windowPkg("com.example.canvas")
                        .role("view").build(),
                UiNode.builder("canvas_bg", new UiRect(0, 0, 1080, 2400)).parentId("root")
                        .windowPkg("com.example.canvas").role("view").build(),
                UiNode.builder("tool1", new UiRect(20, 40, 160, 140)).parentId("root")
                        .windowPkg("com.example.canvas").role("button").text("Back").clickable(true).build(),
                UiNode.builder("tool2", new UiRect(920, 40, 1060, 140)).parentId("root")
                        .windowPkg("com.example.canvas").role("button").text("Menu").clickable(true).build(),
                UiNode.builder("nav1", new UiRect(40, 2260, 240, 2360)).parentId("root")
                        .windowPkg("com.example.canvas").role("button").text("Home").clickable(true).build()));
        Classification cPassiveCanvas = analyzer.analyze(passiveCanvasWithToolbar, false);
        assertTrue("passive full-screen canvas behind toolbar/nav controls must remain MERGED_OPAQUE_CONTAINER",
                cPassiveCanvas.blind());
        assertEquals(Cause.MERGED_OPAQUE_CONTAINER, cPassiveCanvas.cause());

        // 4. Passive SurfaceView / non-clickable WebView (role=surface / webview) even with distributed
        // overlay controls -> STILL BLIND!
        ScreenSnapshot surfaceWithOverlays = snap("com.example.game", 1L, List.of(
                UiNode.builder("root", new UiRect(0, 0, 1080, 2400)).windowPkg("com.example.game")
                        .role("view").build(),
                UiNode.builder("gl_surface", new UiRect(0, 0, 1080, 2400)).parentId("root")
                        .windowPkg("com.example.game").role("surface").build(),
                UiNode.builder("hud_top", new UiRect(40, 200, 240, 320)).parentId("root")
                        .windowPkg("com.example.game").role("button").text("Pause").clickable(true).build(),
                UiNode.builder("hud_mid", new UiRect(40, 1100, 240, 1220)).parentId("root")
                        .windowPkg("com.example.game").role("button").text("Inventory").clickable(true).build(),
                UiNode.builder("hud_bot", new UiRect(40, 2000, 240, 2120)).parentId("root")
                        .windowPkg("com.example.game").role("button").text("Chat").clickable(true).build()));
        Classification cSurface = analyzer.analyze(surfaceWithOverlays, false);
        assertTrue("passive SurfaceView/WebView must remain MERGED_OPAQUE_CONTAINER even under distributed HUD",
                cSurface.blind());
        assertEquals(Cause.MERGED_OPAQUE_CONTAINER, cSurface.cause());

        // 5. Scrollable MapView canvas even with 2 floating overlay chips on top -> STILL BLIND!
        ScreenSnapshot mapWithChips = snap("com.google.android.apps.maps", 1L, List.of(
                UiNode.builder("root", new UiRect(0, 0, 1080, 2400)).windowPkg("com.google.android.apps.maps")
                        .role("view").build(),
                UiNode.builder("map_view", new UiRect(0, 200, 1080, 2200)).parentId("root")
                        .windowPkg("com.google.android.apps.maps").role("view").scrollable(true).build(),
                UiNode.builder("chip1", new UiRect(40, 240, 240, 320)).parentId("root")
                        .windowPkg("com.google.android.apps.maps").role("button").text("Gas").clickable(true).build(),
                UiNode.builder("chip2", new UiRect(280, 240, 480, 320)).parentId("root")
                        .windowPkg("com.google.android.apps.maps").role("button").text("Coffee").clickable(true).build()));
        Classification cMap = analyzer.analyze(mapWithChips, false);
        assertTrue("scrollable MapView canvas must remain MERGED_OPAQUE_CONTAINER even under floating chips",
                cMap.blind());
        assertEquals(Cause.MERGED_OPAQUE_CONTAINER, cMap.cause());
    }

    @Test
    public void lowBlindRateDoesNotRecommendDetectorAndInvalidThresholdsFailFast() {
        TreeBlindnessAnalyzer analyzer = new TreeBlindnessAnalyzer(e -> { });
        ScreenSnapshot readable = snap("com.android.settings", 1L, List.of(
                UiNode.builder("b1", new UiRect(0, 200, 1080, 350)).windowPkg("com.android.settings")
                        .role("button").text("Sound").clickable(true).build(),
                UiNode.builder("b2", new UiRect(0, 360, 1080, 510)).windowPkg("com.android.settings")
                        .role("button").text("Battery").clickable(true).build()));
        for (int i = 0; i < 9; i++) {
            analyzer.analyze(readable, false);
        }
        analyzer.analyze(snap("com.game.gl", 1L, List.of()), false);

        SummaryReport rep = analyzer.report();
        assertEquals(10, rep.totalScreens());
        assertEquals(1, rep.blindScreens());
        assertEquals(0.10, rep.aggregateBlindRate(), 1e-9);
        assertFalse("10% < 15% threshold should not recommend detector", rep.detectorRecommended());

        assertThrows(IllegalArgumentException.class, () -> new TreeBlindnessAnalyzer(0.0, 1, 0.15, e -> { }));
        assertThrows(IllegalArgumentException.class, () -> new TreeBlindnessAnalyzer(1.2, 1, 0.15, e -> { }));
        assertThrows(IllegalArgumentException.class, () -> new TreeBlindnessAnalyzer(0.6, -1, 0.15, e -> { }));
        assertThrows(IllegalArgumentException.class, () -> new TreeBlindnessAnalyzer(0.6, 1, Double.NaN, e -> { }));
    }
}
