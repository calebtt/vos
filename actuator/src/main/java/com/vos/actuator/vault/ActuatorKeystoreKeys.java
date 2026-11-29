package com.vos.actuator.vault;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.security.keystore.StrongBoxUnavailableException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/**
 * Non-exportable AES-256-GCM wrapping key in Android Keystore for {@link OwnerVault}. Lives inside
 * {@code com.vos.actuator} (no network) and prefers StrongBox where available. Not bound to an
 * unlocked-device-only Keystore flag so headset-presence turns on a locked phone can still check
 * metadata; actual secret release is gated by {@link OwnerVault#resolveForFill}.
 */
public final class ActuatorKeystoreKeys {
    private static final String STORE = "AndroidKeyStore";
    static final String VAULT_KEY_ALIAS = "vos.actuator.owner_vault.v1";

    private ActuatorKeystoreKeys() {
    }

    public static SecretKey vaultWrapper() {
        try {
            KeyStore ks = KeyStore.getInstance(STORE);
            ks.load(null);
            if (ks.containsAlias(VAULT_KEY_ALIAS)) {
                return (SecretKey) ks.getKey(VAULT_KEY_ALIAS, null);
            }
            try {
                return generate(true);
            } catch (StrongBoxUnavailableException e) {
                return generate(false);
            }
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("cannot load actuator vault keystore key", e);
        }
    }

    private static SecretKey generate(boolean strongBox) throws GeneralSecurityException {
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                VAULT_KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .setIsStrongBoxBacked(strongBox)
                .build();
        gen.init(spec);
        return gen.generateKey();
    }
}
