package com.vos.vtb;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The actuator's ToolBus registry (TARGET-PLAN §3.4 Registry, M5-VTB-01 #207). Providers are
 * registered on {@code ACTION_PACKAGE_ADDED/REPLACED} and removed on {@code REMOVED}. A manifest
 * is refused (and audited) when it is malformed, names the wrong bind permission, or claims a
 * tool id another package already owns (tool squatting). Re-registering the same package with
 * the same signer replaces its tools (an app update); a different signer for an already
 * registered package is refused until the old entry is unregistered.
 *
 * <p>Every stored tool carries its effective effect class after {@link VtbEffectFloor}.
 * Thread-safe.
 */
public final class VtbRegistry {
    /** Outcome of {@link #register}. */
    public enum Status {
        REGISTERED,
        UPDATED,
        INVALID_MANIFEST,
        TOOL_ID_TAKEN,
        SIGNER_CHANGED
    }

    /** Registration result with a machine-readable reason on refusal. */
    public static final class Result {
        private final Status status;
        private final String reason;

        Result(Status status, String reason) {
            this.status = status;
            this.reason = reason;
        }

        public Status status() {
            return status;
        }

        /** Null on success. */
        public String reason() {
            return reason;
        }

        public boolean ok() {
            return status == Status.REGISTERED || status == Status.UPDATED;
        }
    }

    /** A tool as the OS sees it: the provider's spec plus the OS-enforced effect class. */
    public static final class RegisteredTool {
        private final String providerPackage;
        private final VtbToolSpec spec;
        private final VtbEffectClass effectiveClass;

        RegisteredTool(String providerPackage, VtbToolSpec spec, VtbEffectClass effectiveClass) {
            this.providerPackage = providerPackage;
            this.spec = spec;
            this.effectiveClass = effectiveClass;
        }

        public String providerPackage() {
            return providerPackage;
        }

        public VtbToolSpec spec() {
            return spec;
        }

        public String toolId() {
            return spec.toolId();
        }

        /** {@code max(declared, OS floor)}. */
        public VtbEffectClass effectiveClass() {
            return effectiveClass;
        }

        /** True when the declaration was raised by the OS floor. */
        public boolean upgraded() {
            return effectiveClass != spec.declaredEffectClass();
        }

        /** Oracle verification is mandatory for anything that changes state. */
        public boolean oracleRequired() {
            return spec.oracleRequired() || effectiveClass != VtbEffectClass.READ;
        }
    }

    private final VtbEffectFloor floor;
    private final VtbAudit audit;
    private final Map<String, VtbProviderManifest> providers = new LinkedHashMap<>();
    private final Map<String, RegisteredTool> tools = new LinkedHashMap<>();

    public VtbRegistry(VtbAudit audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
        this.floor = new VtbEffectFloor(audit);
    }

    /** Registers or updates a provider. Never throws on bad input; refusals are audited. */
    public synchronized Result register(VtbProviderManifest manifest) {
        if (manifest == null) {
            return reject(null, Status.INVALID_MANIFEST, "null_manifest");
        }
        String problem = manifest.validate();
        if (problem != null) {
            return reject(manifest.packageName(), Status.INVALID_MANIFEST, problem);
        }
        String pkg = manifest.packageName();
        VtbProviderManifest existing = providers.get(pkg);
        if (existing != null
                && !existing.signerCertSha256().equals(manifest.signerCertSha256())) {
            return reject(pkg, Status.SIGNER_CHANGED, "signer_changed");
        }
        for (VtbToolSpec t : manifest.tools()) {
            RegisteredTool owner = tools.get(t.toolId());
            if (owner != null && !owner.providerPackage().equals(pkg)) {
                return reject(pkg, Status.TOOL_ID_TAKEN, "tool_id_taken:" + t.toolId());
            }
        }
        removeToolsOf(pkg);
        for (VtbToolSpec t : manifest.tools()) {
            VtbEffectClass effective = floor.effectiveClass(pkg, t.toolId(),
                    t.declaredEffectClass());
            tools.put(t.toolId(), new RegisteredTool(pkg, t, effective));
        }
        providers.put(pkg, manifest);
        Status s = existing == null ? Status.REGISTERED : Status.UPDATED;
        audit.record(VtbAudit.PROVIDER_REGISTERED, VtbAudit.fields(
                "provider", pkg, "tools", Integer.toString(manifest.tools().size()),
                "status", s.name()));
        return new Result(s, null);
    }

    /** Same as {@link #register}; the name used by the package-added broadcast path. */
    public Result install(VtbProviderManifest manifest) {
        return register(manifest);
    }

    /** Removes a provider and all its tools. Returns false if it was not registered. */
    public synchronized boolean unregister(String packageName) {
        if (packageName == null || providers.remove(packageName) == null) {
            return false;
        }
        removeToolsOf(packageName);
        audit.record(VtbAudit.PROVIDER_UNREGISTERED, VtbAudit.fields("provider", packageName));
        return true;
    }

    /** Registered provider manifests in registration order. */
    public synchronized List<VtbProviderManifest> providers() {
        return Collections.unmodifiableList(new ArrayList<>(providers.values()));
    }

    /** Every registered tool. */
    public synchronized List<RegisteredTool> tools() {
        return Collections.unmodifiableList(new ArrayList<>(tools.values()));
    }

    public synchronized boolean isRegistered(String packageName) {
        return packageName != null && providers.containsKey(packageName);
    }

    /** The registered tool with this id, or null. */
    public synchronized RegisteredTool lookupTool(String toolId) {
        return toolId == null ? null : tools.get(toolId);
    }

    /** Signer digest pinned at registration, or null. */
    public synchronized String pinnedCertFor(String packageName) {
        VtbProviderManifest m = packageName == null ? null : providers.get(packageName);
        return m == null ? null : m.signerCertSha256();
    }

    private void removeToolsOf(String pkg) {
        tools.values().removeIf(t -> t.providerPackage().equals(pkg));
    }

    private Result reject(String pkg, Status status, String reason) {
        audit.record(VtbAudit.PROVIDER_REJECTED, VtbAudit.fields(
                "provider", pkg, "status", status.name(), "reason", reason));
        return new Result(status, reason);
    }
}
