package com.vos.actuator.recovery;

import com.vos.actuator.FastTools;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Multi-step task recovery and undo journal (decision 35, M3-UNDO-02 #105).
 *
 * <p>Records every step that took effect during a task along with its inverse contract:
 * <ul>
 *   <li>{@link Reversibility#REVERSIBLE}: directly reversible with readback verification (e.g.
 *       restoring three changed settings in LIFO order).</li>
 *   <li>{@link Reversibility#VETOED_INVERSE}: reversible through an explicit actuator veto gate
 *       (e.g. removing a folder created by a Files task — undo never bypasses the veto).</li>
 *   <li>{@link Reversibility#NO_UNDO}: act has no safe inverse; named {@code "no_undo"} in failure
 *       and undo reports and never falsely claimed undone.</li>
 * </ul>
 *
 * <p>When a task fails mid-way (e.g. step 4 of 6), {@link #reportFailure} returns a structured
 * {@link FailureReport} naming every step that already took effect, which ones are reversible vs
 * {@code no_undo}, and offering to revert them via {@link #undoTask}.
 */
public final class TaskRecoveryJournal {
    public static final String NO_UNDO_TAG = "no_undo";

    public enum Reversibility {
        REVERSIBLE,
        VETOED_INVERSE,
        NO_UNDO
    }

    /** Seam executing an inverse action and verifying via platform readback (P3: oracle over confession). */
    public interface InverseExecutor {
        FastTools.Status revert();
    }

    /** Seam enforcing the actuator veto / TrustedPath on {@link Reversibility#VETOED_INVERSE} undos. */
    public interface VetoGate {
        /** Returns {@code null} if allowed, or a non-blank veto reason if refused. */
        String checkInverse(String taskId, int stepNumber, String inverseAction);
    }

    /** One step recorded as having taken effect during a task. */
    public static final class AppliedStep {
        public final int stepNumber;
        public final String description;
        public final Reversibility reversibility;
        public final String inverseAction;
        final InverseExecutor executor;
        public final long atMs;
        boolean reverted;

        AppliedStep(
                int stepNumber,
                String description,
                Reversibility reversibility,
                String inverseAction,
                InverseExecutor executor,
                long atMs) {
            this.stepNumber = stepNumber;
            this.description = description;
            this.reversibility = reversibility;
            this.inverseAction = inverseAction;
            this.executor = executor;
            this.atMs = atMs;
        }

        public boolean reverted() {
            return reverted;
        }
    }

    /** Result of reverting one applied step. */
    public record StepUndoOutcome(
            int stepNumber,
            String description,
            FastTools.Status status,
            String detail,
            boolean noUndo,
            boolean vetoed) { }

    /** Report emitted when a task fails mid-way (e.g. step 4 of 6). */
    public record FailureReport(
            String taskId,
            int failedAtStep,
            int totalPlannedSteps,
            String failureReason,
            List<AppliedStep> appliedSteps,
            int reversibleCount,
            int noUndoCount,
            boolean revertOffered,
            String plainSummary) { }

    private final FastTools.AuditGate auditGate;
    private final VetoGate vetoGate;
    private final LongSupplier clockMs;
    private final Consumer<Map<String, Object>> audit;
    private final Map<String, List<AppliedStep>> tasks = new LinkedHashMap<>();

    public TaskRecoveryJournal(
            FastTools.AuditGate auditGate,
            VetoGate vetoGate,
            LongSupplier clockMs,
            Consumer<Map<String, Object>> audit) {
        this.auditGate = Objects.requireNonNull(auditGate, "auditGate");
        this.vetoGate = Objects.requireNonNull(vetoGate, "vetoGate");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** Records a step that took effect during {@code taskId}. */
    public synchronized AppliedStep recordApplied(
            String taskId,
            int stepNumber,
            String description,
            Reversibility reversibility,
            String inverseAction,
            InverseExecutor executor) {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(reversibility, "reversibility");
        if (reversibility != Reversibility.NO_UNDO && executor == null) {
            throw new IllegalArgumentException("reversible step requires an InverseExecutor");
        }
        String desc = description == null ? "" : description.trim();
        String inv = reversibility == Reversibility.NO_UNDO
                ? NO_UNDO_TAG
                : (inverseAction == null ? "" : inverseAction.trim());
        AppliedStep step = new AppliedStep(stepNumber, desc, reversibility, inv, executor, clockMs.getAsLong());
        tasks.computeIfAbsent(taskId, k -> new ArrayList<>()).add(step);

        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "recovery.step_recorded");
        line.put("task_id", taskId);
        line.put("step", stepNumber);
        line.put("reversibility", reversibility.name());
        if (reversibility == Reversibility.NO_UNDO) {
            line.put("inverse", NO_UNDO_TAG);
        }
        audit.accept(line);
        return step;
    }

    /** Returns an immutable snapshot of all steps recorded as having taken effect for {@code taskId}. */
    public synchronized List<AppliedStep> appliedSteps(String taskId) {
        List<AppliedStep> list = tasks.get(taskId);
        return list == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(list));
    }

    /**
     * Builds an honest mid-task failure report naming EVERY step that took effect before the
     * failure, marking non-reversible steps as {@code no_undo}, and offering to revert the
     * reversible ones.
     */
    public synchronized FailureReport reportFailure(
            String taskId, int failedAtStep, int totalPlannedSteps, String failureReason) {
        List<AppliedStep> applied = appliedSteps(taskId);
        int reversible = 0;
        int noUndo = 0;
        List<String> stepLabels = new ArrayList<>();
        for (AppliedStep s : applied) {
            if (!s.reverted) {
                if (s.reversibility == Reversibility.NO_UNDO) {
                    noUndo++;
                    stepLabels.add("step " + s.stepNumber + ": " + s.description + " (" + NO_UNDO_TAG + ")");
                } else {
                    reversible++;
                    stepLabels.add("step " + s.stepNumber + ": " + s.description);
                }
            }
        }
        boolean offerRevert = reversible > 0;
        StringBuilder summary = new StringBuilder();
        summary.append("Stopped at step ").append(failedAtStep);
        if (totalPlannedSteps > 0) {
            summary.append(" of ").append(totalPlannedSteps);
        }
        if (failureReason != null && !failureReason.isBlank()) {
            summary.append(" (").append(failureReason.trim()).append(')');
        }
        summary.append('.');
        if (stepLabels.isEmpty()) {
            summary.append(" Nothing had taken effect.");
        } else {
            summary.append(" Completed before stopping: ").append(String.join("; ", stepLabels)).append('.');
            if (offerRevert) {
                summary.append(" Want me to undo the reversible ")
                        .append(reversible == 1 ? "change?" : reversible + " changes?");
            }
        }

        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "recovery.failure_reported");
        line.put("task_id", taskId);
        line.put("failed_at_step", failedAtStep);
        line.put("applied_count", applied.size());
        line.put("reversible_count", reversible);
        line.put("no_undo_count", noUndo);
        line.put("revert_offered", offerRevert);
        audit.accept(line);

        return new FailureReport(
                taskId, failedAtStep, totalPlannedSteps,
                failureReason == null ? "" : failureReason,
                applied, reversible, noUndo, offerRevert, summary.toString());
    }

    /**
     * Reverts all un-reverted steps of {@code taskId} in reverse (LIFO) order.
     *
     * <p>Fails closed if the audit log is unwritable. Routes {@link Reversibility#VETOED_INVERSE}
     * through {@link VetoGate}, and marks {@link Reversibility#NO_UNDO} honestly as {@code no_undo}.
     */
    public synchronized List<StepUndoOutcome> undoTask(String taskId) {
        if (!auditGate.writable()) {
            auditEvent("recovery.undo_refused", Map.of(
                    "task_id", taskId == null ? "" : taskId,
                    "reason", "audit_unwritable"));
            return List.of(new StepUndoOutcome(0, "task undo", FastTools.Status.FAILED,
                    "audit log cannot be written (fail closed)", false, false));
        }
        List<AppliedStep> list = tasks.get(taskId);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<StepUndoOutcome> outcomes = new ArrayList<>();
        for (int i = list.size() - 1; i >= 0; i--) {
            AppliedStep s = list.get(i);
            if (s.reverted) {
                continue;
            }
            if (s.reversibility == Reversibility.NO_UNDO) {
                StepUndoOutcome out = new StepUndoOutcome(
                        s.stepNumber, s.description, FastTools.Status.FAILED, NO_UNDO_TAG, true, false);
                outcomes.add(out);
                auditEvent("recovery.step_no_undo", Map.of(
                        "task_id", taskId, "step", s.stepNumber, "detail", NO_UNDO_TAG));
                continue;
            }
            if (s.reversibility == Reversibility.VETOED_INVERSE) {
                String vetoReason = vetoGate.checkInverse(taskId, s.stepNumber, s.inverseAction);
                if (vetoReason != null && !vetoReason.isBlank()) {
                    StepUndoOutcome out = new StepUndoOutcome(
                            s.stepNumber, s.description, FastTools.Status.FAILED,
                            "vetoed: " + vetoReason, false, true);
                    outcomes.add(out);
                    auditEvent("recovery.step_vetoed", Map.of(
                            "task_id", taskId, "step", s.stepNumber, "reason", vetoReason));
                    continue;
                }
            }
            FastTools.Status status;
            try {
                FastTools.Status r = s.executor.revert();
                status = r == null ? FastTools.Status.FAILED : r;
            } catch (RuntimeException e) {
                status = FastTools.Status.FAILED;
            }
            if (status == FastTools.Status.VERIFIED || status == FastTools.Status.UNVERIFIED) {
                s.reverted = true;
            }
            String detail = status == FastTools.Status.VERIFIED
                    ? "reverted and verified by readback"
                    : status == FastTools.Status.UNVERIFIED
                            ? "reverted (readback unavailable)"
                            : "revert failed";
            outcomes.add(new StepUndoOutcome(s.stepNumber, s.description, status, detail, false, false));
            auditEvent("recovery.step_reverted", Map.of(
                    "task_id", taskId, "step", s.stepNumber, "status", status.name()));
        }
        return List.copyOf(outcomes);
    }

    private void auditEvent(String event, Map<String, Object> extra) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(extra);
        audit.accept(line);
    }
}
