package com.vos.ipc;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Pure-JVM cross-UID wire codec and anti-spoofing guard for {@code IVosActuator.sendAgentMsg}
 * and {@code IVosSession.sendAgentMsg} (protocol v8, §3.4, §3.7, M1-TEAM-01/02/03).
 *
 * <p>Security boundary: even if the peer process is compromised, BinderGuard only proves which UID
 * called; this class enforces that the envelope's {@code from_role} belongs to the caller's UID and
 * its {@code to_role} belongs to the receiver's UID before the envelope ever reaches
 * {@link AgentTeamBus}:
 * <ul>
 *   <li>{@link #handleFromSession}: requires {@code !msg.from.actuator && msg.to.actuator} (so the
 *       session can never spoof {@code announcer} or {@code operator}).</li>
 *   <li>{@link #handleFromActuator}: requires {@code msg.from.actuator && !msg.to.actuator} (so the
 *       actuator can never spoof {@code conductor} or {@code planner}).</li>
 * </ul>
 */
public final class AgentMsgWire {
    /** Hard cap on incoming Binder JSON size (covers AgentMsg's 64 KiB payload + envelope). */
    public static final int MAX_WIRE_CHARS = 72 * 1024;
    public static final String VERDICT_REFUSED_WIRE = "refused_wire";
    public static final String VERDICT_REFUSED_UID_SPOOF = "refused_uid_spoof";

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
        return handleCrossUid(msgJson, false, bus, audit);
    }

    /** Handles an envelope arriving on {@code SessionService} from {@code com.vos.actuator}. */
    public static String handleFromActuator(
            String msgJson, AgentTeamBus bus, Consumer<Map<String, Object>> audit) {
        return handleCrossUid(msgJson, true, bus, audit);
    }

    private static String handleCrossUid(
            String msgJson,
            boolean callerIsActuator,
            AgentTeamBus bus,
            Consumer<Map<String, Object>> audit) {
        Objects.requireNonNull(bus, "bus");
        Consumer<Map<String, Object>> sink = audit == null ? line -> { } : audit;
        if (msgJson == null || msgJson.isBlank()) {
            return auditAndEncodeWireError(sink, callerIsActuator, "empty agent message");
        }
        if (msgJson.length() > MAX_WIRE_CHARS) {
            return auditAndEncodeWireError(sink, callerIsActuator, "agent message exceeds wire size cap");
        }
        AgentMsg msg = AgentMsg.fromJson(msgJson);
        if (msg == null) {
            return auditAndEncodeWireError(sink, callerIsActuator, "malformed agent message json");
        }
        if (msg.from == null || msg.to == null) {
            String why = "unknown role or kind";
            Map<String, Object> line = msg.auditLine(VERDICT_REFUSED_WIRE);
            line.put("reason", why);
            sink.accept(line);
            return encodeRefused(VERDICT_REFUSED_WIRE, why);
        }
        if (msg.from.actuator != callerIsActuator || msg.to.actuator == callerIsActuator) {
            String why = callerIsActuator
                    ? "actuator UID may only send from an actuator role to a session role"
                    : "session UID may only send from a session role to an actuator role";
            Map<String, Object> line = msg.auditLine(VERDICT_REFUSED_UID_SPOOF);
            line.put("reason", why);
            sink.accept(line);
            return encodeRefused(VERDICT_REFUSED_UID_SPOOF, why);
        }
        AgentTeamBus.DispatchResult res = bus.dispatch(msg);
        return encodeResult(res);
    }

    private static String auditAndEncodeWireError(
            Consumer<Map<String, Object>> audit, boolean callerIsActuator, String reason) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "agent.msg");
        line.put("from_role", null);
        line.put("caller_uid_actuator", callerIsActuator);
        line.put("cross_uid", true);
        line.put("verdict", VERDICT_REFUSED_WIRE);
        line.put("reason", reason);
        audit.accept(line);
        return encodeRefused(VERDICT_REFUSED_WIRE, reason);
    }

    /** Encodes a {@link AgentTeamBus.DispatchResult} for return across Binder. */
    public static String encodeResult(AgentTeamBus.DispatchResult res) {
        try {
            JSONObject o = new JSONObject()
                    .put("outcome", res.outcome.name())
                    .put("verdict", res.verdict);
            if (res.reason != null) {
                o.put("reason", res.reason);
            }
            if (res.reply != null && res.reply.check() == null) {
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

    /** Parses the JSON returned by {@code sendAgentMsg}; malformed input fails closed as REFUSED. */
    public static WireResponse parseResponse(String json) {
        if (json == null || json.isBlank()) {
            return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE, "empty wire response", null);
        }
        try {
            JSONObject o = new JSONObject(json);
            String rawOutcome = o.optString("outcome", "");
            AgentTeamBus.Outcome outcome;
            try {
                outcome = AgentTeamBus.Outcome.valueOf(rawOutcome);
            } catch (IllegalArgumentException e) {
                return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE,
                        "unknown wire outcome", null);
            }
            String verdict = o.optString("verdict", AgentTeamBus.VERDICT_REFUSED);
            String reason = o.isNull("reason") ? null : o.optString("reason", null);
            AgentMsg reply = null;
            JSONObject rawReply = o.optJSONObject("reply");
            if (rawReply != null) {
                AgentMsg parsed = AgentMsg.fromJson(rawReply.toString());
                if (parsed != null && parsed.check() == null) {
                    reply = parsed;
                }
            }
            return new WireResponse(outcome, verdict, reason, reply);
        } catch (JSONException e) {
            return new WireResponse(AgentTeamBus.Outcome.REFUSED, VERDICT_REFUSED_WIRE, "bad wire response json", null);
        }
    }
}
