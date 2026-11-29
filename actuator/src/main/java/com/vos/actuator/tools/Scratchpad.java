package com.vos.actuator.tools;

import com.vos.actuator.FastTools;
import com.vos.ipc.HighRiskRedactor;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Actuator-local {@code notes.scratchpad} (§3.5.2, decision 15, M3-TOOL-01 #172 / #49): per-goal
 * interim notes for multi-step work (live-map breadcrumbs, failed coordinates, verified
 * observations) that the crew re-reads between steps instead of re-deriving them.
 *
 * <p>Invariants:
 * <ul>
 *   <li>Hard caps ({@link Limits}): an entry over {@code maxEntryBytes} is refused (never silently
 *       truncated); a goal over {@code maxEntriesPerGoal} or {@code maxBytesPerGoal} evicts its own
 *       oldest notes (bounded eviction, audited {@code scratchpad.evicted}); a new goal beyond
 *       {@code maxGoals} is refused (other goals' work is never evicted).</li>
 *   <li>Every note is redacted with {@link HighRiskRedactor} against the currently released
 *       high-risk strings (decision 32 / 46) BEFORE it is sized, kept, or persisted, and
 *       {@link #redactStored} scrubs already-stored notes when a new string is released.</li>
 *   <li>Persistence is one JSON file in the actuator's credential-encrypted files directory, written
 *       to a temp file, fsynced, then atomically moved over the old file. A failed write leaves both
 *       memory and disk unchanged. Device-encrypted ({@code user_de}) directories are refused.</li>
 *   <li>Every write, clear, delete, eviction and refusal is audited with its goalId; note text is
 *       never written to the audit.</li>
 * </ul>
 */
public final class Scratchpad {
    public static final String FILE_NAME = "notes_scratchpad.json";
    private static final int FORMAT_VERSION = 1;
    private static final int MAX_GOAL_ID_CHARS = 128;
    private static final int MAX_KIND_CHARS = 32;

    /** Size caps. */
    public record Limits(int maxEntryBytes, int maxEntriesPerGoal, int maxBytesPerGoal, int maxGoals) {
        public static final Limits DEFAULT = new Limits(2_048, 64, 32 * 1024, 16);

        public Limits {
            if (maxEntryBytes < 1 || maxEntriesPerGoal < 1 || maxBytesPerGoal < maxEntryBytes || maxGoals < 1) {
                throw new IllegalArgumentException("invalid scratchpad limits");
            }
        }
    }

    /** One stored (already redacted) note. */
    public record Note(String noteId, String kind, String text, long createdMs) {
        int bytes() {
            return text.getBytes(StandardCharsets.UTF_8).length;
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("id", noteId).put("kind", kind).put("text", text).put("created_ms", createdMs);
        }
    }

    public enum WriteStatus {
        WRITTEN,
        REFUSED_ENTRY_TOO_LARGE,
        REFUSED_TOO_MANY_GOALS,
        REFUSED_INVALID,
        REFUSED_AUDIT_UNAVAILABLE,
        FAILED_PERSIST
    }

    public record WriteResult(WriteStatus status, Note note, int redactions, int evicted, String detail) {
        public boolean ok() {
            return status == WriteStatus.WRITTEN;
        }
    }

    private final File file;
    private final LongSupplier clockMs;
    private final FastTools.AuditGate auditGate;
    private final Consumer<Map<String, Object>> audit;
    private final Supplier<List<HighRiskRedactor.Released>> released;
    private final Limits limits;
    private final Map<String, List<Note>> goals = new LinkedHashMap<>();
    private long nextSeq = 1;

    /**
     * @param ceFilesDir the actuator's credential-encrypted files directory (e.g. {@code Context.getFilesDir()})
     * @param released   the currently released high-risk strings to redact (never null; may be empty)
     */
    public Scratchpad(
            File ceFilesDir,
            LongSupplier clockMs,
            FastTools.AuditGate auditGate,
            Consumer<Map<String, Object>> audit,
            Supplier<List<HighRiskRedactor.Released>> released,
            Limits limits) {
        Objects.requireNonNull(ceFilesDir, "ceFilesDir");
        if (isDeviceEncrypted(ceFilesDir)) {
            throw new IllegalArgumentException("scratchpad must live in credential-encrypted storage");
        }
        this.file = new File(ceFilesDir, FILE_NAME);
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.auditGate = Objects.requireNonNull(auditGate, "auditGate");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.released = Objects.requireNonNull(released, "released");
        this.limits = limits == null ? Limits.DEFAULT : limits;
        load();
    }

    public Limits limits() {
        return limits;
    }

    public File file() {
        return file;
    }

    /** Appends a note to {@code goalId}. {@code kind} is a short label such as {@code "breadcrumb"}. */
    public synchronized WriteResult write(String goalId, String kind, String text) {
        String gid = cleanGoalId(goalId);
        if (gid == null || text == null || text.isBlank()) {
            auditRefused(goalId, "invalid_goal_or_text");
            return new WriteResult(WriteStatus.REFUSED_INVALID, null, 0, 0, "goalId and non-blank text required");
        }
        if (!auditGate.writable()) {
            return new WriteResult(WriteStatus.REFUSED_AUDIT_UNAVAILABLE, null, 0, 0, "audit log cannot be written");
        }
        HighRiskRedactor.Result red = HighRiskRedactor.redact(text, safeReleased());
        String clean = red.text();
        int bytes = clean.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > limits.maxEntryBytes()) {
            auditRefused(gid, "entry_too_large");
            return new WriteResult(WriteStatus.REFUSED_ENTRY_TOO_LARGE, null, red.count(), 0,
                    "note is " + bytes + " bytes; limit is " + limits.maxEntryBytes());
        }
        if (!goals.containsKey(gid) && goals.size() >= limits.maxGoals()) {
            auditRefused(gid, "too_many_goals");
            return new WriteResult(WriteStatus.REFUSED_TOO_MANY_GOALS, null, red.count(), 0,
                    "scratchpad holds " + limits.maxGoals() + " goals; clear a finished goal first");
        }
        Note note = new Note("n" + nextSeq, cleanKind(kind), clean, clockMs.getAsLong());
        List<Note> list = new ArrayList<>(goals.getOrDefault(gid, List.of()));
        list.add(note);
        int evicted = 0;
        while (list.size() > limits.maxEntriesPerGoal() || totalBytes(list) > limits.maxBytesPerGoal()) {
            list.remove(0);
            evicted++;
        }
        Map<String, List<Note>> next = new LinkedHashMap<>(goals);
        next.put(gid, List.copyOf(list));
        if (!persist(next, nextSeq + 1)) {
            return new WriteResult(WriteStatus.FAILED_PERSIST, null, red.count(), 0, "could not persist scratchpad");
        }
        goals.clear();
        goals.putAll(next);
        nextSeq++;
        if (evicted > 0) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("goalId", gid);
            f.put("evicted", evicted);
            auditEvent("scratchpad.evicted", f);
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("goalId", gid);
        f.put("note_id", note.noteId());
        f.put("kind", note.kind());
        f.put("bytes", bytes);
        f.put("redactions", red.count());
        auditEvent("scratchpad.written", f);
        return new WriteResult(WriteStatus.WRITTEN, note, red.count(), evicted, "written");
    }

    /** Notes for {@code goalId}, oldest first (empty if none). */
    public synchronized List<Note> read(String goalId) {
        String gid = cleanGoalId(goalId);
        return gid == null ? List.of() : goals.getOrDefault(gid, List.of());
    }

    /** Goal ids that currently hold notes. */
    public synchronized List<String> goalIds() {
        return List.copyOf(goals.keySet());
    }

    public synchronized int bytesUsed(String goalId) {
        return totalBytes(read(goalId));
    }

    /** Removes all notes of {@code goalId}. Returns the number removed, or -1 on refusal/persist failure. */
    public synchronized int clear(String goalId) {
        String gid = cleanGoalId(goalId);
        if (gid == null || !auditGate.writable()) {
            auditRefused(goalId, gid == null ? "invalid_goal" : "audit_unwritable");
            return -1;
        }
        List<Note> existing = goals.get(gid);
        int removed = existing == null ? 0 : existing.size();
        if (existing != null) {
            Map<String, List<Note>> next = new LinkedHashMap<>(goals);
            next.remove(gid);
            if (!persist(next, nextSeq)) {
                return -1;
            }
            goals.remove(gid);
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("goalId", gid);
        f.put("removed", removed);
        auditEvent("scratchpad.cleared", f);
        return removed;
    }

    /** Deletes one note. Returns true iff it existed and the deletion persisted. */
    public synchronized boolean delete(String goalId, String noteId) {
        String gid = cleanGoalId(goalId);
        if (gid == null || noteId == null || !auditGate.writable()) {
            auditRefused(goalId, "invalid_or_audit_unwritable");
            return false;
        }
        List<Note> existing = goals.get(gid);
        if (existing == null) {
            return false;
        }
        List<Note> list = new ArrayList<>(existing);
        if (!list.removeIf(n -> n.noteId().equals(noteId))) {
            return false;
        }
        Map<String, List<Note>> next = new LinkedHashMap<>(goals);
        if (list.isEmpty()) {
            next.remove(gid);
        } else {
            next.put(gid, List.copyOf(list));
        }
        if (!persist(next, nextSeq)) {
            return false;
        }
        goals.clear();
        goals.putAll(next);
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("goalId", gid);
        f.put("note_id", noteId);
        auditEvent("scratchpad.deleted", f);
        return true;
    }

    /**
     * Re-redacts every stored note against {@code newlyReleased} (decision 46: a high-risk string
     * released later must not outlive its task in anything a model reads). Returns spans replaced.
     */
    public synchronized int redactStored(List<HighRiskRedactor.Released> newlyReleased) {
        if (newlyReleased == null || newlyReleased.isEmpty()) {
            return 0;
        }
        int total = 0;
        Map<String, List<Note>> next = new LinkedHashMap<>();
        Map<String, Integer> perGoal = new LinkedHashMap<>();
        for (Map.Entry<String, List<Note>> e : goals.entrySet()) {
            List<Note> out = new ArrayList<>();
            int count = 0;
            for (Note n : e.getValue()) {
                HighRiskRedactor.Result r = HighRiskRedactor.redact(n.text(), newlyReleased);
                count += r.count();
                out.add(r.count() == 0 ? n : new Note(n.noteId(), n.kind(), r.text(), n.createdMs()));
            }
            next.put(e.getKey(), List.copyOf(out));
            if (count > 0) {
                perGoal.put(e.getKey(), count);
            }
            total += count;
        }
        if (total == 0) {
            return 0;
        }
        if (!persist(next, nextSeq)) {
            // Fail closed: neither memory nor disk may keep un-redacted text a model could read.
            goals.clear();
            if (!file.delete() && file.exists()) {
                auditEvent("scratchpad.unredacted_file_delete_failed", new LinkedHashMap<>());
            }
            auditEvent("scratchpad.redact_persist_failed_dropped", new LinkedHashMap<>());
            return total;
        }
        goals.clear();
        goals.putAll(next);
        for (Map.Entry<String, Integer> e : perGoal.entrySet()) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("goalId", e.getKey());
            f.put("redactions", e.getValue());
            auditEvent("scratchpad.redacted", f);
        }
        return total;
    }

    private List<HighRiskRedactor.Released> safeReleased() {
        try {
            List<HighRiskRedactor.Released> r = released.get();
            return r == null ? List.of() : r;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static int totalBytes(List<Note> list) {
        int sum = 0;
        for (Note n : list) {
            sum += n.bytes();
        }
        return sum;
    }

    static String cleanGoalId(String goalId) {
        if (goalId == null) {
            return null;
        }
        String g = goalId.trim();
        if (g.isEmpty() || g.length() > MAX_GOAL_ID_CHARS) {
            return null;
        }
        for (int i = 0; i < g.length(); i++) {
            char c = g.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                return null;
            }
        }
        return g;
    }

    private static String cleanKind(String kind) {
        if (kind == null || kind.isBlank()) {
            return "note";
        }
        String k = kind.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        return k.length() > MAX_KIND_CHARS ? k.substring(0, MAX_KIND_CHARS) : k;
    }

    private static boolean isDeviceEncrypted(File dir) {
        String p = dir.getAbsolutePath().replace('\\', '/');
        return p.contains("/user_de/") || p.endsWith("/user_de") || p.contains("/data/user_de");
    }

    private boolean persist(Map<String, List<Note>> next, long seq) {
        try {
            JSONObject root = new JSONObject();
            root.put("version", FORMAT_VERSION);
            root.put("next_seq", seq);
            JSONObject g = new JSONObject();
            for (Map.Entry<String, List<Note>> e : next.entrySet()) {
                JSONArray arr = new JSONArray();
                for (Note n : e.getValue()) {
                    arr.put(n.toJson());
                }
                g.put(e.getKey(), arr);
            }
            root.put("goals", g);
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("cannot create scratchpad directory");
            }
            File tmp = new File(dir, file.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException | JSONException e) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("error", e.getClass().getSimpleName());
            auditEvent("scratchpad.persist_failed", f);
            return false;
        }
    }

    private void load() {
        if (!file.isFile()) {
            return;
        }
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(raw);
            if (root.optInt("version", -1) != FORMAT_VERSION) {
                throw new JSONException("unsupported scratchpad version");
            }
            JSONObject g = root.getJSONObject("goals");
            Map<String, List<Note>> loaded = new LinkedHashMap<>();
            java.util.Iterator<String> it = g.keys();
            while (it.hasNext() && loaded.size() < limits.maxGoals()) {
                String key = it.next();
                String gid = cleanGoalId(key);
                if (gid == null || !gid.equals(key)) {
                    continue;
                }
                JSONArray arr = g.getJSONArray(key);
                List<Note> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String text = o.getString("text");
                    if (text.getBytes(StandardCharsets.UTF_8).length > limits.maxEntryBytes()) {
                        continue;
                    }
                    list.add(new Note(o.getString("id"), cleanKind(o.optString("kind")), text, o.optLong("created_ms")));
                }
                while (list.size() > limits.maxEntriesPerGoal() || totalBytes(list) > limits.maxBytesPerGoal()) {
                    list.remove(0);
                }
                if (!list.isEmpty()) {
                    loaded.put(gid, List.copyOf(list));
                }
            }
            goals.putAll(loaded);
            nextSeq = Math.max(1L, root.optLong("next_seq", 1L));
        } catch (IOException | JSONException | RuntimeException e) {
            goals.clear();
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("error", e.getClass().getSimpleName());
            auditEvent("scratchpad.load_failed", f);
        }
    }

    private void auditRefused(String goalId, String reason) {
        Map<String, Object> f = new LinkedHashMap<>();
        String gid = cleanGoalId(goalId);
        f.put("goalId", gid == null ? "" : gid);
        f.put("reason", reason);
        auditEvent("scratchpad.refused", f);
    }

    private void auditEvent(String event, Map<String, Object> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(fields);
        audit.accept(line);
    }
}
