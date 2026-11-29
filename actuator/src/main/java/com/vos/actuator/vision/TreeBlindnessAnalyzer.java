package com.vos.actuator.vision;

import com.vos.actuator.ui.ScreenSnapshot;
import com.vos.actuator.ui.UiNode;
import com.vos.actuator.ui.UiRect;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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
 *   <li>{@link Cause#STALE_TREE} — {@code treeGen} did not advance across distinct screen captures
 *       when {@code expectedMinTreeGen} was exceeded or repeated stale snapshots occurred.</li>
 *   <li>{@link Cause#MERGED_OPAQUE_CONTAINER} — a single container covers {@code >= 60%} of the
 *       display area while exposing {@code <= 1} visible interactive children.</li>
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

    /** Minimum fraction of viewport area for a single container to count as an opaque merged surface. */
    public static final double DEFAULT_OPAQUE_AREA_RATIO = 0.60;
    /** Maximum interactive child count inside an opaque merged surface before it counts as readable. */
    public static final int DEFAULT_MAX_OPAQUE_INTERACTIVE = 1;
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
            double maxContainerAreaRatio) {
        public Classification {
            packageName = packageName == null || packageName.isBlank() ? "(unknown)" : packageName;
            Objects.requireNonNull(cause, "cause");
            maxContainerAreaRatio = Double.isFinite(maxContainerAreaRatio) ? maxContainerAreaRatio : 0.0;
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
     * Classifies and records one observed screen. Pass {@code staleTree=true} when the accessibility
     * tree generation failed to advance after a known UI transition or screen change.
     */
    public Classification analyze(ScreenSnapshot snap, boolean staleTree) {
        Objects.requireNonNull(snap, "snap");
        String pkg = (snap.foregroundPackage == null || snap.foregroundPackage.isBlank())
                ? "(unknown)" : snap.foregroundPackage;

        long displayArea = Math.max(1L, (long) Math.max(0, snap.dispW) * (long) Math.max(0, snap.dispH));
        int visibleNodes = 0;
        int interactiveNodes = 0;
        int labeledNodes = 0;
        double maxContainerRatio = 0.0;

        for (UiNode n : snap.nodes) {
            if (n == null || !n.visible || n.bounds == null || n.bounds.isEmpty()) {
                continue;
            }
            if (n.windowPkg != null && !n.windowPkg.isEmpty() && !pkg.equals("(unknown)")
                    && !pkg.equals(n.windowPkg)) {
                continue;
            }
            visibleNodes++;
            if (n.isInteractive()) {
                interactiveNodes++;
            }
            if (!n.label().isEmpty()) {
                labeledNodes++;
            }
            if (!n.isInteractive() || n.scrollable) {
                long area = (long) Math.max(0, n.bounds.width()) * (long) Math.max(0, n.bounds.height());
                double ratio = Math.min(1.0, (double) area / (double) displayArea);
                if (ratio > maxContainerRatio) {
                    maxContainerRatio = ratio;
                }
            }
        }

        Cause cause;
        if (staleTree) {
            cause = Cause.STALE_TREE;
        } else if (visibleNodes == 0 || (interactiveNodes == 0 && labeledNodes == 0)) {
            cause = Cause.EMPTY_TREE;
        } else if (maxContainerRatio >= opaqueAreaRatio && interactiveNodes <= maxOpaqueInteractive) {
            cause = Cause.MERGED_OPAQUE_CONTAINER;
        } else {
            cause = Cause.READABLE;
        }
        boolean blind = cause != Cause.READABLE;
        Classification result = new Classification(pkg, blind, cause, visibleNodes, interactiveNodes, maxContainerRatio);

        synchronized (this) {
            AppAcc acc = byApp.computeIfAbsent(pkg, k -> new AppAcc());
            acc.total++;
            if (blind) {
                acc.blind++;
            }
            acc.causes.merge(cause, 1, Integer::sum);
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
