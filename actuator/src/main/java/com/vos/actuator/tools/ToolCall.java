package com.vos.actuator.tools;

import org.json.JSONObject;

/**
 * One request to the on-device tool surface. {@code caller} is assigned by the actuator from the
 * calling component, never taken from the request payload.
 *
 * @param toolId     §3.5.2 catalog id (e.g. {@code notes.scratchpad})
 * @param caller     actuator-assigned crew role
 * @param goalId     the owner goal this call serves (required; audited on every call)
 * @param turnId     actuator-issued turn id (needed by Trusted Path acts)
 * @param callingUid caller UID (needed by Trusted Path acts)
 * @param args       tool arguments (never null after construction)
 */
public record ToolCall(String toolId, CrewRole caller, String goalId, String turnId, int callingUid, JSONObject args) {
    public ToolCall {
        args = args == null ? new JSONObject() : args;
    }
}
