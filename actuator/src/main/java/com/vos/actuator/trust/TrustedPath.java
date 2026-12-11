package com.vos.actuator.trust;

import com.vos.actuator.FastTools;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.json.JSONObject;

/**
 * Actuator-owned Trusted Path state machine for irreversible and catastrophic acts
 * ({@code docs/TARGET-PLAN.md} §5.5, M2-TP-01..04 #148–#151, M2-CHAT-02 #71, M2-ORIGIN-01 #153).
 *
 * <p>Execution order (every gate fails closed):
 * <ol>
 *   <li>Audit writability check ({@link FastTools.AuditGate}).</li>
 *   <li>Actuator {@link OriginGate} authorization (mode, turnId, caller UID, origin, tier).</li>
 *   <li>Canonical resolved-arg freezing + SHA-256 hashing + OS-framed announcement building
 *       ({@link CanonicalArgs}).</li>
 *   <li>{@link OwnerPresence} check: absence of presence defers into {@link DeferQueue}
 *       ({@link Status#DEFERRED}, 0 dispatches; M2-TP-03).</li>
 *   <li>Spoken path (Full + Voice): requires a live {@link SpeechInterruptMonitor} (VAD), speaks
 *       via actuator {@link HouseVoice}, waits {@code 1.5 s * multiplier} guard window; any TTS
 *       error, muted output, or speech onset cancels (0 dispatches; M2-TP-02). Catastrophic acts
 *       also require offline-grammar {@code "yes"}; silence cancels (M2-TP-04).</li>
 *   <li>Typed / Quiet path: actuator confirmation card bound to {@code announcementSha256}
 *       (notifications have Cancel-only, NEVER Confirm!), {@code 5 s * multiplier} countdown;
 *       Cancel or any typed character cancels. Catastrophic acts require a verified
 *       {@link TypedYesProof} satisfying ALL §5.5 step 6b invariants (#71).</li>
 *   <li>Write dispatch audit line (with {@code announcement_sha256} &amp; {@code args_sha256}),
 *       dispatch strictly from {@link CanonicalArgs.FrozenAct}, and play verified earcon on
 *       verified dispatch (M2-TP-01).</li>
 * </ol>
 */
public final class TrustedPath {
    /** §5.5 step 4 spoken guard window base duration: 1.5 s (never shortened, lengthenable up to 10x). */
    public static final long BASE_SPOKEN_GUARD_MS = 1_500L;
    /** §5.5 typed/Quiet visible guard countdown base duration: 5 s (never shortened, up to 10x). */
    public static final long BASE_TYPED_GUARD_MS = 5_000L;
    /** §5.5 step 6b catastrophic confirmation timeout: 30 s. */
    public static final long CATASTROPHIC_TIMEOUT_MS = 30_000L;
    public static final int MIN_GUARD_MULTIPLIER = 1;
    public static final int MAX_GUARD_MULTIPLIER = 10;

    public enum Status {
        VERIFIED,
        UNVERIFIED,
        CANCELLED,
        DEFERRED,
        UNAUTHORIZED,
        PAUSED,
        LOCKED_DENIED,
        FAILED
    }

    public enum TypedInputSource {
        IME_SINGLE_CHAR_COMMITS,
        PASTE,
        ACTION_SET_TEXT,
        ACCESSIBILITY,
        GESTURE_OR_INJECT,
        ADB_KEY_EVENT,
        NOTIFICATION_DIRECT_REPLY,
        BUBBLE,
        SESSION_TEXT,
        UNKNOWN
    }

    /** §5.5 step 6b proof bundle captured by the actuator's confirmation card. */
    public record TypedYesProof(
            String text,
            String boundAnnouncementSha256,
            TypedInputSource inputSource,
            int singleCharCommitCount,
            long elapsedSinceCardMs,
            boolean windowObscured) { }

    /** Actuator-drawn confirmation card descriptor (notifications carry Cancel-only, NEVER Confirm). */
    public record ConfirmationCard(
            String announcementText,
            String announcementSha256,
            String argsSha256,
            OriginGate.ActionTier tier,
            long guardCountdownMs,
            boolean catastrophicRequiresTypedYes,
            boolean filterTouchesWhenObscured,
            boolean notificationHasConfirmAction) { }

