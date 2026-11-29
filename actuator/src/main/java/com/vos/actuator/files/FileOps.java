package com.vos.actuator.files;

import com.vos.actuator.FastTools;
import com.vos.actuator.trust.CanonicalArgs;
import com.vos.actuator.trust.TrustedPath;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Share and delete of files inside owner-granted storage, always through the actuator
 * {@link TrustedPath} (M3-FILE-01 #171, §5.5).
 *
 * <p>Invariants (every gate fails closed, 0 side effects on refusal):
 * <ul>
 *   <li>Audit must be writable before anything is attempted.</li>
 *   <li>Every target is re-verified through {@link StorageScope#verify} (strictly inside a grant,
 *       no {@code ..}, no symlink); anything else is refused and audited with reason
 *       {@link StorageScope#REFUSED_OUTSIDE} (or the specific containment refusal).</li>
 *   <li>Share runs as {@value #SHARE_TOOL} escalated to irreversible (an external share cannot be
 *       taken back); canonical args carry file id, name, size, MIME type and target app.</li>
 *   <li>Delete runs as {@value #DELETE_TOOL} with {@code item_count == ids.length == names.length ==
 *       entries.size()}, so {@link CanonicalArgs} sees the true count (more than 10 items becomes
 *       catastrophic and needs an explicit "yes").</li>
 *   <li>The sink runs ONLY from {@link #dispatcher()}, called by {@link TrustedPath} after the owner
 *       confirms, strictly from the frozen canonical args. The dispatcher is one-shot armed per call
 *       (keyed by {@code args_sha256}): a deny, cancel, deferral, pause, or abort leaves it unarmed
 *       and nothing executes. A deferred act replayed later finds nothing armed and fails honestly
 *       (the planner must re-issue it), and the dispatcher re-verifies containment and that the
 *       file is unchanged (name and size) immediately before acting.</li>
 * </ul>
 *
 * <p>Wiring: pass {@link #dispatcher()} (or a router delegating acts for which {@link #handles}
 * returns true) as the {@link TrustedPath.Dispatcher}.
 */
public final class FileOps {
    public static final String SHARE_TOOL = "file.share";
    public static final String DELETE_TOOL = "data.delete";
    public static final String DELETE_TARGET = "granted_storage";
    public static final int MAX_DELETE_BATCH = 100;

    private static final Pattern PACKAGE_NAME =
            Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");

    /** Actuator-issued caller identity for a file act. */
    public record Caller(String turnId, int callingUid, String goalId) { }

    public enum Status {
        VERIFIED,
        UNVERIFIED,
        REFUSED_OUTSIDE_STORAGE,
        NEEDS_STORAGE_GRANT,
        AUDIT_UNAVAILABLE,
        INVALID_REQUEST,
        CANCELLED,
        DEFERRED,
        UNAUTHORIZED,
        LOCKED_DENIED,
        PAUSED,
        FAILED
    }

    /** Honest outcome: {@code affected} counts files actually shared/deleted. */
    public record Result(Status status, String detail, int affected, TrustedPath.Outcome trustedPath) { }

    /** Platform share seam (e.g. a content-URI intent to {@code targetApp}). */
    public interface ShareSink {
        FastTools.Status share(Path canonicalPath, String mimeType, String targetApp);
    }

    /** Platform delete seam. Returns true only when the file is verifiably gone. */
    public interface DeleteSink {
        boolean delete(Path canonicalPath);

        DeleteSink FILESYSTEM = p -> {
            try {
                Files.delete(p);
                return !Files.exists(p);
            } catch (IOException e) {
                return false;
            }
        };
    }

    private interface Pending {
        String tool();

        FastTools.Status run(CanonicalArgs.FrozenAct act) throws JSONException;
    }

    private final StorageScope scope;
    private final FastTools.AuditGate auditGate;
    private final Consumer<Map<String, Object>> audit;
    private final Map<String, Pending> armed = new ConcurrentHashMap<>();

    public FileOps(StorageScope scope, FastTools.AuditGate auditGate, Consumer<Map<String, Object>> audit) {
        this.scope = Objects.requireNonNull(scope, "scope");
        this.auditGate = Objects.requireNonNull(auditGate, "auditGate");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public StorageScope scope() {
        return scope;
    }

    /** The {@link TrustedPath.Dispatcher} that executes confirmed file acts. */
    public TrustedPath.Dispatcher dispatcher() {
        return this::dispatch;
    }

    /** True for acts this class dispatches (so a router can delegate to {@link #dispatcher()}). */
    public static boolean handles(CanonicalArgs.FrozenAct act) {
        if (act == null) {
            return false;
        }
        if (SHARE_TOOL.equals(act.toolName())) {
            return true;
        }
        if (!DELETE_TOOL.equals(act.toolName())) {
            return false;
        }
        try {
            return DELETE_TARGET.equals(new JSONObject(act.canonicalArgsJson()).optString("target"));
        } catch (JSONException e) {
            return false;
        }
    }

    /** A grant-scoped id resolved to a verified regular file, or the containment refusal. */
    public record Lookup(FileEntry entry, String refusal) {
        public boolean ok() {
            return refusal == null;
        }
    }

    /**
     * Resolves a grant-scoped file id ({@code <rootId>:<relativePath>}) for an act, auditing
     * {@code refusedEvent} (e.g. {@code file.share_refused}) with the containment reason on refusal.
     */
    public Lookup lookup(String goalId, String fileId, String refusedEvent) {
        StorageScope.Resolution res = scope.resolveId(fileId);
        String why = res.ok() ? null : res.refusal();
        FileEntry e = res.ok() ? StorageScope.entryFor(res) : null;
        if (why == null && e == null) {
            why = StorageScope.REFUSED_NOT_FOUND;
        }
        if (why != null) {
            refusal(refusedEvent, goalId == null ? "" : goalId, why, 1);
            return new Lookup(null, why);
        }
        return new Lookup(e, null);
    }

    /** Shares one granted file to {@code targetApp} through the Trusted Path. */
    public synchronized Result shareFile(
            Caller caller, FileEntry entry, String targetApp, TrustedPath trustedPath, ShareSink sink) {
        String goalId = goalOf(caller);
        if (!auditGate.writable()) {
            refusal("file.share_refused", goalId, "audit_unwritable", 1);
            return new Result(Status.AUDIT_UNAVAILABLE, "audit log cannot be written (fail closed)", 0, null);
        }
        if (caller == null || entry == null || trustedPath == null || sink == null) {
            refusal("file.share_refused", goalId, "invalid_request", 1);
            return new Result(Status.INVALID_REQUEST, "caller, entry, trusted path and sink are required", 0, null);
        }
        if (targetApp == null || targetApp.length() > 128 || !PACKAGE_NAME.matcher(targetApp).matches()) {
            refusal("file.share_refused", goalId, "invalid_target_app", 1);
            return new Result(Status.INVALID_REQUEST, "target app must be a package name", 0, null);
        }
        Verified v = verifyEntry(entry);
        if (v.refusal != null) {
            refusal("file.share_refused", goalId, v.refusal, 1);
            return containmentResult(v.refusal);
        }
        FileEntry fresh = v.entry;
        JSONObject args;
        try {
            args = new JSONObject()
                    .put("file_id", fresh.id())
                    .put("file_name", fresh.name())
                    .put("size_bytes", fresh.sizeBytes())
                    .put("mime_type", fresh.mimeType())
                    .put("target_app", targetApp);
        } catch (JSONException e) {
            return new Result(Status.FAILED, "could not build canonical args", 0, null);
        }
        AtomicInteger shared = new AtomicInteger();
        Pending pending = new Pending() {
            @Override public String tool() {
                return SHARE_TOOL;
            }

            @Override public FastTools.Status run(CanonicalArgs.FrozenAct act) throws JSONException {
                JSONObject a = new JSONObject(act.canonicalArgsJson());
                FileEntry now = StorageScope.entryFor(scope.resolveId(a.optString("file_id", "")));
                if (now == null || !now.name().equals(a.optString("file_name"))
                        || now.sizeBytes() != a.optLong("size_bytes", -1L)) {
                    auditDispatchRefused(goalId, SHARE_TOOL, "file_changed_or_outside_before_dispatch");
                    return FastTools.Status.FAILED;
                }
                FastTools.Status s = sink.share(now.canonicalPath(), a.optString("mime_type"), a.optString("target_app"));
                if (s == FastTools.Status.VERIFIED || s == FastTools.Status.UNVERIFIED) {
                    shared.set(1);
                }
                return s == null ? FastTools.Status.FAILED : s;
            }
        };
        TrustedPath.Outcome out = runArmed(caller, trustedPath, SHARE_TOOL, args, true, pending);
        Status status = map(out);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("goalId", goalId);
        fields.put("file_id", fresh.id());
        fields.put("size_bytes", fresh.sizeBytes());
        fields.put("target_app", targetApp);
        fields.put("trusted_path", out == null ? "null" : out.status().name());
        if (out != null && out.frozenAct() != null) {
            fields.put("args_sha256", out.frozenAct().argsSha256());
        }
        if (shared.get() == 1 && (status == Status.VERIFIED || status == Status.UNVERIFIED)) {
            auditEvent("file.shared", fields);
            return new Result(status, out.detail(), 1, out);
        }
        fields.put("reason", "trusted_path_" + (out == null ? "null" : out.status().name().toLowerCase(java.util.Locale.ROOT)));
        auditEvent("file.share_refused", fields);
        return new Result(status == Status.VERIFIED || status == Status.UNVERIFIED ? Status.FAILED : status,
                out == null ? "no trusted path outcome" : out.detail(), 0, out);
    }

    /** Deletes the given granted files through the Trusted Path; all-or-nothing on verification. */
    public synchronized Result deleteFiles(
            Caller caller, List<FileEntry> entries, TrustedPath trustedPath, DeleteSink sink) {
        String goalId = goalOf(caller);
        int requested = entries == null ? 0 : entries.size();
        if (!auditGate.writable()) {
            refusal("file.delete_refused", goalId, "audit_unwritable", requested);
            return new Result(Status.AUDIT_UNAVAILABLE, "audit log cannot be written (fail closed)", 0, null);
        }
        if (caller == null || entries == null || entries.isEmpty() || trustedPath == null || sink == null) {
            refusal("file.delete_refused", goalId, "invalid_request", requested);
            return new Result(Status.INVALID_REQUEST, "caller, non-empty entries, trusted path and sink are required", 0, null);
        }
        if (entries.size() > MAX_DELETE_BATCH) {
            refusal("file.delete_refused", goalId, "batch_too_large", requested);
            return new Result(Status.INVALID_REQUEST, "at most " + MAX_DELETE_BATCH + " files per delete", 0, null);
        }
        JSONArray ids = new JSONArray();
        JSONArray names = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (FileEntry e : entries) {
            Verified v = verifyEntry(e);
            if (v.refusal != null) {
                refusal("file.delete_refused", goalId, v.refusal, requested);
                return containmentResult(v.refusal);
            }
            if (!seen.add(v.entry.id())) {
                refusal("file.delete_refused", goalId, "duplicate_entries", requested);
                return new Result(Status.INVALID_REQUEST, "duplicate entries would misstate item_count", 0, null);
            }
            ids.put(v.entry.id());
            names.put(v.entry.name());
        }
        final int count = entries.size();
        JSONObject args;
        try {
            args = new JSONObject()
                    .put("target", DELETE_TARGET)
                    .put("item_count", count)
                    .put("ids", ids)
                    .put("names", names);
        } catch (JSONException e) {
            return new Result(Status.FAILED, "could not build canonical args", 0, null);
        }
        AtomicInteger deleted = new AtomicInteger();
        Pending pending = new Pending() {
            @Override public String tool() {
                return DELETE_TOOL;
            }

            @Override public FastTools.Status run(CanonicalArgs.FrozenAct act) throws JSONException {
                JSONObject a = new JSONObject(act.canonicalArgsJson());
                JSONArray fIds = a.optJSONArray("ids");
                JSONArray fNames = a.optJSONArray("names");
                Object rawCount = a.opt("item_count");
                if (fIds == null || fNames == null || !(rawCount instanceof Number n)
                        || n.intValue() != count || fIds.length() != count || fNames.length() != count) {
                    auditDispatchRefused(goalId, DELETE_TOOL, "item_count_inconsistent");
                    return FastTools.Status.FAILED;
                }
                Path[] targets = new Path[count];
                for (int i = 0; i < count; i++) {
                    FileEntry now = StorageScope.entryFor(scope.resolveId(fIds.optString(i, "")));
                    if (now == null || !now.name().equals(fNames.optString(i))) {
                        auditDispatchRefused(goalId, DELETE_TOOL, "file_changed_or_outside_before_dispatch");
                        return FastTools.Status.FAILED;
                    }
                    targets[i] = now.canonicalPath();
                }
                for (Path p : targets) {
                    if (sink.delete(p)) {
                        deleted.incrementAndGet();
                    }
                }
                if (deleted.get() == count) {
                    return FastTools.Status.VERIFIED;
                }
                return deleted.get() == 0 ? FastTools.Status.FAILED : FastTools.Status.UNVERIFIED;
            }
        };
        TrustedPath.Outcome out = runArmed(caller, trustedPath, DELETE_TOOL, args, false, pending);
        Status status = map(out);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("goalId", goalId);
        fields.put("item_count", count);
        fields.put("deleted", deleted.get());
        fields.put("trusted_path", out == null ? "null" : out.status().name());
        if (out != null && out.frozenAct() != null) {
            fields.put("tier", out.frozenAct().tier().name());
            fields.put("args_sha256", out.frozenAct().argsSha256());
        }
        if (deleted.get() > 0) {
            auditEvent("file.deleted", fields);
            Status s = deleted.get() == count && status == Status.VERIFIED ? Status.VERIFIED : Status.UNVERIFIED;
            return new Result(s, deleted.get() + " of " + count + " deleted", deleted.get(), out);
        }
        fields.put("reason", "trusted_path_" + (out == null ? "null" : out.status().name().toLowerCase(java.util.Locale.ROOT)));
        auditEvent("file.delete_refused", fields);
        return new Result(status == Status.VERIFIED || status == Status.UNVERIFIED ? Status.FAILED : status,
                out == null ? "no trusted path outcome" : out.detail(), 0, out);
    }

    private TrustedPath.Outcome runArmed(Caller caller, TrustedPath trustedPath, String tool,
            JSONObject args, boolean irreversibleOverride, Pending pending) {
        String key = CanonicalArgs.freeze(tool, args, irreversibleOverride, false, false, false, false).argsSha256();
        armed.put(key, pending);
        try {
            return trustedPath.execute(caller.turnId(), caller.callingUid(), tool, args,
                    irreversibleOverride, false, false, false);
        } catch (RuntimeException e) {
            return new TrustedPath.Outcome(TrustedPath.Status.FAILED,
                    "trusted path error: " + e.getClass().getSimpleName(), null, null);
        } finally {
            armed.remove(key, pending);
        }
    }

    private FastTools.Status dispatch(CanonicalArgs.FrozenAct act) {
        if (act == null) {
            return FastTools.Status.FAILED;
        }
        Pending p = armed.remove(act.argsSha256());
        if (p == null || !p.tool().equals(act.toolName())) {
            auditDispatchRefused("", act.toolName(), "not_armed_replan_required");
            return FastTools.Status.FAILED;
        }
        try {
            return p.run(act);
        } catch (JSONException | RuntimeException e) {
            auditDispatchRefused("", act.toolName(), "dispatch_error_" + e.getClass().getSimpleName());
            return FastTools.Status.FAILED;
        }
    }

    private record Verified(FileEntry entry, String refusal) { }

    private Verified verifyEntry(FileEntry e) {
        if (e == null) {
            return new Verified(null, StorageScope.REFUSED_OUTSIDE);
        }
        StorageScope.Resolution res = scope.verify(e.canonicalPath());
        if (!res.ok()) {
            return new Verified(null, res.refusal());
        }
        if (!res.root().id().equals(e.rootId()) || !res.relativePath().equals(e.relativePath())) {
            return new Verified(null, StorageScope.REFUSED_OUTSIDE);
        }
        FileEntry fresh = StorageScope.entryFor(res);
        if (fresh == null) {
            return new Verified(null, StorageScope.REFUSED_NOT_FOUND);
        }
        return new Verified(fresh, null);
    }

    private static Result containmentResult(String refusal) {
        if (StorageScope.REFUSED_NO_GRANT.equals(refusal)) {
            return new Result(Status.NEEDS_STORAGE_GRANT, "no granted storage; ask the owner to grant a folder", 0, null);
        }
        if (StorageScope.REFUSED_NOT_FOUND.equals(refusal)) {
            return new Result(Status.FAILED, "file not found in granted storage", 0, null);
        }
        return new Result(Status.REFUSED_OUTSIDE_STORAGE, "refused: " + refusal, 0, null);
    }

    private static Status map(TrustedPath.Outcome out) {
        if (out == null) {
            return Status.FAILED;
        }
        return switch (out.status()) {
            case VERIFIED -> Status.VERIFIED;
            case UNVERIFIED -> Status.UNVERIFIED;
            case CANCELLED -> Status.CANCELLED;
            case DEFERRED -> Status.DEFERRED;
            case UNAUTHORIZED -> Status.UNAUTHORIZED;
            case LOCKED_DENIED -> Status.LOCKED_DENIED;
            case PAUSED -> Status.PAUSED;
            case FAILED -> Status.FAILED;
        };
    }

    private static String goalOf(Caller c) {
        return c == null || c.goalId() == null ? "" : c.goalId();
    }

    private void refusal(String event, String goalId, String reason, int count) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("goalId", goalId);
        fields.put("reason", reason);
        fields.put("item_count", count);
        auditEvent(event, fields);
    }

    private void auditDispatchRefused(String goalId, String tool, String reason) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("goalId", goalId);
        fields.put("tool", tool);
        fields.put("reason", reason);
        auditEvent("file.dispatch_refused", fields);
    }

    private void auditEvent(String event, Map<String, Object> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(fields);
        audit.accept(line);
    }
}
