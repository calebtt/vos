package com.vos.actuator.comms.resend;

import com.vos.actuator.FastTools;
import com.vos.actuator.trust.CanonicalArgs;
import com.vos.actuator.trust.OriginGate;
import com.vos.actuator.trust.OwnerPresence;
import com.vos.actuator.trust.TrustedPath;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Actuator-owned Failed-Text Resend state machine ({@code docs/design/failed-text-resend.md} #348,
 * ADR-0004, #443).
 *
 * <p>Core invariants (every gate fails closed):
 * <ol>
 *   <li>Detection signals carry origin {@code NONE} and NEVER auto-arm or dispatch a send.</li>
 *   <li>Notification-only signals (RCS, third-party apps, spoofed notifications without a verified
 *       SMS provider row) and MMS attachments degrade strictly to notify-only (P4 / M2-INJ-01).</li>
 *   <li>Queued/outbox provider rows require {@link #QUEUED_HOLD_OFF_MS} (2 minutes) with no
 *       cellular service before offering a resend.</li>
 *   <li>Owner approval requires an open {@link OriginGate.Origin#OWNER_TURN} and a writable audit
 *       log ({@code JsonlAudit.writable()}, #340). Approval arms a single persisted 24-hour
 *       {@link ResendRecord} in {@link ResendStore}; re-observing an already-armed failure is
 *       ignored.</li>
 *   <li>Job wakeups are serialized per {@code resendId} ({@code inFlightWakeIds}), require
 *       cellular service (Wi-Fi alone reschedules), writable audit, non-paused mode, an active
 *       {@code OWNER_TURN} with {@link OwnerPresence} (checked BEFORE {@link TrustedPath#execute}
 *       so an absent owner never creates a duplicate entry in {@code DeferQueue}), and two-point
 *       dedupe (before announcing AND immediately before dispatch inside {@link #dispatchApproved}).</li>
 *   <li>Crash-safe one-time guarantee: {@link #dispatchApproved} atomically claims and removes the
 *       job from {@link ResendStore} BEFORE calling {@link ResendPlatform.SendSink#sendSms}, so a
 *       crash mid-send or post-send cannot double-send on reboot, and failed sends are never
 *       auto-retried. Original failed provider rows belonging to other apps are never mutated
 *       (ADR-0004 #7).</li>
 *   <li>No plaintext message body or full recipient address is written to any audit line (neither
 *       {@code comms_resend} nor {@code trusted_path.dispatched}); audit entries carry
 *       {@code body_sha256}, {@code recipient_tail}, {@code announcement_sha256}, and
 *       {@code args_sha256}.</li>
 * </ol>
 */
public final class FailedTextResendManager {
    /** ADR-0004 #1: 24-hour default expiry from owner approval. */
    public static final long DEFAULT_EXPIRY_MS = 24L * 60L * 60L * 1000L;
    /** ADR-0004 #5: 2-minute hold-off before a queued/outbox row with no service counts as failed. */
    public static final long QUEUED_HOLD_OFF_MS = 2L * 60L * 1000L;

    public enum DetectionOutcome {
        CANDIDATE_RAISED_PROACTIVE,
        CANDIDATE_HELD_FOR_TURN,
        NOTIFY_ONLY,
        HELD_OFF,
        IGNORED
    }

    public enum ApproveStatus {
        ARMED,
        UNAUTHORIZED,
        NOT_FOUND,
        AUDIT_UNWRITABLE,
        STORE_FAILED
    }

    public enum WakeStatus {
        DISPATCHED_VERIFIED,
        DISPATCH_FAILED,
        CANCELLED_IN_GUARD,
        SKIPPED_ALREADY_SENT,
        DEFERRED_AWAITING_OWNER,
        HELD_PAUSED,
        WAITING_CELLULAR,
        UNAUTHORIZED_WAKE,
        IN_FLIGHT,
        AUDIT_UNWRITABLE,
        EXPIRED,
        NOT_FOUND
    }

    /** Pending resend candidate waiting for an owner's yes/no in an {@code OWNER_TURN}. */
    public record Candidate(
            String candidateId,
            ResendRecord.SourceKind sourceKind,
            long providerRowId,
            String originalSendId,
            String recipientAddress,
            String contactLabel,
            String body,
            String bodySha256,
            long originalDateMs,
            String askText) { }

    public record DetectionResult(DetectionOutcome outcome, Candidate candidate, String detail) { }

    public record ApproveResult(ApproveStatus status, ResendRecord record, String detail) { }

    public record WakeResult(WakeStatus status, String detail) { }

    private final OriginGate originGate;
    private final OwnerPresence ownerPresence;
    private final ResendStore store;
    private final ResendPlatform.SmsProviderReader providerReader;
    private final ResendPlatform.ServiceStateReader serviceState;
    private final ResendPlatform.JobSchedulerPort jobScheduler;
    private final ResendPlatform.OwnerNotifier notifier;
    private final ResendPlatform.SendSink sendSink;
    private final FastTools.AuditGate auditGate;
    private final Consumer<Map<String, Object>> audit;
    private final LongSupplier clockMs;

    private volatile TrustedPath trustedPath;

    private static final class ActiveDispatch {
        final ResendRecord record;
        volatile boolean claimed;

        ActiveDispatch(ResendRecord record) {
            this.record = record;
        }
    }

    private final Map<String, Candidate> candidates = new LinkedHashMap<>();
    private final Set<String> inFlightWakeIds = ConcurrentHashMap.newKeySet();
    private final Set<String> notifiedDeferredIds = ConcurrentHashMap.newKeySet();
    private final Map<String, ActiveDispatch> activeDispatchByArgsSha = new ConcurrentHashMap<>();
    private final Map<String, String> preDispatchSkipReasons = new ConcurrentHashMap<>();

    public FailedTextResendManager(
            OriginGate originGate,
            OwnerPresence ownerPresence,
            ResendStore store,
            ResendPlatform.SmsProviderReader providerReader,
            ResendPlatform.ServiceStateReader serviceState,
            ResendPlatform.JobSchedulerPort jobScheduler,
            ResendPlatform.OwnerNotifier notifier,
            ResendPlatform.SendSink sendSink,
            FastTools.AuditGate auditGate,
            Consumer<Map<String, Object>> audit,
            LongSupplier clockMs) {
        this.originGate = Objects.requireNonNull(originGate, "originGate");
        this.ownerPresence = Objects.requireNonNull(ownerPresence, "ownerPresence");
        this.store = Objects.requireNonNull(store, "store");
        this.providerReader = providerReader == null ? ResendPlatform.SmsProviderReader.EMPTY : providerReader;
        this.serviceState = serviceState == null ? ResendPlatform.ServiceStateReader.OUT_OF_SERVICE : serviceState;
        this.jobScheduler = jobScheduler == null ? ResendPlatform.JobSchedulerPort.NOOP : jobScheduler;
        this.notifier = notifier == null ? ResendPlatform.OwnerNotifier.NOOP : notifier;
        this.sendSink = sendSink == null ? ResendPlatform.SendSink.DISABLED : sendSink;
        this.auditGate = Objects.requireNonNull(auditGate, "auditGate");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    }

    /** Binds the {@link TrustedPath} instance whose dispatcher calls {@link #dispatchApproved}. */
    public void attachTrustedPath(TrustedPath trustedPath) {
        this.trustedPath = Objects.requireNonNull(trustedPath, "trustedPath");
    }

    /**
     * Detection signal #1: a {@code comms.send} sent by VOS itself failed via {@code sentIntent}.
     * Origin is {@code NONE}; raises an ask candidate only and never auto-arms.
     */
    public synchronized DetectionResult onVosSendFailed(
            String originalSendId,
            String recipientAddress,
            String contactLabel,
            String body,
            long originalDateMs,
            String errorReason) {
        if (originalSendId == null || originalSendId.isBlank()
                || recipientAddress == null || recipientAddress.isBlank()
                || body == null || body.isEmpty()) {
            return new DetectionResult(DetectionOutcome.IGNORED, null, "incomplete_send_record");
        }
        if (store.hasCompletedVosSendId(originalSendId)) {
            return new DetectionResult(DetectionOutcome.IGNORED, null, "already_succeeded");
        }
        return raiseCandidate(
                ResendRecord.SourceKind.VOS_SEND_RECORD,
                -1L,
                originalSendId,
                recipientAddress,
                contactLabel,
                body,
                originalDateMs,
                errorReason == null ? "sent_intent_error" : errorReason);
    }

    /**
     * Records a late {@code RESULT_OK} {@code sentIntent} durably in {@link ResendStore} and
     * immediately disarms any matching armed resend job so reboot can never resurrect it.
     */
    public synchronized void onVosSendSucceeded(String originalSendId) {
        if (originalSendId == null || originalSendId.isBlank()) {
            return;
        }
        store.addCompletedVosSendId(originalSendId);
        // Drop any pending candidate for this sendId.
        candidates.values().removeIf(c -> originalSendId.equals(c.originalSendId()));
        // Immediately disarm any armed job matching this originalSendId.
        for (ResendRecord r : store.list()) {
            if (r.sourceKind() == ResendRecord.SourceKind.VOS_SEND_RECORD
                    && originalSendId.equals(r.originalSendId())) {
                if (store.remove(r.resendId()) != null) {
                    jobScheduler.cancelJob(r.resendId());
                    notifiedDeferredIds.remove(r.resendId());
                    Map<String, Object> line = baseRecordAudit(r);
                    line.put("reason", "already_sent_late_sent_intent");
                    auditEvent("resend.skipped", line);
                    notifier.notifyOutcome(r.resendId(), "already_sent",
                            "Your text to " + r.displayRecipient() + " went through on its own.");
                }
            }
        }
    }

    /**
     * Detection signal #2: observed {@code Telephony.Sms} provider row.
     * MMS attachments degrade strictly to notify-only (ADR-0004 #2). Queued/outbox rows require
     * {@link #QUEUED_HOLD_OFF_MS} out of cellular service (ADR-0004 #5).
     */
    public synchronized DetectionResult onProviderRowObserved(
            ResendPlatform.ProviderRow row,
            String contactLabel) {
        if (row == null || row.rowId() < 0 || row.address() == null || row.address().isBlank()) {
            return new DetectionResult(DetectionOutcome.IGNORED, null, "invalid_row");
        }
        if (row.hasMmsAttachment()) {
            String msg = "An MMS message with an attachment didn't send. VOS doesn't auto-resend MMS attachments.";
            notifier.notifyFailureOnly("sms_provider", msg);
            auditEvent("resend.notify_only", Map.of(
                    "source", "sms_provider",
                    "reason", "mms_attachment_out_of_scope",
                    "provider_row_id", row.rowId()));
            return new DetectionResult(DetectionOutcome.NOTIFY_ONLY, null, "mms_attachment_out_of_scope");
        }
        if (row.body() == null || row.body().isEmpty()) {
            return new DetectionResult(DetectionOutcome.IGNORED, null, "empty_body");
        }
        if (row.status() == ResendPlatform.RowStatus.SENT || row.status() == ResendPlatform.RowStatus.DELETED) {
            return new DetectionResult(DetectionOutcome.IGNORED, null, "row_" + row.status().name().toLowerCase());
        }
        if (row.status() == ResendPlatform.RowStatus.QUEUED || row.status() == ResendPlatform.RowStatus.OUTBOX) {
            long elapsed = clockMs.getAsLong() - row.dateMs();
            if (serviceState.isCellularInService() || elapsed < QUEUED_HOLD_OFF_MS) {
                return new DetectionResult(DetectionOutcome.HELD_OFF, null, "queued_hold_off_active");
            }
        }
        return raiseCandidate(
                ResendRecord.SourceKind.SMS_PROVIDER_ROW,
                row.rowId(),
                "",
                row.address(),
                contactLabel,
                row.body(),
                row.dateMs(),
                "provider_" + row.status().name().toLowerCase());
    }

    /**
     * Detection signal #3: untrusted "Not sent" notification (P4 / M2-INJ-01).
     * {@code verifiedPostingPackage} must come from Android's {@code StatusBarNotification.getPackageName()},
     * never from notification text. Notification text NEVER becomes send arguments: VOS offers a
     * resend ONLY if the provider reader matches a verified non-MMS SMS row, and builds the ask
     * strictly from that row.
     */
    public synchronized DetectionResult onNotSentNotification(
            String verifiedPostingPackage,
            String title,
            String text,
            String resolvedContactLabel) {
        String pkg = verifiedPostingPackage == null || verifiedPostingPackage.isBlank()
                ? "messaging_app"
                : verifiedPostingPackage.trim();
        ResendPlatform.ProviderRow matched = providerReader.matchNotification(pkg, title, text);
        if (matched == null) {
            String msg = pkg + " reported a message didn't send.";
            notifier.notifyFailureOnly(pkg, msg);
            auditEvent("resend.notify_only", Map.of(
                    "source", "notification",
                    "source_app", pkg,
                    "reason", "no_verified_sms_row"));
            return new DetectionResult(DetectionOutcome.NOTIFY_ONLY, null, "no_verified_sms_row");
        }
        return onProviderRowObserved(matched, resolvedContactLabel);
    }

    public synchronized List<Candidate> pendingCandidates() {
        return Collections.unmodifiableList(new ArrayList<>(candidates.values()));
    }

    public List<ResendRecord> pendingResends() {
        return store.list();
    }

    /**
     * Owner approves a pending candidate during an open {@link OriginGate.Origin#OWNER_TURN} (§2, §6).
     * Fails closed when {@code JsonlAudit.writable()} is false (#340).
     */
    public synchronized ApproveResult approveResend(String turnId, int callingUid, String candidateId) {
        if (!auditGate.writable()) {
            return new ApproveResult(ApproveStatus.AUDIT_UNWRITABLE, null,
                    "audit log cannot be written (fail closed)");
        }
        Candidate cand = candidateId == null ? null : candidates.get(candidateId);
        if (cand == null) {
            return new ApproveResult(ApproveStatus.NOT_FOUND, null, "unknown candidate");
        }
        OriginGate.AuthResult auth = originGate.authorize(
                turnId, callingUid, "comms.resend.arm", OriginGate.ActionTier.IRREVERSIBLE);
        if (auth.decision() != OriginGate.Decision.REQUIRE_TRUSTED_PATH
                || auth.turn() == null
                || auth.turn().origin() != OriginGate.Origin.OWNER_TURN) {
            auditEvent("resend.approve_refused", Map.of(
                    "candidate_id", cand.candidateId(),
                    "decision", auth.decision().name(),
                    "reason", auth.reason()));
            return new ApproveResult(ApproveStatus.UNAUTHORIZED, null,
                    "arming a resend requires an open owner turn: " + auth.reason());
        }

        long now = clockMs.getAsLong();
        String resendId = UUID.randomUUID().toString();
        ResendRecord record = new ResendRecord(
                resendId,
                cand.sourceKind(),
                cand.providerRowId(),
                cand.originalSendId(),
                cand.recipientAddress(),
                cand.contactLabel(),
                cand.body(),
                cand.bodySha256(),
                cand.originalDateMs(),
                now,
                now + DEFAULT_EXPIRY_MS,
                ResendRecord.isMultipartBody(cand.body()));

        if (!store.put(record)) {
            auditEvent("resend.store_failed", baseRecordAudit(record));
            return new ApproveResult(ApproveStatus.STORE_FAILED, null, "failed to persist resend record");
        }
        candidates.remove(candidateId);
        jobScheduler.schedulePersistedJob(resendId, record.expiresAtMs());

        Map<String, Object> armedLine = baseRecordAudit(record);
        armedLine.put("turn_id", turnId);
        armedLine.put("expires_at_ms", record.expiresAtMs());
        auditEvent("resend.armed", armedLine);
        return new ApproveResult(ApproveStatus.ARMED, record, "armed");
    }

    /** Owner says no, stays silent, or says "never mind" — leaves nothing armed (§2). */
    public synchronized boolean declineResend(String candidateId, String reason) {
        Candidate removed = candidateId == null ? null : candidates.remove(candidateId);
        if (removed == null) {
            return false;
        }
        auditEvent("resend.declined", Map.of(
                "candidate_id", removed.candidateId(),
                "body_sha256", removed.bodySha256(),
                "recipient_tail", ResendRecord.tailDigits(removed.recipientAddress()),
                "reason", reason == null ? "owner_declined" : reason));
        return true;
    }

    /** Owner cancels an armed resend job (§4). */
    public synchronized boolean cancelArmedResend(String resendId, String reason) {
        ResendRecord removed = store.remove(resendId);
        if (removed == null) {
            return false;
        }
        jobScheduler.cancelJob(resendId);
        notifiedDeferredIds.remove(resendId);
        Map<String, Object> line = baseRecordAudit(removed);
        line.put("reason", reason == null ? "owner_cancelled" : reason);
        auditEvent("resend.cancelled", line);
        notifier.notifyOutcome(resendId, "cancelled",
                "Cancelled resending your text to " + removed.displayRecipient() + ".");
        return true;
    }

    /**
     * Handles a persisted job wakeup or next-owner-turn trigger for {@code resendId} (§3–§6, ADR-0004).
     *
     * <p>Serialized per {@code resendId} so concurrent JobScheduler + owner-turn wakes cannot race.
     * Checks {@link OriginGate} and {@link OwnerPresence} BEFORE calling {@link TrustedPath#execute}
     * so an absent owner keeps the single {@link ResendRecord} in {@link ResendStore} without
     * enqueuing a duplicate entry in {@code DeferQueue}.
     */
    public WakeResult onJobWake(String resendId, String activeOwnerTurnId, int activeCallerUid) {
        if (resendId == null || resendId.isBlank()) {
            return new WakeResult(WakeStatus.NOT_FOUND, "blank resendId");
        }
        if (!inFlightWakeIds.add(resendId)) {
            return new WakeResult(WakeStatus.IN_FLIGHT, "wakeup already in progress for " + resendId);
        }
        try {
            return onJobWakeExclusive(resendId, activeOwnerTurnId, activeCallerUid);
        } finally {
            inFlightWakeIds.remove(resendId);
        }
    }

    private WakeResult onJobWakeExclusive(String resendId, String activeOwnerTurnId, int activeCallerUid) {
        ResendRecord record = store.get(resendId);
        if (record == null) {
            return new WakeResult(WakeStatus.NOT_FOUND, "unknown resend job");
        }

        long now = clockMs.getAsLong();
        if (now >= record.expiresAtMs()) {
            if (store.remove(resendId) == null) {
                return new WakeResult(WakeStatus.DISPATCH_FAILED, "failed to remove expired job from store");
            }
            jobScheduler.cancelJob(resendId);
            notifiedDeferredIds.remove(resendId);
            if (auditGate.writable()) {
                auditEvent("resend.expired", baseRecordAudit(record));
            }
            notifier.notifyOutcome(resendId, "expired",
                    "Your text to " + record.displayRecipient() + " still hasn't sent. I've stopped waiting.");
            return new WakeResult(WakeStatus.EXPIRED, "expired_24h");
        }

        // §6 fail closed (#340): unwritable audit -> stay armed, send nothing, keep counting to expiry.
        if (!auditGate.writable()) {
            return new WakeResult(WakeStatus.AUDIT_UNWRITABLE,
                    "audit log unwritable; resend stays armed without sending");
        }

        auditEvent("resend.job_wake", baseRecordAudit(record));

        // §3 Mode gate: in Paused the job is held until resume.
        if (originGate.mode() == OriginGate.AgentMode.PAUSED) {
            auditEvent("resend.held_paused", baseRecordAudit(record));
            return new WakeResult(WakeStatus.HELD_PAUSED, "agent_paused");
        }

        // §4 SMS needs cellular service, not Wi-Fi alone.
        if (!serviceState.isCellularInService()) {
            jobScheduler.schedulePersistedJob(resendId, record.expiresAtMs());
            auditEvent("resend.waiting_cellular", baseRecordAudit(record));
            return new WakeResult(WakeStatus.WAITING_CELLULAR, "cellular_out_of_service");
        }

        // §5 Dedupe check #1 (before announcing).
        String skipReason = checkAlreadySent(record);
        if (skipReason != null) {
            return completeAsSkipped(record, skipReason);
        }

        // ADR-0004 #4 / §5.5 step 5 / §5.6: never dispatch unattended without an open owner turn.
        if (activeOwnerTurnId == null || activeOwnerTurnId.isBlank()) {
            auditEvent("resend.deferred_no_owner_turn", baseRecordAudit(record));
            if (notifiedDeferredIds.add(resendId)) {
                notifier.notifyOutcome(resendId, "deferred",
                        "Service is back. Open a turn to resend your text to " + record.displayRecipient() + ".");
            }
            return new WakeResult(WakeStatus.DEFERRED_AWAITING_OWNER, "awaiting_owner_turn");
        }

        // Authorize caller turn + check OwnerPresence BEFORE invoking TrustedPath.execute so:
        //  1) a stale/wrong-UID wake does not delete the owner's armed approval, and
        //  2) an absent owner does NOT enqueue a duplicate comms.send inside DeferQueue.
        OriginGate.AuthResult auth = originGate.authorize(
                activeOwnerTurnId, activeCallerUid, "comms.send", OriginGate.ActionTier.IRREVERSIBLE);
        if (auth.decision() == OriginGate.Decision.PAUSED) {
            auditEvent("resend.held_paused", baseRecordAudit(record));
            return new WakeResult(WakeStatus.HELD_PAUSED, auth.reason());
        }
        if (auth.decision() != OriginGate.Decision.REQUIRE_TRUSTED_PATH
                || auth.turn() == null
                || auth.turn().origin() != OriginGate.Origin.OWNER_TURN) {
            auditEvent("resend.wake_unauthorized", baseRecordAudit(record));
            return new WakeResult(WakeStatus.UNAUTHORIZED_WAKE, auth.reason());
        }
        OwnerPresence.CheckResult pres = ownerPresence.check(
                auth.turn().summonSource(), auth.turn().summonHeadsetId());
        if (!pres.present()) {
            auditEvent("resend.deferred_presence", baseRecordAudit(record));
            if (notifiedDeferredIds.add(resendId)) {
                notifier.notifyOutcome(resendId, "deferred",
                        "Waiting until you're present to resend your text to " + record.displayRecipient() + ".");
            }
            return new WakeResult(WakeStatus.DEFERRED_AWAITING_OWNER, pres.reason());
        }

        TrustedPath tp = this.trustedPath;
        if (tp == null) {
            return new WakeResult(WakeStatus.DISPATCH_FAILED, "trusted_path_not_attached");
        }

        // Pass ONLY canonical comms.send fields (recipient_name, recipient_address, body) so
        // CanonicalArgs never appends raw hashes or UUIDs to the spoken guard announcement.
        JSONObject args = buildCanonicalSendArgs(record);
        boolean typedMode = auth.turn().channel() == OriginGate.TurnChannel.TYPED
                || originGate.mode() == OriginGate.AgentMode.QUIET;
        CanonicalArgs.FrozenAct expected = CanonicalArgs.freeze(
                "comms.send", args, false, false, false, false, typedMode);

        ActiveDispatch active = new ActiveDispatch(record);
        activeDispatchByArgsSha.put(expected.argsSha256(), active);
        preDispatchSkipReasons.remove(resendId);
        TrustedPath.Outcome outcome;
        try {
            outcome = tp.execute(
                    activeOwnerTurnId,
                    activeCallerUid,
                    "comms.send",
                    args,
                    false,
                    false,
                    false,
                    false);
        } finally {
            activeDispatchByArgsSha.remove(expected.argsSha256(), active);
        }

        String lateSkip = preDispatchSkipReasons.remove(resendId);
        if (lateSkip != null) {
            return completeAsSkipped(record, lateSkip);
        }

        if (outcome.status() == TrustedPath.Status.DEFERRED) {
            auditEvent("resend.deferred_presence", baseRecordAudit(record));
            return new WakeResult(WakeStatus.DEFERRED_AWAITING_OWNER, outcome.detail());
        }
        if (outcome.status() == TrustedPath.Status.PAUSED) {
            auditEvent("resend.held_paused", baseRecordAudit(record));
            return new WakeResult(WakeStatus.HELD_PAUSED, outcome.detail());
        }
        if (outcome.status() == TrustedPath.Status.UNAUTHORIZED
                || outcome.status() == TrustedPath.Status.LOCKED_DENIED) {
            return new WakeResult(WakeStatus.UNAUTHORIZED_WAKE, outcome.detail());
        }

        if (outcome.status() == TrustedPath.Status.VERIFIED) {
            notifier.notifyOutcome(resendId, "sent",
                    "Resent your text to " + record.displayRecipient() + ".");
            return new WakeResult(WakeStatus.DISPATCHED_VERIFIED, "sent");
        }
        if (outcome.status() == TrustedPath.Status.CANCELLED) {
            // Presence lapsing during the guard window is NOT an owner cancellation: keep the
            // approved resend armed for the next owner turn rather than silently deleting it.
            if (outcome.detail() != null && outcome.detail().startsWith("aborted before dispatch:")) {
                auditEvent("resend.deferred_presence", baseRecordAudit(record));
                if (notifiedDeferredIds.add(resendId)) {
                    notifier.notifyOutcome(resendId, "deferred",
                            "Waiting until you're present to resend your text to "
                                    + record.displayRecipient() + ".");
                }
                return new WakeResult(WakeStatus.DEFERRED_AWAITING_OWNER, outcome.detail());
            }
            store.remove(resendId);
            jobScheduler.cancelJob(resendId);
            notifiedDeferredIds.remove(resendId);
            notifier.notifyOutcome(resendId, "cancelled",
                    "Cancelled resending your text to " + record.displayRecipient() + ".");
            return new WakeResult(WakeStatus.CANCELLED_IN_GUARD, outcome.detail());
        }

        // Pre-dispatch abort inside TrustedPath (e.g. audit became unwritable, TTS/VAD unavailable)
        // never claimed or sent the job: keep the approved resend armed instead of deleting it.
        if (!active.claimed) {
            if (store.get(resendId) == null) {
                // Already removed concurrently (e.g. owner cancel or late sentIntent during guard).
                return new WakeResult(WakeStatus.DISPATCH_FAILED, outcome.status() + ": " + outcome.detail());
            }
            if (!auditGate.writable()
                    || (outcome.detail() != null && outcome.detail().contains("unwritable"))) {
                return new WakeResult(WakeStatus.AUDIT_UNWRITABLE,
                        "audit log unwritable during dispatch; resend stays armed");
            }
            auditEvent("resend.deferred_pre_dispatch", baseRecordAudit(record));
            return new WakeResult(WakeStatus.DEFERRED_AWAITING_OWNER, outcome.detail());
        }

        notifier.notifyOutcome(resendId, "failed",
                "Could not resend your text to " + record.displayRecipient() + ".");
        return new WakeResult(WakeStatus.DISPATCH_FAILED, outcome.status() + ": " + outcome.detail());
    }

    /**
     * {@link TrustedPath.Dispatcher} entry point called strictly after the guard window elapses.
     *
     * <p>Looks up the approved {@link ResendRecord} via the cryptographically bound
     * {@code frozenAct.argsSha256()}, verifies frozen args match the approved record, runs §5
     * Dedupe check #2, enforces fail-closed audit (#340), and <b>atomically claims &amp; removes
     * the record from {@link ResendStore} BEFORE calling {@link ResendPlatform.SendSink#sendSms}</b>
     * so a crash mid-send can never double-send on reboot.
     */
    public FastTools.Status dispatchApproved(CanonicalArgs.FrozenAct frozenAct) {
        if (frozenAct == null || !"comms.send".equals(frozenAct.toolName())) {
            return FastTools.Status.FAILED;
        }
        ActiveDispatch active = activeDispatchByArgsSha.get(frozenAct.argsSha256());
        if (active == null) {
            return FastTools.Status.FAILED;
        }
        ResendRecord record = active.record;
        final JSONObject args;
        try {
            args = new JSONObject(frozenAct.canonicalArgsJson());
        } catch (JSONException e) {
            return FastTools.Status.FAILED;
        }
        // Verify frozen args strictly match the owner-approved ResendRecord (§3).
        String argRecipient = args.optString("recipient_address", "");
        String argBody = args.optString("body", "");
        if (!record.recipientAddress().equals(argRecipient)
                || !record.body().equals(argBody)
                || !record.bodySha256().equals(ResendRecord.sha256Hex(argBody))) {
            auditEvent("resend.args_mismatch_refused", baseRecordAudit(record));
            return FastTools.Status.FAILED;
        }
        // §6 Fail closed on audit writability right before dispatch.
        if (!auditGate.writable()) {
            return FastTools.Status.FAILED;
        }
        // §5 Dedupe check #2 (immediately before dispatch, after guard window).
        String skipReason = checkAlreadySent(record);
        if (skipReason != null) {
            preDispatchSkipReasons.put(record.resendId(), skipReason);
            return FastTools.Status.UNVERIFIED;
        }
        // Crash-safe atomic claim: remove from durable store BEFORE calling sendSink so a crash
        // during or right after sendSms can never reload and double-send the message on reboot.
        if (store.remove(record.resendId()) == null) {
            auditEvent("resend.claim_failed", baseRecordAudit(record));
            return FastTools.Status.FAILED;
        }
        active.claimed = true;
        jobScheduler.cancelJob(record.resendId());
        notifiedDeferredIds.remove(record.resendId());

        ResendPlatform.SendResult res = sendSink.sendSms(
                record.recipientAddress(), record.body(), record.multipart(), record.resendId());
        boolean ok = res != null && res.ok();
        if (ok && !record.originalSendId().isEmpty()) {
            store.addCompletedVosSendId(record.originalSendId());
        }
        Map<String, Object> line = baseRecordAudit(record);
        line.put("ok", ok);
        line.put("outcome", ok ? "ok" : "sink_failed");
        line.put("args_sha256", frozenAct.argsSha256());
        line.put("announcement_sha256", frozenAct.announcementSha256());
        auditEvent("resend.dispatched", line);
        return ok ? FastTools.Status.VERIFIED : FastTools.Status.FAILED;
    }

    private DetectionResult raiseCandidate(
            ResendRecord.SourceKind sourceKind,
            long providerRowId,
            String originalSendId,
            String recipientAddress,
            String contactLabel,
            String body,
            long originalDateMs,
            String triggerReason) {
        String bodySha = ResendRecord.sha256Hex(body);
        // Deduplicate against already-armed jobs in ResendStore (prevents double-ask/double-arm
        // if ContentObserver fires again on the same failed row).
        for (ResendRecord armed : store.list()) {
            if (sourceKind == ResendRecord.SourceKind.SMS_PROVIDER_ROW
                    && armed.sourceKind() == ResendRecord.SourceKind.SMS_PROVIDER_ROW
                    && armed.providerRowId() == providerRowId) {
                return new DetectionResult(DetectionOutcome.IGNORED, null, "already_armed_provider_row");
            }
            if (sourceKind == ResendRecord.SourceKind.VOS_SEND_RECORD
                    && !originalSendId.isEmpty()
                    && originalSendId.equals(armed.originalSendId())) {
                return new DetectionResult(DetectionOutcome.IGNORED, null, "already_armed_send_id");
            }
            if (armed.recipientAddress().equals(recipientAddress) && armed.bodySha256().equals(bodySha)) {
                return new DetectionResult(DetectionOutcome.IGNORED, null, "already_armed_same_message");
            }
        }
        // Deduplicate pending asks for the exact same recipient + body hash or provider row.
        for (Candidate existing : candidates.values()) {
            if ((sourceKind == ResendRecord.SourceKind.SMS_PROVIDER_ROW && existing.providerRowId() == providerRowId)
                    || (existing.recipientAddress().equals(recipientAddress) && existing.bodySha256().equals(bodySha))) {
                return new DetectionResult(DetectionOutcome.IGNORED, existing, "candidate_already_pending");
            }
        }
        String candidateId = UUID.randomUUID().toString();
        String safeLabel = contactLabel == null ? "" : contactLabel.trim();
        String tail = ResendRecord.tailDigits(recipientAddress);
        String who = !safeLabel.isEmpty() && !tail.isEmpty()
                ? safeLabel + ", ending " + tail
                : (!safeLabel.isEmpty() ? safeLabel : "number ending " + tail);
        String askText = "Your text to " + who + ", \"" + body + "\", didn't send. Resend when you're back online?";
        Candidate cand = new Candidate(
                candidateId, sourceKind, providerRowId, originalSendId,
                recipientAddress, safeLabel, body, bodySha, originalDateMs, askText);
        candidates.put(candidateId, cand);

        Map<String, Object> detLine = new LinkedHashMap<>();
        detLine.put("candidate_id", candidateId);
        detLine.put("source", sourceKind.name());
        detLine.put("provider_row_id", providerRowId);
        detLine.put("body_sha256", bodySha);
        detLine.put("recipient_tail", tail);
        detLine.put("trigger", triggerReason);
        auditEvent("resend.detected", detLine);

        // ADR-0004 #6: quiet proactive ask card in Full mode; hold silently in Quiet/Paused.
        if (originGate.mode() == OriginGate.AgentMode.FULL) {
            notifier.showProactiveAsk(candidateId, askText);
            auditEvent("resend.ask_raised", Map.of(
                    "candidate_id", candidateId,
                    "mode", "FULL",
                    "proactive", true));
            return new DetectionResult(DetectionOutcome.CANDIDATE_RAISED_PROACTIVE, cand, "proactive_ask");
        }
        auditEvent("resend.ask_raised", Map.of(
                "candidate_id", candidateId,
                "mode", originGate.mode().name(),
                "proactive", false));
        return new DetectionResult(DetectionOutcome.CANDIDATE_HELD_FOR_TURN, cand, "held_for_owner_turn");
    }

    /** §5 dedupe checks: returns a skip reason string if already sent/invalidated, else null. */
    private String checkAlreadySent(ResendRecord record) {
        if (record.sourceKind() == ResendRecord.SourceKind.VOS_SEND_RECORD) {
            if (store.hasCompletedVosSendId(record.originalSendId())) {
                return "already_sent_late_sent_intent";
            }
            if (providerReader.hasSentCopy(record.recipientAddress(), record.bodySha256(), record.originalDateMs())) {
                return "already_sent_provider_copy";
            }
            return null;
        }
        // SMS_PROVIDER_ROW: re-read by _id, then scan sent rows for a matching copy.
        ResendPlatform.ProviderRow current = providerReader.readById(record.providerRowId());
        if (current == null || current.status() == ResendPlatform.RowStatus.DELETED) {
            return "original_row_deleted";
        }
        if (current.status() == ResendPlatform.RowStatus.SENT) {
            return "already_sent_provider_row";
        }
        if (!record.recipientAddress().equals(current.address())
                || !record.bodySha256().equals(current.bodySha256())) {
            return "original_row_changed";
        }
        if (providerReader.hasSentCopy(record.recipientAddress(), record.bodySha256(), record.originalDateMs())) {
            return "already_sent_provider_copy";
        }
        return null;
    }

    private WakeResult completeAsSkipped(ResendRecord record, String reason) {
        store.remove(record.resendId());
        jobScheduler.cancelJob(record.resendId());
        notifiedDeferredIds.remove(record.resendId());
        Map<String, Object> line = baseRecordAudit(record);
        line.put("reason", reason);
        auditEvent("resend.skipped", line);
        notifier.notifyOutcome(record.resendId(), "already_sent",
                "Your text to " + record.displayRecipient() + " went through on its own.");
        return new WakeResult(WakeStatus.SKIPPED_ALREADY_SENT, reason);
    }

    private static JSONObject buildCanonicalSendArgs(ResendRecord record) {
        try {
            JSONObject args = new JSONObject();
            args.put("recipient_name", record.contactLabel().isEmpty()
                    ? "number ending " + record.recipientTail()
                    : record.contactLabel());
            args.put("recipient_address", record.recipientAddress());
            args.put("body", record.body());
            return args;
        } catch (JSONException e) {
            throw new IllegalStateException("Failed to build comms.send args", e);
        }
    }

    private static Map<String, Object> baseRecordAudit(ResendRecord record) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("resend_id", record.resendId());
        line.put("source", record.sourceKind().name());
        line.put("provider_row_id", record.providerRowId());
        line.put("body_sha256", record.bodySha256());
        line.put("recipient_tail", record.recipientTail());
        line.put("multipart", record.multipart());
        return line;
    }

    private void auditEvent(String event, Map<String, Object> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.put("audit_class", "comms_resend");
        line.putAll(fields);
        audit.accept(line);
    }
}
