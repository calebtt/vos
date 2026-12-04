package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.comms.NotificationPlatform;
import com.vos.actuator.comms.NotificationReader;
import com.vos.actuator.comms.NotificationSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Wave 21B tests:
 * <ul>
 *   <li>M2-CTX-01 (#277): actuator {@code notifications_read} hands off {@code released_high_risk}
 *       extracted from high-risk notifications (Signal, Messages, authenticators, banks) so
 *       {@code SharedConversation} redacts them deterministically at task end.</li>
 *   <li>{@link ToolAuditSanitizer}: guarantees notification contents, OTPs, reply bodies, owner
 *       memory facts, scratchpad text, camera answers, and VTB payloads never land in plaintext
 *       inside {@code tool.call} audit lines, while keeping M1 tool audit fields intact.</li>
 * </ul>
 */
public class ToolAuditSanitizerAndHandoffTest {
    private static final int CALLER_UID = 10_200;

    @Test
    public void notificationsReadEmitsReleasedHighRiskForHighRiskAppsAndSanitizerScrubsAudit() throws Exception {
        List<NotificationSnapshot> active = List.of(
                new NotificationSnapshot(
                        "k1",
                        "org.thoughtcrime.securesms",
                        "Signal",
                        "Bank",
                        "Security alert",
                        "482913",
                        1_800_000_000_000L,
                        false,
                        null,
                        List.of(),
                        "msg",
                        false),
                new NotificationSnapshot(
                        "k2",
                        "com.example.weather",
                        "Weather",
                        "Forecast",
                        "Daily update",
                        "Elevation 2026 ft",
                        1_800_000_000_100L,
                        false,
                        null,
                        List.of(),
                        "status",
                        false));
        NotificationPlatform plat = new NotificationPlatform() {
            @Override public List<NotificationSnapshot> listActiveNotifications() { return active; }
            @Override public boolean sendRemoteInputReply(String key, String resultKey, String replyBody) { return false; }
            @Override public NotificationSnapshot findNotificationByKey(String key) { return null; }
            @Override public void sleep(long ms) { }
        };
        List<Map<String, Object>> audit = new ArrayList<>();
        NotificationReader reader = new NotificationReader(plat, () -> true, audit::add);
        M2ToolBridge bridge = new M2ToolBridge(
                null, null, null, null, null, null, reader, null, null, () -> true);

        M2ToolBridge.CallContext ctx = M2ToolBridge.CallContext.unlocked("t-ctx", CALLER_UID, true);
        FastTools.Result res = bridge.run(ctx, "notifications_read", "{\"filter\":\"Bank\"}");
        assertEquals(FastTools.Status.VERIFIED, res.status);

        // Session receives released_high_risk with exact Signal attribution (even without English "code" word).
        JSONArray rel = res.json.optJSONArray("released_high_risk");
        assertNotNull("high-risk notification must emit released_high_risk", rel);
        assertEquals(1, rel.length());
        assertEquals("482913", rel.getJSONObject(0).getString("text"));
        assertEquals("Signal", rel.getJSONObject(0).getString("source_app"));

        // Sanitized tool.call audit line must NEVER carry notification text, sender filter, or OTP.
        String sanitizedArgs = ToolAuditSanitizer.sanitizeArgs("notifications_read", "{\"filter\":\"Bank\"}");
        assertEquals(ToolAuditSanitizer.REDACTED, sanitizedArgs);
        String sanitizedResult = ToolAuditSanitizer.sanitizeResult("notifications_read", res.json);
        assertFalse("OTP must never appear in audit result: " + sanitizedResult, sanitizedResult.contains("482913"));
        assertFalse("framed_data must never appear in audit result: " + sanitizedResult,
                sanitizedResult.contains("Security alert") || sanitizedResult.contains("framed_data"));
        assertFalse("spoken_text must never appear in audit result: " + sanitizedResult,
                sanitizedResult.contains("spoken_text"));
        JSONObject parsed = new JSONObject(sanitizedResult);
        assertEquals("VERIFIED", parsed.getString("status"));
        assertEquals(1, parsed.getInt("released_high_risk_count"));
    }

    @Test
    public void sanitizerScrubsAllSensitiveToolsAndPreservesM1AuditFields() throws Exception {
        // Sensitive args redacted.
        assertEquals(ToolAuditSanitizer.REDACTED,
                ToolAuditSanitizer.sanitizeArgs("notifications_reply", "{\"sender\":\"Sam\",\"body\":\"meet at 5\"}"));
        assertEquals(ToolAuditSanitizer.REDACTED,
                ToolAuditSanitizer.sanitizeArgs("memory_save", "{\"fact\":\"My sister is Dana\"}"));
        assertEquals(ToolAuditSanitizer.REDACTED,
                ToolAuditSanitizer.sanitizeArgs("memory_lookup", "{\"query\":\"sister\"}"));
        assertEquals(ToolAuditSanitizer.REDACTED,
                ToolAuditSanitizer.sanitizeArgs("scratchpad_write", "{\"goal_id\":\"g1\",\"text\":\"secret note\"}"));
        assertEquals(ToolAuditSanitizer.REDACTED,
                ToolAuditSanitizer.sanitizeArgs("vtb_invoke", "{\"tool_id\":\"t\",\"args\":{\"pw\":\"hunter2\"}}"));
        assertEquals("{}", ToolAuditSanitizer.sanitizeArgs("notifications_read", "{}"));

        // Sensitive results scrubbed.
        String memSave = ToolAuditSanitizer.sanitizeResult("memory_save",
                new JSONObject().put("status", "VERIFIED").put("id", "m1").put("read_back", "Remember Dana"));
        assertFalse(memSave.contains("Dana"));
        assertTrue(memSave.contains("\"id\":\"m1\""));

        String memLookup = ToolAuditSanitizer.sanitizeResult("memory_lookup",
                new JSONObject().put("status", "VERIFIED").put("count", 1)
                        .put("facts", new JSONArray().put("Sister Dana")));
        assertFalse(memLookup.contains("Dana"));
        assertTrue(memLookup.contains("\"count\":1"));

        String scratch = ToolAuditSanitizer.sanitizeResult("scratchpad_read",
                new JSONObject().put("status", "VERIFIED").put("count", 1)
                        .put("notes", new JSONArray().put(new JSONObject().put("text", "private note"))));
        assertFalse(scratch.contains("private note"));

        String cam = ToolAuditSanitizer.sanitizeResult("camera_look",
                new JSONObject().put("status", "VERIFIED").put("camera_status", "VERIFIED")
                        .put("answer", "Prescription bottle for Alex"));
        assertFalse(cam.contains("Prescription"));

        String vtb = ToolAuditSanitizer.sanitizeResult("vtb_invoke",
                new JSONObject().put("status", "VERIFIED").put("detail", "provider secret payload"));
        assertFalse(vtb.contains("provider secret"));
        assertTrue(vtb.contains("\"status\":\"VERIFIED\""));

        // M1 tool args & results preserved intact (e.g. volume_set for fast-tools.sh & context-budget.sh).
        assertEquals("{\"stream\":\"ring\",\"percent\":30}",
                ToolAuditSanitizer.sanitizeArgs("volume_set", "{\"stream\":\"ring\",\"percent\":30}"));
        String volRes = ToolAuditSanitizer.sanitizeResult("volume_set",
                new JSONObject().put("status", "VERIFIED").put("stream", "media").put("percent", 30));
        assertTrue(volRes.contains("\"stream\":\"media\""));
        assertTrue(volRes.contains("\"percent\":30"));
    }
}
