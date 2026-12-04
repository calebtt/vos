package com.vos.actuator.comms.resend;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Durable actuator CE-storage persistence for armed {@link ResendRecord} jobs so pending resends
 * survive process death and device reboot ({@code docs/design/failed-text-resend.md} §4, §7).
 *
 * <p>Uses atomic temp-file swap to avoid torn files. Thread-safe.
 */
public final class ResendStore {
    private static final int SCHEMA_VERSION = 1;

    private final File file;
    private final Map<String, ResendRecord> records = new LinkedHashMap<>();

    public ResendStore(File file) {
        this.file = Objects.requireNonNull(file, "file");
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

    private void loadFromDisk() {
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
            if (arr == null) {
                return;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null) {
                    try {
                        ResendRecord rec = ResendRecord.fromJson(item);
                        records.put(rec.resendId(), rec);
                    } catch (IllegalArgumentException | JSONException ignored) {
                        // Drop malformed individual record rather than losing valid ones.
                    }
                }
            }
        } catch (IOException | JSONException ignored) {
            // Corrupt/unreadable file starts empty rather than crashing actuator startup.
        }
    }

    private boolean persistLocked() {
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
            File tmp = new File(parent, file.getName() + ".tmp");
            Files.write(tmp.toPath(), root.toString().getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException | JSONException e) {
            return false;
        }
    }
}
