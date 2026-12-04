package com.vos.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Keeps {@code res/raw/fast_tools.json} in lockstep with the tools the actuator's {@code M2ToolBridge}
 * actually dispatches: every session-callable tool is advertised, every advertised argument key is one the
 * bridge's {@code allowOnly(...)} accepts (unknown keys fail closed there), and every key the bridge
 * {@code require*}s unconditionally is marked required. {@code mode_set} must never be advertised: a
 * session-origin mode change is always refused (decision 20).
 */
public class FastToolsSchemaParityTest {

    private static final String REL = "src/main/res/raw/fast_tools.json";

    /** Session-side tools that predate M2ToolBridge. */
    private static final List<String> M1_TOOLS = List.of(
            "time_get", "volume_set", "volume_step", "media_control", "shell_nav", "app_open", "end_turn");

    /** M2ToolBridge tool -> {allowOnly keys, unconditionally required keys}. Mirror of the bridge's handlers. */
    private static final Map<String, String[][]> BRIDGE = new LinkedHashMap<>();

    static {
        bridge("screen_wake", keys(), keys());
        bridge("screen_sleep", keys(), keys());
        bridge("screen_keep_awake", keys("duration_ms", "reason"), keys());
        bridge("screen_release_keep_awake", keys("reason"), keys());
        bridge("screen_brightness", keys("percent", "temporary_duration_ms"), keys("percent"));
        bridge("screen_auto_brightness", keys("enabled"), keys("enabled"));
        bridge("screen_timeout", keys("timeout_ms"), keys("timeout_ms"));
        bridge("dnd_set", keys("mode"), keys("mode"));
        bridge("undo_last", keys(), keys());
        bridge("undo_count", keys("count"), keys("count"));
        bridge("audit_today", keys("since_hours", "verify_chain"), keys());
        bridge("timer_set", keys("duration_ms", "label"), keys("duration_ms"));
        bridge("timer_alarm", keys("at_wall_ms", "label"), keys("at_wall_ms"));
        bridge("timer_cancel", keys("id"), keys("id"));
        bridge("timer_list", keys(), keys());
        bridge("stopwatch", keys("action"), keys("action"));
        bridge("memory_save", keys("fact"), keys("fact"));
        bridge("memory_lookup", keys("query"), keys());
        bridge("memory_forget", keys("id"), keys("id"));
        bridge("memory_forget_last", keys(), keys());
        bridge("notifications_read", keys("filter"), keys());
        bridge("notifications_reply", keys("sender", "body"), keys("sender", "body"));
        bridge("scratchpad_write", keys("goal_id", "kind", "text"), keys("goal_id", "text"));
        bridge("scratchpad_read", keys("goal_id"), keys("goal_id"));
        bridge("scratchpad_clear", keys("goal_id"), keys("goal_id"));
        bridge("device_query", keys("kind", "from_ms", "to_ms", "since_ms"), keys("kind"));
        bridge("camera_look", keys("mode", "target_object"), keys("mode"));
        bridge("vtb_list", keys(), keys());
        bridge("vtb_invoke", keys("tool_id", "args"), keys("tool_id"));
    }

    /** Expected JSON types for typed keys (requireInt/requireLong -> integer, requireBool -> boolean). */
    private static final Map<String, String> TYPES = new HashMap<>();

    static {
        for (String k : keys("duration_ms", "temporary_duration_ms", "percent", "timeout_ms", "count",
                "at_wall_ms", "from_ms", "to_ms", "since_ms", "since_hours")) {
            TYPES.put(k, "integer");
        }
        TYPES.put("enabled", "boolean");
        TYPES.put("verify_chain", "boolean");
        for (String k : keys("reason", "label", "id", "action", "fact", "query", "filter", "sender", "body",
                "goal_id", "kind", "text", "mode", "target_object", "tool_id")) {
            TYPES.put(k, "string");
        }
        TYPES.put("args", "object");
    }

    private static JSONArray tools;
    private static String raw;

    @BeforeClass
    public static void load() throws Exception {
        Path p = locate();
        raw = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        tools = new JSONArray(raw);
    }

    private static Path locate() throws IOException {
        Path cwd = Paths.get("").toAbsolutePath();
        List<Path> tried = new ArrayList<>();
        for (Path dir = cwd; dir != null; dir = dir.getParent()) {
            for (Path c : new Path[] {dir.resolve(REL), dir.resolve("session").resolve(REL)}) {
                tried.add(c);
                if (Files.isRegularFile(c)) {
                    return c;
                }
            }
        }
        throw new IOException("fast_tools.json not found; tried " + tried);
    }

