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

    private static ScreenSnapshot snap(String pkg, List<UiNode> nodes) {
        ScreenSnapshot.Builder b = ScreenSnapshot.builder()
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
    public void classifiesReadableEmptyStaleAndMergedOpaqueContainers() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        TreeBlindnessAnalyzer analyzer = new TreeBlindnessAnalyzer(audit::add);

        // 1. Readable Settings screen: multiple interactive buttons + labels
        ScreenSnapshot readable = snap("com.android.settings", List.of(
                UiNode.builder("n1", new UiRect(0, 200, 1080, 350)).windowPkg("com.android.settings")
                        .role("button").text("Network").clickable(true).build(),
                UiNode.builder("n2", new UiRect(0, 360, 1080, 510)).windowPkg("com.android.settings")
                        .role("button").text("Display").clickable(true).build()));
        Classification c1 = analyzer.analyze(readable, false);
        assertFalse(c1.blind());
        assertEquals(Cause.READABLE, c1.cause());
        assertEquals(2, c1.interactiveNodes());

        // 2. Empty tree on custom canvas app
        ScreenSnapshot empty = snap("com.custom.canvas", List.of());
        Classification c2 = analyzer.analyze(empty, false);
        assertTrue(c2.blind());
        assertEquals(Cause.EMPTY_TREE, c2.cause());

        // 3. Merged opaque Maps viewport covering > 80% of screen with 0 interactive children
        ScreenSnapshot mapsOpaque = snap("com.google.android.apps.maps", List.of(
                UiNode.builder("map_surface", new UiRect(0, 200, 1080, 2200))
                        .windowPkg("com.google.android.apps.maps")
                        .role("view").contentDesc("Map canvas").scrollable(true).build()));
        Classification c3 = analyzer.analyze(mapsOpaque, false);
        assertTrue(c3.blind());
        assertEquals(Cause.MERGED_OPAQUE_CONTAINER, c3.cause());
        assertTrue(c3.maxContainerAreaRatio() > 0.75);

        // 4. Stale tree (treeGen stuck after UI transition)
        Classification c4 = analyzer.analyze(readable, true);
        assertTrue(c4.blind());
        assertEquals(Cause.STALE_TREE, c4.cause());

        SummaryReport rep = analyzer.report();
        assertEquals(4, rep.totalScreens());
        assertEquals(3, rep.blindScreens());
        assertEquals(0.75, rep.aggregateBlindRate(), 1e-9);
        assertTrue("75% blind rate must recommend blind-region detector", rep.detectorRecommended());
        assertEquals(3, rep.perApp().size());

        // Audit lines contain structured metadata only (zero raw label/screen text)
        assertEquals(4, audit.size());
        for (Map<String, Object> ev : audit) {
            assertEquals(Set.of("event", "packageName", "blind", "cause", "visibleNodes", "interactiveNodes"),
                    ev.keySet());
            assertFalse(ev.toString().contains("Network"));
            assertFalse(ev.toString().contains("Map canvas"));
        }

        JSONObject json = rep.toJson();
        assertEquals(TreeBlindnessAnalyzer.SCHEMA, json.getString("schema"));
        assertEquals("S-UI-TREE", json.getString("test"));
        assertTrue(json.getBoolean("detectorRecommended"));
    }

    @Test
    public void lowBlindRateDoesNotRecommendDetectorAndInvalidThresholdsFailFast() {
        TreeBlindnessAnalyzer analyzer = new TreeBlindnessAnalyzer(e -> { });
        ScreenSnapshot readable = snap("com.android.settings", List.of(
                UiNode.builder("b1", new UiRect(0, 200, 1080, 350)).windowPkg("com.android.settings")
                        .role("button").text("Sound").clickable(true).build(),
                UiNode.builder("b2", new UiRect(0, 360, 1080, 510)).windowPkg("com.android.settings")
                        .role("button").text("Battery").clickable(true).build()));
        for (int i = 0; i < 9; i++) {
            analyzer.analyze(readable, false);
        }
        analyzer.analyze(snap("com.game.gl", List.of()), false);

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
