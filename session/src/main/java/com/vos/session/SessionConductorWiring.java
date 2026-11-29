package com.vos.session;

import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentTeamBus;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.json.JSONObject;

/**
 * Live session-side {@link AgentMsg.Role#CONDUCTOR} handler installed on {@link SessionTeamRuntime}
 * (M1-TEAM-01/02/03, refs #72, #145, #146).
 *
 * <p>Receives authenticated cross-UID {@code RESULT} and {@code PROGRESS} envelopes from
 * {@code com.vos.actuator} (such as typed {@code veto {reason, class, actId}} objects from the
 * Operator or Announcer), retains a bounded per-turn summary (max {@value #MAX_TRACKED_TURNS}
 * turns), audits structured metadata tokens only (never raw payload text), and drops per-turn
 * state on {@link #onCancel}.
 */
public final class SessionConductorWiring implements AgentTeamBus.RoleHandler {
    public static final String EVENT_RECEIVED = "conductor.received";
    public static final String EVENT_CANCELLED = "conductor.cancelled";
    static final int MAX_TRACKED_TURNS = 32;
    static final int MAX_SUMMARIES_PER_TURN = 64;
    private static final int MAX_TOKEN_LEN = 64;

    /** Structured summary of one actuator envelope received by the Conductor (tokens only). */
    public record ReceivedSummary(
            String turnId,
            String goalId,
            AgentMsg.Role fromRole,
            AgentMsg.Kind kind,
            boolean isVeto,
            String vetoReason,
            String vetoClass,
            String actId) { }

    private final Consumer<Map<String, Object>> audit;
    private final Map<String, List<ReceivedSummary>> byTurn = new LinkedHashMap<>();

    private SessionConductorWiring(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** Installs a live {@link AgentMsg.Role#CONDUCTOR} endpoint onto {@code runtime}. */
    public static SessionConductorWiring install(
            SessionTeamRuntime runtime, Consumer<Map<String, Object>> audit) {
        Objects.requireNonNull(runtime, "runtime");
        SessionConductorWiring wiring = new SessionConductorWiring(audit);
        runtime.register(AgentMsg.Role.CONDUCTOR, wiring);
        return wiring;
    }

    @Override
    public AgentMsg onMessage(AgentMsg msg) {
        if (msg == null) {
            return null;
        }
        JSONObject veto = msg.payload == null ? null : msg.payload.optJSONObject("veto");
        boolean isVeto = msg.isVeto() && veto != null;
        String vetoReason = isVeto ? safeToken(veto.optString("reason", "")) : "";
        String vetoClass = isVeto ? safeToken(veto.optString("class", "")) : "";
        String actId = isVeto
                ? safeToken(veto.optString("actId", ""))
                : (msg.payload == null ? "" : safeToken(msg.payload.optString("actId", "")));

        ReceivedSummary summary = new ReceivedSummary(
                msg.turnId, msg.goalId, msg.from, msg.kind, isVeto, vetoReason, vetoClass, actId);

        synchronized (this) {
            if (msg.turnId != null) {
                List<ReceivedSummary> list = byTurn.computeIfAbsent(msg.turnId, k -> new ArrayList<>());
                if (list.size() >= MAX_SUMMARIES_PER_TURN) {
                    list.remove(0);
                }
                list.add(summary);
                while (byTurn.size() > MAX_TRACKED_TURNS) {
                    Iterator<String> it = byTurn.keySet().iterator();
                    if (it.hasNext()) {
                        it.next();
                        it.remove();
                    } else {
                        break;
                    }
                }
            }
        }

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", EVENT_RECEIVED);
        ev.put("turn_id", safeToken(msg.turnId));
        ev.put("from_role", msg.from == null ? "" : msg.from.wire());
        ev.put("kind", msg.kind == null ? "" : msg.kind.wire());
        ev.put("is_veto", isVeto);
        if (isVeto) {
            ev.put("veto_reason", vetoReason);
            ev.put("veto_class", vetoClass);
        }
        if (!actId.isEmpty()) {
            ev.put("act_id", actId);
        }
        audit.accept(Collections.unmodifiableMap(ev));
        return null;
    }

    @Override
    public void onCancel(String goalId, String turnId, String reason) {
        synchronized (this) {
            if (turnId != null) {
                byTurn.remove(turnId);
            }
        }
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", EVENT_CANCELLED);
        ev.put("turn_id", safeToken(turnId));
        ev.put("reason", safeToken(reason));
        audit.accept(Collections.unmodifiableMap(ev));
    }

    /** Immutable snapshot of envelopes received for {@code turnId}. */
    public synchronized List<ReceivedSummary> receivedForTurn(String turnId) {
        if (turnId == null) {
            return List.of();
        }
        List<ReceivedSummary> list = byTurn.get(turnId);
        return list == null ? List.of() : List.copyOf(list);
    }

    private static String safeToken(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(s.length(), MAX_TOKEN_LEN));
        for (int i = 0; i < s.length() && out.length() < MAX_TOKEN_LEN; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '.' || c == '-' || c == ':') {
                out.append(c);
            }
        }
        return out.toString();
    }
}
