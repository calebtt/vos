package com.vos.actuator.memory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * OwnerMemory (decision 36, §3.11, M2-MEM-01): what VOS remembers about the owner, kept by the
 * actuator in its CE storage, never by the networked session (threat A5).
 *
 * <p><b>Writes.</b> Only owner turns write it. {@link #ownerWrite} accepts a fact only when the
 * audit can take the line, memory is on (P16), the turn is not off the record, the text did not
 * come from secure pixels, the origin is {@link Origin#OWNER_TURN} and the turn id is an owner turn
 * the actuator issued and still has open, and the owner either asked ("remember…") or accepted the
 * agent's proposal. Notifications, screen text, app-agent and VTB goals, {@code schedule:} tasks and
 * AppMemory tips are refused and audited, as are blank, oversized and high-risk facts
 * ({@link HighRiskCheck}, decision 32). Every stored fact is read back ({@link WriteResult#readBack}
 * in the house voice, {@link WriteResult#textCard} in Quiet) so the owner hears what was kept.
 *
 * <p><b>Use.</b> {@link #ownerLookup} is the Conductor's {@code memory.owner_lookup}: an on-device
 * keyword match released per open owner turn, capped at {@value #LOOKUP_TOKEN_CAP} tokens counted
 * as UTF-8 bytes over {@value #BYTES_PER_TOKEN}, and audited with the count and turn only.
 *
 * <p><b>Owner control.</b> {@link #listAll} ("what do you remember about me?", Settings),
 * {@link #edit}, {@link #forget}, {@link #forgetLast} ("forget that") and {@link #forgetAll}
 * ("forget everything"), each audited. Deleting never waits on the audit gate: the owner can always
 * take a fact back, and the line is written when the audit can take it.
 *
 * <p><b>Storage.</b> One file, written whole: JSON with a SHA-256 over the items, sealed by a
 * {@link Sealer} (AES-GCM under the Android Keystore on the device), written to a temp file, fsynced,
 * then renamed with {@code ATOMIC_MOVE}. A file that cannot be opened, parsed or verified is never
 * guessed at: the store fails closed (lookups release nothing, writes are refused) and the file is
 * left as it is until the owner says "forget everything".
 *
 * <p>Audit lines never carry fact or query text: ids, turn ids, origins, counts and byte sizes only.
 */
public final class OwnerMemory {
    /** At most this many tokens of facts are released per lookup (§3.11). */
    public static final int LOOKUP_TOKEN_CAP = 150;
    /** Tokens are counted as UTF-8 bytes over this, rounded up (a conservative ~4 bytes per token). */
    public static final int BYTES_PER_TOKEN = 4;
    /** The byte budget of one lookup. */
    public static final int LOOKUP_BYTE_CAP = LOOKUP_TOKEN_CAP * BYTES_PER_TOKEN;
    /** One fact's UTF-8 size limit, under the lookup cap so any stored fact can be released. */
    public static final int MAX_FACT_BYTES = 400;
    /** The store's item limit; past it a write is refused until the owner deletes something. */
    public static final int MAX_ITEMS = 500;

    static final int FORMAT = 1;

    /** Where a write request came from. Only {@link #OWNER_TURN} can write. */
    public enum Origin { OWNER_TURN, NOTIFICATION, SCREEN_TEXT, APP_AGENT, VTB_GOAL, SCHEDULE, APP_MEMORY, SESSION }

    /** Why a write or edit was refused. */
    public enum Refusal {
        AUDIT_UNAVAILABLE, DISABLED, OFF_THE_RECORD, SECURE_PIXELS, NOT_OWNER_ORIGIN, TURN_NOT_OPEN,
        NOT_ACCEPTED, BLANK, TOO_LONG, HIGH_RISK, STORE_UNREADABLE, FULL, NO_SUCH_ITEM, NOT_SAVED
    }

    /** Whether the audit can take a line now (#340); a write is refused when it cannot. */
    public interface AuditGate {
        boolean writable();

        AuditGate OPEN = () -> true;
    }

    /** Which owner turns the actuator issued and still has open (decision 21). */
    public interface OwnerTurns {
        boolean isOpen(String turnId);
    }

    /** What a write or an edit did, with the text the owner hears or sees either way. */
    public static final class WriteResult {
        public final boolean stored;
        public final Refusal refusal;
        public final MemoryItem item;
        /** The house-voice line: the stored text read back, or why nothing was kept. */
        public final String readBack;
        /** The Quiet-mode text card with the same content. */
        public final String textCard;

        private WriteResult(boolean stored, Refusal refusal, MemoryItem item, String readBack, String textCard) {
            this.stored = stored;
            this.refusal = refusal;
            this.item = item;
            this.readBack = readBack;
            this.textCard = textCard;
        }

        static WriteResult stored(MemoryItem item, boolean edited) {
            String voice = (edited ? "Okay, I changed it to: " : "Okay, I'll remember: ") + item.fact()
                    + ". Say \"forget that\" to remove it.";
            String card = (edited ? "Memory changed: " : "Remembered: ") + item.fact();
            return new WriteResult(true, null, item, voice, card);
        }

        static WriteResult refused(Refusal why) {
            String text = refusalText(why);
            return new WriteResult(false, why, null, text, text);
        }
    }

    private final File file;
    private final Sealer sealer;
    private final Consumer<Map<String, Object>> audit;
    private final AuditGate gate;
    private final OwnerTurns turns;
    private final BooleanSupplier enabled;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();
    /** Items by id in write order; the last entry is the newest write. */
    private final LinkedHashMap<String, MemoryItem> items = new LinkedHashMap<>();
    private boolean broken;
    private String lastWrittenId;

    /**
     * Loads {@code file}. A missing file is an empty store; an unreadable, unsealable, malformed or
     * tampered one leaves the store failed closed (audited) until {@link #forgetAll}.
     */
    public OwnerMemory(File file, Sealer sealer, Consumer<Map<String, Object>> audit, AuditGate gate,
            OwnerTurns turns, BooleanSupplier enabled, LongSupplier clock) {
        this.file = file;
        this.sealer = sealer;
        this.audit = audit;
        this.gate = gate;
        this.turns = turns;
        this.enabled = enabled;
        this.clock = clock;
        if (file.exists()) {
            try {
                load();
            } catch (IOException | JSONException | RuntimeException e) {
                items.clear();
                broken = true;
                Map<String, Object> line = line("memory.unreadable");
                line.put("error", e.getClass().getSimpleName());
                audit.accept(line);
            }
        }
    }

    /** Whether the stored file failed to load or verify; nothing is released or written while so. */
    public synchronized boolean failedClosed() {
        return broken;
    }

    /**
     * {@code memory.owner_write}: stores {@code fact} for the owner turn {@code turnId}. See the class
     * comment for every refusal; each refusal and each write is one audit line.
     *
     * @param explicitOwnerAsk the owner said "remember…" in this turn
     * @param ownerAcceptedProposal the agent proposed this fact and the owner accepted it
     */
    public synchronized WriteResult ownerWrite(String fact, String turnId, Origin origin, boolean offTheRecord,
            boolean derivedFromSecurePixels, boolean explicitOwnerAsk, boolean ownerAcceptedProposal) {
        Refusal why = writeRefusal(turnId, origin, offTheRecord, derivedFromSecurePixels,
                explicitOwnerAsk, ownerAcceptedProposal);
        String clean = why == null ? clean(fact) : null;
        if (why == null) {
            why = factRefusal(clean);
        }
        if (why == null && items.size() >= MAX_ITEMS) {
            why = Refusal.FULL;
        }
        if (why != null) {
            return refuse("memory.write_refused", why, turnId, origin, fact);
        }
        long now = clock.getAsLong();
        MemoryItem item = new MemoryItem(newId(), clean, turnId, now, now);
        LinkedHashMap<String, MemoryItem> next = new LinkedHashMap<>(items);
        next.put(item.id(), item);
        if (!persist(next)) {
            return refuse("memory.write_refused", Refusal.NOT_SAVED, turnId, origin, fact);
        }
        items.put(item.id(), item);
        lastWrittenId = item.id();
        Map<String, Object> line = line("memory.written");
        line.put("id", item.id());
        line.put("turnId", clip(turnId));
        line.put("how", explicitOwnerAsk ? "owner_ask" : "accepted_proposal");
        line.put("bytes", utf8(clean));
        audit.accept(line);
        return WriteResult.stored(item, false);
    }

    /**
     * {@code memory.owner_lookup}: the facts sharing a keyword with {@code query}, best match first,
     * at most {@link #LOOKUP_BYTE_CAP} UTF-8 bytes in all. Empty when memory is off, the store failed
     * closed, the audit cannot take the line, or {@code turnId} is not an open owner turn. Each
     * released fact's {@code lastUsedMs} is updated.
     */
    public synchronized List<String> ownerLookup(String query, String turnId) {
        String refused = null;
        if (!gate.writable()) {
            refused = "audit_unavailable";
        } else if (!enabled.getAsBoolean()) {
            refused = "disabled";
        } else if (broken) {
            refused = "store_unreadable";
        } else if (!isOpenOwnerTurn(turnId)) {
            refused = "turn_not_open";
        }
        if (refused != null) {
            Map<String, Object> line = line("memory.lookup_refused");
            line.put("turnId", clip(turnId));
            line.put("reason", refused);
            audit.accept(line);
            return List.of();
        }
        Set<String> keys = keywords(query);
        List<MemoryItem> hits = new ArrayList<>();
        Map<String, Integer> score = new LinkedHashMap<>();
        for (MemoryItem it : items.values()) {
            int s = matches(keys, keywords(it.fact()));
            if (s > 0) {
                hits.add(it);
                score.put(it.id(), s);
            }
        }
        hits.sort(Comparator.<MemoryItem>comparingInt(it -> -score.get(it.id()))
                .thenComparing(Comparator.comparingLong(MemoryItem::lastUsedMs).reversed()));
        List<String> out = new ArrayList<>();
        List<String> usedIds = new ArrayList<>();
        int bytes = 0;
        for (MemoryItem it : hits) {
            int b = utf8(it.fact());
            if (bytes + b > LOOKUP_BYTE_CAP) {
                continue; // a smaller, lower-ranked fact may still fit
            }
            bytes += b;
            out.add(it.fact());
            usedIds.add(it.id());
        }
        if (!usedIds.isEmpty()) {
            long now = clock.getAsLong();
            LinkedHashMap<String, MemoryItem> next = new LinkedHashMap<>(items);
            for (String id : usedIds) {
                next.put(id, next.get(id).withLastUsed(now));
            }
            if (persist(next)) { // a failed save only loses the use time, never a fact
                items.clear();
                items.putAll(next);
            }
        }
        Map<String, Object> line = line("memory.lookup");
        line.put("turnId", clip(turnId));
        line.put("matched", hits.size());
        line.put("released", out.size());
        line.put("bytes", bytes);
        audit.accept(line);
        return Collections.unmodifiableList(out);
    }

    /** Every item, oldest first, for Settings and "what do you remember about me?". Audited. */
    public synchronized List<MemoryItem> listAll() {
        Map<String, Object> line = line("memory.listed");
        line.put("count", items.size());
        audit.accept(line);
        return List.copyOf(items.values());
    }

    /**
     * The owner edits item {@code id} from {@code source} (e.g. "settings", "voice"). The new text
     * passes the same fact checks as a write, and is read back.
     */
    public synchronized WriteResult edit(String id, String newFact, String source) {
        Refusal why = null;
        if (!gate.writable()) {
            why = Refusal.AUDIT_UNAVAILABLE;
        } else if (!enabled.getAsBoolean()) {
            why = Refusal.DISABLED;
        } else if (broken) {
            why = Refusal.STORE_UNREADABLE;
        } else if (id == null || !items.containsKey(id)) {
            why = Refusal.NO_SUCH_ITEM;
        }
        String clean = why == null ? clean(newFact) : null;
        if (why == null) {
            why = factRefusal(clean);
        }
        MemoryItem edited = why == null ? items.get(id).withFact(clean, items.get(id).sourceTurnId()) : null;
        if (edited != null) {
            LinkedHashMap<String, MemoryItem> next = new LinkedHashMap<>(items);
            next.put(id, edited);
            if (!persist(next)) {
                why = Refusal.NOT_SAVED;
            } else {
                items.put(id, edited);
            }
        }
        Map<String, Object> line = line(why == null ? "memory.edited" : "memory.edit_refused");
        line.put("id", clip(id));
        line.put("source", clip(source));
        if (why != null) {
            line.put("reason", why.name());
            audit.accept(line);
            return WriteResult.refused(why);
        }
        line.put("bytes", utf8(clean));
        audit.accept(line);
        return WriteResult.stored(edited, true);
    }

    /** Deletes item {@code id}; false if there is no such item or the file could not be written. */
    public synchronized boolean forget(String id, String source) {
        return remove(id, source, "memory.forgot");
    }

    /** "Forget that": deletes the newest write (this run's last write, else the newest item). */
    public synchronized MemoryItem forgetLast(String source) {
        String id = lastWrittenId != null && items.containsKey(lastWrittenId) ? lastWrittenId : newestId();
        if (id == null) {
            Map<String, Object> line = line("memory.forget_last");
            line.put("source", clip(source));
            line.put("removed", 0);
            audit.accept(line);
            return null;
        }
        MemoryItem it = items.get(id);
        return remove(id, source, "memory.forgot_last") ? it : null;
    }

    /**
     * "Forget everything": deletes every item and writes an empty store. This is also how the owner
     * clears a store that failed closed. Returns the number of items removed, or -1 if not saved.
     */
    public synchronized int forgetAll(String source) {
        int n = items.size();
        boolean wasBroken = broken;
        boolean ok = persist(new LinkedHashMap<>());
        Map<String, Object> line = line(ok ? "memory.forgot_all" : "memory.forget_failed");
        line.put("source", clip(source));
        line.put("removed", ok ? n : 0);
        if (wasBroken) {
            line.put("cleared_unreadable", ok);
        }
        audit.accept(line);
        if (!ok) {
            return -1;
        }
        items.clear();
        lastWrittenId = null;
        broken = false;
        return n;
    }

    // ---- internals ----

    private Refusal writeRefusal(String turnId, Origin origin, boolean offTheRecord, boolean securePixels,
            boolean explicitOwnerAsk, boolean ownerAcceptedProposal) {
        if (!gate.writable()) {
            return Refusal.AUDIT_UNAVAILABLE;
        }
        if (!enabled.getAsBoolean()) {
            return Refusal.DISABLED;
        }
        if (offTheRecord) {
            return Refusal.OFF_THE_RECORD;
        }
        if (securePixels) {
            return Refusal.SECURE_PIXELS;
        }
        if (origin != Origin.OWNER_TURN) {
            return Refusal.NOT_OWNER_ORIGIN;
        }
        if (!isOpenOwnerTurn(turnId)) {
            return Refusal.TURN_NOT_OPEN;
        }
        if (!explicitOwnerAsk && !ownerAcceptedProposal) {
            return Refusal.NOT_ACCEPTED;
        }
        if (broken) {
            return Refusal.STORE_UNREADABLE;
        }
        return null;
    }

    private static Refusal factRefusal(String clean) {
        if (clean == null || clean.isEmpty()) {
            return Refusal.BLANK;
        }
        if (utf8(clean) > MAX_FACT_BYTES) {
            return Refusal.TOO_LONG;
        }
        if (HighRiskCheck.isHighRisk(clean)) {
            return Refusal.HIGH_RISK;
        }
        return null;
    }

    /** A {@code schedule:} task id is never an owner turn, whatever the turn table says. */
    private boolean isOpenOwnerTurn(String turnId) {
        if (turnId == null || turnId.isEmpty() || turnId.regionMatches(true, 0, "schedule:", 0, 9)) {
            return false;
        }
        return turns.isOpen(turnId);
    }

    private WriteResult refuse(String event, Refusal why, String turnId, Origin origin, String fact) {
        Map<String, Object> line = line(event);
        line.put("turnId", clip(turnId));
        line.put("origin", origin == null ? null : origin.name());
        line.put("reason", why.name());
        line.put("bytes", fact == null ? 0 : utf8(fact));
        audit.accept(line);
        return WriteResult.refused(why);
    }

    private boolean remove(String id, String source, String event) {
        boolean ok = id != null && items.containsKey(id);
        if (ok) {
            LinkedHashMap<String, MemoryItem> next = new LinkedHashMap<>(items);
            next.remove(id);
            ok = persist(next);
            if (ok) {
                items.remove(id);
                if (id.equals(lastWrittenId)) {
                    lastWrittenId = null;
                }
            }
        }
        Map<String, Object> line = line(event);
        line.put("id", clip(id));
        line.put("source", clip(source));
        line.put("removed", ok ? 1 : 0);
        audit.accept(line);
        return ok;
    }

    private String newestId() {
        String best = null;
        long bestMs = Long.MIN_VALUE;
        for (MemoryItem it : items.values()) {
            if (it.createdMs() >= bestMs) {
                bestMs = it.createdMs();
                best = it.id();
            }
        }
        return best;
    }

    private String newId() {
        byte[] b = new byte[8];
        String id;
        do {
            random.nextBytes(b);
            id = "m" + hex(b);
        } while (items.containsKey(id));
        return id;
    }

    private boolean persist(Map<String, MemoryItem> next) {
        try {
            write(next);
            return true;
        } catch (IOException | RuntimeException e) {
            Map<String, Object> line = line("memory.not_saved");
            line.put("error", e.getClass().getSimpleName());
            audit.accept(line);
            return false;
        }
    }

    private void write(Map<String, MemoryItem> next) throws IOException {
        JSONArray arr = new JSONArray();
        try {
            for (MemoryItem it : next.values()) {
                JSONObject o = new JSONObject();
                o.put("id", it.id());
                o.put("fact", it.fact());
                o.put("sourceTurnId", it.sourceTurnId());
                o.put("createdMs", it.createdMs());
                o.put("lastUsedMs", it.lastUsedMs());
                arr.put(o);
            }
            String body = arr.toString();
            JSONObject root = new JSONObject();
            root.put("format", FORMAT);
            root.put("items", body);
            root.put("sha256", sha256(body));
            byte[] sealed = sealer.seal(root.toString().getBytes(StandardCharsets.UTF_8));
            File dir = file.getAbsoluteFile().getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("cannot create " + dir);
            }
            File tmp = new File(dir, file.getName() + ".tmp");
            // fsync before the rename, so a power loss never leaves a torn store (a torn store fails closed).
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(sealed);
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (JSONException e) {
            throw new IOException("encode failed", e);
        }
    }

    private void load() throws IOException, JSONException {
        byte[] plain = sealer.open(Files.readAllBytes(file.toPath()));
        JSONObject root = new JSONObject(new String(plain, StandardCharsets.UTF_8));
        if (root.getInt("format") != FORMAT) {
            throw new IOException("unknown format");
        }
        String body = root.getString("items");
        if (!MessageDigest.isEqual(sha256(body).getBytes(StandardCharsets.US_ASCII),
                root.getString("sha256").getBytes(StandardCharsets.US_ASCII))) {
            throw new IOException("checksum mismatch");
        }
        JSONArray arr = new JSONArray(body);
        LinkedHashMap<String, MemoryItem> loaded = new LinkedHashMap<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            MemoryItem it = new MemoryItem(o.getString("id"), o.getString("fact"), o.getString("sourceTurnId"),
                    o.getLong("createdMs"), o.getLong("lastUsedMs"));
            if (it.fact().isEmpty() || loaded.put(it.id(), it) != null) {
                throw new IOException("bad item");
            }
        }
        items.putAll(loaded);
    }

    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "the", "is", "are", "was", "my", "me", "i", "im", "to", "of", "on", "in", "at", "for",
            "and", "or", "it", "its", "be", "do", "does", "what", "where", "which", "who", "how", "when",
            "you", "your", "that", "this", "with", "about", "remember", "usual", "please", "can", "should");

    /** Lowercase NFKC letter-or-digit words, minus stopwords. */
    static Set<String> keywords(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null) {
            return out;
        }
        String folded = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        for (String w : folded.split("[^\\p{L}\\p{N}]+")) {
            if (!w.isEmpty() && !STOPWORDS.contains(w)) {
                out.add(w);
            }
        }
        return out;
    }

    /** How many query keywords the fact holds; a plural or other suffix counts for words of 4+ letters. */
    private static int matches(Set<String> query, Set<String> fact) {
        int n = 0;
        for (String q : query) {
            for (String f : fact) {
                if (q.equals(f) || (q.length() >= 4 && f.length() >= 4 && (q.startsWith(f) || f.startsWith(q)))) {
                    n++;
                    break;
                }
            }
        }
        return n;
    }

    private static String clean(String fact) {
        return fact == null ? null : fact.strip().replaceAll("\\s+", " ");
    }

    static int utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String sha256(String s) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) {
            s.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
        }
        return s.toString();
    }

    private static Map<String, Object> line(String event) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", event);
        return m;
    }

    private static String clip(String s) {
        return s == null ? null : s.length() > 64 ? s.substring(0, 64) : s;
    }

    static String refusalText(Refusal why) {
        switch (why) {
            case AUDIT_UNAVAILABLE:
                return "I can't keep a record right now, so I didn't save that.";
            case DISABLED:
                return "Memory is turned off, so I didn't save that.";
            case OFF_THE_RECORD:
                return "This is off the record, so I didn't save anything.";
            case SECURE_PIXELS:
                return "That came from a protected screen, so I didn't save it.";
            case NOT_OWNER_ORIGIN:
            case TURN_NOT_OPEN:
                return "Only you can ask me to remember something, so I didn't save that.";
            case NOT_ACCEPTED:
                return "You didn't say to keep it, so I didn't save that.";
            case BLANK:
                return "There was nothing to remember.";
            case TOO_LONG:
                return "That's too long to remember. Try a shorter version.";
            case HIGH_RISK:
                return "I don't keep codes, passwords or card numbers, so I didn't save that.";
            case STORE_UNREADABLE:
                return "My memory file can't be read, so I didn't save that. Say \"forget everything\" to reset it.";
            case FULL:
                return "My memory is full. Ask me to forget something first.";
            case NO_SUCH_ITEM:
                return "I couldn't find that memory.";
            case NOT_SAVED:
            default:
                return "I couldn't save that.";
        }
    }
}
