package com.vos.actuator.vision;

import com.vos.actuator.ui.ScreenSnapshot;
import com.vos.actuator.ui.UiRect;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Per-screen and per-region tree-trust verdict produced by {@link TreeTrustChecker}
 * (decision 38, §3.12, M3-TREE-01 #102, M3-DISTRUST-01 #168).
 *
 * <p>Routing rules:
 * <ul>
 *   <li>{@link ScreenSnapshot.TreeTrust#TREE_OK} -&gt; {@link Route#TEXT_ONLY}: send tree text only
 *       (no pixels).</li>
 *   <li>{@link ScreenSnapshot.TreeTrust#TREE_PARTIAL} -&gt; {@link Route#HYBRID}: send trusted
 *       labels plus pixels/wireframe for unmatched sub-regions.</li>
 *   <li>{@link ScreenSnapshot.TreeTrust#TREE_BLIND} -&gt; {@link Route#PIXELS_OR_WIREFRAME}
 *       (or {@link Route#WIREFRAME_ONLY} when {@code FLAG_SECURE}): never trust a contradicting
 *       tree node for a tap.</li>
 * </ul>
 */
public final class TreeTrustReport {
    /** How a region's observation should be routed to the step model. */
    public enum Route {
        /** Accessibility tree agrees with pixels: text only, no image pixels uploaded. */
        TEXT_ONLY,
        /** Partial agreement: tree text plus pixels/wireframe for missing or stale sub-regions. */
        HYBRID,
        /** Custom-drawn / WebView / canvas / contradicting tree: pixels or wireframe. */
        PIXELS_OR_WIREFRAME,
        /** {@code FLAG_SECURE} window: structural wireframe only (never OCR'd, never pixels). */
        WIREFRAME_ONLY
    }

    /** Per-region tree-trust verdict. */
    public record RegionVerdict(
            String regionId,
            UiRect bounds,
            ScreenSnapshot.TreeTrust verdict,
            Route route,
            int matchedNodes,
            int contradictingNodes,
            int missingOcrBoxes) {
        public RegionVerdict {
            regionId = Objects.requireNonNull(regionId, "regionId");
            bounds = Objects.requireNonNull(bounds, "bounds");
            verdict = Objects.requireNonNull(verdict, "verdict");
            route = Objects.requireNonNull(route, "route");
        }
    }

    public final String packageName;
    public final String appVersion;
    public final String screenSignature;
    public final boolean secureWindow;
    public final boolean fromCache;
    public final ScreenSnapshot.TreeTrust overallVerdict;
    public final Route overallRoute;
    public final List<RegionVerdict> regions;
    public final Set<String> contradictingNodeIds;

    public TreeTrustReport(
            String packageName,
            String appVersion,
            String screenSignature,
            boolean secureWindow,
            boolean fromCache,
            ScreenSnapshot.TreeTrust overallVerdict,
            Route overallRoute,
            List<RegionVerdict> regions,
            Set<String> contradictingNodeIds) {
        this.packageName = packageName == null ? "" : packageName;
        this.appVersion = appVersion == null ? "" : appVersion;
        this.screenSignature = screenSignature == null ? "" : screenSignature;
        this.secureWindow = secureWindow;
        this.fromCache = fromCache;
        this.overallVerdict = Objects.requireNonNull(overallVerdict, "overallVerdict");
        this.overallRoute = Objects.requireNonNull(overallRoute, "overallRoute");
        this.regions = regions == null ? List.of() : List.copyOf(regions);
        this.contradictingNodeIds = contradictingNodeIds == null
                ? Set.of()
                : Collections.unmodifiableSet(new LinkedHashSet<>(contradictingNodeIds));
    }

    /** Returns a copy of this report tagged as served from cache. */
    public TreeTrustReport asCached() {
        return new TreeTrustReport(
                packageName, appVersion, screenSignature, secureWindow, true,
                overallVerdict, overallRoute, regions, contradictingNodeIds);
    }

    /**
     * Decision 38 tap-safety rule: a tree node that contradicts the pixels, or lies in a
     * {@link ScreenSnapshot.TreeTrust#TREE_BLIND} region, is NEVER trusted for a tap.
     */
    public boolean tapTrustworthy(String nodeId, UiRect nodeBounds) {
        if (secureWindow) {
            return false;
        }
        if (nodeId != null && contradictingNodeIds.contains(nodeId)) {
            return false;
        }
        if (nodeBounds == null || nodeBounds.isEmpty()) {
            return overallVerdict == ScreenSnapshot.TreeTrust.TREE_OK;
        }
        int cx = nodeBounds.centerX();
        int cy = nodeBounds.centerY();
        for (RegionVerdict r : regions) {
            if (r.bounds().contains(cx, cy)) {
                return r.verdict() != ScreenSnapshot.TreeTrust.TREE_BLIND;
            }
        }
        return overallVerdict != ScreenSnapshot.TreeTrust.TREE_BLIND;
    }
}
