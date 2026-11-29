package com.vos.actuator.timer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The durable copy of the scheduler's entries, one JSON file in device-protected (DE) storage so owner
 * alarms re-arm at boot before the first unlock. Written like {@code OwnerSettings}: a temp file, fsync,
 * then an atomic rename. The file carries a SHA-256 over its entries and boot marker so a torn or edited file is noticed;
 * this is an integrity check, not a signature (the file is app-private; the audit chain is the record).
 * Not thread-safe: {@link TimerScheduler} calls it under its lock.
 */
final class TimerStore {
    static final int VERSION = 1;

    /** What {@link #load} found. {@code entries} is empty unless {@code status} is OK. */
    static final class Loaded {
        enum Status { OK, MISSING, UNREADABLE, CHECKSUM, WRONG_VERSION }

        final Status status;
        final List<JSONObject> entries;
        final String error;
        /** The boot the scheduler last handled (wall ms), 0 if none. */
        final long bootWallMs;

        Loaded(Status status, List<JSONObject> entries, String error, long bootWallMs) {
            this.status = status;
            this.entries = entries;
            this.error = error;
            this.bootWallMs = bootWallMs;
        }
    }

    private final File file;

    TimerStore(File file) {
        this.file = file;
    }

    File file() {
        return file;
    }

    /** Reads the file. Never throws; a bad file is reported and moved aside by {@link #quarantine}. */
    Loaded load() {
        if (!file.isFile()) {
            return new Loaded(Loaded.Status.MISSING, Collections.emptyList(), null, 0);
        }
        try {
            JSONObject root = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            if (root.optInt("v", -1) != VERSION) {
                return new Loaded(Loaded.Status.WRONG_VERSION, Collections.emptyList(), null, 0);
            }
            JSONArray arr = root.getJSONArray("entries");
            long boot = root.getLong("boot");
            if (!sha256(signed(arr, boot)).equals(root.optString("sha256", ""))) {
                return new Loaded(Loaded.Status.CHECKSUM, Collections.emptyList(), null, 0);
            }
            List<JSONObject> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                out.add(o == null ? new JSONObject() : o); // a non-object fails TimerEntry.fromJson and is dropped
            }
            return new Loaded(Loaded.Status.OK, out, null, boot);
        } catch (IOException | JSONException e) {
            return new Loaded(Loaded.Status.UNREADABLE, Collections.emptyList(), e.getClass().getSimpleName(), 0);
        }
    }

    /** Moves a bad file to {@code <name>.bad} (replacing an older one) so the next write keeps the evidence. */
    boolean quarantine() {
        try {
            Files.move(file.toPath(), new File(file.getParentFile(), file.getName() + ".bad").toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Replaces the file with {@code entries} and the boot marker: temp file, fsync, atomic rename. */
    void save(List<TimerEntry> entries, long bootWallMs) throws IOException {
        JSONArray arr = new JSONArray();
        String body;
        try {
            for (TimerEntry e : entries) {
                arr.put(e.toJson());
            }
            JSONObject root = new JSONObject();
            root.put("v", VERSION);
            root.put("entries", arr);
            root.put("boot", bootWallMs);
            root.put("sha256", sha256(signed(arr, bootWallMs)));
            body = root.toString();
        } catch (JSONException e) {
            throw new IOException("encode", e);
        }
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir);
        }
        File tmp = new File(dir, file.getName() + ".tmp");
        // fsync before the rename: a torn file after a power loss would drop every owner alarm.
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** The text the checksum covers: the entries as written and the boot marker. */
    static String signed(JSONArray entries, long bootWallMs) {
        return entries.toString() + "|" + bootWallMs;
    }

    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder(d.length * 2);
            for (byte x : d) {
                b.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
            }
            return b.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // SHA-256 is mandatory on every Java and Android runtime
        }
    }
}
