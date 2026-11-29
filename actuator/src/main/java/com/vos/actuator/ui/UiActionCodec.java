package com.vos.actuator.ui;

import com.vos.actuator.vault.VaultEntry;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Strict JSON codec for the computer-use IPC surface ({@code observeScreen} /
 * {@code executeUiAction}). Rejects raw finger scroll directions ({@code up/down/left/right},
 * §3.5.1), oversized batches ({@code >5}), unknown action types, and malformed payloads. Pure JVM.
 */
public final class UiActionCodec {
    private static final Set<String> RAW_FINGER_DIRECTIONS = Set.of("up", "down", "left", "right");

    private UiActionCodec() {
    }

    /** Parses a {@link TaskScope} JSON object {@code {apps:[], classes:[], flows:[{from,to}]}}. */
    public static TaskScope parseScope(String scopeJson) throws IllegalArgumentException {
        if (scopeJson == null || scopeJson.isBlank()) {
            return new TaskScope(Set.of(), Set.of(), List.of());
        }
        try {
            JSONObject o = new JSONObject(scopeJson);
            Set<String> apps = readStringSet(o.optJSONArray("apps"));
            Set<String> classes = readStringSet(o.optJSONArray("classes"));
            List<TaskScope.Flow> flows = new ArrayList<>();
            JSONArray fa = o.optJSONArray("flows");
            if (fa != null) {
                for (int i = 0; i < fa.length(); i++) {
                    JSONObject f = fa.getJSONObject(i);
                    flows.add(new TaskScope.Flow(f.getString("from"), f.getString("to")));
                }
            }
            return new TaskScope(apps, classes, flows);
        } catch (JSONException e) {
            throw new IllegalArgumentException("bad task_scope json: " + e.getMessage(), e);
        }
    }

    /** Parses one {@link UiAction} from model/session JSON. */
    public static UiAction parseAction(String actionJson) throws IllegalArgumentException {
        if (actionJson == null || actionJson.isBlank()) {
            throw new IllegalArgumentException("empty action json");
        }
        try {
            return parseActionObject(new JSONObject(actionJson), 0);
        } catch (JSONException e) {
            throw new IllegalArgumentException("bad action json: " + e.getMessage(), e);
        }
    }

