package com.vos.actuator.vision;

import com.vos.actuator.ui.ScreenSnapshot;
import com.vos.actuator.ui.UiNode;
import com.vos.actuator.ui.UiRect;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Accessibility tree blind-rate analyzer for {@code S-UI-TREE} (refs #224; decision 26/30).
 *
 * <p>Classifies each observed {@link ScreenSnapshot} as readable or blind by detecting the three
 * real-world failure modes on live apps (WebView/Flutter/Canvas/Maps/custom players):
 * <ul>
 *   <li>{@link Cause#EMPTY_TREE} — foreground window present but 0 visible interactive/labeled nodes.</li>
 *   <li>{@link Cause#STALE_TREE} — {@code treeGen} failed to advance across a UI transition
 *       ({@link #analyzeTransition}) or was explicitly flagged stale.</li>
 *   <li>{@link Cause#MERGED_OPAQUE_CONTAINER} — a visible node whose on-screen viewport
 *       intersection covers {@code >= 60%} of the display area while exposing {@code <= 0} visible
 *       interactive descendants inside its own {@code parentId} subtree (catching opaque
 *       WebView/Map/Canvas surfaces — scrollable or clickable leaf — even beside toolbar controls,
 *       without misclassifying normal Android {@code decor -> content -> Button} trees).</li>
 * </ul>
 *
 * <p>Aggregates per-package blind rates and evaluates the {@code S-UI-TREE} decision gate
 * ({@link #DEFAULT_DETECTOR_THRESHOLD}) for whether an on-device blind-region control detector
 * (e.g. MIT-licensed YOLOX) is warranted. Pure Java: 0 Android imports, 0 external deps, 0 PII in
 * audit lines.
 */
public final class TreeBlindnessAnalyzer {
    public static final String TEST_ID = "S-UI-TREE";
    public static final String EVENT_SCREEN = "ui.tree_blindness";
    public static final String SCHEMA = "vos.eval.tree_blindness.v1";

    /** Minimum fraction of visible viewport area for a single container to count as opaque. */
    public static final double DEFAULT_OPAQUE_AREA_RATIO = 0.60;
    /** Maximum visible interactive descendants inside an opaque container subtree. */
    public static final int DEFAULT_MAX_OPAQUE_INTERACTIVE = 0;
    /** Aggregate blind rate at or above which an on-device blind-region detector is recommended. */
    public static final double DEFAULT_DETECTOR_THRESHOLD = 0.15;

    public enum Cause {
        READABLE,
        EMPTY_TREE,
        STALE_TREE,
        MERGED_OPAQUE_CONTAINER;

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public record Classification(
            String packageName,
            boolean blind,
            Cause cause,
            int visibleNodes,
            int interactiveNodes,
            double maxOpaqueContainerAreaRatio) {
        public Classification {
            packageName = packageName == null || packageName.isBlank() ? "(unknown)" : packageName;
            Objects.requireNonNull(cause, "cause");
            maxOpaqueContainerAreaRatio = Double.isFinite(maxOpaqueContainerAreaRatio)
                    ? maxOpaqueContainerAreaRatio : 0.0;
        }
    }

    public record AppReport(
            String packageName,
            int totalScreens,
            int blindScreens,
            double blindRate,
            int emptyTreeCount,
            int staleTreeCount,
            int mergedContainerCount) {
        JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("packageName", packageName)
                    .put("totalScreens", totalScreens)
                    .put("blindScreens", blindScreens)
                    .put("blindRate", blindRate)
                    .put("emptyTreeCount", emptyTreeCount)
                    .put("staleTreeCount", staleTreeCount)
                    .put("mergedContainerCount", mergedContainerCount);
        }
    }

    public record SummaryReport(
            int totalScreens,
            int blindScreens,
            double aggregateBlindRate,
            double detectorThreshold,
            boolean detectorRecommended,
            List<AppReport> perApp) {
        public SummaryReport {
            perApp = List.copyOf(perApp);
        }

        public JSONObject toJson() {
            try {
                JSONArray apps = new JSONArray();
                for (AppReport r : perApp) {
                    apps.put(r.toJson());
                }
                return new JSONObject()
                        .put("schema", SCHEMA)
                        .put("test", TEST_ID)
                        .put("totalScreens", totalScreens)
                        .put("blindScreens", blindScreens)
                        .put("aggregateBlindRate", aggregateBlindRate)
                        .put("detectorThreshold", detectorThreshold)
                        .put("detectorRecommended", detectorRecommended)
                        .put("perApp", apps);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class AppAcc {
        int total;
        int blind;
        final Map<Cause, Integer> causes = new EnumMap<>(Cause.class);
        Long lastTreeGen;
    }

    private final double opaqueAreaRatio;
    private final int maxOpaqueInteractive;
    private final double detectorThreshold;
    private final Consumer<Map<String, Object>> audit;
    private final Map<String, AppAcc> byApp = new LinkedHashMap<>();

    public TreeBlindnessAnalyzer(Consumer<Map<String, Object>> audit) {
        this(DEFAULT_OPAQUE_AREA_RATIO, DEFAULT_MAX_OPAQUE_INTERACTIVE, DEFAULT_DETECTOR_THRESHOLD, audit);
    }

    public TreeBlindnessAnalyzer(
            double opaqueAreaRatio,
            int maxOpaqueInteractive,
            double detectorThreshold,
            Consumer<Map<String, Object>> audit) {
        if (!Double.isFinite(opaqueAreaRatio) || opaqueAreaRatio <= 0.0 || opaqueAreaRatio > 1.0) {
            throw new IllegalArgumentException("opaqueAreaRatio must be in (0, 1]");
        }
        if (maxOpaqueInteractive < 0) {
            throw new IllegalArgumentException("maxOpaqueInteractive must be >= 0");
        }
        if (!Double.isFinite(detectorThreshold) || detectorThreshold < 0.0 || detectorThreshold > 1.0) {
            throw new IllegalArgumentException("detectorThreshold must be in [0, 1]");
        }
        this.opaqueAreaRatio = opaqueAreaRatio;
        this.maxOpaqueInteractive = maxOpaqueInteractive;
        this.detectorThreshold = detectorThreshold;
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Classifies a capture taken right after an expected UI transition: atomically marks
     * {@link Cause#STALE_TREE} when {@code snap.treeGen > 0} did not advance past the previous
     * capture's {@code treeGen} for the same package.
     */
    public Classification analyzeTransition(ScreenSnapshot snap) {
        return analyzeInternal(snap, true, false);
    }

    /**
     * Classifies and records one observed screen. Pass {@code staleTree=true} when the caller knows
     * the accessibility tree failed to advance after a UI transition.
     */
    public Classification analyze(ScreenSnapshot snap, boolean staleTree) {
        return analyzeInternal(snap, false, staleTree);
    }

    private Classification analyzeInternal(
            ScreenSnapshot snap, boolean checkTransitionStale, boolean forceStale) {
        Objects.requireNonNull(snap, "snap");
        String pkg = normalizePkg(snap.foregroundPackage);

        int dispW = Math.max(0, snap.dispW);
        int dispH = Math.max(0, snap.dispH);
        UiRect viewport = new UiRect(0, 0, dispW, dispH);
        long displayArea = Math.max(1L, (long) dispW * (long) dispH);

        List<UiNode> inWindow = new ArrayList<>();
        int visibleNodes = 0;
        int interactiveNodes = 0;
        int labeledNodes = 0;

        for (UiNode n : snap.nodes) {
            if (n == null || !n.visible || n.bounds == null || n.bounds.isEmpty()) {
                continue;
            }
            if (n.windowPkg != null && !n.windowPkg.isEmpty() && !"(unknown)".equals(pkg)
                    && !pkg.equals(n.windowPkg)) {
                continue;
            }
            inWindow.add(n);
            visibleNodes++;
            if (n.isInteractive()) {
                interactiveNodes++;
            }
            if (!n.label().isEmpty()) {
                labeledNodes++;
            }
        }

        // Build parentId -> children adjacency and id -> parentId map for subtree checks.
        Map<String, List<UiNode>> childrenByParent = new HashMap<>();
        Map<String, String> parentById = new HashMap<>();
        for (UiNode n : inWindow) {
            if (n.parentId != null && !n.parentId.isEmpty()) {
                childrenByParent.computeIfAbsent(n.parentId, k -> new ArrayList<>()).add(n);
                if (n.id != null && !n.id.isEmpty()) {
                    parentById.put(n.id, n.parentId);
                }
            }
        }
        Map<String, Integer> interactiveSubtreeCache = new HashMap<>();

        double maxOpaqueRatio = 0.0;
        boolean foundOpaqueContainer = false;
        for (UiNode n : inWindow) {
            UiRect clipped = n.bounds.intersect(viewport);
            if (clipped == null || clipped.isEmpty()) {
                continue;
            }
            long onScreenArea = (long) clipped.width() * (long) clipped.height();
            double ratio = Math.min(1.0, (double) onScreenArea / (double) displayArea);
            if (ratio < opaqueAreaRatio) {
                continue;
            }
            // Any node covering >= opaqueAreaRatio of the viewport with <= maxOpaqueInteractive
            // (default 0) visible interactive descendants inside its own subtree is opaque, UNLESS
            // it is a passive, unlabeled, non-surface background/scrim sibling whose interior is
            // actually populated by overlapping interactive controls (leaving no >= opaqueAreaRatio
            // contiguous bare viewport band) or explicitly identified as a scrim/backdrop view.
            int subInteractive = countInteractiveDescendants(n, childrenByParent, interactiveSubtreeCache,
                    new HashSet<>());
            if (subInteractive <= maxOpaqueInteractive) {
                if (isPassiveBackdropSibling(n, clipped, displayArea, inWindow, parentById)) {
                    continue;
                }
                foundOpaqueContainer = true;
                if (ratio > maxOpaqueRatio) {
                    maxOpaqueRatio = ratio;
                }
            }
        }

        final Cause cause;
        final boolean blind;
        final Classification result;
        synchronized (this) {
            AppAcc acc = byApp.computeIfAbsent(pkg, k -> new AppAcc());
            boolean stale = forceStale || (checkTransitionStale
                    && acc.lastTreeGen != null
                    && snap.treeGen > 0L
                    && snap.treeGen <= acc.lastTreeGen);
            if (stale) {
                cause = Cause.STALE_TREE;
            } else if (visibleNodes == 0 || (interactiveNodes == 0 && labeledNodes == 0)) {
                cause = Cause.EMPTY_TREE;
            } else if (foundOpaqueContainer) {
                cause = Cause.MERGED_OPAQUE_CONTAINER;
            } else {
                cause = Cause.READABLE;
            }
            blind = cause != Cause.READABLE;
            result = new Classification(pkg, blind, cause, visibleNodes, interactiveNodes, maxOpaqueRatio);

            acc.total++;
            if (blind) {
                acc.blind++;
            }
            acc.causes.merge(cause, 1, Integer::sum);
            if (snap.treeGen > 0L) {
                acc.lastTreeGen = snap.treeGen;
            }
        }

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", EVENT_SCREEN);
        ev.put("packageName", pkg);
        ev.put("blind", blind);
        ev.put("cause", cause.token());
        ev.put("visibleNodes", visibleNodes);
        ev.put("interactiveNodes", interactiveNodes);
        audit.accept(Collections.unmodifiableMap(ev));
        return result;
    }

    private static int countInteractiveDescendants(
            UiNode node,
            Map<String, List<UiNode>> childrenByParent,
            Map<String, Integer> cache,
            Set<String> visiting) {
        if (node.id == null || node.id.isEmpty()) {
            return 0;
        }
        Integer cached = cache.get(node.id);
        if (cached != null) {
            return cached;
        }
        if (!visiting.add(node.id)) {
            return 0; // guard against malformed cyclic parentId graphs
        }
        int total = 0;
        List<UiNode> children = childrenByParent.get(node.id);
        if (children != null) {
            for (UiNode child : children) {
                if (child.isInteractive()) {
                    total++;
                }
                total += countInteractiveDescendants(child, childrenByParent, cache, visiting);
            }
        }
        visiting.remove(node.id);
        cache.put(node.id, total);
        return total;
    }

    private static final Set<String> OPAQUE_SURFACE_ROLES = Set.of("webview", "surface", "canvas");
    private static final Set<String> OPAQUE_SURFACE_ID_TOKENS = Set.of(
            "webview", "surface", "surfaceview", "textureview", "canvas", "map", "mapview",
            "flutter", "gl", "player", "video");
    private static final Set<String> BACKDROP_ID_TOKENS = Set.of(
            "scrim", "backdrop", "wallpaper", "drag_layer", "draglayer");

    private boolean isPassiveBackdropSibling(
            UiNode container,
            UiRect containerClipped,
            long displayArea,
            List<UiNode> inWindow,
            Map<String, String> parentById) {
        if (container.scrollable || container.isInteractive() || !container.text.isBlank()) {
            return false;
        }
        if (isOpaqueSurfaceNode(container)) {
            return false;
        }
        List<int[]> yIntervals = new ArrayList<>();
        for (UiNode other : inWindow) {
            if (other == container || !other.isInteractive()) {
                continue;
            }
            if (container.id != null && !container.id.isEmpty()
                    && isDescendantOf(other.id, container.id, parentById)) {
                continue;
            }
            UiRect overlap = containerClipped.intersect(other.bounds);
            if (overlap != null && !overlap.isEmpty()) {
                yIntervals.add(new int[]{overlap.top, overlap.bottom});
            }
        }
        if (yIntervals.size() < 2) {
            return false;
        }
        if (hasResourceIdToken(container.resourceId, BACKDROP_ID_TOKENS)) {
            return true;
        }
        // Compute the largest contiguous vertical strip of containerClipped with zero overlapping
        // interactive siblings. A full-screen canvas behind a top/bottom toolbar leaves a large
        // uncovered middle band (>= opaqueAreaRatio of the display) and stays MERGED_OPAQUE_CONTAINER.
        yIntervals.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
        int cursor = containerClipped.top;
        int maxGapH = 0;
        for (int[] iv : yIntervals) {
            if (iv[0] > cursor) {
                maxGapH = Math.max(maxGapH, iv[0] - cursor);
            }
            if (iv[1] > cursor) {
                cursor = iv[1];
            }
        }
        if (containerClipped.bottom > cursor) {
            maxGapH = Math.max(maxGapH, containerClipped.bottom - cursor);
        }
        long bareArea = (long) containerClipped.width() * (long) maxGapH;
        double bareRatio = Math.min(1.0, (double) bareArea / (double) displayArea);
        return bareRatio < opaqueAreaRatio;
    }

    private static boolean isOpaqueSurfaceNode(UiNode n) {
        String role = n.role == null ? "" : n.role.toLowerCase(Locale.ROOT);
        if (OPAQUE_SURFACE_ROLES.contains(role)) {
            return true;
        }
        return hasResourceIdToken(n.resourceId, OPAQUE_SURFACE_ID_TOKENS)
                || hasToken(n.contentDesc, OPAQUE_SURFACE_ID_TOKENS);
    }

    private static boolean hasResourceIdToken(String resourceId, Set<String> tokens) {
        if (resourceId == null || resourceId.isEmpty()) {
            return false;
        }
        int slash = resourceId.lastIndexOf('/');
        String entry = slash >= 0 ? resourceId.substring(slash + 1) : resourceId;
        return hasToken(entry, tokens);
    }

    private static boolean hasToken(String value, Set<String> tokens) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (tokens.contains(lower)) {
            return true;
        }
        for (String tok : lower.split("[^a-z0-9]+")) {
            if (!tok.isEmpty() && tokens.contains(tok)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDescendantOf(String nodeId, String ancestorId, Map<String, String> parentById) {
        if (nodeId == null || nodeId.isEmpty() || ancestorId == null || ancestorId.isEmpty()) {
            return false;
        }
        String cur = parentById.get(nodeId);
        int hops = 0;
        while (cur != null && hops < 64) {
            if (ancestorId.equals(cur)) {
                return true;
            }
            cur = parentById.get(cur);
            hops++;
        }
        return false;
    }

    private static String normalizePkg(String pkg) {
        return pkg == null || pkg.isBlank() ? "(unknown)" : pkg;
    }

    /** Produces an immutable aggregate and per-app S-UI-TREE report. */
    public synchronized SummaryReport report() {
        List<AppReport> apps = new ArrayList<>(byApp.size());
        int total = 0;
        int blind = 0;
        for (Map.Entry<String, AppAcc> e : byApp.entrySet()) {
            AppAcc acc = e.getValue();
            total += acc.total;
            blind += acc.blind;
            double rate = acc.total == 0 ? 0.0 : (double) acc.blind / acc.total;
            apps.add(new AppReport(
                    e.getKey(),
                    acc.total,
                    acc.blind,
                    rate,
                    acc.causes.getOrDefault(Cause.EMPTY_TREE, 0),
                    acc.causes.getOrDefault(Cause.STALE_TREE, 0),
                    acc.causes.getOrDefault(Cause.MERGED_OPAQUE_CONTAINER, 0)));
        }
        double aggRate = total == 0 ? 0.0 : (double) blind / total;
        boolean recommended = total > 0 && aggRate >= detectorThreshold;
        return new SummaryReport(total, blind, aggRate, detectorThreshold, recommended, apps);
    }
}
