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
import java.nio.file.NoSuchFileException;
import java.security.GeneralSecurityException;
import java.security.ProviderException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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

        // Different AAD must fail with a generic plain IOException (not SealerUnavailableException).
        GcmDeferQueueSealer wrongAad = new GcmDeferQueueSealer(
                gcm, "vos.other.v1".getBytes(StandardCharsets.UTF_8));
        IOException aadEx = assertThrows(IOException.class, () -> wrongAad.unseal(sealed));
        assertEquals("defer queue unseal failed", aadEx.getMessage());
        assertFalse(aadEx instanceof DeferQueue.SealerUnavailableException);

        // Flipped ciphertext byte fails with plain IOException (auth failure, not unavailable).
        byte[] tampered = sealed.clone();
        tampered[tampered.length - 1] ^= 0x01;
        IOException tamperEx = assertThrows(IOException.class, () -> sealer.unseal(tampered));
        assertEquals("defer queue unseal failed", tamperEx.getMessage());
        assertFalse(tamperEx instanceof DeferQueue.SealerUnavailableException);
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
        IOException sealProv = assertThrows(
                DeferQueue.SealerUnavailableException.class, () -> providerSealer.seal(plain));
        IOException openProv = assertThrows(
                DeferQueue.SealerUnavailableException.class, () -> providerSealer.unseal(dummySealed));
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
        IOException sealIse = assertThrows(
                DeferQueue.SealerUnavailableException.class, () -> illegalStateSealer.seal(plain));
        IOException openIse = assertThrows(
                DeferQueue.SealerUnavailableException.class, () -> illegalStateSealer.unseal(dummySealed));
        assertEquals("defer queue seal failed", sealIse.getMessage());
        assertEquals("defer queue unseal failed", openIse.getMessage());

        // 2b) Null key from AesGcmVaultSealer supplier -> SealerUnavailableException.
        GcmDeferQueueSealer nullKeySealer = new GcmDeferQueueSealer(
                new AesGcmVaultSealer(() -> null), AAD);
        assertThrows(DeferQueue.SealerUnavailableException.class, () -> nullKeySealer.seal(plain));
        assertThrows(DeferQueue.SealerUnavailableException.class, () -> nullKeySealer.unseal(dummySealed));

        // 3) Checked GeneralSecurityException (auth/format, no RuntimeException cause) -> plain IOException.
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
        assertFalse(sealGse instanceof DeferQueue.SealerUnavailableException);
        assertFalse(openGse instanceof DeferQueue.SealerUnavailableException);
        assertEquals("defer queue seal failed", sealGse.getMessage());
        assertEquals("defer queue unseal failed", openGse.getMessage());

        // 4) Null return from delegate fails closed with SealerUnavailableException.
        VaultSealer nullReturning = new VaultSealer() {
            @Override public byte[] seal(byte[] p, byte[] a) { return null; }
            @Override public byte[] open(byte[] s, byte[] a) { return null; }
        };
        GcmDeferQueueSealer nullSealer = new GcmDeferQueueSealer(nullReturning, AAD);
        assertThrows(DeferQueue.SealerUnavailableException.class, () -> nullSealer.seal(plain));
        assertThrows(DeferQueue.SealerUnavailableException.class, () -> nullSealer.unseal(dummySealed));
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

        // Startup load must not throw: marks load pending and records defer.load_failed (class name only).
        DeferQueue queue = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-42", throwingSealer);
        assertTrue(queue.isLoadPending());
        assertEquals(0, queue.size());
        assertTrue(queue.raiseForOwnerTurn().isEmpty());
        assertTrue(queue.isLoadPending());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_failed".equals(m.get("event"))
                        && "SealerUnavailableException".equals(m.get("error"))));

        // Enqueue must fail closed with PERSIST_FAILED, keep existing bytes untouched, and never claim success.
        audits.clear();
        CanonicalArgs.FrozenAct act = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Sam").put("body", "never-leak-this-reply"),
                false, false, false, false, true);
        DeferQueue.EnqueueResult result = queue.enqueue(act, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.PERSIST_FAILED, result.status());
        assertNull(result.item());
        assertTrue(queue.isLoadPending());
        assertEquals(0, queue.size());
        assertArrayEquals(existingCiphertext, Files.readAllBytes(queueFile.toPath()));
        assertTrue(audits.stream().anyMatch(m ->
                "defer.persist_failed".equals(m.get("event"))
                        && "SealerUnavailableException".equals(m.get("error"))));
        assertFalse(audits.stream().anyMatch(m -> "defer.enqueued".equals(m.get("event"))));
        assertFalse(audits.toString().contains("never-leak-this-reply"));
        assertFalse(audits.toString().contains("strongbox hardware failure"));
    }

    @Test
    public void transientKeystoreFailurePreservesSealedFileAndMergesOriginalItemsOnRecovery()
            throws Exception {
        File queueFile = new File(tmp.newFolder("trust-recover"), "defer_queue.enc");
        SecretKey key = freshAesKey();
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = new ArrayList<>();

        // 1) Write a real sealed queue with one deferred item.
        DeferQueue initial = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-99",
                new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD));
        CanonicalArgs.FrozenAct originalAct = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Alex").put("body", "original-secret-reply-body"),
                false, false, false, false, true);
        DeferQueue.EnqueueResult firstRes = initial.enqueue(originalAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, firstRes.status());
        String originalDeferId = firstRes.item().deferId();
        byte[] originalCiphertext = Files.readAllBytes(queueFile.toPath());

        // 2) Reopen while Keystore throws ProviderException; keep failing through reads and enqueue.
        audits.clear();
        AtomicBoolean keyAvailable = new AtomicBoolean(false);
        GcmDeferQueueSealer flakySealer = new GcmDeferQueueSealer(
                new AesGcmVaultSealer(() -> {
                    if (!keyAvailable.get()) {
                        throw new ProviderException("strongbox transiently busy");
                    }
                    return key;
                }),
                AAD);
        DeferQueue reopened = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-99", flakySealer);
        assertTrue(reopened.isLoadPending());
        assertEquals(0, reopened.size());
        assertTrue(reopened.raiseForOwnerTurn().isEmpty());
        assertNull(reopened.peek(originalDeferId));
        assertNull(reopened.consume(originalDeferId));
        assertTrue(reopened.isLoadPending());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_failed".equals(m.get("event"))
                        && "SealerUnavailableException".equals(m.get("error"))));

        // Enqueue while unseal is still failing -> PERSIST_FAILED, file bytes unchanged.
        audits.clear();
        CanonicalArgs.FrozenAct secondAct = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Pat").put("body", "second-secret-send-body"),
                false, false, false, false, true);
        DeferQueue.EnqueueResult failedEnqueue = reopened.enqueue(secondAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.PERSIST_FAILED, failedEnqueue.status());
        assertNull(failedEnqueue.item());
        assertTrue(reopened.isLoadPending());
        assertArrayEquals(originalCiphertext, Files.readAllBytes(queueFile.toPath()));
        assertFalse(new File(queueFile.getParentFile(), queueFile.getName() + ".tmp").exists());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.persist_failed".equals(m.get("event"))
                        && "SealerUnavailableException".equals(m.get("error"))));

        // 3) Keystore recovers and returns the same SecretKey -> enqueue unseals, merges, and persists.
        audits.clear();
        keyAvailable.set(true);
        DeferQueue.EnqueueResult mergedEnqueue = reopened.enqueue(secondAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, mergedEnqueue.status());
        assertFalse(reopened.isLoadPending());
        assertEquals(2, reopened.size());
        List<DeferQueue.DeferredItem> raised = reopened.raiseForOwnerTurn();
        assertEquals(2, raised.size());
        assertTrue(raised.stream().anyMatch(i -> originalDeferId.equals(i.deferId())));
        assertTrue(raised.stream().anyMatch(i -> mergedEnqueue.item().deferId().equals(i.deferId())));
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_recovered".equals(m.get("event")) && Integer.valueOf(1).equals(m.get("count"))));
        assertFalse(audits.toString().contains("original-secret-reply-body"));
        assertFalse(audits.toString().contains("second-secret-send-body"));
        assertFalse(audits.toString().contains("strongbox transiently busy"));

        // 4) Reopen from disk cleanly to verify both items were durably persisted.
        DeferQueue verified = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-99",
                new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD));
        assertFalse(verified.isLoadPending());
        assertEquals(2, verified.size());
        assertTrue(verified.peek(originalDeferId) != null);
        assertTrue(verified.peek(mergedEnqueue.item().deferId()) != null);
    }

    @Test
    public void transientKeystoreFailureRecoversOnReadAndRespectsBootIdTtlAndMaxEntries()
            throws Exception {
        SecretKey key = freshAesKey();
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = new ArrayList<>();

        // A) Read-path recovery (raiseForOwnerTurn + TrustedPath.replayDeferred unavailable message).
        File readFile = new File(tmp.newFolder("trust-read-recover"), "defer_queue.enc");
        DeferQueue seed = new DeferQueue(
                readFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-10",
                new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD));
        CanonicalArgs.FrozenAct act = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Lee").put("body", "reply-body"),
                false, false, false, false, true);
        String deferId = seed.enqueue(act, "absent_presence").item().deferId();

        AtomicBoolean available = new AtomicBoolean(false);
        DeferQueue pendingQueue = new DeferQueue(
                readFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-10",
                new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> {
                    if (!available.get()) {
                        throw new ProviderException("keystore unavailable");
                    }
                    return key;
                }), AAD));
        OriginGate gate = new OriginGate(audits::add);
        OwnerPresence presence = new OwnerPresence(clock::get, audits::add);
        TrustedPath tp = new TrustedPath(
                gate, presence, pendingQueue, () -> true, audits::add,
                null, null, null, null, ignored -> com.vos.actuator.FastTools.Status.VERIFIED,
                TrustedPath.VerifiedEarcon.NOOP);
        OriginGate.Turn turn = gate.openOwnerTurn(
                OriginGate.TurnChannel.TYPED, false, 1001, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        TrustedPath.Outcome unavailableReplay = tp.replayDeferred(turn.turnId(), 1001, deferId);
        assertEquals(TrustedPath.Status.FAILED, unavailableReplay.status());
        assertEquals("defer queue temporarily unavailable", unavailableReplay.detail());
        assertTrue(pendingQueue.isLoadPending());

        available.set(true);
        List<DeferQueue.DeferredItem> recovered = pendingQueue.raiseForOwnerTurn();
        assertFalse(pendingQueue.isLoadPending());
        assertEquals(1, recovered.size());
        assertEquals(deferId, recovered.get(0).deferId());

        // B) Boot-id drop on recovery: pre-reboot item must NOT be merged.
        AtomicBoolean bootAvailable = new AtomicBoolean(false);
        audits.clear();
        DeferQueue afterReboot = new DeferQueue(
                readFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-11",
                new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> {
                    if (!bootAvailable.get()) {
                        throw new ProviderException("keystore busy after boot");
                    }
                    return key;
                }), AAD));
        assertTrue(afterReboot.isLoadPending());
        bootAvailable.set(true);
        CanonicalArgs.FrozenAct postBootAct = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Kim").put("body", "post-boot"),
                false, false, false, false, true);
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED,
                afterReboot.enqueue(postBootAct, "absent_presence").status());
        assertFalse(afterReboot.isLoadPending());
        assertEquals(1, afterReboot.size());
        assertNull(afterReboot.peek(deferId));
        assertTrue(audits.stream().anyMatch(m -> "defer.dropped_on_reboot".equals(m.get("event"))));

        // C) TTL expiry on recovery: expired item is not resurrected.
        File ttlFile = new File(tmp.newFolder("trust-ttl-recover"), "defer_queue.enc");
        DeferQueue ttlSeed = new DeferQueue(
                ttlFile, clock::get, audits::add, DeferQueue.MIN_TTL_MS, "boot-20",
                new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD));
        String expiringId = ttlSeed.enqueue(act, "absent_presence").item().deferId();
        AtomicBoolean ttlAvailable = new AtomicBoolean(false);
        DeferQueue ttlQueue = new DeferQueue(
                ttlFile, clock::get, audits::add, DeferQueue.MIN_TTL_MS, "boot-20",
                new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> {
                    if (!ttlAvailable.get()) {
                        throw new ProviderException("keystore busy");
                    }
                    return key;
                }), AAD));
        assertTrue(ttlQueue.isLoadPending());
        clock.addAndGet(DeferQueue.MIN_TTL_MS + 1L);
        ttlAvailable.set(true);
        assertTrue(ttlQueue.raiseForOwnerTurn().isEmpty());
        assertFalse(ttlQueue.isLoadPending());
        assertNull(ttlQueue.peek(expiringId));

        // D) MAX_ENTRIES enforcement on recovery: full original queue refuses overflow without dropping items.
        File fullFile = new File(tmp.newFolder("trust-full-recover"), "defer_queue.enc");
        DeferQueue fullSeed = new DeferQueue(
                fullFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-30",
                new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD));
        for (int i = 0; i < DeferQueue.MAX_ENTRIES; i++) {
            CanonicalArgs.FrozenAct item = CanonicalArgs.freeze(
                    "comms.send",
                    new JSONObject().put("recipient", "User-" + i).put("body", "msg-" + i),
                    false, false, false, false, true);
            assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, fullSeed.enqueue(item, "absent").status());
        }
        AtomicBoolean fullAvailable = new AtomicBoolean(false);
        DeferQueue fullQueue = new DeferQueue(
                fullFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-30",
                new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> {
                    if (!fullAvailable.get()) {
                        throw new ProviderException("keystore busy");
                    }
                    return key;
                }), AAD));
        assertTrue(fullQueue.isLoadPending());
        fullAvailable.set(true);
        CanonicalArgs.FrozenAct overflow = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Overflow").put("body", "msg-overflow"),
                false, false, false, false, true);
        assertEquals(DeferQueue.EnqueueStatus.QUEUE_FULL,
                fullQueue.enqueue(overflow, "absent").status());
        assertFalse(fullQueue.isLoadPending());
        assertEquals(DeferQueue.MAX_ENTRIES, fullQueue.size());
    }

    @Test
    public void tamperedFileAuthFailureStillYieldsEmptyQueueBehavior() throws Exception {
        File queueFile = new File(tmp.newFolder("trust-tamper"), "defer_queue.enc");
        SecretKey key = freshAesKey();
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        GcmDeferQueueSealer sealer = new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD);

        DeferQueue initial = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-50", sealer);
        CanonicalArgs.FrozenAct originalAct = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Sam").put("body", "tampered-original"),
                false, false, false, false, true);
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED,
                initial.enqueue(originalAct, "absent_presence").status());

        // Flip a byte in the sealed ciphertext so AES-GCM authentication fails (AEADBadTagException).
        byte[] bytes = Files.readAllBytes(queueFile.toPath());
        bytes[bytes.length - 1] ^= 0x01;
        Files.write(queueFile.toPath(), bytes);

        audits.clear();
        DeferQueue reopened = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-50", sealer);
        assertFalse(reopened.isLoadPending());
        assertEquals(0, reopened.size());
        assertTrue(reopened.raiseForOwnerTurn().isEmpty());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_failed".equals(m.get("event")) && "IOException".equals(m.get("error"))));

        // Auth failure is not sticky: a subsequent enqueue succeeds and replaces the tampered file.
        CanonicalArgs.FrozenAct freshAct = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Taylor").put("body", "fresh-after-tamper"),
                false, false, false, false, true);
        DeferQueue.EnqueueResult eq = reopened.enqueue(freshAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, eq.status());
        assertEquals(1, reopened.size());

        DeferQueue reloaded = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-50", sealer);
        assertFalse(reloaded.isLoadPending());
        assertEquals(1, reloaded.size());
        assertEquals(eq.item().deferId(), reloaded.raiseForOwnerTurn().get(0).deferId());
    }

    @Test
    public void transientStorageReadIoExceptionPreservesSealedFileAndMergesOnRecovery()
            throws Exception {
        File queueFile = new File(tmp.newFolder("trust-storage-io"), "defer_queue.enc");
        SecretKey key = freshAesKey();
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        GcmDeferQueueSealer sealer = new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD);

        // 1) Write a real sealed queue with one deferred item.
        DeferQueue initial = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-70", sealer);
        CanonicalArgs.FrozenAct originalAct = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Alex").put("body", "original-storage-secret-body"),
                false, false, false, false, true);
        DeferQueue.EnqueueResult firstRes = initial.enqueue(originalAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, firstRes.status());
        String originalDeferId = firstRes.item().deferId();
        byte[] originalCiphertext = Files.readAllBytes(queueFile.toPath());

        // 2) Reopen while file read throws a transient IOException (sealer itself is healthy).
        audits.clear();
        AtomicBoolean storageReadable = new AtomicBoolean(false);
        DeferQueue.FileReader flakyReader = path -> {
            if (!storageReadable.get()) {
                throw new IOException("simulated transient storage EIO at " + path);
            }
            return Files.readAllBytes(path);
        };
        DeferQueue reopened = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-70", sealer, flakyReader);
        assertTrue(reopened.isLoadPending());
        assertEquals(0, reopened.size());
        assertTrue(reopened.raiseForOwnerTurn().isEmpty());
        assertNull(reopened.peek(originalDeferId));
        assertNull(reopened.consume(originalDeferId));
        assertTrue(reopened.isLoadPending());
        assertArrayEquals(originalCiphertext, Files.readAllBytes(queueFile.toPath()));
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_failed".equals(m.get("event"))
                        && "StorageUnavailableException".equals(m.get("error"))));
        assertFalse(audits.toString().contains("simulated transient storage EIO"));
        assertFalse(audits.toString().contains("defer_queue.enc"));
        assertFalse(audits.toString().contains("original-storage-secret-body"));

        // 3) Enqueue while storage read is still failing -> PERSIST_FAILED, file bytes unchanged.
        audits.clear();
        CanonicalArgs.FrozenAct secondAct = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Pat").put("body", "second-storage-secret-body"),
                false, false, false, false, true);
        DeferQueue.EnqueueResult failedEnqueue = reopened.enqueue(secondAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.PERSIST_FAILED, failedEnqueue.status());
        assertNull(failedEnqueue.item());
        assertTrue(reopened.isLoadPending());
        assertArrayEquals(originalCiphertext, Files.readAllBytes(queueFile.toPath()));
        assertFalse(new File(queueFile.getParentFile(), queueFile.getName() + ".tmp").exists());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.persist_failed".equals(m.get("event"))
                        && "StorageUnavailableException".equals(m.get("error"))));
        assertFalse(audits.stream().anyMatch(m -> "defer.enqueued".equals(m.get("event"))));

        // 4) Reader recovers -> subsequent enqueue loads original item, merges, and persists both.
        audits.clear();
        storageReadable.set(true);
        DeferQueue.EnqueueResult mergedEnqueue = reopened.enqueue(secondAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, mergedEnqueue.status());
        assertFalse(reopened.isLoadPending());
        assertEquals(2, reopened.size());
        List<DeferQueue.DeferredItem> raised = reopened.raiseForOwnerTurn();
        assertEquals(2, raised.size());
        assertTrue(raised.stream().anyMatch(i -> originalDeferId.equals(i.deferId())));
        assertTrue(raised.stream().anyMatch(i -> mergedEnqueue.item().deferId().equals(i.deferId())));
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_recovered".equals(m.get("event")) && Integer.valueOf(1).equals(m.get("count"))));
        assertFalse(audits.toString().contains("original-storage-secret-body"));
        assertFalse(audits.toString().contains("second-storage-secret-body"));
        assertFalse(audits.toString().contains("defer_queue.enc"));

        // 5) Clean reopen via default Files::readAllBytes sees both persisted items.
        DeferQueue verified = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-70", sealer);
        assertFalse(verified.isLoadPending());
        assertEquals(2, verified.size());
        assertTrue(verified.peek(originalDeferId) != null);
        assertTrue(verified.peek(mergedEnqueue.item().deferId()) != null);
    }

    @Test
    public void transientStorageReadRecoversSizeAndRespectsBootIdTtlAndMaxEntries() throws Exception {
        SecretKey key = freshAesKey();
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        GcmDeferQueueSealer sealer = new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD);

        // A) size() returns 0 while pending (silently) and recovers to the true count once readable.
        File sizeFile = new File(tmp.newFolder("trust-storage-size"), "defer_queue.enc");
        DeferQueue seed = new DeferQueue(
                sizeFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-80", sealer);
        CanonicalArgs.FrozenAct act1 = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Lee").put("body", "body-1"),
                false, false, false, false, true);
        CanonicalArgs.FrozenAct act2 = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Sam").put("body", "body-2"),
                false, false, false, false, true);
        String id1 = seed.enqueue(act1, "absent_presence").item().deferId();
        seed.enqueue(act2, "absent_presence");

        AtomicBoolean readable = new AtomicBoolean(false);
        DeferQueue.FileReader flakyReader = path -> {
            if (!readable.get()) {
                throw new IOException("transient read error");
            }
            return Files.readAllBytes(path);
        };
        audits.clear();
        DeferQueue pending = new DeferQueue(
                sizeFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-80", sealer, flakyReader);
        assertTrue(pending.isLoadPending());
        assertEquals(1, audits.stream().filter(m -> "defer.load_failed".equals(m.get("event"))).count());

        // size() silently retries without spamming defer.load_failed while pending.
        audits.clear();
        assertEquals(0, pending.size());
        assertTrue(pending.isLoadPending());
        assertTrue(audits.isEmpty());

        readable.set(true);
        assertEquals(2, pending.size());
        assertFalse(pending.isLoadPending());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_recovered".equals(m.get("event")) && Integer.valueOf(2).equals(m.get("count"))));

        // B) Boot-id drop on storage-read recovery.
        AtomicBoolean bootReadable = new AtomicBoolean(false);
        audits.clear();
        DeferQueue afterReboot = new DeferQueue(
                sizeFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-81", sealer,
                path -> {
                    if (!bootReadable.get()) {
                        throw new IOException("transient boot read error");
                    }
                    return Files.readAllBytes(path);
                });
        assertTrue(afterReboot.isLoadPending());
        bootReadable.set(true);
        CanonicalArgs.FrozenAct postBoot = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Kim").put("body", "post-boot"),
                false, false, false, false, true);
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED,
                afterReboot.enqueue(postBoot, "absent_presence").status());
        assertFalse(afterReboot.isLoadPending());
        assertEquals(1, afterReboot.size());
        assertNull(afterReboot.peek(id1));
        assertTrue(audits.stream().anyMatch(m -> "defer.dropped_on_reboot".equals(m.get("event"))));

        // C) TTL expiry on storage-read recovery.
        File ttlFile = new File(tmp.newFolder("trust-storage-ttl"), "defer_queue.enc");
        DeferQueue ttlSeed = new DeferQueue(
                ttlFile, clock::get, audits::add, DeferQueue.MIN_TTL_MS, "boot-82", sealer);
        String expiringId = ttlSeed.enqueue(act1, "absent_presence").item().deferId();
        AtomicBoolean ttlReadable = new AtomicBoolean(false);
        DeferQueue ttlQueue = new DeferQueue(
                ttlFile, clock::get, audits::add, DeferQueue.MIN_TTL_MS, "boot-82", sealer,
                path -> {
                    if (!ttlReadable.get()) {
                        throw new IOException("transient ttl read error");
                    }
                    return Files.readAllBytes(path);
                });
        assertTrue(ttlQueue.isLoadPending());
        clock.addAndGet(DeferQueue.MIN_TTL_MS + 1L);
        ttlReadable.set(true);
        assertTrue(ttlQueue.raiseForOwnerTurn().isEmpty());
        assertFalse(ttlQueue.isLoadPending());
        assertNull(ttlQueue.peek(expiringId));

        // D) MAX_ENTRIES enforcement on storage-read recovery.
        File fullFile = new File(tmp.newFolder("trust-storage-full"), "defer_queue.enc");
        DeferQueue fullSeed = new DeferQueue(
                fullFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-83", sealer);
        for (int i = 0; i < DeferQueue.MAX_ENTRIES; i++) {
            CanonicalArgs.FrozenAct item = CanonicalArgs.freeze(
                    "comms.send",
                    new JSONObject().put("recipient", "User-" + i).put("body", "msg-" + i),
                    false, false, false, false, true);
            assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, fullSeed.enqueue(item, "absent").status());
        }
        AtomicBoolean fullReadable = new AtomicBoolean(false);
        DeferQueue fullQueue = new DeferQueue(
                fullFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-83", sealer,
                path -> {
                    if (!fullReadable.get()) {
                        throw new IOException("transient full read error");
                    }
                    return Files.readAllBytes(path);
                });
        assertTrue(fullQueue.isLoadPending());
        fullReadable.set(true);
        CanonicalArgs.FrozenAct overflow = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Overflow").put("body", "msg-overflow"),
                false, false, false, false, true);
        assertEquals(DeferQueue.EnqueueStatus.QUEUE_FULL,
                fullQueue.enqueue(overflow, "absent").status());
        assertFalse(fullQueue.isLoadPending());
        assertEquals(DeferQueue.MAX_ENTRIES, fullQueue.size());
    }

    @Test
    public void sealerUnsealPlainIoExceptionStillFailsClosedToEmptyAndNotPending() throws Exception {
        File queueFile = new File(tmp.newFolder("trust-unseal-io"), "defer_queue.enc");
        Files.write(queueFile.toPath(), new byte[] {1, 12, 3, 4, 5, 6});
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = new ArrayList<>();

        DeferQueue.Sealer authFailingSealer = new DeferQueue.Sealer() {
            @Override public byte[] seal(byte[] plaintext) { return plaintext; }
            @Override public byte[] unseal(byte[] ciphertext) throws IOException {
                throw new IOException("defer queue unseal failed");
            }
        };

        DeferQueue queue = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-90", authFailingSealer);
        assertFalse(queue.isLoadPending());
        assertEquals(0, queue.size());
        DeferQueue.PeekResult lookup = queue.lookup("def_any");
        assertNull(lookup.item());
        assertFalse(lookup.loadPending());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_failed".equals(m.get("event")) && "IOException".equals(m.get("error"))));

        CanonicalArgs.FrozenAct fresh = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Taylor").put("body", "fresh-after-auth-fail"),
                false, false, false, false, true);
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, queue.enqueue(fresh, "absent_presence").status());
        assertEquals(1, queue.size());
    }

    @Test
    public void atomicLookupAndReplayDeferredDistinguishPendingFromMissingOrExpired() throws Exception {
        File queueFile = new File(tmp.newFolder("trust-atomic-lookup"), "defer_queue.enc");
        SecretKey key = freshAesKey();
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        GcmDeferQueueSealer sealer = new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD);

        DeferQueue seed = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.MIN_TTL_MS, "boot-95", sealer);
        CanonicalArgs.FrozenAct act = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Jordan").put("body", "lookup-body"),
                false, false, false, false, true);
        String deferId = seed.enqueue(act, "absent_presence").item().deferId();

        AtomicBoolean readable = new AtomicBoolean(false);
        DeferQueue queue = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.MIN_TTL_MS, "boot-95", sealer,
                path -> {
                    if (!readable.get()) {
                        throw new IOException("storage temporarily busy");
                    }
                    return Files.readAllBytes(path);
                });

        OriginGate gate = new OriginGate(audits::add);
        OwnerPresence presence = new OwnerPresence(clock::get, audits::add);
        TrustedPath tp = new TrustedPath(
                gate, presence, queue, () -> true, audits::add,
                null, null, null, null, ignored -> com.vos.actuator.FastTools.Status.VERIFIED,
                TrustedPath.VerifiedEarcon.NOOP);
        OriginGate.Turn turn = gate.openOwnerTurn(
                OriginGate.TurnChannel.TYPED, false, 1001, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);

        // While storage read is failing, atomic lookup reports loadPending=true and replayDeferred says unavailable.
        DeferQueue.PeekResult pendingLookup = queue.lookup(deferId);
        assertNull(pendingLookup.item());
        assertTrue(pendingLookup.loadPending());

        DeferQueue.PeekResult blankPending = queue.lookup("  ");
        assertNull(blankPending.item());
        assertTrue(blankPending.loadPending());

        TrustedPath.Outcome pendingOutcome = tp.replayDeferred(turn.turnId(), 1001, deferId);
        assertEquals(TrustedPath.Status.FAILED, pendingOutcome.status());
        assertEquals("defer queue temporarily unavailable", pendingOutcome.detail());

        // Once readable, lookup distinguishes genuinely missing from present atomically.
        readable.set(true);
        DeferQueue.PeekResult missingLookup = queue.lookup("def_missing");
        assertNull(missingLookup.item());
        assertFalse(missingLookup.loadPending());

        TrustedPath.Outcome missingOutcome = tp.replayDeferred(turn.turnId(), 1001, "def_missing");
        assertEquals(TrustedPath.Status.FAILED, missingOutcome.status());
        assertEquals("deferred item not found or expired", missingOutcome.detail());

        DeferQueue.PeekResult foundLookup = queue.lookup(deferId);
        assertTrue(foundLookup.item() != null);
        assertEquals(deferId, foundLookup.item().deferId());
        assertFalse(foundLookup.loadPending());

        // After TTL expiry, lookup reports item=null, loadPending=false and replayDeferred says not found or expired.
        clock.addAndGet(DeferQueue.MIN_TTL_MS + 1L);
        DeferQueue.PeekResult expiredLookup = queue.lookup(deferId);
        assertNull(expiredLookup.item());
        assertFalse(expiredLookup.loadPending());

        TrustedPath.Outcome expiredOutcome = tp.replayDeferred(turn.turnId(), 1001, deferId);
        assertEquals(TrustedPath.Status.FAILED, expiredOutcome.status());
        assertEquals("deferred item not found or expired", expiredOutcome.detail());
    }

    @Test
    public void pendingLoadSurvivesIsFileFalseAndMergesWhenStatRecovers() throws Exception {
        File realFile = new File(tmp.newFolder("trust-stat-eio"), "defer_queue.enc");
        SecretKey key = freshAesKey();
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        GcmDeferQueueSealer sealer = new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD);

        // 1) Seed a sealed queue with one deferred item.
        DeferQueue seed = new DeferQueue(
                realFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-100", sealer);
        CanonicalArgs.FrozenAct originalAct = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Alex").put("body", "stat-eio-original-body"),
                false, false, false, false, true);
        DeferQueue.EnqueueResult firstRes = seed.enqueue(originalAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, firstRes.status());
        String originalDeferId = firstRes.item().deferId();
        byte[] originalCiphertext = Files.readAllBytes(realFile.toPath());

        // 2) Reopen: first read fails with transient IOException so loadPending becomes true.
        AtomicBoolean statOk = new AtomicBoolean(true);
        AtomicBoolean storageReadable = new AtomicBoolean(false);
        File flakyStatFile = new File(realFile.getPath()) {
            @Override
            public boolean isFile() {
                return statOk.get() && super.isFile();
            }
        };
        DeferQueue.FileReader flakyReader = path -> {
            if (!storageReadable.get()) {
                throw new IOException("simulated stat+read EIO");
            }
            return Files.readAllBytes(path);
        };
        audits.clear();
        DeferQueue reopened = new DeferQueue(
                flakyStatFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-100",
                sealer, flakyReader);
        assertTrue(reopened.isLoadPending());

        // 3) Simulate stat failing (isFile() == false) while the sealed ciphertext is still on disk.
        statOk.set(false);
        assertFalse(flakyStatFile.isFile());
        assertTrue(Files.exists(realFile.toPath()));

        audits.clear();
        CanonicalArgs.FrozenAct secondAct = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Pat").put("body", "stat-eio-second-body"),
                false, false, false, false, true);
        DeferQueue.EnqueueResult failedEnqueue = reopened.enqueue(secondAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.PERSIST_FAILED, failedEnqueue.status());
        assertNull(failedEnqueue.item());
        assertTrue(reopened.isLoadPending());
        assertEquals(0, reopened.size());
        assertTrue(reopened.isLoadPending());
        assertTrue(reopened.raiseForOwnerTurn().isEmpty());
        assertTrue(reopened.isLoadPending());
        assertArrayEquals(originalCiphertext, Files.readAllBytes(realFile.toPath()));
        assertFalse(new File(realFile.getParentFile(), realFile.getName() + ".tmp").exists());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_failed".equals(m.get("event"))
                        && "StorageUnavailableException".equals(m.get("error"))));
        assertTrue(audits.stream().anyMatch(m ->
                "defer.persist_failed".equals(m.get("event"))
                        && "StorageUnavailableException".equals(m.get("error"))));
        assertFalse(audits.stream().anyMatch(m -> "defer.enqueued".equals(m.get("event"))));
        assertFalse(audits.toString().contains("simulated stat+read EIO"));
        assertFalse(audits.toString().contains("defer_queue.enc"));

        // 4) Once isFile() and storage reads recover, the next enqueue merges the original item.
        audits.clear();
        statOk.set(true);
        storageReadable.set(true);
        assertTrue(flakyStatFile.isFile());
        DeferQueue.EnqueueResult mergedEnqueue = reopened.enqueue(secondAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, mergedEnqueue.status());
        assertFalse(reopened.isLoadPending());
        assertEquals(2, reopened.size());
        List<DeferQueue.DeferredItem> raised = reopened.raiseForOwnerTurn();
        assertEquals(2, raised.size());
        assertTrue(raised.stream().anyMatch(i -> originalDeferId.equals(i.deferId())));
        assertTrue(raised.stream().anyMatch(i -> mergedEnqueue.item().deferId().equals(i.deferId())));
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_recovered".equals(m.get("event")) && Integer.valueOf(1).equals(m.get("count"))));

        // 5) Fresh reopen confirms both merged items are durably sealed on disk.
        DeferQueue verified = new DeferQueue(
                realFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-100", sealer);
        assertFalse(verified.isLoadPending());
        assertEquals(2, verified.size());
        assertTrue(verified.peek(originalDeferId) != null);
        assertTrue(verified.peek(mergedEnqueue.item().deferId()) != null);
    }

    @Test
    public void pendingLoadClearsOnNoSuchFileExceptionAndAllowsLaterEnqueue() throws Exception {
        SecretKey key = freshAesKey();
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        GcmDeferQueueSealer sealer = new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD);

        // Case A: Real file deleted after a transient read IOException -> Files.readAllBytes throws
        // NoSuchFileException on retry even though isFile() is false; loadPending clears and later
        // enqueue succeeds.
        File realFile = new File(tmp.newFolder("trust-nosuchfile-real"), "defer_queue.enc");
        DeferQueue seed = new DeferQueue(
                realFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-101", sealer);
        CanonicalArgs.FrozenAct originalAct = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Alex").put("body", "gone-original-body"),
                false, false, false, false, true);
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, seed.enqueue(originalAct, "absent_presence").status());

        AtomicBoolean readerOnline = new AtomicBoolean(false);
        DeferQueue reopened = new DeferQueue(
                realFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-101", sealer,
                path -> {
                    if (!readerOnline.get()) {
                        throw new IOException("initial transient EIO");
                    }
                    return Files.readAllBytes(path);
                });
        assertTrue(reopened.isLoadPending());

        // Delete the file and bring the reader back online so retry sees genuine NoSuchFileException.
        assertTrue(realFile.delete());
        assertFalse(realFile.isFile());
        readerOnline.set(true);
        audits.clear();

        assertTrue(reopened.raiseForOwnerTurn().isEmpty());
        assertFalse(reopened.isLoadPending());
        assertEquals(0, reopened.size());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_failed".equals(m.get("event"))
                        && "NoSuchFileException".equals(m.get("error"))));
        assertFalse(audits.toString().contains("defer_queue.enc"));

        CanonicalArgs.FrozenAct freshAct = CanonicalArgs.freeze(
                "comms.send",
                new JSONObject().put("recipient", "Taylor").put("body", "fresh-after-nosuchfile"),
                false, false, false, false, true);
        DeferQueue.EnqueueResult afterGone = reopened.enqueue(freshAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, afterGone.status());
        assertFalse(reopened.isLoadPending());
        assertEquals(1, reopened.size());

        DeferQueue reloaded = new DeferQueue(
                realFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-101", sealer);
        assertFalse(reloaded.isLoadPending());
        assertEquals(1, reloaded.size());
        assertEquals(afterGone.item().deferId(), reloaded.raiseForOwnerTurn().get(0).deferId());

        // Case B: Reader explicitly throws NoSuchFileException directly during an enqueue retry
        // while isFile() returns false -> clears loadPending, audits NoSuchFileException, and enqueues.
        File secondFile = new File(tmp.newFolder("trust-nosuchfile-enqueue"), "defer_queue.enc");
        DeferQueue seed2 = new DeferQueue(
                secondFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-102", sealer);
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, seed2.enqueue(originalAct, "absent_presence").status());

        AtomicBoolean statOk2 = new AtomicBoolean(true);
        AtomicInteger readAttempt = new AtomicInteger(0);
        File flakyStatFile2 = new File(secondFile.getPath()) {
            @Override
            public boolean isFile() {
                return statOk2.get() && super.isFile();
            }
        };
        audits.clear();
        DeferQueue reopened2 = new DeferQueue(
                flakyStatFile2, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-102", sealer,
                path -> {
                    if (readAttempt.getAndIncrement() == 0) {
                        throw new IOException("first read EIO");
                    }
                    throw new NoSuchFileException("simulated-missing-queue-path");
                });
        assertTrue(reopened2.isLoadPending());

        statOk2.set(false);
        audits.clear();
        DeferQueue.EnqueueResult directEnqueue = reopened2.enqueue(freshAct, "absent_presence");
        assertEquals(DeferQueue.EnqueueStatus.ENQUEUED, directEnqueue.status());
        assertFalse(reopened2.isLoadPending());
        assertEquals(1, reopened2.size());
        assertTrue(audits.stream().anyMatch(m ->
                "defer.load_failed".equals(m.get("event"))
                        && "NoSuchFileException".equals(m.get("error"))));
        assertFalse(audits.toString().contains("simulated-missing-queue-path"));
        assertFalse(audits.toString().contains("defer_queue.enc"));
    }

    @Test
    public void replayDeferredUsesSingleAtomicLookupSnapshotUnderConcurrentRecovery() throws Exception {
        File queueFile = new File(tmp.newFolder("trust-atomic-replay-race"), "defer_queue.enc");
        SecretKey key = freshAesKey();
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audits = Collections.synchronizedList(new ArrayList<>());
        GcmDeferQueueSealer sealer = new GcmDeferQueueSealer(new AesGcmVaultSealer(() -> key), AAD);

        DeferQueue seed = new DeferQueue(
                queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-110", sealer);
        CanonicalArgs.FrozenAct act = CanonicalArgs.freeze(
                "comms.reply",
                new JSONObject().put("recipient_name", "Jordan").put("body", "concurrent-recovery-body"),
                false, false, false, false, true);
        String deferId = seed.enqueue(act, "absent_presence").item().deferId();

        OriginGate gate = new OriginGate(audits::add);
        OwnerPresence presence = new OwnerPresence(clock::get, audits::add);
        OriginGate.Turn turn = gate.openOwnerTurn(
                OriginGate.TurnChannel.TYPED, false, 1001, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);

        // With DeferQueue's fair lock, queueing the recovery thread on queue.size() before the
        // lookup exits guarantees FIFO handoff: if replayDeferred were split back into
        // peek(deferId) + isLoadPending(), the recovery thread clears loadPending before
        // isLoadPending() acquires the lock and replayDeferred wrongly reports
        // "deferred item not found or expired".
        final int trials = 8;
        for (int trial = 0; trial < trials; trial++) {
            AtomicBoolean readable = new AtomicBoolean(false);
            AtomicBoolean armRecovery = new AtomicBoolean(false);
            AtomicBoolean callingSize = new AtomicBoolean(false);
            CountDownLatch t2Ready = new CountDownLatch(1);
            CountDownLatch inLookup = new CountDownLatch(1);
            AtomicReference<Thread> recoveryThreadRef = new AtomicReference<>();

            DeferQueue queue = new DeferQueue(
                    queueFile, clock::get, audits::add, DeferQueue.DEFAULT_TTL_MS, "boot-110", sealer,
                    path -> {
                        if (armRecovery.compareAndSet(true, false)) {
                            inLookup.countDown();
                            Thread t2 = recoveryThreadRef.get();
                            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                            while (t2 != null && t2.isAlive()
                                    && !(callingSize.get() && t2.getState() == Thread.State.WAITING)
                                    && System.nanoTime() < deadline) {
                                Thread.onSpinWait();
                            }
                            assertTrue("recovery thread did not park on DeferQueue lock",
                                    callingSize.get() && t2 != null && t2.getState() == Thread.State.WAITING);
                            readable.set(true);
                            throw new IOException("transient read failure during lookup");
                        }
                        if (!readable.get()) {
                            throw new IOException("initial transient read failure");
                        }
                        return Files.readAllBytes(path);
                    });
            assertTrue(queue.isLoadPending());

            TrustedPath tp = new TrustedPath(
                    gate, presence, queue, () -> true, audits::add,
                    null, null, null, null, ignored -> com.vos.actuator.FastTools.Status.VERIFIED,
                    TrustedPath.VerifiedEarcon.NOOP);

            AtomicInteger recoveredSize = new AtomicInteger(-1);
            AtomicReference<Throwable> t2Error = new AtomicReference<>();
            Thread recoveryThread = new Thread(() -> {
                try {
                    t2Ready.countDown();
                    assertTrue(inLookup.await(5, TimeUnit.SECONDS));
                    callingSize.set(true);
                    recoveredSize.set(queue.size());
                } catch (Throwable t) {
                    t2Error.set(t);
                }
            }, "defer-queue-recovery-" + trial);
            recoveryThread.setDaemon(true);
            recoveryThreadRef.set(recoveryThread);
            recoveryThread.start();
            assertTrue(t2Ready.await(5, TimeUnit.SECONDS));

            armRecovery.set(true);
            TrustedPath.Outcome outcome = tp.replayDeferred(turn.turnId(), 1001, deferId);

            recoveryThread.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse("recovery thread did not finish in time", recoveryThread.isAlive());
            assertNull("unexpected error on recovery thread: " + t2Error.get(), t2Error.get());
            assertEquals(1, recoveredSize.get());
            assertFalse(queue.isLoadPending());
            assertEquals(TrustedPath.Status.FAILED, outcome.status());
            assertEquals("defer queue temporarily unavailable", outcome.detail());
        }
    }
}
