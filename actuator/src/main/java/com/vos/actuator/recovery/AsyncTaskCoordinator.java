package com.vos.actuator.recovery;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Acknowledge-then-work coordinator for background UI tasks (decision 31, M3-ASYNC-01 #86).
 *
 * <p>Guarantees:
 * <ul>
 *   <li><b>Fast acknowledgement (&lt;= 1 s):</b> starting a UI task emits an immediate plain
 *       acknowledgement, tracking latency against {@link #ACK_BUDGET_MS} (1,000 ms) and auditing
 *       {@code async.ack}.</li>
 *   <li><b>Concurrent fast requests:</b> fast tools ("what time is it", "volume 30") and progress
 *       questions ("how's it going?") execute immediately while the UI task continues running.</li>
 *   <li><b>Single active UI task:</b> a second UI task submitted while one is running is either
 *       queued cleanly (up to {@link #MAX_QUEUED_TASKS}) or declined honestly according to
 *       {@link ContentionPolicy} — never colliding with or silently dropping the active task.</li>
 *   <li><b>Between-utterance delivery:</b> task completion results are NEVER spoken over an active
 *       owner utterance; if the owner is speaking when a task finishes, the result is held and
 *       delivered as soon as {@link #onOwnerUtteranceEnded()} fires.</li>
 * </ul>
 */
public final class AsyncTaskCoordinator {
    /** M3-ASYNC-01 acknowledgement latency budget: 1 second. */
    public static final long ACK_BUDGET_MS = 1_000L;
    public static final int MAX_QUEUED_TASKS = 4;

    public enum ContentionPolicy {
        QUEUE,
        DECLINE_HONESTLY
    }

    public enum SubmissionStatus {
        STARTED,
        QUEUED,
        DECLINED_BUSY
    }

    public record TaskSpec(String taskId, String goal) {
        public TaskSpec {
            Objects.requireNonNull(taskId, "taskId");
            goal = goal == null ? "" : goal.trim();
        }
    }

    public record SubmissionResult(
            SubmissionStatus status,
            String taskId,
            String acknowledgement,
            long ackLatencyMs) { }

    public record PendingAnnouncement(String taskId, String text, long completedAtMs) { }

    /** Seam for delivering spoken/chat announcements to the owner. */
    public interface Announcer {
        void speak(String text);
    }

    private final ContentionPolicy policy;
    private final Announcer announcer;
    private final LongSupplier uptimeMs;
    private final Consumer<Map<String, Object>> audit;

    private TaskSpec activeTask;
    private int activeStep;
    private String activeProgress = "starting";
    private final Deque<TaskSpec> queue = new ArrayDeque<>();
    private boolean ownerSpeaking = false;
    private final Deque<PendingAnnouncement> pendingAnnouncements = new ArrayDeque<>();

    public AsyncTaskCoordinator(
            ContentionPolicy policy,
            Announcer announcer,
            LongSupplier uptimeMs,
            Consumer<Map<String, Object>> audit) {
        this.policy = policy == null ? ContentionPolicy.QUEUE : policy;
        this.announcer = Objects.requireNonNull(announcer, "announcer");
        this.uptimeMs = Objects.requireNonNull(uptimeMs, "uptimeMs");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Submits a UI task. When idle, acknowledges immediately and marks it active; when another UI
     * task is already running, queues or declines honestly per {@link ContentionPolicy}.
     */
    public synchronized SubmissionResult submitUiTask(String taskId, String goal) {
        long t0 = uptimeMs.getAsLong();
        TaskSpec spec = new TaskSpec(taskId, goal);

        if (activeTask == null) {
            activeTask = spec;
            activeStep = 0;
            activeProgress = "starting";
            String ack = "On it — " + spec.goal() + ".";
            deliverOrDefer(spec.taskId(), ack, false);
            long latency = Math.max(0L, uptimeMs.getAsLong() - t0);
            auditEvent("async.ack", Map.of(
                    "task_id", spec.taskId(),
                    "latency_ms", latency,
                    "within_budget", latency <= ACK_BUDGET_MS));
            return new SubmissionResult(SubmissionStatus.STARTED, spec.taskId(), ack, latency);
        }

        if (policy == ContentionPolicy.QUEUE && queue.size() < MAX_QUEUED_TASKS) {
            queue.addLast(spec);
            String ack = "I'm still working on " + activeTask.goal()
                    + ". I queued " + spec.goal() + " next.";
            long latency = Math.max(0L, uptimeMs.getAsLong() - t0);
            auditEvent("async.queued", Map.of(
                    "task_id", spec.taskId(),
                    "active_task_id", activeTask.taskId(),
                    "queue_depth", queue.size()));
            return new SubmissionResult(SubmissionStatus.QUEUED, spec.taskId(), ack, latency);
        }

        String decline = "I'm still working on " + activeTask.goal()
                + ". Ask again once it finishes, or say stop.";
        long latency = Math.max(0L, uptimeMs.getAsLong() - t0);
        auditEvent("async.declined_busy", Map.of(
                "task_id", spec.taskId(),
                "active_task_id", activeTask.taskId()));
        return new SubmissionResult(SubmissionStatus.DECLINED_BUSY, spec.taskId(), decline, latency);
    }

    /** Updates progress of the currently running UI task (for "how's it going?"). */
    public synchronized void updateProgress(String taskId, int step, String stepSummary) {
        if (activeTask != null && activeTask.taskId().equals(taskId)) {
            this.activeStep = Math.max(0, step);
            this.activeProgress = stepSummary == null || stepSummary.isBlank() ? "working" : stepSummary.trim();
        }
    }

    /** Answers "how's it going?" immediately without disturbing the active UI task. */
    public synchronized String progressAnswer() {
        if (activeTask == null) {
            return "Nothing is running right now.";
        }
        StringBuilder sb = new StringBuilder("Working on ").append(activeTask.goal());
        if (activeStep > 0) {
            sb.append(" (step ").append(activeStep).append(": ").append(activeProgress).append(')');
        } else {
            sb.append(" (").append(activeProgress).append(')');
        }
        if (!queue.isEmpty()) {
            sb.append(". ").append(queue.size()).append(queue.size() == 1 ? " task queued." : " tasks queued.");
        } else {
            sb.append('.');
        }
        return sb.toString();
    }

    /**
     * Runs a fast non-UI request ("what time is it", "volume 30") concurrently while a UI task is
     * active — never blocks or cancels the active UI task.
     */
    public <T> T runFastRequest(String requestKind, java.util.function.Supplier<T> fastHandler) {
        Objects.requireNonNull(fastHandler, "fastHandler");
        String activeId;
        synchronized (this) {
            activeId = activeTask == null ? "" : activeTask.taskId();
        }
        T result = fastHandler.get();
        auditEvent("async.fast_interleaved", Map.of(
                "kind", requestKind == null ? "fast" : requestKind,
                "active_task_id", activeId));
        return result;
    }

    /** Marks that the owner is currently speaking; task results will wait until utterance ends. */
    public synchronized void onOwnerUtteranceStarted() {
        this.ownerSpeaking = true;
    }

    /** Marks that the owner finished speaking and flushes any buffered task results in order. */
    public synchronized List<PendingAnnouncement> onOwnerUtteranceEnded() {
        this.ownerSpeaking = false;
        List<PendingAnnouncement> flushed = new ArrayList<>();
        while (!pendingAnnouncements.isEmpty()) {
            PendingAnnouncement next = pendingAnnouncements.removeFirst();
            announcer.speak(next.text());
            flushed.add(next);
            auditEvent("async.result_delivered", Map.of(
                    "task_id", next.taskId(),
                    "deferred_for_speech", true));
        }
        return List.copyOf(flushed);
    }

    /**
     * Completes the active UI task with {@code resultText}. Speaks immediately if the owner is not
     * speaking, or buffers for between-utterance delivery if the owner is mid-utterance. Promotes
     * the next queued UI task if one is waiting.
     */
    public synchronized TaskSpec completeActiveTask(String taskId, String resultText) {
        if (activeTask == null || !activeTask.taskId().equals(taskId)) {
            return null;
        }
        String text = resultText == null ? "Done." : resultText.trim();
        deliverOrDefer(taskId, text, true);

        activeTask = null;
        activeStep = 0;
        activeProgress = "";

        if (!queue.isEmpty()) {
            TaskSpec next = queue.removeFirst();
            activeTask = next;
            activeStep = 0;
            activeProgress = "starting";
            auditEvent("async.dequeued_started", Map.of("task_id", next.taskId()));
            return next;
        }
        return null;
    }

    public synchronized TaskSpec activeTask() {
        return activeTask;
    }

    public synchronized int queueDepth() {
        return queue.size();
    }

    public synchronized int pendingAnnouncementCount() {
        return pendingAnnouncements.size();
    }

    public synchronized boolean isOwnerSpeaking() {
        return ownerSpeaking;
    }

    private void deliverOrDefer(String taskId, String text, boolean isResult) {
        if (ownerSpeaking) {
            pendingAnnouncements.addLast(new PendingAnnouncement(taskId, text, uptimeMs.getAsLong()));
            auditEvent("async.result_buffered", Map.of("task_id", taskId));
        } else {
            announcer.speak(text);
            if (isResult) {
                auditEvent("async.result_delivered", Map.of(
                        "task_id", taskId,
                        "deferred_for_speech", false));
            }
        }
    }

    private void auditEvent(String event, Map<String, Object> extra) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(extra);
        audit.accept(line);
    }
}