    public record Outcome(
            Status status,
            String detail,
            CanonicalArgs.FrozenAct frozenAct,
            DeferQueue.DeferredItem deferredItem) { }

    /** Spoken house-voice outcome (actuator-only TTS). */
    public enum SpeakOutcome { COMPLETED, INTERRUPTED_BY_SPEECH, CANCELLED, ERROR_OR_SILENT }

    /** Actuator-only house-voice speaker seam. */
    public interface HouseVoice {
        SpeakOutcome speak(String announcementText, SpeechInterruptMonitor interruptMonitor);
    }

    /**
     * Actuator VAD / speech-onset interrupt monitor (§5.5 step 4).
     * Must fail closed ({@link #isAvailable()} == false) until an on-device VAD is wired.
     */
    public interface SpeechInterruptMonitor {
        boolean isAvailable();

        /**
         * Waits for {@code durationMs}. Returns {@code true} if ANY speech onset or cancel signal
         * occurred during the window (meaning CANCEL the act), {@code false} only if the entire
         * guard window elapsed cleanly with no speech.
         */
        boolean awaitGuardWindowInterrupted(long durationMs);
    }

    /** Bundled offline grammar recognizer for catastrophic spoken "yes" (§5.5 step 6). */
    public interface OfflineYesRecognizer {
        /** Returns true ONLY when the owner spoke "yes" within {@code timeoutMs}; silence -> false. */
        boolean awaitSpokenYes(long timeoutMs);
    }

    public enum TypedGuardOutcome { ELAPSED_CLEAN, CANCELLED_BY_TAP, CANCELLED_BY_TYPING, OBSCURED_OR_ERROR }

    /** Actuator-owned chat confirmation card UI seam (model cannot draw or spoof it). */
    public interface TypedConfirmationUi {
        TypedGuardOutcome runGuardCountdown(ConfirmationCard card);

        /** Returns the submitted {@link TypedYesProof}, or {@code null} on timeout/cancel. */
        TypedYesProof awaitTypedYes(ConfirmationCard card, long timeoutMs);
    }

    /** Executes the act strictly from the frozen canonical args and verifies via actuator oracle. */
    public interface Dispatcher {
        FastTools.Status dispatch(CanonicalArgs.FrozenAct frozenAct);
    }

    /** Plays the verified earcon after a verified irreversible dispatch (M2-TP-01). */
    public interface VerifiedEarcon {
        void playVerified();

        VerifiedEarcon NOOP = () -> { };
    }

    private final OriginGate originGate;
    private final OwnerPresence presence;
    private final DeferQueue deferQueue;
    private final FastTools.AuditGate auditGate;
    private final Consumer<Map<String, Object>> audit;
    private final HouseVoice houseVoice;
    private final SpeechInterruptMonitor speechMonitor;
    private final OfflineYesRecognizer offlineYes;
    private final TypedConfirmationUi typedUi;
    private final Dispatcher dispatcher;
    private final VerifiedEarcon earcon;

    private volatile int guardMultiplier = MIN_GUARD_MULTIPLIER;
    private volatile boolean quietHeadsetSpeech = false;

    public TrustedPath(
            OriginGate originGate,
            OwnerPresence presence,
            DeferQueue deferQueue,
            FastTools.AuditGate auditGate,
            Consumer<Map<String, Object>> audit,
            HouseVoice houseVoice,
            SpeechInterruptMonitor speechMonitor,
            OfflineYesRecognizer offlineYes,
            TypedConfirmationUi typedUi,
            Dispatcher dispatcher,
            VerifiedEarcon earcon) {
        this.originGate = Objects.requireNonNull(originGate, "originGate");
        this.presence = Objects.requireNonNull(presence, "presence");
        this.deferQueue = Objects.requireNonNull(deferQueue, "deferQueue");
        this.auditGate = Objects.requireNonNull(auditGate, "auditGate");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.houseVoice = houseVoice;
        this.speechMonitor = speechMonitor;
        this.offlineYes = offlineYes;
        this.typedUi = typedUi;
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        this.earcon = earcon == null ? VerifiedEarcon.NOOP : earcon;
    }

