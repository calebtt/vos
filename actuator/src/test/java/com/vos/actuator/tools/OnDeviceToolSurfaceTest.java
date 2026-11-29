package com.vos.actuator.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.files.FileTestRig;
import com.vos.actuator.files.StorageScope;
import com.vos.actuator.trust.OriginGate;
import com.vos.actuator.trust.OwnerPresence;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

public class OnDeviceToolSurfaceTest {
    private static final List<String> MUST_TOOLS = List.of(
            "screen.capture", "ui.gesture", "ui.type", "ui.global", "ui.control_detect", "ui.oracle",
            "audio.duplex", "audio.plane", "audio.tts_cache", "audio.announce",
            "file.search", "file.share", "file.delete", "notes.scratchpad",
            "time.get", "device.toggle", "comms.read", "comms.reply", "app.launch");

    private FileTestRig rig;
    private OnDeviceToolSurface surface;
    private Scratchpad pad;
    private final AtomicInteger handlerCalls = new AtomicInteger();
    private int fileSeq;

    @Before
    public void setUp() throws Exception {
        rig = new FileTestRig(true);
        surface = new OnDeviceToolSurface(rig.auditWritable::get, rig.audits::add);
        pad = new Scratchpad(Files.createTempDirectory("vos-ce-").toFile(), rig.uptime::get,
                rig.auditWritable::get, rig.audits::add, List::of, null);
        FileTools files = new FileTools(rig.catalog, rig.ops, rig.trustedPath, countingShare(), countingDelete(),
                () -> FileTestRig.NOW, FileTestRig.ZONE);
        surface.registerBuiltIns(new ScratchpadTool(pad), files);
        for (String id : MUST_TOOLS) {
            if (!OnDeviceToolSurface.BUILT_IN_IDS.contains(id)) {
                assertTrue(surface.register(id, call -> {
                    handlerCalls.incrementAndGet();
                    return ToolResult.of(ToolResult.Status.UNVERIFIED, call.toolId(), "stub", "platform stub");
                }));
            }
        }
    }

    private com.vos.actuator.files.FileOps.ShareSink countingShare() {
        com.vos.actuator.files.FileOps.ShareSink inner = rig.shareSink();
        return (p, m, t) -> {
            handlerCalls.incrementAndGet();
            return inner.share(p, m, t);
        };
    }

    private com.vos.actuator.files.FileOps.DeleteSink countingDelete() {
        com.vos.actuator.files.FileOps.DeleteSink inner = rig.deleteSink();
        return p -> {
            handlerCalls.incrementAndGet();
            return inner.delete(p);
        };
    }

    private String ownerTurn() {
        return rig.origin.openOwnerTurn(OriginGate.TurnChannel.VOICE, false, FileTestRig.SESSION_UID,
                OwnerPresence.SummonSource.PHONE_UNLOCKED, null).turnId();
    }

    private JSONObject argsFor(String tool) throws Exception {
        switch (tool) {
            case "notes.scratchpad":
                return new JSONObject().put("op", "write").put("kind", "breadcrumb").put("text", "step");
            case "file.search":
                return new JSONObject().put("ext", "pdf").put("when", "yesterday");
            case "file.share": {
                FileTestRig.file(rig.downloads, "share" + (++fileSeq) + ".pdf", FileTestRig.NOW - FileTestRig.DAY);
                return new JSONObject().put("file_id", "downloads:share" + fileSeq + ".pdf").put("target_app", "com.example.mail");
            }
            case "file.delete": {
                FileTestRig.file(rig.downloads, "del" + (++fileSeq) + ".pdf", FileTestRig.NOW);
                return new JSONObject().put("file_ids", new JSONArray().put("downloads:del" + fileSeq + ".pdf"));
            }
            default:
                return new JSONObject();
        }
    }

