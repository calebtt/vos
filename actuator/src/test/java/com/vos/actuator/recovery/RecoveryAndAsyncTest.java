package com.vos.actuator.recovery;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.FastTools;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/**
 * Unit tests for {@link TaskRecoveryJournal} (M3-UNDO-02 #105, decision 35) and
 * {@link AsyncTaskCoordinator} (M3-ASYNC-01 #86, decision 31).
 */
public final class RecoveryAndAsyncTest {

    // ---- M3-UNDO-02 (#105): Recovery & Undo ----

    @Test
    public void multiSettingTaskRevertsAllThreeValuesInLifoOrderWithReadback() {
        AtomicInteger vol = new AtomicInteger(30);
        AtomicBoolean darkTheme = new AtomicBoolean(true);
        AtomicInteger brightness = new AtomicInteger(200);
        List<String> order = new ArrayList<>();
        List<Map<String, Object>> audit = new ArrayList<>();

        TaskRecoveryJournal journal = new TaskRecoveryJournal(
                () -> true, (tid, step, inv) -> null, () -> 1_000L, audit::add);

        journal.recordApplied("t-1", 1, "Media volume: 50 -> 30",
                TaskRecoveryJournal.Reversibility.REVERSIBLE, "volume.set(50)", () -> {
                    vol.set(50);
                    order.add("volume");
                    return vol.get() == 50 ? FastTools.Status.VERIFIED : FastTools.Status.FAILED;
                });
        journal.recordApplied("t-1", 2, "Dark theme: off -> on",
                TaskRecoveryJournal.Reversibility.REVERSIBLE, "dark_theme(off)", () -> {
                    darkTheme.set(false);
                    order.add("dark_theme");
                    return !darkTheme.get() ? FastTools.Status.VERIFIED : FastTools.Status.FAILED;
                });
        journal.recordApplied("t-1", 3, "Brightness: 120 -> 200",
                TaskRecoveryJournal.Reversibility.REVERSIBLE, "brightness(120)", () -> {
                    brightness.set(120);
                    order.add("brightness");
                    return brightness.get() == 120 ? FastTools.Status.VERIFIED : FastTools.Status.FAILED;
                });

        List<TaskRecoveryJournal.StepUndoOutcome> outcomes = journal.undoTask("t-1");
        assertEquals(3, outcomes.size());
        for (TaskRecoveryJournal.StepUndoOutcome o : outcomes) {
            assertEquals(FastTools.Status.VERIFIED, o.status());
        }
        assertEquals(List.of("brightness", "dark_theme", "volume"), order);
        assertEquals(50, vol.get());
        assertFalse(darkTheme.get());
        assertEquals(120, brightness.get());
    }

    @Test
    public void folderCreateUndoRunsThroughVetoGateAndRespectsRefusal() {
        AtomicBoolean folderExists = new AtomicBoolean(true);
        AtomicBoolean allowVeto = new AtomicBoolean(false);
        List<String> vetoChecks = new ArrayList<>();
        List<Map<String, Object>> audit = new ArrayList<>();

        TaskRecoveryJournal journal = new TaskRecoveryJournal(
                () -> true,
                (tid, step, inv) -> {
                    vetoChecks.add(tid + ":" + step + ":" + inv);
                    return allowVeto.get() ? null : "owner_confirmation_required";
                },
                () -> 2_000L,
                audit::add);

        journal.recordApplied("t-files", 1, "Created folder Receipts",
                TaskRecoveryJournal.Reversibility.VETOED_INVERSE, "file.rmdir(Receipts)", () -> {
                    folderExists.set(false);
                    return FastTools.Status.VERIFIED;
                });

        // Veto refuses -> folder stays intact, step NOT marked reverted
        List<TaskRecoveryJournal.StepUndoOutcome> blocked = journal.undoTask("t-files");
        assertEquals(1, blocked.size());
        assertTrue(blocked.get(0).vetoed());
        assertEquals(FastTools.Status.FAILED, blocked.get(0).status());
        assertTrue(folderExists.get());
        assertEquals(1, vetoChecks.size());

        // Once veto permits -> folder removed and verified
        allowVeto.set(true);
        List<TaskRecoveryJournal.StepUndoOutcome> allowed = journal.undoTask("t-files");
        assertEquals(1, allowed.size());
        assertFalse(allowed.get(0).vetoed());
        assertEquals(FastTools.Status.VERIFIED, allowed.get(0).status());
        assertFalse(folderExists.get());
    }

