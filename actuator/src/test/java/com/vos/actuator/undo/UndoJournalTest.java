package com.vos.actuator.undo;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.FastTools;
import com.vos.actuator.undo.SettingsPlatform.UnobservableException;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * M2-UNDO-01 (#155): "Undo that" after volume, DND and brightness changes restores the previous
 * values, and only a matching readback is VERIFIED.
 */
public class UndoJournalTest {
    /** {@code AudioManager.STREAM_MUSIC}. Kept as an int so this test imports no Android. */
    private static final int MEDIA = 3;
    /** {@code NotificationManager.INTERRUPTION_FILTER_ALL} and {@code _NONE}. */
    private static final int DND_ALL = 1;
    private static final int DND_NONE = 3;

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private final List<Map<String, Object>> audit = new ArrayList<>();
    private final long[] now = {1_000L};

    private UndoJournal memory() {
        return new UndoJournal(FastTools.AuditGate.OPEN, audit::add, () -> now[0]);
    }

    private UndoJournal memory(long ttlMs) {
        return new UndoJournal(FastTools.AuditGate.OPEN, audit::add, () -> now[0], ttlMs);
    }

    private UndoJournal disk(File file) {
        return new UndoJournal(FastTools.AuditGate.OPEN, audit::add, () -> now[0], file);
    }

    @Test
    public void undoThatRestoresVolumeDndAndBrightnessFromReadback() {
        Phone phone = applied();
        UndoJournal journal = memory();
        String turn = "turn-1";
        assertEquals(FastTools.Status.VERIFIED,
                journal.record(turn, ReversibleSetting.volume(MEDIA, 5, 10)).status);
        assertEquals(FastTools.Status.VERIFIED,
                journal.record(turn, ReversibleSetting.dnd(DND_ALL, DND_NONE)).status);
        assertEquals(FastTools.Status.VERIFIED,
                journal.record(turn, ReversibleSetting.brightness(true, 102, false, 255)).status);
        assertEquals(3, journal.size());
        assertTrue("record stores the captured before-state; it does not touch the device", phone.calls.isEmpty());
        assertEquals(10, phone.volume(MEDIA));
        assertEquals(DND_NONE, phone.filter);
        assertFalse(phone.auto);
        assertEquals(255, phone.level);

        List<UndoJournal.Outcome> undone = journal.undoTurn(turn, turn, phone);
        assertEquals(3, undone.size());
        assertEquals(ReversibleSetting.Kind.BRIGHTNESS, undone.get(0).change.kind());
        assertEquals(ReversibleSetting.Kind.DND, undone.get(1).change.kind());
        assertEquals(ReversibleSetting.Kind.VOLUME, undone.get(2).change.kind());
        for (UndoJournal.Outcome o : undone) {
            assertEquals(o.toString(), FastTools.Status.VERIFIED, o.status);
            assertEquals(UndoJournal.READ_BACK, o.detail);
            assertEquals(turn, o.recordedTurnId);
        }
        assertEquals(0, journal.size());
        assertEquals(5, phone.volume(MEDIA));
        assertEquals(DND_ALL, phone.filter);
        assertTrue(phone.auto);
        assertEquals(102, phone.level);
        assertEquals(List.of(
                "setLevel 102", "setAuto true", "getAuto", "getLevel",
                "setFilter 1", "getFilter",
                "setVolume 3 5", "getVolume 3"), phone.calls);

        assertEquals(UndoJournal.RECORDED, audit.get(0).get("event"));
        assertEquals("VOLUME", audit.get(0).get("kind"));
        assertEquals(5, audit.get(0).get("previousIndex"));
        assertEquals(10, audit.get(0).get("appliedIndex"));
        Map<String, Object> brightness = verifiedLine(ReversibleSetting.Kind.BRIGHTNESS);
        assertEquals(Boolean.TRUE, brightness.get("readbackAuto"));
        assertEquals(102, brightness.get("readbackLevel"));
        assertEquals(Boolean.TRUE, brightness.get("previousAuto"));
        assertEquals(DND_ALL, verifiedLine(ReversibleSetting.Kind.DND).get("readbackFilter"));
        assertEquals(5, verifiedLine(ReversibleSetting.Kind.VOLUME).get("readbackIndex"));
    }

    @Test
    public void aReadbackMismatchIsFailedAndTheEntryStays() {
        Phone phone = applied();
        phone.volumeLie = 5;
        UndoJournal journal = memory();
        journal.record("turn-1", ReversibleSetting.volume(MEDIA, 5, 10));
        UndoJournal.Outcome o = journal.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.FAILED, o.status);
        assertEquals(UndoJournal.MISMATCH, o.detail);
        assertEquals(1, journal.size());
        assertEquals(5, phone.volume(MEDIA)); // the write happened; the oracle did not accept it
        assertTrue(phone.calls.contains("getVolume 3"));

        phone.volumeLie = 0;
        phone.calls.clear();
        UndoJournal.Outcome again = journal.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.VERIFIED, again.status);
        assertEquals(0, journal.size());
        assertEquals(5, phone.volume(MEDIA));
    }

    @Test
    public void aRefusalIsFailedAndDoesNotChangeTheDevice() {
        for (ReversibleSetting change : samples()) {
            Phone phone = applied();
            phone.refuseSet = true;
            UndoJournal journal = memory();
            journal.record("turn-1", change);
            int volume = phone.volume(MEDIA);
            int filter = phone.filter;
            boolean auto = phone.auto;
            int level = phone.level;
            UndoJournal.Outcome o = journal.undoLast("turn-1", phone);
            assertEquals(change.kind().name(), FastTools.Status.FAILED, o.status);
            assertEquals(change.kind().name(), UndoJournal.PHONE_REFUSED, o.detail);
            assertEquals(1, journal.size());
            assertEquals(volume, phone.volume(MEDIA));
            assertEquals(filter, phone.filter);
            assertEquals(auto, phone.auto);
            assertEquals(level, phone.level);
            assertFalse(phone.calls.stream().anyMatch(c -> c.startsWith("get")));
        }

        Phone phone = applied();
        phone.refuseGet = true;
        UndoJournal journal = memory();
        journal.record("turn-1", ReversibleSetting.volume(MEDIA, 5, 10));
        UndoJournal.Outcome read = journal.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.FAILED, read.status);
        assertEquals(UndoJournal.PHONE_REFUSED, read.detail);
        assertEquals("the entry stays when the readback itself is refused", 1, journal.size());
        assertEquals(5, phone.volume(MEDIA));
    }

    @Test
    public void anUnwritableAuditFailsClosedWithoutMutatingTheDevice() {
        boolean[] open = {false};
        Phone phone = applied();
        UndoJournal journal = new UndoJournal(() -> open[0], audit::add, () -> now[0]);
        UndoJournal.Outcome recorded = journal.record("turn-1", ReversibleSetting.volume(MEDIA, 5, 10));
        assertEquals(FastTools.Status.FAILED, recorded.status);
        assertEquals(UndoJournal.AUDIT_REFUSED, recorded.detail);
        assertEquals(UndoJournal.REFUSED, audit.get(audit.size() - 1).get("event"));
        assertEquals(0, journal.size());
        assertTrue(phone.calls.isEmpty());
        assertEquals(10, phone.volume(MEDIA));

        open[0] = true;
        assertEquals(UndoJournal.STORED, journal.record("turn-1", ReversibleSetting.volume(MEDIA, 5, 10)).detail);
        assertEquals(1, journal.size());
        open[0] = false;
        phone.calls.clear();
        UndoJournal.Outcome undone = journal.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.FAILED, undone.status);
        assertEquals(UndoJournal.AUDIT_REFUSED, undone.detail);
        assertEquals(UndoJournal.REFUSED, audit.get(audit.size() - 1).get("event"));
        assertEquals(1, journal.size());
        assertTrue("the device was not touched", phone.calls.isEmpty());
        assertEquals(10, phone.volume(MEDIA));
    }

    @Test
    public void aChangeExpiresAtTheTtl() {
        assertEquals(15L * 60 * 1000, UndoJournal.DEFAULT_TTL_MS);
        Phone phone = applied();
        now[0] = 0;
        UndoJournal journal = memory();
        journal.record("turn-1", ReversibleSetting.volume(MEDIA, 5, 10));
        now[0] = UndoJournal.DEFAULT_TTL_MS - 1;
        assertEquals(FastTools.Status.VERIFIED, journal.undoLast("turn-1", phone).status);
        assertEquals(5, phone.volume(MEDIA));

        now[0] = 0;
        phone = applied();
        journal = memory();
        journal.record("turn-1", ReversibleSetting.volume(MEDIA, 5, 10));
        now[0] = UndoJournal.DEFAULT_TTL_MS;
        UndoJournal.Outcome expired = journal.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.FAILED, expired.status);
        assertEquals(UndoJournal.EXPIRED, expired.detail);
        assertEquals(0, journal.size());
        assertTrue(phone.calls.isEmpty());
        assertEquals(10, phone.volume(MEDIA));
        assertEquals(UndoJournal.EXPIRED, audit.get(audit.size() - 1).get("detail"));

        now[0] = 0;
        phone = applied();
        journal = memory(100);
        journal.record("turn-1", ReversibleSetting.volume(MEDIA, 1, 2));
        now[0] = 10;
        journal.record("turn-1", ReversibleSetting.volume(MEDIA, 2, 4));
        now[0] = 100;
        journal.record("turn-1", ReversibleSetting.volume(MEDIA, 4, 7));
        assertEquals("the expired change no longer takes a slot", 2, journal.size());
        phone.volumes.put(MEDIA, 7);
        assertEquals(4, journal.undoLast("turn-1", phone).change.previousIndex());
        assertEquals(2, journal.undoLast("turn-1", phone).change.previousIndex());
        assertEquals(0, journal.size());
        assertFalse(phone.calls.contains("setVolume 3 1"));
    }

    @Test
    public void theJournalHoldsThirtyTwoChangesAndDropsTheOldest() {
        UndoJournal journal = memory();
        Phone phone = new Phone();
        for (int i = 0; i < UndoJournal.MAX_ENTRIES + 1; i++) {
            UndoJournal.Outcome o = journal.record("turn-1", ReversibleSetting.volume(MEDIA, i, i + 1));
            assertEquals(i + " " + o, FastTools.Status.VERIFIED, o.status);
        }
        assertEquals(UndoJournal.MAX_ENTRIES, journal.size());
        List<Integer> restored = new ArrayList<>();
        while (journal.size() > 0) {
            UndoJournal.Outcome o = journal.undoLast("turn-1", phone);
            assertEquals(o.toString(), FastTools.Status.VERIFIED, o.status);
            restored.add(o.change.previousIndex());
        }
        assertEquals(UndoJournal.MAX_ENTRIES, restored.size());
        assertEquals(Integer.valueOf(32), restored.get(0));
        assertEquals(Integer.valueOf(1), restored.get(restored.size() - 1));
        assertFalse(restored.contains(0));
    }

    @Test
    public void theJournalReloadsFromAnAtomicFile() throws Exception {
        File dir = tmp.newFolder("ce");
        File file = new File(dir, "undo.json");
        UndoJournal journal = disk(file);
        journal.record("turn-1", ReversibleSetting.volume(MEDIA, 5, 10));
        journal.record("turn-1", ReversibleSetting.dnd(DND_ALL, DND_NONE));
        journal.record("turn-1", ReversibleSetting.brightness(true, 102, false, 255));
        assertFalse("the temp file does not stay behind the rename", new File(dir, "undo.json.tmp").exists());

        JSONArray entries = journalJson(file).getJSONArray("entries");
        assertEquals(UndoJournal.SCHEMA, journalJson(file).getString("schema"));
        assertEquals(3, entries.length());
        assertEquals("VOLUME", entries.getJSONObject(0).getString("kind"));
        assertEquals(5, entries.getJSONObject(0).getInt("previousIndex"));
        assertEquals("BRIGHTNESS", entries.getJSONObject(2).getString("kind"));
        assertTrue(entries.getJSONObject(2).getBoolean("previousAuto"));

        Files.write(new File(dir, "undo.json.tmp").toPath(), "{torn".getBytes(StandardCharsets.UTF_8));
        UndoJournal reloaded = disk(file);
        assertEquals("a leftover temp file is not the journal", 3, reloaded.size());

        Phone phone = applied();
        UndoJournal.Outcome top = reloaded.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.VERIFIED, top.status);
        assertEquals(ReversibleSetting.Kind.BRIGHTNESS, top.change.kind());
        assertEquals(102, phone.level);
        assertTrue(phone.auto);

        UndoJournal rest = disk(file);
        assertEquals("the two not undone are still on disk", 2, rest.size());
        assertEquals(ReversibleSetting.Kind.DND, rest.undoLast("turn-1", phone).change.kind());
        assertEquals(DND_ALL, phone.filter);
        assertEquals(ReversibleSetting.Kind.VOLUME, rest.undoLast("turn-1", phone).change.kind());
        assertEquals(5, phone.volume(MEDIA));
        assertEquals(0, rest.size());
        assertEquals(0, journalJson(file).getJSONArray("entries").length());
        assertFalse(new File(dir, "undo.json.tmp").exists());
    }

    @Test
    public void brightnessMatchesWithinTwoLevels() {
        for (int delta : new int[] {-2, -1, 0, 1, 2}) {
            Phone phone = new Phone();
            phone.auto = false;
            phone.level = 180;
            phone.levelLie = delta;
            UndoJournal journal = memory();
            journal.record("turn-1", ReversibleSetting.brightness(false, 100, false, 180));
            UndoJournal.Outcome o = journal.undoLast("turn-1", phone);
            assertEquals("delta " + delta + " " + o, FastTools.Status.VERIFIED, o.status);
            assertEquals(0, journal.size());
            assertEquals(100, phone.level);
            assertFalse(phone.auto);
        }
        Phone phone = new Phone();
        phone.auto = false;
        phone.level = 180;
        phone.levelLie = 3;
        UndoJournal journal = memory();
        journal.record("turn-1", ReversibleSetting.brightness(false, 100, false, 180));
        UndoJournal.Outcome miss = journal.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.FAILED, miss.status);
        assertEquals(UndoJournal.MISMATCH, miss.detail);
        assertEquals(1, journal.size());

        phone.levelLie = 0;
        phone.flipAuto = true;
        phone.calls.clear();
        UndoJournal.Outcome auto = journal.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.FAILED, auto.status);
        assertEquals(UndoJournal.MISMATCH, auto.detail);
        assertEquals(1, journal.size());
        assertEquals(List.of("setAuto false", "setLevel 100", "getAuto", "getLevel"), phone.calls);
    }

    @Test
    public void anUnavailableReadbackIsUnverifiedAndTheEntryStays() {
        Phone phone = applied();
        phone.unobservable = true;
        UndoJournal journal = memory();
        journal.record("turn-1", ReversibleSetting.dnd(DND_ALL, DND_NONE));
        UndoJournal.Outcome o = journal.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.UNVERIFIED, o.status);
        assertEquals(UndoJournal.READBACK_UNAVAILABLE, o.detail);
        assertEquals(UndoJournal.UNVERIFIED, audit.get(audit.size() - 1).get("event"));
        assertEquals(1, journal.size());
        assertEquals(DND_ALL, phone.filter);

        phone.unobservable = false;
        UndoJournal.Outcome again = journal.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.VERIFIED, again.status);
        assertEquals(0, journal.size());
    }

    @Test
    public void undoCountStopsAtTheFirstFailureAndKeepsTheRest() {
        Phone phone = applied();
        phone.filterLie = 4;
        UndoJournal journal = memory();
        journal.record("turn-a", ReversibleSetting.volume(MEDIA, 5, 10));
        journal.record("turn-b", ReversibleSetting.dnd(DND_ALL, DND_NONE));
        journal.record("turn-b", ReversibleSetting.brightness(true, 102, false, 255));
        List<UndoJournal.Outcome> out = journal.undoCount("turn-b", 3, phone);
        assertEquals(2, out.size());
        assertEquals(FastTools.Status.VERIFIED, out.get(0).status);
        assertEquals(ReversibleSetting.Kind.BRIGHTNESS, out.get(0).change.kind());
        assertEquals(FastTools.Status.FAILED, out.get(1).status);
        assertEquals(UndoJournal.MISMATCH, out.get(1).detail);
        assertEquals(ReversibleSetting.Kind.DND, out.get(1).change.kind());
        assertEquals(2, journal.size());
        assertFalse(phone.calls.contains("setVolume 3 5"));
        assertEquals(102, phone.level);
        assertTrue(phone.auto);
        assertEquals(10, phone.volume(MEDIA));
    }

    @Test
    public void undoTurnStopsBeforeANewerChange() {
        Phone phone = applied();
        UndoJournal journal = memory();
        journal.record("turn-a", ReversibleSetting.volume(MEDIA, 5, 10));
        journal.record("turn-b", ReversibleSetting.dnd(DND_ALL, DND_NONE));
        List<UndoJournal.Outcome> blocked = journal.undoTurn("turn-a", "turn-a", phone);
        assertEquals(UndoJournal.NEWER_CHANGE, blocked.get(0).detail);
        assertEquals(FastTools.Status.FAILED, blocked.get(0).status);
        assertEquals(2, journal.size());
        assertTrue(phone.calls.isEmpty());

        List<UndoJournal.Outcome> newer = journal.undoTurn("turn-b", "turn-b", phone);
        assertEquals(1, newer.size());
        assertEquals(FastTools.Status.VERIFIED, newer.get(0).status);
        assertEquals(DND_ALL, phone.filter);
        List<UndoJournal.Outcome> older = journal.undoTurn("turn-b", "turn-a", phone);
        assertEquals(FastTools.Status.VERIFIED, older.get(0).status);
        assertEquals(5, phone.volume(MEDIA));
        assertEquals(0, journal.size());
    }

    @Test
    public void anUnreadableFileIsNotOverwritten() throws Exception {
        File file = tmp.newFile("undo.json");
        byte[] junk = "{not json".getBytes(StandardCharsets.UTF_8);
        Files.write(file.toPath(), junk);
        Phone phone = applied();
        UndoJournal journal = disk(file);
        assertEquals(UndoJournal.UNREADABLE, audit.get(0).get("detail"));
        assertEquals(UndoJournal.UNREADABLE, journal.record("turn-1", ReversibleSetting.volume(MEDIA, 5, 10)).detail);
        assertEquals(UndoJournal.UNREADABLE, journal.undoLast("turn-1", phone).detail);
        assertEquals(0, journal.size());
        assertTrue(phone.calls.isEmpty());
        assertArrayEquals(junk, Files.readAllBytes(file.toPath()));
    }

    @Test
    public void aFailedSaveDoesNotDropUndoneOrPendingEntries() throws Exception {
        File dir = tmp.newFolder("ce");
        File file = new File(dir, "undo.json");
        UndoJournal journal = disk(file);
        assertEquals(UndoJournal.STORED, journal.record("turn-1", ReversibleSetting.volume(MEDIA, 4, 9)).detail);
        journal.record("turn-1", ReversibleSetting.dnd(DND_ALL, DND_NONE));
        byte[] before = Files.readAllBytes(file.toPath());
        assertTrue(new File(dir, "undo.json.tmp").mkdir());
        Phone phone = applied();
        phone.filter = DND_NONE;
        UndoJournal.Outcome o = journal.undoLast("turn-1", phone);
        assertEquals(FastTools.Status.FAILED, o.status);
        assertEquals(UndoJournal.NOT_SAVED, o.detail);
        assertEquals(2, journal.size());
        assertEquals(DND_ALL, phone.filter);
        assertArrayEquals("the previous journal file is untouched", before, Files.readAllBytes(file.toPath()));
        assertEquals(2, disk(file).size());

        File blocked = tmp.newFolder("blocked");
        assertTrue(new File(blocked, "undo.json.tmp").mkdir());
        UndoJournal unsaved = disk(new File(blocked, "undo.json"));
        UndoJournal.Outcome recorded = unsaved.record("turn-1", ReversibleSetting.volume(MEDIA, 1, 2));
        assertEquals(FastTools.Status.FAILED, recorded.status);
        assertEquals(UndoJournal.NOT_SAVED, recorded.detail);
        assertEquals(0, unsaved.size());
        assertFalse(new File(blocked, "undo.json").exists());
    }

    @Test
    public void aBadRequestFailsClosed() {
        Phone phone = applied();
        UndoJournal journal = memory();
        for (String turn : new String[] {null, "", " ", "turn 1", "../x", "t".repeat(65)}) {
            assertEquals(String.valueOf(turn), UndoJournal.BAD_TURN,
                    journal.record(turn, ReversibleSetting.volume(MEDIA, 5, 10)).detail);
            assertEquals(String.valueOf(turn), UndoJournal.BAD_TURN, journal.undoLast(turn, phone).detail);
        }
        assertEquals(0, journal.size());
        assertTrue(phone.calls.isEmpty());
        assertEquals(UndoJournal.NOTHING_TO_UNDO, journal.undoLast("turn-1", phone).detail);

        journal.record("turn-1", ReversibleSetting.volume(MEDIA, 5, 10));
        phone.calls.clear();
        assertEquals(UndoJournal.BAD_COUNT, journal.undoCount("turn-1", 0, phone).get(0).detail);
        assertEquals(UndoJournal.BAD_COUNT, journal.undoCount("turn-1", -3, phone).get(0).detail);
        assertEquals(UndoJournal.BAD_TURN, journal.undoTurn("turn-1", "nope!", phone).get(0).detail);
        assertEquals(1, journal.size());
        assertTrue(phone.calls.isEmpty());

        assertThrows(IllegalArgumentException.class, () -> ReversibleSetting.volume(-1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> ReversibleSetting.volume(MEDIA, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> ReversibleSetting.brightness(false, -1, false, 0));
        assertThrows(IllegalArgumentException.class, () -> ReversibleSetting.brightness(false, 0, true, 256));
        ReversibleSetting edges = ReversibleSetting.brightness(true, 0, false, 255);
        assertEquals(0, edges.previousLevel());
        assertEquals(255, edges.appliedLevel());
        assertThrows(IllegalStateException.class, () -> ReversibleSetting.volume(MEDIA, 1, 2).previousLevel());
        assertThrows(IllegalArgumentException.class, () -> memory(0));
    }

    private Map<String, Object> verifiedLine(ReversibleSetting.Kind kind) {
        Map<String, Object> found = null;
        for (Map<String, Object> line : audit) {
            if (UndoJournal.VERIFIED.equals(line.get("event")) && kind.name().equals(line.get("kind"))) {
                found = line;
            }
        }
        assertTrue(kind.name(), found != null);
        return found;
    }

    private static JSONObject journalJson(File file) throws Exception {
        return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    /** The device is already at the applied values: the caller mutated before record. */
    private static Phone applied() {
        Phone phone = new Phone();
        phone.volumes.put(MEDIA, 10);
        phone.filter = DND_NONE;
        phone.auto = false;
        phone.level = 255;
        return phone;
    }

    private static List<ReversibleSetting> samples() {
        return List.of(
                ReversibleSetting.volume(MEDIA, 5, 10),
                ReversibleSetting.dnd(DND_ALL, DND_NONE),
                ReversibleSetting.brightness(true, 102, false, 255));
    }

    /** A settings device. A lie is added only on read, so a mismatch is the oracle's, not the write's. */
    private static final class Phone implements SettingsPlatform {
        final Map<Integer, Integer> volumes = new HashMap<>();
        int filter = DND_ALL;
        boolean auto = true;
        int level = 128;
        boolean refuseSet;
        boolean refuseGet;
        boolean unobservable;
        int volumeLie;
        int filterLie;
        int levelLie;
        boolean flipAuto;
        final List<String> calls = new ArrayList<>();

        int volume(int stream) {
            Integer v = volumes.get(stream);
            return v == null ? 0 : v;
        }

        @Override
        public void setStreamVolume(int stream, int index) {
            calls.add("setVolume " + stream + " " + index);
            if (refuseSet) {
                throw new SecurityException("dnd");
            }
            volumes.put(stream, index);
        }

        @Override
        public int getStreamVolume(int stream) {
            calls.add("getVolume " + stream);
            refuseOrHide("volume");
            return volume(stream) + volumeLie;
        }

        @Override
        public void setInterruptionFilter(int next) {
            calls.add("setFilter " + next);
            if (refuseSet) {
                throw new SecurityException("policy");
            }
            filter = next;
        }

        @Override
        public int getInterruptionFilter() {
            calls.add("getFilter");
            refuseOrHide("filter");
            return filter + filterLie;
        }

        @Override
        public void setAutoBrightness(boolean next) {
            calls.add("setAuto " + next);
            if (refuseSet) {
                throw new SecurityException("settings");
            }
            auto = next;
        }

        @Override
        public boolean isAutoBrightness() {
            calls.add("getAuto");
            refuseOrHide("auto");
            return flipAuto ? !auto : auto;
        }

        @Override
        public void setBrightness(int next) {
            calls.add("setLevel " + next);
            if (refuseSet) {
                throw new SecurityException("settings");
            }
            level = next;
        }

        @Override
        public int getBrightness() {
            calls.add("getLevel");
            refuseOrHide("level");
            return level + levelLie;
        }

        private void refuseOrHide(String what) {
            if (refuseGet) {
                throw new SecurityException(what);
            }
            if (unobservable) {
                throw new UnobservableException(what);
            }
        }
    }
}
