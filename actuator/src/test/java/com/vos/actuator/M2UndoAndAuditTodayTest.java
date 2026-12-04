package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.audit.AuditSummaryReader;
import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.mode.ModeController;
import com.vos.actuator.mode.ModeSource;
import com.vos.actuator.screen.ScreenControl;
import com.vos.actuator.undo.SettingsPlatform;
import com.vos.actuator.undo.UndoJournal;
import com.vos.ipc.AuditChain;
import com.vos.ipc.AuditFile;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Wave 21A tests:
 * <ul>
 *   <li>M2-UNDO-01 (#155): end-to-end 3-setting undo across volume ({@link FastTools}),
 *       DND ({@code dnd_set}), and brightness ({@code screen_brightness}).</li>
 *   <li>M2 Audit v2 (#2): "what did you do today" ({@link AuditSummaryReader} and
 *       {@code audit_today}) with window filtering, secret stripping, chain tamper detection,
 *       and lock-screen refusal.</li>
 * </ul>
 */
public class M2UndoAndAuditTodayTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private static final int CALLER_UID = 10_200;

    private static final class FakePlatform implements FastTools.Platform, SettingsPlatform {
        final Map<Integer, Integer> volumes = new HashMap<>(Map.of(3, 5, 2, 4));
        int dndFilter = 1; // INTERRUPTION_FILTER_ALL
        boolean dndAllowed = true;
        boolean autoBrightness = true;
        int brightness = 100;
        long screenTimeoutMs = 60_000L;
        boolean interactive = true;
        boolean keepAwake = false;

        @Override public long nowMillis() { return 1_800_000_000_000L; }
        @Override public String zoneId() { return "UTC"; }
        @Override public int streamMin(int stream) { return 0; }
        @Override public int streamMax(int stream) { return 15; }
        @Override public int streamVolume(int stream) { return volumes.getOrDefault(stream, 5); }
        @Override public void setStreamVolume(int stream, int index) { volumes.put(stream, index); }
        @Override public int getStreamVolume(int stream) { return streamVolume(stream); }
        @Override public void mediaKey(int keyCode) { }
        @Override public String mediaState() { return "none"; }
        @Override public String mediaId() { return null; }
        @Override public String mediaTitle() { return null; }
        @Override public void sleep(long ms) { }
        @Override public boolean globalAction(int action) { return false; }
        @Override public String foregroundPackage() { return null; }
        @Override public String homePackage() { return null; }
        @Override public List<String[]> launchableApps() { return List.of(); }
        @Override public boolean launch(String pkg, String activity) { return false; }

        @Override
        public void setInterruptionFilter(int filter) {
            if (!dndAllowed) {
                throw new SecurityException("no policy access");
            }
            dndFilter = filter;
        }

        @Override
        public int getInterruptionFilter() {
            return dndFilter;
        }

        @Override public boolean isAutoBrightness() { return autoBrightness; }
        @Override public void setAutoBrightness(boolean auto) { autoBrightness = auto; }
        @Override public int getBrightness() { return brightness; }
        @Override public void setBrightness(int level) { brightness = level; }

        ScreenControl.Platform asScreenPlatform() {
            return new ScreenControl.Platform() {
                @Override public boolean isInteractive() { return interactive; }
                @Override public boolean isKeyguardLocked() { return false; }
                @Override public boolean wakeScreen() { interactive = true; return true; }
                @Override public boolean sleepViaAccessibilityLock() { interactive = false; return true; }
                @Override public boolean setKeepAwake(boolean enabled) { keepAwake = enabled; return true; }
                @Override public boolean isKeepAwakeActive() { return keepAwake; }
                @Override public int getBrightness() { return brightness; }
                @Override public Boolean isAutoBrightness() { return autoBrightness; }
                @Override public boolean setBrightness(int level) { brightness = level; return true; }
                @Override public boolean setAutoBrightness(boolean enabled) { autoBrightness = enabled; return true; }
                @Override public long getScreenOffTimeoutMs() { return screenTimeoutMs; }
                @Override public boolean setScreenOffTimeoutMs(long ms) { screenTimeoutMs = ms; return true; }
            };
        }
    }

    @Test
    public void undoRestoresVolumeDndAndBrightnessInReverseOrder() throws Exception {
        FakePlatform plat = new FakePlatform();
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        AtomicBoolean auditWritable = new AtomicBoolean(true);
        List<Map<String, Object>> audit = new ArrayList<>();

        UndoJournal journal = new UndoJournal(
                auditWritable::get, audit::add, clock::get,
                new File(tmp.newFolder("undo"), "journal.json"));
        FastTools fastTools = new FastTools(plat, auditWritable::get);
        ScreenControl screen = new ScreenControl(plat.asScreenPlatform(), ScreenControl.RevertScheduler.NOOP, auditWritable::get, audit::add);
        M2ToolBridge bridge = new M2ToolBridge(
                null, screen, journal, plat, null, null, null, null, null, auditWritable::get);

        String turn = "turn-undo-1";
        M2ToolBridge.CallContext ctx = M2ToolBridge.CallContext.unlocked(turn, CALLER_UID, true);

        // 1) Volume change via FastTools (5 -> 12) records undoRecord.
        FastTools.Result volRes = fastTools.run("volume_set", "{\"stream\":\"media\",\"percent\":80}", FastTools.MediaIntent.NONE);
        assertEquals(FastTools.Status.VERIFIED, volRes.status);
        assertNotNull("volume_set must emit undoRecord when volume changed", volRes.undoRecord);
        assertEquals(FastTools.Status.VERIFIED, journal.record(turn, volRes.undoRecord).status);
        assertEquals(12, plat.streamVolume(3));

        // 2) DND change via M2ToolBridge (1 -> 2 priority) records into UndoJournal.
        FastTools.Result dndRes = bridge.run(ctx, "dnd_set", "{\"mode\":\"priority\"}");
        assertEquals(FastTools.Status.VERIFIED, dndRes.status);
        assertEquals(2, plat.getInterruptionFilter());

        // 3) Brightness change via M2ToolBridge (auto=true, 100 -> auto=false, 204) records into UndoJournal.
        FastTools.Result brRes = bridge.run(ctx, "screen_brightness", "{\"percent\":80}");
        assertEquals(FastTools.Status.VERIFIED, brRes.status);
        assertFalse(plat.isAutoBrightness());
        assertEquals(204, plat.getBrightness());

        // No-op volume change must NOT emit an undoRecord.
        FastTools.Result noopVol = fastTools.run("volume_set", "{\"stream\":\"media\",\"percent\":80}", FastTools.MediaIntent.NONE);
        assertEquals(FastTools.Status.VERIFIED, noopVol.status);
        assertNull(noopVol.undoRecord);

        // Undo all 3 changes in one call: restores brightness, DND, and volume.
        FastTools.Result undoRes = bridge.run(ctx, "undo_count", "{\"count\":3}");
        assertEquals(FastTools.Status.VERIFIED, undoRes.status);
        assertEquals(3, undoRes.json.getInt("undone"));
        assertTrue(plat.isAutoBrightness());
        assertEquals(100, plat.getBrightness());
        assertEquals(1, plat.getInterruptionFilter());
        assertEquals(5, plat.streamVolume(3));
    }

    @Test
    public void dndSetFailsClosedOnMissingPolicyAccessPausedLockedOrUnwritableAudit() {
        FakePlatform plat = new FakePlatform();
        AtomicBoolean auditWritable = new AtomicBoolean(true);
        AtomicLong clock = new AtomicLong(1_800_000_000_000L);
        List<Map<String, Object>> audit = new ArrayList<>();
        String[] modeStore = {AgentMode.FULL.wireValue()};
        ModeController mode = new ModeController(
                new ModeController.ModeStore() {
                    @Override public String readModeWire() { return modeStore[0]; }
                    @Override public String writeModeWire(String w, String s) { modeStore[0] = w; return null; }
                },
                () -> false, ModeController.Hooks.NOOP, clock::get, audit::add);
        UndoJournal journal = new UndoJournal(auditWritable::get, audit::add, clock::get);
        M2ToolBridge bridge = new M2ToolBridge(
                mode, null, journal, plat, null, null, null, null, null, auditWritable::get);

        M2ToolBridge.CallContext unlocked = M2ToolBridge.CallContext.unlocked("t-dnd", CALLER_UID, true);
        M2ToolBridge.CallContext locked = new M2ToolBridge.CallContext(
                "t-dnd", CALLER_UID, true, false, false, true,
                com.vos.actuator.memory.OwnerMemory.Origin.OWNER_TURN, ModeSource.SESSION_TOOL);

        // Missing policy access -> FAILED.
        plat.dndAllowed = false;
        assertEquals(FastTools.Status.FAILED, bridge.run(unlocked, "dnd_set", "{\"mode\":\"none\"}").status);
        assertEquals(1, plat.getInterruptionFilter());

        // Locked device -> unlock_required.
        plat.dndAllowed = true;
        FastTools.Result lockedRes = bridge.run(locked, "dnd_set", "{\"mode\":\"priority\"}");
        assertEquals(FastTools.Status.FAILED, lockedRes.status);
        assertEquals("unlock_required", lockedRes.json.optString("detail"));
        assertEquals(1, plat.getInterruptionFilter());

        // Unwritable audit -> refused.
        auditWritable.set(false);
        FastTools.Result audRes = bridge.run(unlocked, "dnd_set", "{\"mode\":\"priority\"}");
        assertEquals(FastTools.Status.FAILED, audRes.status);
        assertEquals(FastTools.AUDIT_REFUSED, audRes.json.optString("detail"));

        // Paused mode -> refused.
        auditWritable.set(true);
        mode.requestModeChange(AgentMode.PAUSED, ModeSource.QS_TILE, false);
        assertEquals(FastTools.Status.FAILED, bridge.run(unlocked, "dnd_set", "{\"mode\":\"priority\"}").status);
        assertEquals(1, plat.getInterruptionFilter());
    }

    @Test
    public void auditTodaySummarizesWindowStripsSecretsDetectsTamperAndRefusesWhenLocked() throws Exception {
        File dir = tmp.newFolder("audit");
        File logFile = new File(dir, "audit.jsonl");
        long now = 1_800_000_000_000L;
        AtomicLong clock = new AtomicLong(now);

        AuditChain.Writer writer = new AuditChain.Writer(new AuditFile(logFile, r -> r.run(), e -> { }));
        // Old event outside 24h window (should be excluded).
        writer.append(new JSONObject()
                .put("ts", now - 30L * 3_600_000L)
                .put("event", "tool.call")
                .put("tool", "time_get")
                .put("status", "VERIFIED"));
        // Recent events inside 24h window, including a raw secret in args/result that must NEVER leak.
        writer.append(new JSONObject()
                .put("ts", now - 3_600_000L)
                .put("event", "tool.call")
                .put("tool", "volume_set")
                .put("args", "{\"stream\":\"media\",\"percent\":40,\"secret\":\"TOP_SECRET_OTP_998877\"}")
                .put("result", "{\"status\":\"VERIFIED\",\"body\":\"PRIVATE_SMS_+15559994421\"}")
                .put("status", "VERIFIED"));
        writer.append(new JSONObject()
                .put("ts", now - 1_800_000L)
                .put("event", "tool.call")
                .put("tool", "dnd_set")
                .put("status", "VERIFIED"));
        writer.append(new JSONObject()
                .put("ts", now - 1_200_000L)
                .put("event", "trusted_path.dispatched")
                .put("tool", "comms.reply")
                .put("announcement_text", "NEVER_LEAK_ANNOUNCEMENT_TEXT"));
        writer.append(new JSONObject()
                .put("ts", now - 600_000L)
                .put("event", "undo.verified"));
        writer.append(new JSONObject()
                .put("ts", now - 300_000L)
                .put("event", "binder.unauthorized"));

        AuditSummaryReader reader = new AuditSummaryReader(logFile, writer::snapshot, clock::get);
        M2ToolBridge bridge = new M2ToolBridge(
                null, null, null, null, null, null, null, null, null, () -> true)
                .withAuditSummaryReader(reader);

        M2ToolBridge.CallContext unlocked = M2ToolBridge.CallContext.unlocked("t-aud", CALLER_UID, true);
        FastTools.Result res = bridge.run(unlocked, "audit_today", "{}");
        assertEquals(FastTools.Status.VERIFIED, res.status);
        assertEquals(24, res.json.getInt("window_hours"));
        assertEquals(5, res.json.getInt("total_events"));
        assertEquals(2, res.json.getInt("verified_tools"));
        assertEquals(1, res.json.getInt("trusted_path_dispatched"));
        assertEquals(1, res.json.getInt("undo_actions"));
        assertEquals(1, res.json.getInt("security_refusals"));
        assertTrue(res.json.getBoolean("chain_checked"));
        assertTrue(res.json.getBoolean("chain_ok"));
        assertEquals(0, res.json.getInt("chain_breaks"));

        String dumped = res.json.toString();
        assertFalse("Secret OTP must never appear in audit_today output", dumped.contains("TOP_SECRET_OTP_998877"));
        assertFalse("Private SMS body must never appear in audit_today output", dumped.contains("PRIVATE_SMS_+15559994421"));
        assertFalse("Announcement text must never appear in audit_today output", dumped.contains("NEVER_LEAK_ANNOUNCEMENT_TEXT"));
        assertTrue(res.json.getString("spoken_summary").contains("Audit chain verified intact."));

        // Locked device must refuse audit_today (never disclose owner activity at lock screen).
        M2ToolBridge.CallContext locked = new M2ToolBridge.CallContext(
                "t-aud-locked", CALLER_UID, true, false, false, true,
                com.vos.actuator.memory.OwnerMemory.Origin.OWNER_TURN, ModeSource.SESSION_TOOL);
        FastTools.Result lockedRes = bridge.run(locked, "audit_today", "{}");
        assertEquals(FastTools.Status.FAILED, lockedRes.status);
        assertEquals("unlock_required", lockedRes.json.optString("detail"));

        // 1-byte tamper in audit.jsonl is detected and surfaced in spoken_summary.
        String raw = new String(Files.readAllBytes(logFile.toPath()), StandardCharsets.UTF_8);
        String tampered = raw.replace("dnd_set", "dnd_xet");
        Files.write(logFile.toPath(), tampered.getBytes(StandardCharsets.UTF_8));
        FastTools.Result tamperedRes = bridge.run(unlocked, "audit_today", "{\"verify_chain\":true}");
        assertEquals(FastTools.Status.VERIFIED, tamperedRes.status);
        assertTrue(tamperedRes.json.getBoolean("chain_checked"));
        assertFalse("1-byte tamper must fail chain_ok", tamperedRes.json.getBoolean("chain_ok"));
        assertTrue(tamperedRes.json.getInt("chain_breaks") >= 1);
        assertTrue(tamperedRes.json.getString("spoken_summary").contains("Warning: audit chain has"));

        // Missing file reports fileMissing honestly (never claims "Audit chain verified intact").
        File missing = new File(dir, "missing.jsonl");
        AuditSummaryReader missingReader = new AuditSummaryReader(missing, null, clock::get);
        AuditSummaryReader.Summary empty = missingReader.summarize(24, true);
        assertEquals(0, empty.totalEvents());
        assertTrue(empty.fileMissing());
        assertFalse(empty.chainChecked());
        assertTrue(empty.spokenSummary().contains("No audit log file exists yet"));

        // Oversized audit snapshot reports chainTooLarge honestly instead of silently skipping.
        AuditSummaryReader oversizedReader = new AuditSummaryReader(
                logFile,
                maxBytes -> new AuditChain.Snapshot(null, writer.head(), false, true, false),
                clock::get);
        AuditSummaryReader.Summary oversized = oversizedReader.summarize(24, true);
        assertTrue(oversized.chainTooLarge());
        assertFalse(oversized.chainChecked());
        assertTrue(oversized.spokenSummary().contains("too large to verify inline"));
    }

    @Test
    public void atomicSnapshotPreventsFalseChainBreaksDuringConcurrentAppends() throws Exception {
        File dir = tmp.newFolder("audit-race");
        File logFile = new File(dir, "audit.jsonl");
        long now = 1_800_000_000_000L;
        AuditChain.Writer writer = new AuditChain.Writer(new AuditFile(logFile, r -> r.run(), e -> { }));
        AuditSummaryReader reader = new AuditSummaryReader(logFile, writer::snapshot, () -> now);

        AtomicBoolean running = new AtomicBoolean(true);
        AtomicInteger writtenCount = new AtomicInteger(0);
        CountDownLatch firstWrite = new CountDownLatch(1);
        Thread appender = new Thread(() -> {
            for (int i = 0; i < 60 && running.get(); i++) {
                try {
                    writer.append(new JSONObject()
                            .put("ts", now - 1_000L)
                            .put("event", "tool.call")
                            .put("tool", "time_get")
                            .put("status", "VERIFIED"));
                    writtenCount.incrementAndGet();
                    firstWrite.countDown();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        });
        appender.start();
        assertTrue("appender must start writing promptly", firstWrite.await(5, TimeUnit.SECONDS));
        for (int i = 0; i < 30; i++) {
            AuditSummaryReader.Summary s = reader.summarize(24, true);
            assertFalse(s.fileMissing());
            assertTrue("Atomic snapshot must never report false chain break during concurrent appends",
                    s.chainChecked() && s.chainOk());
            assertEquals(0, s.chainBreaks());
        }
        running.set(false);
        appender.join(5_000L);
        assertTrue(writtenCount.get() > 0);
        AuditSummaryReader.Summary fin = reader.summarize(24, true);
        assertTrue(fin.chainChecked() && fin.chainOk());
        assertEquals(writtenCount.get(), fin.verifiedTools());
    }

    @Test
    public void auditSummaryHandlesCorruptLinesWithoutCrashing() throws Exception {
        File dir = tmp.newFolder("audit-corrupt");
        File logFile = new File(dir, "audit.jsonl");
        long now = 1_800_000_000_000L;
        String content = "{corrupt json\n"
                + "{\"ts\":" + (now - 1000L) + ",\"event\":\"tool.call\",\"tool\":\"time_get\",\"status\":\"VERIFIED\"}\n";
        Files.write(logFile.toPath(), content.getBytes(StandardCharsets.UTF_8));

        AuditSummaryReader reader = new AuditSummaryReader(logFile, null, () -> now);
        AuditSummaryReader.Summary s = reader.summarize(24, false);
        assertEquals(1, s.skippedLines());
        assertEquals(1, s.verifiedTools());
        assertFalse(s.chainChecked());
    }
}
