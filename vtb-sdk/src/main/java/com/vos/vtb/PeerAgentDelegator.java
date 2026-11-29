package com.vos.vtb;

import java.util.Objects;

/**
 * Bounded sub-goal delegation from the OS agent to a peer agent over VTB (M5-TEAM-01 #215).
 *
 * <p>Enforces five invariants before and during every peer delegation:
 * <ol>
 *   <li><b>Depth bound:</b> delegation nesting never exceeds {@link #MAX_DELEGATION_DEPTH} (prevents
 *       agent-to-agent delegation loops).</li>
 *   <li><b>Signer-pinned peer auth:</b> the target peer must be registered in {@link VtbRegistry}
 *       and pass {@link VtbBinderAuth} (no foreign-signed impostors).</li>
 *   <li><b>Strict scope narrowing:</b> the registered peer tool's OS-enforced effective class may
 *       never exceed the parent's {@code maxEffectClass}.</li>
 *   <li><b>Trusted-path confirmation:</b> any {@code IRREVERSIBLE} or {@code CATASTROPHIC} peer
 *       tool still passes through {@link VtbDispatcher}'s {@link VtbDispatcher.ConfirmationGate}
 *       — a peer agent can never self-confirm.</li>
 *   <li><b>Independent oracle verification:</b> peer completion is verified by the OS oracle via
 *       {@link VtbDispatcher}; a peer claiming {@code ok=true} never upgrades a failed or
 *       unobservable result to {@link Status#VERIFIED}.</li>
 * </ol>
 */
public final class PeerAgentDelegator {
    /** Maximum recursive delegation depth (0 = OS -> peer, 1 = peer -> sub-peer, 2 max). */
    public static final int MAX_DELEGATION_DEPTH = 2;
    /** Hard ceiling on sub-goal step budget granted to a peer agent. */
    public static final int MAX_STEP_BUDGET = 25;
    /** Audit event emitted on every delegation attempt. */
    public static final String AUDIT_DELEGATION = "vtb.peer_delegation";

    public enum Status {
        VERIFIED,
        COMPLETED,
        UNVERIFIED,
        FAILED,
        NOT_CONFIRMED,
        MAX_DEPTH_EXCEEDED,
        INVALID_BUDGET,
        UNAUTHENTICATED_PEER,
        UNKNOWN_TOOL,
        EXCEEDS_DELEGATED_SCOPE
    }

    /** Bounded delegation request for a single sub-goal. */
    public static final class DelegationRequest {
        private final String delegationId;
        private final VtbCallerIdentity peerIdentity;
        private final String toolId;
        private final String subGoal;
        private final String argsJson;
        private final VtbEffectClass maxEffectClass;
        private final int depth;
        private final int stepBudget;

        public DelegationRequest(
                String delegationId,
                VtbCallerIdentity peerIdentity,
                String toolId,
                String subGoal,
                String argsJson,
                VtbEffectClass maxEffectClass,
                int depth,
                int stepBudget) {
            if (delegationId == null || delegationId.isBlank()) {
                throw new IllegalArgumentException("delegationId must be non-blank");
            }
            if (subGoal == null || subGoal.isBlank()) {
                throw new IllegalArgumentException("subGoal must be non-blank");
            }
            this.delegationId = delegationId;
            this.peerIdentity = Objects.requireNonNull(peerIdentity, "peerIdentity");
            this.toolId = Objects.requireNonNull(toolId, "toolId");
            this.subGoal = subGoal;
            this.argsJson = argsJson == null ? "{}" : argsJson;
            this.maxEffectClass = Objects.requireNonNull(maxEffectClass, "maxEffectClass");
            this.depth = depth;
            this.stepBudget = stepBudget;
        }

        public String delegationId() {
            return delegationId;
        }

        public VtbCallerIdentity peerIdentity() {
            return peerIdentity;
        }

        public String toolId() {
            return toolId;
        }

        public String subGoal() {
            return subGoal;
        }

        public String argsJson() {
            return argsJson;
        }

        public VtbEffectClass maxEffectClass() {
            return maxEffectClass;
        }

        public int depth() {
            return depth;
        }

        public int stepBudget() {
            return stepBudget;
        }
    }

    /** Outcome of a peer delegation attempt. */
    public static final class DelegationResult {
        private final String delegationId;
        private final Status status;
        private final String peerPackage;
        private final String toolId;
        private final VtbEffectClass effectiveClass;
        private final String outputJson;
        private final String reason;

