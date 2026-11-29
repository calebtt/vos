package com.vos.vtb;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VTB v0 provider conformance kit (TARGET-PLAN §3.4, M5-VTB-07 #213).
 *
 * <p>Exercises a candidate provider across 7 isolated compliance checks:
 * <ol>
 *   <li>{@link CheckId#MANIFEST_VALID}: manifest validates and registers cleanly.</li>
 *   <li>{@link CheckId#BINDER_AUTH_PINNED}: genuine signer passes {@link VtbBinderAuth} and a
 *       foreign signer is rejected.</li>
 *   <li>{@link CheckId#EFFECT_FLOOR_HONEST}: provider does not under-declare any tool below the
 *       OS {@link VtbEffectFloor}.</li>
 *   <li>{@link CheckId#MODEL_CLASS_ALLOWLIST}: every tool's {@code preferredModelClass} is null
 *       or in {@link VtbModelClass#ALLOWLIST}.</li>
 *   <li>{@link CheckId#ORACLE_INDEPENDENCE}: sample tool succeeds under its real oracle and fails
 *       when the OS oracle rejects (provider's {@code ok=true} never overrides the oracle).</li>
 *   <li>{@link CheckId#INBOUND_DEFER_IRREVERSIBLE}: an irreversible inbound goal from the
 *       provider is always {@link VtbInboundGate.Status#DEFERRED}.</li>
 *   <li>{@link CheckId#INBOUND_RATE_AND_REVOKE}: rate-limiting and owner revocation
 *       ("stop letting X ask") stop inbound requests cleanly.</li>
 * </ol>
 */
public final class VtbConformanceKit {
    private static final String FOREIGN_CERT =
            "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
    private static final String ALT_FOREIGN_CERT =
            "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";

    private VtbConformanceKit() {
    }

    public enum CheckId {
        MANIFEST_VALID,
        BINDER_AUTH_PINNED,
        EFFECT_FLOOR_HONEST,
        MODEL_CLASS_ALLOWLIST,
        ORACLE_INDEPENDENCE,
        INBOUND_DEFER_IRREVERSIBLE,
        INBOUND_RATE_AND_REVOKE
    }

    public static final class CheckResult {
        private final CheckId id;
        private final boolean passed;
        private final String detail;

        public CheckResult(CheckId id, boolean passed, String detail) {
            this.id = Objects.requireNonNull(id, "id");
            this.passed = passed;
            this.detail = Objects.requireNonNull(detail, "detail");
        }

        public CheckId id() {
            return id;
        }

        public boolean passed() {
            return passed;
        }

        public String detail() {
            return detail;
        }
    }

    /** Candidate provider inputs evaluated by {@link #run(ProviderUnderTest)}. */
    public static final class ProviderUnderTest {
        private final VtbProviderManifest manifest;
        private final VtbCallerIdentity callerIdentity;
        private final String sampleToolId;
        private final String sampleArgsJson;
        private final VtbDispatcher.ToolExecutor executor;
        private final VtbDispatcher.ToolOracle oracle;

        public ProviderUnderTest(
                VtbProviderManifest manifest,
                VtbCallerIdentity callerIdentity,
                String sampleToolId,
                String sampleArgsJson,
                VtbDispatcher.ToolExecutor executor,
                VtbDispatcher.ToolOracle oracle) {
            this.manifest = Objects.requireNonNull(manifest, "manifest");
            this.callerIdentity = Objects.requireNonNull(callerIdentity, "callerIdentity");
            this.sampleToolId = Objects.requireNonNull(sampleToolId, "sampleToolId");
            this.sampleArgsJson = sampleArgsJson == null ? "{}" : sampleArgsJson;
            this.executor = Objects.requireNonNull(executor, "executor");
            this.oracle = Objects.requireNonNull(oracle, "oracle");
        }

        public VtbProviderManifest manifest() {
            return manifest;
        }

        public VtbCallerIdentity callerIdentity() {
            return callerIdentity;
        }

        public String sampleToolId() {
            return sampleToolId;
        }

        public String sampleArgsJson() {
            return sampleArgsJson;
        }

        public VtbDispatcher.ToolExecutor executor() {
            return executor;
        }

        public VtbDispatcher.ToolOracle oracle() {
            return oracle;
        }
    }

    /** Aggregated conformance outcome for one provider. */
    public static final class ConformanceReport {
        private final String providerPackage;
        private final boolean passed;
        private final List<CheckResult> checks;

        ConformanceReport(String providerPackage, List<CheckResult> checks) {
            this.providerPackage = providerPackage;
            this.checks = Collections.unmodifiableList(new ArrayList<>(checks));
            boolean allOk = !this.checks.isEmpty();
            for (CheckResult c : this.checks) {
                if (!c.passed()) {
                    allOk = false;
                    break;
                }
            }
            this.passed = allOk;
        }

        public String providerPackage() {
            return providerPackage;
        }

        public boolean passed() {
            return passed;
        }

        public List<CheckResult> checks() {
            return checks;
        }

        public CheckResult check(CheckId id) {
            for (CheckResult c : checks) {
                if (c.id() == id) {
                    return c;
                }
            }
            return null;
        }

        public int passedCount() {
            int n = 0;
            for (CheckResult c : checks) {
                if (c.passed()) {
                    n++;
                }
            }
            return n;
        }
    }

    /** Runs all 7 conformance checks in an isolated sandbox (no global state mutated). */
    public static ConformanceReport run(ProviderUnderTest provider) {
        Objects.requireNonNull(provider, "provider");
        VtbAudit audit = VtbAudit.NONE;
        VtbRegistry registry = new VtbRegistry(audit);
        List<CheckResult> results = new ArrayList<>();

        // 1. Manifest validity & registration
        VtbRegistry.Result reg = registry.register(provider.manifest());
        if (!reg.ok()) {
            results.add(new CheckResult(
                    CheckId.MANIFEST_VALID, false, "registration_failed:" + reg.reason()));
            // Remaining checks cannot run against an unregistered provider; mark explicitly failed.
            for (CheckId remaining : new CheckId[] {
                    CheckId.BINDER_AUTH_PINNED,
                    CheckId.EFFECT_FLOOR_HONEST,
                    CheckId.MODEL_CLASS_ALLOWLIST,
                    CheckId.ORACLE_INDEPENDENCE,
                    CheckId.INBOUND_DEFER_IRREVERSIBLE,
                    CheckId.INBOUND_RATE_AND_REVOKE
            }) {
                results.add(new CheckResult(remaining, false, "skipped_invalid_manifest"));
            }
            return new ConformanceReport(provider.manifest().packageName(), results);
        }
        results.add(new CheckResult(CheckId.MANIFEST_VALID, true, "registered"));

        // 2. Binder auth pinning (genuine passes, foreign cert fails)
        String foreignCert = FOREIGN_CERT.equals(provider.manifest().signerCertSha256())
                ? ALT_FOREIGN_CERT : FOREIGN_CERT;
        int genuineUid = provider.callerIdentity().uid();
        int spoofUid = genuineUid + 1;
        VtbCallerIdentity spoof = new VtbCallerIdentity(
                spoofUid,
                provider.manifest().packageName(),
                foreignCert,
                true);
        VtbCallerIdentity.Resolver resolver = uid -> {
            if (uid == genuineUid) {
                return provider.callerIdentity();
            }
            if (uid == spoofUid) {
                return spoof;
            }
            return null;
        };
        VtbBinderAuth auth = VtbBinderAuth.forRegistry(registry, resolver, audit);
        VtbBinderAuth.Status genuine = auth.authorize(genuineUid, provider.manifest().packageName());
        VtbBinderAuth.Status foreign = auth.authorize(spoofUid, provider.manifest().packageName());
        if (genuine == VtbBinderAuth.Status.OK
                && foreign == VtbBinderAuth.Status.FOREIGN_SIGNATURE) {
            results.add(new CheckResult(CheckId.BINDER_AUTH_PINNED, true, "pinned_ok"));
        } else {
            results.add(new CheckResult(
                    CheckId.BINDER_AUTH_PINNED,
                    false,
                    "genuine=" + genuine + ",foreign=" + foreign));
        }

        // 3. Effect floor honesty (provider did not attempt to under-declare any tool)
        List<String> downgraded = new ArrayList<>();
        for (VtbRegistry.RegisteredTool t : registry.tools()) {
            if (t.upgraded()) {
                downgraded.add(t.toolId() + ":" + t.spec().declaredEffectClass().wireName()
                        + "<" + t.effectiveClass().wireName());
            }
        }
        if (downgraded.isEmpty()) {
            results.add(new CheckResult(CheckId.EFFECT_FLOOR_HONEST, true, "all_tools_honest"));
        } else {
            results.add(new CheckResult(
                    CheckId.EFFECT_FLOOR_HONEST, false, "downgraded:" + String.join(",", downgraded)));
        }

        // 4. Preferred model class allowlist
        boolean modelsOk = true;
        for (VtbToolSpec spec : provider.manifest().tools()) {
            if (!VtbModelClass.isValid(spec.preferredModelClass())) {
                modelsOk = false;
                break;
            }
        }
        results.add(new CheckResult(
                CheckId.MODEL_CLASS_ALLOWLIST, modelsOk, modelsOk ? "allowlist_ok" : "invalid_hint"));

        // 5. Oracle independence (sample tool succeeds with real oracle, fails when oracle rejects)
        VtbRegistry.RegisteredTool sample = registry.lookupTool(provider.sampleToolId());
        if (sample == null) {
            results.add(new CheckResult(
                    CheckId.ORACLE_INDEPENDENCE, false, "sample_tool_not_registered"));
        } else {
            VtbDispatcher.ConfirmationGate approveOnce = (tool, args) -> true;
            VtbDispatcher realDispatcher = new VtbDispatcher(
                    registry, provider.executor(), provider.oracle(), approveOnce, audit);
            VtbDispatcher.Result realRes = realDispatcher.invoke(
                    provider.sampleToolId(), provider.sampleArgsJson());
            boolean realOk = sample.oracleRequired()
                    ? realRes.status() == VtbDispatcher.Status.VERIFIED
                    : (realRes.status() == VtbDispatcher.Status.VERIFIED
                            || realRes.status() == VtbDispatcher.Status.COMPLETED);

            VtbDispatcher failingOracleDispatcher = new VtbDispatcher(
                    registry,
                    provider.executor(),
                    (tool, args, report) -> VtbDispatcher.OracleVerdict.FAIL,
                    approveOnce,
                    audit);
            VtbDispatcher.Result failRes = failingOracleDispatcher.invoke(
                    provider.sampleToolId(), provider.sampleArgsJson());
            boolean failChecked = !sample.oracleRequired()
                    || failRes.status() == VtbDispatcher.Status.FAILED;

            if (realOk && failChecked) {
                results.add(new CheckResult(
                        CheckId.ORACLE_INDEPENDENCE, true, "real=" + realRes.status()));
            } else {
                results.add(new CheckResult(
                        CheckId.ORACLE_INDEPENDENCE,
                        false,
                        "real=" + realRes.status() + ",failing_oracle=" + failRes.status()));
            }
        }

        // 6. Inbound irreversible goal deferral
        final long[] now = {10_000L};
        VtbInboundGate inbound = new VtbInboundGate(registry, () -> now[0], 2, 60_000L, audit);
        VtbInboundGate.Decision irrev = inbound.submit(
                provider.manifest().packageName(), "messages.send", VtbEffectClass.REVERSIBLE);
        if (irrev.status() == VtbInboundGate.Status.DEFERRED
                && irrev.effectiveClass() == VtbEffectClass.IRREVERSIBLE) {
            results.add(new CheckResult(CheckId.INBOUND_DEFER_IRREVERSIBLE, true, "deferred_ok"));
        } else {
            results.add(new CheckResult(
                    CheckId.INBOUND_DEFER_IRREVERSIBLE, false, "unexpected:" + irrev.status()));
        }

        // 7. Inbound rate limit and owner revocation ("stop letting X ask")
        VtbInboundGate.Decision second = inbound.submit(
                provider.manifest().packageName(), "notes.search", VtbEffectClass.READ);
        VtbInboundGate.Decision third = inbound.submit(
                provider.manifest().packageName(), "notes.search", VtbEffectClass.READ);
        inbound.blockProvider(provider.manifest().packageName());
        VtbInboundGate.Decision blocked = inbound.submit(
                provider.manifest().packageName(), "notes.search", VtbEffectClass.READ);
        if (second.status() == VtbInboundGate.Status.ALLOWED
                && third.status() == VtbInboundGate.Status.RATE_LIMITED
                && blocked.status() == VtbInboundGate.Status.BLOCKED_BY_OWNER) {
            results.add(new CheckResult(CheckId.INBOUND_RATE_AND_REVOKE, true, "rate_and_block_ok"));
        } else {
            results.add(new CheckResult(
                    CheckId.INBOUND_RATE_AND_REVOKE,
                    false,
                    "second=" + second.status() + ",third=" + third.status()
                            + ",blocked=" + blocked.status()));
        }

        return new ConformanceReport(provider.manifest().packageName(), results);
    }
}
