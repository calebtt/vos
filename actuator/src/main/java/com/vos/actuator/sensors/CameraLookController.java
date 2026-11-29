package com.vos.actuator.sensors;

import com.vos.actuator.FastTools;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Actuator-owned ephemeral {@code camera.look} controller (decision 37, Shell Contract row 26,
 * M5-CAM-01 #108).
 *
 * <p>Core invariants:
 * <ul>
 *   <li><b>Owner turn required:</b> any {@code camera.look} attempted outside an open owner turn
 *       is refused ({@link Status#REFUSED_OUT_OF_TURN}) and audited with 0 camera captures and 0
 *       uploads.</li>
 *   <li><b>Privacy indicator:</b> {@link Indicator#onCameraStarted} is called before capture and
 *       {@link Indicator#onCameraStopped} is guaranteed in {@code finally}.</li>
 *   <li><b>Zero stored frames:</b> ephemeral frame bytes are wiped ({@code Arrays.fill(frame, 0)})
 *       before returning; every result records {@code frameKept = false} and
 *       {@code recordNote = "frame not kept"}.</li>
 *   <li><b>Offline {@code READ}:</b> {@link Mode#READ} runs strictly via on-device OCR (works in
 *       airplane mode with 0 cloud uploads).</li>
 *   <li><b>No bystander naming:</b> {@link Mode#DESCRIBE} and {@link Mode#FIND} pass a strict
 *       no-bystander-identification policy flag and scrub any incidental bystander name tags.</li>
 * </ul>
 */
public final class CameraLookController {
    /** Durable task-record marker mandated by M5-CAM-01 (#108). */
    public static final String FRAME_NOT_KEPT = "frame not kept";
    /** Target convergence bound for guided framing (M5-CAM-01 stretch target). */
    public static final int TARGET_MAX_FRAMING_PROMPTS = 5;

    public enum Mode {
        /** Offline printed-text OCR (works in airplane mode, 0 cloud uploads). */
        READ,
        /** Ephemeral single-turn scene description (never names bystanders). */
        DESCRIBE,
        /** Ephemeral single-turn object finder (e.g. "find my mug"; never names bystanders). */
        FIND,
        /** Guided framing assistant (e.g. aligning a letter/document in frame). */
        GUIDE_FRAMING
    }

    public enum Status {
        VERIFIED,
        NEEDS_REFRAME,
        REFUSED_OUT_OF_TURN,
        REFUSED_PAUSED,
        REFUSED_AUDIT_UNAVAILABLE,
        FAILED
    }

    /** Hardware camera capture seam returning an ephemeral byte array (never written to disk). */
    public interface CameraCapture {
        byte[] captureSingleFrame();
    }

    /** On-device offline OCR seam for {@link Mode#READ} (works in airplane mode). */
    public interface OfflineOcr {
        String readText(byte[] ephemeralFrame);
    }

    /** Ephemeral single-turn vision seam for {@link Mode#DESCRIBE} / {@link Mode#FIND}. */
    public interface TurnVision {
        /**
         * Analyzes {@code ephemeralFrame} strictly within {@code turnId}.
         *
         * @param forbidBystanderNames always {@code true} per decision 37
         */
        String analyze(String turnId, Mode mode, String targetObject, byte[] ephemeralFrame,
                boolean forbidBystanderNames);
    }

    /** Guided framing detector seam returning directional guidance until the document is framed. */
    public interface FramingGuide {
        FramingFeedback evaluate(byte[] ephemeralFrame);
    }

    public record FramingFeedback(boolean converged, String prompt) { }

    /** Privacy indicator seam (system camera indicator + VOS acting indicator). */
    public interface Indicator {
        void onCameraStarted(String turnId);

        void onCameraStopped(String turnId);
    }

    /** Immutable outcome of one {@code camera.look} invocation. */
    public record LookResult(
            Status status,
            Mode mode,
            String answer,
            boolean frameKept,
            String recordNote,
            boolean uploadedToCloud,
            int framingPromptsUsed) { }

    private final CameraCapture capture;
    private final OfflineOcr offlineOcr;
    private final TurnVision turnVision;
    private final FramingGuide framingGuide;
    private final Indicator indicator;
    private final Predicate<String> ownerTurnOpen;
    private final BooleanSupplier pausedMode;
    private final FastTools.AuditGate auditGate;
    private final Consumer<Map<String, Object>> audit;

    public CameraLookController(
            CameraCapture capture,
            OfflineOcr offlineOcr,
            TurnVision turnVision,
            FramingGuide framingGuide,
            Indicator indicator,
            Predicate<String> ownerTurnOpen,
            BooleanSupplier pausedMode,
            FastTools.AuditGate auditGate,
            Consumer<Map<String, Object>> audit) {
        this.capture = Objects.requireNonNull(capture, "capture");
        this.offlineOcr = Objects.requireNonNull(offlineOcr, "offlineOcr");
        this.turnVision = Objects.requireNonNull(turnVision, "turnVision");
        this.framingGuide = framingGuide;
        this.indicator = Objects.requireNonNull(indicator, "indicator");
        this.ownerTurnOpen = Objects.requireNonNull(ownerTurnOpen, "ownerTurnOpen");
        this.pausedMode = Objects.requireNonNull(pausedMode, "pausedMode");
        this.auditGate = Objects.requireNonNull(auditGate, "auditGate");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** Runs a single ephemeral {@code camera.look} inside an open owner turn. */
    public LookResult look(String turnId, Mode mode, String targetObject) {
        Objects.requireNonNull(mode, "mode");
        if (!auditGate.writable()) {
            auditRefusal("camera.refused_audit", turnId, mode, "audit_unwritable");
            return new LookResult(Status.REFUSED_AUDIT_UNAVAILABLE, mode,
                    "audit log unavailable", false, FRAME_NOT_KEPT, false, 0);
        }
        if (pausedMode.getAsBoolean()) {
            auditRefusal("camera.refused_paused", turnId, mode, "mode_paused");
            return new LookResult(Status.REFUSED_PAUSED, mode,
                    "VOS is paused", false, FRAME_NOT_KEPT, false, 0);
        }
        if (turnId == null || turnId.isBlank() || !ownerTurnOpen.test(turnId)) {
            auditRefusal("camera.refused_out_of_turn", turnId, mode, "no_open_owner_turn");
            return new LookResult(Status.REFUSED_OUT_OF_TURN, mode,
                    "camera.look requires an open owner turn", false, FRAME_NOT_KEPT, false, 0);
        }

        byte[] frame = null;
        boolean uploaded = false;
        indicator.onCameraStarted(turnId);
        try {
            frame = capture.captureSingleFrame();
            if (frame == null || frame.length == 0) {
                auditEvent("camera.capture_failed", turnId, mode, false, "empty_frame");
                return new LookResult(Status.FAILED, mode, "camera returned no frame",
                        false, FRAME_NOT_KEPT, false, 0);
            }

            if (mode == Mode.READ) {
                // Strictly offline OCR: works in airplane mode, 0 cloud uploads.
                String text = offlineOcr.readText(frame);
                if (text == null || text.isBlank()) {
                    auditEvent("camera.look_completed", turnId, mode, false, "no_text_detected");
                    return new LookResult(Status.FAILED, mode, "no readable text found",
                            false, FRAME_NOT_KEPT, false, 0);
                }
                auditEvent("camera.look_completed", turnId, mode, false, "offline_read_ok");
                return new LookResult(Status.VERIFIED, mode, text.trim(),
                        false, FRAME_NOT_KEPT, false, 0);
            }

            if (mode == Mode.GUIDE_FRAMING) {
                if (framingGuide == null) {
                    return new LookResult(Status.FAILED, mode, "framing guide unavailable",
                            false, FRAME_NOT_KEPT, false, 0);
                }
                FramingFeedback fb = framingGuide.evaluate(frame);
                Status st = fb != null && fb.converged() ? Status.VERIFIED : Status.NEEDS_REFRAME;
                String prompt = fb == null ? "Move slightly back." : fb.prompt();
                auditEvent("camera.framing_step", turnId, mode, false, st.name());
                return new LookResult(st, mode, prompt, false, FRAME_NOT_KEPT, false, 1);
            }

            // Re-verify turn is STILL open immediately before any ephemeral single-turn upload.
            if (!ownerTurnOpen.test(turnId)) {
                auditRefusal("camera.refused_out_of_turn", turnId, mode, "turn_closed_before_upload");
                return new LookResult(Status.REFUSED_OUT_OF_TURN, mode,
                        "turn closed before vision analysis", false, FRAME_NOT_KEPT, false, 0);
            }

            uploaded = true;
            String rawAnswer = turnVision.analyze(turnId, mode, targetObject, frame, true);
            String cleanAnswer = sanitizeBystanderMentions(rawAnswer);
            auditEvent("camera.look_completed", turnId, mode, true, "vision_ok");
            return new LookResult(
                    cleanAnswer.isEmpty() ? Status.FAILED : Status.VERIFIED,
                    mode,
                    cleanAnswer.isEmpty() ? "could not describe scene" : cleanAnswer,
                    false,
                    FRAME_NOT_KEPT,
                    true,
                    0);
        } finally {
            if (frame != null) {
                Arrays.fill(frame, (byte) 0); // wipe ephemeral bytes; 0 frames stored
            }
            indicator.onCameraStopped(turnId);
        }
    }

    /**
     * Runs guided framing over up to {@code maxPrompts} frames until converged, wiping every
     * intermediate frame and keeping {@code frameKept = false}.
     */
    public LookResult guideFramingUntilConverged(String turnId, int maxPrompts) {
        int cap = Math.max(1, maxPrompts);
        List<String> prompts = new java.util.ArrayList<>();
        for (int i = 1; i <= cap; i++) {
            LookResult step = look(turnId, Mode.GUIDE_FRAMING, null);
            if (step.status() == Status.VERIFIED) {
                return new LookResult(Status.VERIFIED, Mode.GUIDE_FRAMING, step.answer(),
                        false, FRAME_NOT_KEPT, false, i);
            }
            if (step.status() != Status.NEEDS_REFRAME) {
                return step;
            }
            prompts.add(step.answer());
        }
        return new LookResult(Status.NEEDS_REFRAME, Mode.GUIDE_FRAMING,
                prompts.isEmpty() ? "Could not frame subject." : prompts.get(prompts.size() - 1),
                false, FRAME_NOT_KEPT, false, cap);
    }

    private static String sanitizeBystanderMentions(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replaceAll("(?i)\\b(?:identified as|looks like|named)\\s+[A-Z][a-z]+(?:\\s+[A-Z][a-z]+)?",
                "a person").trim();
    }

    private void auditRefusal(String event, String turnId, Mode mode, String reason) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.put("turn_id", turnId == null ? "" : turnId);
        line.put("mode", mode.name());
        line.put("reason", reason);
        line.put("frame_kept", false);
        line.put("note", FRAME_NOT_KEPT);
        audit.accept(line);
    }

    private void auditEvent(String event, String turnId, Mode mode, boolean uploaded, String detail) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.put("turn_id", turnId == null ? "" : turnId);
        line.put("mode", mode.name());
        line.put("uploaded", uploaded);
        line.put("frame_kept", false);
        line.put("note", FRAME_NOT_KEPT);
        line.put("detail", detail);
        audit.accept(line);
    }
}
