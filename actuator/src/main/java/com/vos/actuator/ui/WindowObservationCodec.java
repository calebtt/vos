package com.vos.actuator.ui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Pure-JVM multi-window metadata helpers for the {@code observeScreen} observation (decision 32).
 *
 * <p>Maps {@code AccessibilityWindowInfo} types to the session's {@code CloudMinimizer.WindowKind} names and
 * serializes {@link ScreenSnapshot.WindowInfo} entries into the {@code windows} array read by the session's
 * {@code UiObservationSanitizer.parseWindow}: {@code window_id}, {@code package}, {@code kind}, {@code layer},
 * {@code bounds} {@code [l, t, r, b]}, {@code secure} and {@code text}.
 *
 * <p>Text crosses the binder only for windows whose package is in the task scope and that are not secure:
 * those are the only windows whose nodes can appear in {@code observation_text}, so the session needs their
 * snippets to scrub lines of a window it strips (an in-scope overlay or bubble). Out-of-scope and secure
 * windows carry an empty {@code text} array.
 */
public final class WindowObservationCodec {
    /** The session's {@code CloudMinimizer.WindowKind}, by name. */
    public enum WindowKind { APPLICATION, SPLIT_SCREEN, BUBBLE, OVERLAY, NOTIFICATION, IME, SYSTEM }

    // AccessibilityWindowInfo.TYPE_* (framework constants; TimerFireAndMultiWindowTest pins them).
    public static final int TYPE_APPLICATION = 1;
    public static final int TYPE_INPUT_METHOD = 2;
    public static final int TYPE_SYSTEM = 3;
    public static final int TYPE_ACCESSIBILITY_OVERLAY = 4;
    public static final int TYPE_SPLIT_SCREEN_DIVIDER = 5;
    public static final int TYPE_MAGNIFICATION_OVERLAY = 6;

    /** Most text snippets kept per window. */
    public static final int MAX_SNIPPETS = 8;
    /** Most characters kept per snippet. */
    public static final int MAX_SNIPPET_CHARS = 80;

    private static final String SYSTEM_UI = "com.android.systemui";

    private WindowObservationCodec() { }

    /**
     * The window kind for an {@code AccessibilityWindowInfo}. Application windows are {@code SPLIT_SCREEN}
     * while a split-screen divider is on screen, {@code OVERLAY} in picture-in-picture, and {@code SYSTEM}
     * when owned by System UI (bubbles' expanded views and the shade live there). A System UI system window
     * titled as the notification shade is {@code NOTIFICATION}. Unknown types fail closed to {@code OVERLAY}.
     */
    public static WindowKind kindFor(int a11yType, String pkg, String title, boolean splitScreenActive,
            boolean pictureInPicture) {
        String t = title == null ? "" : title.toLowerCase(Locale.ROOT);
        switch (a11yType) {
            case TYPE_APPLICATION:
                if (SYSTEM_UI.equals(pkg)) {
                    return t.contains("bubble") ? WindowKind.BUBBLE : WindowKind.SYSTEM;
                }
                if (pictureInPicture) {
                    return WindowKind.OVERLAY;
                }
                return splitScreenActive ? WindowKind.SPLIT_SCREEN : WindowKind.APPLICATION;
            case TYPE_INPUT_METHOD:
                return WindowKind.IME;
            case TYPE_SYSTEM:
                return t.contains("notification") ? WindowKind.NOTIFICATION : WindowKind.SYSTEM;
            case TYPE_SPLIT_SCREEN_DIVIDER:
                return WindowKind.SYSTEM;
            case TYPE_ACCESSIBILITY_OVERLAY:
            case TYPE_MAGNIFICATION_OVERLAY:
            default:
                return WindowKind.OVERLAY;
        }
    }

    /** The legacy lower-case {@link ScreenSnapshot.WindowInfo#type} string for a kind. */
    public static String legacyType(WindowKind kind) {
        if (kind == null) {
            return "overlay";
        }
        return switch (kind) {
            case APPLICATION, SPLIT_SCREEN -> "application";
            case IME -> "input_method";
            case SYSTEM, NOTIFICATION -> "system";
            case BUBBLE -> "bubble";
            case OVERLAY -> "overlay";
        };
    }

    /** The kind for a legacy {@link ScreenSnapshot.WindowInfo#type} string; unknown fails closed to OVERLAY. */
    public static WindowKind kindForLegacyType(String type) {
        String t = type == null ? "application" : type.trim().toLowerCase(Locale.ROOT);
        return switch (t) {
            case "application", "" -> WindowKind.APPLICATION;
            case "split_screen" -> WindowKind.SPLIT_SCREEN;
            case "input_method", "ime" -> WindowKind.IME;
            case "system" -> WindowKind.SYSTEM;
            case "notification" -> WindowKind.NOTIFICATION;
            case "bubble" -> WindowKind.BUBBLE;
            default -> WindowKind.OVERLAY;
        };
    }

    /**
     * Bounded, redacted text snippets for one window: at most {@link #MAX_SNIPPETS} distinct visible labels
     * of at most {@link #MAX_SNIPPET_CHARS} characters, single-line. A secure window yields none; editable
     * nodes (typed or vault-filled values) and secure/password/OTP nodes are skipped.
     */
    public static List<String> snippets(List<UiNode> windowNodes, boolean secureWindow) {
        if (secureWindow || windowNodes == null || windowNodes.isEmpty()) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (UiNode n : windowNodes) {
            if (out.size() >= MAX_SNIPPETS) {
                break;
            }
            if (n == null || !n.visible || n.editable || n.secureWindow || n.password
                    || n.secretAutofillHint || n.otpHint) {
                continue;
            }
            String s = clip(n.label());
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(out));
    }

    /** Single-line, trimmed, at most {@link #MAX_SNIPPET_CHARS} characters. */
    static String clip(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        if (s.length() > MAX_SNIPPET_CHARS) {
            s = s.substring(0, MAX_SNIPPET_CHARS).trim();
        }
        return s;
    }

    /** One {@code windows} entry in the {@code UiObservationSanitizer.parseWindow} schema. */
    public static JSONObject toJson(ScreenSnapshot.WindowInfo w, Set<String> allowedPackages) throws JSONException {
        String pkg = w.pkg == null ? "" : w.pkg;
        UiRect b = w.bounds == null ? new UiRect(0, 0, 0, 0) : w.bounds;
        JSONObject o = new JSONObject();
        o.put("window_id", w.windowId);
        o.put("package", pkg);
        o.put("kind", (w.kind == null ? WindowKind.OVERLAY : w.kind).name());
        o.put("layer", w.layer);
        o.put("bounds", new JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom));
        o.put("secure", w.secure);
        JSONArray text = new JSONArray();
        boolean inScope = !pkg.isEmpty() && allowedPackages != null && allowedPackages.contains(pkg);
        if (inScope && !w.secure && w.texts != null) {
            int n = 0;
            for (String s : w.texts) {
                if (n >= MAX_SNIPPETS) {
                    break;
                }
                String c = clip(s);
                if (!c.isEmpty()) {
                    text.put(c);
                    n++;
                }
            }
        }
        o.put("text", text);
        return o;
    }

    /** The {@code windows} array for {@code windows}, in capture order. */
    public static JSONArray toJson(List<ScreenSnapshot.WindowInfo> windows, Set<String> allowedPackages)
            throws JSONException {
        JSONArray arr = new JSONArray();
        if (windows != null) {
            for (ScreenSnapshot.WindowInfo w : windows) {
                if (w != null) {
                    arr.put(toJson(w, allowedPackages));
                }
            }
        }
        return arr;
    }
}
