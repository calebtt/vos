package com.vos.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.session.transparency.DataFlowPageGenerator;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/**
 * Verifies {@link SessionApp}'s live {@link Egress#HOSTS_V0} allowlist has 100% documented
 * coverage in {@link DataFlowPageGenerator} (M6-DATA-01 #222).
 */
public final class SessionTransparencyWiringTest {

    @Test
    public void liveEgressHostsV0ProducesVerifiedDataFlowPage() {
        EgressAllowlist allowlist = new EgressAllowlist(Egress.HOSTS_V0);
        DataFlowPageGenerator gen = SessionApp.buildDataFlowPage(allowlist);

        DataFlowPageGenerator.VerificationResult verification = gen.verify();
        assertTrue("live HOSTS_V0 must be 100% documented: " + verification, verification.ok());
        assertEquals(List.of("api.x.ai"), gen.hosts());

        String md = gen.generateMarkdown();
        assertTrue(md.contains("api.x.ai"));
        assertTrue(md.contains("chat_voice"));
        assertTrue(md.contains("x-zero-data-retention"));

        String json = gen.generateJson();
        assertTrue(json.contains("\"schema\":\"vos.dataflow.v1\""));
        assertTrue(json.contains("\"host\":\"api.x.ai\""));
    }

    @Test
    public void undocumentedHostAddedToAllowlistFailsVerification() {
        EgressAllowlist drifted = new EgressAllowlist(Set.of("api.x.ai", "analytics.undocumented.example"));
        DataFlowPageGenerator gen = SessionApp.buildDataFlowPage(drifted);

        DataFlowPageGenerator.VerificationResult verification = gen.verify();
        assertFalse(verification.ok());
        assertEquals(List.of("analytics.undocumented.example"), verification.undocumentedHosts());
    }
}