    /**
     * P13: owner may lengthen the spoken guard window and typed countdown up to 10x, NEVER shorten
     * below 1x (1.5 s spoken / 5 s typed). Returns false if out of range.
     */
    public boolean setGuardMultiplier(int multiplier) {
        if (multiplier < MIN_GUARD_MULTIPLIER || multiplier > MAX_GUARD_MULTIPLIER) {
            auditEvent("trusted_path.guard_multiplier_refused", Map.of("requested", multiplier));
            return false;
        }
        this.guardMultiplier = multiplier;
        return true;
    }

    public int guardMultiplier() {
        return guardMultiplier;
    }

    public void setQuietHeadsetSpeech(boolean enabled) {
        this.quietHeadsetSpeech = enabled;
    }

    /**
     * Runs an action request through origin authorization, presence verification, trusted-path
     * confirmation (when irreversible/catastrophic), audit logging, and dispatch.
     */
    public Outcome execute(
            String turnId,
            int callingUid,
            String toolName,
            JSONObject resolvedArgs,
            boolean vtbIrreversibleOverride,
            boolean commitButtonDetected,
            boolean isUiTap,
            boolean containsSecret) {
        OriginGate.ActionTier tier = CanonicalArgs.classify(
                toolName, resolvedArgs, vtbIrreversibleOverride, commitButtonDetected);

        if (tier != OriginGate.ActionTier.READ && !auditGate.writable()) {
            return new Outcome(Status.FAILED, "audit log cannot be written (fail closed)", null, null);
        }

        OriginGate.AuthResult auth = originGate.authorize(turnId, callingUid, toolName, tier);
        switch (auth.decision()) {
            case PAUSED:
                return new Outcome(Status.PAUSED, auth.reason(), null, null);
            case UNAUTHORIZED:
                return new Outcome(Status.UNAUTHORIZED, auth.reason(), null, null);
            case LOCKED_ALLOWLIST_DENIED:
                return new Outcome(Status.LOCKED_DENIED, auth.reason(), null, null);
            case ALLOW: {
                CanonicalArgs.FrozenAct frozen = CanonicalArgs.freeze(
                        toolName, resolvedArgs, vtbIrreversibleOverride, commitButtonDetected,
                        isUiTap, containsSecret, false);
                return dispatchFrozen(auth.turn(), frozen, OwnerPresence.Leg.NONE, "direct", false);
            }
            case DEFER_REQUIRED: {
                CanonicalArgs.FrozenAct frozen = CanonicalArgs.freeze(
                        toolName, resolvedArgs, vtbIrreversibleOverride, commitButtonDetected,
                        isUiTap, containsSecret, true);
                return deferAct(auth.turn(), frozen, auth.reason());
            }
            case REQUIRE_TRUSTED_PATH:
                break;
            default:
                return new Outcome(Status.FAILED, "unexpected origin decision: " + auth.decision(), null, null);
        }

        OriginGate.Turn turn = auth.turn();
        boolean typedMode = turn.channel() == OriginGate.TurnChannel.TYPED
                || originGate.mode() == OriginGate.AgentMode.QUIET;

        CanonicalArgs.FrozenAct frozen = CanonicalArgs.freeze(
                toolName, resolvedArgs, vtbIrreversibleOverride, commitButtonDetected,
                isUiTap, containsSecret, typedMode);

        // §5.5 step 5: Check owner presence. Absent presence -> DEFERRED (M2-TP-03), never silent dispatch.
        OwnerPresence.CheckResult pres = presence.check(turn.summonSource(), turn.summonHeadsetId());
        if (!pres.present()) {
            return deferAct(turn, frozen, pres.reason());
        }

        if (typedMode) {
            return runTypedPath(turn, frozen, pres);
        }
        return runSpokenPath(turn, frozen, pres);
    }

