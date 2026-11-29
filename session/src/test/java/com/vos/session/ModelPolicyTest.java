package com.vos.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Test;

public class ModelPolicyTest {
    private static ModelPolicy shipped() throws Exception {
        return new ModelPolicy(new String(Files.readAllBytes(Path.of("src/main/res/raw/model_policy.json")),
                StandardCharsets.UTF_8));
    }

    @Test
    public void theShippedPolicyBindsChatVoiceToTheXaiRealtimeModel() throws Exception {
        ModelPolicy p = shipped();
        ModelPolicy.Entry e = p.pick("chat_voice", null, false, x -> true);
        assertEquals("xai:grok-voice-3.0", e.id);
        assertEquals("realtime_voice", e.kind);
        assertEquals("wss://api.x.ai/v1/realtime", e.get("url"));
        assertEquals("grok-voice-3.0", e.get("model"));
        assertEquals("api.x.ai", e.fields.getJSONArray("egress_hosts").getString(0));
    }

    @Test
    public void theShippedProvisionalTurnDetectionReachesTheSessionUpdatePerPatience() throws Exception {
        ModelPolicy.Entry e = shipped().pick("chat_voice", null, false, x -> true);
        org.json.JSONObject td = e.fields.getJSONObject("turn_detection");
        assertTrue("the values are marked provisional until the Phone B sweep (#247)", td.getBoolean("provisional"));
        String[][] want = {{"standard", "600", "300"}, {"long", "1200", "300"}, {"extra_long", "2000", "400"}};
        for (String[] w : want) {
            org.json.JSONObject vad = new org.json.JSONObject(XaiRealtime.sessionUpdate("x", "ara", 16000,
                    new org.json.JSONArray(), TurnDetection.forPatience(e, w[0])))
                    .getJSONObject("session").getJSONObject("turn_detection");
            assertEquals(w[0], "server_vad", vad.getString("type"));
            assertEquals(w[0], Integer.parseInt(w[1]), vad.getInt("silence_duration_ms"));
            assertEquals(w[0], Integer.parseInt(w[2]), vad.getInt("prefix_padding_ms"));
            assertTrue(w[0] + ": never idle_timeout_ms", !vad.has("idle_timeout_ms"));
            assertEquals(w[0], 3, vad.length());
        }
    }

    @Test
    public void anUnavailableBackendIsSkippedAndNothingLeftIsNull() throws Exception {
        assertNull(shipped().pick("chat_voice", null, false, x -> false));
        assertNull(shipped().pick("unmapped_future_class", null, true, x -> true));
        assertEquals("xai:grok-4.20-0309-non-reasoning", shipped().pick("ui_step", null, false, x -> true).id);
        assertEquals("debug:scripted_ui", shipped().pick("ui_step", "debug:scripted_ui", true, x -> true).id);
        assertEquals("xai:grok-4.20-0309-non-reasoning",
                shipped().pick("ui_step", "debug:scripted_ui", false, x -> true).id);
    }

    @Test
    public void theDebugOverrideWorksOnlyInDebugBuilds() throws Exception {
        ModelPolicy p = shipped();
        assertEquals("debug:echo", p.pick("chat_voice", "debug:echo", true, x -> true).id);
        assertEquals("xai:grok-voice-3.0", p.pick("chat_voice", "debug:echo", false, x -> true).id);
        assertEquals("xai:grok-voice-3.0", p.pick("chat_voice", "no-such-model", true, x -> true).id);
    }

