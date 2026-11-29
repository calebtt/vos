package com.vos.actuator;

import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentTeamBus;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The live actuator-side roles on {@link ActuatorTeamRuntime} (§3.7, decision 22): the
 * {@link AgentMsg.Role#OPERATOR}, which carries out the Conductor's {@code ui_action} goals through
 * the {@link UiExecutor} (the {@code UiAgentBridge} in the app), and the
 * {@link AgentMsg.Role#ANNOUNCER}, which holds the irreversible acts {@link AgentTeamBus} reroutes to
 * it until the owner confirms or declines them on the trusted path.
 *
 * <p>Pure Java (no {@code android.*}), so the wiring is tested on the JVM.
 *
 * <ul>
 *   <li>Operator: a bridge {@code VETOED} becomes a typed Q23 veto {@code result} to the Conductor
 *       (unknown bridge reasons map to {@code permission_denied}); the bus delivers it and locks
 *       {@code (turnId, actId)} against retries. Any other outcome is a {@code result}
 *       {@code {status, actId}}: never a plan, never screen text or the bridge's detail.</li>
 *   <li>Announcer: a pending confirmation is cleared only by {@link #confirmByOwner} (which grants
 *       {@link AgentTeamBus#confirmTrustedAct} as the Announcer) or {@link #declineByOwner}; a
 *       session-authored {@code confirmed_by_trusted_path} flag is never trusted.</li>
 *   <li>Cancel: the Operator marks the turn aborted (no further executor call for it, and an
 *       in-flight result is dropped); the Announcer drops every pending confirmation for it.</li>
 * </ul>
 *
 * <p>Audit lines carry ids, classes and verdicts only, never payload text.
 */
public final class ActuatorTeamWiring {
    /** One UI action on the actuator ({@code UiAgentBridge.execute}). Returns the bridge's JSON result. */
    @FunctionalInterface
    public interface UiExecutor {
        String execute(String turnId, String actionJson, String scopeJson);
    }

    /** An irreversible act the bus rerouted to the Announcer, awaiting the owner's word. */
    public static final class PendingConfirmation {
        public final String goalId;
        public final String turnId;
        public final String actId;
        /** The §5.5 act class token ({@code comms.send}), or null when the payload had none. */
        public final String actClass;
        /** The executor role the act was meant for ({@code operator}). */
        public final String reroutedFrom;

        PendingConfirmation(String goalId, String turnId, String actId, String actClass, String reroutedFrom) {
            this.goalId = goalId;
            this.turnId = turnId;
            this.actId = actId;
            this.actClass = actClass;
            this.reroutedFrom = reroutedFrom;
        }
    }

    /** At most this many pending confirmations are held (least recently used dropped first). */
    public static final int MAX_PENDING = 64;
    /** At most this many aborted turns the Operator remembers. */
    static final int MAX_ABORTED = 256;
    static final String ORIGIN_OPERATOR = "role:operator";
    static final String DEFAULT_VETO_REASON = "permission_denied";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern ACT_CLASS = Pattern.compile("[a-z][a-z_]{0,31}(?:\\.[a-z][a-z_]{0,31}){0,3}");
    private static final Pattern STATUS = Pattern.compile("[A-Z_]{1,32}");

    private final ActuatorTeamRuntime runtime;
    private final UiExecutor uiExecutor;
    private final Consumer<Map<String, Object>> audit;
    private final Operator operator = new Operator();
    private final Announcer announcer = new Announcer();

    // Guarded by this.
    private final Map<String, Boolean> abortedTurns = lru(MAX_ABORTED);
    private final Map<String, PendingConfirmation> pending = lru(MAX_PENDING);

    ActuatorTeamWiring(ActuatorTeamRuntime runtime, UiExecutor uiExecutor, Consumer<Map<String, Object>> audit) {
        if (runtime == null || uiExecutor == null || audit == null) {
            throw new IllegalArgumentException("runtime, executor and audit are required");
        }
        this.runtime = runtime;
        this.uiExecutor = uiExecutor;
        this.audit = audit;
    }

    /** Builds the wiring and registers its Operator and Announcer on {@code runtime}. */
    public static ActuatorTeamWiring install(ActuatorTeamRuntime runtime, UiExecutor uiExecutor,
            Consumer<Map<String, Object>> audit) {
        ActuatorTeamWiring w = new ActuatorTeamWiring(runtime, uiExecutor, audit);
        runtime.register(AgentMsg.Role.OPERATOR, w.operator);
        runtime.register(AgentMsg.Role.ANNOUNCER, w.announcer);
        return w;
    }

    AgentTeamBus.RoleHandler operatorHandler() {
        return operator;
    }

    AgentTeamBus.RoleHandler announcerHandler() {
        return announcer;
    }

    // ---------------------------------------------------------------- Operator

    private final class Operator implements AgentTeamBus.RoleHandler {
        @Override
        public AgentMsg onMessage(AgentMsg msg) {
            if (msg.kind != AgentMsg.Kind.GOAL || !msg.payload.has("ui_action")) {
                return null;
            }
            String goalActId = actIdOf(msg.payload);
            if (halted(msg.turnId)) {
                auditLine("operator.aborted", msg.turnId, goalActId, null, null);
                return null;
            }
            String actionJson = jsonArg(msg.payload.opt("ui_action"));
            String scopeJson = jsonArg(msg.payload.opt("scope"));
            if (actionJson == null) {
                auditLine("operator.refused", msg.turnId, goalActId, null, "bad_ui_action");
                return result(msg, "FAILED", validId(goalActId) ? goalActId : "ui");
            }
            String raw;
            try {
                raw = uiExecutor.execute(msg.turnId, actionJson, scopeJson == null ? "{}" : scopeJson);
            } catch (RuntimeException e) {
                raw = null;
            }
            if (halted(msg.turnId)) { // cancelled while the act ran: nothing goes back for the turn
                auditLine("operator.dropped", msg.turnId, goalActId, null, null);
                return null;
            }
            JSONObject res = parse(raw);
            String status = res == null ? "FAILED" : res.optString("status", "FAILED");
            if (!STATUS.matcher(status).matches()) {
                status = "FAILED";
            }
            String bridgeActId = res == null ? null : res.optString("actId", null);
            String actId = validId(goalActId) ? goalActId : validId(bridgeActId) ? bridgeActId : "ui";
            if ("VETOED".equals(status)) {
                JSONObject v = res == null ? null : res.optJSONObject("veto");
                String reason = vetoReason(res == null ? null
                        : res.optString("reason", v == null ? null : v.optString("reason", null)));
                String cls = v == null ? null : v.optString("class", null);
                if (cls == null || !ACT_CLASS.matcher(cls).matches()) {
                    String goalCls = actClassOf(msg.payload);
                    cls = goalCls != null && ACT_CLASS.matcher(goalCls).matches() ? goalCls : "ui";
                }
                auditLine("operator.veto", msg.turnId, actId, cls, reason);
                try {
                    JSONObject veto = new JSONObject().put("reason", reason).put("class", cls).put("actId", actId);
                    return new AgentMsg(AgentMsg.Role.OPERATOR, AgentMsg.Role.CONDUCTOR, msg.goalId, msg.turnId,
                            AgentMsg.Kind.RESULT, new JSONObject().put("veto", veto), ORIGIN_OPERATOR);
                } catch (JSONException e) {
                    throw new IllegalStateException(e);
                }
            }
            auditLine("operator.result", msg.turnId, actId, null, status);
            return result(msg, status, actId);
        }

        @Override
        public void onCancel(String goalId, String turnId, String reason) {
            if (turnId == null) {
                return;
            }
            synchronized (ActuatorTeamWiring.this) {
                abortedTurns.put(turnId, Boolean.TRUE);
            }
            auditLine("operator.cancel", turnId, null, null, null);
        }
    }

    private boolean halted(String turnId) {
        synchronized (this) {
            if (abortedTurns.containsKey(turnId)) {
                return true;
            }
        }
        return runtime.bus().isCancelled(turnId);
    }

    private static AgentMsg result(AgentMsg msg, String status, String actId) {
        try {
            return new AgentMsg(AgentMsg.Role.OPERATOR, AgentMsg.Role.CONDUCTOR, msg.goalId, msg.turnId,
                    AgentMsg.Kind.RESULT, new JSONObject().put("status", status).put("actId", actId),
                    ORIGIN_OPERATOR);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A bridge reason as a Q23 token; anything outside {@link AgentMsg#VETO_REASONS} is {@code permission_denied}. */
    static String vetoReason(String bridgeReason) {
        return bridgeReason != null && AgentMsg.VETO_REASONS.contains(bridgeReason) ? bridgeReason
                : DEFAULT_VETO_REASON;
    }

    // ---------------------------------------------------------------- Announcer

    private final class Announcer implements AgentTeamBus.RoleHandler {
        @Override
        public AgentMsg onMessage(AgentMsg msg) {
            if (!msg.payload.optBoolean("needs_trusted_confirmation", false) || !msg.payload.has("rerouted_from")) {
                return null;
            }
            String actId = actIdOf(msg.payload);
            if (!validId(actId)) {
                auditLine("announcer.refused", msg.turnId, null, null, "no_act_id");
                return null;
            }
            if (halted(msg.turnId)) {
                auditLine("announcer.refused", msg.turnId, actId, null, "turn_cancelled");
                return null;
            }
            String cls = actClassOf(msg.payload);
            if (cls != null && !ACT_CLASS.matcher(cls).matches()) {
                cls = null;
            }
            String from = msg.payload.optString("rerouted_from", "");
            PendingConfirmation p = new PendingConfirmation(msg.goalId, msg.turnId, actId, cls,
                    from.matches("[a-z]{1,16}") ? from : null);
            synchronized (ActuatorTeamWiring.this) {
                pending.put(key(msg.turnId, actId), p);
            }
            // A session-authored "confirmed_by_trusted_path" flag is noted, never honoured.
            auditLine("announcer.pending", msg.turnId, actId, cls,
                    msg.payload.has("confirmed_by_trusted_path") ? "self_asserted_ignored" : null);
            return null;
        }

        @Override
        public void onCancel(String goalId, String turnId, String reason) {
            if (turnId == null) {
                return;
            }
            int cleared = 0;
            synchronized (ActuatorTeamWiring.this) {
                for (Iterator<PendingConfirmation> it = pending.values().iterator(); it.hasNext(); ) {
                    if (turnId.equals(it.next().turnId)) {
                        it.remove();
                        cleared++;
                    }
                }
            }
            Map<String, Object> line = baseLine("announcer.cancel", turnId, null);
            line.put("cleared", cleared);
            emit(line);
        }
    }

    /** The pending confirmation for {@code (turnId, actId)}, or null. */
    public synchronized PendingConfirmation pending(String turnId, String actId) {
        return pending.get(key(turnId, actId));
    }

    /** Every pending confirmation for {@code turnId}, oldest first. */
    public synchronized List<PendingConfirmation> pendingForTurn(String turnId) {
        List<PendingConfirmation> out = new ArrayList<>();
        for (PendingConfirmation p : pending.values()) {
            if (p.turnId.equals(turnId)) {
                out.add(p);
            }
        }
        return out;
    }

    /**
     * The owner confirmed the act on the trusted path (only the owner-facing confirmation UI calls
     * this, never a role's payload): drops the pending entry and grants
     * {@link AgentTeamBus#confirmTrustedAct} as the Announcer, so the Conductor's next dispatch of
     * the act reaches the Operator. False when nothing was pending or the bus refused.
     */
    public boolean confirmByOwner(String turnId, String actId) {
        PendingConfirmation p;
        synchronized (this) {
            p = pending.remove(key(turnId, actId));
        }
        if (p == null) {
            auditLine("announcer.confirm", safeId(turnId), safeId(actId), null, "nothing_pending");
            return false;
        }
        boolean ok = runtime.bus().confirmTrustedAct(AgentMsg.Role.ANNOUNCER, p.turnId, p.actId);
        auditLine("announcer.confirmed", p.turnId, p.actId, p.actClass, ok ? "confirmed" : "refused");
        return ok;
    }

    /** The owner declined the act: drops the pending entry. False when nothing was pending. */
    public boolean declineByOwner(String turnId, String actId) {
        PendingConfirmation p;
        synchronized (this) {
            p = pending.remove(key(turnId, actId));
        }
        auditLine("announcer.declined", safeId(turnId), safeId(actId), p == null ? null : p.actClass,
                p == null ? "nothing_pending" : "declined");
        return p != null;
    }

    // ---------------------------------------------------------------- helpers

    private static String key(String turnId, String actId) {
        return turnId + "/" + actId;
    }

    private static String actIdOf(JSONObject payload) {
        String id = payload.optString("actId", null);
        if (id == null) {
            JSONObject act = payload.optJSONObject("act");
            id = act == null ? null : act.optString("actId", null);
        }
        return id;
    }

    private static String actClassOf(JSONObject payload) {
        String cls = payload.optString("act_class", null);
        if (cls == null) {
            JSONObject act = payload.optJSONObject("act");
            cls = act == null ? null : act.optString("act_class", act.optString("class", null));
        }
        return cls;
    }

    private static boolean validId(String s) {
        return s != null && ID.matcher(s).matches();
    }

    private static String safeId(String s) {
        return validId(s) ? s : "(invalid)";
    }

    /** A JSON object/string argument as a JSON string, or null. */
    private static String jsonArg(Object o) {
        if (o instanceof JSONObject) {
            return o.toString();
        }
        if (o instanceof String s && !s.isBlank()) {
            return parse(s) == null ? null : s;
        }
        return null;
    }

    private static JSONObject parse(String s) {
        if (s == null) {
            return null;
        }
        try {
            return new JSONObject(s);
        } catch (JSONException e) {
            return null;
        }
    }

    private Map<String, Object> baseLine(String event, String turnId, String actId) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.put("turnId", safeId(turnId));
        if (actId != null) {
            line.put("actId", safeId(actId));
        }
        return line;
    }

    private void auditLine(String event, String turnId, String actId, String actClass, String verdict) {
        Map<String, Object> line = baseLine(event, turnId, actId);
        if (actClass != null) {
            line.put("act_class", actClass);
        }
        if (verdict != null) {
            line.put("verdict", verdict);
        }
        emit(line);
    }

    private void emit(Map<String, Object> line) {
        try {
            audit.accept(line);
        } catch (RuntimeException ignored) {
            // the audit's own failures are its to report
        }
    }

    private static <V> Map<String, V> lru(int max) {
        return new LinkedHashMap<String, V>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > max;
            }
        };
    }
}
