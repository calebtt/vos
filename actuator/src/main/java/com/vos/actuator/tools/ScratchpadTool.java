package com.vos.actuator.tools;

import java.util.List;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * {@code notes.scratchpad} handler backed by {@link Scratchpad}. Args: {@code op} is one of
 * {@code write} ({@code text}, optional {@code kind}), {@code read} (optional {@code note_id}),
 * {@code list}, {@code clear}, {@code delete} ({@code note_id}). A call only ever touches the notes
 * of its own {@link ToolCall#goalId()}; a goalId in the args is ignored.
 */
public final class ScratchpadTool implements ToolHandler {
    private final Scratchpad pad;

    public ScratchpadTool(Scratchpad pad) {
        this.pad = Objects.requireNonNull(pad, "pad");
    }

    @Override
    public ToolResult handle(ToolCall call) {
        String id = OnDeviceToolSurface.NOTES_SCRATCHPAD;
        String goalId = call.goalId();
        String op = call.args().optString("op", "");
        try {
            switch (op) {
                case "write": {
                    Scratchpad.WriteResult w = pad.write(goalId, call.args().optString("kind", null),
                            call.args().optString("text", null));
                    if (!w.ok()) {
                        return ToolResult.failed(id, w.status().name().toLowerCase(java.util.Locale.ROOT), w.detail());
                    }
                    return ToolResult.verified(id, new JSONObject()
                            .put("note_id", w.note().noteId())
                            .put("redactions", w.redactions())
                            .put("evicted", w.evicted())
                            .put("bytes_used", pad.bytesUsed(goalId)));
                }
                case "read": {
                    String noteId = call.args().optString("note_id", "");
                    JSONArray arr = new JSONArray();
                    for (Scratchpad.Note n : pad.read(goalId)) {
                        if (noteId.isEmpty() || noteId.equals(n.noteId())) {
                            arr.put(n.toJson());
                        }
                    }
                    if (!noteId.isEmpty() && arr.length() == 0) {
                        return ToolResult.failed(id, "note_not_found", "no such note for this goal");
                    }
                    return ToolResult.verified(id, new JSONObject().put("notes", arr));
                }
                case "list": {
                    List<Scratchpad.Note> notes = pad.read(goalId);
                    JSONArray arr = new JSONArray();
                    for (Scratchpad.Note n : notes) {
                        arr.put(new JSONObject().put("id", n.noteId()).put("kind", n.kind()).put("created_ms", n.createdMs()));
                    }
                    return ToolResult.verified(id, new JSONObject()
                            .put("notes", arr)
                            .put("count", notes.size())
                            .put("bytes_used", pad.bytesUsed(goalId)));
                }
                case "clear": {
                    int removed = pad.clear(goalId);
                    if (removed < 0) {
                        return ToolResult.failed(id, "clear_failed", "scratchpad could not be cleared");
                    }
                    return ToolResult.verified(id, new JSONObject().put("removed", removed));
                }
                case "delete": {
                    String noteId = call.args().optString("note_id", "");
                    if (!pad.delete(goalId, noteId)) {
                        return ToolResult.failed(id, "delete_failed", "no such note, or it could not be deleted");
                    }
                    return ToolResult.verified(id, new JSONObject().put("deleted", noteId));
                }
                default:
                    return ToolResult.failed(id, "invalid_op", "op must be write, read, list, clear or delete");
            }
        } catch (JSONException e) {
            return ToolResult.failed(id, "json_error", e.getClass().getSimpleName());
        }
    }
}
