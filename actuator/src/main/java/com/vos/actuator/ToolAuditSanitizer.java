package com.vos.actuator;

import java.util.Iterator;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Sanitizes {@code tool.call} audit arguments and results before {@link TurnService} and
 * {@link TypedChat} append them to the permanent hash-chained {@code audit.jsonl} (M2-CTX-01 #277,
 * M2-INJ-01 #152, M2-MEM-01 #83).
 *
 * <p>Guarantees that notification contents ({@code framed_data}, {@code spoken_text}), released
 * high-risk OTPs ({@code released_high_risk}), reply bodies ({@code notifications_reply}),
 * encrypted owner memory facts ({@code memory_save} / {@code memory_lookup}), scratchpad notes,
 * camera answers, and arbitrary VTB payloads never land in plaintext inside {@code audit.jsonl},
 * while preserving operational metadata (tool name, status, counts, volume/setting values) needed
 * by M1/M2 evals and {@code audit_today}.
 */
public final class ToolAuditSanitizer {
    static final int MAX_ARGS_LEN = 200;
    static final String REDACTED = "(redacted)";
    static final String OMITTED = "(omitted)";

    private static final Set<String> SENSITIVE_ARG_TOOLS = Set.of(
            "notifications_read",
            "notifications_reply",
            "memory_save",
            "memory_lookup",
            "scratchpad_write",
            "vtb_invoke",
            "comms.send",
            "comms.reply");

    private ToolAuditSanitizer() { }

    /** Sanitizes a tool's {@code args} string for the {@code tool.call} audit line. */
    public static String sanitizeArgs(String toolName, String argsJson) {
        if (argsJson == null || argsJson.isBlank()) {
            return "{}";
        }
        String trimmed = argsJson.trim();
        if (toolName != null && SENSITIVE_ARG_TOOLS.contains(toolName)) {
            return "{}".equals(trimmed) ? "{}" : REDACTED;
        }
        return argsJson.length() > MAX_ARGS_LEN ? OMITTED : argsJson;
    }

    /** Sanitizes a tool's result JSON for the {@code tool.call} audit line (never mutates input). */
    public static String sanitizeResult(String toolName, JSONObject resultJson) {
        if (resultJson == null) {
            return "{}";
        }
        JSONObject out = new JSONObject();
        try {
            String tool = toolName == null ? "" : toolName;
            switch (tool) {
                case "notifications_read" -> {
                    copyIfPresent(resultJson, out, "status", "active_count", "withheld_locked", "detail");
                    recordReleasedCount(resultJson, out);
                }
                case "memory_save" -> copyIfPresent(resultJson, out, "status", "id", "detail");
                case "memory_lookup" -> copyIfPresent(resultJson, out, "status", "count", "detail");
                case "scratchpad_read" -> copyIfPresent(resultJson, out, "status", "count", "detail");
                case "camera_look" -> copyIfPresent(resultJson, out,
                        "status", "camera_status", "frame_kept", "record_note", "detail");
                case "vtb_invoke" -> {
                    copyIfPresent(resultJson, out, "status");
                    recordReleasedCount(resultJson, out);
                }
                case "audit_today" -> copyIfPresent(resultJson, out,
                        "status", "window_hours", "total_events", "verified_tools",
                        "unverified_tools", "failed_tools", "chain_checked", "chain_ok", "chain_breaks");
                default -> {
                    Iterator<String> keys = resultJson.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        if ("released_high_risk".equals(k)) {
                            recordReleasedCount(resultJson, out);
                            continue;
                        }
                        if ("framed_data".equals(k) || "spoken_text".equals(k)
                                || "facts".equals(k) || "read_back".equals(k)) {
                            continue;
                        }
                        out.put(k, resultJson.opt(k));
                    }
                }
            }
        } catch (JSONException e) {
            return "{\"status\":\"" + resultJson.optString("status", "UNKNOWN") + "\"}";
        }
        return out.toString();
    }

    private static void copyIfPresent(JSONObject src, JSONObject dst, String... keys) throws JSONException {
        for (String k : keys) {
            if (src.has(k)) {
                dst.put(k, src.opt(k));
            }
        }
    }

    private static void recordReleasedCount(JSONObject src, JSONObject dst) throws JSONException {
        JSONArray rel = src.optJSONArray("released_high_risk");
        if (rel != null) {
            dst.put("released_high_risk_count", rel.length());
        }
    }
}
