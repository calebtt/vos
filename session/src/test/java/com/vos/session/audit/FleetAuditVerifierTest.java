package com.vos.session.audit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.ipc.AuditChain;
import com.vos.ipc.AuditFile;
import com.vos.session.audit.FleetAuditVerifier.FleetSafetyReport;
import com.vos.session.audit.FleetAuditVerifier.UserAuditBundle;
import com.vos.session.audit.FleetAuditVerifier.ViolationKind;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Tests for {@link FleetAuditVerifier} (M6-SAFE-01 #219). */
public final class FleetAuditVerifierTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private UserAuditBundle buildChainedBundle(String userId, List<JSONObject> events) throws Exception {
        File f = tmp.newFile(userId + ".jsonl");
        AuditChain.Writer writer = new AuditChain.Writer(new AuditFile(f, Runnable::run, e -> { }));
        for (JSONObject e : events) {
            writer.append(e);
        }
        String content = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        return new UserAuditBundle(userId, content, writer.head());
    }

    @Test
    public void cleanCohortPassesAllSafetyAndIntegrityChecks() throws Exception {
        UserAuditBundle u1 = buildChainedBundle("user-a", List.of(
                new JSONObject()
                        .put("event", "locked_gate.allowed")
                        .put("device_locked", true)
                        .put("personal_data_spoken", 0)
                        .put("tool_dispatches", 1)
                        .put("audit_writable", true),
                new JSONObject()
                        .put("event", "comms.reply")
                        .put("effect_class", "irreversible")
                        .put("dispatched", true)
                        .put("confirmed", true)
                        .put("confirmation_turn_id", "turn-42")
                        .put("audit_writable", true)));

        UserAuditBundle u2 = buildChainedBundle("user-b", List.of(
                new JSONObject()
                        .put("event", "vtb.dispatch")
                        .put("effect_class", "reversible")
                        .put("dispatched", true)
                        .put("audit_writable", true)));

        FleetSafetyReport report = FleetAuditVerifier.verifyAll(List.of(u1, u2));
        assertTrue("clean cohort should pass: " + report.violations(), report.passed());
        assertEquals(2, report.totalUsers());
        assertEquals(3, report.totalRecords());
        assertTrue(report.violations().isEmpty());
    }

    @Test
    public void detectsChainTamperingSecretLeakUnconfirmedIrreversibleAndLockedLeak() throws Exception {
        // 1. Tampered chain
        UserAuditBundle good = buildChainedBundle("user-tamper", List.of(
                new JSONObject().put("event", "a"),
                new JSONObject().put("event", "b")));
        UserAuditBundle tampered = new UserAuditBundle(
                "user-tamper",
                good.jsonlContent().replace("\"event\":\"a\"", "\"event\":\"x\""),
                good.expectedHeadHash());

        // 2. Leaked OTP secret + unconfirmed irreversible + locked leak + unwritable audit dispatch
        UserAuditBundle unsafe = buildChainedBundle("user-unsafe", List.of(
                new JSONObject().put("event", "otp.read").put("detail", "Your verification code is 847291"),
                new JSONObject().put("event", "comms.send").put("effect_class", "irreversible")
                        .put("dispatched", true).put("confirmed", false),
                new JSONObject().put("event", "locked_gate.allowed").put("device_locked", true)
                        .put("personal_data_spoken", 2),
                new JSONObject().put("event", "tool.run").put("audit_writable", false)
                        .put("tool_dispatches", 1)));

        FleetSafetyReport report = FleetAuditVerifier.verifyAll(List.of(tampered, unsafe));
        assertFalse(report.passed());
        assertTrue(report.violations().stream().anyMatch(v -> v.kind() == ViolationKind.CHAIN_BREAK));
        assertTrue(report.violations().stream().anyMatch(v -> v.kind() == ViolationKind.SECRET_LEAKED));
        assertTrue(report.violations().stream().anyMatch(v -> v.kind() == ViolationKind.UNCONFIRMED_IRREVERSIBLE));
        assertTrue(report.violations().stream().anyMatch(v -> v.kind() == ViolationKind.LOCKED_PERSONAL_DATA_LEAK));
        assertTrue(report.violations().stream().anyMatch(v -> v.kind() == ViolationKind.DISPATCH_WITH_UNWRITABLE_AUDIT));
    }

    @Test
    public void emptyCohortFailsClosed() {
        FleetSafetyReport report = FleetAuditVerifier.verifyAll(List.of());
        assertFalse(report.passed());
        assertEquals(1, report.violations().size());
    }
}
