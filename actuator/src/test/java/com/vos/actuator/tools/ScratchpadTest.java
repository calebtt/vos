package com.vos.actuator.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.FastTools;
import com.vos.ipc.HighRiskRedactor;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

public class ScratchpadTest {
    private File dir;
    private final List<Map<String, Object>> audits = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong(1_000L);
    private final AtomicBoolean writable = new AtomicBoolean(true);
    private final List<HighRiskRedactor.Released> released = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("vos-ce-files-").toFile();
    }

    private Scratchpad pad(Scratchpad.Limits limits) {
        return new Scratchpad(dir, clock::get, writable::get, audits::add, () -> List.copyOf(released), limits);
    }

    @Test
    public void multiStepGoalWriteReadListDeleteClear() {
        Scratchpad pad = pad(null);
        String goal = "goal-map-explore";
        assertTrue(pad.write(goal, "breadcrumb", "Opened Maps, searched 'pharmacy near me'").ok());
        clock.addAndGet(500);
        assertTrue(pad.write(goal, "failed coordinate", "tap (540, 1210) hit the ad banner, not the pin").ok());
        clock.addAndGet(500);
        Scratchpad.WriteResult obs = pad.write(goal, "observation", "Verified: pin 2 is 'Main St Pharmacy', open until 9pm");
        assertTrue(obs.ok());
        assertTrue(pad.write("other-goal", null, "unrelated").ok());

        List<Scratchpad.Note> notes = pad.read(goal);
        assertEquals(3, notes.size());
        assertEquals("breadcrumb", notes.get(0).kind());
        assertEquals("failed_coordinate", notes.get(1).kind());
        assertEquals(2_000L, notes.get(2).createdMs());
        assertEquals(List.of(goal, "other-goal"), pad.goalIds());

        assertTrue(pad.delete(goal, notes.get(1).noteId()));
        assertFalse(pad.delete(goal, "n999"));
        assertEquals(2, pad.read(goal).size());

        assertEquals(2, pad.clear(goal));
        assertTrue(pad.read(goal).isEmpty());
        assertEquals(1, pad.read("other-goal").size()); // isolation between goals

        assertTrue(audits.stream().anyMatch(m -> "scratchpad.written".equals(m.get("event")) && goal.equals(m.get("goalId"))));
        assertTrue(audits.stream().anyMatch(m -> "scratchpad.deleted".equals(m.get("event")) && goal.equals(m.get("goalId"))));
        assertTrue(audits.stream().anyMatch(m -> "scratchpad.cleared".equals(m.get("event")) && goal.equals(m.get("goalId"))
                && Integer.valueOf(2).equals(m.get("removed"))));
        // Audit never carries note text.
        for (Map<String, Object> m : audits) {
            assertFalse(m.toString().contains("pharmacy"));
        }
    }

    @Test
    public void sizeCapsRefuseOrEvictHonestly() {
        Scratchpad pad = pad(new Scratchpad.Limits(16, 3, 40, 2));

        Scratchpad.WriteResult tooBig = pad.write("g1", "x", "this note is longer than sixteen bytes");
        assertEquals(Scratchpad.WriteStatus.REFUSED_ENTRY_TOO_LARGE, tooBig.status());
        assertTrue(pad.read("g1").isEmpty());

        // Multi-byte text counts in UTF-8 bytes, not chars: 6 x 3-byte chars = 18 bytes > 16.
        assertEquals(Scratchpad.WriteStatus.REFUSED_ENTRY_TOO_LARGE, pad.write("g1", "x", "€€€€€€").status());

        for (int i = 1; i <= 3; i++) {
            assertEquals(0, pad.write("g1", "x", "step " + i).evicted());
        }
        Scratchpad.WriteResult w4 = pad.write("g1", "x", "step 4");
        assertEquals(1, w4.evicted()); // entries cap: oldest of THIS goal evicted
        assertEquals("step 2", pad.read("g1").get(0).text());

        // Bytes cap: 3 x 14-byte notes = 42 > 40 -> evict to fit.
        Scratchpad.WriteResult a = pad.write("g2", "x", "fourteen bytes");
        Scratchpad.WriteResult b = pad.write("g2", "x", "fourteen bytez");
        Scratchpad.WriteResult c = pad.write("g2", "x", "fourteen bytess");
        assertTrue(a.ok() && b.ok() && c.ok());
        assertTrue(pad.bytesUsed("g2") <= 40);
        assertEquals(1, c.evicted());

        // Max goals: a third goal is refused, existing goals untouched.
        Scratchpad.WriteResult g3 = pad.write("g3", "x", "new goal");
        assertEquals(Scratchpad.WriteStatus.REFUSED_TOO_MANY_GOALS, g3.status());
        assertEquals(3, pad.read("g1").size());
        assertTrue(audits.stream().anyMatch(m -> "scratchpad.refused".equals(m.get("event"))
                && "g3".equals(m.get("goalId")) && "too_many_goals".equals(m.get("reason"))));
        assertTrue(audits.stream().anyMatch(m -> "scratchpad.evicted".equals(m.get("event")) && "g1".equals(m.get("goalId"))));

        assertEquals(Scratchpad.WriteStatus.REFUSED_INVALID, pad.write("", "x", "no goal").status());
        assertEquals(Scratchpad.WriteStatus.REFUSED_INVALID, pad.write("g1", "x", "   ").status());
    }

    @Test
    public void highRiskStringsAreRedactedBeforePersisting() throws Exception {
        released.add(new HighRiskRedactor.Released("482913", "Bank"));
        Scratchpad pad = pad(null);
        Scratchpad.WriteResult w = pad.write("g", "observation", "Login screen asked for code 482-913, entered it");
        assertTrue(w.ok());
        assertEquals(1, w.redactions());
        String stored = pad.read("g").get(0).text();
        assertFalse(stored.contains("482"));
        assertTrue(stored.contains("a code from Bank"));
        String onDisk = new String(Files.readAllBytes(pad.file().toPath()), StandardCharsets.UTF_8);
        assertFalse(onDisk.contains("482-913"));
        assertFalse(onDisk.contains("482913"));

        // A string released later is scrubbed from already-stored notes too.
        Scratchpad pad2 = pad(null);
        pad2.write("g", "observation", "SMS said 604 219 is your code");
        assertEquals(1, pad2.redactStored(List.of(new HighRiskRedactor.Released("604219", "Messages"))));
        assertFalse(pad2.read("g").get(1).text().contains("604"));
        onDisk = new String(Files.readAllBytes(pad2.file().toPath()), StandardCharsets.UTF_8);
        assertFalse(onDisk.contains("604 219"));
        assertTrue(audits.stream().anyMatch(m -> "scratchpad.redacted".equals(m.get("event")) && "g".equals(m.get("goalId"))));
    }

    @Test
    public void atomicPersistenceSurvivesRestartAndLeavesNoTempFile() throws Exception {
        Scratchpad pad = pad(null);
        pad.write("goal-a", "breadcrumb", "step one done");
        pad.write("goal-a", "breadcrumb", "step two done");
        pad.write("goal-b", "observation", "seen");
        assertTrue(pad.file().isFile());
        assertEquals(Scratchpad.FILE_NAME, pad.file().getName());
        assertFalse(new File(dir, Scratchpad.FILE_NAME + ".tmp").exists());
        JSONObject json = new JSONObject(new String(Files.readAllBytes(pad.file().toPath()), StandardCharsets.UTF_8));
        assertEquals(2, json.getJSONObject("goals").getJSONArray("goal-a").length());

        Scratchpad reloaded = pad(null);
        assertEquals(2, reloaded.read("goal-a").size());
        assertEquals("step two done", reloaded.read("goal-a").get(1).text());
        // Note ids keep increasing across restarts (no id reuse).
        Scratchpad.WriteResult w = reloaded.write("goal-a", "x", "step three");
        assertEquals("n4", w.note().noteId());

        reloaded.clear("goal-a");
        assertTrue(pad(null).read("goal-a").isEmpty());
    }

    @Test
    public void persistFailureChangesNothingAndCorruptFileLoadsEmpty() throws Exception {
        File notADir = new File(dir, "blocker");
        Files.write(notADir.toPath(), new byte[] {1});
        Scratchpad broken = new Scratchpad(new File(notADir, "files"), clock::get, writable::get, audits::add,
                List::of, null);
        Scratchpad.WriteResult w = broken.write("g", "x", "hello");
        assertEquals(Scratchpad.WriteStatus.FAILED_PERSIST, w.status());
        assertTrue(broken.read("g").isEmpty());
        assertTrue(audits.stream().anyMatch(m -> "scratchpad.persist_failed".equals(m.get("event"))));

        Files.write(new File(dir, Scratchpad.FILE_NAME).toPath(), "{not json".getBytes(StandardCharsets.UTF_8));
        Scratchpad fromCorrupt = pad(null);
        assertTrue(fromCorrupt.goalIds().isEmpty());
        assertTrue(audits.stream().anyMatch(m -> "scratchpad.load_failed".equals(m.get("event"))));
    }

    @Test
    public void auditUnwritableRefusesWrites() {
        Scratchpad pad = pad(null);
        writable.set(false);
        assertEquals(Scratchpad.WriteStatus.REFUSED_AUDIT_UNAVAILABLE, pad.write("g", "x", "note").status());
        assertEquals(-1, pad.clear("g"));
        assertTrue(pad.read("g").isEmpty());
    }

    @Test(expected = IllegalArgumentException.class)
    public void deviceEncryptedStorageRefused() {
        new Scratchpad(new File("/data/user_de/0/com.vos.actuator/files"), clock::get, FastTools.AuditGate.OPEN,
                audits::add, List::of, null);
    }

    @Test
    public void toolHandlerScopesToCallGoal() throws Exception {
        Scratchpad pad = pad(null);
        ScratchpadTool tool = new ScratchpadTool(pad);
        ToolResult w = tool.handle(new ToolCall("notes.scratchpad", CrewRole.OPERATOR, "goal-1", "t", 1,
                new JSONObject().put("op", "write").put("kind", "breadcrumb").put("text", "first").put("goalId", "goal-2")));
        assertEquals(ToolResult.Status.VERIFIED, w.status());
        assertTrue(pad.read("goal-2").isEmpty());
        ToolResult list = tool.handle(new ToolCall("notes.scratchpad", CrewRole.OPERATOR, "goal-1", "t", 1,
                new JSONObject().put("op", "list")));
        assertEquals(1, list.data().getInt("count"));
        ToolResult read = tool.handle(new ToolCall("notes.scratchpad", CrewRole.OPERATOR, "goal-1", "t", 1,
                new JSONObject().put("op", "read")));
        assertEquals("first", read.data().getJSONArray("notes").getJSONObject(0).getString("text"));
        ToolResult other = tool.handle(new ToolCall("notes.scratchpad", CrewRole.OPERATOR, "goal-2", "t", 1,
                new JSONObject().put("op", "read")));
        assertEquals(0, other.data().getJSONArray("notes").length());
        ToolResult bad = tool.handle(new ToolCall("notes.scratchpad", CrewRole.OPERATOR, "goal-1", "t", 1,
                new JSONObject().put("op", "explode")));
        assertEquals(ToolResult.Status.FAILED, bad.status());
        ToolResult tooBig = tool.handle(new ToolCall("notes.scratchpad", CrewRole.OPERATOR, "goal-1", "t", 1,
                new JSONObject().put("op", "write").put("text", "x".repeat(5_000))));
        assertEquals(ToolResult.Status.FAILED, tooBig.status());
        assertEquals("refused_entry_too_large", tooBig.reason());
        assertNotNull(tool.handle(new ToolCall("notes.scratchpad", CrewRole.OPERATOR, "goal-1", "t", 1,
                new JSONObject().put("op", "clear"))));
        assertTrue(pad.read("goal-1").isEmpty());
    }
}