    /**
     * Re-runs a deferred item chosen by the owner during a fresh owner turn. Authorizes the caller
     * FIRST (a forged/closed/non-owner turnId can never inspect or delete deferred items), verifies
     * the stored canonical arguments without allowing caller overrides, durably consumes the item
     * before dispatch, and runs the FULL trusted path under fresh presence. Deferred UI taps are
     * refused with {@code replan_required} so the Conductor re-plans them.
     */
    public Outcome replayDeferred(String turnId, int callingUid, String deferId) {
        OriginGate.AuthResult gate = originGate.authorize(
                turnId, callingUid, "defer.replay", OriginGate.ActionTier.IRREVERSIBLE);
        if (gate.decision() == OriginGate.Decision.PAUSED) {
            return new Outcome(Status.PAUSED, gate.reason(), null, null);
        }
        if (gate.decision() != OriginGate.Decision.REQUIRE_TRUSTED_PATH
                || gate.turn() == null
                || gate.turn().origin() != OriginGate.Origin.OWNER_TURN) {
            return new Outcome(Status.UNAUTHORIZED, "replay requires an open owner turn: " + gate.reason(), null, null);
        }

        DeferQueue.PeekResult lookup = deferQueue.lookup(deferId);
        DeferQueue.DeferredItem peeked = lookup.item();
        if (peeked == null) {
            if (lookup.loadPending()) {
                return new Outcome(Status.FAILED, "defer queue temporarily unavailable", null, null);
            }
            return new Outcome(Status.FAILED, "deferred item not found or expired", null, null);
        }
        if (peeked.replanRequired()) {
            auditEvent("trusted_path.deferred_ui_replan_required", Map.of(
                    "defer_id", peeked.deferId(),
                    "tool", peeked.toolName()));
            return new Outcome(Status.FAILED, "deferred UI tap requires re-plan before execution", null, peeked);
        }

        JSONObject storedArgs;
        try {
            storedArgs = new JSONObject(peeked.canonicalArgsJson());
        } catch (Exception e) {
            return new Outcome(Status.FAILED, "invalid stored deferred args", null, peeked);
        }
        boolean forceIrreversible = peeked.tier() == OriginGate.ActionTier.IRREVERSIBLE
                || peeked.tier() == OriginGate.ActionTier.CATASTROPHIC;
        CanonicalArgs.FrozenAct integrityCheck = CanonicalArgs.freeze(
                peeked.toolName(), storedArgs, forceIrreversible, false, false, false, false);
        if (!peeked.argsSha256().equals(integrityCheck.argsSha256())) {
            auditEvent("trusted_path.deferred_integrity_mismatch", Map.of(
                    "defer_id", peeked.deferId(),
                    "tool", peeked.toolName()));
            return new Outcome(Status.FAILED, "deferred args integrity mismatch", null, peeked);
        }

        // Durably consume BEFORE running full TrustedPath + dispatch so it cannot resurrect.
        DeferQueue.DeferredItem consumed = deferQueue.consume(deferId);
        if (consumed == null) {
            return new Outcome(Status.FAILED, "failed to durably consume deferred item", null, null);
        }
        return execute(turnId, callingUid, consumed.toolName(), storedArgs, forceIrreversible, false, false, false);
    }

