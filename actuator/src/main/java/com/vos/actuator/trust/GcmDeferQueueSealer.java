package com.vos.actuator.trust;

import com.vos.actuator.vault.VaultSealer;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStoreException;
import java.util.Objects;
import javax.crypto.AEADBadTagException;
import javax.crypto.BadPaddingException;
import javax.crypto.IllegalBlockSizeException;

/**
 * Adapts a {@link VaultSealer} (in production, {@code AesGcmVaultSealer} backed by Android
 * Keystore / StrongBox) to {@link DeferQueue.Sealer} with fixed GCM associated data.
 *
 * <p>Distinguishes transient Keystore / provider unavailability ({@link RuntimeException} such as
 * {@link java.security.ProviderException}, Keystore runtime wrappers, or key-supplier
 * {@link IllegalStateException}, whether thrown directly or wrapped as the cause of a
 * {@link GeneralSecurityException}) from authentication/format failures
 * ({@link AEADBadTagException}, truncated/unknown wire format): unavailability throws
 * {@link DeferQueue.SealerUnavailableException} so {@link DeferQueue} keeps the sealed file
 * untouched and retries on later operations, while auth/format failures throw plain
 * {@link IOException}. Never catches {@link Error}, and all exception messages remain generic
 * without plaintext, ciphertext, or key material.
 */
public final class GcmDeferQueueSealer implements DeferQueue.Sealer {
    private static final int MAX_CAUSE_DEPTH = 16;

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
                throw new DeferQueue.SealerUnavailableException("defer queue seal failed");
            }
            return sealed;
        } catch (RuntimeException e) {
            throw new DeferQueue.SealerUnavailableException("defer queue seal failed", e);
        } catch (GeneralSecurityException e) {
            if (isUnavailableCause(e)) {
                throw new DeferQueue.SealerUnavailableException("defer queue seal failed", e);
            }
            throw new IOException("defer queue seal failed", e);
        }
    }

    @Override
    public byte[] unseal(byte[] ciphertext) throws IOException {
        try {
            byte[] plain = delegate.open(ciphertext, aad.clone());
            if (plain == null) {
                throw new DeferQueue.SealerUnavailableException("defer queue unseal failed");
            }
            return plain;
        } catch (RuntimeException e) {
            throw new DeferQueue.SealerUnavailableException("defer queue unseal failed", e);
        } catch (GeneralSecurityException e) {
            if (isUnavailableCause(e)) {
                throw new DeferQueue.SealerUnavailableException("defer queue unseal failed", e);
            }
            throw new IOException("defer queue unseal failed", e);
        }
    }

    private static boolean isUnavailableCause(GeneralSecurityException e) {
        if (e instanceof AEADBadTagException
                || e instanceof BadPaddingException
                || e instanceof IllegalBlockSizeException) {
            return false;
        }
        if (e instanceof KeyStoreException) {
            return true;
        }
        Throwable cur = e.getCause();
        for (int depth = 0; cur != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (cur instanceof RuntimeException || cur instanceof KeyStoreException) {
                return true;
            }
            Throwable next = cur.getCause();
            if (next == cur) {
                break;
            }
            cur = next;
        }
        return false;
    }
}
