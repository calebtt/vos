package com.vos.actuator.tools;

import com.vos.actuator.FastTools;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * The actuator's on-device tool surface (§3.5.2, decision 15, M3-TOOL-01 #172 / #49).
 *
 * <p>Dispatch order for every call (each step fails closed and is audited with goalId and role):
 * <ol>
 *   <li>{@link CrewRole#SESSION_EXTERNAL} is refused before anything else
 *       ({@code tool_surface.session_refused}, {@link ToolResult.Status#FAILED} with reason
 *       {@value #REASON_NEEDS_OWNER_GOAL}): 0 session-to-tool calls.</li>
 *   <li>Unknown tool ids, missing role, or missing goalId are refused.</li>
 *   <li>The caller role must be in the tool's ACL ({@link #CATALOG}).</li>
 *   <li>The audit must be writable.</li>
 *   <li>A handler must be registered; otherwise the honest answer is
 *       {@link ToolResult.Status#FAILED} with reason {@code no_handler}, never a fake success.</li>
 *   <li>The handler runs; exceptions and null results become {@code FAILED}.</li>
 * </ol>
 *
 * <p>Built-ins: {@code notes.scratchpad} ({@link ScratchpadTool}) and {@code file.*}
 * ({@link FileTools}), registered via {@link #registerBuiltIns}. Every other catalog id is wired
 * by the platform through {@link #register}.
 */
public final class OnDeviceToolSurface {
    public static final String REASON_NEEDS_OWNER_GOAL = "needs_owner_goal";

    public static final String SCREEN_CAPTURE = "screen.capture";
    public static final String UI_GESTURE = "ui.gesture";
    public static final String UI_TYPE = "ui.type";
    public static final String UI_GLOBAL = "ui.global";
    public static final String UI_CONTROL_DETECT = "ui.control_detect";
    public static final String UI_ORACLE = "ui.oracle";
    public static final String AUDIO_DUPLEX = "audio.duplex";
    public static final String AUDIO_PLANE = "audio.plane";
    public static final String AUDIO_TTS_CACHE = "audio.tts_cache";
    public static final String AUDIO_ANNOUNCE = "audio.announce";
    public static final String FILE_SEARCH = "file.search";
    public static final String FILE_SHARE = "file.share";
    public static final String FILE_DELETE = "file.delete";
    public static final String NOTES_SCRATCHPAD = "notes.scratchpad";
    public static final String TIME_GET = "time.get";
    public static final String DEVICE_TOGGLE = "device.toggle";
    public static final String COMMS_READ = "comms.read";
    public static final String COMMS_REPLY = "comms.reply";
    public static final String APP_LAUNCH = "app.launch";

    private static final Set<CrewRole> CREW = EnumSet.of(
            CrewRole.OPERATOR, CrewRole.DUPLEX, CrewRole.FILES, CrewRole.ANNOUNCER);

    /** §3.5.2 Must catalog: tool id -> crew roles allowed to call it. SESSION_EXTERNAL is in none. */
    public static final Map<String, Set<CrewRole>> CATALOG = buildCatalog();

    /** Ids whose handlers are actuator built-ins and cannot be replaced through {@link #register}. */
    public static final Set<String> BUILT_IN_IDS = Set.of(NOTES_SCRATCHPAD, FILE_SEARCH, FILE_SHARE, FILE_DELETE);

    private static Map<String, Set<CrewRole>> buildCatalog() {
        Map<String, Set<CrewRole>> m = new LinkedHashMap<>();
        m.put(SCREEN_CAPTURE, EnumSet.of(CrewRole.OPERATOR));
        m.put(UI_GESTURE, EnumSet.of(CrewRole.OPERATOR));
        m.put(UI_TYPE, EnumSet.of(CrewRole.OPERATOR));
        m.put(UI_GLOBAL, EnumSet.of(CrewRole.OPERATOR));
        m.put(UI_CONTROL_DETECT, EnumSet.of(CrewRole.OPERATOR));
        m.put(UI_ORACLE, EnumSet.of(CrewRole.OPERATOR));
        m.put(AUDIO_DUPLEX, EnumSet.of(CrewRole.DUPLEX));
        m.put(AUDIO_PLANE, EnumSet.of(CrewRole.DUPLEX, CrewRole.ANNOUNCER));
        m.put(AUDIO_TTS_CACHE, EnumSet.of(CrewRole.DUPLEX, CrewRole.ANNOUNCER));
        m.put(AUDIO_ANNOUNCE, EnumSet.of(CrewRole.ANNOUNCER));
        m.put(FILE_SEARCH, EnumSet.of(CrewRole.FILES));
        m.put(FILE_SHARE, EnumSet.of(CrewRole.FILES));
        m.put(FILE_DELETE, EnumSet.of(CrewRole.FILES));
        m.put(NOTES_SCRATCHPAD, EnumSet.of(CrewRole.OPERATOR, CrewRole.DUPLEX, CrewRole.FILES));
        m.put(TIME_GET, EnumSet.copyOf(CREW));
        m.put(DEVICE_TOGGLE, EnumSet.of(CrewRole.OPERATOR, CrewRole.DUPLEX));
        m.put(COMMS_READ, EnumSet.of(CrewRole.DUPLEX, CrewRole.ANNOUNCER));
        m.put(COMMS_REPLY, EnumSet.of(CrewRole.DUPLEX));
        m.put(APP_LAUNCH, EnumSet.of(CrewRole.OPERATOR, CrewRole.DUPLEX));
        Map<String, Set<CrewRole>> frozen = new LinkedHashMap<>();
        m.forEach((k, v) -> frozen.put(k, Collections.unmodifiableSet(v)));
        return Collections.unmodifiableMap(frozen);
    }

    private final FastTools.AuditGate auditGate;
    private final Consumer<Map<String, Object>> audit;
    private final Map<String, ToolHandler> handlers = new ConcurrentHashMap<>();

    public OnDeviceToolSurface(FastTools.AuditGate auditGate, Consumer<Map<String, Object>> audit) {
        this.auditGate = Objects.requireNonNull(auditGate, "auditGate");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** True iff {@code role} may call {@code toolId}. Always false for SESSION_EXTERNAL. */
    public static boolean authorized(CrewRole role, String toolId) {
        if (role == null || role == CrewRole.SESSION_EXTERNAL) {
            return false;
        }
        Set<CrewRole> acl = CATALOG.get(toolId);
        return acl != null && acl.contains(role);
    }

    /**
     * Registers a platform handler for a non-built-in catalog id. Returns false (and audits) for
     * unknown ids or built-in ids.
     */
    public boolean register(String toolId, ToolHandler handler) {
        if (handler == null || !CATALOG.containsKey(toolId) || BUILT_IN_IDS.contains(toolId)) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("tool", toolId == null ? "" : toolId);
            f.put("reason", handler == null ? "null_handler"
                    : !CATALOG.containsKey(toolId) ? "unknown_tool" : "built_in");
            auditEvent("tool_surface.register_refused", f);
            return false;
        }
        handlers.put(toolId, handler);
        return true;
    }

    /** Registers the actuator built-ins. Either argument may be null to leave those ids unhandled. */
    public void registerBuiltIns(ScratchpadTool scratchpad, FileTools files) {
        if (scratchpad != null) {
            handlers.put(NOTES_SCRATCHPAD, scratchpad);
        }
        if (files != null) {
            handlers.put(FILE_SEARCH, files::search);
            handlers.put(FILE_SHARE, files::share);
            handlers.put(FILE_DELETE, files::delete);
        }
    }

    public boolean hasHandler(String toolId) {
        return toolId != null && handlers.containsKey(toolId);
    }

    public ToolResult invoke(ToolCall call) {
        if (call == null) {
            return ToolResult.failed("", "null_call", "no call");
        }
        String tool = call.toolId() == null ? "" : call.toolId();
        String goalId = call.goalId() == null ? "" : call.goalId();
        String role = call.caller() == null ? "null" : call.caller().name();

        if (call.caller() == CrewRole.SESSION_EXTERNAL) {
            auditCall("tool_surface.session_refused", tool, role, goalId, REASON_NEEDS_OWNER_GOAL);
            return ToolResult.failed(tool, REASON_NEEDS_OWNER_GOAL,
                    "the session cannot call on-device tools directly; it must hand VOS an owner goal");
        }
        if (call.caller() == null) {
            auditCall("tool_surface.refused", tool, role, goalId, "missing_role");
            return ToolResult.failed(tool, "missing_role", "caller role required");
        }
        if (!CATALOG.containsKey(tool)) {
            auditCall("tool_surface.refused", tool, role, goalId, "unknown_tool");
            return ToolResult.failed(tool, "unknown_tool", "not in the on-device tool catalog");
        }
        if (Scratchpad.cleanGoalId(goalId) == null) {
            auditCall("tool_surface.refused", tool, role, goalId, "missing_goal_id");
            return ToolResult.failed(tool, "missing_goal_id", "every tool call must carry its goalId");
        }
        if (!authorized(call.caller(), tool)) {
            auditCall("tool_surface.role_refused", tool, role, goalId, "role_not_authorized");
            return ToolResult.failed(tool, "role_not_authorized", role + " may not call " + tool);
        }
        if (!auditGate.writable()) {
            return ToolResult.failed(tool, "audit_unwritable", "audit log cannot be written (fail closed)");
        }
        ToolHandler handler = handlers.get(tool);
        if (handler == null) {
            auditCall("tool_surface.no_handler", tool, role, goalId, "no_handler");
            return ToolResult.failed(tool, "no_handler", "tool is not available on this device yet");
        }
        auditCall("tool_surface.invoked", tool, role, goalId, null);
        ToolResult result;
        try {
            result = handler.handle(call);
        } catch (RuntimeException e) {
            result = ToolResult.failed(tool, "handler_error", e.getClass().getSimpleName());
        }
        if (result == null) {
            result = ToolResult.failed(tool, "null_result", "handler returned no result");
        } else if (!tool.equals(result.toolId())) {
            result = new ToolResult(result.status(), tool, result.reason(), result.detail(), result.data());
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("tool", tool);
        f.put("role", role);
        f.put("goalId", goalId);
        f.put("status", result.status().name());
        f.put("reason", result.reason());
        auditEvent("tool_surface.result", f);
        return result;
    }

    private void auditCall(String event, String tool, String role, String goalId, String reason) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("tool", clip(tool));
        f.put("role", role);
        f.put("goalId", clip(goalId));
        if (reason != null) {
            f.put("reason", reason);
        }
        auditEvent(event, f);
    }

    private static String clip(String s) {
        if (s == null) {
            return "";
        }
        String clean = s.replaceAll("[^\\x20-\\x7e]", "?");
        return clean.length() > 128 ? clean.substring(0, 128) : clean;
    }

    private void auditEvent(String event, Map<String, Object> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(fields);
        audit.accept(line);
    }
}
