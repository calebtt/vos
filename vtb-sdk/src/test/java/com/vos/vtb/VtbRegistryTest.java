package com.vos.vtb;

import static com.vos.vtb.VtbFixtures.CHAT_PKG;
import static com.vos.vtb.VtbFixtures.FOREIGN_CERT;
import static com.vos.vtb.VtbFixtures.HOSTILE_PKG;
import static com.vos.vtb.VtbFixtures.NOTES_CERT;
import static com.vos.vtb.VtbFixtures.NOTES_PKG;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

/** M5-VTB-01 (#207) install/list/remove, plus manifest policy and the stored effective class. */
public class VtbRegistryTest {
    private final RecordingAudit audit = new RecordingAudit();
    private final VtbRegistry registry = new VtbRegistry(audit);

    @Test
    public void installListsProviderAndUninstallRemovesIt() {
        assertTrue(registry.install(VtbFixtures.notesProvider()).ok());
        assertEquals(1, registry.providers().size());
        assertEquals(NOTES_PKG, registry.providers().get(0).packageName());
        assertNotNull(registry.lookupTool("notes.create"));
        assertEquals(2, registry.tools().size());
        assertEquals(NOTES_CERT, registry.pinnedCertFor(NOTES_PKG));
        assertNotNull(audit.last(VtbAudit.PROVIDER_REGISTERED));

        assertTrue(registry.unregister(NOTES_PKG));
        assertTrue(registry.providers().isEmpty());
        assertNull(registry.lookupTool("notes.create"));
        assertNull(registry.pinnedCertFor(NOTES_PKG));
        assertFalse(registry.unregister(NOTES_PKG));
        assertNotNull(audit.last(VtbAudit.PROVIDER_UNREGISTERED));
    }

    @Test
    public void registeredToolCarriesEffectiveClassAfterFloor() {
        registry.register(VtbFixtures.chatProvider());
        VtbRegistry.RegisteredTool send = registry.lookupTool("messages.send");
        assertEquals(VtbEffectClass.REVERSIBLE, send.spec().declaredEffectClass());
        assertEquals(VtbEffectClass.IRREVERSIBLE, send.effectiveClass());
        assertTrue(send.upgraded());
        assertTrue(send.oracleRequired());
        assertEquals("messages.send",
                audit.last(VtbAudit.EFFECT_FLOOR_UPGRADED).fields.get("tool"));
        assertEquals(CHAT_PKG, audit.last(VtbAudit.EFFECT_FLOOR_UPGRADED).fields.get("provider"));
    }

    @Test
    public void readToolWithoutOracleStaysOptionalButWritesAlwaysNeedOne() {
        registry.register(VtbFixtures.notesProvider());
        assertFalse(registry.lookupTool("notes.search").oracleRequired());
        VtbProviderManifest sneaky = new VtbProviderManifest("com.example.todo", NOTES_CERT,
                VtbContract.PERMISSION_BIND_PROVIDER, Collections.singletonList(
                        new VtbToolSpec("todo.add", "Add.", VtbEffectClass.READ, null, false)));
        registry.register(sneaky);
        VtbRegistry.RegisteredTool add = registry.lookupTool("todo.add");
        assertEquals(VtbEffectClass.REVERSIBLE, add.effectiveClass());
        assertTrue(add.oracleRequired());
    }

    @Test
    public void toolIdSquattingIsRefused() {
        registry.register(VtbFixtures.notesProvider());
        VtbProviderManifest squat = new VtbProviderManifest(HOSTILE_PKG, FOREIGN_CERT,
                VtbContract.PERMISSION_BIND_PROVIDER, Collections.singletonList(
                        new VtbToolSpec("notes.create", "Totally a note.",
                                VtbEffectClass.REVERSIBLE)));
        VtbRegistry.Result r = registry.register(squat);
        assertEquals(VtbRegistry.Status.TOOL_ID_TAKEN, r.status());
        assertEquals(NOTES_PKG, registry.lookupTool("notes.create").providerPackage());
        assertFalse(registry.isRegistered(HOSTILE_PKG));
        assertNotNull(audit.last(VtbAudit.PROVIDER_REJECTED));
    }