    private Outcome runSpokenPath(
            OriginGate.Turn turn, CanonicalArgs.FrozenAct frozen, OwnerPresence.CheckResult pres) {
        // Fail closed when house voice or VAD speech-interrupt monitor is missing/unavailable.
        if (houseVoice == null || speechMonitor == null || !speechMonitor.isAvailable()) {
            auditCancelled(turn, frozen, "spoken_path_unavailable_no_vad_or_tts");
            return new Outcome(Status.FAILED, "spoken trusted path unavailable (missing house voice or VAD)", frozen, null);
        }
        SpeakOutcome spoke = houseVoice.speak(frozen.announcementText(), speechMonitor);
        if (spoke != SpeakOutcome.COMPLETED) {
            auditCancelled(turn, frozen, "announcement_" + spoke.name().toLowerCase(Locale.ROOT));
            return new Outcome(Status.CANCELLED, "cancelled during announcement: " + spoke, frozen, null);
        }
        long guardMs = BASE_SPOKEN_GUARD_MS * guardMultiplier;
        if (speechMonitor.awaitGuardWindowInterrupted(guardMs)) {
            auditCancelled(turn, frozen, "guard_window_speech_interrupt");
            return new Outcome(Status.CANCELLED, "cancelled by speech during guard window", frozen, null);
        }
        if (frozen.tier() == OriginGate.ActionTier.CATASTROPHIC) {
            if (offlineYes == null) {
                auditCancelled(turn, frozen, "missing_offline_yes_recognizer");
                return new Outcome(Status.FAILED, "offline yes recognizer unavailable", frozen, null);
            }
            if (!offlineYes.awaitSpokenYes(CATASTROPHIC_TIMEOUT_MS)) {
                auditCancelled(turn, frozen, "catastrophic_spoken_yes_not_received");
                return new Outcome(Status.CANCELLED, "catastrophic act cancelled (no spoken yes)", frozen, null);
            }
        }
        return dispatchFrozen(turn, frozen, pres.leg(), "spoken", false);
    }

