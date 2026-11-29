package com.vos.session.planning;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Plan-time clarification and mid-task {@code NEEDS_USER} resume (M3-ASK-01 #85, §3.7).
 *
 * <p>Rules:
 * <ul>
 *   <li>When an owner ask is clear (exactly one unambiguous target, or an explicit default applies
 *       and all required slots are filled), {@link #evaluate} returns {@link Decision#PROCEED} with
 *       no question and records {@code readingTaken} so VOS states which reading it took.</li>
 *   <li>When an owner ask is underspecified (multiple ambiguous candidates such as two podcasts,
 *       two downloaded files, or two lights; or a missing required slot), {@link #evaluate} returns
 *       {@link Decision#ASK_ONE_QUESTION} with exactly one short plain question naming the
 *       candidates (never a multi-question interrogation).</li>
 *   <li>When a task runs out of required information mid-way, {@link #pauseMidTask} emits a
 *       {@link PauseToken} carrying {@code NEEDS_USER} and the question; {@link #resumeWithAnswer}
 *       binds the owner's answer (from a verified owner turn) and returns a resumed task state.</li>
 * </ul>
 */
public final class PlanClarifier {
    /** Maximum candidates listed inline in a single spoken clarification question. */
    public static final int MAX_INLINE_CANDIDATES = 4;

    public enum Decision {
        PROCEED,
        ASK_ONE_QUESTION
    }

    /** A candidate match for an underspecified noun in the owner's ask (e.g. podcast, file, light). */
    public record Candidate(String id, String label, String detail) {
        public Candidate {
            Objects.requireNonNull(id, "id");
            label = label == null ? "" : label.trim();
            detail = detail == null ? "" : detail.trim();
        }
    }

    /** Structured plan-time ask submitted to {@link #evaluate}. */
    public record PlanRequest(
            String rawAsk,
            String targetKind,
            List<Candidate> candidates,
            String missingRequiredSlot,
            String defaultReading) {
        public PlanRequest {
            rawAsk = rawAsk == null ? "" : rawAsk.trim();
            targetKind = targetKind == null || targetKind.isBlank() ? "option" : targetKind.trim();
            candidates = candidates == null ? List.of() : List.copyOf(candidates);
            missingRequiredSlot = missingRequiredSlot == null || missingRequiredSlot.isBlank()
                    ? null : missingRequiredSlot.trim();
            defaultReading = defaultReading == null || defaultReading.isBlank()
                    ? null : defaultReading.trim();
        }
    }

    /** Result of plan-time clarification evaluation. */
    public record ClarificationResult(
            Decision decision,
            String question,
            String readingTaken,
            Candidate chosenCandidate) {
        public boolean asked() {
            return decision == Decision.ASK_ONE_QUESTION;
        }
    }

    /** Mid-task {@code NEEDS_USER} suspension carrying the question and missing slot. */
    public record PauseToken(
            String tokenId,
            String taskId,
            String missingSlot,
            String question,
            String status) { }

    /** Resumed mid-task state after the owner answers a {@link PauseToken}. */
    public record ResumedTask(
            String taskId,
            String tokenId,
            String resolvedSlot,
            String ownerAnswer,
            String ownerTurnId) { }

    private final Consumer<Map<String, Object>> audit;
    private final Map<String, PauseToken> paused = new LinkedHashMap<>();

    public PlanClarifier(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Evaluates a {@link PlanRequest}. Asks at most ONE short question on underspecified asks;
     * proceeds immediately on clear asks and states {@code readingTaken}.
     */
    public ClarificationResult evaluate(PlanRequest req) {
        Objects.requireNonNull(req, "req");

        // 1. Missing required slot (e.g. recipient, destination, amount) -> ask one short question.
        if (req.missingRequiredSlot() != null) {
            String q = "Which " + req.missingRequiredSlot() + " do you want?";
            auditEvent("plan.clarify_asked", Map.of(
                    "reason", "missing_slot",
                    "slot", req.missingRequiredSlot()));
            return new ClarificationResult(Decision.ASK_ONE_QUESTION, q, null, null);
        }

        // 2. Multiple ambiguous candidates -> ask one short question naming them.
        if (req.candidates().size() >= 2) {
            String q = formatCandidateQuestion(req.targetKind(), req.candidates());
            auditEvent("plan.clarify_asked", Map.of(
                    "reason", "ambiguous_candidates",
                    "kind", req.targetKind(),
                    "candidate_count", req.candidates().size()));
            return new ClarificationResult(Decision.ASK_ONE_QUESTION, q, null, null);
        }

        // 3. Single clear candidate -> proceed, stating the reading taken.
        if (req.candidates().size() == 1) {
            Candidate only = req.candidates().get(0);
            String reading = req.defaultReading() != null
                    ? req.defaultReading()
                    : "Using " + only.label() + ".";
            auditEvent("plan.clarify_proceed", Map.of(
                    "reason", "single_candidate",
                    "kind", req.targetKind()));
            return new ClarificationResult(Decision.PROCEED, null, reading, only);
        }

        // 4. Clear self-contained request with no ambiguous candidates -> proceed without asking.
        String reading = req.defaultReading() != null
                ? req.defaultReading()
                : "Proceeding with: " + req.rawAsk();
        auditEvent("plan.clarify_proceed", Map.of(
                "reason", "clear_ask",
                "kind", req.targetKind()));
        return new ClarificationResult(Decision.PROCEED, null, reading, null);
    }

    /**
     * Suspends a task mid-way with {@code NEEDS_USER} when required information runs out.
     */
    public synchronized PauseToken pauseMidTask(String taskId, String missingSlot, String question) {
        Objects.requireNonNull(taskId, "taskId");
        String slot = missingSlot == null || missingSlot.isBlank() ? "detail" : missingSlot.trim();
        String q = question == null || question.isBlank()
                ? "What " + slot + " should I use?"
                : ensureSingleQuestion(question);
        String tokenId = "ask-" + UUID.randomUUID().toString().substring(0, 8);
        PauseToken token = new PauseToken(tokenId, taskId, slot, q, "NEEDS_USER");
        paused.put(tokenId, token);
        auditEvent("plan.mid_task_needs_user", Map.of(
                "task_id", taskId,
                "token_id", tokenId,
                "slot", slot,
                "status", "NEEDS_USER"));
        return token;
    }

    /**
     * Resumes a paused mid-task {@code NEEDS_USER} token once the owner answers in a verified
     * owner turn. Returns {@code null} if the token is unknown or the answer/turn is missing.
     */
    public synchronized ResumedTask resumeWithAnswer(String tokenId, String ownerTurnId, String ownerAnswer) {
        if (tokenId == null || ownerTurnId == null || !ownerTurnId.startsWith("owner_turn:")
                || ownerAnswer == null || ownerAnswer.isBlank()) {
            auditEvent("plan.mid_task_resume_refused", Map.of(
                    "token_id", tokenId == null ? "" : tokenId,
                    "reason", "invalid_owner_answer"));
            return null;
        }
        PauseToken token = paused.remove(tokenId);
        if (token == null) {
            auditEvent("plan.mid_task_resume_refused", Map.of(
                    "token_id", tokenId,
                    "reason", "unknown_token"));
            return null;
        }
        ResumedTask resumed = new ResumedTask(
                token.taskId(), tokenId, token.missingSlot(), ownerAnswer.trim(), ownerTurnId);
        auditEvent("plan.mid_task_resumed", Map.of(
                "task_id", token.taskId(),
                "token_id", tokenId,
                "slot", token.missingSlot(),
                "owner_turn", ownerTurnId));
        return resumed;
    }

    public synchronized List<PauseToken> pendingPauses() {
        return Collections.unmodifiableList(new ArrayList<>(paused.values()));
    }

    static String formatCandidateQuestion(String targetKind, List<Candidate> candidates) {
        int shown = Math.min(MAX_INLINE_CANDIDATES, candidates.size());
        List<String> labels = new ArrayList<>(shown);
        for (int i = 0; i < shown; i++) {
            labels.add(candidates.get(i).label());
        }
        StringBuilder sb = new StringBuilder("Which ").append(targetKind).append(": ");
        if (shown == 2) {
            sb.append(labels.get(0)).append(" or ").append(labels.get(1));
        } else {
            for (int i = 0; i < shown; i++) {
                if (i > 0) {
                    sb.append(i == shown - 1 ? ", or " : ", ");
                }
                sb.append(labels.get(i));
            }
        }
        int extra = candidates.size() - shown;
        if (extra > 0) {
            sb.append(" (or ").append(extra).append(" other").append(extra == 1 ? "" : "s").append(')');
        }
        sb.append('?');
        return sb.toString();
    }

    private static String ensureSingleQuestion(String raw) {
        String s = raw.trim().replaceAll("[\\r\\n]+", " ");
        int qIdx = s.indexOf('?');
        if (qIdx >= 0) {
            return s.substring(0, qIdx + 1);
        }
        return s.endsWith(".") ? s.substring(0, s.length() - 1) + "?" : s + "?";
    }

    private void auditEvent(String event, Map<String, Object> extra) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(extra);
        audit.accept(line);
    }
}
