package com.vos.actuator.worklog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.worklog.WorkLog.Action;
import com.vos.actuator.worklog.WorkLog.Step;
import com.vos.actuator.worklog.WorkLog.Verdict;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class WorkLogTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final Pattern DECIMAL = Pattern.compile("\\d+\\.\\d+|\\d+\\s*%");

    private final Fakes.ManualClock clock = new Fakes.ManualClock();
    private final Fakes.Sink chat = new Fakes.Sink();
    private final Fakes.Sink notif = new Fakes.Sink();
    private final Fakes.Audit audit = new Fakes.Audit();
    private final List<String> spoken = new ArrayList<>();

    private WorkLog.Builder base() {
        return WorkLog.builder().clock(clock).chat(chat).notification(notif).audit(audit).voice(spoken::add);
    }

    @Test
    public void stepLinesAreBuiltFromActionElementAndDiff() {
        assertEquals("Opened Settings > Display",
                WorkLog.stepLine(Step.open(1, null, Verdict.UNVERIFIED, "Settings", "Display")));
        assertEquals("Dark theme: off -> on (checked)",
                WorkLog.stepLine(Step.change(2, Action.TOGGLE, "Dark theme", "off", "on", "the switch", Verdict.VERIFIED)));
        assertEquals("Tapped Bluetooth", WorkLog.stepLine(Step.tap(3, "Bluetooth", null, null)));
        assertEquals("Brightness: 40 -> 80 (it looks like it worked)",
                WorkLog.stepLine(Step.change(4, Action.SET, "Brightness", "40", "80", "the slider", Verdict.SATISFIED)));
        assertEquals("Went back", WorkLog.stepLine(new Step(5, Action.BACK, null, null, null, null, null, null)));
        assertEquals("Typed \"pizza\" into Search",
                WorkLog.stepLine(Step.change(6, Action.TYPE, "Search", null, "pizza", null, null)));
        assertEquals("Wi-Fi: off -> on (check failed: the toggle)",
                WorkLog.stepLine(Step.change(7, Action.TOGGLE, "Wi-Fi", "off", "on", "the toggle", Verdict.FAILED)));
    }

    @Test
    public void typedPasswordIsNeverWritten() {
        WorkLog log = base().build();
        log.startTask("t1", "sign in", null);
        String line = log.agentStep("t1", Step.change(1, Action.TYPE, "Password", null, "hunter2!", null, null));
        assertEquals("Typed into Password (hidden)", line);
        for (String s : chat.lines) {
            assertFalse(s.contains("hunter2"));
        }
    }

    @Test
    public void resultsNameTheirCheckAndSatisfiedSaysItLooksLike() {
        assertEquals("Bluetooth is off. I checked the setting.",
                WorkLog.resultLine("Bluetooth is off", "the setting", Verdict.VERIFIED));
        String sat = WorkLog.resultLine("Dark theme is on", "the screen colors", Verdict.SATISFIED);
        assertTrue(sat, sat.toLowerCase().startsWith("it looks like"));
        assertTrue(sat, sat.contains("I checked the screen colors."));
        String failed = WorkLog.resultLine("Wi-Fi is on", "the toggle", Verdict.FAILED);
        assertTrue(failed, failed.contains("I checked the toggle."));
        assertTrue(failed.contains("couldn't confirm"));
    }

    @Test
    public void confidenceNumbersAreNeverReported() {
        String[] inputs = {
            "Bluetooth is off (confidence 0.93)",
            "Bluetooth is off, confidence: 87%",
            "Bluetooth is off 93% confident",
            "Bluetooth is off [p=0.81]",
            "Bluetooth is off with 0.9 certainty",
            "Bluetooth is off (score: 0.7)",
        };
        for (String in : inputs) {
            String out = WorkLog.resultLine(in, "the setting", Verdict.SATISFIED);
            assertFalse(in + " -> " + out, DECIMAL.matcher(out).find());
            assertFalse(out, out.toLowerCase().contains("confiden"));
            assertTrue(out, out.startsWith("It looks like Bluetooth is off."));
        }
        WorkLog log = base().build();
        log.startTask("t1", "turn on dark theme", null);
        String line = log.agentStep("t1",
                Step.change(1, Action.TOGGLE, "Dark theme (confidence 0.91)", "off", "on", "the switch", Verdict.VERIFIED));
        assertEquals("Dark theme: off -> on (checked)", line);
        String done = log.complete("t1", "Dark theme is on (p=0.88)", "the switch", Verdict.SATISFIED);
        assertEquals("It looks like Dark theme is on. I checked the switch.", done);
        for (String s : chat.lines) {
            assertFalse(s, DECIMAL.matcher(s).find());
        }
    }

    @Test
    public void linesGoToChatAndNotificationAndNarrationFollowsScreenReader() {
        WorkLog on = base().screenReaderActive(true).build();
        assertTrue(on.isNarrationOn());
        on.startTask("t1", "open display settings", null);
        on.agentStep("t1", Step.open(1, null, null, "Settings", "Display"));
        assertEquals(List.of("Opened Settings > Display"), chat.lines);
        assertEquals("Opened Settings > Display", notif.last());
        assertEquals(List.of("Opened Settings > Display"), spoken);

        spoken.clear();
        WorkLog off = base().screenReaderActive(false).build();
        assertFalse(off.isNarrationOn());
        off.startTask("t2", "open display settings", null);
        off.agentStep("t2", Step.open(1, null, null, "Settings", "Display"));
        assertTrue(spoken.isEmpty());
        off.setNarration(true);
        off.agentStep("t2", Step.tap(2, "Dark theme", null, null));
        assertEquals(List.of("Tapped Dark theme"), spoken);

        WorkLog explicit = base().screenReaderActive(true).narration(false).build();
        assertFalse(explicit.isNarrationOn());
    }

    @Test
    public void auditsEveryStep() {
        WorkLog log = base().build();
        log.startTask("t1", "goal", null);
        log.agentStep("t1", Step.open(1, null, null, "Settings"));
        log.agentStep("t1", Step.tap(2, "Display", null, null));
        assertEquals(2, audit.count(WorkLog.AUDIT_STEP));
        assertEquals(2, audit.last(WorkLog.AUDIT_STEP).get("step"));
        assertEquals("Tapped Display", audit.last(WorkLog.AUDIT_STEP).get("line"));
    }

    @Test
    public void releasedCodesAndLabeledSecretsAreRedactedEverywhere() throws Exception {
        File f = new File(tmp.getRoot(), "worklog.json");
        WorkLog log = base().screenReaderActive(true).file(f).build();
        log.startTask("t1", "enter the code 482913 from Messages", null);
        log.release("482913", "Messages");
        log.agentStep("t1", Step.change(1, Action.TYPE, "Verification code", null, "482-913", "the field", Verdict.VERIFIED));
        log.statusNote("t1", "Your login code is 739204");
        log.statusNote("t1", "Wi-Fi password: Tr0ub4dor&3, api_key=sk-test-abc");
        log.statusNote("t1", "Screen lock PIN: off -> on");

        List<String> all = new ArrayList<>(chat.lines);
        all.addAll(notif.lines);
        all.addAll(spoken);
        all.add(log.whyDidYouDoThat());
        all.add(log.whatAreYouDoing());
        all.add(audit.dump());
        all.add(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        for (String s : all) {
            assertFalse(s, s.contains("482913"));
            assertFalse(s, s.contains("482-913"));
            assertFalse(s, s.contains("739204"));
            assertFalse(s, s.contains("Tr0ub4dor"));
            assertFalse(s, s.contains("sk-test-abc"));
        }
        assertTrue(chat.lines.toString(), chat.lines.get(0).contains("a code from Messages"));
        assertTrue(chat.lines.toString(), chat.lines.contains("Screen lock PIN: off -> on"));
        // The goal was stored before the release; the labeled code was still caught.
        assertTrue(log.task("t1").goal(), log.task("t1").goal().contains("a released high-risk string"));
    }

    @Test
    public void releaseFromExtractsCodes() {
        WorkLog log = base().build();
        log.releaseFrom("G-604219 is your verification code", "Messages");
        assertEquals("Read a code from Messages", log.redact("Read 604219"));
        assertEquals("Read volume 7", log.redact("Read volume 7"));
    }

    @Test
    public void whatAreYouDoingAndWhyDidYouDoThat() {
        WorkLog log = base().build();
        assertEquals("Nothing right now.", log.whatAreYouDoing());
        assertEquals("I haven't done anything I can explain yet.", log.whyDidYouDoThat());
        log.startTask("t1", "Turn on dark theme", null);
        assertEquals("I'm working on: Turn on dark theme. I'm just starting.", log.whatAreYouDoing());
        log.agentStep("t1", Step.open(1, "the screen title", Verdict.VERIFIED, "Settings", "Display"));
        log.agentStep("t1", Step.change(2, Action.TOGGLE, "Dark theme", "off", "on", "the switch state", Verdict.VERIFIED));
        assertEquals("I'm working on: Turn on dark theme. Step 2: Dark theme: off -> on (checked).",
                log.whatAreYouDoing());
        assertEquals("You asked me to Turn on dark theme. At step 2 I did this: Dark theme: off -> on (checked)."
                + " Then I checked the switch state.", log.whyDidYouDoThat());
        assertEquals("You asked me to Turn on dark theme. At step 1 I did this: Opened Settings > Display (checked)."
                + " Then I checked the screen title.", log.whyDidYouDoThat(1));
        log.complete("t1", "Dark theme is on", "the switch state", Verdict.VERIFIED);
        assertEquals("Nothing right now. The last task, Turn on dark theme, is done.", log.whatAreYouDoing());
        assertTrue(log.whyDidYouDoThat().contains("step 2"));
    }

    @Test
    public void persistsAtomicallyAndReloads() throws Exception {
        File f = new File(tmp.getRoot(), "worklog.json");
        WorkLog log = base().file(f).build();
        log.startTask("t1", "Turn on dark theme", null);
        log.agentStep("t1", Step.change(1, Action.TOGGLE, "Dark theme", "off", "on", "the switch", Verdict.VERIFIED));
        log.recordThermal("t1", 1, 0.42f, "NONE");
        log.complete("t1", "Dark theme is on", "the switch", Verdict.VERIFIED);
        assertTrue(f.exists());
        assertFalse(new File(tmp.getRoot(), "worklog.json.tmp").exists());

        WorkLog again = WorkLog.builder().clock(clock).file(f).buildAndLoad();
        WorkLog.TaskView v = again.task("t1");
        assertNotNull(v);
        assertEquals(WorkLog.Status.COMPLETED, v.status());
        assertEquals(2, v.entries().size());
        assertEquals(WorkLogEntry.Kind.AGENT_STEP, v.entries().get(0).kind());
        assertEquals("the switch", v.entries().get(0).check());
        assertEquals(1, v.thermal().size());
        assertEquals(0.42f, v.thermal().get(0).headroom(), 1e-6);
        assertTrue(again.whyDidYouDoThat().contains("Dark theme: off -> on"));
    }

    @Test
    public void saveFailureIsAuditedAndKeepsMemory() throws Exception {
        File notADir = tmp.newFile("not-a-dir");
        WorkLog log = base().file(new File(notADir, "worklog.json")).build();
        log.startTask("t1", "goal", null);
        assertTrue(audit.count(WorkLog.AUDIT_SAVE_FAILED) >= 1);
        assertEquals("Opened Settings", log.agentStep("t1", Step.open(1, null, null, "Settings")));
        assertEquals(1, log.task("t1").entries().size());
    }

    @Test
    public void saveCreatesMissingParentAndHandlesNonFiniteHeadroom() throws Exception {
        File nested = new File(new File(tmp.getRoot(), "nested/worklog"), "worklog.json");
        WorkLog log = base().file(nested).build();
        log.startTask("t1", "goal", null);
        log.recordThermal("t1", 1, Float.POSITIVE_INFINITY, "SEVERE");
        assertEquals(0, audit.count(WorkLog.AUDIT_SAVE_FAILED));
        assertTrue(nested.isFile());

        WorkLog reloaded = WorkLog.builder().file(nested).buildAndLoad();
        assertEquals(1, reloaded.task("t1").thermal().size());
        assertTrue(Float.isNaN(reloaded.task("t1").thermal().get(0).headroom()));
    }

    @Test
    public void unreadableFileIsRefused() throws Exception {
        File f = tmp.newFile("worklog.json");
        Files.write(f.toPath(), "{\"schema\":\"other\"}".getBytes(StandardCharsets.UTF_8));
        try {
            WorkLog.builder().file(f).buildAndLoad();
            throw new AssertionError("expected IOException");
        } catch (java.io.IOException expected) {
            // refused, file untouched
        }
        assertEquals("{\"schema\":\"other\"}", new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void endedTaskTakesNoMoreSteps() {
        WorkLog log = base().build();
        log.startTask("t1", "goal", null);
        log.fail("t1", "the setting is missing");
        assertNull(log.agentStep("t1", Step.tap(1, "X", null, null)));
        assertEquals("I couldn't finish: the setting is missing.", log.task("t1").endReason());
    }

    @Test
    public void allEntryKindsHaveStableWireNames() {
        assertEquals("owner_step", WorkLogEntry.Kind.OWNER_STEP.wire());
        for (WorkLogEntry.Kind k : WorkLogEntry.Kind.values()) {
            assertEquals(k, WorkLogEntry.Kind.fromWire(k.wire()));
        }
    }
}
