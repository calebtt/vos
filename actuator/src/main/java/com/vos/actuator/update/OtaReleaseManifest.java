package com.vos.actuator.update;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One signed VOS OTA release on the VOS update channel (M4-IMG-03 #181, M4-IMG-04 #182, decision
 * 41).
 *
 * @param versionCode monotonic VOS build number; strictly increasing across releases
 * @param vosVersion human-readable VOS version string
 * @param upstreamGrapheneVersion the upstream GrapheneOS build this release is rebased on
 * @param upstreamPublishedAtMs when that upstream build was published (epoch ms)
 * @param vosBuiltAtMs when this VOS build was produced (epoch ms), not before upstream
 * @param sha256Hex 64-char lowercase hex digest of the OTA payload
 * @param signerKeyId identifier of the release key that signed this OTA
 * @param securityPatchLevel Android security patch level, {@code YYYY-MM-DD}
 * @param minNoWipeRollbackFromVersionCode oldest versionCode this release's data can roll back to
 *     without a wipe (e.g. a data-format migration raises it to this release's own versionCode)
 */
public record OtaReleaseManifest(
        long versionCode,
        String vosVersion,
        String upstreamGrapheneVersion,
        long upstreamPublishedAtMs,
        long vosBuiltAtMs,
        String sha256Hex,
        String signerKeyId,
        String securityPatchLevel,
        long minNoWipeRollbackFromVersionCode) {

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SPL = Pattern.compile("\\d{4}-(0[1-9]|1[0-2])-(0[1-9]|[12]\\d|3[01])");

    public OtaReleaseManifest {
        if (versionCode <= 0) {
            throw new IllegalArgumentException("versionCode must be positive");
        }
        vosVersion = requireNonBlank(vosVersion, "vosVersion");
        upstreamGrapheneVersion = requireNonBlank(upstreamGrapheneVersion, "upstreamGrapheneVersion");
        if (upstreamPublishedAtMs <= 0 || vosBuiltAtMs <= 0) {
            throw new IllegalArgumentException("timestamps must be positive epoch ms");
        }
        if (vosBuiltAtMs < upstreamPublishedAtMs) {
            throw new IllegalArgumentException("vosBuiltAtMs must not precede upstreamPublishedAtMs");
        }
        Objects.requireNonNull(sha256Hex, "sha256Hex");
        if (!SHA256.matcher(sha256Hex).matches()) {
            throw new IllegalArgumentException("sha256Hex must be 64 lowercase hex chars");
        }
        signerKeyId = requireNonBlank(signerKeyId, "signerKeyId");
        Objects.requireNonNull(securityPatchLevel, "securityPatchLevel");
        if (!SPL.matcher(securityPatchLevel).matches()) {
            throw new IllegalArgumentException("securityPatchLevel must be YYYY-MM-DD");
        }
        if (minNoWipeRollbackFromVersionCode < 0 || minNoWipeRollbackFromVersionCode > versionCode) {
            throw new IllegalArgumentException(
                    "minNoWipeRollbackFromVersionCode must be in [0, versionCode]");
        }
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim();
    }
}
