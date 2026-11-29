package com.vos.session.privacy;

import com.vos.ipc.HighRiskRedactor;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Cloud upload minimization for multi-window screen observations (decision 33, M3-PRIV-03 #98).
 *
 * <p>Before any screen observation reaches a cloud model:
 * <ul>
 *   <li>Every out-of-scope window (split-screen chat apps, floating bubbles, heads-up
 *       notifications, overlays, IME, system bars, and {@code FLAG_SECURE} windows) has 100% of
 *       its text stripped — 0 chat or bubble text uploaded.</li>
 *   <li>Image upload is cropped strictly to the in-scope task window bounds, and every higher-layer
 *       overlapping out-of-scope / bubble / secure window produces an explicit {@link MaskBox}
 *       relative to the crop — 0 other-window pixels uploaded.</li>
 *   <li>Retained text is passed through {@link HighRiskRedactor} against any released high-risk
 *       strings so sensitive codes never leave the device.</li>
 * </ul>
 */
public final class CloudMinimizer {
    public enum WindowKind {
        APPLICATION,
        SPLIT_SCREEN,
        BUBBLE,
        OVERLAY,
        NOTIFICATION,
        IME,
        SYSTEM
    }

    /** Display-frame pixel rectangle {@code [left, right) x [top, bottom)}. */
    public record Rect(int left, int top, int right, int bottom) {
        public Rect {
            int l = Math.min(left, right);
            int r = Math.max(left, right);
            int t = Math.min(top, bottom);
            int b = Math.max(top, bottom);
            left = l;
            top = t;
            right = r;
            bottom = b;
        }

        public int width() {
            return right - left;
        }

        public int height() {
            return bottom - top;
        }

        public boolean isEmpty() {
            return width() <= 0 || height() <= 0;
        }

        public Rect intersect(Rect other) {
            int l = Math.max(left, other.left);
            int t = Math.max(top, other.top);
            int r = Math.min(right, other.right);
            int b = Math.min(bottom, other.bottom);
            if (r <= l || b <= t) {
                return new Rect(0, 0, 0, 0);
            }
            return new Rect(l, t, r, b);
        }

        public Rect translate(int dx, int dy) {
            return new Rect(left + dx, top + dy, right + dx, bottom + dy);
        }
    }

    /** One visible window in the display stack (higher {@code layer} renders on top). */
    public record WindowObservation(
            int windowId,
            String packageName,
            WindowKind kind,
            int layer,
            Rect bounds,
            boolean secure,
            List<String> textElements) {
        public WindowObservation {
            packageName = packageName == null ? "" : packageName.trim();
            kind = kind == null ? WindowKind.APPLICATION : kind;
            bounds = bounds == null ? new Rect(0, 0, 0, 0) : bounds;
            textElements = textElements == null ? List.of() : List.copyOf(textElements);
        }
    }

    /** Region inside {@code cropRect} that must be masked out before pixel upload. */
    public record MaskBox(Rect localBounds, String reason, String maskedPackage) { }

    /** Minimized payload ready for cloud upload (with 0 out-of-scope text or pixels). */
    public record MinimizedPayload(
            List<String> allowedPackagesIncluded,
            List<String> retainedTextElements,
            Rect cropRect,
            List<MaskBox> maskBoxes,
            int strippedWindowCount,
            int strippedTextCount,
            int redactionCount,
            int textBytes,
            Map<String, Object> auditSummary) { }

    /**
     * Minimizes {@code windows} strictly to {@code allowedTaskPackages}.
     *
     * <p>Bubbles, notifications, overlays, IMEs, system windows, and secure windows are ALWAYS
     * stripped even if their package name appears in {@code allowedTaskPackages}.
     */
    public MinimizedPayload minimize(
            Set<String> allowedTaskPackages,
            List<WindowObservation> windows,
            List<HighRiskRedactor.Released> releasedHighRisk) {
        Set<String> allowed = allowedTaskPackages == null ? Set.of() : allowedTaskPackages;
        List<WindowObservation> all = windows == null ? List.of() : windows;
        List<HighRiskRedactor.Released> released = releasedHighRisk == null ? List.of() : releasedHighRisk;

        List<WindowObservation> keptWindows = new ArrayList<>();
        List<WindowObservation> strippedWindows = new ArrayList<>();

        for (WindowObservation w : all) {
            boolean eligibleKind = (w.kind() == WindowKind.APPLICATION || w.kind() == WindowKind.SPLIT_SCREEN);
            boolean inScope = eligibleKind && !w.secure()
                    && !w.packageName().isEmpty() && allowed.contains(w.packageName());
            if (inScope) {
                keptWindows.add(w);
            } else {
                strippedWindows.add(w);
            }
        }

        // Union bounding box strictly across in-scope windows (never includes out-of-scope split-screen windows).
        Rect crop = null;
        int minKeptLayer = Integer.MAX_VALUE;
        List<String> keptPkgs = new ArrayList<>();
        List<String> retainedTexts = new ArrayList<>();
        int redactions = 0;

        for (WindowObservation w : keptWindows) {
            if (!keptPkgs.contains(w.packageName())) {
                keptPkgs.add(w.packageName());
            }
            if (!w.bounds().isEmpty()) {
                crop = crop == null
                        ? w.bounds()
                        : new Rect(
                                Math.min(crop.left(), w.bounds().left()),
                                Math.min(crop.top(), w.bounds().top()),
                                Math.max(crop.right(), w.bounds().right()),
                                Math.max(crop.bottom(), w.bounds().bottom()));
            }
            minKeptLayer = Math.min(minKeptLayer, w.layer());
            for (String raw : w.textElements()) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                HighRiskRedactor.Result r = HighRiskRedactor.redact(raw, released);
                redactions += r.count();
                retainedTexts.add(r.text());
            }
        }

        int strippedTexts = 0;
        List<MaskBox> masks = new ArrayList<>();
        for (WindowObservation w : strippedWindows) {
            strippedTexts += w.textElements().size();
            // Any stripped window overlapping the crop (e.g. floating bubble, overlay, IME, secure pane)
            // gets an explicit local mask box so zero pixels from that window are uploaded.
            if (crop != null && !w.bounds().isEmpty() && (w.layer() >= minKeptLayer || w.secure())) {
                Rect overlap = crop.intersect(w.bounds());
                if (!overlap.isEmpty()) {
                    Rect local = overlap.translate(-crop.left(), -crop.top());
                    String reason = w.secure() ? "secure" : w.kind().name().toLowerCase(java.util.Locale.ROOT);
                    masks.add(new MaskBox(local, reason, w.packageName()));
                }
            }
        }

        int textBytes = 0;
        for (String t : retainedTexts) {
            textBytes += t.getBytes(StandardCharsets.UTF_8).length;
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("event", "privacy.cloud_minimized");
        summary.put("kept_windows", keptWindows.size());
        summary.put("stripped_windows", strippedWindows.size());
        summary.put("stripped_texts", strippedTexts);
        summary.put("mask_boxes", masks.size());
        summary.put("redactions", redactions);
        summary.put("text_bytes", textBytes);

        return new MinimizedPayload(
                List.copyOf(keptPkgs),
                List.copyOf(retainedTexts),
                crop == null ? new Rect(0, 0, 0, 0) : crop,
                List.copyOf(masks),
                strippedWindows.size(),
                strippedTexts,
                redactions,
                textBytes,
                Collections.unmodifiableMap(summary));
    }
}
