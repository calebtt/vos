package com.vos.session.eval;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.session.eval.BenchmarkDriftTracker.DriftNote;
import com.vos.session.eval.BenchmarkDriftTracker.FailureCategory;
import com.vos.session.eval.BenchmarkDriftTracker.Summary;
import com.vos.session.eval.BenchmarkDriftTracker.TrialRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Test;

public class BenchmarkDriftTrackerTest {

    @Test
    public void appUpdateRefreshesTargetWithoutVersionPinGateAndOpensDriftNoteOnRegression() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        BenchmarkDriftTracker tracker = new BenchmarkDriftTracker(audit::add);

        // Baseline run on Spotify v100 passes
        assertNull(tracker.record(new TrialRecord(
                "spotify.search_ai_podcast", "com.spotify.music", 100L, "8.9.10",
                true, false, 6_000L, 0L, FailureCategory.NONE)));

        // App updates from Play/Graphene to v101 -> harness refreshes target & opens DriftNote on regression
        DriftNote note = tracker.record(new TrialRecord(
                "spotify.search_ai_podcast", "com.spotify.music", 101L, "8.9.14",
                false, false, 8_000L, 0L, FailureCategory.ROUTE_SIG_MISMATCH));

        assertNotNull("post-update regression must open a drift note", note);
        assertEquals("spotify.search_ai_podcast", note.taskId());
        assertEquals("com.spotify.music", note.packageName());
        assertEquals(100L, note.previousVersionCode());
        assertEquals(101L, note.currentVersionCode());
        assertEquals(FailureCategory.ROUTE_SIG_MISMATCH, note.failureCategory());

        Summary s = tracker.summary();
        assertFalse("version pins must never be a gate", s.versionPinsGated());
        assertEquals(1, s.versionRefreshes());
        assertEquals(1, s.driftNotes().size());

        // Audit lines contain structured tokens only
        assertEquals(2, audit.size());
        assertEquals(BenchmarkDriftTracker.EVENT_VERSION_REFRESH, audit.get(0).get("event"));
        Map<String, Object> driftAudit = audit.get(1);
        assertEquals(BenchmarkDriftTracker.EVENT_DRIFT_NOTE, driftAudit.get("event"));
        assertEquals(Set.of("event", "taskId", "packageName", "previousVersionCode",
                "currentVersionCode", "failureCategory"), driftAudit.keySet());

        JSONObject json = s.toJson();
        assertEquals(BenchmarkDriftTracker.SCHEMA, json.getString("schema"));
        assertFalse(json.getBoolean("versionPinsGated"));
        assertEquals(1, json.getInt("driftNoteCount"));
    }

    @Test
    public void sameVersionFailureOrPassingUpdateDoesNotOpenFalseDriftNote() {
        List<Map<String, Object>> audit = new ArrayList<>();
        BenchmarkDriftTracker tracker = new BenchmarkDriftTracker(audit::add);

        // Passing on v200
        assertNull(tracker.record(new TrialRecord(
                "maps.turn_right", "com.google.android.apps.maps", 200L, "11.120",
                true, false, 5_000L, 0L, FailureCategory.NONE)));
        // Flaky failure on same version v200 -> NOT an app-update drift note
        assertNull(tracker.record(new TrialRecord(
                "maps.turn_right", "com.google.android.apps.maps", 200L, "11.120",
                false, false, 5_000L, 0L, FailureCategory.TIMEOUT)));
        // Passing after update to v201 -> version refreshed, zero drift note
        assertNull(tracker.record(new TrialRecord(
                "maps.turn_right", "com.google.android.apps.maps", 201L, "11.121",
                true, false, 4_800L, 0L, FailureCategory.NONE)));

        Summary s = tracker.summary();
        assertEquals(1, s.versionRefreshes());
        assertEquals(0, s.driftNotes().size());
    }

    @Test
    public void replayGateRequiresAtLeast90PercentSuccessAnd2xMedianSpeedup() {
        BenchmarkDriftTracker passing = new BenchmarkDriftTracker(e -> { });
        // 10 replay tasks: 9 pass (90%), cold median = 6000 ms, replay median = 2400 ms (2.5x speedup)
        for (int i = 0; i < 9; i++) {
            passing.record(new TrialRecord(
                    "task." + i, "com.android.settings", 35L, "15",
                    true, true, 6_000L, 2_400L, FailureCategory.NONE));
        }
        passing.record(new TrialRecord(
                "task.9", "com.android.settings", 35L, "15",
                false, true, 6_000L, 2_400L, FailureCategory.ORACLE_FAILED));

        Summary sp = passing.summary();
        assertEquals(10, sp.replayEligibleCount());
        assertEquals(0.90, sp.replaySuccessRate(), 1e-9);
        assertEquals(6_000.0, sp.coldMedianMs(), 1e-9);
        assertEquals(2_400.0, sp.replayMedianMs(), 1e-9);
        assertEquals(2.5, sp.speedupRatio(), 1e-9);
        assertTrue("90% success + 2.5x speedup must pass M3-UI-02 gate", sp.meetsReplayGate());

        // Speedup below 2.0x (1.5x) fails gate even at 100% success
        BenchmarkDriftTracker tooSlow = new BenchmarkDriftTracker(e -> { });
        tooSlow.record(new TrialRecord(
                "task.slow", "com.android.settings", 35L, "15",
                true, true, 3_000L, 2_000L, FailureCategory.NONE));
        assertFalse(tooSlow.summary().meetsReplayGate());

        // Success rate below 90% (80%) fails gate even at 4x speedup
        BenchmarkDriftTracker lowSuccess = new BenchmarkDriftTracker(e -> { });
        for (int i = 0; i < 4; i++) {
            lowSuccess.record(new TrialRecord(
                    "task.ok." + i, "com.android.settings", 35L, "15",
                    true, true, 8_000L, 2_000L, FailureCategory.NONE));
        }
        lowSuccess.record(new TrialRecord(
                "task.fail", "com.android.settings", 35L, "15",
                false, true, 8_000L, 2_000L, FailureCategory.TREE_CHANGED));
        assertFalse(lowSuccess.summary().meetsReplayGate());
    }

    @Test
    public void rejectsFreeTextTokensInvalidRecordsAndHandlesLargeMedianWithoutOverflow() {
        assertThrows(IllegalArgumentException.class, () -> new TrialRecord(
                "call mom @home", "com.spotify.music", 1L, "1.0",
                true, false, 100L, 0L, FailureCategory.NONE));
        assertThrows(IllegalArgumentException.class, () -> new TrialRecord(
                "t1", "bad pkg/name", 1L, "1.0",
                true, false, 100L, 0L, FailureCategory.NONE));
        assertThrows(IllegalArgumentException.class, () -> new TrialRecord(
                "t1", "com.app", 0L, "1.0",
                true, false, 100L, 0L, FailureCategory.NONE));
        assertThrows(IllegalArgumentException.class, () -> new TrialRecord(
                "t1", "com.app", 1L, "1.0",
                true, false, 100L, 0L, FailureCategory.TIMEOUT));
        assertThrows(IllegalArgumentException.class, () -> new TrialRecord(
                "t1", "com.app", 1L, "1.0",
                false, false, 100L, 0L, FailureCategory.NONE));

        // Overflow-safe even median near Long.MAX_VALUE
        double med = BenchmarkDriftTracker.median(List.of(Long.MAX_VALUE - 2, Long.MAX_VALUE));
        assertEquals((double) (Long.MAX_VALUE - 1), med, 1.0);
    }
}
