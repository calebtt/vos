package com.vos.actuator.worklog;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * One structured line of a task's work log (decision 34, #99). Every text field is already
 * redacted ({@link WorkLog#redact}) by the time an entry exists, so an entry can be shown, spoken,
 * persisted and read back by a model without leaking a released high-risk string.
 *
 * @param kind what happened
 * @param taskId the task this entry belongs to
 * @param parentTaskId the cancelled task a {@link Kind#CONTINUED_FROM} entry links to, else null
 * @param step the agent step number (1-based), or 0 when the entry is not tied to one step
 * @param text the plain work-log line, as shown in the chat thread and the notification
 * @param action the action name of an agent step ({@code "TOGGLE"}), else null
 * @param element the element label the step acted on, else null
 * @param check the oracle check a step or result names ({@code "the setting"}), else null
 * @param atMs wall-clock time of the entry
 */
public record WorkLogEntry(
        Kind kind,
        String taskId,
        String parentTaskId,
        int step,
        String text,
        String action,
        String element,
        String check,
        long atMs) {

    /** The structured entry kinds. {@link #wire()} is the stable on-disk and audit name. */
    public enum Kind {
        AGENT_STEP("agent_step"),
        OWNER_STEP("owner_step"),
        STATUS_NOTE("status_note"),
        THERMAL_NOTICE("thermal_notice"),
        CANCELLED_BY_OWNER("cancelled_by_owner"),
        COMPLETED("completed"),
        FAILED("failed"),
        CONTINUED_FROM("continued_from");

        private final String wire;

        Kind(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static Kind fromWire(String s) {
            for (Kind k : values()) {
                if (k.wire.equals(s)) {
                    return k;
                }
            }
            throw new IllegalArgumentException("unknown work-log kind: " + s);
        }
    }

    JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("kind", kind.wire());
        o.put("taskId", taskId);
        if (parentTaskId != null) {
            o.put("parentTaskId", parentTaskId);
        }
        o.put("step", step);
        o.put("text", text);
        if (action != null) {
            o.put("action", action);
        }
        if (element != null) {
            o.put("element", element);
        }
        if (check != null) {
            o.put("check", check);
        }
        o.put("atMs", atMs);
        return o;
    }

    static WorkLogEntry fromJson(JSONObject o) throws JSONException {
        return new WorkLogEntry(
                Kind.fromWire(o.getString("kind")),
                o.getString("taskId"),
                optNull(o, "parentTaskId"),
                o.optInt("step", 0),
                o.getString("text"),
                optNull(o, "action"),
                optNull(o, "element"),
                optNull(o, "check"),
                o.optLong("atMs", 0L));
    }

    static String optNull(JSONObject o, String key) {
        return o.has(key) && !o.isNull(key) ? o.optString(key, null) : null;
    }
}
