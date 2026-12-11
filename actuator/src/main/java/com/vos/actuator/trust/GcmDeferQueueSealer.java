package com.vos.actuator.trust;

import com.vos.actuator.vault.VaultSealer;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Objects;

/**
 * Adapts a {@link VaultSealer} (in production, {@code AesGcmVaultSealer} backed by Android
 * Keystore / StrongBox) to {@link DeferQueue.Sealer} with fixed GCM associated data.
 *
 * <p>Converts both {@link GeneralSecurityException} and {@link RuntimeException} (such as
 * {@link java.security.ProviderException}, Keystore runtime wrappers, or key-supplier
 * {@link IllegalStateException}) into {@link IOException} with a generic message so
 * {@link DeferQueue} fails closed instead of crashing startup or main-thread operations. Never
 * catches {@link Error}.
 */
public final class GcmDeferQueueSealer implements DeferQueue.Sealer {
    private final VaultSealer delegate;
    private final byte[] aad;

    public GcmDeferQueueSealer(VaultSealer delegate, byte[] aad) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.aad = Objects.requireNonNull(aad, "aad").clone();
    }

    @Override
    public byte[] seal(byte[] plaintext) throws IOException {
        try {
            byte[] sealed = delegate.seal(plaintext, aad.clone());
            if (sealed == null) {
                throw new IOException("defer queue seal failed");
            }
            return sealed;
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("defer queue seal failed", e);
        }
    }

    @Override
    public byte[] unseal(byte[] ciphertext) throws IOException {
        try {
            byte[] plain = delegate.open(ciphertext, aad.clone());
            if (plain == null) {
                throw new IOException("defer queue unseal failed");
            }
            return plain;
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("defer queue unseal failed", e);
        }
    }
}
