package com.vos.actuator.ui;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Actuator-owned per-app memory store (decisions 24 & 44, §3.9, M3-MEM-01, M3-TEACH-01).
 *
 * <p>Keyed by {@code package} + fuzzy {@link ScreenSnapshot.Signature} (never by app version —
 * {@code lastVerifiedVersion} is metadata only so app updates do not orphan notes). Stores text
 * and structural locators only, never pixels, never secure text. Only the actuator writes verified
 * or owner-taught routes; a route is dropped after 2 step mismatches or 1 failed done check.
 */
public final class AppMemory {
    public static final int MAX_CARD_BULLETS = 10;
    public static final int MAX_ROUTE_MISMATCHES = 2;

    /** Multi-locator for one element in a route step (survives minor UI refactors). */
    public static final class ElementLocator {
        public final String resourceId;
        public final String label;
        public final String role;

        public ElementLocator(String resourceId, String label, String role) {
            this.resourceId = resourceId == null ? "" : resourceId;
            this.label = label == null ? "" : label;
            this.role = role == null ? "" : role;
        }

        /** Resolves against a live snapshot: exact resourceId first, else normalized label + role. */
        public UiNode resolve(ScreenSnapshot snap) {
            if (!resourceId.isEmpty()) {
                for (UiNode n : snap.nodes) {
                    if (n.visible && n.enabled && resourceId.equals(n.resourceId)) {
                        return n;
                    }
                }
            }
            if (!label.isEmpty()) {
                String want = label.toLowerCase(Locale.ROOT);
                for (UiNode n : snap.nodes) {
                    if (n.visible && n.enabled && n.label().toLowerCase(Locale.ROOT).equals(want)
                            && (role.isEmpty() || role.equalsIgnoreCase(n.role))) {
                        return n;
                    }
                }
            }
            return null;
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("resource_id", resourceId).put("label", label).put("role", role);
        }

        static ElementLocator fromJson(JSONObject o) {
            return new ElementLocator(o.optString("resource_id", ""),
                    o.optString("label", ""), o.optString("role", ""));
        }
    }

    /** One step of an actuator-recorded or owner-taught route (rung 6). */
    public static final class RouteStep {
        public final String expectScreenSig;
        public final Set<String> expectStableIds;
        public final UiAction.Kind actionKind;
        public final ElementLocator locator;
        /** Optional named slot filled from the task parameters at replay time (decision 44). */
        public final String slotName;
        /** Fixed non-secret argument (e.g. toggle state "on"/"off" or scroll direction). */
        public final String arg;

        public RouteStep(String expectScreenSig, Set<String> expectStableIds, UiAction.Kind actionKind,
                ElementLocator locator, String slotName, String arg) {
            this.expectScreenSig = expectScreenSig == null ? "" : expectScreenSig;
            this.expectStableIds = expectStableIds == null ? Set.of() : Set.copyOf(expectStableIds);
            this.actionKind = actionKind;
            this.locator = locator;
            this.slotName = slotName;
            this.arg = arg;
        }

        public boolean matchesScreen(ScreenSnapshot snap) {
            if (expectScreenSig.equals(snap.signature.hash)) {
                return true;
            }
            if (!expectStableIds.isEmpty()) {
                ScreenSnapshot.Signature expected = new ScreenSnapshot.Signature(
                        snap.foregroundPackage, snap.activityName, snap.pageTitle, expectStableIds);
                return expected.jaccard(snap.signature) >= ScreenSnapshot.Signature.FUZZY_THRESHOLD;
            }
            return false;
        }

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("expect_sig", expectScreenSig);
            o.put("expect_ids", new JSONArray(new TreeSet<>(expectStableIds)));
            o.put("kind", actionKind.name());
            if (locator != null) {
                o.put("locator", locator.toJson());
            }
            if (slotName != null) {
                o.put("slot", slotName);
            }
            if (arg != null) {
                o.put("arg", arg);
            }
            return o;
        }

