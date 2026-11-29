package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.ui.FullTreeMarkBuilder.CaptureMode;
import com.vos.actuator.ui.FullTreeMarkBuilder.Mark;
import com.vos.actuator.ui.FullTreeMarkBuilder.UploadPackage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Test;

/** M3-VERIFY-02 (#167): full-tree Set-of-Mark overlays with FLAG_SECURE / IME / notif hygiene. */
public class FullTreeMarkBuilderTest {
    private static final String APP = "com.example.mail";
    private static final String OVERLAY = "com.example.chathead";
    private static final TaskScope SCOPE = new TaskScope(Set.of(APP, "com.venmo"), Set.of(), List.of());
    private static final UiRect FULL = new UiRect(0, 0, 1080, 2400);

    private final List<Map<String, Object>> audits = new ArrayList<>();
    private final FullTreeMarkBuilder builder = new FullTreeMarkBuilder();

    private static UiNode btn(String id, UiRect r, String text) {
        return UiNode.builder(id, r).windowId(1).windowPkg(APP).role("button").clickable(true)
                .text(text).build();
    }

    private static Set<String> ids(UploadPackage p) {
        return p.marks().stream().map(Mark::id).collect(Collectors.toSet());
    }

    @Test
    public void markSetEqualsOnScreenVisibleNonOccludedInScopeSet() {
        ScreenSnapshot snap = ScreenSnapshot.builder().foregroundPackage(APP)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application", FULL, false, 0))
                .addWindow(new ScreenSnapshot.WindowInfo(2, OVERLAY, "overlay",
                        new UiRect(700, 900, 1000, 1200), false, 5))
                .addNode(btn("compose", new UiRect(800, 2100, 1050, 2350), "Compose"))
                .addNode(btn("row1", new UiRect(0, 300, 1080, 450), "Inbox row 1"))
                .addNode(btn("row2", new UiRect(0, 450, 1080, 600), "Inbox row 2"))
                .addNode(btn("rowOff", new UiRect(0, 2500, 1080, 2650), "Below fold"))
                .addNode(btn("covered", new UiRect(750, 950, 950, 1150), "Archive"))
                .addNode(UiNode.builder("invisible", new UiRect(0, 700, 300, 800)).windowId(1)
                        .windowPkg(APP).clickable(true).visible(false).build())
                .addNode(UiNode.builder("label", new UiRect(0, 100, 1080, 200)).windowId(1)
                        .windowPkg(APP).text("Inbox").build()) // non-interactive
                .addNode(UiNode.builder("bubble", new UiRect(720, 920, 980, 1180)).windowId(2)
                        .windowPkg(OVERLAY).clickable(true).build()) // out of scope
                .addNode(UiNode.builder("orphan", new UiRect(0, 800, 200, 900)).clickable(true)
                        .build()) // unattributed
                .build();

        UploadPackage p = builder.build(snap, SCOPE, CaptureMode.TIER_S_NO_F5, true, audits::add);

        // Ground truth: in-scope, visible, interactive, on-viewport, center not under a higher window.
        Set<String> expected = new HashSet<>();
        UiRect viewport = new UiRect(0, 0, snap.dispW, snap.dispH);
        for (UiNode n : snap.nodes) {
            if (!n.visible || !n.isInteractive() || !SCOPE.allowsApp(n.windowPkg)) {
                continue;
            }
            UiRect vis = n.bounds.intersect(viewport);
            if (vis.isEmpty()) {
                continue;
            }
            ScreenSnapshot.WindowInfo top = snap.windowAt(vis.centerX(), vis.centerY());
            if (top != null && top.windowId == n.windowId) {
                expected.add(n.id);
            }
        }
        assertEquals(Set.of("compose", "row1", "row2"), expected);
        assertEquals(expected, ids(p));
        assertEquals(1, p.excludedOffViewport());
        assertEquals(1, p.excludedOccluded());
        assertTrue(p.hasImagePixels());
        assertEquals(0, p.uploadedSecurePixelBytes());
        for (Mark m : p.marks()) {
            assertFalse(m.wireframeOnly());
        }
        assertEquals(1, audits.size());
        assertEquals(3, audits.get(0).get("mark_count"));
        assertEquals(p.auditLine(), audits.get(0));
    }

