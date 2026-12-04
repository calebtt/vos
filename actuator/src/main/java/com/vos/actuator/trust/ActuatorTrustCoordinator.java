package com.vos.actuator.trust;

import com.vos.actuator.FastTools;
import com.vos.actuator.comms.NotificationReplier;
import com.vos.actuator.comms.resend.FailedTextResendManager;
import com.vos.actuator.mode.AgentMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Single actuator-wide coordinator unifying {@link OriginGate}, {@link DeferQueue}, and
 * {@link TrustedPath} across {@code M2ToolBridge} ({@code notifications_reply}),
 * {@link FailedTextResendManager} ({@code comms.send}), {@code TurnService}, {@code TypedChat},
 * and {@code ModeController} (ADR-0005, #148–#153, #157, #443).
 *
 * <p>Eliminates disconnected trust islands and ensures every irreversible act routes through one
 * mode-synchronized {@link OriginGate} and one fail-closed {@link TrustedPath} dispatcher.
 */
public final class ActuatorTrustCoordinator {
    private final OriginGate originGate;
    private final OwnerPresence ownerPresence;
    private final DeferQueue deferQueue;
    private final TrustedPath trustedPath;
    private final Consumer<Map<String, Object>> audit;

    private volatile TrustedPath.Dispatcher replyDispatcher;
    private volatile TrustedPath.Dispatcher resendDispatcher;

    public ActuatorTrustCoordinator(
            AgentMode initialMode,
            OwnerPresence ownerPresence,
            DeferQueue deferQueue,
            FastTools.AuditGate auditGate,
            Consumer<Map<String, Object>> audit,
            TrustedPath.HouseVoice houseVoice,
            TrustedPath.SpeechInterruptMonitor speechMonitor,
            TrustedPath.OfflineYesRecognizer offlineYes,
            TrustedPath.TypedConfirmationUi typedUi,
            TrustedPath.VerifiedEarcon earcon) {
        this.ownerPresence = Objects.requireNonNull(ownerPresence, "ownerPresence");
        this.deferQueue = Objects.requireNonNull(deferQueue, "deferQueue");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.originGate = new OriginGate(audit);
        this.originGate.syncAuthoritativeMode(toGateMode(initialMode));
        this.trustedPath = new TrustedPath(
                originGate,
                ownerPresence,
                deferQueue,
                Objects.requireNonNull(auditGate, "auditGate"),
                audit,
                houseVoice,
                speechMonitor,
                offlineYes,
                typedUi,
                this::dispatchUnified,
                earcon);
    }

    public OriginGate originGate() {
        return originGate;
    }

    public OwnerPresence ownerPresence() {
        return ownerPresence;
    }

    public DeferQueue deferQueue() {
        return deferQueue;
    }

    public TrustedPath trustedPath() {
        return trustedPath;
    }

    /** Attaches {@link NotificationReplier} as the handler for {@code comms.reply}. */
    public void attachNotificationReplier(NotificationReplier replier) {
        this.replyDispatcher = replier == null ? null : replier.dispatcher();
    }

    /**
     * Attaches {@link FailedTextResendManager} as the handler for approved resend {@code comms.send}
     * acts and binds this coordinator's {@link TrustedPath} back into the manager.
     */
    public void attachFailedTextResendManager(FailedTextResendManager manager) {
        if (manager == null) {
            this.resendDispatcher = null;
            return;
        }
        this.resendDispatcher = manager::dispatchApproved;
        manager.attachTrustedPath(trustedPath);
    }

    /** Syncs an authoritative {@code ModeController} transition into {@link OriginGate}. */
    public void onModeChanged(AgentMode newMode) {
        originGate.syncAuthoritativeMode(toGateMode(newMode));
    }

    /** Registers an actuator-minted voice turn in the unified {@link OriginGate}. */
    public OriginGate.Turn registerVoiceTurn(
            String turnId,
            boolean locked,
            int expectedCallerUid,
            OwnerPresence.SummonSource summonSource,
            String summonHeadsetId) {
        if (expectedCallerUid < 0) {
            return null;
        }
        return originGate.openOwnerTurnWithId(
                turnId,
                OriginGate.TurnChannel.VOICE,
                locked,
                expectedCallerUid,
                summonSource == null
                        ? (locked ? OwnerPresence.SummonSource.PHONE_LOCKED : OwnerPresence.SummonSource.PHONE_UNLOCKED)
                        : summonSource,
                summonHeadsetId);
    }

    /** Registers an actuator-minted typed turn in the unified {@link OriginGate}. */
    public OriginGate.Turn registerTypedTurn(String turnId, boolean locked, int expectedCallerUid) {
        if (expectedCallerUid < 0) {
            return null;
        }
        return originGate.openOwnerTurnWithId(
                turnId,
                OriginGate.TurnChannel.TYPED,
                locked,
                expectedCallerUid,
                locked ? OwnerPresence.SummonSource.PHONE_LOCKED : OwnerPresence.SummonSource.PHONE_UNLOCKED,
                null);
    }

    /** Registers a notification direct-reply turn (supports {@code DIRECT_REPLY_LOCKED} when locked). */
    public OriginGate.Turn registerDirectReplyTurn(String turnId, boolean locked, int expectedCallerUid) {
        if (expectedCallerUid < 0) {
            return null;
        }
        return originGate.openOwnerTurnWithId(
                turnId,
                OriginGate.TurnChannel.DIRECT_REPLY,
                locked,
                expectedCallerUid,
                locked ? OwnerPresence.SummonSource.PHONE_LOCKED : OwnerPresence.SummonSource.PHONE_UNLOCKED,
                null);
    }

    /** Closes an active turn in {@link OriginGate} so stale or replayed calls fail closed. */
    public boolean closeTurn(String turnId) {
        return originGate.closeTurn(turnId);
    }

    private FastTools.Status dispatchUnified(CanonicalArgs.FrozenAct frozen) {
        if (frozen == null || frozen.toolName() == null) {
            auditUnrouted("null");
            return FastTools.Status.FAILED;
        }
        String tool = frozen.toolName();
        if (NotificationReplier.TOOL.equals(tool)) {
            TrustedPath.Dispatcher d = replyDispatcher;
            if (d != null) {
                return d.dispatch(frozen);
            }
            auditUnrouted(tool);
            return FastTools.Status.FAILED;
        }
        if ("comms.send".equals(tool)) {
            TrustedPath.Dispatcher d = resendDispatcher;
            if (d != null) {
                return d.dispatch(frozen);
            }
            auditUnrouted(tool);
            return FastTools.Status.FAILED;
        }
        auditUnrouted(tool);
        return FastTools.Status.FAILED;
    }

    private void auditUnrouted(String tool) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "trust.dispatch_unrouted");
        line.put("tool", tool == null ? "null" : tool);
        audit.accept(line);
    }

    public static OriginGate.AgentMode toGateMode(AgentMode mode) {
        if (mode == null) {
            return OriginGate.AgentMode.PAUSED; // fail closed
        }
        return switch (mode) {
            case FULL -> OriginGate.AgentMode.FULL;
            case QUIET -> OriginGate.AgentMode.QUIET;
            case PAUSED -> OriginGate.AgentMode.PAUSED;
        };
    }
}
