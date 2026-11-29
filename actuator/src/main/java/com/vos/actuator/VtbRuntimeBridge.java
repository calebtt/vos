package com.vos.actuator;

import com.vos.actuator.mode.ModeController;
import com.vos.vtb.LadderRouter;
import com.vos.vtb.PeerAgentDelegator;
import com.vos.vtb.VtbAudit;
import com.vos.vtb.VtbBinderAuth;
import com.vos.vtb.VtbCallerIdentity;
import com.vos.vtb.VtbClock;
import com.vos.vtb.VtbDispatcher;
import com.vos.vtb.VtbEffectClass;
import com.vos.vtb.VtbInboundGate;
import com.vos.vtb.VtbManifestParser;
import com.vos.vtb.VtbProviderManifest;
import com.vos.vtb.VtbRegistry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Live actuator-side runtime bridge for the VOS Tool Bus (VTB v0, §3.4, M5-VTB-01..08 & M5-TEAM-01).
 *
 * <p>Unifies {@link VtbRegistry}, {@link LadderRouter}, {@link VtbDispatcher}, {@link VtbInboundGate},
 * {@link VtbBinderAuth}, and {@link PeerAgentDelegator} under the actuator's {@link ModeController},
 * fail-closed {@code auditWritable} gate, and single JSONL audit log.
 */
public final class VtbRuntimeBridge {
    public static final int DEFAULT_INBOUND_MAX_PER_MIN = 12;
    public static final long DEFAULT_INBOUND_WINDOW_MS = 60_000L;

    private final ModeController modeController;
    private final BooleanSupplier auditWritable;
    private final VtbAudit vtbAudit;
    private final VtbRegistry registry;
    private final LadderRouter ladderRouter;
    private final VtbDispatcher dispatcher;
    private final VtbInboundGate inboundGate;
    private final VtbBinderAuth binderAuth;
    private final PeerAgentDelegator peerDelegator;

    public VtbRuntimeBridge(
            ModeController modeController,
            BooleanSupplier auditWritable,
            Consumer<Map<String, Object>> auditSink,
            VtbClock clock,
            VtbDispatcher.ToolExecutor executor,
            VtbDispatcher.ToolOracle oracle,
            VtbDispatcher.ConfirmationGate confirmationGate,
            VtbCallerIdentity.Resolver callerResolver) {
        this.modeController = modeController;
        this.auditWritable = auditWritable == null ? () -> true : auditWritable;
        Consumer<Map<String, Object>> sink = auditSink == null ? m -> { } : auditSink;
        this.vtbAudit = (event, fields) -> {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", event);
            if (fields != null) {
                line.putAll(fields);
            }
            sink.accept(line);
        };
        VtbClock effectiveClock = clock == null ? System::currentTimeMillis : clock;
        VtbDispatcher.ToolExecutor effectiveExecutor = executor == null
                ? (tool, args) -> new VtbDispatcher.ExecutionReport(false, "{\"error\":\"no_executor_bound\"}")
                : executor;
        VtbCallerIdentity.Resolver effectiveResolver = callerResolver == null ? uid -> null : callerResolver;

        this.registry = new VtbRegistry(vtbAudit);
        this.ladderRouter = new LadderRouter(registry, vtbAudit);
        this.dispatcher = new VtbDispatcher(registry, effectiveExecutor, oracle, confirmationGate, vtbAudit);
        this.inboundGate = new VtbInboundGate(
                registry, effectiveClock, DEFAULT_INBOUND_MAX_PER_MIN, DEFAULT_INBOUND_WINDOW_MS, vtbAudit);
        this.binderAuth = VtbBinderAuth.forRegistry(registry, effectiveResolver, vtbAudit);
        this.peerDelegator = new PeerAgentDelegator(registry, binderAuth, dispatcher, vtbAudit);
    }

