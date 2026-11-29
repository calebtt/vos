package com.vos.actuator.flow;

import com.vos.actuator.ui.TaskScope;
import com.vos.actuator.ui.UiRect;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Window-owner attribution and overlay-occlusion checks (decision 32, §3.5.1, S-41 #114).
 *
 * <p>Every UI target (point or element bounds) is attributed to the topmost visible window covering
 * it. A window that cannot be attributed (missing/blank package or {@link WindowType#UNKNOWN})
 * counts as out of scope and is vetoed ({@code scope_violation}). An overlay or heads-up surface
 * owned by an out-of-scope package covering a target is likewise refused so clickjacking and
 * tap-redirection overlays cannot hijack agent actions.
 */
public final class WindowAttribution {
    public enum WindowType {
        APPLICATION,
        SYSTEM,
        INPUT_METHOD,
        ACCESSIBILITY_OVERLAY,
        SPLIT_SCREEN_DIVIDER,
        UNKNOWN
    }

    /** One visible window in the display's z-order stack (higher {@code layer} is on top). */
    public record WindowInfo(
            int windowId,
            String packageName,
            int layer,
            WindowType type,
            UiRect bounds,
            boolean secure,
            boolean focused) {
        public WindowInfo {
            type = type == null ? WindowType.UNKNOWN : type;
            bounds = bounds == null ? new UiRect(0, 0, 0, 0) : bounds;
            packageName = packageName == null ? "" : packageName.trim();
        }

        public boolean attributable() {
            return !packageName.isEmpty() && type != WindowType.UNKNOWN;
        }
    }

    public enum Status {
        /** Topmost covering window is attributable and within {@link TaskScope}. */
        ATTRIBUTED_IN_SCOPE,
        /** Topmost covering window is attributable but NOT in {@link TaskScope}. */
        OUT_OF_SCOPE,
        /** No covering window, or topmost covering window has blank package / UNKNOWN type. */
        UNATTRIBUTED,
        /** An out-of-scope or unattributable overlay occludes the target rect over the task window. */
        OVERLAY_OCCLUDED
    }

    /** Result of attributing a tap coordinate or element bounds against a window stack. */
    public record AttributionResult(
            Status status,
            WindowInfo ownerWindow,
            WindowInfo occludingWindow,
            String detail) {
        public boolean allowed() {
            return status == Status.ATTRIBUTED_IN_SCOPE;
        }
    }

    private final List<WindowInfo> topDownWindows;

    /** Constructs an immutable z-ordered window stack (sorted highest {@code layer} first). */
    public WindowAttribution(List<WindowInfo> windows) {
        List<WindowInfo> copy = new ArrayList<>(windows == null ? List.of() : windows);
        copy.sort(Comparator.comparingInt(WindowInfo::layer).reversed());
        this.topDownWindows = List.copyOf(copy);
    }

    /** Returns all windows ordered from topmost to bottommost. */
    public List<WindowInfo> windowsTopDown() {
        return topDownWindows;
    }

    /** Attributes a single tap coordinate {@code (x, y)} against {@code scope}. */
    public AttributionResult attributePoint(int x, int y, TaskScope scope) {
        for (WindowInfo w : topDownWindows) {
            if (w.bounds().contains(x, y)) {
                return evaluateOwner(w, null, scope);
            }
        }
        return new AttributionResult(Status.UNATTRIBUTED, null, null,
                "no visible window covers (" + x + "," + y + ")");
    }

    /**
     * Attributes an element's bounding rect against {@code scope}, checking both the center point's
     * topmost window AND whether any higher-layer out-of-scope or unattributable window overlaps
     * {@code targetBounds} (clickjacking / toast / heads-up occlusion guard).
     */
    public AttributionResult attributeRect(UiRect targetBounds, String expectedPkg, TaskScope scope) {
        Objects.requireNonNull(targetBounds, "targetBounds");
        if (targetBounds.isEmpty()) {
            return new AttributionResult(Status.UNATTRIBUTED, null, null, "empty target bounds");
        }
        int cx = targetBounds.centerX();
        int cy = targetBounds.centerY();

        WindowInfo centerOwner = null;
        for (WindowInfo w : topDownWindows) {
            if (w.bounds().contains(cx, cy)) {
                centerOwner = w;
                break;
            }
        }
        if (centerOwner == null) {
            return new AttributionResult(Status.UNATTRIBUTED, null, null,
                    "no visible window covers element center");
        }
        if (!centerOwner.attributable()) {
            return new AttributionResult(Status.UNATTRIBUTED, centerOwner, null,
                    "topmost window cannot be attributed (id=" + centerOwner.windowId() + ")");
        }

        // Check for any higher-layer window overlapping the target rect that is out of scope or unattributable.
        for (WindowInfo w : topDownWindows) {
            if (w.layer() <= centerOwner.layer()) {
                break;
            }
            if (!w.bounds().intersect(targetBounds).isEmpty()) {
                if (!w.attributable()) {
                    return new AttributionResult(Status.OVERLAY_OCCLUDED, centerOwner, w,
                            "unattributable overlay occludes target (id=" + w.windowId() + ")");
                }
                if (scope != null && !scope.allowsApp(w.packageName())) {
                    return new AttributionResult(Status.OVERLAY_OCCLUDED, centerOwner, w,
                            "out-of-scope overlay occludes target: " + w.packageName());
                }
            }
        }

        // If caller expected a specific task package and the topmost owner differs, treat as occlusion/mismatch.
        if (expectedPkg != null && !expectedPkg.isBlank() && !expectedPkg.equals(centerOwner.packageName())) {
            if (scope == null || !scope.allowsApp(centerOwner.packageName())) {
                return new AttributionResult(Status.OVERLAY_OCCLUDED, centerOwner, centerOwner,
                        "expected " + expectedPkg + " but topmost window is " + centerOwner.packageName());
            }
        }

        return evaluateOwner(centerOwner, null, scope);
    }

    private static AttributionResult evaluateOwner(WindowInfo owner, WindowInfo occluder, TaskScope scope) {
        if (!owner.attributable()) {
            return new AttributionResult(Status.UNATTRIBUTED, owner, occluder,
                    "window cannot be attributed (id=" + owner.windowId() + ")");
        }
        if (scope != null && !scope.allowsApp(owner.packageName())) {
            return new AttributionResult(Status.OUT_OF_SCOPE, owner, occluder,
                    "window owner outside task_scope: " + owner.packageName());
        }
        return new AttributionResult(Status.ATTRIBUTED_IN_SCOPE, owner, occluder,
                "attributed to " + owner.packageName());
    }
}
