package com.vos.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentTeamBus;
import com.vos.session.eval.TurnTimingEvaluator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Test;

public class SessionConductorWiringTest {

    @Test
    public void installedConductorReceivesVetoAuditsTokensAndClearsOnCancel() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        SessionTeamRuntime rt = new SessionTeamRuntime(audit::add, () -> 1_000L, Runnable::run);
        SessionConductorWiring wiring = SessionConductorWiring.install(rt, audit::add);

        AgentMsg veto = new AgentMsg(
                AgentMsg.Role.OPERATOR, AgentMsg.Role.CONDUCTOR, "g-1", "t-1",
                AgentMsg.Kind.RESULT,
                new JSONObject("{\"veto\":{\"reason\":\"mode_paused\",\"class\":\"ui\",\"actId\":\"a-1\"},\"secret\":\"do_not_log\"}"),
                "role:operator");
        AgentTeamBus.DispatchResult res = rt.dispatch(veto);
        assertEquals(AgentTeamBus.Outcome.DELIVERED, res.outcome);

        List<SessionConductorWiring.ReceivedSummary> got = wiring.receivedForTurn("t-1");
        assertEquals(1, got.size());
        assertTrue(got.get(0).isVeto());
        assertEquals("mode_paused", got.get(0).vetoReason());
        assertEquals("ui", got.get(0).vetoClass());
        assertEquals("a-1", got.get(0).actId());

        // Audit records structured tokens only (never raw extra payload fields like "do_not_log")
        assertTrue(audit.stream().anyMatch(ev -> SessionConductorWiring.EVENT_RECEIVED.equals(ev.get("event"))
                && "mode_paused".equals(ev.get("veto_reason"))));
        assertFalse(audit.toString().contains("do_not_log"));

        // Cancel clears per-turn state and audits conductor.cancelled
        rt.cancelTurn("t-1", "owner_stop");
        assertTrue(wiring.receivedForTurn("t-1").isEmpty());
        assertTrue(audit.stream().anyMatch(ev -> SessionConductorWiring.EVENT_CANCELLED.equals(ev.get("event"))));
    }

    @Test
    public void xaiRealtimeTimingHookFeedsTurnTimingEvaluatorSafely() {
        List<Map<String, Object>> audit = new ArrayList<>();
        TurnTimingEvaluator eval = new TurnTimingEvaluator(audit::add);

        XaiRealtimeBackend.recordTurnTiming(eval, "turn 1/a", 1, new TurnDetection("standard", 600, 300),
                1_000L, 1_750L);
        XaiRealtimeBackend.recordTurnTiming(eval, "turn 2/b", 2, new TurnDetection("long", 1_200, 300),
                2_000L, 3_200L);
        // Zero speechEndedAt is safely ignored
        XaiRealtimeBackend.recordTurnTiming(eval, "turn-zero", 3, TurnDetection.VENDOR_DEFAULT, 0L, 500L);

        TurnTimingEvaluator.Report rep = eval.report();
        assertEquals(2, rep.totalTrials());
        assertTrue(rep.allTaskRecordsHaveTimestamps());
        assertTrue(rep.passesSmokeGate());
    }
}
