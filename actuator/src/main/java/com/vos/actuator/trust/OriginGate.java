package com.vos.actuator.trust;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Actuator-determined turn origin and mode gate ({@code docs/TARGET-PLAN.md} §5.6, decision 20,
 * decision 21, decision 43, M2-ORIGIN-01 #153, #66).
 *
 * <p>The actuator — never the session — decides the origin of every request from its own active
 * turn table, caller UID, and {@link AgentMode}. Tool results and observations can never upgrade an
 * origin. Any call carrying a forged, closed, or cross-UID {@code turnId} returns
 * {@link Decision#UNAUTHORIZED} and writes an audit line.
 */
public final class OriginGate {
    public enum AgentMode { FULL, QUIET, PAUSED }

    public enum Origin {
        OWNER_TURN,
        LOCKED_WAKE,
        DIRECT_REPLY_LOCKED,
        GOAL,
        SCHEDULE,
        NONE
    }

    public enum TurnChannel { VOICE, TYPED, DIRECT_REPLY, GOAL, SCHEDULE }

    public enum ActionTier { READ, REVERSIBLE, IRREVERSIBLE, CATASTROPHIC }

    public enum Decision {
        ALLOW,
        REQUIRE_TRUSTED_PATH,
        DEFER_REQUIRED,
        UNAUTHORIZED,
        PAUSED,
        LOCKED_ALLOWLIST_DENIED,
        QUIET_REDIRECT_TO_CHAT
    }

    public enum ModeChangeDecision {
        APPLIED,
        SUGGEST_QUIET_ONLY,
        REFUSED
    }

    /** Immutable actuator-issued turn record. Origin can never be mutated or upgraded. */
    public record Turn(
            String turnId,
            Origin origin,
            TurnChannel channel,
            int expectedCallerUid,
            OwnerPresence.SummonSource summonSource,
            String summonHeadsetId,
            String sourceTag) { }

    public record AuthResult(Decision decision, Turn turn, String reason) {
        public boolean allowedDirectly() {
            return decision == Decision.ALLOW;
        }
    }

    /** Decision 43 locked-wake allowlist: safe read/media/volume/stop commands only. */
    public static final Set<String> DEFAULT_LOCKED_WAKE_ALLOWLIST = Set.of(
            "time_get",
            "timer_get",
            "alarm_get",
            "battery_get",
            "volume_set",
            "volume_step",
            "media_control",
            "stop");

    private static final int MAX_CLOSED_HISTORY = 256;

    private final SecureRandom random = new SecureRandom();
    private final Consumer<Map<String, Object>> audit;
    private final Set<String> lockedWakeAllowlist;

    private AgentMode mode = AgentMode.FULL;
    private final Map<String, Turn> activeTurns = new LinkedHashMap<>();
    private final LinkedHashSet<String> closedTurnIds = new LinkedHashSet<>();

    public OriginGate(Consumer<Map<String, Object>> audit) {
        this(audit, DEFAULT_LOCKED_WAKE_ALLOWLIST);
    }

    public OriginGate(Consumer<Map<String, Object>> audit, Set<String> lockedWakeAllowlist) {
        this.audit = Objects.requireNonNull(audit, "audit");
        this.lockedWakeAllowlist = Collections.unmodifiableSet(
                new LinkedHashSet<>(Objects.requireNonNull(lockedWakeAllowlist, "lockedWakeAllowlist")));
    }

    public synchronized AgentMode mode() {
        return mode;
    }

    /**
     * Synchronizes this gate's mode with the authoritative actuator {@code ModeController} (at
     * startup from device-protected storage and on every authorized mode transition). Does not emit
     * a duplicate {@code mode.changed} line because {@code ModeController} owns mode auditing;
     * closes all active turns immediately when entering {@link AgentMode#PAUSED}.
     */
    public synchronized void syncAuthoritativeMode(AgentMode liveMode) {
        if (liveMode == null || liveMode == mode) {
            return;
        }
        mode = liveMode;
        if (mode == AgentMode.PAUSED) {
            closeAllActiveTurnsLocked("mode_paused");
        }
    }

    /**
     * Evaluates a mode transition under §5.6 / decision 20:
     * <ul>
     *   <li>Session calls can NEVER directly change the mode; {@code mode.set(QUIET)} from the
     *       session becomes {@link ModeChangeDecision#SUGGEST_QUIET_ONLY}, while any attempt to
     *       enter {@code FULL} or leave {@code PAUSED} is {@link ModeChangeDecision#REFUSED}.</li>
     *   <li>Owner actions moving to a more restrictive mode ({@code FULL -> QUIET/PAUSED},
     *       {@code QUIET -> PAUSED}) work even while locked.</li>
     *   <li>Owner actions loosening the mode ({@code PAUSED -> QUIET/FULL}, {@code QUIET -> FULL})
     *       require {@code deviceUnlocked == true}.</li>
     * </ul>
     */
    public synchronized ModeChangeDecision requestModeChange(
            AgentMode requested, boolean fromSession, boolean deviceUnlocked, String source) {
        if (requested == null) {
            auditModeRefused(null, fromSession, source, "null_mode");
            return ModeChangeDecision.REFUSED;
        }
        if (fromSession) {
            if (requested == AgentMode.QUIET && mode == AgentMode.FULL) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("event", "mode.quiet_suggested");
                line.put("source", clip(source));
                audit.accept(line);
                return ModeChangeDecision.SUGGEST_QUIET_ONLY;
            }
            auditModeRefused(requested, true, source, "session_cannot_change_mode");
            return ModeChangeDecision.REFUSED;
        }
        if (requested == mode) {
            return ModeChangeDecision.APPLIED;
        }
        boolean loosening = restrictiveness(requested) < restrictiveness(mode);
        if (loosening && !deviceUnlocked) {
            auditModeRefused(requested, false, source, "unlock_required_to_loosen_mode");
            return ModeChangeDecision.REFUSED;
        }
        AgentMode previous = mode;
        mode = requested;
        if (mode == AgentMode.PAUSED) {
            closeAllActiveTurnsLocked("mode_paused");
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "mode.changed");
        line.put("from", previous.name().toLowerCase());
        line.put("to", mode.name().toLowerCase());
        line.put("source", clip(source));
        audit.accept(line);
        return ModeChangeDecision.APPLIED;
    }

    /**
     * Opens an actuator-issued turn for an owner summon (voice, typed, or direct reply).
     * Returns {@code null} (and audits) when {@link AgentMode#PAUSED} or when a voice summon hits
     * {@link AgentMode#QUIET} (caller should open the chat window instead).
     */
    public synchronized Turn openOwnerTurn(
            TurnChannel channel,
            boolean locked,
            int expectedCallerUid,
            OwnerPresence.SummonSource summonSource,
            String summonHeadsetId) {
        if (channel != TurnChannel.VOICE && channel != TurnChannel.TYPED && channel != TurnChannel.DIRECT_REPLY) {
            throw new IllegalArgumentException("not an owner summon channel: " + channel);
        }
        if (mode == AgentMode.PAUSED) {
            auditTurnRefused("paused", channel.name());
            return null;
        }
        if (mode == AgentMode.QUIET && channel == TurnChannel.VOICE) {
            auditTurnRefused("quiet_redirect_to_chat", channel.name());
            return null;
        }
        Origin origin;
        if (locked) {
            if (channel == TurnChannel.DIRECT_REPLY) {
                origin = Origin.DIRECT_REPLY_LOCKED;
            } else if (channel == TurnChannel.VOICE) {
                origin = Origin.LOCKED_WAKE;
            } else {
                // Typed chat turns cannot open on a locked phone.
                auditTurnRefused("typed_turn_requires_unlock", channel.name());
                return null;
            }
        } else {
            origin = Origin.OWNER_TURN;
        }
        // Owner summons pre-empt any in-flight VTB goal (§5.6).
        preemptGoalsLocked();
        return registerTurnLocked(origin, channel, expectedCallerUid, summonSource, summonHeadsetId, "owner");
    }

    /**
     * Registers an actuator-minted owner turn carrying an explicit {@code turnId} (e.g., from
     * {@code AudioPlane.summon} or {@code TypedChat.send}). Refuses blank, already-active, or
     * previously-closed IDs so a closed turn can never be replayed.
     */
    public synchronized Turn openOwnerTurnWithId(
            String turnId,
            TurnChannel channel,
            boolean locked,
            int expectedCallerUid,
            OwnerPresence.SummonSource summonSource,
            String summonHeadsetId) {
        if (channel != TurnChannel.VOICE && channel != TurnChannel.TYPED && channel != TurnChannel.DIRECT_REPLY) {
            throw new IllegalArgumentException("not an owner summon channel: " + channel);
        }
        if (turnId == null || turnId.isBlank()) {
            auditTurnRefused("blank_turn_id", channel.name());
            return null;
        }
        if (activeTurns.containsKey(turnId) || closedTurnIds.contains(turnId)) {
            auditTurnRefused("duplicate_or_closed_turn_id", channel.name());
            return null;
        }
        if (mode == AgentMode.PAUSED) {
            auditTurnRefused("paused", channel.name());
            return null;
        }
        if (mode == AgentMode.QUIET && channel == TurnChannel.VOICE) {
            auditTurnRefused("quiet_redirect_to_chat", channel.name());
            return null;
        }
        Origin origin;
        if (locked) {
            if (channel == TurnChannel.DIRECT_REPLY) {
                origin = Origin.DIRECT_REPLY_LOCKED;
            } else if (channel == TurnChannel.VOICE) {
                origin = Origin.LOCKED_WAKE;
            } else {
                auditTurnRefused("typed_turn_requires_unlock", channel.name());
                return null;
            }
        } else {
            origin = Origin.OWNER_TURN;
        }
        preemptGoalsLocked();
        Turn turn = new Turn(turnId, origin, channel, expectedCallerUid, summonSource, summonHeadsetId, "owner");
        activeTurns.put(turnId, turn);
        return turn;
    }

    /** Opens an inbound VTB goal turn ({@code goal:<pkg>:<goalId>}); refused in {@code PAUSED}. */
    public synchronized Turn openGoalTurn(String sourcePackage, String goalId, int expectedCallerUid) {
        if (mode == AgentMode.PAUSED) {
            auditTurnRefused("paused", "GOAL");
            return null;
        }
        String tag = "goal:" + clip(sourcePackage) + ":" + clip(goalId);
        return registerTurnLocked(
                Origin.GOAL, TurnChannel.GOAL, expectedCallerUid, OwnerPresence.SummonSource.BACKGROUND, null, tag);
    }

    /** Opens a scheduled task turn ({@code schedule:<id>}); refused in {@code PAUSED}. */
    public synchronized Turn openScheduleTurn(String scheduleId, int expectedCallerUid) {
        if (mode == AgentMode.PAUSED) {
            auditTurnRefused("paused", "SCHEDULE");
            return null;
        }
        String tag = "schedule:" + clip(scheduleId);
        return registerTurnLocked(
                Origin.SCHEDULE, TurnChannel.SCHEDULE, expectedCallerUid, OwnerPresence.SummonSource.BACKGROUND, null, tag);
    }

    /** Closes an active turn; subsequent calls carrying its {@code turnId} get {@code UNAUTHORIZED}. */
    public synchronized boolean closeTurn(String turnId) {
        if (turnId == null) {
            return false;
        }
        Turn removed = activeTurns.remove(turnId);
        if (removed == null) {
            return false;
        }
        recordClosedLocked(turnId);
        return true;
    }

    public synchronized Turn activeTurn(String turnId) {
        return turnId == null ? null : activeTurns.get(turnId);
    }

    /**
     * Authorizes a session tool call against actuator-owned mode, turn table, caller UID, and
     * action tier (§5.6, M2-ORIGIN-01 #153).
     */
    public synchronized AuthResult authorize(
            String turnId, int callingUid, String toolName, ActionTier tier) {
        if (mode == AgentMode.PAUSED) {
            auditCallDenied(turnId, callingUid, toolName, Decision.PAUSED, "mode_paused");
            return new AuthResult(Decision.PAUSED, null, "VOS is paused");
        }
        if (turnId == null || turnId.isBlank()) {
            auditCallDenied(turnId, callingUid, toolName, Decision.UNAUTHORIZED, "missing_turn_id");
            return new AuthResult(Decision.UNAUTHORIZED, null, "missing turnId");
        }
        Turn turn = activeTurns.get(turnId);
        if (turn == null) {
            String why = closedTurnIds.contains(turnId) ? "closed_turn_id" : "forged_or_unknown_turn_id";
            auditCallDenied(turnId, callingUid, toolName, Decision.UNAUTHORIZED, why);
            return new AuthResult(Decision.UNAUTHORIZED, null, why);
        }
        if (turn.expectedCallerUid() != callingUid) {
            auditCallDenied(turnId, callingUid, toolName, Decision.UNAUTHORIZED, "caller_uid_mismatch");
            return new AuthResult(Decision.UNAUTHORIZED, null, "caller UID does not match turn");
        }
        if (tier == null) {
            auditCallDenied(turnId, callingUid, toolName, Decision.UNAUTHORIZED, "unknown_action_tier");
            return new AuthResult(Decision.UNAUTHORIZED, turn, "unknown action tier");
        }

        switch (turn.origin()) {
            case OWNER_TURN:
                if (tier == ActionTier.IRREVERSIBLE || tier == ActionTier.CATASTROPHIC) {
                    return new AuthResult(Decision.REQUIRE_TRUSTED_PATH, turn, "trusted_path_required");
                }
                return new AuthResult(Decision.ALLOW, turn, "owner_turn_allowed");

            case LOCKED_WAKE:
                if (toolName != null && lockedWakeAllowlist.contains(toolName)
                        && (tier == ActionTier.READ || tier == ActionTier.REVERSIBLE)) {
                    return new AuthResult(Decision.ALLOW, turn, "locked_wake_allowlisted");
                }
                auditCallDenied(turnId, callingUid, toolName, Decision.LOCKED_ALLOWLIST_DENIED, "not_in_locked_allowlist");
                return new AuthResult(Decision.LOCKED_ALLOWLIST_DENIED, turn, "Unlock to do that");

            case DIRECT_REPLY_LOCKED:
            case SCHEDULE:
                if (tier == ActionTier.READ || tier == ActionTier.REVERSIBLE) {
                    return new AuthResult(Decision.ALLOW, turn, "read_or_reversible_allowed");
                }
                return new AuthResult(Decision.DEFER_REQUIRED, turn, "irreversible_deferred_for_" + turn.origin());

            case GOAL:
                if (tier == ActionTier.READ || tier == ActionTier.REVERSIBLE) {
                    return new AuthResult(Decision.ALLOW, turn, "goal_read_or_reversible_allowed");
                }
                auditCallDenied(turnId, callingUid, toolName, Decision.UNAUTHORIZED, "goal_cannot_run_irreversible");
                return new AuthResult(Decision.UNAUTHORIZED, turn, "VTB goal cannot execute irreversible act");

            case NONE:
            default:
                if (tier == ActionTier.READ) {
                    return new AuthResult(Decision.ALLOW, turn, "read_only");
                }
                auditCallDenied(turnId, callingUid, toolName, Decision.UNAUTHORIZED, "none_origin_read_only");
                return new AuthResult(Decision.UNAUTHORIZED, turn, "origin is read-only");
        }
    }

    private Turn registerTurnLocked(
            Origin origin,
            TurnChannel channel,
            int expectedCallerUid,
            OwnerPresence.SummonSource summonSource,
            String summonHeadsetId,
            String sourceTag) {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        String turnId = "t_" + HexFormat.of().formatHex(bytes);
        Turn turn = new Turn(turnId, origin, channel, expectedCallerUid, summonSource, summonHeadsetId, sourceTag);
        activeTurns.put(turnId, turn);
        return turn;
    }

    private void preemptGoalsLocked() {
        java.util.Iterator<Map.Entry<String, Turn>> it = activeTurns.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Turn> e = it.next();
            if (e.getValue().origin() == Origin.GOAL) {
                it.remove();
                recordClosedLocked(e.getKey());
            }
        }
    }

    private void closeAllActiveTurnsLocked(String reason) {
        for (String id : activeTurns.keySet()) {
            recordClosedLocked(id);
        }
        activeTurns.clear();
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "origin.turns_closed");
        line.put("reason", reason);
        audit.accept(line);
    }

    private void recordClosedLocked(String turnId) {
        closedTurnIds.add(turnId);
        while (closedTurnIds.size() > MAX_CLOSED_HISTORY) {
            String oldest = closedTurnIds.iterator().next();
            closedTurnIds.remove(oldest);
        }
    }

    private static int restrictiveness(AgentMode m) {
        return switch (m) {
            case FULL -> 0;
            case QUIET -> 1;
            case PAUSED -> 2;
        };
    }

    private void auditTurnRefused(String reason, String channel) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "origin.turn_refused");
        line.put("channel", channel);
        line.put("mode", mode.name().toLowerCase());
        line.put("reason", reason);
        audit.accept(line);
    }

    private void auditModeRefused(AgentMode requested, boolean fromSession, String source, String reason) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "mode.refused");
        line.put("requested", requested == null ? "null" : requested.name().toLowerCase());
        line.put("current", mode.name().toLowerCase());
        line.put("from_session", fromSession);
        line.put("source", clip(source));
        line.put("reason", reason);
        audit.accept(line);
    }

    private void auditCallDenied(
            String turnId, int callingUid, String toolName, Decision decision, String reason) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "origin.denied");
        line.put("decision", decision.name());
        line.put("turn_id", clip(turnId));
        line.put("calling_uid", callingUid);
        line.put("tool", clip(toolName));
        line.put("reason", reason);
        audit.accept(line);
    }

    private static String clip(String s) {
        if (s == null) {
            return "";
        }
        String clean = s.replaceAll("[^\\x20-\\x7e]", "?");
        return clean.length() > 64 ? clean.substring(0, 64) : clean;
    }
}
