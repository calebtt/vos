package com.vos.actuator.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Exact coordinate transform, clickable-node snapping, and typed rejection engine
 * ({@code vos.img_xform/0}, TARGET-PLAN §3.13, decision 39, M3-COORD-01; full spec in
 * {@code research/app-use-workflow-2026-10-18.md} §5).
 *
 * <p>Every coordinate returned by a vision model passes through {@link #resolvePoint} or
 * {@link #resolveBox} before the actuator ever dispatches a gesture. Pure JVM, zero Android deps.
 */
public final class CoordTransform {
    public static final String SCHEMA = "vos.img_xform/0";
    /** Max image age before a coordinate action is rejected as {@code stale_image} (stall cap). */
    public static final long MAX_AGE_MS = 30_000L;
    /** Max snap distance from a point to a clickable node edge in dp. */
    public static final double SNAP_DISTANCE_DP = 8.0;
    /** Minimum box IoU for box-overlap snapping before falling back to edge distance. */
    public static final double BOX_SNAP_MIN_IOU = 0.5;
    /** Two candidates within this many display pixels of the same distance trigger ambiguous_snap. */
    public static final double AMBIGUOUS_EPSILON_PX = 4.0;

    public enum CoordMode { NORM1000, IMAGE_PX }
    public enum AxisOrder { XY, YX }

    public enum Reject {
        OFF_IMAGE("off_image"),
        OUT_OF_CROP("out_of_crop"),
        MASKED_REGION("masked_region"),
        SYSTEM_INSET("system_inset"),
        SCOPE_VIOLATION("scope_violation"),
        STALE_IMAGE("stale_image"),
        NO_ELEMENT("no_element"),
        AMBIGUOUS_SNAP("ambiguous_snap"),
        UNKNOWN_IMAGE("unknown_image");

        public final String wire;

        Reject(String wire) {
            this.wire = wire;
        }
    }

    public record Point(int x, int y) { }

    public record PointD(double u, double v) { }

    public record Padding(int left, int top, int right, int bottom) {
        public static final Padding ZERO = new Padding(0, 0, 0, 0);
    }

    /** Immutable {@code vos.img_xform/0} record attached to one image sent to a cloud model. */
    public static final class Record {
        public final String imageId;
        public final String imageSha256;
        public final String taskId;
        public final int step;
        public final long capturedUptimeMs;
        public final long treeGen;
        public final String screenSig;
        public final int natW;
        public final int natH;
        public final int rotation; // 0, 90, 180, 270
        public final int dispW;
        public final int dispH;
        public final int densityDpi;
        public final UiRect crop;
        public final double sx;
        public final double sy;
        public final Padding pad;
        public final int imgW;
        public final int imgH;
        public final ScreenSnapshot.Insets insets;
        public final List<ScreenSnapshot.MaskRect> masks;
        public final List<ScreenSnapshot.WindowInfo> windows;
        public final CoordMode coordMode;
        public final AxisOrder axisOrder;

        private Record(Builder b) {
            this.imageId = b.imageId;
            this.imageSha256 = b.imageSha256 == null ? "" : b.imageSha256;
            this.taskId = b.taskId == null ? "" : b.taskId;
            this.step = b.step;
            this.capturedUptimeMs = b.capturedUptimeMs;
            this.treeGen = b.treeGen;
            this.screenSig = b.screenSig == null ? "" : b.screenSig;
            this.natW = b.natW;
            this.natH = b.natH;
            this.rotation = b.rotation;
            this.dispW = b.dispW;
            this.dispH = b.dispH;
            this.densityDpi = b.densityDpi;
            this.crop = b.crop;
            this.sx = b.sx;
            this.sy = b.sy;
            this.pad = b.pad == null ? Padding.ZERO : b.pad;
            this.imgW = b.imgW;
            this.imgH = b.imgH;
            this.insets = b.insets == null ? ScreenSnapshot.Insets.ZERO : b.insets;
            this.masks = List.copyOf(b.masks);
            this.windows = List.copyOf(b.windows);
            this.coordMode = b.coordMode;
            this.axisOrder = b.axisOrder;
        }

        public double snapDistancePx() {
            return SNAP_DISTANCE_DP * (densityDpi / 160.0);
        }

        public static Builder builder(String imageId) {
            return new Builder(imageId);
        }

        public static final class Builder {
            private final String imageId;
            private String imageSha256 = "";
            private String taskId = "";
            private int step;
            private long capturedUptimeMs;
            private long treeGen = 1;
            private String screenSig = "";
            private int natW = 1080;
            private int natH = 2400;
            private int rotation = 0;
            private int dispW = 1080;
            private int dispH = 2400;
            private int densityDpi = 420;
            private UiRect crop = new UiRect(0, 0, 1080, 2400);
            private double sx = 450.0 / 1080.0;
            private double sy = 1000.0 / 2400.0;
            private Padding pad = Padding.ZERO;
            private int imgW = 450;
            private int imgH = 1000;
            private ScreenSnapshot.Insets insets = ScreenSnapshot.Insets.ZERO;
            private final List<ScreenSnapshot.MaskRect> masks = new ArrayList<>();
            private final List<ScreenSnapshot.WindowInfo> windows = new ArrayList<>();
            private CoordMode coordMode = CoordMode.NORM1000;
            private AxisOrder axisOrder = AxisOrder.XY;

            Builder(String imageId) {
                this.imageId = imageId;
            }

            public Builder imageSha256(String v) { this.imageSha256 = v; return this; }
            public Builder taskId(String v) { this.taskId = v; return this; }
            public Builder step(int v) { this.step = v; return this; }
            public Builder capturedUptimeMs(long v) { this.capturedUptimeMs = v; return this; }
            public Builder treeGen(long v) { this.treeGen = v; return this; }
            public Builder screenSig(String v) { this.screenSig = v; return this; }
            public Builder naturalSize(int w, int h) { this.natW = w; this.natH = h; return this; }
            public Builder rotation(int r) { this.rotation = r; return this; }
            public Builder displaySize(int w, int h) { this.dispW = w; this.dispH = h; return this; }
            public Builder densityDpi(int dpi) { this.densityDpi = dpi; return this; }
            public Builder crop(UiRect c) { this.crop = c; return this; }
            public Builder scale(double sx, double sy) { this.sx = sx; this.sy = sy; return this; }
            public Builder pad(Padding p) { this.pad = p; return this; }
            public Builder imageSize(int w, int h) { this.imgW = w; this.imgH = h; return this; }
            public Builder insets(ScreenSnapshot.Insets in) { this.insets = in; return this; }
            public Builder addMask(ScreenSnapshot.MaskRect m) { this.masks.add(m); return this; }
            public Builder addWindow(ScreenSnapshot.WindowInfo w) { this.windows.add(w); return this; }
            public Builder coordMode(CoordMode m) { this.coordMode = m; return this; }
            public Builder axisOrder(AxisOrder a) { this.axisOrder = a; return this; }

            public Record build() {
                return new Record(this);
            }
        }
    }

    /** Result of inverting + validating + snapping a model coordinate action. */
    public static final class Resolution {
        public final boolean ok;
        public final Reject reject;
        public final String detail;
        public final Point displayPoint;
        public final Point naturalPoint;
        /** Snapped interactive node, or null for a raw tap in TREE_PARTIAL / TREE_BLIND. */
        public final UiNode snappedNode;
        public final boolean rawTap;

        private Resolution(boolean ok, Reject reject, String detail, Point displayPoint,
                Point naturalPoint, UiNode snappedNode, boolean rawTap) {
            this.ok = ok;
            this.reject = reject;
            this.detail = detail;
            this.displayPoint = displayPoint;
            this.naturalPoint = naturalPoint;
            this.snappedNode = snappedNode;
            this.rawTap = rawTap;
        }

        static Resolution ok(Point disp, Point nat, UiNode snapped, boolean rawTap) {
            return new Resolution(true, null, "ok", disp, nat, snapped, rawTap);
        }

        static Resolution reject(Reject r, String detail) {
            return new Resolution(false, r, detail, null, null, null, false);
        }
    }

    /** Forward projection: display px → image px (for drawing marks and property tests). */
    public static PointD forward(Record rec, double dispX, double dispY) {
        double u = (dispX - rec.crop.left) * rec.sx + rec.pad.left;
        double v = (dispY - rec.crop.top) * rec.sy + rec.pad.top;
        return new PointD(u, v);
    }

    /** Display frame → natural panel frame (W = natW, H = natH). */
    public static Point displayToNatural(int rotation, int natW, int natH, int dispX, int dispY) {
        return switch (rotation) {
            case 0 -> new Point(dispX, dispY);
            case 90 -> new Point(natW - dispY, dispX);
            case 180 -> new Point(natW - dispX, natH - dispY);
            case 270 -> new Point(dispY, natH - dispX);
            default -> throw new IllegalArgumentException("unsupported rotation: " + rotation);
        };
    }

    /** Natural panel frame → display frame (exact inverse of {@link #displayToNatural}). */
    public static Point naturalToDisplay(int rotation, int natW, int natH, int natX, int natY) {
        return switch (rotation) {
            case 0 -> new Point(natX, natY);
            case 90 -> new Point(natY, natW - natX);
            case 180 -> new Point(natW - natX, natH - natY);
            case 270 -> new Point(natH - natY, natX);
            default -> throw new IllegalArgumentException("unsupported rotation: " + rotation);
        };
    }

    /**
     * Resolves a single model point against the task's issued images, live snapshot, scope, and
     * region trust verdict.
     */
    public static Resolution resolvePoint(Map<String, Record> issuedImages, String latestImageId,
            String imageId, double rawA, double rawB, ScreenSnapshot live, long nowUptimeMs,
            Set<String> scopePackages, ScreenSnapshot.TreeTrust regionTrust) {
        Record rec = lookupAndCheckFresh(issuedImages, latestImageId, imageId, live, nowUptimeMs);
        if (rec == null) {
            Reject r = (issuedImages != null && issuedImages.containsKey(imageId))
                    ? Reject.STALE_IMAGE : Reject.UNKNOWN_IMAGE;
            return Resolution.reject(r, r == Reject.UNKNOWN_IMAGE ? "unknown image_id" : "stale image_id");
        }
        Point disp = invertOne(rec, rawA, rawB);
        if (disp == null) {
            return classifyImageBoundsError(rec, rawA, rawB);
        }
        return validateAndSnap(rec, disp, null, live, scopePackages, regionTrust);
    }

    /**
     * Resolves a model bounding box {@code [a1, b1, a2, b2]} (in {@code xy} or Gemini {@code yx}
     * order, corners sorted if reversed), using box center + IoU snapping.
     */
    public static Resolution resolveBox(Map<String, Record> issuedImages, String latestImageId,
            String imageId, double a1, double b1, double a2, double b2, ScreenSnapshot live,
            long nowUptimeMs, Set<String> scopePackages, ScreenSnapshot.TreeTrust regionTrust) {
        Record rec = lookupAndCheckFresh(issuedImages, latestImageId, imageId, live, nowUptimeMs);
        if (rec == null) {
            Reject r = (issuedImages != null && issuedImages.containsKey(imageId))
                    ? Reject.STALE_IMAGE : Reject.UNKNOWN_IMAGE;
            return Resolution.reject(r, r == Reject.UNKNOWN_IMAGE ? "unknown image_id" : "stale image_id");
        }
        Point p1 = invertOne(rec, a1, b1);
        if (p1 == null) {
            return classifyImageBoundsError(rec, a1, b1);
        }
        Point p2 = invertOne(rec, a2, b2);
        if (p2 == null) {
            return classifyImageBoundsError(rec, a2, b2);
        }
        UiRect box = new UiRect(p1.x(), p1.y(), p2.x(), p2.y());
        Point center = new Point((box.left + box.right) / 2, (box.top + box.bottom) / 2);
        return validateAndSnap(rec, center, box, live, scopePackages, regionTrust);
    }

    private static Record lookupAndCheckFresh(Map<String, Record> issuedImages, String latestImageId,
            String imageId, ScreenSnapshot live, long nowUptimeMs) {
        if (issuedImages == null || imageId == null || !issuedImages.containsKey(imageId)) {
            return null;
        }
        Record rec = issuedImages.get(imageId);
        if (latestImageId != null && !imageId.equals(latestImageId)) {
            return null;
        }
        if (nowUptimeMs - rec.capturedUptimeMs > MAX_AGE_MS) {
            return null;
        }
        if (live != null) {
            if (live.treeGen != rec.treeGen) {
                return null;
            }
            if (!rec.screenSig.isEmpty() && !rec.screenSig.equals(live.signature.hash)) {
                return null;
            }
        }
        return rec;
    }

    /** Inverts raw model coordinates to clamped display pixels, or returns null on bounds/pad error. */
    static Point invertOne(Record rec, double rawA, double rawB) {
        double x = rec.axisOrder == AxisOrder.YX ? rawB : rawA;
        double y = rec.axisOrder == AxisOrder.YX ? rawA : rawB;
        double u;
        double v;
        if (rec.coordMode == CoordMode.NORM1000) {
            if (x < 0.0 || x > 1000.0 || y < 0.0 || y > 1000.0) {
                return null;
            }
            u = (x / 1000.0) * rec.imgW;
            v = (y / 1000.0) * rec.imgH;
        } else {
            u = x;
            v = y;
        }
        if (u < 0.0 || u > rec.imgW || v < 0.0 || v > rec.imgH) {
            return null;
        }
        if (u < rec.pad.left || u > rec.imgW - rec.pad.right
                || v < rec.pad.top || v > rec.imgH - rec.pad.bottom) {
            return null;
        }
        double dx = rec.crop.left + (u - rec.pad.left) / rec.sx;
        double dy = rec.crop.top + (v - rec.pad.top) / rec.sy;
        int ix = (int) Math.round(clamp(dx, rec.crop.left, rec.crop.right - 1));
        int iy = (int) Math.round(clamp(dy, rec.crop.top, rec.crop.bottom - 1));
        return new Point(ix, iy);
    }

    private static Resolution classifyImageBoundsError(Record rec, double rawA, double rawB) {
        double x = rec.axisOrder == AxisOrder.YX ? rawB : rawA;
        double y = rec.axisOrder == AxisOrder.YX ? rawA : rawB;
        if (rec.coordMode == CoordMode.NORM1000 && (x < 0.0 || x > 1000.0 || y < 0.0 || y > 1000.0)) {
            return Resolution.reject(Reject.OFF_IMAGE, "normalized coordinate outside [0, 1000]");
        }
        double u = rec.coordMode == CoordMode.NORM1000 ? (x / 1000.0) * rec.imgW : x;
        double v = rec.coordMode == CoordMode.NORM1000 ? (y / 1000.0) * rec.imgH : y;
        if (u < 0.0 || u > rec.imgW || v < 0.0 || v > rec.imgH) {
            return Resolution.reject(Reject.OFF_IMAGE, "coordinate outside image bounds");
        }
        return Resolution.reject(Reject.OUT_OF_CROP, "coordinate inside letterbox padding");
    }

    private static Resolution validateAndSnap(Record rec, Point disp, UiRect box,
            ScreenSnapshot live, Set<String> scopePackages, ScreenSnapshot.TreeTrust regionTrust) {
        // 1. System insets check.
        if (rec.insets.contains(disp.x(), disp.y(), rec.dispW, rec.dispH)) {
            return Resolution.reject(Reject.SYSTEM_INSET, "point lies inside status/nav inset");
        }
        // 2. Masked regions check (IME, notifications, other windows, secure).
        for (ScreenSnapshot.MaskRect m : rec.masks) {
            if (m.rect.contains(disp.x(), disp.y())) {
                return Resolution.reject(Reject.MASKED_REGION, "point lies in masked region: " + m.kind);
            }
        }
        // 3. Window-owner scope check (captured map AND live snapshot if provided).
        ScreenSnapshot.WindowInfo capWin = topmostWindow(rec.windows, disp.x(), disp.y());
        if (!windowInScope(capWin, scopePackages)) {
            return Resolution.reject(Reject.SCOPE_VIOLATION, "window outside task_scope or unattributed");
        }
        if (live != null && !live.windows.isEmpty()) {
            ScreenSnapshot.WindowInfo liveWin = live.windowAt(disp.x(), disp.y());
            if (!windowInScope(liveWin, scopePackages)) {
                return Resolution.reject(Reject.SCOPE_VIOLATION, "live window outside task_scope or unattributed");
            }
        }

        // 4. Clickable-node snapping (if live tree nodes exist).
        if (live == null || live.nodes.isEmpty()) {
            Point nat = displayToNatural(rec.rotation, rec.natW, rec.natH, disp.x(), disp.y());
            return Resolution.ok(disp, nat, null, true);
        }

        List<UiNode> visibleEnabled = new ArrayList<>();
        List<UiNode> clickable = new ArrayList<>();
        String winPkg = capWin != null ? capWin.pkg : live.foregroundPackage;
        for (UiNode n : live.nodes) {
            if (!n.visible || !n.enabled || n.bounds.isEmpty()) {
                continue;
            }
            if (winPkg != null && !winPkg.isEmpty() && n.windowPkg != null
                    && !n.windowPkg.isEmpty() && !winPkg.equals(n.windowPkg)) {
                continue;
            }
            visibleEnabled.add(n);
            if (n.isInteractive()) {
                clickable.add(n);
            }
        }

        // Rule 1: smallest-area clickable node containing the point.
        UiNode insideClick = smallestContaining(clickable, disp.x(), disp.y());
        if (insideClick != null) {
            Point tap = nudgeInside(disp, insideClick.bounds);
            return finishSnap(rec, tap, insideClick);
        }

        // Rule 2: inside a non-clickable node → walk up to nearest clickable ancestor containing point.
        UiNode insideAny = smallestContaining(visibleEnabled, disp.x(), disp.y());
        if (insideAny != null) {
            UiNode cur = live.nodeById(insideAny.parentId);
            while (cur != null) {
                if (cur.visible && cur.enabled && cur.isInteractive() && cur.bounds.contains(disp.x(), disp.y())) {
                    Point tap = nudgeInside(disp, cur.bounds);
                    return finishSnap(rec, tap, cur);
                }
                cur = live.nodeById(cur.parentId);
            }
        }

        // Rule 3a (box mode): highest IoU >= 0.5 clickable node.
        if (box != null) {
            UiNode bestIouNode = null;
            double bestIou = 0.0;
            for (UiNode c : clickable) {
                double iou = box.iou(c.bounds);
                if (iou >= BOX_SNAP_MIN_IOU && iou > bestIou) {
                    bestIou = iou;
                    bestIouNode = c;
                }
            }
            if (bestIouNode != null) {
                Point tap = visibleCenter(bestIouNode.bounds, rec);
                return finishSnap(rec, tap, bestIouNode);
            }
        }

        // Rule 3b: nearest clickable node within 8 dp (reject if two candidates tie within 4 px).
        double maxDist = rec.snapDistancePx();
        UiNode best = null;
        double bestDist = Double.MAX_VALUE;
        double secondDist = Double.MAX_VALUE;
        for (UiNode c : clickable) {
            double d = c.bounds.distanceTo(disp.x(), disp.y());
            if (d <= maxDist) {
                if (d < bestDist) {
                    secondDist = bestDist;
                    bestDist = d;
                    best = c;
                } else if (d < secondDist) {
                    secondDist = d;
                }
            }
        }
        if (best != null) {
            if (secondDist - bestDist < AMBIGUOUS_EPSILON_PX) {
                return Resolution.reject(Reject.AMBIGUOUS_SNAP, "two clickable candidates within 4 px");
            }
            Point tap = visibleCenter(best.bounds, rec);
            return finishSnap(rec, tap, best);
        }

        // Rule 4: nothing within 8 dp → raw tap only in TREE_BLIND/TREE_PARTIAL, reject in TREE_OK.
        if (regionTrust == ScreenSnapshot.TreeTrust.TREE_OK) {
            return Resolution.reject(Reject.NO_ELEMENT, "no clickable element within 8 dp in TREE_OK region");
        }
        Point nat = displayToNatural(rec.rotation, rec.natW, rec.natH, disp.x(), disp.y());
        return Resolution.ok(disp, nat, null, true);
    }

    private static Resolution finishSnap(Record rec, Point tap, UiNode node) {
        Point nat = displayToNatural(rec.rotation, rec.natW, rec.natH, tap.x(), tap.y());
        return Resolution.ok(tap, nat, node, false);
    }

    private static UiNode smallestContaining(List<UiNode> nodes, int x, int y) {
        UiNode best = null;
        for (UiNode n : nodes) {
            if (n.bounds.contains(x, y)) {
                if (best == null || n.bounds.area() < best.bounds.area()) {
                    best = n;
                }
            }
        }
        return best;
    }

    private static Point nudgeInside(Point p, UiRect bounds) {
        if (bounds.width() <= 4 || bounds.height() <= 4) {
            return p;
        }
        int x = Math.max(bounds.left + 2, Math.min(bounds.right - 3, p.x()));
        int y = Math.max(bounds.top + 2, Math.min(bounds.bottom - 3, p.y()));
        return new Point(x, y);
    }

    private static Point visibleCenter(UiRect bounds, Record rec) {
        UiRect safe = new UiRect(rec.insets.left, rec.insets.top,
                rec.dispW - rec.insets.right, rec.dispH - rec.insets.bottom);
        UiRect vis = bounds.intersect(safe);
        UiRect use = vis.isEmpty() ? bounds : vis;
        return new Point(use.centerX(), use.centerY());
    }

    private static ScreenSnapshot.WindowInfo topmostWindow(List<ScreenSnapshot.WindowInfo> windows, int x, int y) {
        ScreenSnapshot.WindowInfo best = null;
        for (ScreenSnapshot.WindowInfo w : windows) {
            if (w.bounds.contains(x, y) && (best == null || w.layer >= best.layer)) {
                best = w;
            }
        }
        return best;
    }

    private static boolean windowInScope(ScreenSnapshot.WindowInfo win, Set<String> scopePackages) {
        if (scopePackages == null || scopePackages.isEmpty()) {
            return win == null || (win.pkg != null && !win.pkg.isBlank());
        }
        if (win == null) {
            return true; // no window map supplied in pure math tests
        }
        if (win.pkg == null || win.pkg.isBlank()) {
            return false; // unattributed window is always out of scope (decision 32)
        }
        return scopePackages.contains(win.pkg);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private CoordTransform() {
    }
}