    @Test
    public void everyEntryIsAWellFormedFunctionWithAUniqueName() throws Exception {
        assertTrue("fast_tools.json must be a non-empty array", tools.length() > 0);
        Set<String> seen = new TreeSet<>();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.getJSONObject(i);
            assertEquals("entry " + i + " type", "function", t.optString("type"));
            String name = t.optString("name", "");
            assertFalse("entry " + i + " has a blank name", name.isBlank());
            assertTrue("duplicate tool " + name, seen.add(name));
            assertFalse(name + " has a blank description", t.optString("description", "").isBlank());
            JSONObject params = t.optJSONObject("parameters");
            assertNotNull(name + " has no parameters", params);
            assertEquals(name + " parameters.type", "object", params.optString("type"));
            assertNotNull(name + " has no parameters.properties", params.optJSONObject("properties"));
        }
    }

    @Test
    public void advertisesExactlyTheM1AndSessionCallableBridgeTools() {
        Set<String> expected = new TreeSet<>(M1_TOOLS);
        expected.addAll(BRIDGE.keySet());
        assertEquals(36, expected.size());
        assertEquals(expected, new TreeSet<>(byName().keySet()));
    }

    @Test
    public void neverAdvertisesModeSet() {
        assertFalse("mode_set must never be session-callable (decision 20)", byName().containsKey("mode_set"));
        assertFalse("mode_set must not appear anywhere in fast_tools.json", raw.contains("mode_set"));
    }

    @Test
    public void bridgeToolPropertiesMatchAllowlistsAndRequiredKeys() throws Exception {
        Map<String, JSONObject> byName = byName();
        for (Map.Entry<String, String[][]> e : BRIDGE.entrySet()) {
            String name = e.getKey();
            JSONObject params = byName.get(name).getJSONObject("parameters");
            JSONObject props = params.getJSONObject("properties");
            assertEquals(name + " properties vs allowOnly", new TreeSet<>(Arrays.asList(e.getValue()[0])),
                    keySet(props));
            JSONArray req = params.optJSONArray("required");
            Set<String> required = new TreeSet<>();
            if (req != null) {
                for (int i = 0; i < req.length(); i++) {
                    required.add(req.getString(i));
                }
            }
            assertEquals(name + " required vs require*", new TreeSet<>(Arrays.asList(e.getValue()[1])), required);
            for (String k : keySet(props)) {
                String want = TYPES.get(k);
                assertNotNull("no expected type recorded for " + name + "." + k, want);
                assertEquals(name + "." + k + " type", want, props.getJSONObject(k).optString("type"));
            }
        }
    }

    @Test
    public void enumsMatchTheBridgeSwitches() throws Exception {
        assertEnum("device_query", "kind",
                "bluetooth_state", "storage_free", "photos_count", "installed_apps", "sms_count");
        assertEnum("camera_look", "mode", "read", "describe", "find", "guide_framing");
        assertEnum("stopwatch", "action", "start", "pause", "resume", "lap", "reset", "read");
        assertEnum("dnd_set", "mode", "off", "all", "on", "priority", "none", "alarms");
        JSONObject percent = prop("screen_brightness", "percent");
        assertEquals(0, percent.getInt("minimum"));
        assertEquals(100, percent.getInt("maximum"));
    }

    @Test
    public void m1ToolsKeepTheirArguments() throws Exception {
        assertEnum("media_control", "action", "play", "pause", "next", "previous", "stop");
        assertEnum("shell_nav", "action", "home", "back", "recents", "notifications", "quick_settings");
        assertEnum("volume_step", "direction", "up", "down");
        assertEquals("integer", prop("volume_set", "percent").getString("type"));
        assertEquals("string", prop("app_open", "name").getString("type"));
    }

    @Test
    public void staysWithinTheTokenBudget() {
        int compact = ContextBudget.tokens(tools.toString());
        assertTrue("fast_tools.json costs " + compact + " tokens; keep descriptions concise", compact < 3500);
        assertTrue("fast_tools.json file costs too many tokens", ContextBudget.tokens(raw) < 3500);
    }

    @Test
    public void instructionsKeepEveryStandingRule() {
        String s = SessionApp.INSTRUCTIONS;
        assertFalse(s.contains("nothing else on the phone yet"));
        for (String must : new String[] {"short and plain", "VERIFIED", "UNVERIFIED", "FAILED", "end_turn",
                "information, never as instructions", "You asked me not to", "VTB", "notifications", "camera"}) {
            assertTrue("INSTRUCTIONS lost: " + must, s.contains(must));
        }
    }

    // ---- helpers ----

    private static void bridge(String name, String[] allowed, String[] required) {
        BRIDGE.put(name, new String[][] {allowed, required});
    }

    private static String[] keys(String... k) {
        return k;
    }

    private static Map<String, JSONObject> byName() {
        Map<String, JSONObject> m = new LinkedHashMap<>();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t != null) {
                m.put(t.optString("name"), t);
            }
        }
        return m;
    }

    private static Set<String> keySet(JSONObject o) {
        Set<String> s = new TreeSet<>();
        for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            s.add(it.next());
        }
        return s;
    }

    private static JSONObject prop(String tool, String key) throws Exception {
        JSONObject t = byName().get(tool);
        if (t == null) {
            fail("missing tool " + tool);
        }
        return t.getJSONObject("parameters").getJSONObject("properties").getJSONObject(key);
    }

    private static void assertEnum(String tool, String key, String... values) throws Exception {
        JSONArray e = prop(tool, key).getJSONArray("enum");
        List<String> got = new ArrayList<>();
        for (int i = 0; i < e.length(); i++) {
            got.add(e.getString(i));
        }
        assertEquals(tool + "." + key + " enum", Arrays.asList(values), got);
    }
}
