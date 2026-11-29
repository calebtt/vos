package com.vos.ipc;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Pure-JVM cross-UID wire codec and anti-spoofing guard for {@code IVosActuator.sendAgentMsg}
 * and {@code IVosSession.sendAgentMsg} (protocol v8, §3.4, §3.7, M1-TEAM-01/02/03).
 *
 * <p>Security boundary: even if the peer process is compromised, BinderGuard only proves which UID
 * called; this class enforces UID-role invariants in <em>both</em> directions before any envelope
 * reaches {@link AgentTeamBus} or is returned to a caller:
 * <ul>
 *   <li>{@link #handleFromSession}: requires {@code !msg.from.actuator && msg.to.actuator} (so the
 *       session can never spoof {@code announcer} or {@code operator}).</li>
 *   <li>{@link #handleFromActuator}: requires {@code msg.from.actuator && !msg.to.actuator} (so the
 *       actuator can never spoof {@code conductor} or {@code planner}).</li>
 *   <li>{@link #parseResponse(String, AgentMsg)}: binds any returned reply to the originating
 *       request so the peer can only reply from its own UID, back to {@code request.from}, with
 *       matching {@code goalId} and {@code turnId}.</li>
 * </ul>
 */
public final class AgentMsgWire {
    /** Hard cap on incoming Binder JSON size (covers AgentMsg's 64 KiB payload + envelope). */
    public static final int MAX_WIRE_CHARS = 72 * 1024;
    /** Hard cap on JSON object/array nesting depth to prevent StackOverflowError on Binder threads. */
    public static final int MAX_JSON_DEPTH = 32;
    public static final int MAX_REASON_CHARS = 160;
    public static final String VERDICT_REFUSED_WIRE = "refused_wire";
    public static final String VERDICT_REFUSED_UID_SPOOF = "refused_uid_spoof";

    private static final Pattern VERDICT_PATTERN = Pattern.compile("[a-z0-9_]{1,48}");

    /** Parsed reply from {@code sendAgentMsg}. */
    public record WireResponse(
            AgentTeamBus.Outcome outcome,
            String verdict,
            String reason,
            AgentMsg reply) {
        public boolean refused() {
            return outcome == AgentTeamBus.Outcome.REFUSED;
        }
    }

    private AgentMsgWire() { }

    /** Handles an envelope arriving on {@code ActuatorService} from {@code com.vos.session}. */
    public static String handleFromSession(
            String msgJson, AgentTeamBus bus, Consumer<Map<String, Object>> audit) {
        return handleFromSession(msgJson, -1, bus, audit);
    }

    /** Handles an envelope arriving on {@code ActuatorService} from {@code com.vos.session} with caller UID. */
    public static String handleFromSession(
            String msgJson, int callerUid, AgentTeamBus bus, Consumer<Map<String, Object>> audit) {
        return handleCrossUid(msgJson, false, callerUid, bus, audit);
    }

    /** Handles an envelope arriving on {@code SessionService} from {@code com.vos.actuator}. */
    public static String handleFromActuator(
            String msgJson, AgentTeamBus bus, Consumer<Map<String, Object>> audit) {
        return handleFromActuator(msgJson, -1, bus, audit);
    }

    /** Handles an envelope arriving on {@code SessionService} from {@code com.vos.actuator} with caller UID. */
    public static String handleFromActuator(
            String msgJson, int callerUid, AgentTeamBus bus, Consumer<Map<String, Object>> audit) {
        return handleCrossUid(msgJson, true, callerUid, bus, audit);
    }

    private static String handleCrossUid(
            String msgJson,
            boolean callerIsActuator,
            int callerUid,
            AgentTeamBus bus,
            Consumer<Map<String, Object>> audit) {
        Objects.requireNonNull(bus, "bus");
        Consumer<Map<String, Object>> sink = audit == null ? line -> { } : audit;
        if (msgJson == null || msgJson.isBlank()) {
            return auditAndEncodeWireError(sink, callerIsActuator, callerUid, "empty agent message");
        }
        if (msgJson.length() > MAX_WIRE_CHARS) {
            return auditAndEncodeWireError(sink, callerIsActuator, callerUid, "agent message exceeds wire size cap");
        }
        if (exceedsMaxJsonDepth(msgJson, MAX_JSON_DEPTH)) {
            return auditAndEncodeWireError(sink, callerIsActuator, callerUid, "agent message exceeds max json depth");
        }
        AgentMsg msg = parseStrictEnvelope(msgJson);
        if (msg == null) {
            return auditAndEncodeWireError(sink, callerIsActuator, callerUid, "malformed agent message json");
        }
        if (msg.from == null || msg.to == null || msg.kind == null) {
            String why = "unknown role or kind";
            Map<String, Object> line = msg.auditLine(VERDICT_REFUSED_WIRE);
            putCallerUid(line, callerUid);
            line.put("reason", why);
            sink.accept(line);
            return encodeRefused(VERDICT_REFUSED_WIRE, why);
        }
        if (msg.from.actuator != callerIsActuator || msg.to.actuator == callerIsActuator) {
            String why = callerIsActuator
                    ? "actuator UID may only send from an actuator role to a session role"
                    : "session UID may only send from a session role to an actuator role";
            Map<String, Object> line = msg.auditLine(VERDICT_REFUSED_UID_SPOOF);
            putCallerUid(line, callerUid);
            line.put("reason", why);
            sink.accept(line);
            return encodeRefused(VERDICT_REFUSED_UID_SPOOF, why);
        }
        AgentTeamBus.DispatchResult res = bus.dispatch(msg);
        return encodeResult(res);
    }

    private static String auditAndEncodeWireError(
            Consumer<Map<String, Object>> audit, boolean callerIsActuator, int callerUid, String reason) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "agent.msg");
        line.put("from_role", null);
        line.put("caller_uid_actuator", callerIsActuator);
        putCallerUid(line, callerUid);
        line.put("cross_uid", true);
        line.put("verdict", VERDICT_REFUSED_WIRE);
        line.put("reason", reason);
        audit.accept(line);
        return encodeRefused(VERDICT_REFUSED_WIRE, reason);
    }

    private static void putCallerUid(Map<String, Object> line, int callerUid) {
        if (callerUid >= 0) {
            line.put("caller_uid", callerUid);
        }
    }

    /**
     * Encodes a {@link AgentTeamBus.DispatchResult} for return across Binder.
     * A handler reply is only forwarded when its own bus validation succeeded (never when refused,
     * failed, or rerouted).
     */
    public static String encodeResult(AgentTeamBus.DispatchResult res) {
        try {
            JSONObject o = new JSONObject()
                    .put("outcome", res.outcome.name())
                    .put("verdict", res.verdict);
            if (res.reason != null) {
                o.put("reason", res.reason);
            }
            boolean replyAllowed = res.outcome != AgentTeamBus.Outcome.REFUSED
                    && res.delivered != null
                    && res.reply != null
                    && res.reply.check() == null
                    && res.reply.to == res.delivered.from
                    && res.reply.from.actuator != res.delivered.from.actuator
                    && (res.replyResult == null
                            || res.replyResult.outcome == AgentTeamBus.Outcome.DELIVERED);
            if (replyAllowed) {
                o.put("reply", new JSONObject(res.reply.toJson()));
            }
            return o.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String encodeRefused(String verdict, String reason) {
        try {
            return new JSONObject()
                    .put("outcome", AgentTeamBus.Outcome.REFUSED.name())
                    .put("verdict", verdict == null ? AgentTeamBus.VERDICT_REFUSED : verdict)
                    .put("reason", reason == null ? "refused" : reason)
                    .toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Parses and authenticates the JSON returned by {@code sendAgentMsg} against {@code request}.
     * Malformed responses, oversized/deeply-nested JSON, invalid verdicts, or replies violating
     * the UID boundary or {@code goalId}/{@code turnId} fail closed as {@code REFUSED}.
     */
    public static WireResponse parseResponse(String json, AgentMsg request) {
        Objects.requireNonNull(request, "request");
        if (request.from == null || request.to == null || request.goalId == null || request.turnId == null) {
            return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                    "invalid request envelope", null);
        }
        if (json == null || json.isBlank()) {
            return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                    "empty wire response", null);
        }
        if (json.length() > MAX_WIRE_CHARS) {
            return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                    "wire response exceeds size cap", null);
        }
        if (exceedsMaxJsonDepth(json, MAX_JSON_DEPTH)) {
            return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                    "wire response exceeds max json depth", null);
        }
        try {
            JSONObject o = new JSONObject(json);
            Object rawOutcomeObj = o.opt("outcome");
            if (!(rawOutcomeObj instanceof String rawOutcome)) {
                return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                        "unknown wire outcome", null);
            }
            AgentTeamBus.Outcome outcome;
            try {
                outcome = AgentTeamBus.Outcome.valueOf(rawOutcome);
            } catch (IllegalArgumentException e) {
                return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                        "unknown wire outcome", null);
            }
            Object rawVerdictObj = o.opt("verdict");
            if (!(rawVerdictObj instanceof String verdict) || !VERDICT_PATTERN.matcher(verdict).matches()) {
                return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                        "invalid wire verdict", null);
            }
            String reason = null;
            if (o.has("reason") && !o.isNull("reason")) {
                Object rawReasonObj = o.opt("reason");
                if (!(rawReasonObj instanceof String rawReason)) {
                    return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                            "invalid wire reason", null);
                }
                reason = sanitizeReason(rawReason);
            }
            AgentMsg reply = null;
            if (o.has("reply") && !o.isNull("reply")) {
                if (outcome == AgentTeamBus.Outcome.REFUSED) {
                    return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                            "refused response must not carry reply", null);
                }
                Object rawReplyObj = o.opt("reply");
                if (!(rawReplyObj instanceof JSONObject rawReply)) {
                    return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                            "malformed wire reply", null);
                }
                AgentMsg parsed = parseStrictEnvelope(rawReply);
                if (parsed == null || parsed.check() != null) {
                    return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                            "invalid wire reply envelope", null);
                }
                if (parsed.from.actuator == request.from.actuator || parsed.to != request.from) {
                    return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_UID_SPOOF,
                            "wire reply role violates UID boundary", null);
                }
                if (!request.goalId.equals(parsed.goalId) || !request.turnId.equals(parsed.turnId)) {
                    return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_UID_SPOOF,
                            "wire reply goalId or turnId mismatch", null);
                }
                reply = parsed;
            }
            return new WireResponse(outcome, verdict, reason, reply);
        } catch (JSONException e) {
            return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                    "bad wire response json", null);
        }
    }

    /**
     * Strict JSON envelope parser: rejects non-string header fields and non-object {@code payload}
     * instead of silently coercing numbers/arrays/strings.
     */
    private static AgentMsg parseStrictEnvelope(String json) {
        try {
            return parseStrictEnvelope(new JSONObject(json));
        } catch (JSONException e) {
            return null;
        }
    }

    private static AgentMsg parseStrictEnvelope(JSONObject o) {
        String fromStr = optStrictString(o, "from_role");
        String toStr = optStrictString(o, "to_role");
        String goalId = optStrictString(o, "goalId");
        String turnId = optStrictString(o, "turnId");
        String kindStr = optStrictString(o, "kind");
        String origin = optStrictString(o, "origin");
        if (fromStr == null || toStr == null || goalId == null || turnId == null
                || kindStr == null || origin == null) {
            return null;
        }
        JSONObject payload = null;
        if (o.has("payload") && !o.isNull("payload")) {
            Object rawPayload = o.opt("payload");
            if (!(rawPayload instanceof JSONObject p)) {
                return null;
            }
            payload = p;
        }
        return new AgentMsg(
                AgentMsg.Role.of(fromStr),
                AgentMsg.Role.of(toStr),
                goalId,
                turnId,
                AgentMsg.Kind.of(kindStr),
                payload,
                origin);
    }

    private static String optStrictString(JSONObject o, String key) {
        if (!o.has(key) || o.isNull(key)) {
            return null;
        }
        Object v = o.opt(key);
        return v instanceof String s ? s : null;
    }

    /**
     * Non-recursive linear JSON nesting depth check that matches Android {@code org.json.JSONTokener}
     * string and comment syntax ({@code "..."}, {@code '...'}, {@code /*...*&#47;}, {@code //...},
     * {@code #...}) so a peer cannot desynchronize string tracking and bypass the depth cap.
     */
    static boolean exceedsMaxJsonDepth(String json, int maxDepth) {
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        int n = json.length();
        for (int i = 0; i < n; i++) {
            char c = json.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '/' && i + 1 < n) {
                char next = json.charAt(i + 1);
                if (next == '/') {
                    i += 2;
                    while (i < n && json.charAt(i) != '\n' && json.charAt(i) != '\r') {
                        i++;
                    }
                } else if (next == '*') {
                    i += 2;
                    while (i + 1 < n && !(json.charAt(i) == '*' && json.charAt(i + 1) == '/')) {
                        i++;
                    }
                    if (i + 1 < n) {
                        i++; // skip closing '/'
                    } else {
                        return true; // unterminated comment fails closed
                    }
                }
            } else if (c == '#') {
                i++;
                while (i < n && json.charAt(i) != '\n' && json.charAt(i) != '\r') {
                    i++;
                }
            } else if (c == '{' || c == '[') {
                if (++depth > maxDepth) {
                    return true;
                }
            } else if (c == '}' || c == ']') {
                if (depth > 0) {
                    depth--;
                }
            }
        }
        return false;
    }

    static String sanitizeReason(String raw) {
        String cleaned = raw.replaceAll("[^\\x20-\\x7e]", "?");
        return cleaned.length() > MAX_REASON_CHARS ? cleaned.substring(0, MAX_REASON_CHARS) : cleaned;
    }
}
