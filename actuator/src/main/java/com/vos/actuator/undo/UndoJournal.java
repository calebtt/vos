package com.vos.actuator.undo;

import com.vos.actuator.FastTools;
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
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The compensation journal for reversible settings (M2-UNDO-01, #155; decision 35's settings
 * half). "Undo that" walks the changes of a turn, newest first, puts each previous value back,
 * and reports {@link FastTools.Status#VERIFIED} only when the platform's own readback matches
 * that previous value. A brightness level within {@link #BRIGHTNESS_TOLERANCE} still matches.
 * A read the platform cannot make is {@link FastTools.Status#UNVERIFIED}. A refusal, a mismatch,
 * an empty or expired journal, or an audit that cannot be written is {@link FastTools.Status#FAILED}.
 *
 * <p>The previous value is whatever the caller captured <em>before</em> it mutated the device and
 * then passed to {@link #record}. The journal does not read the device at record time: by then the
 * previous value is already gone.
 *
 * <p>Fail closed ({@link FastTools.AuditGate}, #340). {@link #record} stores nothing, and every
 * undo touches nothing, while the audit cannot take a line. The same applies when this journal's
 * own file cannot be written: the in-memory stack is left as it was, so a change that was not
 * undone is never dropped. The file is replaced by a temp file in the same directory, fsynced,
 * then moved with {@link StandardCopyOption#ATOMIC_MOVE}, so a crash cannot leave a torn journal
 * in place of the previous good one.
 *
 * <p>At most {@link #MAX_ENTRIES} changes are kept. A new one past that drops the oldest. A change
 * older than the TTL (default {@link #DEFAULT_TTL_MS}, fifteen minutes) is no longer undoable and
 * is dropped on the next record or undo, without being restored. Undo of one turn stops at a newer
 * change from another turn, so an older previous value is not written over a later change.
 *
 * <p>Every public method is synchronized on this journal. The platform is called under that lock
 * and must not call back into the journal.
 */
public final class UndoJournal {
    /** Schema of the on-disk stack. A file with any other schema is refused and left untouched. */
    public static final String SCHEMA = "vos.undo_journal/0";

    /** The stack holds this many changes. The oldest is dropped to make room. */
    public static final int MAX_ENTRIES = 32;

    /** How long a recorded change stays undoable when the caller does not pass a TTL. */
    public static final long DEFAULT_TTL_MS = 15L * 60 * 1000;

    /**
     * A brightness readback this far from the previous level, either way, still is that level.
     * The platform quantizes. Auto-brightness itself must match exactly.
     */
    public static final int BRIGHTNESS_TOLERANCE = 2;

    public static final String RECORDED = "undo.recorded";
    public static final String VERIFIED = "undo.verified";
    public static final String UNVERIFIED = "undo.unverified";
    public static final String FAILED = "undo.failed";
    /** The audit gate refused the act. The device was not touched. */
    public static final String REFUSED = "undo.refused";

    /** Same sentence as {@code FastTools}' audit refusal (#340). The field there is package-private. */
    public static final String AUDIT_REFUSED = "refused: the audit log cannot be written, so VOS does not act";
    public static final String NOTHING_TO_UNDO = "nothing to undo";
    public static final String EXPIRED = "expired";
    public static final String PHONE_REFUSED = "the phone refused the change";
    public static final String MISMATCH = "readback mismatch";
    public static final String READBACK_UNAVAILABLE = "readback unavailable";
    public static final String NOT_SAVED = "journal not saved";
    public static final String UNREADABLE = "journal unreadable";
    public static final String BAD_TURN = "bad turn id";
    public static final String BAD_COUNT = "bad count";
    public static final String NEWER_CHANGE = "a newer change is still on the journal";
    public static final String PLATFORM_ERROR = "platform error";
    /** What a verified undo says, as {@code FastTools} says of a volume it read back. */
    public static final String READ_BACK = "read back";
    /** A record was stored. Not a device readback: record does not touch the platform. */
    public static final String STORED = "recorded";

    private static final Pattern TURN_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final FastTools.AuditGate audit;
    private final Consumer<Map<String, Object>> lines;
    private final LongSupplier clock;
    private final long ttlMs;
    private final File file;
    /** Oldest first. The newest is what {@link #undoLast} restores. */
    private final List<Entry> stack = new ArrayList<>();
    /** A file we could not parse. Nothing is written over it, and nothing is undone from it. */
    private boolean broken;

    /** In memory only, kept for {@link #DEFAULT_TTL_MS}. */
    public UndoJournal(FastTools.AuditGate audit, Consumer<Map<String, Object>> lines, LongSupplier clock) {
        this(audit, lines, clock, DEFAULT_TTL_MS, null);
    }

    /** In memory only, kept for {@code ttlMs}. */
    public UndoJournal(FastTools.AuditGate audit, Consumer<Map<String, Object>> lines, LongSupplier clock, long ttlMs) {
        this(audit, lines, clock, ttlMs, null);
    }

    /**
     * Loads {@code file} and writes it back on every accepted record and every committed undo.
     * {@code file} is the actuator's CE copy (credential-encrypted storage). A missing file is an
     * empty journal. A file that is not this schema, or is not valid JSON of it, is
     * {@link #UNREADABLE}: it is not overwritten, and record and undo fail closed.
     */
    public UndoJournal(FastTools.AuditGate audit, Consumer<Map<String, Object>> lines, LongSupplier clock, File file) {
        this(audit, lines, clock, DEFAULT_TTL_MS, file);
    }

    /** As {@link #UndoJournal(FastTools.AuditGate, Consumer, LongSupplier, File)}, with an explicit TTL. */
    public UndoJournal(FastTools.AuditGate audit, Consumer<Map<String, Object>> lines, LongSupplier clock, long ttlMs,
            File file) {
        this.audit = Objects.requireNonNull(audit, "audit");
        this.lines = Objects.requireNonNull(lines, "lines");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (ttlMs <= 0) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        this.ttlMs = ttlMs;
        this.file = file;
        load();
    }

    /** How many changes are still on the stack. Expired ones stay until the next record or undo sweeps them. */
    public synchronized int size() {
        return stack.size();
    }

    /**
     * Records {@code change} against {@code turnId}. {@code change}'s previous value must have been
     * read before the caller mutated the device. Returns VERIFIED when the entry is on the stack
     * and, if this journal has a file, that file has been replaced with the new stack. FAILED
     * otherwise, and the stack is unchanged. The status is VERIFIED for "stored", with detail
     * {@link #STORED}; it is not a device readback.
     */
    public synchronized Outcome record(String turnId, ReversibleSetting change) {
        Outcome blocked = blocked(turnId);
        if (blocked != null) {
            return blocked;
        }
        if (change == null) {
            return fail(turnId, null, null, "no change");
        }
        String swept = sweep(turnId);
        if (swept != null) {
            return fail(turnId, null, null, swept);
        }
        Entry entry = new Entry(turnId, clock.getAsLong(), change);
        List<Entry> next = new ArrayList<>(stack);
        if (next.size() == MAX_ENTRIES) {
            next.remove(0);
        }
        next.add(entry);
        if (!commit(next)) {
            return fail(turnId, null, change, NOT_SAVED);
        }
        Map<String, Object> line = base(RECORDED, turnId, change);
        line.put("depth", stack.size());
        lines.accept(line);
        return new Outcome(FastTools.Status.VERIFIED, STORED, turnId, change);
    }

    /**
     * Restores the newest change that is still inside the TTL. VERIFIED only when the readback
     * matches the previous value (brightness level within {@link #BRIGHTNESS_TOLERANCE}). The entry
     * leaves the stack only when that undo is VERIFIED and the stack was saved. UNVERIFIED keeps
     * the entry: the restore was issued but not confirmed, so it is not lost. A batch stops there
     * rather than restoring an older change underneath an unconfirmed one.
     */
    public synchronized Outcome undoLast(String turnId, SettingsPlatform platform) {
        Outcome blocked = blocked(turnId);
        if (blocked != null) {
            return blocked;
        }
        boolean had = !stack.isEmpty();
        String swept = sweep(turnId);
        if (swept != null) {
            return fail(turnId, null, null, swept);
        }
        if (stack.isEmpty()) {
            return had ? expiredOutcome() : fail(turnId, null, null, NOTHING_TO_UNDO);
        }
        return undoTop(turnId, Objects.requireNonNull(platform, "platform"));
    }

    /**
     * Restores every still-live change {@code targetTurnId} recorded, newest first, stopping before
     * a newer change from any other turn and stopping at the first undo that is not VERIFIED.
     * Each item is verified on its own. An empty result list is not used: a request that undoes
     * nothing returns one FAILED outcome.
     */
    public synchronized List<Outcome> undoTurn(String turnId, String targetTurnId, SettingsPlatform platform) {
        Outcome blocked = blocked(turnId);
        if (blocked != null) {
            return List.of(blocked);
        }
        if (!validTurn(targetTurnId)) {
            return List.of(fail(turnId, null, null, BAD_TURN));
        }
        boolean had = !stack.isEmpty();
        String swept = sweep(turnId);
        if (swept != null) {
            return List.of(fail(turnId, null, null, swept));
        }
        if (stack.isEmpty()) {
            return List.of(had ? expiredOutcome() : fail(turnId, null, null, NOTHING_TO_UNDO));
        }
        if (!stack.get(stack.size() - 1).turnId.equals(targetTurnId)) {
            return List.of(fail(turnId, null, null, NEWER_CHANGE));
        }
        Objects.requireNonNull(platform, "platform");
        List<Outcome> out = new ArrayList<>();
        while (!stack.isEmpty() && stack.get(stack.size() - 1).turnId.equals(targetTurnId)) {
            Outcome one = undoTop(turnId, platform);
            out.add(one);
            if (one.status != FastTools.Status.VERIFIED) {
                break;
            }
        }
        return List.copyOf(out);
    }

    /**
     * Restores the newest {@code count} still-live changes, whatever turn recorded them, newest
     * first. Stops at the first undo that is not VERIFIED. {@code count} less than 1 fails closed
     * and touches nothing.
     */
    public synchronized List<Outcome> undoCount(String turnId, int count, SettingsPlatform platform) {
        Outcome blocked = blocked(turnId);
        if (blocked != null) {
            return List.of(blocked);
        }
        if (count < 1) {
            return List.of(fail(turnId, null, null, BAD_COUNT));
        }
        boolean had = !stack.isEmpty();
        String swept = sweep(turnId);
        if (swept != null) {
            return List.of(fail(turnId, null, null, swept));
        }
        if (stack.isEmpty()) {
            return List.of(had ? expiredOutcome() : fail(turnId, null, null, NOTHING_TO_UNDO));
        }
        Objects.requireNonNull(platform, "platform");
        List<Outcome> out = new ArrayList<>();
        int left = count;
        while (left > 0 && !stack.isEmpty()) {
            Outcome one = undoTop(turnId, platform);
            out.add(one);
            if (one.status != FastTools.Status.VERIFIED) {
                break;
            }
            left--;
        }
        return List.copyOf(out);
    }

    /**
     * One undo of the current top. The caller has already checked the gate, the file and the TTL.
     * The gate is checked again here so a batch stops if the audit breaks between items.
     */
    private Outcome undoTop(String turnId, SettingsPlatform platform) {
        if (!audit.writable()) {
            return refuse(turnId);
        }
        Entry entry = stack.get(stack.size() - 1);
        try {
            restore(platform, entry.change);
        } catch (SecurityException e) {
            return fail(turnId, entry.turnId, entry.change, PHONE_REFUSED);
        } catch (RuntimeException e) {
            return fail(turnId, entry.turnId, entry.change, PLATFORM_ERROR);
        }
        Readback read;
        try {
            read = readBack(platform, entry.change);
        } catch (SettingsPlatform.UnobservableException e) {
            // Issued, not confirmed. Keep the entry so a later undo can read it back.
            return verdict(turnId, entry, FastTools.Status.UNVERIFIED, READBACK_UNAVAILABLE, null);
        } catch (SecurityException e) {
            return fail(turnId, entry.turnId, entry.change, PHONE_REFUSED);
        } catch (RuntimeException e) {
            return fail(turnId, entry.turnId, entry.change, PLATFORM_ERROR);
        }
        if (!matches(entry.change, read)) {
            return fail(turnId, entry.turnId, entry.change, MISMATCH);
        }
        return commitUndo(turnId, entry, read);
    }

    /**
     * Drops expired entries and saves the stack. Returns a failure reason, or null. On a failed
     * save the stack is unchanged, expired entries included, so they are not lost and not restored.
     * Each entry actually dropped gets an {@link #FAILED} line; restoring it is no longer offered.
     */
    private String sweep(String turnId) {
        long now = clock.getAsLong();
        List<Entry> live = new ArrayList<>();
        List<Entry> dead = new ArrayList<>();
        for (Entry e : stack) {
            if (expired(e, now)) {
                dead.add(e);
            } else {
                live.add(e);
            }
        }
        if (dead.isEmpty()) {
            return null;
        }
        if (!commit(live)) {
            return NOT_SAVED;
        }
        for (Entry e : dead) {
            Map<String, Object> line = base(FAILED, turnId, e.change);
            line.put("status", FastTools.Status.FAILED.name());
            line.put("detail", EXPIRED);
            line.put("recordedTurnId", e.turnId);
            lines.accept(line);
        }
        return null;
    }

    private boolean expired(Entry e, long now) {
        // A deadline that does not fit in a long never expires; dropping it would lose the undo.
        if (e.ts > Long.MAX_VALUE - ttlMs) {
            return false;
        }
        return now >= e.ts + ttlMs;
    }

    /** Writes {@code next} and, only then, installs it as the stack. False leaves the stack as it was. */
    private boolean commit(List<Entry> next) {
        try {
            write(next);
        } catch (IOException e) {
            return false;
        }
        stack.clear();
        stack.addAll(next);
        return true;
    }

    /** Pops the top only after the readback matched and the remaining stack is durable. */
    private Outcome commitUndo(String turnId, Entry entry, Readback read) {
        List<Entry> next = new ArrayList<>(stack);
        next.remove(next.size() - 1);
        if (!commit(next)) {
            return fail(turnId, entry.turnId, entry.change, NOT_SAVED);
        }
        return verdict(turnId, entry, FastTools.Status.VERIFIED, READ_BACK, read);
    }

    private Outcome verdict(String turnId, Entry entry, FastTools.Status status, String detail, Readback read) {
        String event = status == FastTools.Status.VERIFIED ? VERIFIED : UNVERIFIED;
        Map<String, Object> line = base(event, turnId, entry.change);
        line.put("status", status.name());
        line.put("detail", detail);
        line.put("recordedTurnId", entry.turnId);
        if (read != null) {
            read.put(line);
        }
        lines.accept(line);
        return new Outcome(status, detail, entry.turnId, entry.change);
    }

    /** Sweep already wrote one expired line per dropped entry. */
    private static Outcome expiredOutcome() {
        return new Outcome(FastTools.Status.FAILED, EXPIRED, null, null);
    }

    private static void restore(SettingsPlatform platform, ReversibleSetting change) {
        switch (change.kind()) {
            case VOLUME:
                platform.setStreamVolume(change.stream(), change.previousIndex());
                break;
            case DND:
                platform.setInterruptionFilter(change.previousFilter());
                break;
            default:
                restoreBrightness(platform, change);
                break;
        }
    }

    /**
     * Manual mode has to be on before a level write, or the platform can ignore the level. Auto
     * mode is turned on last, after the manual level that sits under it, so the mode is the last
     * word.
     */
    private static void restoreBrightness(SettingsPlatform platform, ReversibleSetting change) {
        if (change.previousAuto()) {
            platform.setBrightness(change.previousLevel());
            platform.setAutoBrightness(true);
        } else {
            platform.setAutoBrightness(false);
            platform.setBrightness(change.previousLevel());
        }
    }

    private static Readback readBack(SettingsPlatform platform, ReversibleSetting change) {
        switch (change.kind()) {
            case VOLUME:
                return Readback.index(platform.getStreamVolume(change.stream()));
            case DND:
                return Readback.filter(platform.getInterruptionFilter());
            default:
                boolean auto = platform.isAutoBrightness();
                int level = platform.getBrightness();
                return Readback.brightness(auto, level);
        }
    }

    private static boolean matches(ReversibleSetting change, Readback read) {
        switch (change.kind()) {
            case VOLUME:
                return read.index == change.previousIndex();
            case DND:
                return read.filter == change.previousFilter();
            default:
                return read.auto == change.previousAuto()
                        && Math.abs((long) read.level - change.previousLevel()) <= BRIGHTNESS_TOLERANCE;
        }
    }

    /** Argument and gate checks shared by record and undo. Nothing here touches the device. */
    private Outcome blocked(String turnId) {
        if (!validTurn(turnId)) {
            return fail(clip(turnId), null, null, BAD_TURN);
        }
        if (!audit.writable()) {
            return refuse(turnId);
        }
        if (broken) {
            return fail(turnId, null, null, UNREADABLE);
        }
        return null;
    }

    private Outcome refuse(String turnId) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", REFUSED);
        line.put("turnId", turnId);
        line.put("status", FastTools.Status.FAILED.name());
        line.put("detail", AUDIT_REFUSED);
        lines.accept(line);
        return new Outcome(FastTools.Status.FAILED, AUDIT_REFUSED, null, null);
    }

    private Outcome fail(String turnId, String recordedTurnId, ReversibleSetting change, String detail) {
        Map<String, Object> line = base(FAILED, turnId, change);
        line.put("status", FastTools.Status.FAILED.name());
        line.put("detail", detail);
        if (recordedTurnId != null) {
            line.put("recordedTurnId", recordedTurnId);
        }
        lines.accept(line);
        return new Outcome(FastTools.Status.FAILED, detail, recordedTurnId, change);
    }

    private static Map<String, Object> base(String event, String turnId, ReversibleSetting change) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.put("turnId", turnId);
        if (change != null) {
            line.put("kind", change.kind().name());
            switch (change.kind()) {
                case VOLUME:
                    line.put("stream", change.stream());
                    line.put("previousIndex", change.previousIndex());
                    line.put("appliedIndex", change.appliedIndex());
                    break;
                case DND:
                    line.put("previousFilter", change.previousFilter());
                    line.put("appliedFilter", change.appliedFilter());
                    break;
                default:
                    line.put("previousAuto", change.previousAuto());
                    line.put("previousLevel", change.previousLevel());
                    line.put("appliedAuto", change.appliedAuto());
                    line.put("appliedLevel", change.appliedLevel());
                    break;
            }
        }
        return line;
    }

    private static boolean validTurn(String turnId) {
        return turnId != null && TURN_ID.matcher(turnId).matches();
    }

    private static String clip(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > 64 ? s.substring(0, 64) : s;
    }

    private void load() {
        if (file == null || !file.exists()) {
            return;
        }
        if (!file.isFile()) {
            broken = true;
            noteUnreadable();
            return;
        }
        try {
            stack.addAll(decode(Files.readAllBytes(file.toPath())));
        } catch (IOException | IllegalArgumentException e) {
            stack.clear();
            broken = true;
            noteUnreadable();
        }
    }

    private void noteUnreadable() {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", FAILED);
        line.put("status", FastTools.Status.FAILED.name());
        line.put("detail", UNREADABLE);
        lines.accept(line);
    }

    private void write(List<Entry> next) throws IOException {
        if (file == null) {
            return;
        }
        if (broken) {
            throw new IOException(UNREADABLE);
        }
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir);
        }
        File tmp = new File(dir == null ? new File(".") : dir, file.getName() + ".tmp");
        // fsync before the rename. A power loss after the rename but before the bytes are durable
        // would leave a torn journal, and a torn journal is refused whole, which would drop every
        // change still waiting to be undone.
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(encode(next));
            out.getFD().sync();
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
    }

    private static byte[] encode(List<Entry> entries) {
        JSONArray arr = new JSONArray();
        for (Entry e : entries) {
            arr.put(e.toJson());
        }
        JSONObject root = new JSONObject();
        try {
            root.put("schema", SCHEMA);
            root.put("entries", arr);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return root.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static List<Entry> decode(byte[] raw) throws IOException {
        try {
            JSONObject root = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            if (!SCHEMA.equals(strictString(root, "schema"))) {
                throw new IOException("schema");
            }
            Object entries = root.get("entries");
            if (!(entries instanceof JSONArray)) {
                throw new IOException("entries");
            }
            JSONArray arr = (JSONArray) entries;
            if (arr.length() > MAX_ENTRIES) {
                throw new IOException("too many");
            }
            List<Entry> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                Object one = arr.get(i);
                if (!(one instanceof JSONObject)) {
                    throw new IOException("entry");
                }
                out.add(Entry.fromJson((JSONObject) one));
            }
            return out;
        } catch (JSONException e) {
            throw new IOException("malformed");
        }
    }

    private static String strictString(JSONObject o, String key) throws JSONException {
        Object v = o.get(key);
        if (!(v instanceof String)) {
            throw new JSONException(key);
        }
        return (String) v;
    }

    private static int strictInt(JSONObject o, String key) throws JSONException {
        Object v = o.get(key);
        if (!(v instanceof Integer) && !(v instanceof Long)) {
            throw new JSONException(key);
        }
        long n = ((Number) v).longValue();
        if (n < Integer.MIN_VALUE || n > Integer.MAX_VALUE) {
            throw new JSONException(key);
        }
        return (int) n;
    }

    private static long strictLong(JSONObject o, String key) throws JSONException {
        Object v = o.get(key);
        if (!(v instanceof Integer) && !(v instanceof Long)) {
            throw new JSONException(key);
        }
        return ((Number) v).longValue();
    }

    private static boolean strictBool(JSONObject o, String key) throws JSONException {
        Object v = o.get(key);
        if (!(v instanceof Boolean)) {
            throw new JSONException(key);
        }
        return (Boolean) v;
    }

    /** One stack row: who changed it, when, and the before/after the caller captured. */
    private static final class Entry {
        final String turnId;
        final long ts;
        final ReversibleSetting change;

        Entry(String turnId, long ts, ReversibleSetting change) {
            this.turnId = turnId;
            this.ts = ts;
            this.change = change;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("turnId", turnId);
                o.put("ts", ts);
                o.put("kind", change.kind().name());
                switch (change.kind()) {
                    case VOLUME:
                        o.put("stream", change.stream());
                        o.put("previousIndex", change.previousIndex());
                        o.put("appliedIndex", change.appliedIndex());
                        break;
                    case DND:
                        o.put("previousFilter", change.previousFilter());
                        o.put("appliedFilter", change.appliedFilter());
                        break;
                    default:
                        o.put("previousAuto", change.previousAuto());
                        o.put("previousLevel", change.previousLevel());
                        o.put("appliedAuto", change.appliedAuto());
                        o.put("appliedLevel", change.appliedLevel());
                        break;
                }
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
            return o;
        }

        static Entry fromJson(JSONObject o) throws JSONException {
            String turnId = strictString(o, "turnId");
            if (!validTurn(turnId)) {
                throw new JSONException("turnId");
            }
            long ts = strictLong(o, "ts");
            String kind = strictString(o, "kind");
            ReversibleSetting change;
            try {
                if ("VOLUME".equals(kind)) {
                    change = ReversibleSetting.volume(strictInt(o, "stream"), strictInt(o, "previousIndex"),
                            strictInt(o, "appliedIndex"));
                } else if ("DND".equals(kind)) {
                    change = ReversibleSetting.dnd(strictInt(o, "previousFilter"), strictInt(o, "appliedFilter"));
                } else if ("BRIGHTNESS".equals(kind)) {
                    change = ReversibleSetting.brightness(strictBool(o, "previousAuto"), strictInt(o, "previousLevel"),
                            strictBool(o, "appliedAuto"), strictInt(o, "appliedLevel"));
                } else {
                    throw new JSONException("kind");
                }
            } catch (IllegalArgumentException e) {
                throw new JSONException(kind);
            }
            return new Entry(turnId, ts, change);
        }
    }

    /** The ints and flags a successful readback returned. Absent fields are unused by that kind. */
    private static final class Readback {
        final int index;
        final int filter;
        final boolean auto;
        final int level;
        final ReversibleSetting.Kind kind;

        private Readback(ReversibleSetting.Kind kind, int index, int filter, boolean auto, int level) {
            this.kind = kind;
            this.index = index;
            this.filter = filter;
            this.auto = auto;
            this.level = level;
        }

        static Readback index(int index) {
            return new Readback(ReversibleSetting.Kind.VOLUME, index, 0, false, 0);
        }

        static Readback filter(int filter) {
            return new Readback(ReversibleSetting.Kind.DND, 0, filter, false, 0);
        }

        static Readback brightness(boolean auto, int level) {
            return new Readback(ReversibleSetting.Kind.BRIGHTNESS, 0, 0, auto, level);
        }

        void put(Map<String, Object> line) {
            switch (kind) {
                case VOLUME:
                    line.put("readbackIndex", index);
                    break;
                case DND:
                    line.put("readbackFilter", filter);
                    break;
                default:
                    line.put("readbackAuto", auto);
                    line.put("readbackLevel", level);
                    break;
            }
        }
    }

    /** One record or undo. {@code recordedTurnId} is the turn that made the change, or null. */
    public static final class Outcome {
        public final FastTools.Status status;
        public final String detail;
        public final String recordedTurnId;
        public final ReversibleSetting change;

        Outcome(FastTools.Status status, String detail, String recordedTurnId, ReversibleSetting change) {
            this.status = status;
            this.detail = detail;
            this.recordedTurnId = recordedTurnId;
            this.change = change;
        }

        @Override
        public String toString() {
            return status + " " + detail + (change == null ? "" : " " + change);
        }
    }
}
