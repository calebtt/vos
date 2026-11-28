package com.vos.actuator.vault;

import java.security.GeneralSecurityException;

/**
 * Authenticated encryption seam for {@link OwnerVault}. Production uses {@link AesGcmVaultSealer}
 * backed by an Android Keystore key ({@link ActuatorKeystoreKeys}); JVM tests supply an in-memory
 * AES-256 key.
 */
public interface VaultSealer {
    byte[] seal(byte[] plain, byte[] aad) throws GeneralSecurityException;

    byte[] open(byte[] sealed, byte[] aad) throws GeneralSecurityException;
}