        DelegationResult(
                String delegationId,
                Status status,
                String peerPackage,
                String toolId,
                VtbEffectClass effectiveClass,
                String outputJson,
                String reason) {
            this.delegationId = delegationId;
            this.status = status;
            this.peerPackage = peerPackage;
            this.toolId = toolId;
            this.effectiveClass = effectiveClass;
            this.outputJson = outputJson;
            this.reason = reason;
        }

        public String delegationId() {
            return delegationId;
        }

        public Status status() {
            return status;
        }

        public String peerPackage() {
            return peerPackage;
        }

        public String toolId() {
            return toolId;
        }

        public VtbEffectClass effectiveClass() {
            return effectiveClass;
        }

        public String outputJson() {
            return outputJson;
        }

        public String reason() {
            return reason;
        }

        public boolean succeeded() {
            return status == Status.VERIFIED || status == Status.COMPLETED;
        }
    }

    private final VtbRegistry registry;
    private final VtbBinderAuth auth;
    private final VtbDispatcher dispatcher;
    private final VtbAudit audit;

    public PeerAgentDelegator(
            VtbRegistry registry,
            VtbBinderAuth auth,
            VtbDispatcher dispatcher,
            VtbAudit audit) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.auth = Objects.requireNonNull(auth, "auth");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** Delegates one sub-goal to a peer agent after enforcing depth, auth, scope, and oracle checks. */
    public DelegationResult delegate(DelegationRequest request) {
        Objects.requireNonNull(request, "request");
        String pkg = request.peerIdentity().packageName();

        if (request.depth() < 0 || request.depth() > MAX_DELEGATION_DEPTH) {
            return finish(request, Status.MAX_DEPTH_EXCEEDED, null, null, "max_depth_exceeded");
        }
        if (request.stepBudget() < 1 || request.stepBudget() > MAX_STEP_BUDGET) {
            return finish(request, Status.INVALID_BUDGET, null, null, "invalid_step_budget");
        }
        VtbBinderAuth.Status authStatus = auth.authorize(request.peerIdentity().uid(), pkg);
        if (authStatus != VtbBinderAuth.Status.OK) {
            return finish(
                    request,
                    Status.UNAUTHENTICATED_PEER,
                    null,
                    null,
                    "peer_auth:" + authStatus.name());
        }
        VtbRegistry.RegisteredTool tool = registry.lookupTool(request.toolId());
        if (tool == null || !tool.providerPackage().equals(pkg)) {
            return finish(request, Status.UNKNOWN_TOOL, null, null, "peer_tool_not_owned");
        }
        VtbEffectClass effective = tool.effectiveClass();
        if (effective.ordinal() > request.maxEffectClass().ordinal()) {
            return finish(
                    request,
                    Status.EXCEEDS_DELEGATED_SCOPE,
                    effective,
                    null,
                    "effective_" + effective.wireName() + "_exceeds_" + request.maxEffectClass().wireName());
        }

        VtbDispatcher.Result dispatched = dispatcher.invoke(request.toolId(), request.argsJson());
        Status mapped = mapDispatchStatus(dispatched.status());
        return finish(request, mapped, effective, dispatched.outputJson(), dispatched.reason());
    }

    private static Status mapDispatchStatus(VtbDispatcher.Status status) {
        switch (status) {
            case VERIFIED:
                return Status.VERIFIED;
            case COMPLETED:
                return Status.COMPLETED;
            case UNVERIFIED:
                return Status.UNVERIFIED;
            case NOT_CONFIRMED:
                return Status.NOT_CONFIRMED;
            case UNKNOWN_TOOL:
                return Status.UNKNOWN_TOOL;
            default:
                return Status.FAILED;
        }
    }

    private DelegationResult finish(
            DelegationRequest req,
            Status status,
            VtbEffectClass effective,
            String outputJson,
            String reason) {
        String pkg = req.peerIdentity().packageName();
        audit.record(AUDIT_DELEGATION, VtbAudit.fields(
                "delegationId", req.delegationId(),
                "peer", pkg == null ? "" : pkg,
                "tool", req.toolId(),
                "depth", Integer.toString(req.depth()),
                "stepBudget", Integer.toString(req.stepBudget()),
                "maxEffect", req.maxEffectClass().wireName(),
                "effective", effective == null ? "" : effective.wireName(),
                "status", status.name(),
                "reason", reason));
        return new DelegationResult(
                req.delegationId(), status, pkg, req.toolId(), effective, outputJson, reason);
    }
}
