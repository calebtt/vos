package com.vos.actuator.ui;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Displacement-sign verifier for content-intent scrolls and map pans (M3-SCROLL-01, #169; §3.5.1
 * scroll direction convention). Pure JVM: no Android imports and no external dependencies.
 *
 * <p>After a {@link UiAction.Kind#SCROLL} step, stable anchor nodes are matched between the before
 * and after {@link ScreenSnapshot}s and the median movement of their exact bounding-box centers is
 * compared with the content movement the scroll intent implies:
 *
 * <table>
 *   <caption>Expected content movement</caption>
 *   <tr><th>Toward</th><th>Normal</th><th>Flipped ({@code reverseLayout} / RTL)</th></tr>
 *   <tr><td>{@code END}</td><td>up ({@code dy < -minPx})</td><td>down ({@code dy > minPx})</td></tr>
 *   <tr><td>{@code START}</td><td>down ({@code dy > minPx})</td><td>up ({@code dy < -minPx})</td></tr>
 *   <tr><td>{@code NEXT}</td><td>left ({@code dx < -minPx})</td><td>right ({@code dx > minPx})</td></tr>
 *   <tr><td>{@code PREV}</td><td>right ({@code dx > minPx})</td><td>left ({@code dx < -minPx})</td></tr>
 * </table>
 *
 * <p>Anchor matching never trusts recycled list rows: a node is an anchor only when its key is unique
 * in <em>both</em> snapshots. Keys are tried in order: {@code resourceId}, then
 * ({@code role}, {@code text}), then ({@code role}, {@code contentDesc}). Invisible nodes, nodes with
 * empty bounds, and scrollable containers (which do not move with their content) are ignored. When
 * two different keys would bind the same after-node, both matches are dropped.
 *
 * <p>A scroll that moves a whole page with no overlap leaves no shared anchors and yields
 * {@link Status#INSUFFICIENT_ANCHORS}; callers then fall back to the screen-diff oracle.
 */
public final class ScrollDisplacementVerifier {
    /** Default movement threshold in display pixels; jitter at or below it counts as no movement. */
    public static final double DEFAULT_MIN_PX = 8.0;
    /** Default minimum number of matched anchors needed for a verdict. */
    public static final int DEFAULT_MIN_ANCHORS = 2;

    public enum Status { VERIFIED_DISPLACEMENT, NO_MOVEMENT, WRONG_DIRECTION, INSUFFICIENT_ANCHORS }

    /**
     * Immutable verdict. Medians are 0.0 (never NaN) when no anchors matched.
     *
     * @param status the verdict
     * @param matchedAnchors number of unique anchors matched between the snapshots
     * @param medianDx median horizontal center movement in px (after − before; + is right)
     * @param medianDy median vertical center movement in px (after − before; + is down)
     * @param reason short human-readable explanation for audit lines
     */
    public record Result(Status status, int matchedAnchors, double medianDx, double medianDy, String reason) {
        public Result {
            Objects.requireNonNull(status, "status");
            matchedAnchors = Math.max(0, matchedAnchors);
            medianDx = Double.isFinite(medianDx) ? medianDx : 0.0;
            medianDy = Double.isFinite(medianDy) ? medianDy : 0.0;
            reason = reason == null ? "" : reason;
        }

        public boolean verified() {
            return status == Status.VERIFIED_DISPLACEMENT;
        }
    }

    private final double minPx;
    private final int minAnchors;

    public ScrollDisplacementVerifier() {
        this(DEFAULT_MIN_PX, DEFAULT_MIN_ANCHORS);
    }

    public ScrollDisplacementVerifier(double minPx, int minAnchors) {
        if (!Double.isFinite(minPx) || minPx < 0) {
            throw new IllegalArgumentException("minPx must be finite and >= 0: " + minPx);
        }
        if (minAnchors < 1) {
            throw new IllegalArgumentException("minAnchors must be >= 1: " + minAnchors);
        }
        this.minPx = minPx;
        this.minAnchors = minAnchors;
    }

    public double minPx() {
        return minPx;
    }

    public int minAnchors() {
        return minAnchors;
    }

    // --- Scroll -------------------------------------------------------------------------------

    /**
     * Verifies a {@link UiAction.Kind#SCROLL} action, reading {@code rtl} / {@code reverseLayout}
     * from the target container in {@code before} exactly as {@code UiLoopController} does when it
     * maps the intent to a swipe (no container: LTR, normal layout).
     */
    public Result verify(ScreenSnapshot before, ScreenSnapshot after, UiAction action) {
        if (action == null || action.kind != UiAction.Kind.SCROLL || action.scrollToward == null) {
            throw new IllegalArgumentException("not a content-intent scroll action");
        }
        UiNode container = before == null ? null : before.nodeById(action.elementId);
        boolean rtl = container != null && container.rtl;
        boolean rev = container != null && container.reverseLayout;
        return verifyScroll(before, after, action.scrollToward, rtl, rev);
    }

    /**
     * Verifies that content moved in the direction a content-intent scroll implies.
     *
     * @param rtl the horizontal container lays out right-to-left (affects NEXT / PREV)
     * @param reverseLayout the vertical container is reverse-laid-out (affects END / START)
     */
    public Result verifyScroll(ScreenSnapshot before, ScreenSnapshot after, UiAction.ScrollToward toward,
            boolean rtl, boolean reverseLayout) {
        Objects.requireNonNull(toward, "toward");
        Displacement d = measure(before, after);
        if (d.reason != null) {
            return new Result(Status.INSUFFICIENT_ANCHORS, d.matched, d.mdx, d.mdy, d.reason);
        }
        boolean vertical = toward == UiAction.ScrollToward.END || toward == UiAction.ScrollToward.START;
        // Expected sign of content movement along the scroll axis, before any flip.
        int sign = switch (toward) {
            case END -> -1;   // items move up
            case START -> 1;  // items move down
            case NEXT -> -1;  // items move left
            case PREV -> 1;   // items move right
        };
        boolean flipped = vertical ? reverseLayout : rtl;
        if (flipped) {
            sign = -sign;
        }
        double along = vertical ? d.mdy : d.mdx;
        String axis = vertical ? "dy" : "dx";
        String expect = vertical ? (sign < 0 ? "up" : "down") : (sign < 0 ? "left" : "right");
        String ctx = toward + (vertical ? (reverseLayout ? " reverseLayout" : "") : (rtl ? " rtl" : " ltr"));
        if (Math.abs(along) <= minPx) {
            return new Result(Status.NO_MOVEMENT, d.matched, d.mdx, d.mdy,
                    ctx + ": median " + axis + "=" + fmt(along) + " within ±" + fmt(minPx) + "px");
        }
        if (Math.signum(along) == sign) {
            return new Result(Status.VERIFIED_DISPLACEMENT, d.matched, d.mdx, d.mdy,
                    ctx + ": content moved " + expect + " (median " + axis + "=" + fmt(along) + ")");
        }
        return new Result(Status.WRONG_DIRECTION, d.matched, d.mdx, d.mdy,
                ctx + ": expected content to move " + expect + " but median " + axis + "=" + fmt(along));
    }

    // --- Pan ----------------------------------------------------------------------------------

    /**
     * Verifies a map pan given as a {@link UiAction.PanReveal}: revealing north moves content down,
     * south moves it up, east moves it left, west moves it right.
     */
    public Result verifyPan(ScreenSnapshot before, ScreenSnapshot after, UiAction.PanReveal reveal) {
        Objects.requireNonNull(reveal, "reveal");
        return switch (reveal) {
            case N -> verifyPan(before, after, 0, 1);
            case S -> verifyPan(before, after, 0, -1);
            case E -> verifyPan(before, after, -1, 0);
            case W -> verifyPan(before, after, 1, 0);
        };
    }

    /**
     * Verifies a 2D pan: the median anchor movement must project positively (beyond {@code minPx})
     * onto the intended content displacement {@code (intentDx, intentDy)}, and must not be inverted
     * on any axis the intent moves along.
     *
     * @throws IllegalArgumentException if the intent vector is zero
     */
    public Result verifyPan(ScreenSnapshot before, ScreenSnapshot after, int intentDx, int intentDy) {
        // long/double math: no overflow for Integer.MIN_VALUE components.
        double ix = intentDx;
        double iy = intentDy;
        double norm = Math.hypot(ix, iy);
        if (!(norm > 0)) {
            throw new IllegalArgumentException("pan intent must be a non-zero vector");
        }
        Displacement d = measure(before, after);
        if (d.reason != null) {
            return new Result(Status.INSUFFICIENT_ANCHORS, d.matched, d.mdx, d.mdy, d.reason);
        }
        String ctx = "pan intent (" + intentDx + "," + intentDy + ")";
        double moved = Math.hypot(d.mdx, d.mdy);
        if (moved <= minPx) {
            return new Result(Status.NO_MOVEMENT, d.matched, d.mdx, d.mdy,
                    ctx + ": median movement " + fmt(moved) + " within " + fmt(minPx) + "px");
        }
        double along = (d.mdx * ix + d.mdy * iy) / norm;
        boolean invertedX = intentDx != 0 && Math.signum(d.mdx) == -Math.signum(ix) && Math.abs(d.mdx) > minPx;
        boolean invertedY = intentDy != 0 && Math.signum(d.mdy) == -Math.signum(iy) && Math.abs(d.mdy) > minPx;
        String vec = "(" + fmt(d.mdx) + "," + fmt(d.mdy) + ")";
        if (along > minPx && !invertedX && !invertedY) {
            return new Result(Status.VERIFIED_DISPLACEMENT, d.matched, d.mdx, d.mdy,
                    ctx + ": content moved " + vec + ", projection " + fmt(along));
        }
        String why = along <= -minPx ? "inverted" : (invertedX || invertedY ? "axis inverted" : "off-axis");
        return new Result(Status.WRONG_DIRECTION, d.matched, d.mdx, d.mdy,
                ctx + ": content moved " + vec + " (" + why + ", projection " + fmt(along) + ")");
    }

    // --- Anchor matching ----------------------------------------------------------------------

    private static final class Displacement {
        final int matched;
        final double mdx;
        final double mdy;
        /** Non-null when there is no verdict (null snapshot or too few anchors). */
        final String reason;

        Displacement(int matched, double mdx, double mdy, String reason) {
            this.matched = matched;
            this.mdx = mdx;
            this.mdy = mdy;
            this.reason = reason;
        }
    }

    private Displacement measure(ScreenSnapshot before, ScreenSnapshot after) {
        if (before == null || after == null) {
            return new Displacement(0, 0, 0, (before == null ? "before" : "after") + " snapshot missing");
        }
        List<UiNode[]> pairs = matchAnchors(before, after);
        if (pairs.size() < minAnchors) {
            return new Displacement(pairs.size(), 0, 0,
                    "matched " + pairs.size() + " unique anchor(s); need " + minAnchors);
        }
        double[] dxs = new double[pairs.size()];
        double[] dys = new double[pairs.size()];
        for (int i = 0; i < pairs.size(); i++) {
            UiRect a = pairs.get(i)[0].bounds;
            UiRect b = pairs.get(i)[1].bounds;
            dxs[i] = centerX(b) - centerX(a);
            dys[i] = centerY(b) - centerY(a);
        }
        return new Displacement(pairs.size(), median(dxs), median(dys), null);
    }

    /** Pairs {@code [beforeNode, afterNode]} of anchors unique in both snapshots. */
    static List<UiNode[]> matchAnchors(ScreenSnapshot before, ScreenSnapshot after) {
        List<UiNode> bNodes = eligible(before);
        List<UiNode> aNodes = eligible(after);
        Map<String, Integer> bCounts = keyCounts(bNodes);
        Map<String, Integer> aCounts = keyCounts(aNodes);
        Map<String, UiNode> aByKey = new HashMap<>();
        for (UiNode n : aNodes) {
            for (String k : keys(n)) {
                if (k != null && aCounts.getOrDefault(k, 0) == 1) {
                    aByKey.put(k, n);
                }
            }
        }
        List<UiNode[]> pairs = new ArrayList<>();
        Map<UiNode, Integer> afterUse = new IdentityHashMap<>();
        for (UiNode n : bNodes) {
            for (String k : keys(n)) {
                if (k == null || bCounts.getOrDefault(k, 0) != 1 || aCounts.getOrDefault(k, 0) != 1) {
                    continue;
                }
                UiNode m = aByKey.get(k);
                if (m != null) {
                    pairs.add(new UiNode[] {n, m});
                    afterUse.merge(m, 1, Integer::sum);
                }
                break; // first unique key decides; never fall through to a weaker key
            }
        }
        pairs.removeIf(p -> afterUse.get(p[1]) > 1);
        return pairs;
    }

    private static List<UiNode> eligible(ScreenSnapshot s) {
        List<UiNode> out = new ArrayList<>();
        for (UiNode n : s.nodes) {
            if (n != null && n.visible && !n.scrollable && n.bounds != null && !n.bounds.isEmpty()) {
                out.add(n);
            }
        }
        return out;
    }

    private static Map<String, Integer> keyCounts(List<UiNode> nodes) {
        Map<String, Integer> counts = new HashMap<>();
        for (UiNode n : nodes) {
            for (String k : keys(n)) {
                if (k != null) {
                    counts.merge(k, 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    /** Candidate keys in priority order; null entries for absent attributes. */
    private static String[] keys(UiNode n) {
        String rid = n.resourceId.isBlank() ? null : "rid\u0000" + n.resourceId;
        String txt = n.text.isBlank() ? null : "txt\u0000" + n.role + "\u0000" + n.text.trim();
        String cd = n.contentDesc.isBlank() ? null : "cd\u0000" + n.role + "\u0000" + n.contentDesc.trim();
        return new String[] {rid, txt, cd};
    }

    private static double centerX(UiRect r) {
        return ((double) r.left + (double) r.right) / 2.0;
    }

    private static double centerY(UiRect r) {
        return ((double) r.top + (double) r.bottom) / 2.0;
    }

    static double median(double[] v) {
        if (v.length == 0) {
            return 0.0;
        }
        double[] s = v.clone();
        Arrays.sort(s);
        int mid = s.length / 2;
        return (s.length % 2 == 1) ? s[mid] : (s[mid - 1] + s[mid]) / 2.0;
    }

    private static String fmt(double v) {
        return (v == Math.rint(v) && Math.abs(v) < 1e15) ? Long.toString((long) v) : String.format(Locale.ROOT, "%.1f", v);
    }
}
