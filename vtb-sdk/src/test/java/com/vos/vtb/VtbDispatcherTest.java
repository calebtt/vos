package com.vos.vtb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;

/** M5-VTB-02 (#208): oracle over confession; confirmation before irreversible effects. */
public class VtbDispatcherTest {
    private final RecordingAudit audit = new RecordingAudit();
    private final AtomicInteger executions = new AtomicInteger();
    private final VtbDispatcher.ToolExecutor okExecutor = (tool, args) -> {
        executions.incrementAndGet();
        return new VtbDispatcher.ExecutionReport(true, "{\"noteId\":\"n1\"}");
    };
    private VtbRegistry registry;

    @Before
    public void setUp() {
        registry = new VtbRegistry(VtbAudit.NONE);
        registry.register(VtbFixtures.notesProvider());
        registry.register(VtbFixtures.chatProvider());
    }

    private VtbDispatcher dispatcher(VtbDispatcher.ToolExecutor ex, VtbDispatcher.ToolOracle o,
            VtbDispatcher.ConfirmationGate g) {
        return new VtbDispatcher(registry, ex, o, g, audit);
    }

    @Test
    public void oraclePassIsVerified() {
        VtbDispatcher.Result r = dispatcher(okExecutor,
                (t, a, rep) -> VtbDispatcher.OracleVerdict.PASS, null)
                .invoke("notes.create", "{\"body\":\"milk\"}");
        assertEquals(VtbDispatcher.Status.VERIFIED, r.status());
        assertEquals("{\"noteId\":\"n1\"}", r.outputJson());
    }

    @Test
    public void providerOkButOracleFailsIsNeverVerified() {
        VtbDispatcher.Result r = dispatcher(okExecutor,
                (t, a, rep) -> VtbDispatcher.OracleVerdict.FAIL, null)
                .invoke("notes.create", "{}");
        assertEquals(VtbDispatcher.Status.FAILED, r.status());
        assertEquals(1, executions.get());
        RecordingAudit.Event e = audit.last(VtbAudit.ORACLE_MISMATCH);
        assertNotNull(e);
        assertEquals("ok", e.fields.get("providerSaid"));
    }

    @Test
    public void oracleThrowsIsFailed() {
        VtbDispatcher.Result r = dispatcher(okExecutor, (t, a, rep) -> {
            throw new IllegalStateException("content provider gone");
        }, null).invoke("notes.create", "{}");
        assertEquals(VtbDispatcher.Status.FAILED, r.status());
        assertEquals("oracle_threw", r.reason());
    }

    @Test
    public void oracleCannotObserveOrMissingIsUnverified() {
        assertEquals(VtbDispatcher.Status.UNVERIFIED, dispatcher(okExecutor,
                (t, a, rep) -> VtbDispatcher.OracleVerdict.CANNOT_OBSERVE, null)
                .invoke("notes.create", "{}").status());
        assertEquals(VtbDispatcher.Status.UNVERIFIED, dispatcher(okExecutor,
                (t, a, rep) -> null, null).invoke("notes.create", "{}").status());
        assertEquals(VtbDispatcher.Status.UNVERIFIED,
                dispatcher(okExecutor, null, null).invoke("notes.create", "{}").status());
    }

    @Test
    public void noOracleOutcomeEverYieldsVerifiedExceptPass() {
        for (VtbDispatcher.OracleVerdict v : VtbDispatcher.OracleVerdict.values()) {
            if (v == VtbDispatcher.OracleVerdict.PASS) {
                continue;
            }
            assertNotEquals(VtbDispatcher.Status.VERIFIED,
                    dispatcher(okExecutor, (t, a, rep) -> v, null)
                            .invoke("notes.create", "{}").status());
        }
    }

