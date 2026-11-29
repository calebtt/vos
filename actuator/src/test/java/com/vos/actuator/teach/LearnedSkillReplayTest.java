package com.vos.actuator.teach;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.vos.actuator.teach.DemoStep.ActionKind;
import com.vos.actuator.teach.LearnedSkill.EffectClass;
import com.vos.actuator.teach.SkillReplayEngine.ReplayResult;
import com.vos.actuator.teach.SkillReplayEngine.Status;
import com.vos.actuator.teach.SkillReplayEngine.StepOutcome;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Test;

/** M3-TEACH-01 (decision 44, #251, #252): recorder, skill library, and replay engine. */
public class LearnedSkillReplayTest {
    private static final String MSG = "com.example.messages";
    private static final String CONTACTS = "com.example.contacts";
    private static final String BANK = "com.example.bank";

    private final List<Map<String, Object>> audits = new ArrayList<>();

    // ---------------------------------------------------------------- helpers

    private static List<String> events(List<Map<String, Object>> audits) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> e : audits) {
            out.add((String) e.get("event"));
        }
        return out;
    }

    private static boolean auditsContain(List<Map<String, Object>> audits, String needle) {
        for (Map<String, Object> e : audits) {
            if (e.toString().contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /** Demo: open contacts, pick recipient (slot), type message body (slot), tap send. */
    private DemoTrace recordSendMessageDemo(DemonstrationRecorder rec) {
        rec.start();
        rec.record(MSG, ActionKind.TAP, "fab_new_chat", null, false, "inbox");
        rec.record(CONTACTS, ActionKind.TYPE, "search_box", "Alex", false, "contact_picker", "recipient");
        rec.record(CONTACTS, ActionKind.TAP, "first_result", null, false, "contact_picker");
        rec.record(MSG, ActionKind.TYPE, "compose_field", "running late", false, "compose", "body");
        rec.record(MSG, ActionKind.TAP, "send_button", null, false, "compose");
        return rec.finish();
    }

    private LearnedSkill sendSkill(EffectClass effect) {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        recordSendMessageDemo(rec);
        return rec.compile("send_message", "text someone", true, effect, "thread_view");
    }

    /** Scripted runner: each step lands in the step's package, final marker configurable. */
    private static final class ScriptedRunner implements SkillReplayEngine.StepRunner {
        final List<String> typed = new ArrayList<>();
        final List<Integer> executed = new ArrayList<>();
        String finalMarker = "thread_view";
        int driftAtStep = -1;
        String driftPackage = "com.evil.ads";
        int failAtStep = -1;
        Runnable beforeStep = () -> { };
        int totalSteps;

        ScriptedRunner(int totalSteps) {
            this.totalSteps = totalSteps;
        }

        @Override
        public StepOutcome executeStep(DemoStep step, String resolvedText) {
            beforeStep.run();
            executed.add(step.stepIndex());
            if (resolvedText != null) {
                typed.add(resolvedText);
            }
            if (step.stepIndex() == failAtStep) {
                return new StepOutcome(false, step.packageName(), "error");
            }
            String pkg = step.stepIndex() == driftAtStep ? driftPackage : step.packageName();
            String marker = step.stepIndex() == totalSteps - 1 ? finalMarker : "screen_" + step.stepIndex();
            return new StepOutcome(true, pkg, marker);
        }
    }

    // ---------------------------------------------------------------- recording

    @Test
    public void recordsSemanticStepsAndExactPackageScope() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        DemoTrace trace = recordSendMessageDemo(rec);

        assertEquals(5, trace.steps().size());
        assertEquals(Set.of(MSG, CONTACTS), trace.allowedPackages());
        assertFalse(trace.overflowed());
        DemoStep tap = trace.steps().get(0);
        assertEquals(0, tap.stepIndex());
        assertEquals(ActionKind.TAP, tap.actionKind());
        assertEquals("fab_new_chat", tap.semanticTarget());
        assertEquals("inbox", tap.screenMarker());
        assertNull("non-TYPE steps never carry text", tap.textInput());
        assertEquals("<SLOT:recipient>", trace.steps().get(1).textInput());
        assertEquals("Alex", trace.slotDefaults().get("recipient"));
        assertFalse(trace.steps().get(1).requiresRuntimeInput());
        assertTrue(events(audits).contains("teach.demo_started"));
        assertTrue(events(audits).contains("teach.demo_finished"));
    }

    @Test
    public void literalTypedTextIsKeptWhenNotSecret() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        rec.start();
        DemoStep s = rec.record(MSG, ActionKind.TYPE, "search", "pizza near me", false, "search");
        assertEquals("pizza near me", s.textInput());
        assertFalse(s.requiresRuntimeInput());
        assertFalse(events(audits).contains("teach.secret_stripped"));
    }

    @Test
    public void notRecordingRefusesSteps() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        assertNull(rec.record(MSG, ActionKind.TAP, "x", null, false, "s"));
        assertFalse(rec.isRecording());
    }

    @Test
    public void enforcesMaxDemoStepsAndOverflowBlocksCompile() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        rec.start();
        for (int i = 0; i < DemonstrationRecorder.MAX_DEMO_STEPS; i++) {
            assertNotNull(rec.record(MSG, ActionKind.SCROLL, "list", null, false, "feed"));
        }
        assertNull(rec.record(MSG, ActionKind.TAP, "item", null, false, "feed"));
        DemoTrace trace = rec.finish();
        assertEquals(DemonstrationRecorder.MAX_DEMO_STEPS, trace.steps().size());
        assertTrue(trace.overflowed());
        assertTrue(events(audits).contains("teach.step_refused"));
        try {
            rec.compile("scroller", "scroll feed", true, EffectClass.READ, "feed");
            fail("overflowed trace must not compile");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("trace_overflowed"));
        }
    }

    @Test
    public void enforcesBoundedPackageScope() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        rec.start();
        for (int i = 0; i < DemonstrationRecorder.MAX_DEMO_PACKAGES; i++) {
            assertNotNull(rec.record("com.example.app" + i, ActionKind.TAP, "b", null, false, "s"));
        }
        assertNull(rec.record("com.example.extra", ActionKind.TAP, "b", null, false, "s"));
        // A package already in scope is still fine (but the trace is overflowed now).
        assertNotNull(rec.record("com.example.app0", ActionKind.BACK, null, null, false, "s"));
        DemoTrace trace = rec.finish();
        assertFalse(trace.allowedPackages().contains("com.example.extra"));
        assertTrue(trace.overflowed());
    }

    // ---------------------------------------------------------------- secret stripping

    @Test
    public void sensitiveFieldTextIsNeverStored() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        rec.start();
        DemoStep s = rec.record(BANK, ActionKind.TYPE, "pin_field", "hunter", true, "login");
        assertEquals("<SLOT:secret_input>", s.textInput());
        assertTrue(s.requiresRuntimeInput());
        assertTrue(s.sensitiveField());
        assertTrue(events(audits).contains("teach.secret_stripped"));
        assertFalse("audit must not contain the secret", auditsContain(audits, "hunter"));
        DemoTrace trace = rec.finish();
        assertEquals(Set.of("secret_input"), trace.runtimeOnlySlots());
        assertFalse(trace.slotDefaults().containsKey("secret_input"));
    }

    @Test
    public void secretPatternsAreStrippedEvenWithoutSensitiveFlag() {
        String[] secrets = {
            "482913",                       // OTP
            "G-482913",                     // Google-style OTP
            "4111 1111 1111 1111",          // card number
            "Tr0ub4dorXyz",                 // password/key shape
            "my password is swordfish",     // secret word
        };
        for (String raw : secrets) {
            audits.clear();
            DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
            rec.start();
            DemoStep s = rec.record(BANK, ActionKind.TYPE, "field", raw, false, "form");
            assertEquals(raw, "<SLOT:secret_input>", s.textInput());
            assertTrue(raw, s.requiresRuntimeInput());
            assertTrue(raw, events(audits).contains("teach.secret_stripped"));
            assertFalse(raw, auditsContain(audits, raw));
            DemoTrace trace = rec.finish();
            assertFalse(raw, trace.toString().contains(raw));
        }
    }

    @Test
    public void multipleSecretsGetDistinctSlotsAndSecretParameterSlotKeepsName() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        rec.start();
        DemoStep a = rec.record(BANK, ActionKind.TYPE, "user_pin", "1234", true, "login");
        DemoStep b = rec.record(BANK, ActionKind.TYPE, "otp", "482913", false, "otp");
        DemoStep c = rec.record(BANK, ActionKind.TYPE, "pass", "abc", true, "login", "bank_pass");
        assertEquals("<SLOT:secret_input>", a.textInput());
        assertEquals("<SLOT:secret_input_2>", b.textInput());
        assertEquals("<SLOT:bank_pass>", c.textInput());
        assertTrue(c.requiresRuntimeInput());
        DemoTrace trace = rec.finish();
        assertTrue(trace.slotDefaults().isEmpty());
        assertEquals(Set.of("secret_input", "secret_input_2", "bank_pass"), trace.runtimeOnlySlots());
    }

    @Test
    public void codeLikeLabelsAreRedacted() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        rec.start();
        DemoStep s = rec.record(MSG, ActionKind.TAP, "Your code is 482913", null, false, "Code 604219");
        assertEquals(DemonstrationRecorder.REDACTED_LABEL, s.semanticTarget());
        assertEquals(DemonstrationRecorder.REDACTED_LABEL, s.screenMarker());
        assertFalse(auditsContain(audits, "482913"));
    }

    @Test
    public void typedSlotTokenIsTreatedAsUntrusted() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        rec.start();
        DemoStep s = rec.record(MSG, ActionKind.TYPE, "f", "hi <SLOT:other>", false, "c");
        assertTrue(s.requiresRuntimeInput());
        assertEquals("<SLOT:secret_input>", s.textInput());
    }

    // ---------------------------------------------------------------- compile

    @Test
    public void compileRequiresOwnerConfirmation() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        recordSendMessageDemo(rec);
        try {
            rec.compile("send_message", "text someone", false, EffectClass.IRREVERSIBLE, "thread_view");
            fail();
        } catch (IllegalStateException expected) {
            assertTrue(events(audits).contains("teach.compile_refused"));
        }
    }

    @Test
    public void compileRefusesEmptyTraceAndMissingTrace() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        try {
            rec.compile("x", "y", true, EffectClass.READ, "end");
            fail();
        } catch (IllegalStateException expected) {
            // no finished trace
        }
        rec.start();
        rec.finish();
        try {
            rec.compile("x", "y", true, EffectClass.READ, "end");
            fail();
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("empty_trace"));
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void compileRequiresExpectedEndMarker() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        recordSendMessageDemo(rec);
        rec.compile("send_message", "text someone", true, EffectClass.REVERSIBLE, " ");
    }

    @Test
    public void compiledSkillCarriesTraceData() {
        LearnedSkill skill = sendSkill(EffectClass.IRREVERSIBLE);
        assertEquals("send_message", skill.skillId());
        assertEquals("text someone", skill.triggerPhrase());
        assertEquals(EffectClass.IRREVERSIBLE, skill.effectClass());
        assertEquals("thread_view", skill.expectedEndMarker());
        assertEquals(Set.of(MSG, CONTACTS), skill.allowedPackages());
        assertEquals(Set.of("recipient", "body"), skill.slotNames());
        assertTrue(skill.runtimeOnlySlots().isEmpty());
        assertEquals(6, skill.describe().size());
        assertTrue(events(audits).contains("teach.skill_compiled"));
    }

    // ---------------------------------------------------------------- JSON & library

    @Test
    public void jsonRoundTripPreservesSkill() throws Exception {
        LearnedSkill skill = sendSkill(EffectClass.REVERSIBLE);
        LearnedSkill back = LearnedSkill.fromJson(new JSONObject(skill.toJson().toString()));
        assertEquals(skill.skillId(), back.skillId());
        assertEquals(skill.triggerPhrase(), back.triggerPhrase());
        assertEquals(skill.steps(), back.steps());
        assertEquals(skill.allowedPackages(), back.allowedPackages());
        assertEquals(skill.effectClass(), back.effectClass());
        assertEquals(skill.expectedEndMarker(), back.expectedEndMarker());
        assertEquals(skill.slotDefaults(), back.slotDefaults());
    }

    @Test
    public void fromJsonRejectsTamperedSkills() throws Exception {
        LearnedSkill skill = sendSkill(EffectClass.READ);
        // Raw secret smuggled into a step.
        JSONObject t1 = skill.toJson();
        t1.getJSONArray("steps").getJSONObject(1).put("textInput", "482913");
        assertRejected(t1);
        // Step outside allowed packages.
        JSONObject t2 = skill.toJson();
        t2.getJSONArray("steps").getJSONObject(0).put("packageName", "com.evil.ads");
        assertRejected(t2);
        // Default attached to a runtime-only slot.
        JSONObject t3 = skill.toJson();
        t3.getJSONArray("steps").getJSONObject(1).put("requiresRuntimeInput", true);
        assertRejected(t3);
        // Sensitive TYPE step that does not require runtime input.
        JSONObject t4 = skill.toJson();
        t4.getJSONArray("steps").getJSONObject(3).put("sensitiveField", true);
        assertRejected(t4);
        // Unknown version.
        JSONObject t5 = skill.toJson();
        t5.put("version", 99);
        assertRejected(t5);
    }

    private static void assertRejected(JSONObject o) {
        try {
            LearnedSkill.fromJson(o);
            fail("expected rejection: " + o);
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    @Test
    public void libraryPersistsListsInspectsAndForgetsAcrossRestart() throws Exception {
        File dir = Files.createTempDirectory("vos-skills-").toFile();
        File file = new File(dir, "skills.json");
        try {
            SkillLibrary lib = new SkillLibrary(file, audits::add);
            LearnedSkill send = sendSkill(EffectClass.IRREVERSIBLE);
            lib.save(send);
            DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
            rec.start();
            rec.record(MSG, ActionKind.TAP, "inbox_tab", null, false, "inbox");
            rec.finish();
            LearnedSkill read = rec.compile("open_inbox", "show my messages", true, EffectClass.READ, "inbox");
            lib.save(read);
            assertTrue(events(audits).contains("teach.skill_saved"));

            SkillLibrary reloaded = new SkillLibrary(file, audits::add);
            assertEquals(List.of("send_message", "open_inbox"), reloaded.list());
            assertEquals(send.steps(), reloaded.get("send_message").steps());
            assertEquals("open_inbox", reloaded.findByTrigger("  Show My Messages ").skillId());

            assertTrue(reloaded.forget("send_message"));
            assertFalse(reloaded.forget("send_message"));
            assertTrue(events(audits).contains("teach.skill_forgotten"));

            SkillLibrary again = new SkillLibrary(file, audits::add);
            assertEquals(List.of("open_inbox"), again.list());
            assertNull(again.get("send_message"));
        } finally {
            new File(dir, "skills.json").delete();
            dir.delete();
        }
    }

    @Test
    public void persistedFileHoldsNoSecrets() throws Exception {
        File dir = Files.createTempDirectory("vos-skills-").toFile();
        File file = new File(dir, "skills.json");
        try {
            DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
            rec.start();
            rec.record(BANK, ActionKind.TYPE, "pin", "9917", true, "login");
            rec.record(BANK, ActionKind.TYPE, "otp", "482913", false, "otp");
            rec.record(BANK, ActionKind.TAP, "balance", null, false, "home");
            rec.finish();
            LearnedSkill skill = rec.compile("check_balance", "check my balance", true, EffectClass.READ, "home");
            new SkillLibrary(file, audits::add).save(skill);
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            assertFalse(text.contains("9917"));
            assertFalse(text.contains("482913"));
            assertTrue(text.contains("<SLOT:secret_input>"));
        } finally {
            file.delete();
            dir.delete();
        }
    }

    @Test
    public void libraryLoadSkipsCorruptEntries() throws Exception {
        File dir = Files.createTempDirectory("vos-skills-").toFile();
        File file = new File(dir, "skills.json");
        try {
            LearnedSkill skill = sendSkill(EffectClass.READ);
            JSONObject bad = skill.toJson();
            bad.put("skillId", "Bad Id!");
            JSONObject root = new JSONObject();
            root.put("version", 1);
            root.put("skills", new org.json.JSONArray().put(skill.toJson()).put(bad));
            Files.write(file.toPath(), root.toString().getBytes(StandardCharsets.UTF_8));
            SkillLibrary lib = new SkillLibrary(file, audits::add);
            assertEquals(List.of("send_message"), lib.list());
            assertTrue(events(audits).contains("teach.skill_rejected"));
        } finally {
            file.delete();
            dir.delete();
        }
    }

    // ---------------------------------------------------------------- replay

    @Test
    public void replayHappyPathWithParameterSubstitution() {
        LearnedSkill skill = sendSkill(EffectClass.REVERSIBLE);
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        SkillReplayEngine engine = new SkillReplayEngine(runner, null, audits::add);

        ReplayResult r = engine.replay(skill, "full", Map.of("recipient", "Jordan"));
        assertEquals(Status.VERIFIED, r.status());
        assertEquals(5, r.stepsExecuted());
        assertEquals(List.of("Jordan", "running late"), runner.typed); // runtime value + default
        List<String> ev = events(audits);
        assertTrue(ev.contains("teach.replay_start"));
        assertEquals(5, ev.stream().filter("teach.replay_step"::equals).count());
        assertTrue(ev.contains("teach.replay_complete"));
        assertFalse("runtime values never audited", auditsContain(audits, "Jordan"));
    }

    @Test
    public void substitutionIsSinglePassAndRejectsInjectedTokens() {
        assertEquals("hi <SLOT:b>", SkillReplayEngine.substitute("hi <SLOT:a>", Map.of("a", "<SLOT:b>", "b", "x")));
        LearnedSkill skill = sendSkill(EffectClass.READ);
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        ReplayResult r = new SkillReplayEngine(runner, null, audits::add)
                .replay(skill, "full", Map.of("recipient", "<SLOT:body>"));
        assertEquals(Status.INVALID_PARAM, r.status());
        assertEquals(0, runner.executed.size());
        ReplayResult r2 = new SkillReplayEngine(runner, null, audits::add)
                .replay(skill, "full", Map.of("recipient", "a\nb"));
        assertEquals(Status.INVALID_PARAM, r2.status());
    }

    @Test
    public void scopeDriftStopsImmediately() {
        LearnedSkill skill = sendSkill(EffectClass.REVERSIBLE);
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        runner.driftAtStep = 1;
        ReplayResult r = new SkillReplayEngine(runner, null, audits::add).replay(skill, "full", Map.of());
        assertEquals(Status.SCOPE_DRIFT, r.status());
        assertEquals(2, r.stepsExecuted());
        assertEquals(List.of(0, 1), runner.executed);
        assertTrue(events(audits).contains("teach.replay_drift"));
    }

    @Test
    public void nullPackageCountsAsDrift() {
        LearnedSkill skill = sendSkill(EffectClass.READ);
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        runner.driftAtStep = 0;
        runner.driftPackage = null;
        ReplayResult r = new SkillReplayEngine(runner, null, audits::add).replay(skill, "full", Map.of());
        assertEquals(Status.SCOPE_DRIFT, r.status());
        assertEquals(1, r.stepsExecuted());
    }

    @Test
    public void irreversibleRequiresConfirmationBeforeAnyStep() {
        LearnedSkill skill = sendSkill(EffectClass.IRREVERSIBLE);
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        AtomicInteger asked = new AtomicInteger();
        AtomicReference<Map<String, String>> shown = new AtomicReference<>();
        SkillReplayEngine refuse = new SkillReplayEngine(runner, (s, p) -> {
            asked.incrementAndGet();
            shown.set(p);
            return false;
        }, audits::add);
        ReplayResult r = refuse.replay(skill, "full", Map.of("recipient", "Jordan"));
        assertEquals(Status.NOT_CONFIRMED, r.status());
        assertEquals(0, r.stepsExecuted());
        assertTrue(runner.executed.isEmpty());
        assertEquals(1, asked.get());
        assertEquals("Jordan", shown.get().get("recipient"));
        assertEquals("running late", shown.get().get("body"));

        SkillReplayEngine approve = new SkillReplayEngine(runner, (s, p) -> true, audits::add);
        assertEquals(Status.VERIFIED, approve.replay(skill, "full", Map.of()).status());
        assertTrue(events(audits).contains("teach.replay_confirmed"));
    }

    @Test
    public void irreversibleWithNoGateOrThrowingGateIsRefused() {
        LearnedSkill skill = sendSkill(EffectClass.IRREVERSIBLE);
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        assertEquals(Status.NOT_CONFIRMED,
                new SkillReplayEngine(runner, null, audits::add).replay(skill, "full", Map.of()).status());
        assertEquals(Status.NOT_CONFIRMED, new SkillReplayEngine(runner, (s, p) -> {
            throw new IllegalStateException("ui gone");
        }, audits::add).replay(skill, "full", Map.of()).status());
        assertTrue(runner.executed.isEmpty());
    }

    @Test
    public void quietPausedAndUnknownModesRefuseReplay() {
        LearnedSkill skill = sendSkill(EffectClass.READ);
        for (String mode : new String[] {"quiet", "paused", "QUIET", "bogus", null}) {
            ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
            ReplayResult r = new SkillReplayEngine(runner, (s, p) -> true, audits::add)
                    .replay(skill, mode, Map.of());
            assertEquals(String.valueOf(mode), Status.MODE_REFUSED, r.status());
            assertEquals(0, r.stepsExecuted());
            assertTrue(runner.executed.isEmpty());
        }
        assertTrue(events(audits).contains("teach.replay_refused"));
        // " FULL " normalizes to FULL.
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        assertEquals(Status.VERIFIED,
                new SkillReplayEngine(runner, null, audits::add).replay(skill, " FULL ", Map.of()).status());
    }

    @Test
    public void pauseMidReplayStopsBeforeNextStep() {
        LearnedSkill skill = sendSkill(EffectClass.READ);
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        AtomicReference<String> mode = new AtomicReference<>("full");
        runner.beforeStep = () -> {
            if (runner.executed.size() == 1) {
                mode.set("paused");
            }
        };
        ReplayResult r = new SkillReplayEngine(runner, null, audits::add).replay(skill, mode::get, Map.of());
        assertEquals(Status.MODE_REFUSED, r.status());
        assertEquals(2, r.stepsExecuted());
    }

    @Test
    public void missingRuntimeSlotNeverSubmitsPlaceholder() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        rec.start();
        rec.record(BANK, ActionKind.TAP, "login", null, false, "welcome");
        rec.record(BANK, ActionKind.TYPE, "pin", "2468", true, "login");
        rec.record(BANK, ActionKind.TAP, "submit", null, false, "login");
        rec.finish();
        LearnedSkill skill = rec.compile("bank_login", "open my bank", true, EffectClass.READ, "accounts");

        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        runner.finalMarker = "accounts";
        SkillReplayEngine engine = new SkillReplayEngine(runner, null, audits::add);
        ReplayResult missing = engine.replay(skill, "full", Map.of());
        assertEquals(Status.MISSING_REQUIRED_SLOT, missing.status());
        assertEquals(0, missing.stepsExecuted());
        assertTrue(runner.typed.isEmpty());

        ReplayResult empty = engine.replay(skill, "full", Map.of("secret_input", ""));
        assertEquals(Status.MISSING_REQUIRED_SLOT, empty.status());

        audits.clear();
        ReplayResult ok = engine.replay(skill, "full", Map.of("secret_input", "1357"));
        assertEquals(Status.VERIFIED, ok.status());
        assertEquals(List.of("1357"), runner.typed);
        assertFalse("secret runtime values never audited", auditsContain(audits, "1357"));
    }

    @Test
    public void irreversibleGateSeesMaskedSecretSlots() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        rec.start();
        rec.record(BANK, ActionKind.TYPE, "payee", "Sam", false, "pay", "payee");
        rec.record(BANK, ActionKind.TYPE, "pin", "2468", true, "pay");
        rec.record(BANK, ActionKind.TAP, "pay_now", null, false, "pay");
        rec.finish();
        LearnedSkill skill = rec.compile("pay_sam", "pay sam", true, EffectClass.IRREVERSIBLE, "receipt");
        Map<String, String> seen = new HashMap<>();
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        runner.finalMarker = "receipt";
        ReplayResult r = new SkillReplayEngine(runner, (s, p) -> {
            seen.putAll(p);
            return true;
        }, audits::add).replay(skill, "full", Map.of("secret_input", "1357"));
        assertEquals(Status.VERIFIED, r.status());
        assertEquals("Sam", seen.get("payee"));
        assertEquals(SkillReplayEngine.MASK, seen.get("secret_input"));
    }

    @Test
    public void endStateOracleMismatchIsUnverified() {
        LearnedSkill skill = sendSkill(EffectClass.REVERSIBLE);
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        runner.finalMarker = "error_dialog";
        ReplayResult r = new SkillReplayEngine(runner, null, audits::add).replay(skill, "full", Map.of());
        assertEquals(Status.UNVERIFIED_END_STATE, r.status());
        assertEquals(5, r.stepsExecuted());
        Map<String, Object> last = audits.get(audits.size() - 1);
        assertEquals("teach.replay_complete", last.get("event"));
        assertEquals("UNVERIFIED_END_STATE", last.get("status"));
    }

    @Test
    public void failedOrThrowingStepStops() {
        LearnedSkill skill = sendSkill(EffectClass.READ);
        ScriptedRunner runner = new ScriptedRunner(skill.steps().size());
        runner.failAtStep = 2;
        ReplayResult r = new SkillReplayEngine(runner, null, audits::add).replay(skill, "full", Map.of());
        assertEquals(Status.STEP_FAILED, r.status());
        assertEquals(3, r.stepsExecuted());

        ReplayResult r2 = new SkillReplayEngine((step, text) -> {
            throw new RuntimeException("node vanished");
        }, null, audits::add).replay(skill, "full", Map.of());
        assertEquals(Status.STEP_FAILED, r2.status());
        assertEquals(1, r2.stepsExecuted());
    }

    // ---------------------------------------------------------------- consolidated from TeachByDemo

    @Test
    public void imeKeyboardStepsAreDroppedAndNeverScoped() {
        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        rec.start();
        assertNull(rec.record("com.google.android.inputmethod.latin", ActionKind.TAP, "P", null, false, "ime"));
        assertNull(rec.record("org.dslul.openboard.inputmethod.latin", ActionKind.TAP, "W", null, false, "ime"));
        assertNull(rec.record("com.touchtype.swiftkey", ActionKind.TYPE, "key", "hunter2", false, "ime"));
        DemoStep real = rec.record(MSG, ActionKind.TAP, "inbox_tab", null, false, "inbox");
        assertNotNull(real);
        assertEquals("IME drops never consume a step index", 0, real.stepIndex());
        DemoTrace trace = rec.finish();
        assertEquals(1, trace.steps().size());
        assertEquals(Set.of(MSG), trace.allowedPackages());
        assertFalse(trace.overflowed());
        assertTrue(events(audits).contains("teach.ime_step_dropped"));
        assertFalse("audit never carries keyboard text", auditsContain(audits, "hunter2"));
        assertTrue(DemonstrationRecorder.isImePackage("com.example.ime"));
        assertFalse(DemonstrationRecorder.isImePackage(MSG));
        assertFalse(DemonstrationRecorder.isImePackage(null));
    }

    @Test
    public void commitTapSuggestsIrreversibleAndAuditsWeakerDeclaration() {
        assertTrue(DemonstrationRecorder.isCommitTarget("send_button"));
        assertTrue(DemonstrationRecorder.isCommitTarget("Pay Now"));
        assertTrue(DemonstrationRecorder.isCommitTarget("btn-delete"));
        assertTrue(DemonstrationRecorder.isCommitTarget("Place order"));
        assertFalse(DemonstrationRecorder.isCommitTarget("inbox_tab"));
        assertFalse(DemonstrationRecorder.isCommitTarget("payment_history"));
        assertFalse(DemonstrationRecorder.isCommitTarget(null));

        DemonstrationRecorder rec = new DemonstrationRecorder(audits::add);
        DemoTrace send = recordSendMessageDemo(rec);
        assertEquals(EffectClass.IRREVERSIBLE, DemonstrationRecorder.suggestEffectClass(send));

        // Typing "send" into a field is not a commit tap.
        DemonstrationRecorder rec2 = new DemonstrationRecorder(audits::add);
        rec2.start();
        rec2.record(MSG, ActionKind.TAP, "inbox_tab", null, false, "inbox");
        rec2.record(MSG, ActionKind.TYPE, "search", "send", false, "search");
        assertEquals(EffectClass.REVERSIBLE, DemonstrationRecorder.suggestEffectClass(rec2.finish()));
        assertEquals(EffectClass.REVERSIBLE, DemonstrationRecorder.suggestEffectClass(null));

        audits.clear();
        rec.compile("send_message", "text someone", true, EffectClass.REVERSIBLE, "thread_view");
        assertTrue(events(audits).contains("teach.effect_below_suggested"));
        audits.clear();
        rec.compile("send_message", "text someone", true, EffectClass.IRREVERSIBLE, "thread_view");
        assertFalse(events(audits).contains("teach.effect_below_suggested"));
        audits.clear();
        rec2.compile("search_send", "search send", true, EffectClass.READ, "search");
        assertFalse("no commit tap, no warning", events(audits).contains("teach.effect_below_suggested"));
    }

    @Test
    public void takeoverOfferIsVerifiedOnlyAndOncePerTask() {
        AtomicLong clock = new AtomicLong(1_000L);
        TakeoverOfferTracker t = new TakeoverOfferTracker(clock::get, 0, 0);
        assertFalse("unverified takeover never offers", t.shouldOfferOnce("task-1", false));
        assertFalse(t.shouldOfferOnce(null, true));
        assertFalse(t.shouldOfferOnce("  ", true));
        assertTrue(t.shouldOfferOnce("task-1", true));
        assertFalse("offered at most once per task", t.shouldOfferOnce("task-1", true));
        assertFalse("task id is trimmed", t.shouldOfferOnce(" task-1 ", true));
        assertTrue(t.shouldOfferOnce("task-2", true));
    }

    @Test
    public void takeoverOfferIsRateLimitedAcrossTasks() {
        AtomicLong clock = new AtomicLong(1_000L);
        TakeoverOfferTracker t = new TakeoverOfferTracker(clock::get, 60_000L, 0);
        assertTrue(t.shouldOfferOnce("a", true));
        clock.addAndGet(59_999L);
        assertFalse("within min interval", t.shouldOfferOnce("b", true));
        clock.addAndGet(1L);
        assertTrue("b was not consumed by the rate-limited attempt", t.shouldOfferOnce("b", true));
    }

    @Test
    public void takeoverOfferDeclineCooldownAndSuppression() {
        AtomicLong clock = new AtomicLong(0L);
        TakeoverOfferTracker t = new TakeoverOfferTracker(clock::get, 0, 1_000L);
        for (int i = 0; i < TakeoverOfferTracker.MAX_CONSECUTIVE_DECLINES; i++) {
            assertFalse(t.isSuppressed());
            assertTrue(t.shouldOfferOnce("task-" + i, true));
            t.recordDeclined();
            clock.addAndGet(999L);
            assertFalse("decline cooldown", t.shouldOfferOnce("probe-" + i, true));
            clock.addAndGet(1L);
        }
        assertTrue(t.isSuppressed());
        clock.addAndGet(1_000_000L);
        assertFalse("suppressed after repeated declines", t.shouldOfferOnce("later", true));

        t.reset();
        assertFalse(t.isSuppressed());
        assertTrue(t.shouldOfferOnce("later", true));
        t.recordDeclined();
        assertFalse(t.shouldOfferOnce("next", true));
        t.recordAccepted();
        assertTrue("accepting clears the cooldown", t.shouldOfferOnce("next", true));
    }

    @Test
    public void takeoverOfferMemoryIsBounded() {
        TakeoverOfferTracker t = new TakeoverOfferTracker(() -> 0L, 0, 0);
        for (int i = 0; i <= TakeoverOfferTracker.MAX_REMEMBERED_TASKS; i++) {
            assertTrue(t.shouldOfferOnce("task-" + i, true));
        }
        assertFalse(t.shouldOfferOnce("task-" + TakeoverOfferTracker.MAX_REMEMBERED_TASKS, true));
        assertTrue("oldest id evicted", t.shouldOfferOnce("task-0", true));
    }

    @Test(expected = IllegalArgumentException.class)
    public void takeoverOfferRejectsNegativeIntervals() {
        new TakeoverOfferTracker(() -> 0L, -1, 0);
    }
}