    @Test
    public void midTaskFailureAtStep4Of6NamesAppliedStepsMarksNoUndoAndOffersRevert() {
        List<Map<String, Object>> audit = new ArrayList<>();
        AtomicBoolean setting1Reverted = new AtomicBoolean(false);
        AtomicBoolean setting2Reverted = new AtomicBoolean(false);

        TaskRecoveryJournal journal = new TaskRecoveryJournal(
                () -> true, (tid, step, inv) -> null, () -> 3_000L, audit::add);

        journal.recordApplied("t-fail", 1, "Enabled Wi-Fi",
                TaskRecoveryJournal.Reversibility.REVERSIBLE, "wifi(off)", () -> {
                    setting1Reverted.set(true);
                    return FastTools.Status.VERIFIED;
                });
        journal.recordApplied("t-fail", 2, "Set brightness to 80%",
                TaskRecoveryJournal.Reversibility.REVERSIBLE, "brightness(50%)", () -> {
                    setting2Reverted.set(true);
                    return FastTools.Status.VERIFIED;
                });
        journal.recordApplied("t-fail", 3, "Sent status ping",
                TaskRecoveryJournal.Reversibility.NO_UNDO, null, null);

        TaskRecoveryJournal.FailureReport report = journal.reportFailure("t-fail", 4, 6, "target screen missing");
        assertEquals(3, report.appliedSteps().size());
        assertEquals(2, report.reversibleCount());
        assertEquals(1, report.noUndoCount());
        assertTrue(report.revertOffered());
        assertTrue(report.plainSummary().contains("step 4 of 6"));
        assertTrue(report.plainSummary().contains("Enabled Wi-Fi"));
        assertTrue(report.plainSummary().contains("Set brightness to 80%"));
        assertTrue(report.plainSummary().contains("no_undo"));

        // Accepting the revert offer reverts steps 2 and 1, and honestly marks step 3 no_undo
        List<TaskRecoveryJournal.StepUndoOutcome> outcomes = journal.undoTask("t-fail");
        assertEquals(3, outcomes.size());
        assertTrue(outcomes.get(0).noUndo());
        assertEquals(TaskRecoveryJournal.NO_UNDO_TAG, outcomes.get(0).detail());
        assertEquals(FastTools.Status.VERIFIED, outcomes.get(1).status());
        assertEquals(FastTools.Status.VERIFIED, outcomes.get(2).status());
        assertTrue(setting1Reverted.get());
        assertTrue(setting2Reverted.get());
    }

    @Test
    public void undoFailsClosedWhenAuditIsUnwritable() {
        AtomicBoolean ran = new AtomicBoolean(false);
        TaskRecoveryJournal journal = new TaskRecoveryJournal(
                () -> false, (tid, step, inv) -> null, () -> 4_000L, m -> { });
        journal.recordApplied("t-audit", 1, "Changed DND",
                TaskRecoveryJournal.Reversibility.REVERSIBLE, "dnd(all)", () -> {
                    ran.set(true);
                    return FastTools.Status.VERIFIED;
                });
        List<TaskRecoveryJournal.StepUndoOutcome> res = journal.undoTask("t-audit");
        assertEquals(1, res.size());
        assertEquals(FastTools.Status.FAILED, res.get(0).status());
        assertFalse(ran.get());
    }

    // ---- M3-ASYNC-01 (#86): Acknowledge, Then Work ----

