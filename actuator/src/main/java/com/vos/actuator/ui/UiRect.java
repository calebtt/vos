package com.vos.actuator.ui;

/**
 * Immutable pixel rectangle in display-frame coordinates: {@code [left, right) x [top, bottom)}.
 * Pure JVM (no {@code android.graphics.Rect}) so the entire UI engine runs in CI without a device.
 */
public final class UiRect {
    public final int left;
    public final int top;
    public final int right;
    public final int bottom;

    public UiRect(int left, int top, int right, int bottom) {
        this.left = Math.min(left, right);
        this.top = Math.min(top, bottom);
        this.right = Math.max(left, right);
        this.bottom = Math.max(top, bottom);
    }

    public static UiRect xywh(int x, int y, int w, int h) {
        return new UiRect(x, y, x + Math.max(0, w), y + Math.max(0, h));
    }

    public int width() {
        return right - left;
    }

    public int height() {
        return bottom - top;
    }

    public long area() {
        return (long) width() * height();
    }

    public boolean isEmpty() {
        return width() <= 0 || height() <= 0;
    }

    public int centerX() {
        return left + width() / 2;
    }

    public int centerY() {
        return top + height() / 2;
    }

    /** Inclusive left/top, exclusive right/bottom (or exact point on single-px bounds). */
    public boolean contains(int x, int y) {
        return !isEmpty() && x >= left && x < right && y >= top && y < bottom;
    }

    public UiRect intersect(UiRect other) {
        int l = Math.max(left, other.left);
        int t = Math.max(top, other.top);
        int r = Math.min(right, other.right);
        int b = Math.min(bottom, other.bottom);
        if (r <= l || b <= t) {
            return new UiRect(0, 0, 0, 0);
        }
        return new UiRect(l, t, r, b);
    }

    /** Euclidean distance from (x, y) to the nearest point inside or on this rect (0 if inside). */
    public double distanceTo(int x, int y) {
        int dx = x < left ? left - x : (x >= right ? x - (right - 1) : 0);
        int dy = y < top ? top - y : (y >= bottom ? y - (bottom - 1) : 0);
        return Math.hypot(dx, dy);
    }

    /** Intersection-over-Union in [0, 1]. */
    public double iou(UiRect other) {
        UiRect inter = intersect(other);
        if (inter.isEmpty()) {
            return 0.0;
        }
        long interArea = inter.area();
        long union = area() + other.area() - interArea;
        return union <= 0 ? 0.0 : (double) interArea / union;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof UiRect r)) {
            return false;
        }
        return left == r.left && top == r.top && right == r.right && bottom == r.bottom;
    }

    @Override
    public int hashCode() {
        int h = left;
        h = 31 * h + top;
        h = 31 * h + right;
        h = 31 * h + bottom;
        return h;
    }

    @Override
    public String toString() {
        return "[" + left + "," + top + "," + right + "," + bottom + "]";
    }
}
