package com.vos.actuator.vision;

import com.vos.actuator.ui.ScreenSnapshot;
import com.vos.actuator.ui.UiNode;
import com.vos.actuator.ui.UiRect;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
 * Compares the accessibility tree against on-device OCR boxes per screen region, caching verdicts
 * per {@code (packageName, appVersion, screenSignature)} and re-checking when the screen, app
 * version, or an action failure invalidates trust (decision 38, §3.12, M3-TREE-01 #102,
 * M3-DISTRUST-01 #168).
 *
 * <p>Core invariants:
 * <ul>
 *   <li><b>Secure screens ({@code FLAG_SECURE}):</b> NEVER invoke {@link OcrEngine} (0 calls),
 *       never persist pixels, return {@link TreeTrustReport.Route#WIREFRAME_ONLY}, and audit
 *       {@code tree_trust.secure_skip}.</li>
 *   <li><b>Contradicting labels:</b> when an OCR box overlaps a tree node whose label disagrees
 *       with the visible text (e.g. stale label or "Cancel" vs "Pay"), that node is recorded in
 *       {@link TreeTrustReport#contradictingNodeIds} and {@link TreeTrustReport#tapTrustworthy}
 *       returns {@code false}.</li>
 *   <li><b>Cache &amp; distrust loop (#168):</b> second visit to the same
 *       {@code (pkg, appVersion, screenSignature)} reuses the cached verdict with 0 OCR calls.
 *       Calling {@link #invalidateOnActionFailure} drops the cached entry so the next observation
 *       re-runs on-device OCR.</li>
 * </ul>
 */
public final class TreeTrustChecker {
    public static final String SCHEMA = "vos.tree_trust/0";
    /** Maximum cached screen verdicts (LRU eviction). */
    public static final int MAX_CACHE_ENTRIES = 256;
    /** Minimum vertical/box overlap fraction to pair an OCR box with a tree node. */
    private static final double MIN_OVERLAP_RATIO = 0.25;

    /** Logical screen region passed by caller or derived from default horizontal bands. */
    public record ScreenRegion(String id, UiRect bounds) {
        public ScreenRegion {
            id = Objects.requireNonNull(id, "id");
            bounds = Objects.requireNonNull(bounds, "bounds");
        }
    }

    private final OcrEngine ocr;
    private final Consumer<Map<String, Object>> audit;
    private final File cacheFile;
    private final LinkedHashMap<String, TreeTrustReport> cache = new LinkedHashMap<>(64, 0.75f, true);

    public TreeTrustChecker(OcrEngine ocr, Consumer<Map<String, Object>> audit) {
        this(ocr, audit, null);
    }

    public TreeTrustChecker(OcrEngine ocr, Consumer<Map<String, Object>> audit, File cacheFile) {
        this.ocr = Objects.requireNonNull(ocr, "ocr");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.cacheFile = cacheFile;
        if (cacheFile != null && cacheFile.isFile()) {
            loadCache();
        }
    }

    /** Evaluates tree trust for {@code snapshot} using default top/middle/bottom screen regions. */
    public synchronized TreeTrustReport check(ScreenSnapshot snapshot, String appVersion) {
        return check(snapshot, appVersion, defaultRegions(snapshot));
    }

    /**
     * Evaluates tree trust for {@code snapshot} across {@code regions}, consulting the per-screen
     * cache first and invoking on-device OCR only on cache miss for non-secure screens.
     */
    public synchronized TreeTrustReport check(
            ScreenSnapshot snapshot, String appVersion, List<ScreenRegion> regions) {
        Objects.requireNonNull(snapshot, "snapshot");
        String pkg = snapshot.foregroundPackage == null ? "" : snapshot.foregroundPackage;
        String ver = appVersion == null ? "" : appVersion;
        String sig = snapshot.signature != null ? snapshot.signature.hash : "";
        List<ScreenRegion> evalRegions = (regions == null || regions.isEmpty())
                ? defaultRegions(snapshot) : regions;

        // 1. FLAG_SECURE invariant: NEVER OCR, NEVER cache pixels, always WIREFRAME_ONLY.
        if (isSecureScreen(snapshot)) {
            List<TreeTrustReport.RegionVerdict> secureRegions = new ArrayList<>();
            for (ScreenRegion r : evalRegions) {
                secureRegions.add(new TreeTrustReport.RegionVerdict(
                        r.id(), r.bounds(),
                        ScreenSnapshot.TreeTrust.TREE_BLIND,
                        TreeTrustReport.Route.WIREFRAME_ONLY,
                        0, 0, 0));
            }
            auditEvent("tree_trust.secure_skip", Map.of(
                    "pkg", pkg, "app_version", ver, "sig", sig));
            return new TreeTrustReport(
                    pkg, ver, sig, true, false,
                    ScreenSnapshot.TreeTrust.TREE_BLIND,
                    TreeTrustReport.Route.WIREFRAME_ONLY,
                    secureRegions, Set.of());
        }

        // 2. Cache lookup keyed by (pkg, appVersion, screenSignature) -> 0 OCR calls on 2nd visit.
        String key = cacheKey(pkg, ver, sig);
        TreeTrustReport cached = cache.get(key);
        if (cached != null) {
            auditEvent("tree_trust.cache_hit", Map.of(
                    "pkg", pkg, "app_version", ver, "sig", sig,
                    "verdict", cached.overallVerdict.name()));
            return cached.asCached();
        }

        // 3. On-device OCR check per region.
        OcrEngine.OcrResult ocrResult = ocr.recognize(snapshot);
        List<OcrEngine.OcrBox> boxes = ocrResult == null ? List.of() : ocrResult.boxes();

        List<TreeTrustReport.RegionVerdict> verdicts = new ArrayList<>();
        Set<String> allContradicting = new LinkedHashSet<>();

        for (ScreenRegion region : evalRegions) {
            RegionEval eval = evaluateRegion(region, snapshot.nodes, boxes);
            verdicts.add(eval.verdict);
            allContradicting.addAll(eval.contradictingIds);
        }

        ScreenSnapshot.TreeTrust overall = aggregateVerdict(verdicts, snapshot.nodes, boxes);
        TreeTrustReport.Route overallRoute = routeFor(overall, false);

        TreeTrustReport report = new TreeTrustReport(
                pkg, ver, sig, false, false, overall, overallRoute, verdicts, allContradicting);

        putCache(key, report);
        auditEvent("tree_trust.checked", Map.of(
                "pkg", pkg,
                "app_version", ver,
                "sig", sig,
                "verdict", overall.name(),
                "route", overallRoute.name(),
                "contradicting", allContradicting.size(),
                "ocr_boxes", boxes.size()));
        return report;
    }

    /**
     * Distrust loop (#168): invalidates the cached verdict after an action fails on a screen so
     * the next observation re-runs on-device OCR rather than trusting stale cache state.
     */
    public synchronized boolean invalidateOnActionFailure(
            String packageName, String appVersion, String screenSignature, String reason) {
        String key = cacheKey(
                packageName == null ? "" : packageName,
                appVersion == null ? "" : appVersion,
                screenSignature == null ? "" : screenSignature);
        boolean removed = cache.remove(key) != null;
        if (removed) {
            saveCache();
        }
        auditEvent("tree_trust.invalidated_on_failure", Map.of(
                "pkg", packageName == null ? "" : packageName,
                "app_version", appVersion == null ? "" : appVersion,
                "sig", screenSignature == null ? "" : screenSignature,
                "was_cached", removed,
                "reason", reason == null ? "action_failed" : reason));
        return removed;
    }

    public synchronized int cacheSize() {
        return cache.size();
    }

    private record RegionEval(TreeTrustReport.RegionVerdict verdict, Set<String> contradictingIds) { }

    private static RegionEval evaluateRegion(
            ScreenRegion region, List<UiNode> allNodes, List<OcrEngine.OcrBox> allBoxes) {
        List<UiNode> regionNodes = new ArrayList<>();
        for (UiNode n : allNodes) {
            if (n.visible && !n.bounds.isEmpty() && region.bounds().contains(n.bounds.centerX(), n.bounds.centerY())) {
                regionNodes.add(n);
            }
        }
        List<OcrEngine.OcrBox> regionBoxes = new ArrayList<>();
        for (OcrEngine.OcrBox b : allBoxes) {
            if (!b.bounds().isEmpty() && !normalizeText(b.text()).isEmpty()
                    && region.bounds().contains(b.bounds().centerX(), b.bounds().centerY())) {
                regionBoxes.add(b);
            }
        }

        int matched = 0;
        int contradicting = 0;
        int missing = 0;
        Set<String> contradictingIds = new LinkedHashSet<>();

        for (OcrEngine.OcrBox box : regionBoxes) {
            String ocrNorm = normalizeText(box.text());
            UiNode bestOverlap = null;
            double bestRatio = 0.0;
            boolean exactMatchFound = false;

            for (UiNode n : regionNodes) {
                double ratio = overlapRatio(box.bounds(), n.bounds);
                if (ratio < MIN_OVERLAP_RATIO) {
                    continue;
                }
                String nodeNorm = normalizeText(n.label());
                if (!nodeNorm.isEmpty() && textsAgree(ocrNorm, nodeNorm)) {
                    exactMatchFound = true;
                    break;
                }
                if (ratio > bestRatio && !isGenericContainer(n)) {
                    bestRatio = ratio;
                    bestOverlap = n;
                }
            }

            if (exactMatchFound) {
                matched++;
            } else if (bestOverlap != null && !normalizeText(bestOverlap.label()).isEmpty()) {
                // Overlapping tree node has a non-empty label that CONTRADICTS the visible OCR text!
                contradicting++;
                contradictingIds.add(bestOverlap.id);
            } else {
                // Visible text in pixels with no matching labeled tree node (custom-drawn, WebView, canvas, or unlabeled).
                missing++;
            }
        }

        // Classify region verdict.
        ScreenSnapshot.TreeTrust verdict;
        int totalBoxes = regionBoxes.size();
        boolean hasBlindSurfaceRole = hasCanvasOrWebViewWithoutLabels(regionNodes);

        if (totalBoxes == 0) {
            verdict = hasBlindSurfaceRole ? ScreenSnapshot.TreeTrust.TREE_BLIND : ScreenSnapshot.TreeTrust.TREE_OK;
        } else if (contradicting > 0 && matched == 0) {
            verdict = ScreenSnapshot.TreeTrust.TREE_BLIND;
        } else if (matched == totalBoxes && contradicting == 0 && missing == 0) {
            verdict = ScreenSnapshot.TreeTrust.TREE_OK;
        } else if ((double) matched / totalBoxes >= 0.85 && contradicting == 0) {
            verdict = ScreenSnapshot.TreeTrust.TREE_OK;
        } else if (matched == 0 || (double) (missing + contradicting) / totalBoxes >= 0.65) {
            verdict = ScreenSnapshot.TreeTrust.TREE_BLIND;
        } else {
            verdict = ScreenSnapshot.TreeTrust.TREE_PARTIAL;
        }

        TreeTrustReport.Route route = routeFor(verdict, false);
        return new RegionEval(
                new TreeTrustReport.RegionVerdict(
                        region.id(), region.bounds(), verdict, route, matched, contradicting, missing),
                contradictingIds);
    }

    private static boolean hasCanvasOrWebViewWithoutLabels(List<UiNode> nodes) {
        boolean sawBlindRole = false;
        boolean sawLabeledChild = false;
        for (UiNode n : nodes) {
            String role = n.role == null ? "" : n.role.toLowerCase(Locale.ROOT);
            if (role.contains("webview") || role.contains("surfaceview") || role.contains("canvas")
                    || role.contains("glsurface")) {
                sawBlindRole = true;
            }
            if (!normalizeText(n.label()).isEmpty()) {
                sawLabeledChild = true;
            }
        }
        return sawBlindRole && !sawLabeledChild;
    }

    private static boolean isGenericContainer(UiNode n) {
        String role = n.role == null ? "" : n.role.toLowerCase(Locale.ROOT);
        return !n.isInteractive() && normalizeText(n.label()).isEmpty()
                && (role.equals("view") || role.equals("layout") || role.equals("container"));
    }

    private static ScreenSnapshot.TreeTrust aggregateVerdict(
            List<TreeTrustReport.RegionVerdict> verdicts,
            List<UiNode> nodes,
            List<OcrEngine.OcrBox> boxes) {
        if (verdicts.isEmpty()) {
            return boxes.isEmpty() ? ScreenSnapshot.TreeTrust.TREE_OK : ScreenSnapshot.TreeTrust.TREE_BLIND;
        }
        boolean anyOk = false;
        boolean anyPartial = false;
        boolean anyBlind = false;
        int totalMatched = 0;
        int totalContradicting = 0;
        int totalMissing = 0;
        for (TreeTrustReport.RegionVerdict v : verdicts) {
            totalMatched += v.matchedNodes();
            totalContradicting += v.contradictingNodes();
            totalMissing += v.missingOcrBoxes();
            switch (v.verdict()) {
                case TREE_OK -> anyOk = true;
                case TREE_PARTIAL -> anyPartial = true;
                case TREE_BLIND -> anyBlind = true;
            }
        }
        if (anyBlind && totalMatched == 0) {
            return ScreenSnapshot.TreeTrust.TREE_BLIND;
        }
        if (!anyBlind && !anyPartial) {
            return ScreenSnapshot.TreeTrust.TREE_OK;
        }
        if (anyBlind && (totalMissing + totalContradicting) >= totalMatched) {
            return ScreenSnapshot.TreeTrust.TREE_BLIND;
        }
        return anyOk || anyPartial ? ScreenSnapshot.TreeTrust.TREE_PARTIAL : ScreenSnapshot.TreeTrust.TREE_BLIND;
    }

    private static TreeTrustReport.Route routeFor(ScreenSnapshot.TreeTrust verdict, boolean secure) {
        if (secure) {
            return TreeTrustReport.Route.WIREFRAME_ONLY;
        }
        return switch (verdict) {
            case TREE_OK -> TreeTrustReport.Route.TEXT_ONLY;
            case TREE_PARTIAL -> TreeTrustReport.Route.HYBRID;
            case TREE_BLIND -> TreeTrustReport.Route.PIXELS_OR_WIREFRAME;
        };
    }

    static boolean isSecureScreen(ScreenSnapshot snapshot) {
        for (ScreenSnapshot.WindowInfo w : snapshot.windows) {
            if (w.secure) {
                return true;
            }
        }
        for (ScreenSnapshot.MaskRect m : snapshot.masks) {
            if ("secure".equals(m.kind)) {
                return true;
            }
        }
        for (UiNode n : snapshot.nodes) {
            if (n.secureWindow) {
                return true;
            }
        }
        return false;
    }

    private static List<ScreenRegion> defaultRegions(ScreenSnapshot snapshot) {
        int w = snapshot.dispW > 0 ? snapshot.dispW : 1080;
        int h = snapshot.dispH > 0 ? snapshot.dispH : 2400;
        int headerBottom = Math.max(1, h / 6);
        int footerTop = Math.max(headerBottom + 1, (h * 5) / 6);
        return List.of(
                new ScreenRegion("header", new UiRect(0, 0, w, headerBottom)),
                new ScreenRegion("content", new UiRect(0, headerBottom, w, footerTop)),
                new ScreenRegion("footer", new UiRect(0, footerTop, w, h)));
    }

    static double overlapRatio(UiRect box, UiRect node) {
        UiRect inter = box.intersect(node);
        if (inter.isEmpty()) {
            return 0.0;
        }
        long minArea = Math.min(box.area(), node.area());
        return minArea <= 0 ? 0.0 : (double) inter.area() / (double) minArea;
    }

    static String normalizeText(String s) {
        if (s == null || s.isBlank()) {
            return "";
        }
        String nfkc = Normalizer.normalize(s, Normalizer.Form.NFKC);
        return nfkc.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    static boolean textsAgree(String ocrNorm, String nodeNorm) {
        if (ocrNorm.equals(nodeNorm)) {
            return true;
        }
        // Allow containment when one label includes a subtitle or icon phrase, provided token overlap is strong.
        if (ocrNorm.length() >= 3 && nodeNorm.contains(ocrNorm)) {
            return true;
        }
        if (nodeNorm.length() >= 3 && ocrNorm.contains(nodeNorm)) {
            return true;
        }
        Set<String> a = Set.of(ocrNorm.split(" "));
        Set<String> b = Set.of(nodeNorm.split(" "));
        int shared = 0;
        for (String t : a) {
            if (b.contains(t)) {
                shared++;
            }
        }
        int denom = Math.max(a.size(), b.size());
        return denom > 0 && ((double) shared / denom) >= 0.75;
    }

    private static String cacheKey(String pkg, String ver, String sig) {
        return pkg + "|" + ver + "|" + sig;
    }

    private void putCache(String key, TreeTrustReport report) {
        cache.put(key, report);
        while (cache.size() > MAX_CACHE_ENTRIES) {
            String eldest = cache.keySet().iterator().next();
            cache.remove(eldest);
        }
        saveCache();
    }

    private void saveCache() {
        if (cacheFile == null) {
            return;
        }
        File parent = cacheFile.getParentFile();
        File tmp = new File(parent, cacheFile.getName() + ".tmp");
        try {
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("cannot create " + parent);
            }
            JSONObject root = new JSONObject();
            root.put("schema", SCHEMA);
            JSONArray entries = new JSONArray();
            for (TreeTrustReport r : cache.values()) {
                if (r.secureWindow) {
                    continue; // never persist secure window entries
                }
                JSONObject o = new JSONObject();
                o.put("pkg", r.packageName);
                o.put("ver", r.appVersion);
                o.put("sig", r.screenSignature);
                o.put("verdict", r.overallVerdict.name());
                o.put("route", r.overallRoute.name());
                o.put("contradicting", new JSONArray(r.contradictingNodeIds));
                JSONArray regs = new JSONArray();
                for (TreeTrustReport.RegionVerdict rv : r.regions) {
                    JSONObject ro = new JSONObject();
                    ro.put("id", rv.regionId());
                    ro.put("l", rv.bounds().left);
                    ro.put("t", rv.bounds().top);
                    ro.put("r", rv.bounds().right);
                    ro.put("b", rv.bounds().bottom);
                    ro.put("verdict", rv.verdict().name());
                    ro.put("route", rv.route().name());
                    ro.put("matched", rv.matchedNodes());
                    ro.put("contradicting", rv.contradictingNodes());
                    ro.put("missing", rv.missingOcrBoxes());
                    regs.put(ro);
                }
                o.put("regions", regs);
                entries.put(o);
            }
            root.put("entries", entries);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), cacheFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | JSONException e) {
            tmp.delete();
            auditEvent("tree_trust.cache_save_failed", Map.of("error", e.getClass().getSimpleName()));
        }
    }

    private void loadCache() {
        try {
            String raw = new String(Files.readAllBytes(cacheFile.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(raw);
            if (!SCHEMA.equals(root.optString("schema"))) {
                return;
            }
            JSONArray entries = root.getJSONArray("entries");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject o = entries.getJSONObject(i);
                String pkg = o.getString("pkg");
                String ver = o.getString("ver");
                String sig = o.getString("sig");
                ScreenSnapshot.TreeTrust verdict = ScreenSnapshot.TreeTrust.valueOf(o.getString("verdict"));
                TreeTrustReport.Route route = TreeTrustReport.Route.valueOf(o.getString("route"));
                Set<String> contra = new LinkedHashSet<>();
                JSONArray ca = o.optJSONArray("contradicting");
                for (int j = 0; ca != null && j < ca.length(); j++) {
                    contra.add(ca.getString(j));
                }
                List<TreeTrustReport.RegionVerdict> regs = new ArrayList<>();
                JSONArray ra = o.optJSONArray("regions");
                for (int j = 0; ra != null && j < ra.length(); j++) {
                    JSONObject ro = ra.getJSONObject(j);
                    regs.add(new TreeTrustReport.RegionVerdict(
                            ro.getString("id"),
                            new UiRect(ro.getInt("l"), ro.getInt("t"), ro.getInt("r"), ro.getInt("b")),
                            ScreenSnapshot.TreeTrust.valueOf(ro.getString("verdict")),
                            TreeTrustReport.Route.valueOf(ro.getString("route")),
                            ro.optInt("matched"),
                            ro.optInt("contradicting"),
                            ro.optInt("missing")));
                }
                cache.put(cacheKey(pkg, ver, sig),
                        new TreeTrustReport(pkg, ver, sig, false, true, verdict, route, regs, contra));
            }
        } catch (IOException | JSONException | IllegalArgumentException e) {
            cache.clear();
            auditEvent("tree_trust.cache_load_failed", Map.of("error", e.getClass().getSimpleName()));
        }
    }

    private void auditEvent(String event, Map<String, Object> extra) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(extra);
        audit.accept(line);
    }
}
