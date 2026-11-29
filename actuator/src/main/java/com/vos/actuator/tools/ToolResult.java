package com.vos.actuator.tools;

import java.util.Objects;
import org.json.JSONObject;

/**
 * Typed, honest result of an on-device tool call (§3.5.2, M3-TOOL-01 #172). Success is reported only
 * as {@link Status#VERIFIED} (checked by an oracle) or {@link Status#UNVERIFIED} (done, not checked);
 * every other status means nothing was claimed to have happened.
 *
 * @param status  typed status
 * @param toolId  the catalog id that was called
 * @param reason  machine-readable reason (e.g. {@code needs_owner_goal}, {@code role_not_authorized})
 * @param detail  short human-readable detail
 * @param data    structured payload (never null; may be empty)
 */
public record ToolResult(Status status, String toolId, String reason, String detail, JSONObject data) {
    public enum Status {
        VERIFIED,
        UNVERIFIED,
        FAILED,
        NEEDS_USER,
        NEEDS_CONFIRMATION,
        NEEDS_PERMISSION,
        NEEDS_STORAGE_GRANT
    }

    public ToolResult {
        Objects.requireNonNull(status, "status");
        toolId = toolId == null ? "" : toolId;
        reason = reason == null ? "" : reason;
        detail = detail == null ? "" : detail;
        data = data == null ? new JSONObject() : data;
    }

    public boolean succeeded() {
        return status == Status.VERIFIED || status == Status.UNVERIFIED;
    }

    public static ToolResult verified(String toolId, JSONObject data) {
        return new ToolResult(Status.VERIFIED, toolId, "ok", "verified", data);
    }

    public static ToolResult of(Status status, String toolId, String reason, String detail) {
        return new ToolResult(status, toolId, reason, detail, null);
    }

    public static ToolResult failed(String toolId, String reason, String detail) {
        return new ToolResult(Status.FAILED, toolId, reason, detail, null);
    }
}