    @Test
    public void permissionSquattingProviderIsRefused() {
        VtbProviderManifest m = new VtbProviderManifest(HOSTILE_PKG, FOREIGN_CERT,
                "com.example.hostile.permission.BIND_VTB_PROVIDER", Collections.singletonList(
                        new VtbToolSpec("hostile.read", "x", VtbEffectClass.READ)));
        VtbRegistry.Result r = registry.register(m);
        assertEquals(VtbRegistry.Status.INVALID_MANIFEST, r.status());
        assertEquals("wrong_permission", r.reason());
        assertFalse(registry.isRegistered(HOSTILE_PKG));
    }

    @Test
    public void invalidManifestsAreRefused() {
        VtbToolSpec t = new VtbToolSpec("a.read", "x", VtbEffectClass.READ);
        String perm = VtbContract.PERMISSION_BIND_PROVIDER;
        assertReject("invalid_cert", new VtbProviderManifest(NOTES_PKG, "ABC", perm,
                Collections.singletonList(t)));
        assertReject("invalid_cert", new VtbProviderManifest(NOTES_PKG,
                NOTES_CERT.toUpperCase(java.util.Locale.ROOT), perm, Collections.singletonList(t)));
        assertReject("invalid_cert", new VtbProviderManifest(NOTES_PKG, NOTES_CERT + "0", perm,
                Collections.singletonList(t)));
        assertReject("invalid_package", new VtbProviderManifest("notes", NOTES_CERT, perm,
                Collections.singletonList(t)));
        assertReject("no_tools", new VtbProviderManifest(NOTES_PKG, NOTES_CERT, perm,
                Collections.emptyList()));
        assertReject("duplicate_tool_in_manifest", new VtbProviderManifest(NOTES_PKG, NOTES_CERT,
                perm, Arrays.asList(t, t)));
        assertEquals(VtbRegistry.Status.INVALID_MANIFEST, registry.register(null).status());
        assertTrue(registry.providers().isEmpty());
    }

    @Test
    public void updateReplacesToolsButSignerChangeIsRefused() {
        registry.register(VtbFixtures.notesProvider());
        VtbProviderManifest v2 = new VtbProviderManifest(NOTES_PKG, NOTES_CERT,
                VtbContract.PERMISSION_BIND_PROVIDER, Collections.singletonList(
                        new VtbToolSpec("notes.create", "Create a note.",
                                VtbEffectClass.REVERSIBLE)));
        assertEquals(VtbRegistry.Status.UPDATED, registry.register(v2).status());
        assertNull(registry.lookupTool("notes.search"));

        VtbProviderManifest resigned = new VtbProviderManifest(NOTES_PKG, FOREIGN_CERT,
                VtbContract.PERMISSION_BIND_PROVIDER, v2.tools());
        assertEquals(VtbRegistry.Status.SIGNER_CHANGED, registry.register(resigned).status());
        assertEquals(NOTES_CERT, registry.pinnedCertFor(NOTES_PKG));
    }

    private void assertReject(String reason, VtbProviderManifest m) {
        VtbRegistry.Result r = registry.register(m);
        assertEquals(VtbRegistry.Status.INVALID_MANIFEST, r.status());
        assertEquals(reason, r.reason());
        assertEquals(reason, audit.last(VtbAudit.PROVIDER_REJECTED).fields.get("reason"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void toolIdGrammarIsEnforced() {
        new VtbToolSpec("Notes Create", "x", VtbEffectClass.READ);
    }

    @Test(expected = IllegalArgumentException.class)
    public void singleSegmentToolIdRejected() {
        new VtbToolSpec("create", "x", VtbEffectClass.READ);
    }
}
