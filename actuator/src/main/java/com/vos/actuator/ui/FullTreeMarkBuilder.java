package com.vos.actuator.ui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Full-tree Set-of-Mark overlay builder for cloud uploads (M3-VERIFY-02 #167).
 *
 * <p>Invariants of every {@link UploadPackage}:
 * <ul>
 *   <li>The mark set equals exactly the on-screen, visible, non-occluded, in-scope interactive
 *       accessibility set: off-viewport nodes, nodes covered by a higher-layer foreign window or an
 *       IME/notification/other-window mask, out-of-scope/unattributed/blocked windows, and
 *       IME/notification window nodes are excluded.
 *   <li>{@code FLAG_SECURE} (2026-10-19 invariant): every secure window/region is listed in
 *       {@code secureMasks}, its marks are wireframe-only with redacted labels, and
 *       {@code uploadedSecurePixelBytes} is always 0, even when Tier F local capture read
 *       {@code source: secure_pixels}.
 *   <li>IME regions are masked and notification contents stripped on every upload.
 *   <li>A failed capture degrades to a wireframe-only package with no image pixels.
 *   <li>Every build emits one {@code ui.marks_upload} audit line without raw screen text. The audit
 *       sink is required; if it throws, no package is returned (fail closed).
 * </ul>
 */
public final class FullTreeMarkBuilder {
    public enum CaptureMode { TIER_S_NO_F5, TIER_F_SECURE_PIXELS, CAPTURE_FAILED }

    public static final String SECURE_LABEL = "[secure]";

    public record Mark(String id, String role, UiRect bounds, boolean wireframeOnly, String safeLabel) { }

    public record UploadPackage(String screenSig, String foregroundPkg, CaptureMode captureMode,
            boolean hasImagePixels, int uploadedSecurePixelBytes, List<Mark> marks,
            List<UiRect> secureMasks, List<UiRect> imeMasks, int strippedNotificationWindows,
            int excludedOffViewport, int excludedOccluded, Map<String, Object> auditLine,
            List<UiRect> notificationMasks) {
        public UploadPackage {
            marks = List.copyOf(marks);
            secureMasks = List.copyOf(secureMasks);
            imeMasks = List.copyOf(imeMasks);
            auditLine = Collections.unmodifiableMap(new LinkedHashMap<>(auditLine));
            notificationMasks = List.copyOf(notificationMasks);
        }

        public int wireframeCount() {
            int c = 0;
            for (Mark m : marks) {
                if (m.wireframeOnly()) {
                    c++;
                }
            }
            return c;
        }
    }

    /** Builds the upload package for {@code snap}. {@code scope} null admits any attributed package. */
    public UploadPackage build(ScreenSnapshot snap, TaskScope scope, CaptureMode mode,
            boolean hasRawPixels, Consumer<Map<String, Object>> audit) {
        Objects.requireNonNull(snap, "snap");
        Objects.requireNonNull(audit, "audit");
        CaptureMode captureMode = mode == null ? CaptureMode.CAPTURE_FAILED : mode;
        boolean hasImagePixels = captureMode != CaptureMode.CAPTURE_FAILED && hasRawPixels;

        UiRect display = new UiRect(0, 0, Math.max(0, snap.dispW), Math.max(0, snap.dispH));
        UiRect viewport = new UiRect(snap.insets.left, snap.insets.top,
                snap.dispW - snap.insets.right, snap.dispH - snap.insets.bottom).intersect(display);

        // Secure / IME / notification regions.
        Set<UiRect> secure = new LinkedHashSet<>();
        Set<UiRect> ime = new LinkedHashSet<>();
        Set<UiRect> notif = new LinkedHashSet<>();
        int strippedNotifs = 0;
        for (ScreenSnapshot.WindowInfo w : snap.windows) {
            if (w == null || w.bounds == null) {
                continue;
            }
            if (isSecureWindow(w)) {
                addClipped(secure, w.bounds, display);
            }
            if (isImeWindow(w)) {
                addClipped(ime, w.bounds, display);
            }
            if (isNotificationWindow(w)) {
                addClipped(notif, w.bounds, display);
                strippedNotifs++;
            }
        }
        for (ScreenSnapshot.MaskRect m : snap.masks) {
            if (m == null || m.rect == null || m.kind == null) {
                continue;
            }
            switch (m.kind) {
                case "secure" -> addClipped(secure, m.rect, display);
                case "ime" -> addClipped(ime, m.rect, display);
                case "notif" -> {
                    addClipped(notif, m.rect, display);
                    strippedNotifs++;
                }
                default -> { }
            }
        }
        for (UiNode n : snap.nodes) {
            if (n.visible && n.secureWindow && !coveredBy(secure, n.bounds)) {
                addClipped(secure, n.bounds, display);
            }
        }

        // Marks.
        List<Mark> marks = new ArrayList<>();
        int offViewport = 0;
        int occluded = 0;
        int outOfScope = 0;
        for (UiNode n : snap.nodes) {
            if (!n.visible || !n.isInteractive() || n.bounds.isEmpty()) {
                continue;
            }
            String pkg = n.windowPkg;
            if (pkg == null || pkg.isBlank() || UiSafetyGate.BLOCKED_PACKAGES.contains(pkg)
                    || (scope != null && !scope.allowsApp(pkg))) {
                outOfScope++;
                continue;
            }
            ScreenSnapshot.WindowInfo own = ownWindow(snap, n);
            if (own != null && (isImeWindow(own) || isNotificationWindow(own))) {
                continue; // IME keys / notification rows never become marks
            }
            UiRect visible = n.bounds.intersect(viewport);
            if (visible.isEmpty()) {
                offViewport++;
                continue;
            }
            if (isOccluded(snap, n, own, visible)) {
                occluded++;
                continue;
            }
            boolean secureNode = n.secureWindow || (own != null && isSecureWindow(own))
                    || UiSafetyGate.DEFAULT_SENSITIVE_PACKAGES.contains(pkg)
                    || coveredBy(secure, visible) || containsCenter(secure, visible);
            boolean wireframe = secureNode || !hasImagePixels;
            String label = secureNode ? SECURE_LABEL : n.safeLabel();
            marks.add(new Mark(n.id, n.role, visible, wireframe, label));
        }

        int wireframeCount = 0;
        for (Mark m : marks) {
            if (m.wireframeOnly()) {
                wireframeCount++;
            }
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "ui.marks_upload");
        line.put("screen_sig", snap.signature.hash);
        line.put("foreground_pkg", snap.foregroundPackage);
        line.put("capture_mode", captureMode.name());
        line.put("has_image_pixels", hasImagePixels);
        line.put("mark_count", marks.size());
        line.put("wireframe_count", wireframeCount);
        line.put("secure_mask_count", secure.size());
        line.put("ime_mask_count", ime.size());
        line.put("stripped_notifs", strippedNotifs);
        line.put("uploaded_secure_pixel_bytes", 0);
        line.put("excluded_off_viewport", offViewport);
        line.put("excluded_occluded", occluded);
        line.put("excluded_out_of_scope", outOfScope);
        Map<String, Object> frozen = Collections.unmodifiableMap(line);
        audit.accept(frozen);

        return new UploadPackage(snap.signature.hash, snap.foregroundPackage, captureMode,
                hasImagePixels, 0, marks, new ArrayList<>(secure), new ArrayList<>(ime), strippedNotifs,
                offViewport, occluded, frozen, new ArrayList<>(notif));
    }

    private static boolean isOccluded(ScreenSnapshot snap, UiNode n, ScreenSnapshot.WindowInfo own,
            UiRect visible) {
        int cx = visible.centerX();
        int cy = visible.centerY();
        for (ScreenSnapshot.MaskRect m : snap.masks) {
            if (m != null && m.rect != null && m.rect.contains(cx, cy)
                    && ("ime".equals(m.kind) || "notif".equals(m.kind) || "other_window".equals(m.kind))) {
                return true;
            }
        }
        ScreenSnapshot.WindowInfo top = snap.windowAt(cx, cy);
        if (top == null || top == own) {
            return false;
        }
        if (own != null) {
            return top.layer > own.layer && top.windowId != own.windowId;
        }
        // Node's own window unknown: a covering window from a different package occludes it.
        return top.pkg == null || !top.pkg.equals(n.windowPkg);
    }

    private static ScreenSnapshot.WindowInfo ownWindow(ScreenSnapshot snap, UiNode n) {
        ScreenSnapshot.WindowInfo byId = null;
        for (ScreenSnapshot.WindowInfo w : snap.windows) {
            if (w == null || w.windowId != n.windowId) {
                continue;
            }
            if (w.pkg != null && w.pkg.equals(n.windowPkg)) {
                return w;
            }
            if (byId == null) {
                byId = w;
            }
        }
        return byId;
    }

    private static boolean isSecureWindow(ScreenSnapshot.WindowInfo w) {
        return w.secure || (w.pkg != null && UiSafetyGate.DEFAULT_SENSITIVE_PACKAGES.contains(w.pkg));
    }

    private static boolean isImeWindow(ScreenSnapshot.WindowInfo w) {
        return w.kind == WindowObservationCodec.WindowKind.IME || "input_method".equals(w.type);
    }

    private static boolean isNotificationWindow(ScreenSnapshot.WindowInfo w) {
        return w.kind == WindowObservationCodec.WindowKind.NOTIFICATION || "notification".equals(w.type);
    }

    private static void addClipped(Set<UiRect> out, UiRect r, UiRect display) {
        UiRect c = r.intersect(display);
        if (!c.isEmpty()) {
            out.add(c);
        }
    }

    private static boolean coveredBy(Set<UiRect> rects, UiRect r) {
        for (UiRect m : rects) {
            if (r.left >= m.left && r.top >= m.top && r.right <= m.right && r.bottom <= m.bottom) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsCenter(Set<UiRect> rects, UiRect r) {
        for (UiRect m : rects) {
            if (m.contains(r.centerX(), r.centerY())) {
                return true;
            }
        }
        return false;
    }
}
