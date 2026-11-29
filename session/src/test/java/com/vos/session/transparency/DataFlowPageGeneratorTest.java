package com.vos.session.transparency;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.vos.session.EgressAllowlist;
import com.vos.session.privacy.VendorRetentionCatalog;
import com.vos.session.privacy.VendorRetentionCatalog.VendorRecord;
import com.vos.session.privacy.VendorRetentionCatalog.ZdrStatus;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** Unit tests for {@link DataFlowPageGenerator} (M6-DATA-01 #222, refs #7). */
public final class DataFlowPageGeneratorTest {

    private static final DataFlowRoute XAI_ROUTE = new DataFlowRoute(
            "api.x.ai",
            List.of("voice_turn", "screen_task", "chat"),
            "Transcribed text and redacted screenshots for the active task",
            "Offline grammar for fast tools; disable cloud in Settings");

    private static final VendorRecord EXAMPLE = new VendorRecord(
            "example",
            "Example Vendor",
            "api.example.com",
            "No retention",
            "Not used for training",
            ZdrStatus.CONTRACTUAL,
            null,
            null,
            "2026-11-01");

    private static final DataFlowRoute EXAMPLE_ROUTE = new DataFlowRoute(
            "API.Example.com.",
            List.of("search"),
            "Search query text",
            "Skip web search");

    @Test
    public void defaultCatalogWithXaiRouteIsFullyCovered() {
        DataFlowPageGenerator g = new DataFlowPageGenerator(
                Set.of("api.x.ai"), VendorRetentionCatalog.defaultCatalog(), List.of(XAI_ROUTE));
        DataFlowPageGenerator.VerificationResult r = g.verify();
        assertTrue(r.ok());
        assertTrue(r.undocumentedHosts().isEmpty());
        assertTrue(r.orphanRoutes().isEmpty());
    }

    @Test
    public void allowlistedHostWithoutVendorRecordFailsVerification() {
        DataFlowPageGenerator g = new DataFlowPageGenerator(
                Set.of("api.x.ai", "api.example.com"),
                VendorRetentionCatalog.defaultCatalog(),
                List.of(XAI_ROUTE, EXAMPLE_ROUTE));
        DataFlowPageGenerator.VerificationResult r = g.verify();
        assertFalse(r.ok());
        assertEquals(List.of("api.example.com"), r.undocumentedHosts());
        assertEquals(List.of("api.example.com"), r.hostsMissingVendorRecord());
        assertTrue(r.hostsMissingRoute().isEmpty());
    }

    @Test
    public void allowlistedHostWithoutRouteFailsVerification() {
        DataFlowPageGenerator g = new DataFlowPageGenerator(
                Set.of("api.x.ai", "api.example.com"),
                new VendorRetentionCatalog(List.of(VendorRetentionCatalog.XAI, EXAMPLE)),
                List.of(XAI_ROUTE));
        DataFlowPageGenerator.VerificationResult r = g.verify();
        assertFalse(r.ok());
        assertEquals(List.of("api.example.com"), r.undocumentedHosts());
        assertEquals(List.of("api.example.com"), r.hostsMissingRoute());
        assertTrue(r.hostsMissingVendorRecord().isEmpty());
    }

    @Test
    public void routeForNonAllowlistedHostIsOrphan() {
        DataFlowPageGenerator g = new DataFlowPageGenerator(
                Set.of("api.x.ai"),
                VendorRetentionCatalog.defaultCatalog(),
                List.of(XAI_ROUTE, EXAMPLE_ROUTE));
        DataFlowPageGenerator.VerificationResult r = g.verify();
        assertFalse(r.ok());
        assertTrue(r.undocumentedHosts().isEmpty());
        assertEquals(List.of("api.example.com"), r.orphanRoutes());
    }

    @Test
    public void renderingRefusesUndocumentedHost() {
        DataFlowPageGenerator g = new DataFlowPageGenerator(
                Set.of("api.x.ai", "unknown.example.net"),
                VendorRetentionCatalog.defaultCatalog(),
                List.of(XAI_ROUTE));
        try {
            g.generateMarkdown();
            fail("markdown must refuse undocumented host");
        } catch (DataFlowPageGenerator.UndocumentedEgressException e) {
            assertEquals(List.of("unknown.example.net"), e.result.undocumentedHosts());
        }
        try {
            g.generateJson();
            fail("json must refuse undocumented host");
        } catch (DataFlowPageGenerator.UndocumentedEgressException expected) {
            // ok
        }
    }

    @Test
    public void emptyAllowlistIsTriviallyCoveredAndRendersNoVendors() throws Exception {
        DataFlowPageGenerator g = new DataFlowPageGenerator(
                Set.of(), VendorRetentionCatalog.defaultCatalog(), List.of());
        assertTrue(g.verify().ok());
        assertEquals(0, new JSONObject(g.generateJson()).getJSONArray("vendors").length());
        assertTrue(g.generateMarkdown().contains("Allowlisted hosts: 0"));
    }

    @Test
    public void markdownListsEveryFieldDeterministically() {
        DataFlowPageGenerator g = twoVendorGenerator();
        String md = g.generateMarkdown();
        assertEquals(md, twoVendorGenerator().generateMarkdown());
        // Ordered by host: api.example.com before api.x.ai.
        assertTrue(md.indexOf("`api.example.com`") < md.indexOf("`api.x.ai`"));
        assertTrue(md.contains("## xAI (Grok API) (`api.x.ai`)"));
        assertTrue(md.contains("- Task classes: chat, screen_task, voice_turn"));
        assertTrue(md.contains("- Data sent: Transcribed text and redacted screenshots"));
        assertTrue(md.contains("- Local-only alternative: Offline grammar"));
        assertTrue(md.contains("- Retention: " + VendorRetentionCatalog.XAI.retentionPolicy()));
        assertTrue(md.contains("- Training use: API traffic not used for model training"));
        assertTrue(md.contains("- Zero data retention: SUPPORTED_REQUESTED (header `x-zero-data-retention: true`)"));
        assertTrue(md.contains("- Zero data retention: CONTRACTUAL (header `x-zero-data-retention: not sent`)"));
        assertTrue(md.contains("- Policy source date: 2026-10-18"));
        assertTrue(md.contains("- Policy source date: 2026-11-01"));
    }

    @Test
    public void jsonListsEveryFieldDeterministically() throws Exception {
        String json = twoVendorGenerator().generateJson();
        assertEquals(json, twoVendorGenerator().generateJson());
        JSONObject root = new JSONObject(json);
        assertEquals("vos.dataflow.v1", root.getString("schema"));
        JSONArray vendors = root.getJSONArray("vendors");
        assertEquals(2, vendors.length());
        assertEquals("api.example.com", vendors.getJSONObject(0).getString("host"));
        JSONObject x = vendors.getJSONObject(1);
        assertEquals("api.x.ai", x.getString("host"));
        assertEquals("xai", x.getString("vendor_id"));
        assertEquals("xAI (Grok API)", x.getString("display_name"));
        JSONArray classes = x.getJSONArray("task_classes");
        assertEquals("chat", classes.getString(0));
        assertEquals("screen_task", classes.getString(1));
        assertEquals("voice_turn", classes.getString(2));
        assertEquals(XAI_ROUTE.dataSentSummary(), x.getString("data_sent"));
        assertEquals(XAI_ROUTE.localOnlyAlternative(), x.getString("local_only_alternative"));
        assertEquals(VendorRetentionCatalog.XAI.retentionPolicy(), x.getString("retention_policy"));
        assertEquals(VendorRetentionCatalog.XAI.trainingUsePolicy(), x.getString("training_use_policy"));
        assertEquals("SUPPORTED_REQUESTED", x.getString("zdr_status"));
        assertEquals("x-zero-data-retention", x.getString("zdr_header_name"));
        assertEquals("true", x.getString("zdr_header_value"));
        assertEquals("2026-10-18", x.getString("source_date"));
    }

    @Test
    public void jsonEscapesSpecialCharacters() throws Exception {
        DataFlowRoute tricky = new DataFlowRoute(
                "api.x.ai", List.of("a\"b"), "line1\nline2 \\ \t end", "none");
        DataFlowPageGenerator g = new DataFlowPageGenerator(
                Set.of("api.x.ai"), VendorRetentionCatalog.defaultCatalog(), List.of(tricky));
        JSONObject x = new JSONObject(g.generateJson()).getJSONArray("vendors").getJSONObject(0);
        assertEquals("line1\nline2 \\ \t end", x.getString("data_sent"));
        assertEquals("a\"b", x.getJSONArray("task_classes").getString(0));
        assertFalse(g.generateMarkdown().contains("line1\nline2"));
    }

    @Test
    public void fromAllowlistUsesOnlyHostsTheAllowlistAdmits() {
        EgressAllowlist allowlist = new EgressAllowlist(Set.of("API.X.AI."));
        DataFlowPageGenerator g = DataFlowPageGenerator.fromAllowlist(
                allowlist,
                Set.of("api.x.ai", "*.example.com"),
                VendorRetentionCatalog.defaultCatalog(),
                List.of(XAI_ROUTE));
        assertEquals(List.of("api.x.ai"), g.hosts());
        assertTrue(g.verify().ok());
    }

    @Test
    public void fromAllowlistFlagsUndocumentedAdmittedHost() {
        EgressAllowlist allowlist = new EgressAllowlist(Set.of("api.x.ai", "telemetry.example.org"));
        DataFlowPageGenerator g = DataFlowPageGenerator.fromAllowlist(
                allowlist,
                Set.of("api.x.ai", "telemetry.example.org"),
                VendorRetentionCatalog.defaultCatalog(),
                List.of(XAI_ROUTE));
        DataFlowPageGenerator.VerificationResult r = g.verify();
        assertFalse(r.ok());
        assertEquals(List.of("telemetry.example.org"), r.undocumentedHosts());
    }

    @Test
    public void duplicateRoutesAreRejected() {
        try {
            new DataFlowPageGenerator(
                    Set.of("api.x.ai"), VendorRetentionCatalog.defaultCatalog(), List.of(XAI_ROUTE, XAI_ROUTE));
            fail();
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    @Test
    public void routeValidation() {
        assertRejects(() -> new DataFlowRoute("*.x.ai", List.of("chat"), "d", "l"));
        assertRejects(() -> new DataFlowRoute(" ", List.of("chat"), "d", "l"));
        assertRejects(() -> new DataFlowRoute("api.x.ai", List.of(), "d", "l"));
        assertRejects(() -> new DataFlowRoute("api.x.ai", List.of(" "), "d", "l"));
        assertRejects(() -> new DataFlowRoute("api.x.ai", List.of("chat"), "", "l"));
        assertRejects(() -> new DataFlowRoute("api.x.ai", List.of("chat"), "d", null));
        assertEquals("api.example.com", EXAMPLE_ROUTE.host());
    }

    @Test
    public void fromAllowlistDirectEnumeratesLiveAllowlistHostsWithoutDrift() {
        EgressAllowlist allowlist = new EgressAllowlist(Set.of("api.x.ai", "undocumented.example.net"));
        DataFlowPageGenerator gen = DataFlowPageGenerator.fromAllowlist(
                allowlist, VendorRetentionCatalog.defaultCatalog(), List.of(XAI_ROUTE));
        DataFlowPageGenerator.VerificationResult r = gen.verify();
        assertFalse(r.ok());
        assertEquals(List.of("undocumented.example.net"), r.undocumentedHosts());
        assertEquals(Set.of("api.x.ai", "undocumented.example.net"), allowlist.hosts());
    }

    private static DataFlowPageGenerator twoVendorGenerator() {
        return new DataFlowPageGenerator(
                Set.of("api.x.ai", "api.example.com"),
                new VendorRetentionCatalog(List.of(VendorRetentionCatalog.XAI, EXAMPLE)),
                List.of(XAI_ROUTE, EXAMPLE_ROUTE));
    }

    private static void assertRejects(Runnable r) {
        try {
            r.run();
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }
}
