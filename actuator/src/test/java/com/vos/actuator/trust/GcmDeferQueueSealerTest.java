package com.vos.actuator.trust;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.vault.AesGcmVaultSealer;
import com.vos.actuator.vault.VaultSealer;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.ProviderException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * JVM unit tests for {@link GcmDeferQueueSealer} and {@link DeferQueue} fail-closed behavior when
 * Android Keystore / StrongBox errors surface as checked or unchecked exceptions (#443).
 */
public class GcmDeferQueueSealerTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private static final byte[] AAD = "vos.defer_queue.v1".getBytes(StandardCharsets.UTF_8);

    private static SecretKey freshAesKey() throws Exception {
        KeyGenerator kg = KeyGenerator.getInstance("AES");
        kg.init(256);
        return kg.generateKey();
    }

    @Test
    public void roundTripsPlaintextAndRejectsWrongAadOrTamper() throws Exception {
        SecretKey key = freshAesKey();
        AesGcmVaultSealer gcm = new AesGcmVaultSealer(() -> key);
        GcmDeferQueueSealer sealer = new GcmDeferQueueSealer(gcm, AAD);
        byte[] plain = "{\"items\":[\"sensitive-body\"]}".getBytes(StandardCharsets.UTF_8);

        byte[] sealed = sealer.seal(plain);
        assertFalse(new String(sealed, StandardCharsets.ISO_8859_1).contains("sensitive-body"));
        assertArrayEquals(plain, sealer.unseal(sealed));

        // Different AAD must fail with a generic IOException message.
        GcmDeferQueueSealer wrongAad = new GcmDeferQueueSealer(
                gcm, "vos.other.v1".getBytes(StandardCharsets.UTF_8));
        IOException aadEx = assertThrows(IOException.class, () -> wrongAad.unseal(sealed));
        assertEquals("defer queue unseal failed", aadEx.getMessage());

        // Flipped ciphertext byte fails with IOException.
        byte[] tampered = sealed.clone();
        tampered[tampered.length - 1] ^= 0x01;
        IOException tamperEx = assertThrows(IOException.class, () -> sealer.unseal(tampered));
        assertEquals("defer queue unseal failed", tamperEx.getMessage());
    }

    @Test
    public void convertsProviderExceptionIllegalStateExceptionAndGeneralSecurityExceptionToIoException() {
        byte[] plain = "secret-plaintext-marker".getBytes(StandardCharsets.UTF_8);
        byte[] dummySealed = new byte[48];
        dummySealed[0] = 1;
        dummySealed[1] = 12;

        // 1) ProviderException-like RuntimeException from a VaultSealer delegate.
        VaultSealer providerThrowing = new VaultSealer() {
            @Override public byte[] seal(byte[] p, byte[] a) {
                throw new ProviderException("keystore strongbox detail");
            }
            @Override public byte[] open(byte[] s, byte[] a) {
                throw new ProviderException("keystore strongbox detail");
            }
        };
        GcmDeferQueueSealer providerSealer = new GcmDeferQueueSealer(providerThrowing, AAD);
        IOException sealProv = assertThrows(IOException.class, () -> providerSealer.seal(plain));
        IOException openProv = assertThrows(IOException.class, () -> providerSealer.unseal(dummySealed));
        assertEquals("defer queue seal failed", sealProv.getMessage());
        assertEquals("defer queue unseal failed", openProv.getMessage());
        assertFalse(sealProv.getMessage().contains("strongbox"));
        assertFalse(sealProv.getMessage().contains("secret-plaintext-marker"));

        // 2) IllegalStateException from the key Supplier (matching ActuatorKeystoreKeys::vaultWrapper).
        GcmDeferQueueSealer illegalStateSealer = new GcmDeferQueueSealer(
                new AesGcmVaultSealer(() -> {
                    throw new IllegalStateException("cannot load actuator vault keystore key");
                }),
                AAD);
        IOException sealIse = assertThrows(IOException.class, () -> illegalStateSealer.seal(plain));
        IOException openIse = assertThrows(IOException.class, () -> illegalStateSealer.unseal(dummySealed));
        assertEquals("defer queue seal failed", sealIse.getMessage());
        assertEquals("defer queue unseal failed", openIse.getMessage());

        // 3) Checked GeneralSecurityException from a VaultSealer delegate.
        VaultSealer gseThrowing = new VaultSealer() {
            @Override public byte[] seal(byte[] p, byte[] a) throws GeneralSecurityException {
                throw new GeneralSecurityException("cipher failed");
            }
            @Override public byte[] open(byte[] s, byte[] a) throws GeneralSecurityException {
                throw new GeneralSecurityException("tag mismatch");
            }
        };
        GcmDeferQueueSealer gseSealer = new GcmDeferQueueSealer(gseThrowing, AAD);
        IOException sealGse = assertThrows(IOException.class, () -> gseSealer.seal(plain));
        IOException openGse = assertThrows(IOException.class, () -> gseSealer.unseal(dummySealed));
        assertEquals("defer queue seal failed", sealGse.getMessage());
        assertEquals("defer queue unseal failed", openGse.getMessage());

        // 4) Null return from delegate fails closed with IOException.
        VaultSealer nullReturning = new VaultSealer() {
            @Override public byte[] seal(byte[] p, byte[] a) { return null; }
            @Override public byte[] open(byte[] s, byte[] a) { return null; }
        };
        GcmDeferQueueSealer nullSealer = new GcmDeferQueueSealer(nullReturning, AAD);
        assertThrows(IOException.class, () -> nullSealer.seal(plain));
        assertThrows(IOException.class, () -> nullSealer.unseal(dummySealed));
    }

    @Test
    public void doesNotSwallowError() {
        byte[] plain = "payload".getBytes(StandardCharsets.UTF_8);
        byte[] dummySealed = new byte[48];
        dummySealed[0] = 1;
        dummySealed[1] = 12;

        VaultSealer errorDelegate = new VaultSealer() {
            @Override public byte[] seal(byte[] p, byte[] a) {
                throw new AssertionError("fatal seal error");
            }
            @Override public byte[] open(byte[] s, byte[] a) {
                throw new AssertionError("fatal open error");
            }
        };
        GcmDeferQueueSealer sealer = new GcmDeferQueueSealer(errorDelegate, AAD);
        assertThrows(AssertionError.class, () -> sealer.seal(plain));
        assertThrows(AssertionError.class, () -> sealer.unseal(dummySealed));

        GcmDeferQueueSealer keyErrorSealer = new GcmDeferQueueSealer(
                new AesGcmVaultSealer(() -> {
                    throw new AssertionError("fatal keystore error");
                }),
                AAD);
        assertThrows(AssertionError.class, () -> keyErrorSealer.seal(plain));
        assertThrows(AssertionError.class, () -> keyErrorSealer.unseal(dummySealed));
    }

    @Test
    public void deferQueueFailsClosedOnLoadAndEnqueueWhenKeystoreThrowsRuntimeException()
            throws Exception {
        File queueFile = new File(tmp.newFolder("trust"), "defer_queue.enc");
        // Write valid-header ciphertext bytes so AesGcmVaultSealer reaches the throwing key supplier.
        byte[] existingCiphertext = new byte[64];
        existingCiphertext[0] = 1;
        existingCiphertext[1] = 12;
        Files.write(queueFile.toPath(), existingCiphertext);

        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        GcmDeferQueueSealer throwingSealer = new GcmDeferQueueSealer(
                new AesGcmVaultSealer(() -> {
                    throw new ProviderException("strongbox hardware failure");
                }),
                AAD);

        // Startup load must not throw: starts empty and records defer.load_failed (class name only).
        DeferQueue queue = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-42", throwingSealer);
        assertEquals(0, queue.size());
        assertTrue(queue.raiseForOwnerTurn().isEmpty());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_failed".equals(m.get("event")) && "IOException".equals(m.get("error"))));

        // Enqueue must fail closed with PERSIST_FAILED, fire defer.persist_failed, and never claim success.
        audits.clear();
        CanonicalArgs.FrozenAct act = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Sam").put("body", "never-leak-this-reply"),
                false, false, false, false, true);
        DeferQueue.EnqueueResult result = queue.enqueue(act, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.PERSIST_FAILED, result.status());
        assertNull(result.item());
        assertEquals(0, queue.size());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.persist_failed".equals(m.get("event")) && "IOException".equals(m.get("error"))));
        assertFalse(audits.stream().anyMatch(m -> "defer.enqueued".equals(m.get("event"))));
        assertFalse(audits.toString().contains("never-leak-this-reply"));
        assertFalse(audits.toString().contains("strongbox hardware failure"));
    }
}
