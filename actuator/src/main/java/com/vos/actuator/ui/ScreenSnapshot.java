package com.vos.actuator.ui;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * One-epoch screen observation captured by the actuator after {@link ScreenSettler} reports settled
 * (§3.13 stage 2). Carries the window-owner map (decision 32), system insets, masks, display
 * geometry, pruned node tree, and fuzzy {@link Signature} for {@link AppMemory} and route replay.
 */
public final class ScreenSnapshot {
    public enum TreeTrust { TREE_OK, TREE_PARTIAL, TREE_BLIND }

    public static final class Insets {
        public final int top;
        public final int bottom;
        public final int left;
        public final int right;

        public Insets(int top, int bottom, int left, int right) {
            this.top = Math.max(0, top);
            this.bottom = Math.max(0, bottom);
            this.left = Math.max(0, left);
            this.right = Math.max(0, right);
        }

        public static final Insets ZERO = new Insets(0, 0, 0, 0);

        public boolean contains(int x, int y, int dispW, int dispH) {
            return y < top || y >= dispH - bottom || x < left || x >= dispW - right;
        }
    }

    public static final class WindowInfo {
        public final int windowId;
        /** Owning package, or null/empty when unattributed (decision 32: out of scope). */
        public final String pkg;
        public final String type; // application | system | input_method | overlay | bubble
        public final UiRect bounds;
        public final boolean secure;
        /** Higher layer renders on top (z-order). */
        public final int layer;
        /** The session's {@code CloudMinimizer.WindowKind}; derived from {@link #type} when not given. */
        public final WindowObservationCodec.WindowKind kind;
        /** Bounded, redacted text snippets (empty for secure windows or when not captured). */
        public final List<String> texts;

        public WindowInfo(int windowId, String pkg, String type, UiRect bounds, boolean secure, int layer) {
            this(windowId, pkg, type, bounds, secure, layer, null, null);
        }

        /**
         * Full multi-window entry: {@code kind} null derives it from {@code type}; {@code texts} null is
         * empty, and a secure window never keeps text.
         */
        public WindowInfo(int windowId, String pkg, String type, UiRect bounds, boolean secure, int layer,
                WindowObservationCodec.WindowKind kind, List<String> texts) {
            this.windowId = windowId;
            this.pkg = pkg;
            this.type = type == null ? "application" : type;
            this.bounds = bounds;
            this.secure = secure;
            this.layer = layer;
            this.kind = kind != null ? kind : WindowObservationCodec.kindForLegacyType(this.type);
            this.texts = secure || texts == null
                    ? List.of() : Collections.unmodifiableList(new ArrayList<>(texts));
        }
    }

    public static final class MaskRect {
        public final UiRect rect;
        public final String kind; // ime | other_window | notif | secure | finance_row

        public MaskRect(UiRect rect, String kind) {
            this.rect = rect;
            this.kind = kind;
        }
    }

    /**
     * Fuzzy screen signature (decision 24, agentic-nav-workflow §B.1):
     * {@code h(package, activity, norm(title), sorted(stable_ids))[:12]} plus the stable id set for
     * Jaccard similarity ({@code >= 0.6} matches the same screen class across small layout updates).
     */
    public static final class Signature {
        public static final double FUZZY_THRESHOLD = 0.6;

        public final String pkg;
        public final String activity;
        public final String title;
        public final Set<String> stableIds;
        public final String hash;

        public Signature(String pkg, String activity, String title, Set<String> stableIds) {
            this.pkg = pkg == null ? "" : pkg;
            this.activity = activity == null ? "" : activity;
            this.title = normalize(title);
            this.stableIds = Collections.unmodifiableSet(new TreeSet<>(stableIds));
            this.hash = computeHash(this.pkg, this.activity, this.title, this.stableIds);
        }

