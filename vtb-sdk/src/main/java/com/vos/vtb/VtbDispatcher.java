package com.vos.vtb;

import java.util.Objects;

/**
 * Calls a registered tool and decides, independently of the provider, whether it worked
 * (TARGET-PLAN §3.4 OS → app, P3 "oracle over confession", M5-VTB-02 #208).
 *
 * <ol>
 *   <li>Unknown tool: nothing runs ({@link Status#UNKNOWN_TOOL}).</li>
 *   <li>Effective class IRREVERSIBLE or CATASTROPHIC (after {@link VtbEffectFloor}): the
 *       {@link ConfirmationGate} must approve. A refusal, a missing gate or a gate exception
 *       means zero execution ({@link Status#NOT_CONFIRMED}).</li>
 *   <li>The {@link ToolExecutor} runs the call. An exception or a provider-reported failure is
 *       {@link Status#FAILED}.</li>
 *   <li>The {@link ToolOracle} looks at the world. Only {@link OracleVerdict#PASS} gives
 *       {@link Status#VERIFIED}; FAIL or an oracle exception is {@link Status#FAILED};
 *       CANNOT_OBSERVE (or no oracle bound) is {@link Status#UNVERIFIED}. The provider's own
 *       "ok" never upgrades a result.</li>
 * </ol>
 *
 * A READ tool whose spec does not require an oracle returns {@link Status#COMPLETED}: it ran,
 * it changes nothing, and it is not claimed as verified.
 */
public final class VtbDispatcher {
    /** Final status of a dispatch. */
    public enum Status {
        /** Oracle confirmed the effect. */
        VERIFIED,
        /** READ tool with no oracle requirement ran; not claimed as verified. */
        COMPLETED,
        /** Ran, but the oracle could not look. */
        UNVERIFIED,
        /** Provider failed, or the oracle saw that the effect did not happen. */
        FAILED,
        /** Confirmation refused or unavailable; nothing ran. */
        NOT_CONFIRMED,
        /** No such registered tool; nothing ran. */
        UNKNOWN_TOOL
    }

    /** What the independent oracle concluded. */
    public enum OracleVerdict {
        PASS,
        FAIL,
        CANNOT_OBSERVE
    }

    /** The provider's own report of a call. Trusted for its output, never for success. */
    public static final class ExecutionReport {
        private final boolean ok;
        private final String outputJson;

        public ExecutionReport(boolean ok, String outputJson) {
            this.ok = ok;
            this.outputJson = outputJson;
        }

        public boolean ok() {
            return ok;
        }

        public String outputJson() {
            return outputJson;
        }
    }

    /** Runs the call on the provider (Binder {@code IVtbProvider.invoke} on a device). */
    public interface ToolExecutor {
        ExecutionReport execute(VtbRegistry.RegisteredTool tool, String argsJson)
                throws Exception;
    }

    /** Observes the world after a call, without asking the provider. */
    public interface ToolOracle {
        OracleVerdict check(VtbRegistry.RegisteredTool tool, String argsJson,
                ExecutionReport report) throws Exception;
    }

    /** Owner confirmation over the trusted path. Returns true only on an explicit yes. */
    public interface ConfirmationGate {
        boolean approve(VtbRegistry.RegisteredTool tool, String argsJson) throws Exception;
    }

    /** Dispatch outcome. */
    public static final class Result {
        private final Status status;
        private final VtbEffectClass effectiveClass;
        private final String outputJson;
        private final String reason;

        Result(Status status, VtbEffectClass effectiveClass, String outputJson, String reason) {
            this.status = status;
            this.effectiveClass = effectiveClass;
            this.outputJson = outputJson;
            this.reason = reason;
        }

        public Status status() {
            return status;
        }

        /** Null for {@link Status#UNKNOWN_TOOL}. */
        public VtbEffectClass effectiveClass() {
            return effectiveClass;
        }

        /** Provider output, or null when nothing ran. */
        public String outputJson() {
            return outputJson;
        }

