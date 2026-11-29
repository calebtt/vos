package com.vos.actuator.tools;

import com.vos.actuator.files.FileCatalog;
import com.vos.actuator.files.FileEntry;
import com.vos.actuator.files.FileOps;
import com.vos.actuator.files.FileQuery;
import com.vos.actuator.files.StorageScope;
import com.vos.actuator.files.TimeWindow;
import com.vos.actuator.trust.TrustedPath;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * {@code file.search} / {@code file.share} / {@code file.delete} handlers backed by
 * {@link FileCatalog} and {@link FileOps} (M3-FILE-01 #171 on the §3.5.2 surface).
 *
 * <ul>
 *   <li>{@code file.search}: {@code ext} (string or array), {@code name}, {@code glob},
 *       {@code when} ({@code yesterday}, {@code last week}, ...), {@code folder}, {@code limit}.</li>
 *   <li>{@code file.share}: {@code file_id}, {@code target_app}.</li>
 *   <li>{@code file.delete}: {@code file_ids} (array).</li>
 * </ul>
 * With no granted folder at all every call returns {@link ToolResult.Status#NEEDS_STORAGE_GRANT}.
 */
public final class FileTools {
    private final FileCatalog catalog;
    private final FileOps ops;
    private final TrustedPath trustedPath;
    private final FileOps.ShareSink shareSink;
    private final FileOps.DeleteSink deleteSink;
    private final LongSupplier clockMs;
    private final ZoneId zone;

    public FileTools(
            FileCatalog catalog,
            FileOps ops,
            TrustedPath trustedPath,
            FileOps.ShareSink shareSink,
            FileOps.DeleteSink deleteSink,
            LongSupplier clockMs,
            ZoneId zone) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.ops = Objects.requireNonNull(ops, "ops");
        this.trustedPath = Objects.requireNonNull(trustedPath, "trustedPath");
        this.shareSink = Objects.requireNonNull(shareSink, "shareSink");
        this.deleteSink = Objects.requireNonNull(deleteSink, "deleteSink");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.zone = Objects.requireNonNull(zone, "zone");
    }

    public ToolResult search(ToolCall call) {
        String id = OnDeviceToolSurface.FILE_SEARCH;
        JSONObject a = call.args();
        FileQuery query;
        try {
            FileQuery.Builder b = FileQuery.builder();
            Object ext = a.opt("ext");
            if (ext instanceof JSONArray arr) {
                for (int i = 0; i < arr.length(); i++) {
                    b.extension(arr.optString(i));
                }
            } else if (ext instanceof String s) {
                b.extension(s);
            }
            b.nameContains(a.optString("name", null));
            b.glob(a.optString("glob", null));
            b.folderTag(a.optString("folder", null));
            b.limit(a.optInt("limit", FileQuery.DEFAULT_LIMIT));
            String when = a.optString("when", null);
            if (when != null && !when.isBlank()) {
                TimeWindow w = TimeWindow.parse(when, clockMs.getAsLong(), zone);
                if (w == null) {
                    return ToolResult.failed(id, "invalid_time_window", "unrecognised time phrase");
                }
                b.window(w);
            }
            query = b.build();
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(id, "invalid_query", e.getMessage());
        }
        FileCatalog.SearchResult r = catalog.search(call.goalId(), query);
        if (!r.ok()) {
            return refusal(id, r.refusal());
        }
        try {
            JSONArray arr = new JSONArray();
            for (FileEntry e : r.entries()) {
                arr.put(e.toJson());
            }
            return ToolResult.verified(id, new JSONObject()
                    .put("files", arr)
                    .put("count", r.entries().size())
                    .put("truncated", r.truncated()));
        } catch (JSONException e) {
            return ToolResult.failed(id, "json_error", e.getClass().getSimpleName());
        }
    }

    public ToolResult share(ToolCall call) {
        String id = OnDeviceToolSurface.FILE_SHARE;
        FileOps.Lookup l = ops.lookup(call.goalId(), call.args().optString("file_id", ""), "file.share_refused");
        if (!l.ok()) {
            return refusal(id, l.refusal());
        }
        FileOps.Result r = ops.shareFile(caller(call), l.entry(), call.args().optString("target_app", ""),
                trustedPath, shareSink);
        return map(id, r);
    }

    public ToolResult delete(ToolCall call) {
        String id = OnDeviceToolSurface.FILE_DELETE;
        JSONArray ids = call.args().optJSONArray("file_ids");
        if (ids == null || ids.length() == 0) {
            return ToolResult.failed(id, "invalid_request", "file_ids array required");
        }
        if (ids.length() > FileOps.MAX_DELETE_BATCH) {
            return ToolResult.failed(id, "batch_too_large", "too many files in one delete");
        }
        List<FileEntry> entries = new ArrayList<>();
        for (int i = 0; i < ids.length(); i++) {
            FileOps.Lookup l = ops.lookup(call.goalId(), ids.optString(i, ""), "file.delete_refused");
            if (!l.ok()) {
                return refusal(id, l.refusal());
            }
            entries.add(l.entry());
        }
        return map(id, ops.deleteFiles(caller(call), entries, trustedPath, deleteSink));
    }

    private static FileOps.Caller caller(ToolCall call) {
        return new FileOps.Caller(call.turnId(), call.callingUid(), call.goalId());
    }

    private static ToolResult refusal(String id, String why) {
        if (StorageScope.REFUSED_NO_GRANT.equals(why)) {
            return ToolResult.of(ToolResult.Status.NEEDS_STORAGE_GRANT, id, why,
                    "no folder is granted; ask the owner to grant one");
        }
        return ToolResult.failed(id, why, "refused: " + why);
    }

    static ToolResult map(String id, FileOps.Result r) {
        JSONObject data = new JSONObject();
        try {
            data.put("affected", r.affected());
            if (r.trustedPath() != null) {
                data.put("trusted_path", r.trustedPath().status().name());
            }
        } catch (JSONException ignored) {
            // cannot happen for these values
        }
        return switch (r.status()) {
            case VERIFIED -> new ToolResult(ToolResult.Status.VERIFIED, id, "ok", r.detail(), data);
            case UNVERIFIED -> new ToolResult(ToolResult.Status.UNVERIFIED, id, "unverified", r.detail(), data);
            case NEEDS_STORAGE_GRANT -> new ToolResult(ToolResult.Status.NEEDS_STORAGE_GRANT, id,
                    StorageScope.REFUSED_NO_GRANT, r.detail(), data);
            case DEFERRED -> new ToolResult(ToolResult.Status.NEEDS_CONFIRMATION, id,
                    "deferred_until_owner_present", r.detail(), data);
            case LOCKED_DENIED -> new ToolResult(ToolResult.Status.NEEDS_USER, id, "unlock_required", r.detail(), data);
            case REFUSED_OUTSIDE_STORAGE -> new ToolResult(ToolResult.Status.FAILED, id,
                    StorageScope.REFUSED_OUTSIDE, r.detail(), data);
            default -> new ToolResult(ToolResult.Status.FAILED, id,
                    r.status().name().toLowerCase(java.util.Locale.ROOT), r.detail(), data);
        };
    }
}
