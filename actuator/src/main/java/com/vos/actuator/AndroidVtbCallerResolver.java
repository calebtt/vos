package com.vos.actuator;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import com.vos.vtb.VtbCallerIdentity;
import com.vos.vtb.VtbContract;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

/**
 * {@link VtbCallerIdentity.Resolver} on {@link PackageManager} (M5-VTB-02 Binder auth). A calling UID
 * resolves only when it maps to exactly one package with exactly one APK signer; the certificate digest is
 * the lowercase hex SHA-256 of that signer, hashed the same way as {@code AndroidGuardPlatform.ownCertSha256}.
 * Anything else (unknown UID, shared UID, multiple or rotated signers, lookup failure) returns null, which
 * {@code VtbBinderAuth} treats as an unknown caller.
 *
 * <p>No extra permission: {@code getPackagesForUid}, {@code getPackageInfo} and {@code checkPermission} are
 * unprivileged, and an app that binds to the actuator is visible to it under package visibility rules.
 */
final class AndroidVtbCallerResolver implements VtbCallerIdentity.Resolver {
    /** The PackageManager reads, behind a seam so the resolution rules stay pure-JVM testable. */
    interface Lookup {
        String[] packagesForUid(int uid);

        /** The DER bytes of each APK contents signer, or null if the package has multiple signers or none. */
        byte[][] apkSigners(String packageName) throws Exception;

        boolean bindPermissionGranted(String packageName);
    }

    private final Lookup lookup;

    AndroidVtbCallerResolver(Lookup lookup) {
        this.lookup = Objects.requireNonNull(lookup, "lookup");
    }

    static AndroidVtbCallerResolver forPackageManager(PackageManager pm) {
        Objects.requireNonNull(pm, "pm");
        return new AndroidVtbCallerResolver(new Lookup() {
            @Override
            public String[] packagesForUid(int uid) {
                return pm.getPackagesForUid(uid);
            }

            @Override
            public byte[][] apkSigners(String packageName) throws Exception {
                PackageInfo pi = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES);
                SigningInfo si = pi == null ? null : pi.signingInfo;
                if (si == null || si.hasMultipleSigners()) {
                    return null;
                }
                Signature[] signers = si.getApkContentsSigners();
                if (signers == null) {
                    return null;
                }
                byte[][] out = new byte[signers.length][];
                for (int i = 0; i < signers.length; i++) {
                    out[i] = signers[i] == null ? null : signers[i].toByteArray();
                }
                return out;
            }

            @Override
            public boolean bindPermissionGranted(String packageName) {
                return pm.checkPermission(VtbContract.PERMISSION_BIND_PROVIDER, packageName)
                        == PackageManager.PERMISSION_GRANTED;
            }
        });
    }

    @Override
    public VtbCallerIdentity resolve(int callingUid) {
        return resolveWith(callingUid, lookup);
    }

    /** The resolution rules: exactly one package, exactly one signer, any failure is null. */
    static VtbCallerIdentity resolveWith(int callingUid, Lookup lookup) {
        if (lookup == null || callingUid < 0) {
            return null;
        }
        try {
            String packageName = singlePackage(lookup.packagesForUid(callingUid));
            if (packageName == null) {
                return null;
            }
            String cert = certSha256Hex(lookup.apkSigners(packageName));
            if (cert == null) {
                return null;
            }
            return new VtbCallerIdentity(callingUid, packageName, cert,
                    lookup.bindPermissionGranted(packageName));
        } catch (Exception e) {
            return null;
        }
    }

    /** The UID's only package, or null if it has none or shares the UID with other packages. */
    static String singlePackage(String[] packages) {
        if (packages == null || packages.length != 1) {
            return null;
        }
        String p = packages[0];
        return p == null || p.trim().isEmpty() ? null : p;
    }

    /** Lowercase hex SHA-256 of the single signer, or null unless there is exactly one non-empty signer. */
    static String certSha256Hex(byte[][] signers) {
        if (signers == null || signers.length != 1 || signers[0] == null || signers[0].length == 0) {
            return null;
        }
        try {
            return toHex(MessageDigest.getInstance("SHA-256").digest(signers[0]));
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }

    static String toHex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(digits[(b >> 4) & 0xf]).append(digits[b & 0xf]);
        }
        return sb.toString();
    }
}