        public double jaccard(Signature other) {
            if (other == null || !pkg.equals(other.pkg)) {
                return 0.0;
            }
            if (stableIds.isEmpty() && other.stableIds.isEmpty()) {
                return activity.equals(other.activity) && title.equals(other.title) ? 1.0 : 0.0;
            }
            int inter = 0;
            for (String s : stableIds) {
                if (other.stableIds.contains(s)) {
                    inter++;
                }
            }
            int union = stableIds.size() + other.stableIds.size() - inter;
            return union == 0 ? 0.0 : (double) inter / union;
        }

        public boolean matchesFuzzy(Signature other) {
            if (other == null || !pkg.equals(other.pkg)) {
                return false;
            }
            if (hash.equals(other.hash)) {
                return true;
            }
            if (!activity.isEmpty() && !other.activity.isEmpty() && !activity.equals(other.activity)) {
                return false;
            }
            return jaccard(other) >= FUZZY_THRESHOLD;
        }

        private static String computeHash(String pkg, String act, String title, Set<String> ids) {
            StringBuilder sb = new StringBuilder();
            sb.append(pkg).append('|').append(act).append('|').append(title).append('|');
            for (String id : ids) {
                sb.append(id).append(',');
            }
            try {
                byte[] d = MessageDigest.getInstance("SHA-256")
                        .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder(12);
                for (int i = 0; i < 6; i++) {
                    hex.append(Character.forDigit((d[i] >> 4) & 0xf, 16))
                            .append(Character.forDigit(d[i] & 0xf, 16));
                }
                return hex.toString();
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        private static String normalize(String s) {
            if (s == null) {
                return "";
            }
            return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
        }
    }

    /**
     * Compact, token-efficient element list sent to {@code ui_step} (§3.13 stage 7). Caps at
     * {@link #MAX_ELEMENTS}, strips IME/out-of-scope windows, and masks secure/password text.
     */
    public static final class PrunedObservation {
        public static final int MAX_ELEMENTS = 80;

        public final List<UiNode> elements;
        public final int droppedCount;
        public final String promptText;

        PrunedObservation(List<UiNode> elements, int droppedCount, String promptText) {
            this.elements = Collections.unmodifiableList(elements);
            this.droppedCount = droppedCount;
            this.promptText = promptText;
        }
    }

    public final long treeGen;
    /** Monotonic actuator capture epoch used to bind {@code setText} to the exact checked snapshot. */
    public final long captureEpoch;
    public final long capturedUptimeMs;
    public final String foregroundPackage;
    /** Verified browser hostname when foreground is Vanadium/browser, else null. */
    public final String activeDomain;
    public final String activityName;
    public final String pageTitle;
    public final int natW;
    public final int natH;
    public final int rotation;
    public final int dispW;
    public final int dispH;
    public final int densityDpi;
    public final Insets insets;
    public final List<WindowInfo> windows;
    public final List<MaskRect> masks;
    public final List<UiNode> nodes;
    public final boolean busyIndicatorVisible;
    public final String mediaState;
    public final Signature signature;
    private final Map<String, UiNode> nodesById;

    private ScreenSnapshot(Builder b) {
        this.treeGen = b.treeGen;
        this.captureEpoch = b.captureEpoch;
        this.capturedUptimeMs = b.capturedUptimeMs;
        this.foregroundPackage = b.foregroundPackage == null ? "" : b.foregroundPackage;
        this.activeDomain = b.activeDomain;
        this.activityName = b.activityName == null ? "" : b.activityName;
        this.pageTitle = b.pageTitle == null ? "" : b.pageTitle;
        this.natW = b.natW;
        this.natH = b.natH;
        this.rotation = b.rotation;
        this.dispW = b.dispW;
        this.dispH = b.dispH;
        this.densityDpi = b.densityDpi;
        this.insets = b.insets == null ? Insets.ZERO : b.insets;
        this.windows = Collections.unmodifiableList(new ArrayList<>(b.windows));
        this.masks = Collections.unmodifiableList(new ArrayList<>(b.masks));
        this.nodes = Collections.unmodifiableList(new ArrayList<>(b.nodes));
        this.busyIndicatorVisible = b.busyIndicatorVisible;
        this.mediaState = b.mediaState;
        Map<String, UiNode> byId = new LinkedHashMap<>();
        for (UiNode n : this.nodes) {
            byId.put(n.id, n);
        }
        this.nodesById = Collections.unmodifiableMap(byId);
        this.signature = computeSignature(this.foregroundPackage, this.activityName, this.pageTitle, this.nodes);
    }

    public UiNode nodeById(String id) {
        return id == null ? null : nodesById.get(id);
    }

    /** Topmost window (highest layer) containing display point (x, y), or null if none. */
    public WindowInfo windowAt(int x, int y) {
        WindowInfo best = null;
        for (WindowInfo w : windows) {
            if (w.bounds.contains(x, y) && (best == null || w.layer >= best.layer)) {
                best = w;
            }
        }
        return best;
    }

    /**
     * Builds the compact observation text for {@code ui_step}: filters to {@code allowedPackages}
     * (plus the foreground task app), removes invisible/empty container noise, deduplicates identical
     * text lines, redacts secure/password text, and formats with coarse screen buckets.
     */
    public PrunedObservation pruneForModel(Set<String> allowedPackages) {
        return pruneForModel(allowedPackages, null);
    }

    /**
     * Builds the compact observation text for {@code ui_step}: filters to {@code allowedPackages},
     * removes invisible/empty container noise, deduplicates identical text lines, redacts
     * secure/password/OTP nodes and any node matched by {@code vaultFilledRedactor} (so filled vault
     * values never echo back to the session), and formats with coarse screen buckets.
     */
    public PrunedObservation pruneForModel(Set<String> allowedPackages,
            Predicate<UiNode> vaultFilledRedactor) {
        List<UiNode> kept = new ArrayList<>();
        Set<String> dedupe = new HashSet<>();
        int dropped = 0;
        for (UiNode n : nodes) {
            if (!n.visible || n.bounds.isEmpty()) {
                continue;
            }
            if (allowedPackages != null && !allowedPackages.isEmpty()
                    && (n.windowPkg == null || !allowedPackages.contains(n.windowPkg))) {
                continue;
            }
            String label = (vaultFilledRedactor != null && vaultFilledRedactor.test(n))
                    ? "[vault_filled]" : n.safeLabel();
            boolean meaningful = n.isInteractive() || n.scrollable || !label.isEmpty();
            if (!meaningful) {
                continue;
            }
            String dedupeKey = n.role + "|" + label + "|" + n.bounds + "|" + n.isInteractive();
            if (!dedupe.add(dedupeKey)) {
                continue;
            }
            if (kept.size() < PrunedObservation.MAX_ELEMENTS) {
                kept.add(n);
            } else {
                dropped++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("app=").append(foregroundPackage);
        if (!pageTitle.isEmpty()) {
            sb.append(" title=\"").append(pageTitle).append('"');
        }
        if (activeDomain != null && !activeDomain.isEmpty()) {
            sb.append(" domain=").append(activeDomain);
        }
        sb.append(" sig=").append(signature.hash).append('\n');
        for (UiNode n : kept) {
            sb.append('[').append(n.id).append("] ").append(n.role);
            String label = (vaultFilledRedactor != null && vaultFilledRedactor.test(n))
                    ? "[vault_filled]" : n.safeLabel();
            if (!label.isEmpty()) {
                sb.append(" \"").append(label.replace('\n', ' ')).append('"');
            }
            if (n.checkable) {
                sb.append(n.checked ? " [checked=on]" : " [checked=off]");
            }
            if (n.editable) {
                sb.append(n.password ? " [editable,password]"
                        : (n.otpHint ? " [editable,otp]" : " [editable]"));
            }
            if (!n.enabled) {
                sb.append(" [disabled]");
            }
            if (n.scrollable) {
                sb.append(" [scrollable]");
            }
            sb.append(" @").append(bucket(n.bounds, dispW, dispH)).append('\n');
        }
        if (dropped > 0) {
            sb.append("(+").append(dropped).append(" more elements omitted)\n");
        }
        return new PrunedObservation(kept, dropped, sb.toString());
    }

    private static String bucket(UiRect r, int w, int h) {
        if (w <= 0 || h <= 0) {
            return "mid";
        }
        int cx = r.centerX();
        int cy = r.centerY();
        String v = cy < h / 3 ? "top" : (cy < (2 * h) / 3 ? "mid" : "bot");
        String hz = cx < w / 3 ? "left" : (cx < (2 * w) / 3 ? "center" : "right");
        return v + "-" + hz;
    }

    /**
     * Collects up to 20 stable non-repeating resource IDs of interactive nodes for {@link Signature},
     * dropping list-row IDs that repeat across rows (agentic-nav-workflow §B.1).
     */
    private static Signature computeSignature(String pkg, String activity, String title, List<UiNode> nodes) {
        Map<String, Integer> counts = new HashMap<>();
        for (UiNode n : nodes) {
            if (n.visible && n.isInteractive() && !n.resourceId.isEmpty()
                    && (pkg.isEmpty() || pkg.equals(n.windowPkg))) {
                counts.merge(n.resourceId, 1, Integer::sum);
            }
        }
        TreeSet<String> stable = new TreeSet<>();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() == 1) {
                stable.add(e.getKey());
            }
        }
        Set<String> capped = new TreeSet<>();
        for (String id : stable) {
            if (capped.size() >= 20) {
                break;
            }
            capped.add(id);
        }
        return new Signature(pkg, activity, title, capped);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private long treeGen = 1;
        private long captureEpoch = 0;
        private long capturedUptimeMs;
        private String foregroundPackage = "";
        private String activeDomain;
        private String activityName = "";
        private String pageTitle = "";
        private int natW = 1080;
        private int natH = 2400;
        private int rotation = 0;
        private int dispW = 1080;
        private int dispH = 2400;
        private int densityDpi = 420;
        private Insets insets = Insets.ZERO;
        private final List<WindowInfo> windows = new ArrayList<>();
        private final List<MaskRect> masks = new ArrayList<>();
        private final List<UiNode> nodes = new ArrayList<>();
        private boolean busyIndicatorVisible;
        private String mediaState;

        public Builder treeGen(long v) { this.treeGen = v; return this; }
        public Builder captureEpoch(long v) { this.captureEpoch = v; return this; }
        public Builder capturedUptimeMs(long v) { this.capturedUptimeMs = v; return this; }
        public Builder foregroundPackage(String v) { this.foregroundPackage = v; return this; }
        public Builder activeDomain(String v) { this.activeDomain = v; return this; }
        public Builder activityName(String v) { this.activityName = v; return this; }
        public Builder pageTitle(String v) { this.pageTitle = v; return this; }
        public Builder naturalSize(int w, int h) { this.natW = w; this.natH = h; return this; }
        public Builder rotation(int r) { this.rotation = r; return this; }
        public Builder displaySize(int w, int h) { this.dispW = w; this.dispH = h; return this; }
        public Builder densityDpi(int dpi) { this.densityDpi = dpi; return this; }
        public Builder insets(Insets v) { this.insets = v; return this; }
        public Builder addWindow(WindowInfo w) { this.windows.add(w); return this; }
        public Builder addMask(MaskRect m) { this.masks.add(m); return this; }
        public Builder addNode(UiNode n) { this.nodes.add(n); return this; }
        public Builder busyIndicatorVisible(boolean v) { this.busyIndicatorVisible = v; return this; }
        public Builder mediaState(String v) { this.mediaState = v; return this; }

        public ScreenSnapshot build() {
            return new ScreenSnapshot(this);
        }
    }
}
