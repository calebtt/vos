package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.ipc.HighRiskRedactor;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Pure-JVM verification of M2-CTX-01 (#276, #277) actuator-side TaskRecord redaction. */
public class TaskRecordTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void redactsAllCodeSpellingsAndCrossFieldSplitsOnCloseWithoutAuditingDigits() throws Exception {
        File dir = tmp.newFolder("tasks");
        List<Map<String, Object>> audits = new ArrayList<>();
        TaskRecord rec = new TaskRecord("task-otp-1", "turn-1", dir, audits::add);
        rec.setAnswer("Messages said your code is 482-913.");
        rec.addAction("read_notifications -> returned 482 913");
        rec.addWorkLog("Read code 482913 from Messages; split tail 482");
        rec.addWorkLog("913 confirmed to owner.");
        rec.addCompaction(new TaskRecord.CompactionEntry(
                900, 260, 800, 6, List.of("app:com.fixture.chat"), "owner+app", "xai:grok-4.20"));

        List<HighRiskRedactor.Released> released = List.of(
                new HighRiskRedactor.Released("482-913", "Messages"));
        int replaced = rec.closeAndRedact(released);

        assertEquals(4, replaced);
        assertEquals(4, rec.highRiskReplacedCount());
        assertTrue(rec.isClosed());

        String recordJson = rec.toJson().toString();
        assertFalse("482-913 must not survive", recordJson.contains("482-913"));
        assertFalse("482 913 must not survive", recordJson.contains("482 913"));
        assertFalse("482913 must not survive", recordJson.contains("482913"));
        assertFalse("split tail 482 must not survive", recordJson.contains("tail 482"));
        assertTrue("placeholder must name source app", recordJson.contains("a code from Messages"));

        // On-disk JSON also holds zero digits of the code
        File onDisk = new File(dir, "task-otp-1.json");
        assertTrue(onDisk.isFile());
        String diskText = new String(Files.readAllBytes(onDisk.toPath()), StandardCharsets.UTF_8);
        assertFalse(diskText.contains("482"));
        assertFalse(diskText.contains("913"));
        assertTrue(diskText.contains("\"high_risk_replaced\":4"));

        // Audit line carries count only, never the string
        assertEquals(1, audits.size());
        assertEquals("task_record.high_risk_redact", audits.get(0).get("event"));
        assertEquals(4, audits.get(0).get("replaced"));
        assertEquals(true, audits.get(0).get("saved"));
        assertFalse(audits.toString().contains("482"));
        assertFalse(audits.toString().contains("913"));

        // Closed record rejects further writes
        assertThrows(IllegalStateException.class, () -> rec.addWorkLog("late write"));
    }
}