    @Test
    public void flagSecureWithF5UploadsZeroSecurePixelsAndWireframesSecureMarks() {
        UiRect secureRect = new UiRect(0, 1200, 1080, 2400);
        ScreenSnapshot snap = ScreenSnapshot.builder().foregroundPackage(APP)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application",
                        new UiRect(0, 0, 1080, 1200), false, 0))
                .addWindow(new ScreenSnapshot.WindowInfo(3, APP, "application", secureRect, true, 1))
                .addNode(btn("open", new UiRect(0, 100, 500, 300), "Open"))
                .addNode(UiNode.builder("pin", new UiRect(100, 1500, 900, 1650)).windowId(3)
                        .windowPkg(APP).editable(true).text("4821").build())
                .addNode(UiNode.builder("ok", new UiRect(100, 1800, 900, 1950)).windowId(3)
                        .windowPkg(APP).clickable(true).text("Approve 4821").build())
                .build();

        UploadPackage p = builder.build(snap, SCOPE, CaptureMode.TIER_F_SECURE_PIXELS, true, audits::add);
        assertEquals(CaptureMode.TIER_F_SECURE_PIXELS, p.captureMode());
        assertTrue(p.hasImagePixels());
        assertEquals(0, p.uploadedSecurePixelBytes());
        assertEquals(List.of(secureRect), p.secureMasks());
        assertEquals(Set.of("open", "pin", "ok"), ids(p));
        for (Mark m : p.marks()) {
            boolean inSecure = m.id().equals("pin") || m.id().equals("ok");
            assertEquals(m.id(), inSecure, m.wireframeOnly());
            if (inSecure) {
                assertEquals(FullTreeMarkBuilder.SECURE_LABEL, m.safeLabel());
            }
            assertFalse(m.safeLabel().contains("4821"));
        }
        assertEquals(0, audits.get(0).get("uploaded_secure_pixel_bytes"));
        assertEquals(1, audits.get(0).get("secure_mask_count"));
        assertEquals(2, audits.get(0).get("wireframe_count"));

        // Sensitive package stands in for FLAG_SECURE without F5.
        ScreenSnapshot venmo = ScreenSnapshot.builder().foregroundPackage("com.venmo")
                .addWindow(new ScreenSnapshot.WindowInfo(1, "com.venmo", "application", FULL, false, 0))
                .addNode(UiNode.builder("pay", new UiRect(0, 0, 500, 200)).windowId(1)
                        .windowPkg("com.venmo").clickable(true).text("Pay $40 to Sam").build())
                .build();
        UploadPackage v = builder.build(venmo, SCOPE, CaptureMode.TIER_S_NO_F5, true, audits::add);
        assertEquals(List.of(FULL), v.secureMasks());
        assertTrue(v.marks().get(0).wireframeOnly());
        assertEquals(FullTreeMarkBuilder.SECURE_LABEL, v.marks().get(0).safeLabel());
        assertEquals(0, v.uploadedSecurePixelBytes());
    }

    @Test
    public void tierSWithoutPixelsIsWireframeOnly() {
        ScreenSnapshot snap = ScreenSnapshot.builder().foregroundPackage(APP)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application", FULL, false, 0))
                .addNode(btn("a", new UiRect(0, 0, 200, 200), "A"))
                .build();
        UploadPackage p = builder.build(snap, SCOPE, CaptureMode.TIER_S_NO_F5, false, audits::add);
        assertFalse(p.hasImagePixels());
        assertTrue(p.marks().get(0).wireframeOnly());
        assertEquals("A", p.marks().get(0).safeLabel());
    }

    @Test
    public void imeMaskedAndNotificationContentsStripped() {
        UiRect imeRect = new UiRect(0, 1600, 1080, 2400);
        UiRect shade = new UiRect(0, 0, 1080, 600);
        ScreenSnapshot snap = ScreenSnapshot.builder().foregroundPackage(APP)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application", FULL, false, 0))
                .addWindow(new ScreenSnapshot.WindowInfo(7, "com.android.inputmethod", "input_method",
                        imeRect, false, 10))
                .addWindow(new ScreenSnapshot.WindowInfo(8, "com.android.systemui", "notification",
                        shade, false, 20, null, List.of("Bank: code 991204")))
                .addNode(btn("subject", new UiRect(0, 800, 1080, 900), "Subject"))
                .addNode(btn("sendBehindIme", new UiRect(800, 2000, 1000, 2100), "Send"))
                .addNode(btn("toolbarBehindShade", new UiRect(0, 100, 300, 200), "Back"))
                .addNode(UiNode.builder("key_q", new UiRect(0, 1700, 100, 1800)).windowId(7)
                        .windowPkg(APP).clickable(true).text("q").build())
                .addNode(UiNode.builder("notifRow", new UiRect(0, 300, 1080, 450)).windowId(8)
                        .windowPkg(APP).clickable(true).text("Bank: code 991204").build())
                .build();
        TaskScope scope = new TaskScope(Set.of(APP), Set.of(), List.of());
        UploadPackage p = builder.build(snap, scope, CaptureMode.TIER_F_SECURE_PIXELS, true, audits::add);
        assertEquals(Set.of("subject"), ids(p));
        assertEquals(List.of(imeRect), p.imeMasks());
        assertEquals(List.of(shade), p.notificationMasks());
        assertEquals(1, p.strippedNotificationWindows());
        assertEquals(2, p.excludedOccluded());
        for (Mark m : p.marks()) {
            assertFalse(m.safeLabel().contains("991204"));
        }
        assertFalse(String.valueOf(p.auditLine()).contains("991204"));
        assertEquals(1, audits.get(0).get("ime_mask_count"));
        assertEquals(1, audits.get(0).get("stripped_notifs"));

        // Mask-rect variants.
        ScreenSnapshot masked = ScreenSnapshot.builder().foregroundPackage(APP)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application", FULL, false, 0))
                .addMask(new ScreenSnapshot.MaskRect(imeRect, "ime"))
                .addMask(new ScreenSnapshot.MaskRect(shade, "notif"))
                .addNode(btn("a", new UiRect(0, 800, 1080, 900), "A"))
                .addNode(btn("b", new UiRect(0, 2000, 200, 2100), "B"))
                .addNode(btn("c", new UiRect(0, 100, 200, 200), "C"))
                .build();
        UploadPackage q = builder.build(masked, scope, CaptureMode.TIER_S_NO_F5, true, audits::add);
        assertEquals(Set.of("a"), ids(q));
        assertEquals(List.of(imeRect), q.imeMasks());
        assertEquals(1, q.strippedNotificationWindows());
        assertEquals(2, q.excludedOccluded());
    }

    @Test
    public void failedCaptureFallsBackToWireframe() {
        ScreenSnapshot snap = ScreenSnapshot.builder().foregroundPackage(APP)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application",
                        new UiRect(0, 0, 1080, 1200), false, 0))
                .addWindow(new ScreenSnapshot.WindowInfo(2, APP, "application",
                        new UiRect(0, 1200, 1080, 2400), true, 1))
                .addNode(btn("a", new UiRect(0, 0, 200, 200), "A"))
                .addNode(UiNode.builder("s", new UiRect(0, 1300, 200, 1400)).windowId(2).windowPkg(APP)
                        .clickable(true).text("secret").build())
                .build();
        UploadPackage p = builder.build(snap, SCOPE, CaptureMode.CAPTURE_FAILED, true, audits::add);
        assertFalse(p.hasImagePixels());
        assertEquals(0, p.uploadedSecurePixelBytes());
        assertEquals(2, p.marks().size());
        for (Mark m : p.marks()) {
            assertTrue(m.wireframeOnly());
            assertFalse(m.safeLabel().contains("secret"));
        }
        assertEquals("CAPTURE_FAILED", audits.get(0).get("capture_mode"));
        assertEquals(2, audits.get(0).get("wireframe_count"));

        UploadPackage nullMode = builder.build(snap, SCOPE, null, true, audits::add);
        assertEquals(CaptureMode.CAPTURE_FAILED, nullMode.captureMode());
    }

    @Test
    public void everyUploadAuditedWithoutRawText() {
        ScreenSnapshot snap = ScreenSnapshot.builder().foregroundPackage(APP).pageTitle("Inbox")
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application", FULL, false, 0))
                .addNode(btn("m", new UiRect(0, 0, 500, 200), "Hello from Alice"))
                .build();
        for (CaptureMode mode : CaptureMode.values()) {
            builder.build(snap, SCOPE, mode, true, audits::add);
        }
        assertEquals(CaptureMode.values().length, audits.size());
        for (Map<String, Object> line : audits) {
            assertEquals("ui.marks_upload", line.get("event"));
            assertEquals(snap.signature.hash, line.get("screen_sig"));
            assertEquals(APP, line.get("foreground_pkg"));
            for (String k : List.of("capture_mode", "mark_count", "wireframe_count", "secure_mask_count",
                    "ime_mask_count", "stripped_notifs", "uploaded_secure_pixel_bytes",
                    "excluded_off_viewport", "excluded_occluded")) {
                assertTrue(k, line.containsKey(k));
            }
            assertEquals(0, line.get("uploaded_secure_pixel_bytes"));
            assertFalse(String.valueOf(line).contains("Alice"));
        }
    }

    @Test(expected = NullPointerException.class)
    public void auditSinkRequired() {
        builder.build(ScreenSnapshot.builder().build(), null, CaptureMode.TIER_S_NO_F5, true, null);
    }
}