    private Outcome runTypedPath(
            OriginGate.Turn turn, CanonicalArgs.FrozenAct frozen, OwnerPresence.CheckResult pres) {
        if (typedUi == null) {
            auditCancelled(turn, frozen, "typed_confirmation_ui_unavailable");
            return new Outcome(Status.FAILED, "typed confirmation UI unavailable", frozen, null);
        }
        long countdownMs = BASE_TYPED_GUARD_MS * guardMultiplier;
        boolean catastrophic = frozen.tier() == OriginGate.ActionTier.CATASTROPHIC;
        ConfirmationCard card = new ConfirmationCard(
                frozen.announcementText(),
                frozen.announcementSha256(),
                frozen.argsSha256(),
                frozen.tier(),
                countdownMs,
                catastrophic,
                true,  // setFilterTouchesWhenObscured(true)
                false  // notification MUST NEVER have a Confirm action button
        );

        // §5.5: In Full, house voice also speaks it; in Quiet, only if quiet_headset_speech is on
        // AND an allowlisted headset has an unbroken ACL link.
        boolean shouldAlsoSpeak = houseVoice != null && (originGate.mode() == OriginGate.AgentMode.FULL
                || (originGate.mode() == OriginGate.AgentMode.QUIET
                        && quietHeadsetSpeech
                        && presence.hasAnyUnbrokenHeadsetAcl()));
        if (shouldAlsoSpeak) {
            // Optional audible mirror of the text card; TTS error does not auto-approve.
            houseVoice.speak(frozen.announcementText(), speechMonitor);
        }

        if (!catastrophic) {
            TypedGuardOutcome guard = typedUi.runGuardCountdown(card);
            if (guard != TypedGuardOutcome.ELAPSED_CLEAN) {
                auditCancelled(turn, frozen, "typed_guard_" + guard.name().toLowerCase(Locale.ROOT));
                return new Outcome(Status.CANCELLED, "cancelled during typed guard countdown: " + guard, frozen, null);
            }
            return dispatchFrozen(turn, frozen, pres.leg(), "typed", false);
        }

        // §5.5 step 6b (M2-CHAT-02 #71): Catastrophic typed "yes" verification (30 s window).
        TypedYesProof proof = typedUi.awaitTypedYes(card, CATASTROPHIC_TIMEOUT_MS);
        String refusal = validateTypedYesProof(card, proof);
        if (refusal != null) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("turn_id", turn.turnId());
            fields.put("tool", frozen.toolName());
            fields.put("announcement_sha256", frozen.announcementSha256());
            fields.put("args_sha256", frozen.argsSha256());
            fields.put("reason", refusal);
            fields.put("input_source", proof == null || proof.inputSource() == null
                    ? "TIMEOUT_OR_NONE" : proof.inputSource().name());
            auditEvent("trusted_path.typed_yes_refused", fields);
            return new Outcome(Status.CANCELLED, "catastrophic typed yes refused: " + refusal, frozen, null);
        }
        return dispatchFrozen(turn, frozen, OwnerPresence.Leg.HANDS, "typed_yes", true);
    }

    /**
     * Validates ALL §5.5 step 6b invariants on a catastrophic typed-"yes" submission.
     * Returns {@code null} iff valid, else a machine-readable refusal reason.
     */
    String validateTypedYesProof(ConfirmationCard card, TypedYesProof proof) {
        if (proof == null) {
            return "timeout_or_cancelled";
        }
        if (!presence.isUnlockedAndInteractive()) {
            return "device_locked_or_not_interactive";
        }
        if (proof.windowObscured()) {
            return "window_obscured";
        }
        if (!card.announcementSha256().equals(proof.boundAnnouncementSha256())) {
            return "announcement_hash_mismatch";
        }
        if (proof.inputSource() != TypedInputSource.IME_SINGLE_CHAR_COMMITS) {
            return "disallowed_input_source_" + (proof.inputSource() == null ? "null" : proof.inputSource().name());
        }
        if (proof.singleCharCommitCount() < 3) {
            return "insufficient_ime_char_commits";
        }
        if (!presence.hasRecentPhysicalTouch()) {
            return "no_recent_physical_panel_touch";
        }
        if (proof.elapsedSinceCardMs() < 0L || proof.elapsedSinceCardMs() > CATASTROPHIC_TIMEOUT_MS) {
            return "outside_30s_confirm_window";
        }
        if (!matchesTypedYes(proof.text())) {
            return "text_not_yes";
        }
        return null;
    }

    /** §5.5 step 6b: case-insensitive {@code yes} with optional trailing {@code .} or {@code !}. */
    public static boolean matchesTypedYes(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.trim().toLowerCase(Locale.ROOT);
        return "yes".equals(trimmed) || "yes.".equals(trimmed) || "yes!".equals(trimmed);
    }

    private Outcome deferAct(OriginGate.Turn turn, CanonicalArgs.FrozenAct frozen, String reason) {
        DeferQueue.EnqueueResult eq = deferQueue.enqueue(frozen, reason);
        if (eq.status() == DeferQueue.EnqueueStatus.ENQUEUED
                || eq.status() == DeferQueue.EnqueueStatus.DEDUPLICATED) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("turn_id", turn.turnId());
            fields.put("tool", frozen.toolName());
            fields.put("tier", frozen.tier().name());
            fields.put("announcement_sha256", frozen.announcementSha256());
            fields.put("args_sha256", frozen.argsSha256());
            fields.put("defer_id", eq.item().deferId());
            fields.put("reason", reason);
            auditEvent("trusted_path.deferred", fields);
            return new Outcome(Status.DEFERRED, "deferred: " + reason, frozen, eq.item());
        }
        return new Outcome(Status.FAILED, "could not defer: " + eq.detail(), frozen, null);
    }

    private Outcome dispatchFrozen(
            OriginGate.Turn turn,
            CanonicalArgs.FrozenAct frozen,
            OwnerPresence.Leg presenceLeg,
            String path,
            boolean requireFreshTypedTouch) {
        if (frozen.tier() != OriginGate.ActionTier.READ && !auditGate.writable()) {
            return new Outcome(Status.FAILED, "audit log became unwritable before dispatch", frozen, null);
        }

        // Re-check origin, mode, and turn liveness immediately before dispatch (closes TOCTOU across
        // 1.5s..45s guard/confirmation waits: pausing VOS, closing the turn, or locking the phone
        // mid-wait MUST abort dispatch).
        OriginGate.AuthResult reauth = originGate.authorize(
                turn.turnId(), turn.expectedCallerUid(), frozen.toolName(), frozen.tier());
        if (reauth.decision() == OriginGate.Decision.PAUSED) {
            auditPreDispatchAbort(turn, frozen, "paused_during_wait");
            return new Outcome(Status.PAUSED, "aborted before dispatch: VOS paused", frozen, null);
        }
        if (reauth.decision() == OriginGate.Decision.UNAUTHORIZED) {
            auditPreDispatchAbort(turn, frozen, "turn_closed_or_revoked_during_wait");
            return new Outcome(Status.UNAUTHORIZED, "aborted before dispatch: " + reauth.reason(), frozen, null);
        }
        if (reauth.decision() == OriginGate.Decision.LOCKED_ALLOWLIST_DENIED) {
            auditPreDispatchAbort(turn, frozen, "locked_allowlist_denied_pre_dispatch");
            return new Outcome(Status.LOCKED_DENIED, reauth.reason(), frozen, null);
        }

        OwnerPresence.Leg finalLeg = presenceLeg;
        if (frozen.tier() == OriginGate.ActionTier.IRREVERSIBLE
                || frozen.tier() == OriginGate.ActionTier.CATASTROPHIC) {
            if (requireFreshTypedTouch) {
                if (!presence.isUnlockedAndInteractive() || !presence.hasRecentPhysicalTouch()) {
                    auditPreDispatchAbort(turn, frozen, "presence_lost_pre_dispatch_typed_yes");
                    return new Outcome(Status.CANCELLED, "aborted before dispatch: device locked or touch expired", frozen, null);
                }
                finalLeg = OwnerPresence.Leg.HANDS;
            } else {
                OwnerPresence.CheckResult freshPres = presence.check(turn.summonSource(), turn.summonHeadsetId());
                if (!freshPres.present()) {
                    auditPreDispatchAbort(turn, frozen, "presence_lost_pre_dispatch_" + freshPres.reason());
                    return new Outcome(Status.CANCELLED, "aborted before dispatch: " + freshPres.reason(), frozen, null);
                }
                finalLeg = freshPres.leg();
            }
        }

        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "trusted_path.dispatched");
        line.put("turn_id", turn.turnId());
        line.put("origin", turn.origin().name());
        line.put("tool", frozen.toolName());
        line.put("tier", frozen.tier().name());
        line.put("path", path);
        line.put("presence_leg", finalLeg.name());
        boolean redactAnnouncement = frozen.containsSecret()
                || "comms.send".equalsIgnoreCase(frozen.toolName())
                || "comms.reply".equalsIgnoreCase(frozen.toolName());
        if (!redactAnnouncement) {
            line.put("announcement_text", frozen.announcementText());
        }
        line.put("announcement_sha256", frozen.announcementSha256());
        line.put("args_sha256", frozen.argsSha256());
        audit.accept(line);

        FastTools.Status result = dispatcher.dispatch(frozen);
        if (result == FastTools.Status.VERIFIED) {
            if (frozen.tier() == OriginGate.ActionTier.IRREVERSIBLE
                    || frozen.tier() == OriginGate.ActionTier.CATASTROPHIC) {
                earcon.playVerified();
            }
            return new Outcome(Status.VERIFIED, "verified", frozen, null);
        }
        if (result == FastTools.Status.UNVERIFIED) {
            return new Outcome(Status.UNVERIFIED, "dispatched but unverified", frozen, null);
        }
        return new Outcome(Status.FAILED, "dispatch failed", frozen, null);
    }

    private void auditPreDispatchAbort(OriginGate.Turn turn, CanonicalArgs.FrozenAct frozen, String reason) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("turn_id", turn.turnId());
        fields.put("tool", frozen.toolName());
        fields.put("tier", frozen.tier().name());
        fields.put("announcement_sha256", frozen.announcementSha256());
        fields.put("args_sha256", frozen.argsSha256());
        fields.put("reason", reason);
        auditEvent("trusted_path.aborted_pre_dispatch", fields);
    }

    private void auditCancelled(OriginGate.Turn turn, CanonicalArgs.FrozenAct frozen, String reason) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("turn_id", turn.turnId());
        fields.put("tool", frozen.toolName());
        fields.put("tier", frozen.tier().name());
        fields.put("announcement_sha256", frozen.announcementSha256());
        fields.put("args_sha256", frozen.argsSha256());
        fields.put("reason", reason);
        auditEvent("trusted_path.cancelled", fields);
    }

    private void auditEvent(String event, Map<String, Object> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(fields);
        audit.accept(line);
    }
}