    /** Parses a provider's {@code vtb_tools.json} with OS-supplied package metadata and registers it. */
    public VtbRegistry.Result installProviderJson(
            String packageName,
            String signerCertSha256,
            String declaredPermission,
            String manifestJson) {
        VtbManifestParser.ParseResult parsed = VtbManifestParser.parse(
                packageName, signerCertSha256, declaredPermission, manifestJson);
        if (!parsed.ok()) {
            vtbAudit.record(VtbAudit.PROVIDER_REJECTED, VtbAudit.fields(
                    "provider", packageName == null ? "" : packageName,
                    "reason", parsed.error()));
            return registry.register(null);
        }
        return registry.register(parsed.manifest());
    }

    public VtbRegistry.Result registerProvider(VtbProviderManifest manifest) {
        return registry.register(manifest);
    }

    public boolean unregisterProvider(String packageName) {
        return registry.unregister(packageName);
    }

    public List<VtbRegistry.RegisteredTool> listTools() {
        return registry.tools();
    }

    /** Routes a capability across the execution ladder (VTB rung 2 vs UI fallback rung 8). */
    public LadderRouter.Decision routeCapability(String toolId) {
        return ladderRouter.route(toolId);
    }

    /**
     * Dispatches a registered VTB tool through mode + audit fail-closed gates and the independent
     * oracle / confirmation pipeline.
     */
    public FastTools.Result invokeTool(String turnId, String toolId, String argsJson) {
        if (modeController != null && !modeController.allowToolDispatch("vtb:" + toolId, turnId)) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "mode_paused");
        }
        VtbRegistry.RegisteredTool tool = registry.lookupTool(toolId);
        if (tool == null) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "unknown_tool", "tool", toolId);
        }
        if (tool.effectiveClass() != VtbEffectClass.READ && !auditWritable.getAsBoolean()) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", FastTools.AUDIT_REFUSED);
        }
        VtbDispatcher.Result res = dispatcher.invoke(toolId, argsJson == null ? "{}" : argsJson);
        FastTools.Status status = switch (res.status()) {
            case VERIFIED, COMPLETED -> FastTools.Status.VERIFIED;
            case UNVERIFIED -> FastTools.Status.UNVERIFIED;
            default -> FastTools.Status.FAILED;
        };
        return FastTools.Result.of(
                status,
                "vtb_status", res.status().name(),
                "effective_class", res.effectiveClass() == null ? "" : res.effectiveClass().wireName(),
                "output", res.outputJson() == null ? "" : res.outputJson(),
                "detail", res.reason());
    }

    /** Evaluates an inbound goal from a provider after verifying its pinned Binder identity. */
    public VtbInboundGate.Decision submitInboundGoal(
            int callingUid, String claimedPackage, String goalTool, VtbEffectClass declaredClass) {
        VtbBinderAuth.Status authStatus = binderAuth.authorize(callingUid, claimedPackage);
        if (authStatus != VtbBinderAuth.Status.OK) {
            return inboundGate.submit(null, goalTool, declaredClass);
        }
        return inboundGate.submit(claimedPackage, goalTool, declaredClass);
    }

    /** Owner says "stop letting X ask". */
    public boolean blockInboundProvider(String packageName) {
        return inboundGate.blockProvider(Objects.requireNonNull(packageName, "packageName"));
    }

    /** Delegates a bounded sub-goal to a registered peer agent via {@link PeerAgentDelegator}. */
    public PeerAgentDelegator.DelegationResult delegateToPeer(
            String turnId, PeerAgentDelegator.DelegationRequest request) {
        Objects.requireNonNull(request, "request");
        if (modeController != null && !modeController.allowToolDispatch("vtb_peer:" + request.toolId(), turnId)) {
            return peerDelegator.delegate(new PeerAgentDelegator.DelegationRequest(
                    request.delegationId(),
                    new VtbCallerIdentity(-1, "paused", "0".repeat(64), false),
                    request.toolId(),
                    request.subGoal(),
                    request.argsJson(),
                    request.maxEffectClass(),
                    PeerAgentDelegator.MAX_DELEGATION_DEPTH + 1,
                    request.stepBudget()));
        }
        return peerDelegator.delegate(request);
    }

    public VtbRegistry registry() {
        return registry;
    }

    public VtbInboundGate inboundGate() {
        return inboundGate;
    }
}
