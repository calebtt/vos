package com.vos.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * M2-CTX-01 (#277, decision 46): verifies {@link SharedConversation} automatically redacts
 * high-risk strings (labeled OTP codes observed in tool outputs, explicit
 * {@code released_high_risk}, and {@link SharedConversation#recordHighRisk} entries) at task end
 * ({@link SharedConversation#afterTurn(String)}) before compaction and before the next turn seeds,
 * handles late tool results arriving after {@code afterTurn}, and does not falsely redact ordinary
 * numbers (years, steps, order IDs, flight numbers, addresses).
 */
public class SharedConversationHighRiskTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void otpFromToolResultIsRedactedAcrossAllItemsAndDiskAfterTurn() throws Exception {
        File dir = tmp.newFolder("conv1");
        File store = new File(dir, "conversation.json");
        List<Map<String, Object>> audit = new ArrayList<>();
        Conversation conv = new Conversation(dir, audit::add);
        SharedConversation shared = new SharedConversation(
                conv,
                () -> new ContextBudget(4000),
                () -> null);

        // Turn 1: notification_read returns an OTP; VOS repeats it back to the owner.
        assertNull(shared.beforeTurn("t1"));
        shared.owner("t1", "Read my login code from Messages.");
        shared.tool("t1", "notification_read",
                "{\"source_app\":\"Messages\",\"text\":\"Your verification code is 482-913\"}");
        shared.vos("t1", "Your verification code from Messages is 482913.");

        // Mid-turn: the active turn still holds the code until task end.
        assertTrue(shared.recentThread(10).contains("482913"));

        // Task end: afterTurn redacts synchronously before returning.
        shared.afterTurn("t1");
        shared.awaitBackgroundForTest(5_000L);

        // Turn 2 seed, chat thread, and persisted file must contain ZERO copies of the code.
        assertNull(shared.beforeTurn("t2"));
        String seeded = seedAsString(shared.seed());
        assertFalse("OTP must not survive into next turn seed: " + seeded,
                seeded.contains("482913") || seeded.contains("482-913"));
        assertTrue("placeholder should name Messages: " + seeded,
                seeded.contains("a code from Messages"));
        assertFalse("OTP must not survive in recentThread",
                shared.recentThread(10).contains("482913"));

        String onDisk = new String(Files.readAllBytes(store.toPath()), StandardCharsets.UTF_8);
        assertFalse("OTP must not remain on disk", onDisk.contains("482913") || onDisk.contains("482-913"));

        // Audit line is counts-only and never logs the secret.
        Map<String, Object> redactLine = audit.stream()
                .filter(m -> "high_risk_redact".equals(m.get("event")))
                .findFirst()
                .orElseThrow();
        assertTrue(((Number) redactLine.get("replaced")).intValue() >= 2);
        assertEquals(Boolean.TRUE, redactLine.get("saved"));
        assertFalse(redactLine.toString().contains("482913"));
    }

    @Test
    public void explicitReleasedHighRiskAndRecordHighRiskRedactBeforeCompactorRuns() throws Exception {
        File dir = tmp.newFolder("conv2");
        File store = new File(dir, "conversation.json");
        List<Map<String, Object>> audit = new ArrayList<>();
        Conversation conv = new Conversation(dir, audit::add);
        AtomicReference<String> compactorSaw = new AtomicReference<>("");
        Conversation.Compactor spyCompactor = new Conversation.Compactor() {
            @Override
            public String model() {
                return "test-compact";
            }

            @Override
            public String summarize(String prevSummary, List<Conversation.Item> dropped, int maxTokens) {
                StringBuilder sb = new StringBuilder();
                if (prevSummary != null) {
                    sb.append(prevSummary);
                }
                for (Conversation.Item item : dropped) {
                    sb.append('\n').append(item.text);
                }
                compactorSaw.set(sb.toString());
                return "Summary: owner checked bank verification token.";
            }
        };
        // Tiny budget so afterTurn triggers compaction immediately.
        SharedConversation shared = new SharedConversation(
                conv,
                () -> new ContextBudget(80),
                () -> spyCompactor);

        assertNull(shared.beforeTurn("t1"));
        shared.owner("t1", "Read the temporary recovery token from BankApp.");
        shared.tool("t1", "ui_observe",
                "{\"source_app\":\"BankApp\",\"text\":\"Recovery token X9K-7742-Q\",\"released_high_risk\":[{\"text\":\"X9K-7742-Q\",\"source_app\":\"BankApp\"}]}");
        shared.recordHighRisk("t1", "PIN-88412", "Vault");
        shared.vos("t1", "The token is X9K-7742-Q and PIN-88412. Let me also add padding words so this turn exceeds the tiny eighty token budget right away and forces background compaction to run.");

        shared.afterTurn("t1");
        shared.awaitBackgroundForTest(5_000L);

        // Compactor must NEVER have seen either raw secret.
        assertFalse("compactor must not receive raw released_high_risk: " + compactorSaw.get(),
                compactorSaw.get().contains("X9K-7742-Q") || compactorSaw.get().contains("PIN-88412"));

        // Neither summary nor remaining items may contain the secrets.
        String seeded = seedAsString(shared.seed());
        assertFalse(seeded.contains("X9K-7742-Q") || seeded.contains("PIN-88412"));
        String onDisk = new String(Files.readAllBytes(store.toPath()), StandardCharsets.UTF_8);
        assertFalse(onDisk.contains("X9K-7742-Q") || onDisk.contains("PIN-88412"));
    }

    @Test
    public void lateToolResultAfterAfterTurnIsRedactedImmediately() throws Exception {
        File dir = tmp.newFolder("conv-late");
        File store = new File(dir, "conversation.json");
        List<Map<String, Object>> audit = new ArrayList<>();
        Conversation conv = new Conversation(dir, audit::add);
        SharedConversation shared = new SharedConversation(
                conv,
                () -> new ContextBudget(4000),
                () -> null);

        assertNull(shared.beforeTurn("t-late"));
        shared.owner("t-late", "Check my OTP.");
        // Turn closes before an in-flight tool returns (e.g. voice teardown while Binder call completes).
        shared.afterTurn("t-late");
        shared.awaitBackgroundForTest(5_000L);

        shared.tool("t-late", "notification_read",
                "{\"source_app\":\"Messages\",\"text\":\"Your one-time code is 918273\"}");

        // Late OTP must be redacted immediately from seed() and disk without waiting for another afterTurn.
        String seeded = seedAsString(shared.seed());
        assertFalse("late OTP must not survive into next turn seed: " + seeded, seeded.contains("918273"));
        assertTrue(seeded.contains("a code from Messages"));
        String onDisk = new String(Files.readAllBytes(store.toPath()), StandardCharsets.UTF_8);
        assertFalse("late OTP must not remain on disk", onDisk.contains("918273"));
    }

    @Test
    public void ordinaryNumbersWithoutOtpLabelAreNeverFalselyRedacted() throws Exception {
        File dir = tmp.newFolder("conv-fp");
        List<Map<String, Object>> audit = new ArrayList<>();
        Conversation conv = new Conversation(dir, audit::add);
        SharedConversation shared = new SharedConversation(
                conv,
                () -> new ContextBudget(4000),
                () -> null);

        assertNull(shared.beforeTurn("t1"));
        shared.owner("t1", "Check my 2026 steps, flight 1234, order 55821, storage 20480, and 1600 Amphitheatre Pkwy.");
        shared.tool("t1", "fitness_read", "{\"year\":2026,\"steps\":8432}");
        shared.tool("t1", "notification_read", "{\"text\":\"Flight UA 1234 boards at gate B2\"}");
        shared.tool("t1", "notification_read", "{\"text\":\"Your order 55821 has shipped\"}");
        shared.tool("t1", "device_info", "{\"storage_mb\":20480}");
        shared.tool("t1", "calendar_read", "\"Meet at 1600 Amphitheatre Pkwy\"");
        shared.vos("t1", "In 2026 you walked 8432 steps; flight 1234, order 55821, 20480 MB, 1600 Amphitheatre Pkwy.");
        shared.afterTurn("t1");
        shared.awaitBackgroundForTest(5_000L);

        String seeded = seedAsString(shared.seed());
        for (String keep : new String[] {"2026", "8432", "1234", "55821", "20480", "1600"}) {
            assertTrue("ordinary number must NOT be redacted: " + keep + " in " + seeded, seeded.contains(keep));
        }
        assertTrue("no high_risk_redact line expected for ordinary numbers",
                audit.stream().noneMatch(m -> "high_risk_redact".equals(m.get("event"))));
    }

    @Test
    public void otpFollowedByPhoneNumberRedactsOnlyOtpAndPreservesPhoneNumber() throws Exception {
        File dir = tmp.newFolder("conv-phone");
        List<Map<String, Object>> audit = new ArrayList<>();
        Conversation conv = new Conversation(dir, audit::add);
        SharedConversation shared = new SharedConversation(
                conv,
                () -> new ContextBudget(4000),
                () -> null);

        assertNull(shared.beforeTurn("t1"));
        shared.owner("t1", "Read my login message.");
        shared.tool("t1", "notification_read",
                "{\"source_app\":\"Messages\",\"text\":\"Your verification code is 482913. Questions? Call 555-123-4567\"}");
        shared.tool("t1", "notification_read",
                "{\"source_app\":\"BankApp\",\"text\":\"Your verification code is 604219 or call 555-987-6543\"}");
        shared.vos("t1", "Code 482913 (help 555-123-4567) and 604219 (help 555-987-6543).");
        shared.afterTurn("t1");
        shared.awaitBackgroundForTest(5_000L);

        String seeded = seedAsString(shared.seed());
        assertFalse("OTP 482913 must be redacted: " + seeded, seeded.contains("482913"));
        assertFalse("OTP 604219 must be redacted: " + seeded, seeded.contains("604219"));
        assertTrue("phone 555-123-4567 must NOT be redacted: " + seeded, seeded.contains("555-123-4567"));
        assertTrue("phone 555-987-6543 must NOT be redacted: " + seeded, seeded.contains("555-987-6543"));
    }

    @Test
    public void multiNotificationArrayDoesNotBleedOtpLabelIntoNeighbouringOrderNumber() throws Exception {
        File dir = tmp.newFolder("conv-array");
        List<Map<String, Object>> audit = new ArrayList<>();
        Conversation conv = new Conversation(dir, audit::add);
        SharedConversation shared = new SharedConversation(
                conv,
                () -> new ContextBudget(4000),
                () -> null);

        assertNull(shared.beforeTurn("t1"));
        shared.owner("t1", "Read my notifications.");
        shared.tool("t1", "notification_read",
                "[{\"app\":\"Messages\",\"text\":\"Your code is 482913\"},{\"app\":\"Amazon\",\"text\":\"Order 55821 shipped\"}]");
        shared.vos("t1", "Messages code is 482913, and Amazon order 55821 shipped.");
        shared.afterTurn("t1");
        shared.awaitBackgroundForTest(5_000L);

        String seeded = seedAsString(shared.seed());
        assertFalse("OTP 482913 must be redacted: " + seeded, seeded.contains("482913"));
        assertTrue("placeholder should name Messages: " + seeded, seeded.contains("a code from Messages"));
        assertTrue("neighbouring notification order 55821 must NOT be redacted: " + seeded,
                seeded.contains("55821"));
    }

    @Test
    public void nonOtpCodeCompoundsAreNotRedactedAndSignInOtpIsRedacted() throws Exception {
        File dir = tmp.newFolder("conv-compounds");
        List<Map<String, Object>> audit = new ArrayList<>();
        Conversation conv = new Conversation(dir, audit::add);
        SharedConversation shared = new SharedConversation(
                conv,
                () -> new ContextBudget(4000),
                () -> null);

        assertNull(shared.beforeTurn("t1"));
        shared.owner("t1", "Check my zip code, error code, and Instagram login.");
        shared.tool("t1", "maps_search",
                "{\"text\":\"zip code 94043, postal code 10001, area code 650, error code 1234, promo code 2025, status code 4040\"}");
        shared.tool("t1", "notification_read",
                "{\"app\":\"Instagram\",\"text\":\"Use 739104 to sign in to Instagram\"}");
        shared.tool("t1", "notification_read",
                "{\"app\":\"DoorLock\",\"text\":\"Your access code is 814290\"}");
        shared.tool("t1", "notification_read",
                "{\"app\":\"AuthApp\",\"text\":\"Your code is \\\"592817\\\"\"}");
        shared.vos("t1", "Zip code 94043, postal code 10001, area code 650, error code 1234, promo code 2025, status code 4040, Instagram 739104, access 814290, quoted 592817.");
        shared.afterTurn("t1");
        shared.awaitBackgroundForTest(5_000L);

        String seeded = seedAsString(shared.seed());
        assertFalse("sign-in OTP 739104 must be redacted: " + seeded, seeded.contains("739104"));
        assertTrue("placeholder should name Instagram: " + seeded, seeded.contains("a code from Instagram"));
        assertFalse("access code 814290 must be redacted: " + seeded, seeded.contains("814290"));
        assertTrue("placeholder should name DoorLock: " + seeded, seeded.contains("a code from DoorLock"));
        assertFalse("quoted OTP 592817 must be redacted: " + seeded, seeded.contains("592817"));
        assertTrue("placeholder should name AuthApp: " + seeded, seeded.contains("a code from AuthApp"));
        for (String keep : new String[] {"94043", "10001", "650", "1234", "2025", "4040"}) {
            assertTrue("non-OTP compound code number must NOT be redacted: " + keep + " in " + seeded,
                    seeded.contains(keep));
        }
    }

    @Test
    public void actuatorNotificationsReadReleasedHighRiskAndJsonStringLiteralRedactCleanly() throws Exception {
        File dir = tmp.newFolder("conv-actuator-handoff");
        File store = new File(dir, "conversation.json");
        List<Map<String, Object>> audit = new ArrayList<>();
        Conversation conv = new Conversation(dir, audit::add);
        SharedConversation shared = new SharedConversation(
                conv,
                () -> new ContextBudget(4000),
                () -> null);

        assertNull(shared.beforeTurn("t1"));
        shared.owner("t1", "Read my notifications.");
        // Exact JSON shape emitted by M2ToolBridge.handleNotificationsRead for a Signal OTP with NO English label.
        shared.tool("t1", "notifications_read",
                "{\"status\":\"VERIFIED\",\"active_count\":1,\"withheld_locked\":false,"
                        + "\"framed_data\":\"<notification_data source=Signal>482913</notification_data>\","
                        + "\"spoken_text\":\"Signal says: 482913\","
                        + "\"released_high_risk\":[{\"text\":\"482913\",\"source_app\":\"Signal\"}]}");
        // Bare JSON string literal containing a quoted OTP.
        shared.tool("t1", "plain_reader", "\"Your code is \\\"771204\\\"\"");
        shared.vos("t1", "Signal sent 482913 and the other code is 771204.");
        shared.afterTurn("t1");
        shared.awaitBackgroundForTest(5_000L);

        String seeded = seedAsString(shared.seed());
        assertFalse("Signal bare OTP must be redacted via actuator released_high_risk: " + seeded,
                seeded.contains("482913"));
        assertTrue("placeholder must name Signal: " + seeded, seeded.contains("a code from Signal"));
        assertFalse("quoted OTP in JSON string literal must be redacted: " + seeded,
                seeded.contains("771204"));
        String onDisk = new String(Files.readAllBytes(store.toPath()), StandardCharsets.UTF_8);
        assertFalse(onDisk.contains("482913") || onDisk.contains("771204"));
    }

    private static String seedAsString(List<JSONObject> seed) {
        StringBuilder sb = new StringBuilder();
        for (JSONObject obj : seed) {
            sb.append(obj.toString()).append('\n');
        }
        return sb.toString();
    }
}
