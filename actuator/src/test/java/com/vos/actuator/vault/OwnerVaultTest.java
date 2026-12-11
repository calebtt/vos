package com.vos.actuator.vault;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.ProviderException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** M2-VAULT-01: encryption, zero-secret directory, anti-phishing, anti-exfil, and fail-closed audit. */
public class OwnerVaultTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File vaultDir;
    private VaultSealer sealer;
    private final List<Map<String, Object>> auditLines = new ArrayList<>();
    private final AtomicBoolean auditWritable = new AtomicBoolean(true);
    private OwnerVault vault;

    @Before
    public void setUp() throws Exception {
        vaultDir = tmp.newFolder("vault");
        KeyGenerator kg = KeyGenerator.getInstance("AES");
        kg.init(256);
        SecretKey key = kg.generateKey();
        sealer = new AesGcmVaultSealer(() -> key);
        vault = new OwnerVault(vaultDir, sealer, auditLines::add, auditWritable::get, () -> 59_000L);
    }

    private static final String TEST_RFC_SEED =
            String.join("", "GEZDGNBV", "GY3TQOJQ", "GEZDGNBV", "GY3TQOJQ");

    private VaultEntry spotifyLogin() {
        return VaultEntry.builder("spotify", VaultEntry.Category.LOGIN, "Spotify",
                        VaultEntry.Sensitivity.LOGIN_SECRET)
                .bindPackage("com.spotify.music")
                .bindDomain("spotify.com")
                .publicField("username", "owner@example.com")
                .secretField("password", "Sup3r-S3cret-Pass!")
                .secretField("totp_secret", TEST_RFC_SEED)
                .build();
    }

    @Test
    public void encryptedAtRestAndDirectoryExposesZeroSecrets() throws Exception {
        vault.put(spotifyLogin(), "settings");

        // On-disk file must not contain plaintext password, username, or TOTP seed.
        String rawDisk = new String(Files.readAllBytes(new File(vaultDir, "spotify.bin").toPath()),
                StandardCharsets.ISO_8859_1);
        assertFalse(rawDisk.contains("Sup3r-S3cret-Pass!"));
        assertFalse(rawDisk.contains("owner@example.com"));
        assertFalse(rawDisk.contains("GEZDGNBVGY3TQOJQ"));

        // Redacted directory for session contains handles + field names only ("totp", never seed).
        List<VaultEntry.Handle> dir = vault.listDirectory();
        assertEquals(1, dir.size());
        VaultEntry.Handle h = dir.get(0);
        assertEquals("vault://login/spotify", h.ref);
        assertEquals(List.of("username", "password", "totp"), h.fieldNames);
        String json = h.toJson().toString();
        assertFalse(json.contains("Sup3r-S3cret-Pass!"));
        assertFalse(json.contains("GEZDGNBVGY3TQOJQ"));
    }

    @Test
    public void aadPreventsSwappingCiphertextBetweenEntryIds() throws Exception {
        vault.put(spotifyLogin(), "settings");
        Files.copy(new File(vaultDir, "spotify.bin").toPath(),
                new File(vaultDir, "copied.bin").toPath());
        // listDirectory skips the tampered copy and audits vault.unreadable.
        List<VaultEntry.Handle> dir = vault.listDirectory();
        assertEquals(1, dir.size());
        assertEquals("spotify", dir.get(0).id);
        assertTrue(auditLines.stream().anyMatch(m -> "vault.unreadable".equals(m.get("event"))));
    }

    @Test
    public void allowsBoundPackageAndSubdomainAndGeneratesTotpWithoutExposingSeed() throws Exception {
        vault.put(spotifyLogin(), "settings");

        OwnerVault.FillRequest passReq = new OwnerVault.FillRequest(
                "vault://login/spotify", "password", "owner_turn:t1", true, false,
                Set.of("com.spotify.music"), "com.spotify.music", null,
                true, true, false);
        try (OwnerVault.FillResolution res = vault.resolveForFill(passReq)) {
            assertTrue(res.allowed);
            assertEquals(OwnerVault.Confirmation.TRUSTED_ANNOUNCE, res.confirmation);
            assertEquals("Sup3r-S3cret-Pass!", new String(res.valueChars()));
        }

        // Valid subdomain in Vanadium browser matches bound domain "spotify.com" on an OTP field.
        OwnerVault.FillRequest totpReq = new OwnerVault.FillRequest(
                "vault://login/spotify", "totp", "owner_turn:t1", true, false,
                Set.of("app.vanadium.browser"), "app.vanadium.browser", "accounts.spotify.com",
                true, false, false, true);
        try (OwnerVault.FillResolution res = vault.resolveForFill(totpReq)) {
            assertTrue(res.allowed);
            assertEquals("287082", new String(res.valueChars()));
        }

        // TOTP into an ordinary non-OTP editable (e.g., chat composer or search box) must be vetoed.
        OwnerVault.FillRequest totpInChat = new OwnerVault.FillRequest(
                "vault://login/spotify", "totp", "owner_turn:t1", true, false,
                Set.of("com.spotify.music"), "com.spotify.music", null,
                true, false, false, false);
        try (OwnerVault.FillResolution res = vault.resolveForFill(totpInChat)) {
            assertFalse(res.allowed);
            assertEquals("blocked_area", res.vetoReason);
        }

        // Audit lines must NEVER contain any secret values.
        String allAudit = auditLines.toString();
        assertFalse(allAudit.contains("Sup3r-S3cret-Pass!"));
        assertFalse(allAudit.contains("GEZDGNBVGY3TQOJQ"));
        assertFalse(allAudit.contains("287082"));
    }

    @Test
    public void blocksPhishingPackageAndLookalikeDomains() throws Exception {
        vault.put(spotifyLogin(), "settings");

        // Wrong app package.
        OwnerVault.FillRequest wrongApp = new OwnerVault.FillRequest(
                "vault://login/spotify", "password", "owner_turn:t1", true, false,
                Set.of("com.evil.phish"), "com.evil.phish", null, true, true, false);
        try (OwnerVault.FillResolution res = vault.resolveForFill(wrongApp)) {
            assertFalse(res.allowed);
            assertEquals("scope_violation", res.vetoReason);
            assertNull(res.valueChars());
        }

        // Lookalike domains must fail strict domain matching.
        for (String phishDomain : List.of("evil-spotify.com", "spotify.com.evil.org", "notspotify.com")) {
            OwnerVault.FillRequest phish = new OwnerVault.FillRequest(
                    "vault://login/spotify", "password", "owner_turn:t1", true, false,
                    Set.of("app.vanadium.browser"), "app.vanadium.browser", phishDomain,
                    true, true, false);
            try (OwnerVault.FillResolution res = vault.resolveForFill(phish)) {
                assertFalse("must reject " + phishDomain, res.allowed);
                assertEquals("scope_violation", res.vetoReason);
            }
        }
    }

    @Test
    public void blocksSecretInjectionIntoNonPasswordField() throws Exception {
        vault.put(spotifyLogin(), "settings");

        // Attempting to fill password into a regular search/chat input box is blocked.
        OwnerVault.FillRequest searchBox = new OwnerVault.FillRequest(
                "vault://login/spotify", "password", "owner_turn:t1", true, false,
                Set.of("com.spotify.music"), "com.spotify.music", null,
                true, false, false);
        try (OwnerVault.FillResolution res = vault.resolveForFill(searchBox)) {
            assertFalse(res.allowed);
            assertEquals("blocked_area", res.vetoReason);
        }
    }

    @Test
    public void enforcesOriginPresencePausedScopeAndFailClosedAudit() throws Exception {
        VaultEntry card = VaultEntry.builder("visa", VaultEntry.Category.PAYMENT, "Personal Visa",
                        VaultEntry.Sensitivity.FINANCIAL_SECRET)
                .secretField("card_number", "4111222233334444")
                .build();
        vault.put(card, "settings");

        // Non-owner origin refused.
        try (OwnerVault.FillResolution r = vault.resolveForFill(new OwnerVault.FillRequest(
                "vault://payment/visa", "card_number", "goal:com.other:g1", true, false,
                Set.of("com.shop.app"), "com.shop.app", null, true, true, false))) {
            assertFalse(r.allowed);
            assertEquals("permission_denied", r.vetoReason);
        }

        // Missing presence refused.
        try (OwnerVault.FillResolution r = vault.resolveForFill(new OwnerVault.FillRequest(
                "vault://payment/visa", "card_number", "owner_turn:t1", false, false,
                Set.of("com.shop.app"), "com.shop.app", null, true, true, false))) {
            assertFalse(r.allowed);
            assertEquals("owner_absent", r.vetoReason);
        }

        // Paused mode refused.
        try (OwnerVault.FillResolution r = vault.resolveForFill(new OwnerVault.FillRequest(
                "vault://payment/visa", "card_number", "owner_turn:t1", true, true,
                Set.of("com.shop.app"), "com.shop.app", null, true, true, false))) {
            assertFalse(r.allowed);
            assertEquals("mode_paused", r.vetoReason);
        }

        // Financial secret requires catastrophic yes / biometric confirmation when allowed.
        try (OwnerVault.FillResolution r = vault.resolveForFill(new OwnerVault.FillRequest(
                "vault://payment/visa", "card_number", "owner_turn:t1", true, false,
                Set.of("com.shop.app"), "com.shop.app", null, true, false, true))) {
            assertTrue(r.allowed);
            assertEquals(OwnerVault.Confirmation.CATASTROPHIC_YES_OR_BIOMETRIC, r.confirmation);
        }

        // Unwritable audit fails closed on writes and fills (#340).
        auditWritable.set(false);
        assertThrows(IllegalStateException.class, () -> vault.put(spotifyLogin(), "settings"));
        try (OwnerVault.FillResolution r = vault.resolveForFill(new OwnerVault.FillRequest(
                "vault://payment/visa", "card_number", "owner_turn:t1", true, false,
                Set.of("com.shop.app"), "com.shop.app", null, true, true, false))) {
            assertFalse(r.allowed);
            assertEquals("permission_denied", r.vetoReason);
        }
    }

    @Test
    public void loginEntryRequiresPackageOrDomainBinding() {
        assertThrows(IllegalArgumentException.class, () ->
                VaultEntry.builder("unbound", VaultEntry.Category.LOGIN, "Unbound",
                                VaultEntry.Sensitivity.LOGIN_SECRET)
                        .secretField("password", "abc")
                        .build());
    }

    @Test
    public void aesGcmVaultSealerConvertsKeySupplierRuntimeExceptionsAndDoesNotSwallowError() {
        byte[] plain = "vault-secret-marker".getBytes(StandardCharsets.UTF_8);
        byte[] aad = "vos.vault:spotify".getBytes(StandardCharsets.UTF_8);
        byte[] dummySealed = new byte[48];
        dummySealed[0] = 1;
        dummySealed[1] = 12;

        AesGcmVaultSealer providerFailing = new AesGcmVaultSealer(() -> {
            throw new ProviderException("strongbox hardware busy");
        });
        GeneralSecurityException sealProv = assertThrows(
                GeneralSecurityException.class, () -> providerFailing.seal(plain, aad));
        GeneralSecurityException openProv = assertThrows(
                GeneralSecurityException.class, () -> providerFailing.open(dummySealed, aad));
        assertEquals("vault seal failed", sealProv.getMessage());
        assertEquals("vault open failed", openProv.getMessage());

        AesGcmVaultSealer illegalStateFailing = new AesGcmVaultSealer(() -> {
            throw new IllegalStateException("cannot load actuator vault keystore key");
        });
        assertThrows(GeneralSecurityException.class, () -> illegalStateFailing.seal(plain, aad));
        assertThrows(GeneralSecurityException.class, () -> illegalStateFailing.open(dummySealed, aad));

        AesGcmVaultSealer nullKeySealer = new AesGcmVaultSealer(() -> null);
        assertThrows(GeneralSecurityException.class, () -> nullKeySealer.seal(plain, aad));
        assertThrows(GeneralSecurityException.class, () -> nullKeySealer.open(dummySealed, aad));

        AesGcmVaultSealer errorSealer = new AesGcmVaultSealer(() -> {
            throw new AssertionError("fatal key error");
        });
        assertThrows(AssertionError.class, () -> errorSealer.seal(plain, aad));
        assertThrows(AssertionError.class, () -> errorSealer.open(dummySealed, aad));
    }

    @Test
    public void ownerVaultFailsClosedWhenKeystoreSupplierThrowsRuntimeException() throws Exception {
        vault.put(spotifyLogin(), "settings");
        auditLines.clear();

        OwnerVault brokenKeyVault = new OwnerVault(
                vaultDir,
                new AesGcmVaultSealer(() -> {
                    throw new ProviderException("strongbox unavailable");
                }),
                auditLines::add,
                auditWritable::get,
                () -> 59_000L);

        // listDirectory must not crash: skips unreadable entry and records vault.unreadable.
        List<VaultEntry.Handle> handles = brokenKeyVault.listDirectory();
        assertTrue(handles.isEmpty());
        assertTrue(auditLines.stream().anyMatch(m ->
                "vault.unreadable".equals(m.get("event"))
                        && "spotify".equals(m.get("id"))
                        && "GeneralSecurityException".equals(m.get("error"))));

        // resolveForFill must not crash: vetoes as unreadable and records vault.fill_vetoed.
        OwnerVault.FillRequest req = new OwnerVault.FillRequest(
                "vault://login/spotify", "password", "owner_turn:t1", true, false,
                Set.of("com.spotify.music"), "com.spotify.music", null,
                true, true, false);
        try (OwnerVault.FillResolution res = brokenKeyVault.resolveForFill(req)) {
            assertFalse(res.allowed);
            assertEquals("permission_denied", res.vetoReason);
            assertEquals("vault entry unreadable", res.detail);
            assertNull(res.valueChars());
        }
        assertTrue(auditLines.stream().anyMatch(m -> "vault.fill_vetoed".equals(m.get("event"))));
        assertFalse(auditLines.toString().contains("Sup3r-S3cret-Pass!"));

        // put converts the unchecked Keystore error to its declared GeneralSecurityException.
        assertThrows(GeneralSecurityException.class, () -> brokenKeyVault.put(spotifyLogin(), "settings"));
    }
}
