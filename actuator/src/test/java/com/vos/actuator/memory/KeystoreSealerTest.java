package com.vos.actuator.memory;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.ProviderException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * JVM unit tests for {@link KeystoreSealer} runtime exception handling and {@link OwnerMemory}
 * fail-closed behavior (#443).
 */
public class KeystoreSealerTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private static SecretKey freshAesKey() throws Exception {
        KeyGenerator kg = KeyGenerator.getInstance("AES");
        kg.init(256);
        return kg.generateKey();
    }

    @Test
    public void roundTripsAndRejectsTamperedCiphertext() throws Exception {
        SecretKey key = freshAesKey();
        KeystoreSealer sealer = new KeystoreSealer(() -> key);
        byte[] plain = "owner-memory-fact-payload".getBytes(StandardCharsets.UTF_8);

        byte[] sealed = sealer.seal(plain);
        assertFalse(new String(sealed, StandardCharsets.ISO_8859_1).contains("owner-memory-fact-payload"));
        assertArrayEquals(plain, sealer.open(sealed));

        byte[] tampered = sealed.clone();
        tampered[tampered.length - 1] ^= 0x01;
        IOException ex = assertThrows(IOException.class, () -> sealer.open(tampered));
        assertEquals("memory open failed", ex.getMessage());
    }

    @Test
    public void convertsProviderExceptionIllegalStateExceptionAndGeneralSecurityExceptionToIoException() {
        byte[] plain = "memory-secret-marker".getBytes(StandardCharsets.UTF_8);
        byte[] dummySealed = new byte[32];

        KeystoreSealer providerFailing = new KeystoreSealer(() -> {
            throw new ProviderException("keystore daemon unavailable");
        });
        IOException sealProv = assertThrows(IOException.class, () -> providerFailing.seal(plain));
        IOException openProv = assertThrows(IOException.class, () -> providerFailing.open(dummySealed));
        assertEquals("memory seal failed", sealProv.getMessage());
        assertEquals("memory open failed", openProv.getMessage());
        assertFalse(sealProv.getMessage().contains("memory-secret-marker"));

        KeystoreSealer illegalStateFailing = new KeystoreSealer(() -> {
            throw new IllegalStateException("keystore key missing");
        });
        assertThrows(IOException.class, () -> illegalStateFailing.seal(plain));
        assertThrows(IOException.class, () -> illegalStateFailing.open(dummySealed));

        KeystoreSealer gseFailing = new KeystoreSealer(() -> {
            throw new GeneralSecurityException("unrecoverable key");
        });
        assertThrows(IOException.class, () -> gseFailing.seal(plain));
        assertThrows(IOException.class, () -> gseFailing.open(dummySealed));

        KeystoreSealer nullKey = new KeystoreSealer(() -> null);
        assertThrows(IOException.class, () -> nullKey.seal(plain));
        assertThrows(IOException.class, () -> nullKey.open(dummySealed));
    }

    @Test
    public void doesNotSwallowError() {
        byte[] plain = "payload".getBytes(StandardCharsets.UTF_8);
        byte[] dummySealed = new byte[32];

        KeystoreSealer errorSealer = new KeystoreSealer(() -> {
            throw new AssertionError("fatal keystore error");
        });
        assertThrows(AssertionError.class, () -> errorSealer.seal(plain));
        assertThrows(AssertionError.class, () -> errorSealer.open(dummySealed));
    }

    @Test
    public void ownerMemoryWithThrowingKeystoreSealerFailsClosedOnLoadAndWrite() throws Exception {
        File memFile = new File(tmp.newFolder("memory"), "owner_memory.enc");
        SecretKey key = freshAesKey();
        List<Map<String, Object>> audits = new ArrayList<>();

        // Seed a valid sealed memory file first.
        OwnerMemory writer = new OwnerMemory(
                memFile, new KeystoreSealer(() -> key), audits::add,
                OwnerMemory.AuditGate.OPEN, "t1"::equals, () -> true, () -> 1_000L);
        assertTrue(writer.ownerWrite(
                "my favorite tea is oolong", "t1", OwnerMemory.Origin.OWNER_TURN,
                false, false, true, false).stored);
        assertTrue(memFile.isFile());

        // Reopen with a KeystoreSealer throwing ProviderException -> fails closed without throwing.
        audits.clear();
        KeystoreSealer throwingSealer = new KeystoreSealer(() -> {
            throw new ProviderException("keystore backend failed");
        });
        OwnerMemory failedLoad = new OwnerMemory(
                memFile, throwingSealer, audits::add,
                OwnerMemory.AuditGate.OPEN, "t1"::equals, () -> true, () -> 2_000L);
        assertTrue(failedLoad.failedClosed());
        assertTrue(failedLoad.listAll().isEmpty());
        assertTrue(audits.stream().anyMatch(m ->
                "memory.unreadable".equals(m.get("event")) && "IOException".equals(m.get("error"))));

        // Fresh store with throwing KeystoreSealer fails closed on write (NOT_SAVED + memory.not_saved).
        File freshFile = new File(tmp.newFolder("memory-fresh"), "owner_memory.enc");
        audits.clear();
        OwnerMemory failedWrite = new OwnerMemory(
                freshFile, throwingSealer, audits::add,
                OwnerMemory.AuditGate.OPEN, "t1"::equals, () -> true, () -> 3_000L);
        OwnerMemory.WriteResult res = failedWrite.ownerWrite(
                "my favorite tea is sencha", "t1", OwnerMemory.Origin.OWNER_TURN,
                false, false, true, false);
        assertFalse(res.stored);
        assertEquals(OwnerMemory.Refusal.NOT_SAVED, res.refusal);
        assertFalse(freshFile.exists());
        assertTrue(audits.stream().anyMatch(m ->
                "memory.not_saved".equals(m.get("event")) && "IOException".equals(m.get("error"))));
        assertFalse(audits.toString().contains("sencha"));
    }
}
