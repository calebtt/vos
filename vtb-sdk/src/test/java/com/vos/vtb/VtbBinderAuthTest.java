package com.vos.vtb;

import static com.vos.vtb.VtbFixtures.AGENT_CERT;
import static com.vos.vtb.VtbFixtures.AGENT_PKG;
import static com.vos.vtb.VtbFixtures.FOREIGN_CERT;
import static com.vos.vtb.VtbFixtures.HOSTILE_PKG;
import static com.vos.vtb.VtbFixtures.NOTES_CERT;
import static com.vos.vtb.VtbFixtures.NOTES_PKG;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.util.HashMap;
import java.util.Map;
import org.junit.Before;
import org.junit.Test;

/** M5-VTB-03 (#209): foreign-signed binders and permission squatters are refused. */
public class VtbBinderAuthTest {
    private final RecordingAudit audit = new RecordingAudit();
    private final Map<Integer, VtbCallerIdentity> uids = new HashMap<>();
    private final VtbCallerIdentity.Resolver resolver = uids::get;
    private VtbRegistry registry;

    @Before
    public void setUp() {
        registry = new VtbRegistry(VtbAudit.NONE);
        registry.register(VtbFixtures.notesProvider());
    }

    @Test
    public void registeredProviderWithPinnedSignerAccepted() {
        uids.put(10100, new VtbCallerIdentity(10100, NOTES_PKG, NOTES_CERT, false));
        VtbBinderAuth auth = VtbBinderAuth.forRegistry(registry, resolver, audit);
        assertEquals(VtbBinderAuth.Status.OK, auth.authorize(10100, NOTES_PKG));
        assertNotNull(audit.last(VtbAudit.AUTH_OK));
    }

    @Test
    public void foreignSignedBinderRefused() {
        uids.put(10101, new VtbCallerIdentity(10101, NOTES_PKG, FOREIGN_CERT, false));
        VtbBinderAuth auth = VtbBinderAuth.forRegistry(registry, resolver, audit);
        assertEquals(VtbBinderAuth.Status.FOREIGN_SIGNATURE, auth.authorize(10101, NOTES_PKG));
        assertEquals("FOREIGN_SIGNATURE", audit.last(VtbAudit.AUTH_REFUSED).fields.get("status"));
    }

    @Test
    public void mismatchedPackageUnknownUidAndUnregisteredRefused() {
        uids.put(10102, new VtbCallerIdentity(10102, HOSTILE_PKG, NOTES_CERT, true));
        VtbBinderAuth auth = VtbBinderAuth.forRegistry(registry, resolver, audit);
        assertEquals(VtbBinderAuth.Status.PACKAGE_MISMATCH, auth.authorize(10102, NOTES_PKG));
        assertEquals(VtbBinderAuth.Status.UNKNOWN_CALLER, auth.authorize(99999, NOTES_PKG));
        assertEquals(VtbBinderAuth.Status.NOT_REGISTERED, auth.authorize(10102, HOSTILE_PKG));
        assertEquals(3, audit.named(VtbAudit.AUTH_REFUSED).size());
    }

    @Test
    public void resolverExceptionFailsClosed() {
        VtbBinderAuth auth = VtbBinderAuth.forRegistry(registry, uid -> {
            throw new SecurityException("boom");
        }, audit);
        assertEquals(VtbBinderAuth.Status.UNKNOWN_CALLER, auth.authorize(1, NOTES_PKG));
        assertNotNull(audit.last(VtbAudit.AUTH_REFUSED));
    }

    @Test
    public void providerSideAcceptsOnlyRealOsAgent() {
        VtbBinderAuth sdk = VtbBinderAuth.forOsAgent(AGENT_PKG, AGENT_CERT, resolver, audit);
        uids.put(1000, new VtbCallerIdentity(1000, AGENT_PKG, AGENT_CERT, true));
        assertEquals(VtbBinderAuth.Status.OK, sdk.authorize(1000, AGENT_PKG));
    }

    @Test
    public void permissionSquatterWithoutGrantRefused() {
        // Hostile app that defined BIND_VTB_PROVIDER first: same package name claim is
        // impossible, so it shows up either foreign-signed or without the privileged grant.
        VtbBinderAuth sdk = VtbBinderAuth.forOsAgent(AGENT_PKG, AGENT_CERT, resolver, audit);
        uids.put(1001, new VtbCallerIdentity(1001, AGENT_PKG, AGENT_CERT, false));
        assertEquals(VtbBinderAuth.Status.PERMISSION_MISSING, sdk.authorize(1001, AGENT_PKG));
        uids.put(1002, new VtbCallerIdentity(1002, AGENT_PKG, FOREIGN_CERT, true));
        assertEquals(VtbBinderAuth.Status.FOREIGN_SIGNATURE, sdk.authorize(1002, AGENT_PKG));
        uids.put(1003, new VtbCallerIdentity(1003, HOSTILE_PKG, FOREIGN_CERT, true));
        assertEquals(VtbBinderAuth.Status.PACKAGE_MISMATCH, sdk.authorize(1003, AGENT_PKG));
        assertEquals(3, audit.named(VtbAudit.AUTH_REFUSED).size());
    }

    @Test
    public void certComparisonNormalizesColonsAndCase() {
        String colon = NOTES_CERT.toUpperCase(java.util.Locale.ROOT).replaceAll("(..)(?!$)", "$1:");
        uids.put(10103, new VtbCallerIdentity(10103, NOTES_PKG, colon, false));
        assertEquals(VtbBinderAuth.Status.OK,
                VtbBinderAuth.forRegistry(registry, resolver, audit).authorize(10103, NOTES_PKG));
    }

    @Test(expected = IllegalArgumentException.class)
    public void badAgentPinRejected() {
        VtbBinderAuth.forOsAgent(AGENT_PKG, "nothex", resolver, audit);
    }
}
