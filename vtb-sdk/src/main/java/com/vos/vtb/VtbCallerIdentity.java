package com.vos.vtb;

/**
 * What the platform says about a Binder caller UID: its package, signing certificate digest and
 * whether it holds {@link VtbContract#PERMISSION_BIND_PROVIDER}. On a device this comes from
 * {@code PackageManager} via {@link Resolver}; tests build it directly.
 */
public final class VtbCallerIdentity {
    private final int uid;
    private final String packageName;
    private final String certSha256;
    private final boolean bindPermissionGranted;

    public VtbCallerIdentity(int uid, String packageName, String certSha256,
            boolean bindPermissionGranted) {
        this.uid = uid;
        this.packageName = packageName;
        this.certSha256 = VtbProviderManifest.normalizeCert(certSha256);
        this.bindPermissionGranted = bindPermissionGranted;
    }

    public int uid() {
        return uid;
    }

    public String packageName() {
        return packageName;
    }

    public String certSha256() {
        return certSha256;
    }

    public boolean bindPermissionGranted() {
        return bindPermissionGranted;
    }

    /** UID → identity seam. Returns null when the UID is unknown. */
    public interface Resolver {
        VtbCallerIdentity resolve(int callingUid);
    }
}
