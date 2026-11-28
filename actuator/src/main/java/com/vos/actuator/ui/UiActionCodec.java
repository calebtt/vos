package com.vos.actuator.ui;

import com.vos.actuator.vault.VaultEntry;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
        String rawKind = o.optString("action", o.optString("kind", "")).trim().toLowerCase(Locale.ROOT);
        return switch (rawKind) {
            case "tap" -> UiAction.tap(reqString(o, "id"));
            case "long_press" -> new UiAction.Builder(UiAction.Kind.LONG_PRESS)
                    .elementId(reqString(o, "id")).build();
            case "type" -> UiAction.type(reqString(o, "id"), o.optString("text", ""));
            case "set_toggle" -> {
                String id = reqString(o, "id");
                if (!o.has("on") && !o.has("state")) {
                    throw new IllegalArgumentException("set_toggle requires boolean 'on' or 'state'");
                }
                boolean on = o.has("on") ? o.getBoolean("on")
                        : "on".equalsIgnoreCase(o.getString("state"));
                yield UiAction.setToggle(id, on);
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
                yield UiAction.tapSeq(ids);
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
                yield UiAction.actSeq(batch);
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
                yield UiAction.scroll(id, dir);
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
                yield new UiAction.Builder(UiAction.Kind.PAN).panReveal(p).build();
            }
            case "back" -> new UiAction.Builder(UiAction.Kind.BACK).build();
            case "home" -> new UiAction.Builder(UiAction.Kind.HOME).build();
            case "open_app" -> UiAction.openApp(reqString(o, "pkg"));
            case "tap_point" -> UiAction.tapPoint(reqString(o, "image_id"), o.getDouble("x"), o.getDouble("y"));
            case "fill_vault" -> UiAction.fillVault(reqString(o, "id"), reqString(o, "ref"), reqString(o, "field"));
            case "answer" -> UiAction.answer(reqString(o, "text"));
            case "goal_reached" -> new UiAction.Builder(UiAction.Kind.GOAL_REACHED)
                    .text(o.optString("why", "")).build();
            case "needs_user" -> UiAction.needsUser(reqString(o, "reason"));
            case "give_up" -> UiAction.giveUp(reqString(o, "reason"));
            default -> throw new IllegalArgumentException("unknown action: " + rawKind);
        };
    }

    /** Serializes a redacted screen observation + vault handles + memory hints for {@code com.vos.session}. */
    public static String encodeObservation(ScreenSnapshot snap, ScreenSettler.State settledState,
            Set<String> allowedPackages, AppMemory.LookupResult memoryHints,
            List<VaultEntry.Handle> vaultHandles) {
        try {
            ScreenSnapshot.PrunedObservation pruned = snap.pruneForModel(allowedPackages);
            JSONObject root = new JSONObject();
            root.put("status", "OK");
            root.put("settled", settledState.name());
            root.put("tree_gen", snap.treeGen);
            root.put("foreground_pkg", snap.foregroundPackage);
            root.put("activity", snap.activityName);
            root.put("title", snap.pageTitle);
            if (snap.activeDomain != null) {
                root.put("active_domain", snap.activeDomain);
            }
            root.put("screen_sig", snap.signature.hash);
            root.put("disp_w", snap.dispW);
            root.put("disp_h", snap.dispH);
            root.put("rotation", snap.rotation);
            root.put("density_dpi", snap.densityDpi);
            root.put("element_count", pruned.elements.size());
            root.put("dropped_count", pruned.droppedCount);
            root.put("observation_text", pruned.promptText);
            root.put("tree_trust", memoryHints == null ? "TREE_PARTIAL" : memoryHints.treeTrust().name());
            root.put("memory_snippet", memoryHints == null ? "" : memoryHints.toPromptSnippet());
            JSONArray va = new JSONArray();
            if (vaultHandles != null) {
                for (VaultEntry.Handle h : vaultHandles) {
                    va.put(h.toJson());
                }
            }
            root.put("vault_directory", va);
            return root.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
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
