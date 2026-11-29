package com.vos.vtb;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * Checks a Binder caller against a pinned identity (TARGET-PLAN §3.4, M5-VTB-03 #209). It fails
 * closed: an unknown UID, a different package, a foreign signing certificate, a missing
 * {@code signature|privileged} {@link VtbContract#PERMISSION_BIND_PROVIDER} grant, or any
 * exception from the resolver is refused and audited as {@link VtbAudit#AUTH_REFUSED}.
 *
 * <p>Two pinning sources: {@link #forRegistry} checks a provider against what the registry
 * pinned at install; {@link #forOsAgent} is the provider-side SDK check that the caller really
 * is the VOS actuator (the squatting defence from §3.4).
 */
public final class VtbBinderAuth {
    /** Outcome of a check. */
    public enum Status {
        OK,
        UNKNOWN_CALLER,
        PACKAGE_MISMATCH,
        NOT_REGISTERED,
        FOREIGN_SIGNATURE,
        PERMISSION_MISSING
    }

    /** Pinned cert lookup by package; returns null when nothing is pinned. */
    public interface PinSource {
        String pinnedCertFor(String packageName);
    }

    private final PinSource pins;
    private final VtbCallerIdentity.Resolver resolver;
    private final boolean requireBindPermission;
    private final VtbAudit audit;

    private VtbBinderAuth(PinSource pins, VtbCallerIdentity.Resolver resolver,
            boolean requireBindPermission, VtbAudit audit) {
        this.pins = Objects.requireNonNull(pins, "pins");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.requireBindPermission = requireBindPermission;
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Actuator side: the peer must be a registered provider whose signer matches the pinned
     * digest. Providers do not hold the bind permission (they require it), so it is not checked.
     */
    public static VtbBinderAuth forRegistry(VtbRegistry registry,
            VtbCallerIdentity.Resolver resolver, VtbAudit audit) {
        Objects.requireNonNull(registry, "registry");
        return new VtbBinderAuth(registry::pinnedCertFor, resolver, false, audit);
    }

    /**
     * Provider side: the caller must be the given OS agent package, signed with the given
     * digest, and hold {@code BIND_VTB_PROVIDER}.
     */
    public static VtbBinderAuth forOsAgent(String agentPackage, String agentCertSha256,
            VtbCallerIdentity.Resolver resolver, VtbAudit audit) {
        String pinnedPackage = Objects.requireNonNull(agentPackage, "agentPackage");
        String pinnedCert = VtbProviderManifest.normalizeCert(agentCertSha256);
        if (pinnedCert == null || !VtbProviderManifest.CERT_SHA256.matcher(pinnedCert).matches()) {
            throw new IllegalArgumentException("invalid agent cert digest");
        }
        return new VtbBinderAuth(p -> pinnedPackage.equals(p) ? pinnedCert : null, resolver,
                true, audit);
    }

    /** Checks the caller UID claims to be {@code expectedPackage}. */
    public Status authorize(int callingUid, String expectedPackage) {
        Status s;
        VtbCallerIdentity id = null;
        try {
            id = resolver.resolve(callingUid);
            s = check(id, expectedPackage);
        } catch (RuntimeException e) {
            s = Status.UNKNOWN_CALLER;
        }
        audit.record(s == Status.OK ? VtbAudit.AUTH_OK : VtbAudit.AUTH_REFUSED, VtbAudit.fields(
                "uid", Integer.toString(callingUid),
                "expected", expectedPackage,
                "actual", id == null ? "" : id.packageName(),
                "status", s.name()));
        return s;
    }

    private Status check(VtbCallerIdentity id, String expectedPackage) {
        if (id == null || id.packageName() == null || expectedPackage == null) {
            return Status.UNKNOWN_CALLER;
        }
        if (!id.packageName().equals(expectedPackage)) {
            return Status.PACKAGE_MISMATCH;
        }
        String pinned = pins.pinnedCertFor(expectedPackage);
        if (pinned == null) {
            return Status.NOT_REGISTERED;
        }
        if (id.certSha256() == null || !constantTimeEquals(pinned, id.certSha256())) {
            return Status.FOREIGN_SIGNATURE;
        }
        if (requireBindPermission && !id.bindPermissionGranted()) {
            return Status.PERMISSION_MISSING;
        }
        return Status.OK;
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII),
                b.getBytes(StandardCharsets.US_ASCII));
    }
}
