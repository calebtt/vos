package com.vos.vtb;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A provider's identity plus its tools (TARGET-PLAN §3.4 Discovery). The signer digest is pinned
 * at registration and every later Binder call is checked against it ({@link VtbBinderAuth}).
 * Construction only checks shape; {@link #validate()} returns the first policy problem, so the
 * registry can audit a refusal instead of throwing.
 */
public final class VtbProviderManifest {
    /** Android package name grammar (at least two segments). */
    public static final Pattern PACKAGE = Pattern.compile(
            "[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+");
    /** SHA-256 of the signing certificate, 64 lower-case hex characters. */
    public static final Pattern CERT_SHA256 = Pattern.compile("[0-9a-f]{64}");
    /** Upper bound on tools per provider. */
    public static final int MAX_TOOLS = 64;

    private final String packageName;
    private final String signerCertSha256;
    private final String declaredPermission;
    private final List<VtbToolSpec> tools;

    public VtbProviderManifest(String packageName, String signerCertSha256,
            String declaredPermission, List<VtbToolSpec> tools) {
        this.packageName = packageName;
        this.signerCertSha256 = signerCertSha256;
        this.declaredPermission = declaredPermission;
        this.tools = tools == null ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(tools));
    }

    public String packageName() {
        return packageName;
    }

    public String signerCertSha256() {
        return signerCertSha256;
    }

    public String declaredPermission() {
        return declaredPermission;
    }

    public List<VtbToolSpec> tools() {
        return tools;
    }

    /** Null when the manifest is acceptable, else a short machine-readable reason. */
    public String validate() {
        if (packageName == null || !PACKAGE.matcher(packageName).matches()) {
            return "invalid_package";
        }
        if (signerCertSha256 == null || !CERT_SHA256.matcher(signerCertSha256).matches()) {
            return "invalid_cert";
        }
        if (!VtbContract.PERMISSION_BIND_PROVIDER.equals(declaredPermission)) {
            return "wrong_permission";
        }
        if (tools.isEmpty()) {
            return "no_tools";
        }
        if (tools.size() > MAX_TOOLS) {
            return "too_many_tools";
        }
        Set<String> seen = new HashSet<>();
        for (VtbToolSpec t : tools) {
            if (t == null) {
                return "null_tool";
            }
            if (!seen.add(t.toolId())) {
                return "duplicate_tool_in_manifest";
            }
        }
        return null;
    }

    /** Normalizes a hex digest for comparison (lower case, colons removed); null stays null. */
    public static String normalizeCert(String cert) {
        return cert == null ? null : cert.replace(":", "").trim().toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return "VtbProviderManifest{" + packageName + ", tools=" + tools.size() + "}";
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof VtbProviderManifest)) {
            return false;
        }
        VtbProviderManifest m = (VtbProviderManifest) o;
        return Objects.equals(packageName, m.packageName)
                && Objects.equals(signerCertSha256, m.signerCertSha256);
    }

    @Override
    public int hashCode() {
        return Objects.hash(packageName, signerCertSha256);
    }
}