        /** Short machine-readable reason. */
        public String reason() {
            return reason;
        }
    }

    private final VtbRegistry registry;
    private final ToolExecutor executor;
    private final ToolOracle oracle;
    private final ConfirmationGate gate;
    private final VtbAudit audit;

    /**
     * @param oracle may be null (every state-changing call is then UNVERIFIED at best)
     * @param gate may be null (every IRREVERSIBLE/CATASTROPHIC call is then refused)
     */
    public VtbDispatcher(VtbRegistry registry, ToolExecutor executor, ToolOracle oracle,
            ConfirmationGate gate, VtbAudit audit) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.oracle = oracle;
        this.gate = gate;
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public Result invoke(String toolId, String argsJson) {
        VtbRegistry.RegisteredTool tool = registry.lookupTool(toolId);
        if (tool == null) {
            return finish(toolId, null, null, Status.UNKNOWN_TOOL, null, "unknown_tool");
        }
        VtbEffectClass effective = tool.effectiveClass();
        if (effective.requiresConfirmation() && !confirmed(tool, argsJson)) {
            audit.record(VtbAudit.CONFIRMATION_REFUSED, VtbAudit.fields(
                    "provider", tool.providerPackage(), "tool", tool.toolId(),
                    "effective", effective.wireName()));
            return finish(toolId, tool, effective, Status.NOT_CONFIRMED, null, "not_confirmed");
        }
        ExecutionReport report;
        try {
            report = executor.execute(tool, argsJson);
        } catch (Exception e) {
            return finish(toolId, tool, effective, Status.FAILED, null, "executor_threw");
        }
        if (report == null || !report.ok()) {
            return finish(toolId, tool, effective, Status.FAILED,
                    report == null ? null : report.outputJson(), "provider_failed");
        }
        if (!tool.oracleRequired()) {
            return finish(toolId, tool, effective, Status.COMPLETED, report.outputJson(),
                    "read_no_oracle");
        }
        OracleVerdict verdict;
        String reason;
        if (oracle == null) {
            verdict = OracleVerdict.CANNOT_OBSERVE;
            reason = "no_oracle";
        } else {
            try {
                verdict = oracle.check(tool, argsJson, report);
                reason = verdict == null ? "oracle_null" : "oracle_" + verdict.name().toLowerCase(
                        java.util.Locale.ROOT);
                if (verdict == null) {
                    verdict = OracleVerdict.CANNOT_OBSERVE;
                }
            } catch (Exception e) {
                verdict = OracleVerdict.FAIL;
                reason = "oracle_threw";
            }
        }
        Status status;
        switch (verdict) {
            case PASS:
                status = Status.VERIFIED;
                break;
            case FAIL:
                status = Status.FAILED;
                break;
            default:
                status = Status.UNVERIFIED;
                break;
        }
        if (status != Status.VERIFIED) {
            audit.record(VtbAudit.ORACLE_MISMATCH, VtbAudit.fields(
                    "provider", tool.providerPackage(), "tool", tool.toolId(),
                    "providerSaid", "ok", "status", status.name(), "reason", reason));
        }
        return finish(toolId, tool, effective, status, report.outputJson(), reason);
    }

    private boolean confirmed(VtbRegistry.RegisteredTool tool, String argsJson) {
        if (gate == null) {
            return false;
        }
        try {
            return gate.approve(tool, argsJson);
        } catch (Exception e) {
            return false;
        }
    }

    private Result finish(String toolId, VtbRegistry.RegisteredTool tool,
            VtbEffectClass effective, Status status, String output, String reason) {
        audit.record(VtbAudit.DISPATCH, VtbAudit.fields(
                "provider", tool == null ? "" : tool.providerPackage(),
                "tool", toolId,
                "effective", effective == null ? "" : effective.wireName(),
                "status", status.name(),
                "reason", reason));
        return new Result(status, effective, output, reason);
    }
}