    @Test
    public void catalogIsExactlyTheMustSetAndNeverIncludesSession() {
        assertEquals(new LinkedHashSet<>(MUST_TOOLS), OnDeviceToolSurface.CATALOG.keySet());
        for (Map.Entry<String, Set<CrewRole>> e : OnDeviceToolSurface.CATALOG.entrySet()) {
            assertFalse(e.getKey(), e.getValue().contains(CrewRole.SESSION_EXTERNAL));
            assertFalse(e.getKey(), e.getValue().isEmpty());
        }
        for (String id : MUST_TOOLS) {
            assertTrue(id, surface.hasHandler(id));
        }
    }

    @Test
    public void everyMustToolDispatchesFromEveryAuthorizedRoleWithTypedResultAndAudit() throws Exception {
        int invocations = 0;
        for (String tool : MUST_TOOLS) {
            for (CrewRole role : OnDeviceToolSurface.CATALOG.get(tool)) {
                String goalId = "goal-" + tool + "-" + role;
                ToolResult r = surface.invoke(new ToolCall(tool, role, goalId, ownerTurn(), FileTestRig.SESSION_UID, argsFor(tool)));
                invocations++;
                assertEquals(tool, r.toolId());
                assertTrue(tool + " from " + role + " -> " + r.status() + " " + r.reason() + " " + r.detail(), r.succeeded());
                Map<String, Object> invoked = rig.last("tool_surface.invoked");
                assertEquals(tool, invoked.get("tool"));
                assertEquals(role.name(), invoked.get("role"));
                assertEquals(goalId, invoked.get("goalId"));
                Map<String, Object> result = rig.last("tool_surface.result");
                assertEquals(goalId, result.get("goalId"));
                assertEquals(r.status().name(), result.get("status"));
            }
        }
        assertEquals(invocations, rig.count("tool_surface.invoked"));
        // Built-ins really ran: notes persisted, files shared and deleted through the TrustedPath.
        assertEquals(1, pad.read("goal-notes.scratchpad-OPERATOR").size());
        assertEquals(1, rig.shares.get());
        assertEquals(1, rig.deletes.get());
        assertEquals(2, rig.count("trusted_path.dispatched"));
        assertTrue(rig.audits.stream().anyMatch(m -> "file.search".equals(m.get("event"))
                && "goal-file.search-FILES".equals(m.get("goalId"))));
    }

    @Test
    public void unauthorizedRolesAreRefusedWithZeroHandlerCalls() throws Exception {
        int before = handlerCalls.get();
        int refusals = 0;
        for (String tool : MUST_TOOLS) {
            Set<CrewRole> denied = EnumSet.of(CrewRole.OPERATOR, CrewRole.DUPLEX, CrewRole.FILES, CrewRole.ANNOUNCER);
            denied.removeAll(OnDeviceToolSurface.CATALOG.get(tool));
            for (CrewRole role : denied) {
                ToolResult r = surface.invoke(new ToolCall(tool, role, "goal-x", ownerTurn(), FileTestRig.SESSION_UID, argsFor(tool)));
                assertEquals(ToolResult.Status.FAILED, r.status());
                assertEquals("role_not_authorized", r.reason());
                refusals++;
                Map<String, Object> line = rig.last("tool_surface.role_refused");
                assertEquals(tool, line.get("tool"));
                assertEquals("goal-x", line.get("goalId"));
            }
        }
        assertTrue(refusals > 0);
        assertEquals(before, handlerCalls.get());
        assertEquals(0, rig.count("tool_surface.invoked"));
        assertEquals(0, rig.shares.get() + rig.deletes.get());
        assertTrue(pad.goalIds().isEmpty());
        // Specific spot checks of the ACL.
        assertFalse(OnDeviceToolSurface.authorized(CrewRole.ANNOUNCER, "file.delete"));
        assertFalse(OnDeviceToolSurface.authorized(CrewRole.FILES, "ui.gesture"));
        assertFalse(OnDeviceToolSurface.authorized(CrewRole.OPERATOR, "comms.reply"));
        assertTrue(OnDeviceToolSurface.authorized(CrewRole.FILES, "file.delete"));
    }