        static RouteStep fromJson(JSONObject o) throws JSONException {
            Set<String> ids = new TreeSet<>();
            JSONArray a = o.optJSONArray("expect_ids");
            if (a != null) {
                for (int i = 0; i < a.length(); i++) {
                    ids.add(a.getString(i));
                }
            }
            ElementLocator loc = o.has("locator") ? ElementLocator.fromJson(o.getJSONObject("locator")) : null;
            return new RouteStep(o.optString("expect_sig", ""), ids,
                    UiAction.Kind.valueOf(o.getString("kind")), loc,
                    o.isNull("slot") ? null : o.optString("slot", null),
                    o.isNull("arg") ? null : o.optString("arg", null));
        }
    }

    /** Verified or owner-taught route stored in actuator CE memory. */
    public static final class Route {
        public final String routeId;
        public final String pkg;
        public final String taskName;
        public final boolean taughtByOwner;
        public final List<RouteStep> steps;
        public final String lastVerifiedVersion;
        public int verifiedCount;
        public int mismatchCount;

        public Route(String routeId, String pkg, String taskName, boolean taughtByOwner,
                List<RouteStep> steps, String lastVerifiedVersion, int verifiedCount, int mismatchCount) {
            this.routeId = routeId;
            this.pkg = pkg;
            this.taskName = taskName;
            this.taughtByOwner = taughtByOwner;
            this.steps = List.copyOf(steps);
            this.lastVerifiedVersion = lastVerifiedVersion == null ? "" : lastVerifiedVersion;
            this.verifiedCount = verifiedCount;
            this.mismatchCount = mismatchCount;
        }

        JSONObject toJson() throws JSONException {
            JSONArray sa = new JSONArray();
            for (RouteStep s : steps) {
                sa.put(s.toJson());
            }
            return new JSONObject()
                    .put("route_id", routeId)
                    .put("pkg", pkg)
                    .put("task_name", taskName)
                    .put("taught", taughtByOwner)
                    .put("steps", sa)
                    .put("last_verified_version", lastVerifiedVersion)
                    .put("verified_count", verifiedCount)
                    .put("mismatch_count", mismatchCount);
        }

        static Route fromJson(JSONObject o) throws JSONException {
            List<RouteStep> steps = new ArrayList<>();
            JSONArray sa = o.getJSONArray("steps");
            for (int i = 0; i < sa.length(); i++) {
                steps.add(RouteStep.fromJson(sa.getJSONObject(i)));
            }
            return new Route(o.getString("route_id"), o.getString("pkg"), o.getString("task_name"),
                    o.optBoolean("taught", false), steps, o.optString("last_verified_version", ""),
                    o.optInt("verified_count", 1), o.optInt("mismatch_count", 0));
        }
    }

    /** Scored tip (active only once promoted by a passing run or owner approval). */
    public static final class Tip {
        public final String screenSig; // empty = package-wide
        public final String text;
        public int helped;
        public int hurt;
        public boolean active;

        public Tip(String screenSig, String text, int helped, int hurt, boolean active) {
            this.screenSig = screenSig == null ? "" : screenSig;
            this.text = text;
            this.helped = helped;
            this.hurt = hurt;
            this.active = active;
        }

        public int score() {
            return helped - 2 * hurt;
        }

        public boolean retired() {
            return hurt >= helped + 2;
        }
    }

    /** Retrieved per-step hints capped to ≤150 tokens (§3.9). */
    public record LookupResult(List<String> appCard, List<String> tips, ScreenSnapshot.TreeTrust treeTrust) {
        public String toPromptSnippet() {
            StringBuilder sb = new StringBuilder();
            for (String b : appCard) {
                sb.append("- ").append(b).append('\n');
            }
            for (String t : tips) {
                sb.append("* ").append(t).append('\n');
            }
            String s = sb.toString();
            return s.length() <= 600 ? s : s.substring(0, 600);
        }
    }

    private static final class PackageData {
        final List<String> card = new ArrayList<>();
        final List<Tip> tips = new ArrayList<>();
        final Map<String, ScreenSnapshot.TreeTrust> treeTrust = new LinkedHashMap<>();
        final Map<String, Route> routes = new LinkedHashMap<>();
    }

    private final File file;
    private final Map<String, PackageData> byPackage = new LinkedHashMap<>();

    public AppMemory(File file) {
        this.file = file;
        load();
    }

    /** Sets the per-app card bullets (capped at {@link #MAX_CARD_BULLETS}). */
    public synchronized void setAppCard(String pkg, List<String> bullets) {
        PackageData d = data(pkg);
        d.card.clear();
        for (String b : bullets) {
            if (b != null && !b.isBlank() && d.card.size() < MAX_CARD_BULLETS) {
                d.card.add(b.trim());
            }
        }
        save();
    }

    /** Proposes a candidate tip (inactive until promoted by a passing run or owner approval). */
    public synchronized void proposeTip(String pkg, String screenSig, String text, boolean ownerApproved) {
        if (text == null || text.isBlank()) {
            return;
        }
        PackageData d = data(pkg);
        d.tips.add(new Tip(screenSig, text.trim(), ownerApproved ? 1 : 0, 0, ownerApproved));
        save();
    }

    /** Marks a tip as having helped (promotes candidate → active) or hurt (retires if hurt ≥ helped+2). */
    public synchronized void scoreTip(String pkg, String text, boolean helped) {
        PackageData d = byPackage.get(pkg);
        if (d == null) {
            return;
        }
        for (Tip t : d.tips) {
            if (t.text.equals(text)) {
                if (helped) {
                    t.helped++;
                    t.active = true;
                } else {
                    t.hurt++;
                }
                break;
            }
        }
        d.tips.removeIf(Tip::retired);
        save();
    }

    /** Caches the decision-38 tree-trust verdict for a screen signature. */
    public synchronized void setTreeTrust(String pkg, String screenSig, ScreenSnapshot.TreeTrust trust) {
        data(pkg).treeTrust.put(screenSig, trust);
        save();
    }

    /** Stores an actuator-verified or owner-taught route (session cannot call this directly). */
    public synchronized void saveVerifiedRoute(Route route) {
        data(route.pkg).routes.put(route.routeId, route);
        save();
    }

    /** Looks up a matching route for {@code pkg} and {@code taskName} whose first step matches {@code snap}. */
    public synchronized Route matchRoute(String pkg, String taskName, ScreenSnapshot snap) {
        PackageData d = byPackage.get(pkg);
        if (d == null) {
            return null;
        }
        String want = taskName == null ? "" : taskName.trim().toLowerCase(Locale.ROOT);
        for (Route r : d.routes.values()) {
            if (!r.steps.isEmpty() && r.taskName.trim().toLowerCase(Locale.ROOT).equals(want)
                    && r.steps.get(0).matchesScreen(snap)) {
                return r;
            }
        }
        return null;
    }

    /** Records a route step mismatch (drops route after 2) or an end-oracle failure (drops immediately). */
    public synchronized boolean recordRouteOutcome(String pkg, String routeId, boolean oraclePassed, boolean stepMismatch) {
        PackageData d = byPackage.get(pkg);
        if (d == null) {
            return false;
        }
        Route r = d.routes.get(routeId);
        if (r == null) {
            return false;
        }
        if (!oraclePassed) {
            d.routes.remove(routeId);
            save();
            return false;
        }
        if (stepMismatch) {
            r.mismatchCount++;
            if (r.mismatchCount >= MAX_ROUTE_MISMATCHES) {
                d.routes.remove(routeId);
                save();
                return false;
            }
        } else {
            r.verifiedCount++;
            r.mismatchCount = 0;
        }
        save();
        return true;
    }

    /** Per-step lookup returning app card + top 3 active tips + cached tree-trust verdict. */
    public synchronized LookupResult lookup(String pkg, ScreenSnapshot.Signature sig) {
        PackageData d = byPackage.get(pkg);
        if (d == null) {
            return new LookupResult(List.of(), List.of(), ScreenSnapshot.TreeTrust.TREE_PARTIAL);
        }
        List<Tip> matching = new ArrayList<>();
        for (Tip t : d.tips) {
            if (t.active && !t.retired() && (t.screenSig.isEmpty() || t.screenSig.equals(sig.hash))) {
                matching.add(t);
            }
        }
        matching.sort(Comparator.comparingInt(Tip::score).reversed());
        List<String> tipTexts = new ArrayList<>();
        for (int i = 0; i < Math.min(3, matching.size()); i++) {
            tipTexts.add(matching.get(i).text);
        }
        ScreenSnapshot.TreeTrust trust = d.treeTrust.getOrDefault(sig.hash, ScreenSnapshot.TreeTrust.TREE_PARTIAL);
        return new LookupResult(List.copyOf(d.card), List.copyOf(tipTexts), trust);
    }

    /** Purges all memory for {@code pkg} (owner delete or app uninstall). */
    public synchronized boolean purgePackage(String pkg) {
        boolean removed = byPackage.remove(pkg) != null;
        if (removed) {
            save();
        }
        return removed;
    }

    public synchronized Set<String> packages() {
        return Collections.unmodifiableSet(new TreeSet<>(byPackage.keySet()));
    }

    private PackageData data(String pkg) {
        return byPackage.computeIfAbsent(pkg, k -> new PackageData());
    }

    private void load() {
        if (file == null || !file.isFile()) {
            return;
        }
        try {
            JSONObject root = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            JSONObject pkgs = root.optJSONObject("packages");
            if (pkgs == null) {
                return;
            }
            for (var it = pkgs.keys(); it.hasNext(); ) {
                String pkg = it.next();
                JSONObject po = pkgs.getJSONObject(pkg);
                PackageData d = data(pkg);
                JSONArray card = po.optJSONArray("card");
                if (card != null) {
                    for (int i = 0; i < card.length(); i++) {
                        d.card.add(card.getString(i));
                    }
                }
                JSONArray tips = po.optJSONArray("tips");
                if (tips != null) {
                    for (int i = 0; i < tips.length(); i++) {
                        JSONObject to = tips.getJSONObject(i);
                        d.tips.add(new Tip(to.optString("sig", ""), to.getString("text"),
                                to.optInt("helped", 0), to.optInt("hurt", 0), to.optBoolean("active", false)));
                    }
                }
                JSONObject trust = po.optJSONObject("tree_trust");
                if (trust != null) {
                    for (var tit = trust.keys(); tit.hasNext(); ) {
                        String sig = tit.next();
                        d.treeTrust.put(sig, ScreenSnapshot.TreeTrust.valueOf(trust.getString(sig)));
                    }
                }
                JSONArray routes = po.optJSONArray("routes");
                if (routes != null) {
                    for (int i = 0; i < routes.length(); i++) {
                        Route r = Route.fromJson(routes.getJSONObject(i));
                        d.routes.put(r.routeId, r);
                    }
                }
            }
        } catch (IOException | JSONException | IllegalArgumentException ignored) {
            byPackage.clear();
        }
    }

    private void save() {
        if (file == null) {
            return;
        }
        try {
            JSONObject pkgs = new JSONObject();
            for (Map.Entry<String, PackageData> e : byPackage.entrySet()) {
                PackageData d = e.getValue();
                JSONObject po = new JSONObject();
                po.put("card", new JSONArray(d.card));
                JSONArray tips = new JSONArray();
                for (Tip t : d.tips) {
                    tips.put(new JSONObject().put("sig", t.screenSig).put("text", t.text)
                            .put("helped", t.helped).put("hurt", t.hurt).put("active", t.active));
                }
                po.put("tips", tips);
                JSONObject trust = new JSONObject();
                for (Map.Entry<String, ScreenSnapshot.TreeTrust> te : d.treeTrust.entrySet()) {
                    trust.put(te.getKey(), te.getValue().name());
                }
                po.put("tree_trust", trust);
                JSONArray routes = new JSONArray();
                for (Route r : d.routes.values()) {
                    routes.put(r.toJson());
                }
                po.put("routes", routes);
                pkgs.put(e.getKey(), po);
            }
            JSONObject root = new JSONObject().put("v", 1).put("packages", pkgs);
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                return;
            }
            File tmp = new File(parent, file.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JSONException ignored) {
            // in-memory store continues serving this process
        }
    }
}