    @Test
    public void aPolicyNamingAnUnknownModelOrRepeatingAnIdIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ModelPolicy(
                "{\"registry\":[],\"policy\":{\"chat_voice\":[\"ghost\"]}}"));
        assertThrows(IllegalArgumentException.class, () -> new ModelPolicy(
                "{\"registry\":[{\"id\":\"a\",\"kind\":\"k\"},{\"id\":\"a\",\"kind\":\"k\"}],\"policy\":{}}"));
    }

    /** A registry with one cloud model, one session-local and one actuator model, and {@code policy}. */
    private static String withPolicy(String policy) {
        return "{\"registry\":["
                + "{\"id\":\"cloud\",\"kind\":\"realtime_voice\",\"where\":\"cloud:xai\"},"
                + "{\"id\":\"local\",\"kind\":\"llm_text\",\"where\":\"on_device_session\"},"
                + "{\"id\":\"grammar-a\",\"kind\":\"grammar\",\"where\":\"on_device_actuator\"},"
                + "{\"id\":\"bare\",\"kind\":\"grammar\"}"
                + "],\"policy\":" + policy + "}";
    }

    @Test
    public void anActuatorClassBoundToACloudOrSessionModelIsRejected() {
        // M1-MODEL-02: offline_grammar and ocr_commit (and every actuator class) bind only on-device actuator models.
        for (String taskClass : ModelPolicy.ACTUATOR_CLASSES) {
            for (String id : new String[] {"cloud", "local", "bare"}) {
                IllegalArgumentException e = assertThrows(taskClass + " -> " + id, IllegalArgumentException.class,
                        () -> new ModelPolicy(withPolicy("{\"" + taskClass + "\":[\"grammar-a\",\"" + id + "\"]}")));
                assertTrue(e.getMessage(), e.getMessage().contains(taskClass) && e.getMessage().contains(id));
            }
            assertEquals("grammar-a", new ModelPolicy(withPolicy("{\"" + taskClass + "\":[\"grammar-a\"]}"))
                    .pick(taskClass, null, true, x -> true).id);
        }
        assertEquals("cloud", new ModelPolicy(withPolicy("{\"chat_voice\":[\"cloud\"]}"))
                .pick("chat_voice", null, false, x -> true).id);
    }

    @Test
    public void anOverrideCannotPointAnActuatorClassAtACloudModel() {
        ModelPolicy p = new ModelPolicy(withPolicy("{\"offline_grammar\":[\"grammar-a\"],\"chat_voice\":[\"cloud\"]}"));
        assertEquals("grammar-a", p.pick("offline_grammar", "cloud", true, x -> true).id);
        assertEquals("grammar-a", p.pick("offline_grammar", "local", true, x -> true).id);
        assertNull("nothing on-device left: no answer, never the cloud", p.pick("ocr_commit", "cloud", true, x -> true));
        assertEquals("the override still works for a session class", "local",
                p.pick("chat_voice", "local", true, x -> true).id);
    }

    @Test
    public void theShippedPolicyKeepsEveryActuatorClassOnDevice() throws Exception {
        ModelPolicy p = shipped(); // loading it is the check; this also covers a class it binds later
        for (String taskClass : ModelPolicy.ACTUATOR_CLASSES) {
            for (String id : p.candidates(taskClass)) {
                assertEquals(taskClass + " -> " + id, "on_device_actuator", p.entry(id).where);
            }
        }
    }

    @Test
    public void theActuatorClassesMatchTheStaticCheckList() throws Exception {
        Set<String> listed = Files.readAllLines(Path.of("../ci/actuator-model-classes.txt"), StandardCharsets.UTF_8)
                .stream().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#"))
                .collect(Collectors.toSet());
        assertEquals(listed, ModelPolicy.ACTUATOR_CLASSES);
    }

    @Test
    public void m1Model01SwitchesChatVoiceAndOfflineGrammarViaPolicyAndAuditsFallbackNotice() throws Exception {
        ModelPolicy p = shipped();
        // Shipped policy keeps two bundled on-device offline_grammar variants.
        assertEquals(2, p.candidates("offline_grammar").size());
        assertEquals("actuator:offline_grammar_extended", p.candidates("offline_grammar").get(0));
        assertEquals("actuator:offline_grammar_strict", p.candidates("offline_grammar").get(1));

        // Primary available -> no override, no fallback, no spoken notice.
        ModelPolicy.PickOutcome primary = p.pickWithFallback("chat_voice", null, false, x -> true);
        assertEquals("xai:grok-voice-3.0", primary.selected.id);
        assertEquals("xai:grok-voice-3.0", primary.primaryId);
        assertFalse(primary.overrideUsed);
        assertFalse(primary.fallbackUsed);
        assertTrue(primary.skippedIds.isEmpty());
        assertNull(primary.spokenNotice);

        // Debug override selected -> overrideUsed=true, fallbackUsed=false, primaryId stays the policy primary.
        ModelPolicy.PickOutcome ovOk = p.pickWithFallback("chat_voice", "debug:echo", true, x -> true);
        assertEquals("debug:echo", ovOk.selected.id);
        assertEquals("xai:grok-voice-3.0", ovOk.primaryId);
        assertTrue(ovOk.overrideUsed);
        assertFalse(ovOk.fallbackUsed);
        assertNull(ovOk.spokenNotice);
        assertEquals(Boolean.TRUE, SessionApp.modelPickAuditLine(ovOk).get("override_used"));

        // Unavailable debug override falling back to real policy primary -> NOT reported as a primary failure.
        ModelPolicy.PickOutcome ovUnavailable = p.pickWithFallback(
                "chat_voice", "debug:echo", true, e -> !"debug:echo".equals(e.id));
        assertEquals("xai:grok-voice-3.0", ovUnavailable.selected.id);
        assertEquals("xai:grok-voice-3.0", ovUnavailable.primaryId);
        assertFalse(ovUnavailable.overrideUsed);
        assertFalse(ovUnavailable.fallbackUsed);
        assertNull(ovUnavailable.spokenNotice);
        assertEquals(java.util.List.of("debug:echo"), ovUnavailable.skippedIds);

        // Multi-backend policy: missing primary key/model falls back to second policy entry with a notice + audit.
        ModelPolicy twoVoice = new ModelPolicy("{\"registry\":["
                + "{\"id\":\"voice:a\",\"kind\":\"realtime_voice\",\"where\":\"cloud:a\"},"
                + "{\"id\":\"voice:b\",\"kind\":\"realtime_voice\",\"where\":\"cloud:b\"}"
                + "],\"policy\":{\"chat_voice\":[\"voice:a\",\"voice:b\"]}}");
        ModelPolicy.PickOutcome fallback = twoVoice.pickWithFallback(
                "chat_voice", null, false, e -> !"voice:a".equals(e.id));
        assertEquals("voice:b", fallback.selected.id);
        assertEquals("voice:a", fallback.primaryId);
        assertFalse(fallback.overrideUsed);
        assertTrue(fallback.fallbackUsed);
        assertEquals(java.util.List.of("voice:a"), fallback.skippedIds);
        assertTrue(fallback.spokenNotice != null && fallback.spokenNotice.contains("voice:b"));

        java.util.Map<String, Object> auditLine = SessionApp.modelPickAuditLine(fallback);
        assertEquals("model.pick", auditLine.get("event"));
        assertEquals("chat_voice", auditLine.get("task_class"));
        assertEquals("voice:b", auditLine.get("model"));
        assertEquals("voice:a", auditLine.get("primary_model"));
        assertEquals(Boolean.TRUE, auditLine.get("fallback_used"));
        assertEquals("voice:a", auditLine.get("skipped_models"));
        assertEquals(fallback.spokenNotice, auditLine.get("spoken_notice"));

        // Switching policy order selects the second registered backend on the next turn without code change.
        String raw = new String(Files.readAllBytes(Path.of("src/main/res/raw/model_policy.json")),
                StandardCharsets.UTF_8);
        org.json.JSONObject edited = new org.json.JSONObject(raw);
        edited.getJSONObject("policy").put("offline_grammar",
                new org.json.JSONArray().put("actuator:offline_grammar_strict").put("actuator:offline_grammar_extended"));
        ModelPolicy swapped = new ModelPolicy(edited.toString());
        assertEquals("actuator:offline_grammar_strict", swapped.pick("offline_grammar", null, false, x -> true).id);

        // No available backend -> null selected + spoken notice.
        ModelPolicy.PickOutcome none = twoVoice.pickWithFallback("chat_voice", null, false, x -> false);
        assertNull(none.selected);
        assertFalse(none.fallbackUsed);
        assertEquals(2, none.skippedIds.size());
        assertTrue(none.spokenNotice != null && none.spokenNotice.contains("chat_voice"));
    }
}
