package com.vos.actuator.memory;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The device {@link Sealer}: AES-256-GCM under a non-exportable Android Keystore key owned by the
 * actuator UID. The file is {@code iv (12 bytes) || ciphertext+tag}; a flipped byte fails the GCM
 * tag and {@link #open} throws, so OwnerMemory fails closed. The key never leaves the Keystore and
 * is not a cloud credential (decision 19's "no keys in the actuator" is about vendor API keys).
 *
 * <p>JVM tests exercise {@link #seal} and {@link #open} directly via the package-private
 * {@link KeyProvider} constructor (Android Keystore itself is not on the JVM classpath; broader
 * {@link OwnerMemory} JVM tests use {@link Sealer#PASSTHROUGH}).
 */
public final class KeystoreSealer implements Sealer {
    private static final String STORE = "AndroidKeyStore";
    private static final String TRANSFORM = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    interface KeyProvider {
        SecretKey get() throws GeneralSecurityException, IOException;
    }

    private final KeyProvider keyProvider;

    public KeystoreSealer(String alias) {
        String nonNullAlias = Objects.requireNonNull(alias, "alias");
        this.keyProvider = () -> keystoreKey(nonNullAlias);
    }

    KeystoreSealer(KeyProvider keyProvider) {
        this.keyProvider = Objects.requireNonNull(keyProvider, "keyProvider");
    }

    @Override
    public byte[] seal(byte[] plain) throws IOException {
        try {
            SecretKey secretKey = keyProvider.get();
            if (secretKey == null) {
                throw new IOException("memory seal failed");
            }
            Cipher c = Cipher.getInstance(TRANSFORM);
            c.init(Cipher.ENCRYPT_MODE, secretKey); // the Keystore picks a fresh random IV
            byte[] iv = c.getIV();
            if (iv == null || iv.length != IV_BYTES) {
                throw new IOException("unexpected IV length");
            }
            byte[] body = c.doFinal(plain);
            byte[] out = Arrays.copyOf(iv, IV_BYTES + body.length);
            System.arraycopy(body, 0, out, IV_BYTES, body.length);
            return out;
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("memory seal failed", e);
        }
    }

    @Override
    public byte[] open(byte[] sealed) throws IOException {
        if (sealed == null || sealed.length <= IV_BYTES) {
            throw new IOException("sealed store too short");
        }
        try {
            SecretKey secretKey = keyProvider.get();
            if (secretKey == null) {
                throw new IOException("memory open failed");
            }
            Cipher c = Cipher.getInstance(TRANSFORM);
            c.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES));
            return c.doFinal(sealed, IV_BYTES, sealed.length - IV_BYTES);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("memory open failed", e);
        }
    }

    private static SecretKey keystoreKey(String alias) throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance(STORE);
        ks.load(null);
        KeyStore.Entry entry = ks.getEntry(alias, null);
        if (entry instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
        gen.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build());
        return gen.generateKey();
    }
}