    private static UiAction parseActionObject(JSONObject o, int depth) throws JSONException {
        if (depth > 1) {
            throw new IllegalArgumentException("nested act_seq is not allowed");
        }
        Long expectedTreeGen = o.has("tree_gen") && !o.isNull("tree_gen") ? o.getLong("tree_gen") : null;
        String expectedSig = o.isNull("screen_sig") ? null : o.optString("screen_sig", "").trim();
        if (expectedSig != null && expectedSig.isEmpty()) {
            expectedSig = null;
        }
        String rawKind = o.optString("action", o.optString("kind", "")).trim().toLowerCase(Locale.ROOT);
        UiAction.Builder b = switch (rawKind) {
            case "tap" -> new UiAction.Builder(UiAction.Kind.TAP).elementId(reqString(o, "id"));
            case "long_press" -> new UiAction.Builder(UiAction.Kind.LONG_PRESS)
                    .elementId(reqString(o, "id"));
            case "type" -> new UiAction.Builder(UiAction.Kind.TYPE)
                    .elementId(reqString(o, "id")).text(o.optString("text", ""));
            case "set_toggle" -> {
                String id = reqString(o, "id");
                if (!o.has("on") && !o.has("state")) {
                    throw new IllegalArgumentException("set_toggle requires boolean 'on' or 'state'");
                }
                boolean on = o.has("on") ? o.getBoolean("on")
                        : "on".equalsIgnoreCase(o.getString("state"));
                yield new UiAction.Builder(UiAction.Kind.SET_TOGGLE).elementId(id).wantToggleOn(on);
            }
            case "tap_seq" -> {
                JSONArray arr = o.getJSONArray("ids");
                if (arr.length() == 0 || arr.length() > 12) {
                    throw new IllegalArgumentException("tap_seq ids must be 1..12");
                }
                List<String> ids = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    ids.add(arr.getString(i));
                }
                yield new UiAction.Builder(UiAction.Kind.TAP_SEQ).elementIds(ids);
            }
            case "act_seq" -> {
                JSONArray arr = o.getJSONArray("actions");
                if (arr.length() == 0 || arr.length() > UiLoopController.MAX_ACT_SEQ) {
                    throw new IllegalArgumentException("act_seq actions must be 1.." + UiLoopController.MAX_ACT_SEQ);
                }
                List<UiAction> batch = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    batch.add(parseActionObject(arr.getJSONObject(i), depth + 1));
                }
                yield new UiAction.Builder(UiAction.Kind.ACT_SEQ).batch(batch);
            }
            case "scroll" -> {
                String toward = reqString(o, "toward").toLowerCase(Locale.ROOT);
                if (RAW_FINGER_DIRECTIONS.contains(toward)) {
                    throw new IllegalArgumentException(
                            "raw finger direction '" + toward + "' rejected; use end|start|next|prev");
                }
                UiAction.ScrollToward dir = switch (toward) {
                    case "end" -> UiAction.ScrollToward.END;
                    case "start" -> UiAction.ScrollToward.START;
                    case "next" -> UiAction.ScrollToward.NEXT;
                    case "prev" -> UiAction.ScrollToward.PREV;
                    default -> throw new IllegalArgumentException("invalid scroll toward: " + toward);
                };
                String id = o.isNull("id") ? null : o.optString("id", null);
                yield new UiAction.Builder(UiAction.Kind.SCROLL).elementId(id).scrollToward(dir);
            }
            case "pan" -> {
                String rev = reqString(o, "reveal").toLowerCase(Locale.ROOT);
                UiAction.PanReveal p = switch (rev) {
                    case "n", "north" -> UiAction.PanReveal.N;
                    case "s", "south" -> UiAction.PanReveal.S;
                    case "e", "east" -> UiAction.PanReveal.E;
                    case "w", "west" -> UiAction.PanReveal.W;
                    default -> throw new IllegalArgumentException("invalid pan reveal: " + rev);
                };
                yield new UiAction.Builder(UiAction.Kind.PAN).panReveal(p);
            }
            case "back" -> new UiAction.Builder(UiAction.Kind.BACK);
            case "home" -> new UiAction.Builder(UiAction.Kind.HOME);
            case "open_app" -> new UiAction.Builder(UiAction.Kind.OPEN_APP).targetPackage(reqString(o, "pkg"));
            case "tap_point" -> new UiAction.Builder(UiAction.Kind.TAP_POINT)
                    .imageId(reqString(o, "image_id"))
                    .coords(new double[]{o.getDouble("x"), o.getDouble("y")});
            case "zoom" -> parseZoom(o);
            case "fill_vault" -> new UiAction.Builder(UiAction.Kind.FILL_VAULT)
                    .elementId(reqString(o, "id"))
                    .vaultRef(reqString(o, "ref"))
                    .vaultField(reqString(o, "field"));
            case "answer" -> new UiAction.Builder(UiAction.Kind.ANSWER).text(reqString(o, "text"));
            case "goal_reached" -> new UiAction.Builder(UiAction.Kind.GOAL_REACHED)
                    .text(o.optString("why", ""));
            case "needs_user" -> new UiAction.Builder(UiAction.Kind.NEEDS_USER).text(reqString(o, "reason"));
            case "give_up" -> new UiAction.Builder(UiAction.Kind.GIVE_UP).text(reqString(o, "reason"));
            default -> throw new IllegalArgumentException("unknown action: " + rawKind);
        };
        return b.expectedTreeGen(expectedTreeGen).expectedScreenSig(expectedSig).build();
    }

    /** Serializes a redacted screen observation + vault handles + memory hints for {@code com.vos.session}. */
    public static String encodeObservation(ScreenSnapshot snap, ScreenSettler.State settledState,
            Set<String> allowedPackages, AppMemory.LookupResult memoryHints,
            List<VaultEntry.Handle> vaultHandles) {
        return encodeObservation(snap, settledState, allowedPackages, memoryHints, vaultHandles, null, false);
    }

    /**
     * Serializes a redacted screen observation, redacting vault-filled nodes via
     * {@code vaultFilledRedactor} and suppressing all content when {@code blockedSurface} is true.
     */
    public static String encodeObservation(ScreenSnapshot snap, ScreenSettler.State settledState,
            Set<String> allowedPackages, AppMemory.LookupResult memoryHints,
            List<VaultEntry.Handle> vaultHandles, Predicate<UiNode> vaultFilledRedactor,
            boolean blockedSurface) {
        try {
            boolean emptyScope = allowedPackages == null || allowedPackages.isEmpty();
            boolean suppress = blockedSurface || emptyScope;
            JSONObject root = new JSONObject();
            root.put("status", "OK");
            root.put("settled", settledState.name());
            root.put("tree_gen", snap.treeGen);
            root.put("foreground_pkg", blockedSurface ? "[blocked]" : (emptyScope ? "" : snap.foregroundPackage));
            root.put("activity", suppress ? "" : snap.activityName);
            root.put("title", suppress ? "" : snap.pageTitle);
            if (!suppress && snap.activeDomain != null) {
                root.put("active_domain", snap.activeDomain);
            }
            root.put("screen_sig", snap.signature.hash);
            root.put("disp_w", snap.dispW);
            root.put("disp_h", snap.dispH);
            root.put("rotation", snap.rotation);
            root.put("density_dpi", snap.densityDpi);
            if (blockedSurface) {
                root.put("element_count", 0);
                root.put("dropped_count", 0);
                root.put("observation_text", "[blocked_surface]\n");
            } else if (emptyScope) {
                root.put("element_count", 0);
                root.put("dropped_count", 0);
                root.put("observation_text", "[scope_empty]\n");
            } else {
                ScreenSnapshot.PrunedObservation pruned =
                        snap.pruneForModel(allowedPackages, vaultFilledRedactor);
                root.put("element_count", pruned.elements.size());
                root.put("dropped_count", pruned.droppedCount);
                root.put("observation_text", pruned.promptText);
            }
            root.put("tree_trust", memoryHints == null ? "TREE_PARTIAL" : memoryHints.treeTrust().name());
            root.put("memory_snippet", suppress || memoryHints == null ? "" : memoryHints.toPromptSnippet());
            JSONArray va = new JSONArray();
            if (vaultHandles != null) {
                for (VaultEntry.Handle h : vaultHandles) {
                    va.put(h.toJson());
                }
            }
            root.put("vault_directory", va);
            // Multi-window metadata for the session's CloudMinimizer (decision 32); never on a
            // blocked surface or with an empty scope, where the observation reveals nothing.
            if (!suppress && snap.windows != null && !snap.windows.isEmpty()) {
                root.put("windows", WindowObservationCodec.toJson(snap.windows, allowedPackages));
            }
            return root.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * {@code zoom}: exactly one of {@code "id"} or a box, given as {@code "box": [x1,y1,x2,y2]} or as
     * the four fields {@code x1,y1,x2,y2}. A box must be four finite numbers with {@code x2 > x1}
     * and {@code y2 > y1}.
     */
    private static UiAction.Builder parseZoom(JSONObject o) throws JSONException {
        String id = o.isNull("id") ? "" : o.optString("id", "").trim();
        boolean hasFields = o.has("x1") || o.has("y1") || o.has("x2") || o.has("y2");
        boolean hasBox = (o.has("box") && !o.isNull("box")) || hasFields;
        if (!id.isEmpty() && hasBox) {
            throw new IllegalArgumentException("zoom takes either 'id' or 'box', not both");
        }
        if (!id.isEmpty()) {
            return new UiAction.Builder(UiAction.Kind.ZOOM).elementId(id);
        }
        if (!hasBox) {
            throw new IllegalArgumentException("zoom requires 'id' or 'box'");
        }
        double[] c = new double[4];
        if (o.has("box") && !o.isNull("box")) {
            if (hasFields) {
                throw new IllegalArgumentException("zoom takes either 'box' or x1/y1/x2/y2, not both");
            }
            JSONArray arr = o.optJSONArray("box");
            if (arr == null || arr.length() != 4) {
                throw new IllegalArgumentException("zoom box must be [x1,y1,x2,y2]");
            }
            for (int i = 0; i < 4; i++) {
                c[i] = finiteNumber(arr.get(i), "box[" + i + "]");
            }
        } else {
            String[] keys = {"x1", "y1", "x2", "y2"};
            for (int i = 0; i < 4; i++) {
                if (!o.has(keys[i]) || o.isNull(keys[i])) {
                    throw new IllegalArgumentException("zoom box missing " + keys[i]);
                }
                c[i] = finiteNumber(o.get(keys[i]), keys[i]);
            }
        }
        if (!(c[2] > c[0]) || !(c[3] > c[1])) {
            throw new IllegalArgumentException("zoom box must have x2 > x1 and y2 > y1");
        }
        return new UiAction.Builder(UiAction.Kind.ZOOM).coords(c);
    }

    private static double finiteNumber(Object v, String what) {
        if (!(v instanceof Number n)) {
            throw new IllegalArgumentException("zoom " + what + " must be a number");
        }
        double d = n.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            throw new IllegalArgumentException("zoom " + what + " must be finite");
        }
        return d;
    }

    private static String reqString(JSONObject o, String key) throws JSONException {
        String s = o.optString(key, "").trim();
        if (s.isEmpty()) {
            throw new IllegalArgumentException("missing required string field: " + key);
        }
        return s;
    }

    private static Set<String> readStringSet(JSONArray a) throws JSONException {
        Set<String> out = new LinkedHashSet<>();
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "").trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return out;
    }
}
