package com.vos.actuator.trust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class OriginGateTest {
    private static final int SESSION_UID = 10250;
    private static final int OTHER_UID = 10999;

    @Test
    public void forgedClosedAndCrossUidTurnIdsReturnUnauthorizedAndAudit() {
        List<Map<String, Object>> audits = new ArrayList<>();
        OriginGate gate = new OriginGate(audits::add);

        // M2-ORIGIN-01 (#153): Forged turnId -> UNAUTHORIZED + audited.
        OriginGate.AuthResult forged = gate.authorize("forged_turn", SESSION_UID, "comms.send", OriginGate.ActionTier.IRREVERSIBLE);
        assertEquals(OriginGate.Decision.UNAUTHORIZED, forged.decision());
        assertEquals("origin.denied", audits.get(audits.size() - 1).get("event"));

        // Valid open owner turn requires trusted path for irreversible acts.
        OriginGate.Turn turn = gate.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        assertNotNull(turn);
        assertEquals(OriginGate.Decision.REQUIRE_TRUSTED_PATH,
                gate.authorize(turn.turnId(), SESSION_UID, "comms.send", OriginGate.ActionTier.IRREVERSIBLE).decision());
        assertEquals(OriginGate.Decision.ALLOW,
                gate.authorize(turn.turnId(), SESSION_UID, "time_get", OriginGate.ActionTier.READ).decision());

        // Cross-UID caller using valid turnId -> UNAUTHORIZED.
        assertEquals(OriginGate.Decision.UNAUTHORIZED,
                gate.authorize(turn.turnId(), OTHER_UID, "time_get", OriginGate.ActionTier.READ).decision());

        // Closed turnId -> UNAUTHORIZED + audited.
        assertTrue(gate.closeTurn(turn.turnId()));
        OriginGate.AuthResult closed = gate.authorize(turn.turnId(), SESSION_UID, "time_get", OriginGate.ActionTier.READ);
        assertEquals(OriginGate.Decision.UNAUTHORIZED, closed.decision());
        assertEquals("closed_turn_id", closed.reason());
    }

    @Test
    public void modeGateEnforcesFullQuietPausedAndLockRules() {
        List<Map<String, Object>> audits = new ArrayList<>();
        OriginGate gate = new OriginGate(audits::add);

        // Session can only suggest Quiet, never switch directly or enter Full / leave Paused.
        assertEquals(OriginGate.ModeChangeDecision.SUGGEST_QUIET_ONLY,
                gate.requestModeChange(OriginGate.AgentMode.QUIET, true, true, "session"));
        assertEquals(OriginGate.AgentMode.FULL, gate.mode());
        assertEquals(OriginGate.ModeChangeDecision.REFUSED,
                gate.requestModeChange(OriginGate.AgentMode.PAUSED, true, true, "session"));

        // Owner can tighten mode even while locked (FULL -> QUIET -> PAUSED).
        assertEquals(OriginGate.ModeChangeDecision.APPLIED,
                gate.requestModeChange(OriginGate.AgentMode.QUIET, false, false, "qs_tile"));
        assertEquals(OriginGate.AgentMode.QUIET, gate.mode());

        // In Quiet, voice summons do not open a mic turn; typed turns do.
        assertNull(gate.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null));
        OriginGate.Turn typed = gate.openOwnerTurn(
                OriginGate.TurnChannel.TYPED, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        assertNotNull(typed);

        // Entering PAUSED closes active turns and refuses every call with PAUSED.
        assertEquals(OriginGate.ModeChangeDecision.APPLIED,
                gate.requestModeChange(OriginGate.AgentMode.PAUSED, false, false, "stop_double_press"));
        assertEquals(OriginGate.Decision.PAUSED,
                gate.authorize(typed.turnId(), SESSION_UID, "time_get", OriginGate.ActionTier.READ).decision());
        assertNull(gate.openGoalTurn("com.example.app", "g1", SESSION_UID));
        assertNull(gate.openScheduleTurn("sched-1", SESSION_UID));

        // Loosening from PAUSED requires unlock + owner action (never session, never locked).
        assertEquals(OriginGate.ModeChangeDecision.REFUSED,
                gate.requestModeChange(OriginGate.AgentMode.FULL, false, false, "qs_tile"));
        assertEquals(OriginGate.ModeChangeDecision.REFUSED,
                gate.requestModeChange(OriginGate.AgentMode.FULL, true, true, "session"));
        assertEquals(OriginGate.ModeChangeDecision.APPLIED,
                gate.requestModeChange(OriginGate.AgentMode.FULL, false, true, "settings"));
        assertEquals(OriginGate.AgentMode.FULL, gate.mode());
    }

    @Test
    public void lockedWakeDirectReplyScheduleAndGoalEnforceOriginCeiling() {
        List<Map<String, Object>> audits = new ArrayList<>();
        OriginGate gate = new OriginGate(audits::add);

        // Locked wake -> allowlist only.
        OriginGate.Turn lockedWake = gate.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, true, SESSION_UID, OwnerPresence.SummonSource.PHONE_LOCKED, null);
        assertEquals(OriginGate.Origin.LOCKED_WAKE, lockedWake.origin());
        assertEquals(OriginGate.Decision.ALLOW,
                gate.authorize(lockedWake.turnId(), SESSION_UID, "time_get", OriginGate.ActionTier.READ).decision());
        assertEquals(OriginGate.Decision.LOCKED_ALLOWLIST_DENIED,
                gate.authorize(lockedWake.turnId(), SESSION_UID, "comms.send", OriginGate.ActionTier.IRREVERSIBLE).decision());

        // Direct reply while locked and Schedule -> read/reversible allowed, irreversible deferred.
        OriginGate.Turn directReply = gate.openOwnerTurn(
                OriginGate.TurnChannel.DIRECT_REPLY, true, SESSION_UID, OwnerPresence.SummonSource.PHONE_LOCKED, null);
        assertEquals(OriginGate.Decision.DEFER_REQUIRED,
                gate.authorize(directReply.turnId(), SESSION_UID, "comms.send", OriginGate.ActionTier.IRREVERSIBLE).decision());

        OriginGate.Turn sched = gate.openScheduleTurn("s1", SESSION_UID);
        assertEquals(OriginGate.Decision.ALLOW,
                gate.authorize(sched.turnId(), SESSION_UID, "volume_set", OriginGate.ActionTier.REVERSIBLE).decision());
        assertEquals(OriginGate.Decision.DEFER_REQUIRED,
                gate.authorize(sched.turnId(), SESSION_UID, "comms.send", OriginGate.ActionTier.IRREVERSIBLE).decision());

        // Inbound VTB goal cannot execute irreversible acts and is pre-empted by an owner summon.
        OriginGate.Turn goal = gate.openGoalTurn("com.example.vtb", "goal-1", SESSION_UID);
        assertEquals(OriginGate.Decision.UNAUTHORIZED,
                gate.authorize(goal.turnId(), SESSION_UID, "comms.send", OriginGate.ActionTier.IRREVERSIBLE).decision());
        OriginGate.Turn owner = gate.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        assertNotNull(owner);
        assertNull(gate.activeTurn(goal.turnId())); // pre-empted!
    }
}