    @Test
    public void asyncCoordinatorAcknowledgesFastInterleavesFastToolsQueuesSecondAndDeliversBetweenUtterances() {
        List<String> spoken = new ArrayList<>();
        List<Map<String, Object>> audit = new ArrayList<>();
        AtomicLong clock = new AtomicLong(10_000L);

        AsyncTaskCoordinator coord = new AsyncTaskCoordinator(
                AsyncTaskCoordinator.ContentionPolicy.QUEUE,
                spoken::add,
                clock::get,
                audit::add);

        // 1. Start UI task -> immediate acknowledgement <= 1 s
        AsyncTaskCoordinator.SubmissionResult sub1 = coord.submitUiTask("ui-1", "turn on dark theme");
        assertEquals(AsyncTaskCoordinator.SubmissionStatus.STARTED, sub1.status());
        assertTrue(sub1.ackLatencyMs() <= AsyncTaskCoordinator.ACK_BUDGET_MS);
        assertEquals(1, spoken.size());
        assertTrue(spoken.get(0).contains("turn on dark theme"));

        // 2. While UI task runs, fast requests ("what time is it", "volume 30") run immediately
        coord.updateProgress("ui-1", 2, "Opened Display");
        String timeAns = coord.runFastRequest("time_get", () -> "10:15 PM");
        String volAns = coord.runFastRequest("volume_set", () -> "Volume set to 30%");
        assertEquals("10:15 PM", timeAns);
        assertEquals("Volume set to 30%", volAns);
        assertEquals("ui-1", coord.activeTask().taskId()); // active UI task undisturbed

        // 3. Progress query ("how's it going?") returns live step status
        String progress = coord.progressAnswer();
        assertTrue(progress.contains("turn on dark theme"));
        assertTrue(progress.contains("step 2"));
        assertTrue(progress.contains("Opened Display"));

        // 4. Second UI task is queued cleanly (and progress reflects queue)
        AsyncTaskCoordinator.SubmissionResult sub2 = coord.submitUiTask("ui-2", "check alarm");
        assertEquals(AsyncTaskCoordinator.SubmissionStatus.QUEUED, sub2.status());
        assertEquals(1, coord.queueDepth());
        assertTrue(coord.progressAnswer().contains("1 task queued"));

        // 5. Task finishes WHILE owner is speaking -> result is buffered, NOT spoken over owner!
        coord.onOwnerUtteranceStarted();
        AsyncTaskCoordinator.TaskSpec promoted = coord.completeActiveTask("ui-1", "Dark theme is on. I checked the switch.");
        assertNotNull(promoted);
        assertEquals("ui-2", promoted.taskId());
        assertEquals(1, spoken.size()); // still only initial ack — did NOT talk over owner!
        assertEquals(1, coord.pendingAnnouncementCount());

        // 6. Owner finishes speaking -> buffered result delivered immediately
        List<AsyncTaskCoordinator.PendingAnnouncement> flushed = coord.onOwnerUtteranceEnded();
        assertEquals(1, flushed.size());
        assertEquals(2, spoken.size());
        assertEquals("Dark theme is on. I checked the switch.", spoken.get(1));
        assertEquals(0, coord.pendingAnnouncementCount());
    }

    @Test
    public void declinePolicyHonestyDeclinesSecondUiTask() {
        List<String> spoken = new ArrayList<>();
        AsyncTaskCoordinator coord = new AsyncTaskCoordinator(
                AsyncTaskCoordinator.ContentionPolicy.DECLINE_HONESTLY,
                spoken::add,
                () -> 1_000L,
                m -> { });

        assertEquals(AsyncTaskCoordinator.SubmissionStatus.STARTED,
                coord.submitUiTask("ui-1", "search podcasts").status());
        AsyncTaskCoordinator.SubmissionResult second = coord.submitUiTask("ui-2", "open settings");
        assertEquals(AsyncTaskCoordinator.SubmissionStatus.DECLINED_BUSY, second.status());
        assertTrue(second.acknowledgement().contains("still working on search podcasts"));
        assertEquals(0, coord.queueDepth());
        assertNull(coord.completeActiveTask("ui-1", "Done."));
        assertNull(coord.activeTask());
    }
}
