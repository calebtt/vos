package com.vos.vtb;

import static com.vos.vtb.VtbFixtures.CHAT_PKG;
import static com.vos.vtb.VtbFixtures.HOSTILE_PKG;
import static com.vos.vtb.VtbFixtures.NOTES_PKG;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import org.junit.Before;
import org.junit.Test;

/** M5-VTB-05 (#211) inbound class gate; M5-VTB-06 (#212) rate limit and owner block. */
public class VtbInboundGateTest {
    private final RecordingAudit audit = new RecordingAudit();
    private final long[] now = {1_000L};
    private final VtbClock clock = () -> now[0];
    private VtbRegistry registry;
    private VtbInboundGate gate;

    @Before
    public void setUp() {
        registry = new VtbRegistry(VtbAudit.NONE);
        registry.register(VtbFixtures.notesProvider());
        registry.register(VtbFixtures.chatProvider());
        gate = new VtbInboundGate(registry, clock, 3, 10_000L, audit);
    }

    @Test
    public void readAndReversibleRun() {
        assertEquals(VtbInboundGate.Status.ALLOWED,
                gate.submit(NOTES_PKG, "notes.search", VtbEffectClass.READ).status());
        assertEquals(VtbInboundGate.Status.ALLOWED,
                gate.submit(NOTES_PKG, "notes.create", VtbEffectClass.REVERSIBLE).status());
    }

    @Test
    public void irreversibleAndCatastrophicAreDeferredEvenWhenDeclaredLower() {
        VtbInboundGate.Decision d = gate.submit(CHAT_PKG, "messages.send",
                VtbEffectClass.REVERSIBLE);
        assertEquals(VtbInboundGate.Status.DEFERRED, d.status());
        assertEquals(VtbEffectClass.IRREVERSIBLE, d.effectiveClass());
        now[0] += 60_000L; // Stay under the rate limit; this test is about classes.
        assertEquals(VtbInboundGate.Status.DEFERRED,
                gate.submit(CHAT_PKG, "commerce.pay", VtbEffectClass.READ).status());
        assertEquals(VtbInboundGate.Status.DEFERRED,
                gate.submit(CHAT_PKG, "notes.search", VtbEffectClass.IRREVERSIBLE).status());
        now[0] += 60_000L;
        assertEquals(VtbInboundGate.Status.DEFERRED,
                gate.submit(CHAT_PKG, "mail.send", null).status());
        assertEquals("DEFERRED", audit.last(VtbAudit.INBOUND).fields.get("status"));
    }

    @Test
    public void unregisteredProviderRefused() {
        assertEquals(VtbInboundGate.Status.UNKNOWN_PROVIDER,
                gate.submit(HOSTILE_PKG, "notes.search", VtbEffectClass.READ).status());
        assertEquals(VtbInboundGate.Status.UNKNOWN_PROVIDER,
                gate.submit(null, "notes.search", VtbEffectClass.READ).status());
    }

    @Test
    public void slidingWindowRateLimitPerProvider() {
        for (int i = 0; i < 3; i++) {
            assertEquals(VtbInboundGate.Status.ALLOWED,
                    gate.submit(NOTES_PKG, "notes.search", VtbEffectClass.READ).status());
            now[0] += 1_000L;
        }
        // t=4000: three requests at 1000, 2000, 3000 are within 10 s.
        assertEquals(VtbInboundGate.Status.RATE_LIMITED,
                gate.submit(NOTES_PKG, "notes.search", VtbEffectClass.READ).status());
        // Deferred requests also spend budget, but another provider has its own window.
        assertEquals(VtbInboundGate.Status.ALLOWED,
                gate.submit(CHAT_PKG, "messages.read", VtbEffectClass.READ).status());
        // t=11000: the request at 1000 has left the window, one slot frees.
        now[0] = 11_000L;
        assertEquals(VtbInboundGate.Status.ALLOWED,
                gate.submit(NOTES_PKG, "notes.search", VtbEffectClass.READ).status());
        assertEquals(VtbInboundGate.Status.RATE_LIMITED,
                gate.submit(NOTES_PKG, "notes.search", VtbEffectClass.READ).status());
        assertEquals(2, countStatus("RATE_LIMITED"));
    }

    @Test
    public void refusedRequestsDoNotExtendLockout() {
        for (int i = 0; i < 3; i++) {
            gate.submit(NOTES_PKG, "notes.search", VtbEffectClass.READ);
        }
        for (int i = 0; i < 50; i++) {
            now[0] += 100L;
            gate.submit(NOTES_PKG, "notes.search", VtbEffectClass.READ);
        }
        now[0] = 11_000L;
        assertEquals(VtbInboundGate.Status.ALLOWED,
                gate.submit(NOTES_PKG, "notes.search", VtbEffectClass.READ).status());
    }

    @Test
    public void stopLettingXAskBlocksUntilOwnerUnblocks() {
        assertTrue(gate.blockProvider(CHAT_PKG));
        assertFalse(gate.blockProvider(CHAT_PKG));
        for (int i = 0; i < 10; i++) {
            now[0] += 60_000L;
            assertEquals(VtbInboundGate.Status.BLOCKED_BY_OWNER,
                    gate.submit(CHAT_PKG, "messages.read", VtbEffectClass.READ).status());
        }
        assertEquals(VtbInboundGate.Status.ALLOWED,
                gate.submit(NOTES_PKG, "notes.search", VtbEffectClass.READ).status());
        assertEquals(Collections.singleton(CHAT_PKG), gate.blockedProviders());
        assertEquals("true", audit.last(VtbAudit.INBOUND_BLOCK_CHANGED).fields.get("blocked"));

        assertTrue(gate.unblockProvider(CHAT_PKG));
        assertEquals(VtbInboundGate.Status.ALLOWED,
                gate.submit(CHAT_PKG, "messages.read", VtbEffectClass.READ).status());
        assertEquals("false", audit.last(VtbAudit.INBOUND_BLOCK_CHANGED).fields.get("blocked"));
    }

    @Test
    public void blockSurvivesRestartViaPersistedSet() {
        gate.blockProvider(CHAT_PKG);
        VtbInboundGate restarted = new VtbInboundGate(registry, clock, 3, 10_000L,
                gate.blockedProviders(), audit);
        assertEquals(VtbInboundGate.Status.BLOCKED_BY_OWNER,
                restarted.submit(CHAT_PKG, "messages.read", VtbEffectClass.READ).status());
    }

    @Test
    public void everyDecisionIsAudited() {
        gate.submit(NOTES_PKG, "notes.search", VtbEffectClass.READ);
        gate.submit(CHAT_PKG, "messages.send", VtbEffectClass.IRREVERSIBLE);
        gate.submit(HOSTILE_PKG, "x.y", VtbEffectClass.READ);
        assertEquals(3, audit.named(VtbAudit.INBOUND).size());
    }

    @Test(expected = IllegalArgumentException.class)
    public void badLimitsRejected() {
        new VtbInboundGate(registry, clock, 0, 1000L, audit);
    }

    private int countStatus(String status) {
        int n = 0;
        for (RecordingAudit.Event e : audit.named(VtbAudit.INBOUND)) {
            if (status.equals(e.fields.get("status"))) {
                n++;
            }
        }
        return n;
    }
}