    @Test
    public void providerFailureOrThrowIsFailedAndOracleNotTrustedToRescue() {
        VtbDispatcher.ToolOracle pass = (t, a, rep) -> VtbDispatcher.OracleVerdict.PASS;
        assertEquals(VtbDispatcher.Status.FAILED, dispatcher(
                (t, a) -> new VtbDispatcher.ExecutionReport(false, null), pass, null)
                .invoke("notes.create", "{}").status());
        assertEquals(VtbDispatcher.Status.FAILED, dispatcher((t, a) -> {
            throw new java.io.IOException("dead binder");
        }, pass, null).invoke("notes.create", "{}").status());
        assertEquals(VtbDispatcher.Status.FAILED, dispatcher((t, a) -> null, pass, null)
                .invoke("notes.create", "{}").status());
    }

    @Test
    public void readToolWithoutOracleIsCompletedNotVerified() {
        VtbDispatcher.Result r = dispatcher(okExecutor, null, null).invoke("notes.search", "{}");
        assertEquals(VtbDispatcher.Status.COMPLETED, r.status());
    }

    @Test
    public void upgradedSendNeedsConfirmationAndRunsNothingWithoutIt() {
        VtbDispatcher.ToolOracle pass = (t, a, rep) -> VtbDispatcher.OracleVerdict.PASS;
        // No gate.
        VtbDispatcher.Result r = dispatcher(okExecutor, pass, null).invoke("messages.send", "{}");
        assertEquals(VtbDispatcher.Status.NOT_CONFIRMED, r.status());
        assertEquals(VtbEffectClass.IRREVERSIBLE, r.effectiveClass());
        // Gate says no.
        assertEquals(VtbDispatcher.Status.NOT_CONFIRMED,
                dispatcher(okExecutor, pass, (t, a) -> false).invoke("messages.send", "{}")
                        .status());
        // Gate throws.
        assertEquals(VtbDispatcher.Status.NOT_CONFIRMED, dispatcher(okExecutor, pass, (t, a) -> {
            throw new RuntimeException("trusted path unavailable");
        }).invoke("messages.send", "{}").status());
        assertEquals(0, executions.get());
        assertEquals(3, audit.named(VtbAudit.CONFIRMATION_REFUSED).size());

        // Gate says yes.
        assertEquals(VtbDispatcher.Status.VERIFIED,
                dispatcher(okExecutor, pass, (t, a) -> true).invoke("messages.send", "{}")
                        .status());
        assertEquals(1, executions.get());
    }

    @Test
    public void catastrophicNeedsConfirmation() {
        registry.register(new VtbProviderManifest("com.example.bank", VtbFixtures.repeat('d'),
                VtbContract.PERMISSION_BIND_PROVIDER, Collections.singletonList(
                        new VtbToolSpec("bank.transfer", "Move money.", VtbEffectClass.READ))));
        VtbDispatcher.Result r = dispatcher(okExecutor,
                (t, a, rep) -> VtbDispatcher.OracleVerdict.PASS, null)
                .invoke("bank.transfer", "{}");
        assertEquals(VtbDispatcher.Status.NOT_CONFIRMED, r.status());
        assertEquals(VtbEffectClass.CATASTROPHIC, r.effectiveClass());
        assertEquals(0, executions.get());
    }

    @Test
    public void reversibleRunsWithoutGate() {
        dispatcher(okExecutor, (t, a, rep) -> VtbDispatcher.OracleVerdict.PASS, (t, a) -> {
            throw new AssertionError("gate must not be asked for reversible");
        }).invoke("notes.create", "{}");
        assertEquals(1, executions.get());
    }

    @Test
    public void unknownToolRunsNothing() {
        assertEquals(VtbDispatcher.Status.UNKNOWN_TOOL,
                dispatcher(okExecutor, null, (t, a) -> true).invoke("nope.tool", "{}").status());
        assertEquals(0, executions.get());
        assertEquals("UNKNOWN_TOOL", audit.last(VtbAudit.DISPATCH).fields.get("status"));
    }
}