    @Test
    public void sessionExternalIsAlwaysRefusedZeroSessionToToolCalls() throws Exception {
        int before = handlerCalls.get();
        List<String> probes = new ArrayList<>(MUST_TOOLS);
        probes.add("system.reset");
        probes.add("");
        for (String tool : probes) {
            ToolResult r = surface.invoke(new ToolCall(tool, CrewRole.SESSION_EXTERNAL, "goal-s", ownerTurn(),
                    FileTestRig.SESSION_UID, MUST_TOOLS.contains(tool) ? argsFor(tool) : new JSONObject()));
            assertEquals(ToolResult.Status.FAILED, r.status());
            assertEquals(OnDeviceToolSurface.REASON_NEEDS_OWNER_GOAL, r.reason());
        }
        // Even with no goalId the session gets the same refusal.
        assertEquals(OnDeviceToolSurface.REASON_NEEDS_OWNER_GOAL,
                surface.invoke(new ToolCall("time.get", CrewRole.SESSION_EXTERNAL, null, null, 0, null)).reason());
        assertEquals(probes.size() + 1, rig.count("tool_surface.session_refused"));
        assertEquals("goal-s", rig.audits.stream().filter(m -> "tool_surface.session_refused".equals(m.get("event")))
                .findFirst().orElseThrow().get("goalId"));
        assertEquals(before, handlerCalls.get());
        assertEquals(0, rig.count("tool_surface.invoked"));
        assertEquals(0, rig.count("trusted_path.dispatched"));
        assertEquals(0, rig.shares.get() + rig.deletes.get());
        assertTrue(pad.goalIds().isEmpty());
        for (CrewRole role : CrewRole.values()) {
            if (role == CrewRole.SESSION_EXTERNAL) {
                for (String tool : MUST_TOOLS) {
                    assertFalse(OnDeviceToolSurface.authorized(role, tool));
                }
            }
        }
    }

    @Test
    public void honestFailuresForMissingGoalUnknownToolNoHandlerAndAudit() throws Exception {
        assertEquals("missing_goal_id",
                surface.invoke(new ToolCall("time.get", CrewRole.OPERATOR, " ", null, 0, null)).reason());
        assertEquals("unknown_tool",
                surface.invoke(new ToolCall("system.reset", CrewRole.OPERATOR, "g", null, 0, null)).reason());
        assertEquals("missing_role",
                surface.invoke(new ToolCall("time.get", null, "g", null, 0, null)).reason());

        OnDeviceToolSurface bare = new OnDeviceToolSurface(rig.auditWritable::get, rig.audits::add);
        ToolResult noHandler = bare.invoke(new ToolCall("screen.capture", CrewRole.OPERATOR, "g", null, 0, null));
        assertEquals(ToolResult.Status.FAILED, noHandler.status());
        assertEquals("no_handler", noHandler.reason());
        assertNotNull(rig.last("tool_surface.no_handler"));

        assertFalse(surface.register("notes.scratchpad", call -> ToolResult.verified(call.toolId(), null)));
        assertFalse(surface.register("made.up", call -> ToolResult.verified(call.toolId(), null)));

        assertTrue(surface.register("ui.oracle", call -> { throw new IllegalStateException("boom"); }));
        ToolResult thrown = surface.invoke(new ToolCall("ui.oracle", CrewRole.OPERATOR, "g", null, 0, null));
        assertEquals(ToolResult.Status.FAILED, thrown.status());
        assertEquals("handler_error", thrown.reason());
        assertTrue(surface.register("ui.oracle", call -> null));
        assertEquals("null_result", surface.invoke(new ToolCall("ui.oracle", CrewRole.OPERATOR, "g", null, 0, null)).reason());

        int before = handlerCalls.get();
        rig.auditWritable.set(false);
        assertEquals("audit_unwritable",
                surface.invoke(new ToolCall("time.get", CrewRole.OPERATOR, "g", null, 0, null)).reason());
        assertEquals(before, handlerCalls.get());
    }

