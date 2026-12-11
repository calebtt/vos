package com.vos.actuator.trust;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Durable actuator-owned queue of deferred irreversible acts ({@code docs/TARGET-PLAN.md} §5.5
 * step 5, M2-TP-03 #150).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Stored only in actuator CE storage with fsync + atomic rename (never in session).</li>
 *   <li>Nothing stored at deferral time is trusted to execute directly: when raised at the next
 *       owner turn, the owner picks an entry and it MUST re-run the full {@link TrustedPath}
 *       announcement, guard window (and catastrophic "yes" if applicable) under fresh presence.</li>
 *   <li>Deferred UI taps are tagged {@code replanRequired = true} because stale screen coordinates
 *       or element IDs must never be replayed blindly.</li>
 *   <li>Acts flagged {@code containsSecret = true} are refused (never written to disk).</li>
 *   <li>Bounded at {@value #MAX_ENTRIES} entries with default TTL {@value #DEFAULT_TTL_MS} ms
 *       (owner-configurable up to {@value #MAX_TTL_MS} ms). When full after pruning expired items,
 *       new deferrals are refused and audited rather than silently dropping older owner acts.</li>
 * </ul>
 */
public final class DeferQueue {
    public static final int MAX_ENTRIES = 16;
    public static final long MIN_TTL_MS = 60_000L;
    public static final long DEFAULT_TTL_MS = 10L * 60_000L;
    public static final long MAX_TTL_MS = 24L * 3_600_000L;

    public enum EnqueueStatus {
        ENQUEUED,
        DEDUPLICATED,
        QUEUE_FULL,
        REFUSED_SECRET,
        PERSIST_FAILED
    }

    public record DeferredItem(
            String deferId,
            String toolName,
            OriginGate.ActionTier tier,
            String canonicalArgsJson,
            String argsSha256,
            String announcementPreview,
            String announcementSha256,
            boolean replanRequired,
            long createdAtMs,
            long expiresAtMs,
            String reason) { }

    /**
     * Signals that the at-rest {@link Sealer} backend (e.g. Android Keystore / StrongBox) is
     * temporarily unavailable rather than the sealed queue file being tampered or malformed.
     * {@link DeferQueue} keeps the existing file untouched and retries unsealing before any later
     * read or persist.
     */
    public static final class SealerUnavailableException extends IOException {
        public SealerUnavailableException(String message) {
            super(message);
        }

        public SealerUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Signals that reading the on-disk sealed queue file failed due to a transient storage
     * {@link IOException} rather than the file being tampered or malformed. {@link DeferQueue}
     * keeps the existing file untouched and retries loading before any later read or persist.
     */
    public static final class StorageUnavailableException extends IOException {
        public StorageUnavailableException(String message) {
            super(message);
        }

        public StorageUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Optional at-rest encryption seam (Android Keystore AES-GCM on device; passthrough in JVM tests). */
    public interface Sealer {
        byte[] seal(byte[] plaintext) throws IOException;

        byte[] unseal(byte[] ciphertext) throws IOException;

        Sealer PASSTHROUGH = new Sealer() {
            @Override public byte[] seal(byte[] plaintext) { return plaintext; }
            @Override public byte[] unseal(byte[] ciphertext) { return ciphertext; }
        };
    }

    /** Package-private seam for reading sealed queue bytes (defaults to {@link Files#readAllBytes}). */
    @FunctionalInterface
    interface FileReader {
        byte[] readAllBytes(Path path) throws IOException;
    }

    public record EnqueueResult(EnqueueStatus status, DeferredItem item, String detail) { }

    /**
     * Atomic result of {@link #lookup(String)}, capturing both any matching active deferred item
     * and whether the sealed queue is still waiting to load ({@link #isLoadPending()}).
     */
    public record PeekResult(DeferredItem item, boolean loadPending) { }

    private final File file;
    private final LongSupplier clockMs;
    private final Consumer<Map<String, Object>> audit;
    private final String currentBootId;
    private final Sealer sealer;
    private final FileReader fileReader;
    private final ReentrantLock lock = new ReentrantLock(true);
    private final List<DeferredItem> items = new ArrayList<>();
    private long ttlMs;
    private boolean loadPending;
    private String pendingLoadError;

    /** In-memory constructor for unit tests (no disk persistence). */
    public DeferQueue(LongSupplier clockMs, Consumer<Map<String, Object>> audit) {
        this(null, clockMs, audit, DEFAULT_TTL_MS, "in-memory", Sealer.PASSTHROUGH);
    }

    /**
     * File-backed (or in-memory if {@code file == null}) defer queue. When {@code file != null},
     * {@code currentBootId} MUST be a non-blank per-boot identifier (e.g. Android
     * {@code Settings.Global.BOOT_COUNT}) so deferred acts are dropped across reboots.
     */
    public DeferQueue(
            File file,
            LongSupplier clockMs,
            Consumer<Map<String, Object>> audit,
            long ttlMs,
            String currentBootId,
            Sealer sealer) {
        this(file, clockMs, audit, ttlMs, currentBootId, sealer, Files::readAllBytes);
    }

    DeferQueue(
            File file,
            LongSupplier clockMs,
            Consumer<Map<String, Object>> audit,
            long ttlMs,
            String currentBootId,
            Sealer sealer,
            FileReader fileReader) {
        this.file = file; // may be null for purely in-memory JVM tests
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.ttlMs = clampTtl(ttlMs);
        String trimmedBoot = currentBootId == null ? "" : currentBootId.trim();
        if (file != null && trimmedBoot.isEmpty()) {
            throw new IllegalArgumentException("non-blank currentBootId required for file-backed DeferQueue");
        }
        this.currentBootId = trimmedBoot;
        this.sealer = sealer == null ? Sealer.PASSTHROUGH : sealer;
        this.fileReader = fileReader == null ? Files::readAllBytes : fileReader;
        loadFromDisk(true);
    }

    /**
     * Returns {@code true} while an existing sealed queue file could not be read or unsealed due
     * to a transient storage or {@link Sealer} backend failure. While {@code true}, the file on
     * disk is kept untouched, reads are not authoritative empty results, and later operations
     * retry loading before reading or persisting.
     */
    public boolean isLoadPending() {
        lock.lock();
        try {
            return loadPending;
        } finally {
            lock.unlock();
        }
    }

    public long ttlMs() {
        lock.lock();
        try {
            return ttlMs;
        } finally {
            lock.unlock();
        }
    }

    public void setTtlMs(long newTtlMs) {
        lock.lock();
        try {
            this.ttlMs = clampTtl(newTtlMs);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the number of active (non-expired) deferred items currently in memory.
     *
     * <p>Returns {@code 0} while {@link #isLoadPending()} is {@code true} after a silent reload
     * attempt; in that state {@code 0} is not authoritative. Callers that need to distinguish an
     * empty queue from a pending load must check {@link #isLoadPending()} or use
     * {@link #lookup(String)}.
     */
    public int size() {
        lock.lock();
        try {
            if (!ensureLoadedLocked(false)) {
                return 0;
            }
            pruneExpiredLocked(clockMs.getAsLong());
            return items.size();
        } finally {
            lock.unlock();
        }
    }

    /** Enqueues a deferred irreversible act; never silently evicts existing entries when full. */
    public EnqueueResult enqueue(CanonicalArgs.FrozenAct act, String reason) {
        Objects.requireNonNull(act, "act");
        lock.lock();
        try {
            if (act.containsSecret()) {
                auditEvent("defer.refused_secret", Map.of(
                        "tool", act.toolName(),
                        "args_sha256", act.argsSha256()));
                return new EnqueueResult(EnqueueStatus.REFUSED_SECRET, null, "secret-bearing acts are never deferred");
            }
            if (!ensureLoadedLocked(true)) {
                auditEvent("defer.persist_failed", Map.of("error", pendingLoadErrorName()));
                return new EnqueueResult(EnqueueStatus.PERSIST_FAILED, null, "could not persist defer queue");
            }
            long now = clockMs.getAsLong();
            pruneExpiredLocked(now);

            for (DeferredItem existing : items) {
                if (existing.toolName().equals(act.toolName()) && existing.argsSha256().equals(act.argsSha256())) {
                    return new EnqueueResult(EnqueueStatus.DEDUPLICATED, existing, "already deferred");
                }
            }
            if (items.size() >= MAX_ENTRIES) {
                auditEvent("defer.queue_full", Map.of(
                        "tool", act.toolName(),
                        "args_sha256", act.argsSha256(),
                        "capacity", MAX_ENTRIES));
                return new EnqueueResult(EnqueueStatus.QUEUE_FULL, null, "defer queue is full (" + MAX_ENTRIES + ")");
            }

            DeferredItem item = new DeferredItem(
                    "def_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                    act.toolName(),
                    act.tier(),
                    act.canonicalArgsJson(),
                    act.argsSha256(),
                    act.announcementText(),
                    act.announcementSha256(),
                    act.isUiTap(),
                    now,
                    now + ttlMs,
                    reason == null ? "absent_presence" : reason);
            items.add(item);
            if (!persistLocked()) {
                items.remove(items.size() - 1);
                return new EnqueueResult(EnqueueStatus.PERSIST_FAILED, null, "could not persist defer queue");
            }
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("defer_id", item.deferId());
            fields.put("tool", item.toolName());
            fields.put("tier", item.tier().name());
            fields.put("args_sha256", item.argsSha256());
            fields.put("announcement_sha256", item.announcementSha256());
            fields.put("replan_required", item.replanRequired());
            fields.put("reason", item.reason());
            auditEvent("defer.enqueued", fields);
            return new EnqueueResult(EnqueueStatus.ENQUEUED, item, "deferred until next owner turn");
        } finally {
            lock.unlock();
        }
    }

    /**
     * Prunes expired entries and returns all pending deferred acts to raise at the next owner turn.
     * Raising an item NEVER dispatches it automatically.
     *
     * <p>If an earlier load failed with {@link SealerUnavailableException} or
     * {@link StorageUnavailableException}, retries loading first; if still unavailable, audits
     * {@code defer.load_failed}, leaves {@link #isLoadPending()} {@code true}, and returns an
     * empty list without touching the file.
     */
    public List<DeferredItem> raiseForOwnerTurn() {
        lock.lock();
        try {
            if (!ensureLoadedLocked(true)) {
                return List.of();
            }
            long now = clockMs.getAsLong();
            boolean pruned = pruneExpiredLocked(now);
            if (pruned && !persistListLocked(items)) {
                auditEvent("defer.prune_persist_failed", Map.of("remaining", items.size()));
            }
            return List.copyOf(items);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically looks up an active deferred item without removing it, returning both any
     * matching item (or {@code null} if missing, expired, or unreadable) and whether
     * {@link #isLoadPending()} remained {@code true} after any retry.
     */
    public PeekResult lookup(String deferId) {
        lock.lock();
        try {
            if (deferId == null || deferId.isBlank()) {
                return new PeekResult(null, loadPending);
            }
            if (!ensureLoadedLocked(true)) {
                return new PeekResult(null, true);
            }
            pruneExpiredLocked(clockMs.getAsLong());
            for (DeferredItem item : items) {
                if (item.deferId().equals(deferId)) {
                    return new PeekResult(item, false);
                }
            }
            return new PeekResult(null, false);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns an active deferred item without removing it, or {@code null} if missing, expired, or
     * if the sealed queue is still unreadable ({@link #isLoadPending()}).
     */
    public DeferredItem peek(String deferId) {
        return lookup(deferId).item();
    }

    /**
     * Removes a deferred item by ID ONLY after the updated queue is durably synced to disk, so a
     * consumed item can never resurrect after an actuator restart. Returns {@code null} if missing,
     * expired, unreadable ({@link #isLoadPending()}), or if durable persistence failed (fail
     * closed).
     */
    public DeferredItem consume(String deferId) {
        lock.lock();
        try {
            if (deferId == null || deferId.isBlank()) {
                return null;
            }
            if (!ensureLoadedLocked(true)) {
                return null;
            }
            long now = clockMs.getAsLong();
            pruneExpiredLocked(now);
            int foundIdx = -1;
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).deferId().equals(deferId)) {
                    foundIdx = i;
                    break;
                }
            }
            if (foundIdx < 0) {
                return null;
            }
            DeferredItem target = items.get(foundIdx);
            List<DeferredItem> remaining = new ArrayList<>(items.size() - 1);
            for (int i = 0; i < items.size(); i++) {
                if (i != foundIdx) {
                    remaining.add(items.get(i));
                }
            }
            if (!persistListLocked(remaining)) {
                auditEvent("defer.consume_persist_failed", Map.of(
                        "defer_id", target.deferId(),
                        "tool", target.toolName()));
                return null;
            }
            items.remove(foundIdx);
            auditEvent("defer.consumed", Map.of(
                    "defer_id", target.deferId(),
                    "tool", target.toolName(),
                    "args_sha256", target.argsSha256()));
            return target;
        } finally {
            lock.unlock();
        }
    }

    private boolean pruneExpiredLocked(long now) {
        boolean removedAny = false;
        for (Iterator<DeferredItem> it = items.iterator(); it.hasNext(); ) {
            DeferredItem item = it.next();
            if (now >= item.expiresAtMs() || now < item.createdAtMs()) {
                it.remove();
                removedAny = true;
                auditEvent("defer.expired", Map.of(
                        "defer_id", item.deferId(),
                        "tool", item.toolName(),
                        "args_sha256", item.argsSha256()));
            }
        }
        return removedAny;
    }

    private boolean ensureLoadedLocked(boolean auditUnavailable) {
        if (!loadPending) {
            return true;
        }
        return loadFromDisk(auditUnavailable);
    }

    private boolean loadFromDisk(boolean auditUnavailable) {
        if (file == null || (!loadPending && !file.isFile())) {
            loadPending = false;
            pendingLoadError = null;
            return true;
        }
        boolean wasPending = loadPending;
        try {
            byte[] sealed;
            try {
                sealed = fileReader.readAllBytes(file.toPath());
            } catch (NoSuchFileException e) {
                throw e;
            } catch (IOException e) {
                throw new StorageUnavailableException("defer queue read failed", e);
            }
            if (sealed == null) {
                throw new StorageUnavailableException("defer queue read failed");
            }
            byte[] plain = sealer.unseal(sealed);
            if (plain == null) {
                throw new SealerUnavailableException("defer queue unseal failed");
            }
            String raw = new String(plain, StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(raw);
            String storedBootId = root.optString("bootId", "");
            if (!currentBootId.equals(storedBootId)) {
                // Drop the whole queue on reboot so pre-reboot deferred acts never survive.
                auditEvent("defer.dropped_on_reboot", Map.of(
                        "stored_boot_id", storedBootId,
                        "current_boot_id", currentBootId));
                items.clear();
                loadPending = false;
                pendingLoadError = null;
                persistLocked();
                return true;
            }
            JSONArray arr = root.getJSONArray("items");
            long now = clockMs.getAsLong();
            List<DeferredItem> loaded = new ArrayList<>();
            for (int i = 0; i < arr.length() && loaded.size() < MAX_ENTRIES; i++) {
                JSONObject o = arr.getJSONObject(i);
                long created = o.getLong("createdAtMs");
                long expires = o.getLong("expiresAtMs");
                if (now >= expires || now < created) {
                    continue;
                }
                loaded.add(new DeferredItem(
                        o.getString("deferId"),
                        o.getString("toolName"),
                        OriginGate.ActionTier.valueOf(o.getString("tier")),
                        o.getString("canonicalArgsJson"),
                        o.getString("argsSha256"),
                        o.getString("announcementPreview"),
                        o.getString("announcementSha256"),
                        o.optBoolean("replanRequired", false),
                        created,
                        expires,
                        o.optString("reason", "absent_presence")));
            }
            items.clear();
            items.addAll(loaded);
            loadPending = false;
            pendingLoadError = null;
            if (wasPending) {
                auditEvent("defer.load_recovered", Map.of("count", items.size()));
            }
            return true;
        } catch (SealerUnavailableException | StorageUnavailableException e) {
            // Transient storage read or Keystore/sealer error: keep the existing sealed file
            // untouched and retry later.
            items.clear();
            loadPending = true;
            pendingLoadError = e.getClass().getSimpleName();
            if (auditUnavailable) {
                auditEvent("defer.load_failed", Map.of("error", pendingLoadError));
            }
            return false;
        } catch (IOException | JSONException | IllegalArgumentException e) {
            // Missing file (NoSuchFileException) or auth/wire-format/JSON parse failure:
            // fail closed to an empty queue.
            items.clear();
            loadPending = false;
            pendingLoadError = null;
            auditEvent("defer.load_failed", Map.of("error", e.getClass().getSimpleName()));
            return true;
        }
    }

    private String pendingLoadErrorName() {
        return pendingLoadError != null ? pendingLoadError : SealerUnavailableException.class.getSimpleName();
    }

    private boolean persistLocked() {
        return persistListLocked(items);
    }

    private boolean persistListLocked(List<DeferredItem> snapshot) {
        if (file == null) {
            return true;
        }
        if (loadPending) {
            auditEvent("defer.persist_failed", Map.of("error", pendingLoadErrorName()));
            return false;
        }
        try {
            JSONArray arr = new JSONArray();
            for (DeferredItem item : snapshot) {
                JSONObject o = new JSONObject();
                o.put("deferId", item.deferId());
                o.put("toolName", item.toolName());
                o.put("tier", item.tier().name());
                o.put("canonicalArgsJson", item.canonicalArgsJson());
                o.put("argsSha256", item.argsSha256());
                o.put("announcementPreview", item.announcementPreview());
                o.put("announcementSha256", item.announcementSha256());
                o.put("replanRequired", item.replanRequired());
                o.put("createdAtMs", item.createdAtMs());
                o.put("expiresAtMs", item.expiresAtMs());
                o.put("reason", item.reason());
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("bootId", currentBootId);
            root.put("items", arr);
            byte[] payload = sealer.seal(root.toString().getBytes(StandardCharsets.UTF_8));
            if (payload == null) {
                throw new SealerUnavailableException("defer queue seal failed");
            }
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("cannot create " + dir);
            }
            File tmp = new File(dir, file.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(payload);
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException | JSONException e) {
            auditEvent("defer.persist_failed", Map.of("error", e.getClass().getSimpleName()));
            return false;
        }
    }

    private static long clampTtl(long ttl) {
        if (ttl < MIN_TTL_MS) {
            return MIN_TTL_MS;
        }
        return Math.min(ttl, MAX_TTL_MS);
    }

    private void auditEvent(String event, Map<String, Object> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(fields);
        audit.accept(line);
    }
}
