package com.vos.actuator.comms.resend;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Durable actuator CE-storage persistence for armed {@link ResendRecord} jobs and completed VOS
 * send IDs so pending resends and late-{@code sentIntent} dedupe survive process death and device
 * reboot ({@code docs/design/failed-text-resend.md} §4, §5, §7).
 *
 * <p>Uses unique temp file + fsync + atomic move to avoid torn files. Thread-safe.
 */
public final class ResendStore {
    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_COMPLETED_SEND_IDS = 512;

    private final File file;
    private final Consumer<Map<String, Object>> audit;
    private final Map<String, ResendRecord> records = new LinkedHashMap<>();
    private final Set<String> completedVosSendIds = new LinkedHashSet<>();

    public ResendStore(File file) {
        this(file, null);
    }

    public ResendStore(File file, Consumer<Map<String, Object>> audit) {
        this.file = Objects.requireNonNull(file, "file");
        this.audit = audit;
        loadFromDisk();
    }

    public synchronized boolean put(ResendRecord record) {
        Objects.requireNonNull(record, "record");
        ResendRecord prev = records.put(record.resendId(), record);
        if (!persistLocked()) {
            if (prev == null) {
                records.remove(record.resendId());
            } else {
                records.put(record.resendId(), prev);
            }
            return false;
        }
        return true;
    }

    public synchronized ResendRecord remove(String resendId) {
        if (resendId == null) {
            return null;
        }
        ResendRecord removed = records.remove(resendId);
        if (removed != null && !persistLocked()) {
            records.put(resendId, removed);
            return null;
        }
        return removed;
    }

    public synchronized ResendRecord get(String resendId) {
        return resendId == null ? null : records.get(resendId);
    }

    public synchronized List<ResendRecord> list() {
        return Collections.unmodifiableList(new ArrayList<>(records.values()));
    }

    public synchronized int size() {
        return records.size();
    }

    /** Persists a completed VOS {@code originalSendId} so late-success dedupe survives reboot. */
    public synchronized boolean addCompletedVosSendId(String sendId) {
        if (sendId == null || sendId.isBlank()) {
            return false;
        }
        if (completedVosSendIds.contains(sendId)) {
            return true;
        }
        List<String> snapshot = new ArrayList<>(completedVosSendIds);
        completedVosSendIds.add(sendId);
        while (completedVosSendIds.size() > MAX_COMPLETED_SEND_IDS) {
            String oldest = completedVosSendIds.iterator().next();
            completedVosSendIds.remove(oldest);
        }
        if (!persistLocked()) {
            completedVosSendIds.clear();
            completedVosSendIds.addAll(snapshot);
            return false;
        }
        return true;
    }

    public synchronized boolean hasCompletedVosSendId(String sendId) {
        return sendId != null && completedVosSendIds.contains(sendId);
    }

    private void loadFromDisk() {
        sweepOrphanedTempFiles();
        if (!file.isFile()) {
            return;
        }
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return;
            }
            JSONObject root = new JSONObject(raw);
            JSONArray arr = root.optJSONArray("records");
            int dropped = 0;
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item != null) {
                        try {
                            ResendRecord rec = ResendRecord.fromJson(item);
                            records.put(rec.resendId(), rec);
                        } catch (IllegalArgumentException | JSONException ignored) {
                            dropped++;
                        }
                    }
                }
            }
            JSONArray done = root.optJSONArray("completed_vos_send_ids");
            if (done != null) {
                for (int i = 0; i < done.length(); i++) {
                    String id = done.optString(i, "");
                    if (!id.isBlank()) {
                        completedVosSendIds.add(id);
                    }
                }
            }
            if (dropped > 0) {
                auditStoreIssue("malformed_records_dropped", dropped);
            }
        } catch (IOException | JSONException e) {
            // Fail safe to empty (never sends a corrupt job), and audit the corruption.
            auditStoreIssue("store_corrupt_" + e.getClass().getSimpleName(), 0);
        }
    }

    private void sweepOrphanedTempFiles() {
        File parent = file.getParentFile();
        if (parent == null || !parent.isDirectory()) {
            return;
        }
        String prefix = file.getName() + ".";
        File[] orphans = parent.listFiles((dir, name) -> name.startsWith(prefix) && name.endsWith(".tmp"));
        if (orphans != null) {
            for (File orphan : orphans) {
                orphan.delete();
            }
        }
    }

    private void auditStoreIssue(String reason, int dropped) {
        if (audit == null) {
            return;
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "resend.store_corrupt");
        line.put("audit_class", "comms_resend");
        line.put("reason", reason);
        line.put("dropped", dropped);
        audit.accept(line);
    }

    private boolean persistLocked() {
        File tmp = null;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                return false;
            }
            JSONObject root = new JSONObject();
            root.put("version", SCHEMA_VERSION);
            JSONArray arr = new JSONArray();
            for (ResendRecord r : records.values()) {
                arr.put(r.toJson());
            }
            root.put("records", arr);
            JSONArray done = new JSONArray();
            for (String id : completedVosSendIds) {
                done.put(id);
            }
            root.put("completed_vos_send_ids", done);

            tmp = File.createTempFile(file.getName() + ".", ".tmp", parent);
            byte[] bytes = root.toString().getBytes(StandardCharsets.UTF_8);
            try (FileChannel ch = FileChannel.open(
                    tmp.toPath(),
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            try {
                Files.move(tmp.toPath(), file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
            return true;
        } catch (IOException | JSONException e) {
            return false;
        } finally {
            if (tmp != null) {
                tmp.delete();
            }
        }
    }
}