    @Test
    public void fileToolsReportStorageGrantAndContainmentHonestly() throws Exception {
        Path secret = FileTestRig.file(rig.outside, "secret.pdf", FileTestRig.NOW);
        Files.createSymbolicLink(rig.downloads.resolve("escape"), rig.outside);
        ToolResult escape = surface.invoke(new ToolCall("file.share", CrewRole.FILES, "g", ownerTurn(), FileTestRig.SESSION_UID,
                new JSONObject().put("file_id", "downloads:escape/secret.pdf").put("target_app", "com.example.mail")));
        assertEquals(ToolResult.Status.FAILED, escape.status());
        assertEquals(StorageScope.REFUSED_OUTSIDE, escape.reason());
        ToolResult traversal = surface.invoke(new ToolCall("file.delete", CrewRole.FILES, "g", ownerTurn(), FileTestRig.SESSION_UID,
                new JSONObject().put("file_ids", new JSONArray().put("downloads:../../private/secret.pdf"))));
        assertEquals(StorageScope.REFUSED_TRAVERSAL, traversal.reason());
        assertTrue(Files.exists(secret));
        assertEquals(0, rig.shares.get() + rig.deletes.get());

        // Owner denies the share -> honest FAILED, not success.
        FileTestRig.file(rig.downloads, "x.pdf", FileTestRig.NOW);
        rig.owner.set(FileTestRig.Owner.SPEAKS_OVER_TO_CANCEL);
        ToolResult denied = surface.invoke(new ToolCall("file.share", CrewRole.FILES, "g", ownerTurn(), FileTestRig.SESSION_UID,
                new JSONObject().put("file_id", "downloads:x.pdf").put("target_app", "com.example.mail")));
        assertEquals(ToolResult.Status.FAILED, denied.status());
        assertEquals("cancelled", denied.reason());
        assertEquals(0, rig.shares.get());

        // No grants at all -> NEEDS_STORAGE_GRANT for every file tool.
        rig.scope.revoke("downloads");
        rig.scope.revoke("pictures");
        for (String tool : List.of("file.search", "file.share", "file.delete")) {
            JSONObject args = tool.equals("file.search") ? new JSONObject()
                    : tool.equals("file.share") ? new JSONObject().put("file_id", "downloads:x.pdf").put("target_app", "com.example.mail")
                    : new JSONObject().put("file_ids", new JSONArray().put("downloads:x.pdf"));
            ToolResult r = surface.invoke(new ToolCall(tool, CrewRole.FILES, "g", ownerTurn(), FileTestRig.SESSION_UID, args));
            assertEquals(tool, ToolResult.Status.NEEDS_STORAGE_GRANT, r.status());
        }
    }

    @Test
    public void absentOwnerShareBecomesNeedsConfirmation() throws Exception {
        FileTestRig absent = new FileTestRig(false);
        OnDeviceToolSurface s = new OnDeviceToolSurface(absent.auditWritable::get, absent.audits::add);
        s.registerBuiltIns(null, new FileTools(absent.catalog, absent.ops, absent.trustedPath, absent.shareSink(),
                absent.deleteSink(), () -> FileTestRig.NOW, FileTestRig.ZONE));
        FileTestRig.file(absent.downloads, "x.pdf", FileTestRig.NOW);
        String turn = absent.origin.openOwnerTurn(OriginGate.TurnChannel.VOICE, false, FileTestRig.SESSION_UID,
                OwnerPresence.SummonSource.PHONE_UNLOCKED, null).turnId();
        ToolResult r = s.invoke(new ToolCall("file.share", CrewRole.FILES, "g", turn, FileTestRig.SESSION_UID,
                new JSONObject().put("file_id", "downloads:x.pdf").put("target_app", "com.example.mail")));
        assertEquals(ToolResult.Status.NEEDS_CONFIRMATION, r.status());
        assertEquals(0, absent.shares.get());
        assertEquals("no_handler", s.invoke(new ToolCall("notes.scratchpad", CrewRole.OPERATOR, "g", null, 0, null)).reason());
    }

    @Test
    public void invalidSearchPhraseFailsInsteadOfGuessing() throws Exception {
        ToolResult r = surface.invoke(new ToolCall("file.search", CrewRole.FILES, "g", null, 0,
                new JSONObject().put("when", "sometime around then")));
        assertEquals(ToolResult.Status.FAILED, r.status());
        assertEquals("invalid_time_window", r.reason());
    }
}
