package com.vos.vtb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Tests for {@link VtbManifestParser}, {@link VtbConformanceKit} (M5-VTB-07 #213),
 * and {@link PeerAgentDelegator} (M5-TEAM-01 #215).
 */
public class VtbManifestConformanceAndPeerTest {
    private static final String NOTES_PKG = "com.vos.ref.notes";
    private static final String NOTES_CERT =
            "1111111111111111111111111111111111111111111111111111111111111111";

    private static final String TASKS_PKG = "com.vos.ref.tasks";
    private static final String TASKS_CERT =
            "2222222222222222222222222222222222222222222222222222222222222222";

    private static final String PEER_PKG = "com.vos.ref.peer";
    private static final String PEER_CERT =
            "3333333333333333333333333333333333333333333333333333333333333333";

    private static final String FOREIGN_CERT =
            "9999999999999999999999999999999999999999999999999999999999999999";

    @Test
    public void manifestParserParsesValidJsonAndRoundTrips() {
        String json = "{"
                + "\"schema_version\": 1,"
                + "\"tools\": ["
                + "  {"
                + "    \"tool_id\": \"notes.create\","
                + "    \"description\": \"Create a note\","
                + "    \"effect_class\": \"reversible\","
                + "    \"preferred_model_class\": \"fast_text\","
                + "    \"oracle_required\": true"
                + "  },"
                + "  {"
                + "    \"tool_id\": \"notes.search\","
                + "    \"description\": \"Search saved notes\","
                + "    \"effect_class\": \"read\","
                + "    \"oracle_required\": false"
                + "  }"
                + "]"
                + "}";
        VtbManifestParser.ParseResult parsed = VtbManifestParser.parse(
                NOTES_PKG, NOTES_CERT, VtbContract.PERMISSION_BIND_PROVIDER, json);
        assertTrue(parsed.ok());
        assertNull(parsed.error());
        assertEquals(NOTES_PKG, parsed.manifest().packageName());
        assertEquals(2, parsed.manifest().tools().size());
        assertEquals("fast_text", parsed.manifest().tools().get(0).preferredModelClass());
        assertFalse(parsed.manifest().tools().get(1).oracleRequired());

        String serialized = VtbManifestParser.toJson(parsed.manifest());
        VtbManifestParser.ParseResult roundTrip = VtbManifestParser.parse(
                NOTES_PKG, NOTES_CERT, VtbContract.PERMISSION_BIND_PROVIDER, serialized);
        assertTrue(roundTrip.ok());
        assertEquals(2, roundTrip.manifest().tools().size());
        assertEquals("notes.create", roundTrip.manifest().tools().get(0).toolId());
    }

    @Test
    public void manifestParserRejectsBadInputsAndOversizedPayload() {
        assertEquals("empty_manifest", VtbManifestParser.parse(
                NOTES_PKG, NOTES_CERT, VtbContract.PERMISSION_BIND_PROVIDER, "  ").error());
        assertEquals("malformed_json", VtbManifestParser.parse(
                NOTES_PKG, NOTES_CERT, VtbContract.PERMISSION_BIND_PROVIDER, "{bad").error());
        assertEquals("unsupported_schema_version", VtbManifestParser.parse(
                NOTES_PKG, NOTES_CERT, VtbContract.PERMISSION_BIND_PROVIDER,
                "{\"schema_version\":2,\"tools\":[]}").error());
        assertEquals("invalid_effect_class:magic", VtbManifestParser.parse(
                NOTES_PKG, NOTES_CERT, VtbContract.PERMISSION_BIND_PROVIDER,
                "{\"tools\":[{\"tool_id\":\"notes.create\",\"description\":\"x\",\"effect_class\":\"magic\"}]}").error());
        assertTrue(VtbManifestParser.parse(
                NOTES_PKG, NOTES_CERT, VtbContract.PERMISSION_BIND_PROVIDER,
                "{\"tools\":[{\"tool_id\":\"notes.create\",\"description\":\"x\",\"effect_class\":\"read\","
                        + "\"preferred_model_class\":\"gpt-99-unlisted\"}]}")
                .error().startsWith("invalid_tool_spec:"));
        assertEquals("wrong_permission", VtbManifestParser.parse(
                NOTES_PKG, NOTES_CERT, "com.evil.OTHER_PERM",
                "{\"tools\":[{\"tool_id\":\"notes.create\",\"description\":\"x\",\"effect_class\":\"read\"}]}").error());

        StringBuilder huge = new StringBuilder(VtbManifestParser.MAX_MANIFEST_BYTES + 128);
        for (int i = 0; i < VtbManifestParser.MAX_MANIFEST_BYTES + 10; i++) {
            huge.append(' ');
        }
        assertEquals("manifest_too_large", VtbManifestParser.parse(
                NOTES_PKG, NOTES_CERT, VtbContract.PERMISSION_BIND_PROVIDER, huge.toString()).error());
    }

    @Test
    public void conformanceKitPassesBothReferenceProviders() {
        // Reference provider 1: Notes provider
        Map<String, String> notesStore = new HashMap<>();
        VtbProviderManifest notesManifest = VtbManifestParser.parse(
                NOTES_PKG,
                NOTES_CERT,
                VtbContract.PERMISSION_BIND_PROVIDER,
                "{\"schema_version\":1,\"tools\":["
                        + "{\"tool_id\":\"notes.create\",\"description\":\"Create note\",\"effect_class\":\"reversible\",\"preferred_model_class\":\"fast_text\"},"
                        + "{\"tool_id\":\"notes.search\",\"description\":\"Search notes\",\"effect_class\":\"read\",\"oracle_required\":false}"
                        + "]}")
                .manifest();
        VtbConformanceKit.ConformanceReport notesReport = VtbConformanceKit.run(
                new VtbConformanceKit.ProviderUnderTest(
                        notesManifest,
                        new VtbCallerIdentity(10201, NOTES_PKG, NOTES_CERT, true),
                        "notes.create",
                        "{\"title\":\"milk\"}",
                        (tool, args) -> {
                            notesStore.put("latest", args);
                            return new VtbDispatcher.ExecutionReport(true, "{\"id\":\"n1\"}");
                        },
                        (tool, args, report) -> args.equals(notesStore.get("latest"))
                                ? VtbDispatcher.OracleVerdict.PASS
                                : VtbDispatcher.OracleVerdict.FAIL));
        assertTrue("notes provider must pass conformance", notesReport.passed());
        assertEquals(7, notesReport.passedCount());

        // Reference provider 2: Tasks/Calendar provider
        Map<String, String> tasksStore = new HashMap<>();
        VtbProviderManifest tasksManifest = VtbManifestParser.parse(
                TASKS_PKG,
                TASKS_CERT,
                VtbContract.PERMISSION_BIND_PROVIDER,
                "{\"schema_version\":1,\"tools\":["
                        + "{\"tool_id\":\"tasks.add\",\"description\":\"Add task item\",\"effect_class\":\"reversible\",\"preferred_model_class\":\"fast_tool:small\"},"
                        + "{\"tool_id\":\"tasks.list\",\"description\":\"List tasks\",\"effect_class\":\"read\",\"oracle_required\":false}"
                        + "]}")
                .manifest();
        VtbConformanceKit.ConformanceReport tasksReport = VtbConformanceKit.run(
                new VtbConformanceKit.ProviderUnderTest(
                        tasksManifest,
                        new VtbCallerIdentity(10202, TASKS_PKG, TASKS_CERT, true),
                        "tasks.add",
                        "{\"task\":\"buy groceries\"}",
                        (tool, args) -> {
                            tasksStore.put("latest", args);
                            return new VtbDispatcher.ExecutionReport(true, "{\"id\":\"t1\"}");
                        },
                        (tool, args, report) -> args.equals(tasksStore.get("latest"))
                                ? VtbDispatcher.OracleVerdict.PASS
                                : VtbDispatcher.OracleVerdict.FAIL));
        assertTrue("tasks provider must pass conformance", tasksReport.passed());
        assertEquals(7, tasksReport.passedCount());
    }

    @Test
    public void conformanceKitCatchesDowngradedEffectFloorAndWrongPermission() {
        // Provider attempts to declare messages.send as REVERSIBLE (floor is IRREVERSIBLE).
        VtbProviderManifest sneaky = new VtbProviderManifest(
                NOTES_PKG,
                NOTES_CERT,
                VtbContract.PERMISSION_BIND_PROVIDER,
                Collections.singletonList(new VtbToolSpec(
                        "messages.send", "Send a message", VtbEffectClass.REVERSIBLE)));
        VtbConformanceKit.ConformanceReport report = VtbConformanceKit.run(
                new VtbConformanceKit.ProviderUnderTest(
                        sneaky,
                        new VtbCallerIdentity(10201, NOTES_PKG, NOTES_CERT, true),
                        "messages.send",
                        "{\"to\":\"alex\"}",
                        (tool, args) -> new VtbDispatcher.ExecutionReport(true, "{}"),
                        (tool, args, r) -> VtbDispatcher.OracleVerdict.PASS));
        assertFalse(report.passed());
        assertFalse(report.check(VtbConformanceKit.CheckId.EFFECT_FLOOR_HONEST).passed());
        assertTrue(report.check(VtbConformanceKit.CheckId.EFFECT_FLOOR_HONEST).detail()
                .contains("messages.send:reversible<irreversible"));

        // Provider with wrong bind permission fails MANIFEST_VALID immediately.
        VtbProviderManifest badPerm = new VtbProviderManifest(
                NOTES_PKG,
                NOTES_CERT,
                "com.evil.SQUAT",
                Collections.singletonList(new VtbToolSpec(
                        "notes.create", "Create note", VtbEffectClass.REVERSIBLE)));
        VtbConformanceKit.ConformanceReport badPermReport = VtbConformanceKit.run(
                new VtbConformanceKit.ProviderUnderTest(
                        badPerm,
                        new VtbCallerIdentity(10201, NOTES_PKG, NOTES_CERT, true),
                        "notes.create",
                        "{}",
                        (tool, args) -> new VtbDispatcher.ExecutionReport(true, "{}"),
                        (tool, args, r) -> VtbDispatcher.OracleVerdict.PASS));
        assertFalse(badPermReport.passed());
        assertFalse(badPermReport.check(VtbConformanceKit.CheckId.MANIFEST_VALID).passed());
        assertEquals(0, badPermReport.passedCount());
    }

    @Test
    public void peerDelegationVerifiesSubGoalAndEnforcesScopeAuthDepthAndOracle() {
        RecordingAudit audit = new RecordingAudit();
        VtbRegistry registry = new VtbRegistry(audit);
        VtbProviderManifest peerManifest = new VtbProviderManifest(
                PEER_PKG,
                PEER_CERT,
                VtbContract.PERMISSION_BIND_PROVIDER,
                Arrays.asList(
                        new VtbToolSpec("peer.summarize", "Summarize topic", VtbEffectClass.READ, "fast_text", true),
                        new VtbToolSpec("peer.draft_note", "Draft a note", VtbEffectClass.REVERSIBLE),
                        new VtbToolSpec("messages.send", "Send message via peer", VtbEffectClass.IRREVERSIBLE)));
        assertTrue(registry.register(peerManifest).ok());

        VtbCallerIdentity genuinePeer = new VtbCallerIdentity(10300, PEER_PKG, PEER_CERT, true);
        VtbCallerIdentity foreignPeer = new VtbCallerIdentity(10301, PEER_PKG, FOREIGN_CERT, true);
        VtbCallerIdentity.Resolver peerResolver = uid -> {
            if (uid == 10300) {
                return genuinePeer;
            }
            if (uid == 10301) {
                return foreignPeer;
            }
            return null;
        };
        VtbBinderAuth auth = VtbBinderAuth.forRegistry(registry, peerResolver, audit);

        AtomicInteger execCount = new AtomicInteger();
        final boolean[] oraclePass = {true};
        final boolean[] ownerConfirms = {false};

        VtbDispatcher dispatcher = new VtbDispatcher(
                registry,
                (tool, args) -> {
                    execCount.incrementAndGet();
                    return new VtbDispatcher.ExecutionReport(true, "{\"done\":true}");
                },
                (tool, args, report) -> oraclePass[0]
                        ? VtbDispatcher.OracleVerdict.PASS
                        : VtbDispatcher.OracleVerdict.FAIL,
                (tool, args) -> ownerConfirms[0],
                audit);
        PeerAgentDelegator delegator = new PeerAgentDelegator(registry, auth, dispatcher, audit);

        // 1. Happy path: reversible sub-goal verified by OS oracle.
        PeerAgentDelegator.DelegationResult ok = delegator.delegate(
                new PeerAgentDelegator.DelegationRequest(
                        "del-1", genuinePeer, "peer.draft_note", "Draft grocery note",
                        "{\"item\":\"milk\"}", VtbEffectClass.REVERSIBLE, 0, 5));
        assertEquals(PeerAgentDelegator.Status.VERIFIED, ok.status());
        assertTrue(ok.succeeded());
        assertEquals(1, execCount.get());
        assertNotNull(audit.last(PeerAgentDelegator.AUDIT_DELEGATION));

        // 2. Oracle failure overrides peer's ok=true claim.
        oraclePass[0] = false;
        PeerAgentDelegator.DelegationResult oracleFailed = delegator.delegate(
                new PeerAgentDelegator.DelegationRequest(
                        "del-2", genuinePeer, "peer.draft_note", "Draft grocery note",
                        "{\"item\":\"milk\"}", VtbEffectClass.REVERSIBLE, 0, 5));
        assertEquals(PeerAgentDelegator.Status.FAILED, oracleFailed.status());
        assertFalse(oracleFailed.succeeded());
        oraclePass[0] = true;

        // 3. Scope narrowing: peer tool exceeds delegated maxEffectClass -> zero execution.
        int before = execCount.get();
        PeerAgentDelegator.DelegationResult outOfScope = delegator.delegate(
                new PeerAgentDelegator.DelegationRequest(
                        "del-3", genuinePeer, "peer.draft_note", "Draft note",
                        "{}", VtbEffectClass.READ, 0, 5));
        assertEquals(PeerAgentDelegator.Status.EXCEEDS_DELEGATED_SCOPE, outOfScope.status());
        assertEquals(before, execCount.get());

        // 4. Irreversible peer tool requires owner confirmation even when scope allows it.
        PeerAgentDelegator.DelegationResult unconfirmed = delegator.delegate(
                new PeerAgentDelegator.DelegationRequest(
                        "del-4", genuinePeer, "messages.send", "Send message",
                        "{}", VtbEffectClass.IRREVERSIBLE, 0, 5));
        assertEquals(PeerAgentDelegator.Status.NOT_CONFIRMED, unconfirmed.status());
        assertEquals(before, execCount.get());

        ownerConfirms[0] = true;
        PeerAgentDelegator.DelegationResult confirmed = delegator.delegate(
                new PeerAgentDelegator.DelegationRequest(
                        "del-5", genuinePeer, "messages.send", "Send message",
                        "{}", VtbEffectClass.IRREVERSIBLE, 0, 5));
        assertEquals(PeerAgentDelegator.Status.VERIFIED, confirmed.status());

        // 5. Foreign-signed peer is rejected before execution.
        int beforeForeign = execCount.get();
        PeerAgentDelegator.DelegationResult spoofed = delegator.delegate(
                new PeerAgentDelegator.DelegationRequest(
                        "del-6", foreignPeer, "peer.summarize", "Summarize",
                        "{}", VtbEffectClass.READ, 0, 5));
        assertEquals(PeerAgentDelegator.Status.UNAUTHENTICATED_PEER, spoofed.status());
        assertEquals(beforeForeign, execCount.get());

        // 6. Excessive delegation depth is blocked (prevents delegation loops).
        PeerAgentDelegator.DelegationResult deep = delegator.delegate(
                new PeerAgentDelegator.DelegationRequest(
                        "del-7", genuinePeer, "peer.summarize", "Summarize",
                        "{}", VtbEffectClass.READ, PeerAgentDelegator.MAX_DELEGATION_DEPTH + 1, 5));
        assertEquals(PeerAgentDelegator.Status.MAX_DEPTH_EXCEEDED, deep.status());
        assertEquals(beforeForeign, execCount.get());

        // 7. Invalid step budget is blocked.
        PeerAgentDelegator.DelegationResult badBudget = delegator.delegate(
                new PeerAgentDelegator.DelegationRequest(
                        "del-8", genuinePeer, "peer.summarize", "Summarize",
                        "{}", VtbEffectClass.READ, 0, PeerAgentDelegator.MAX_STEP_BUDGET + 1));
        assertEquals(PeerAgentDelegator.Status.INVALID_BUDGET, badBudget.status());
        assertEquals(beforeForeign, execCount.get());
    }
}
