package com.vos.actuator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * M1-ORC-01 (#140): the media oracle and the earcons, end to end on the JVM. A {@code media_control}
 * play whose effect the oracle cannot see (a show that does not exist, a session that stays paused,
 * no session at all) comes back UNVERIFIED, and the earcon for each status is a distinct signal:
 * VERIFIED two rising tones (880/1320 Hz), UNVERIFIED one low tone (440 Hz), FAILED two falling tones
 * (660/330 Hz). The VERIFIED ("done") earcon never sounds for an UNVERIFIED act.
 */
public class MediaOracleAndEarconsTest {
    private static final int RATE = 16000;

    /** Media state scripted per poll; every other platform call is inert. */
    private static final class MediaPlatform implements FastTools.Platform {
        String state;
        /** When set, the state after the media key is sent. */
        String stateAfterKey;
        final List<Integer> keys = new ArrayList<>();
        int sleeps;

        MediaPlatform(String state) {
            this.state = state;
        }

        @Override public long nowMillis() { return 0L; }
        @Override public String zoneId() { return "UTC"; }
        @Override public int streamMin(int stream) { return 0; }
        @Override public int streamMax(int stream) { return 15; }
        @Override public int streamVolume(int stream) { return 7; }
        @Override public void setStreamVolume(int stream, int index) { }

        @Override
        public void mediaKey(int keyCode) {
            keys.add(keyCode);
            if (stateAfterKey != null) {
                state = stateAfterKey;
            }
        }

        @Override public String mediaState() { return state; }
        @Override public String mediaId() { return null; }
        @Override public String mediaTitle() { return null; }

        @Override
        public void sleep(long ms) {
            sleeps++;
        }

        @Override public boolean globalAction(int action) { return false; }
        @Override public String foregroundPackage() { return null; }
        @Override public String homePackage() { return null; }
        @Override public List<String[]> launchableApps() { return List.of(); }
        @Override public boolean launch(String pkg, String activity) { return false; }
    }

    /** Counts what the AudioPlane was told and what was taken back. */
    private static final class Intent implements FastTools.MediaIntent {
        final AtomicInteger playing = new AtomicInteger();
        final AtomicInteger undone = new AtomicInteger();

        @Override
        public Runnable ownerPausing() {
            return undone::incrementAndGet;
        }

        @Override
        public Runnable ownerPlaying() {
            playing.incrementAndGet();
            return undone::incrementAndGet;
        }
    }

    private static FastTools.Result play(MediaPlatform p, Intent intent) {
        return new FastTools(p).run("media_control", "{\"action\":\"play\"}", intent);
    }

    // ------------------------------------------------------------------ media oracle

    @Test
    public void playOfNonexistentShowWithNoSessionIsUnverifiedAndIntentTakenBack() throws Exception {
        MediaPlatform p = new MediaPlatform("none"); // the player found nothing to start
        Intent intent = new Intent();

        FastTools.Result r = play(p, intent);

        assertEquals(FastTools.Status.UNVERIFIED, r.status);
        assertEquals("UNVERIFIED", r.json.getString("status"));
        assertEquals("none", r.json.getString("state"));
        assertTrue(r.json.getString("detail").contains("no change seen within " + FastTools.MEDIA_ORACLE_MS));
        assertEquals(List.of(126), p.keys); // the play key was sent once
        assertTrue("the oracle must poll before giving up", p.sleeps > 0);
        assertEquals(1, intent.playing.get());
        assertEquals("a visible session that never played must not leave a play intent", 1, intent.undone.get());
    }

    @Test
    public void playWithSessionStuckPausedIsUnverified() throws Exception {
        MediaPlatform p = new MediaPlatform("paused");
        Intent intent = new Intent();

        FastTools.Result r = play(p, intent);

        assertEquals(FastTools.Status.UNVERIFIED, r.status);
        assertEquals("paused", r.json.getString("state"));
        assertEquals(1, intent.undone.get());
    }

    @Test
    public void playWithSessionStoppedOrOtherIsUnverified() {
        for (String s : new String[] {"stopped", "other"}) {
            FastTools.Result r = play(new MediaPlatform(s), new Intent());
            assertEquals(s, FastTools.Status.UNVERIFIED, r.status);
        }
    }

    @Test
    public void playThatStartsIsVerifiedAndIntentStands() throws Exception {
        for (String after : new String[] {"playing", "buffering"}) {
            MediaPlatform p = new MediaPlatform("paused");
            p.stateAfterKey = after;
            Intent intent = new Intent();

            FastTools.Result r = play(p, intent);

            assertEquals(after, FastTools.Status.VERIFIED, r.status);
            assertEquals(after, r.json.getString("state"));
            assertEquals(0, intent.undone.get());
        }
    }

    @Test
    public void unobservableMediaStateIsUnverifiedButIntentStands() throws Exception {
        MediaPlatform p = new MediaPlatform(null); // notification listener off
        Intent intent = new Intent();

        FastTools.Result r = play(p, intent);

        assertEquals(FastTools.Status.UNVERIFIED, r.status);
        assertEquals("media state is not observable", r.json.getString("detail"));
        assertEquals(0, intent.undone.get());
    }

    @Test
    public void pauseWithNothingPlayingIsFailedWithoutAKey() throws Exception {
        MediaPlatform p = new MediaPlatform("none");
        FastTools.Result r = new FastTools(p).run("media_control", "{\"action\":\"pause\"}", new Intent());
        assertEquals(FastTools.Status.FAILED, r.status);
        assertEquals("nothing is playing", r.json.getString("detail"));
        assertTrue(p.keys.isEmpty());
    }

    // ------------------------------------------------------------------ earcons

    @Test
    public void pcmForMatchesTheSpecifiedTones() {
        assertArrayEquals(Earcons.tones(new int[] {880, 1320}, 70), Earcons.pcmFor(FastTools.Status.VERIFIED));
        assertArrayEquals(Earcons.tones(new int[] {440}, 160), Earcons.pcmFor(FastTools.Status.UNVERIFIED));
        assertArrayEquals(Earcons.tones(new int[] {660, 330}, 90), Earcons.pcmFor(FastTools.Status.FAILED));

        assertEquals(2 * RATE * 70 / 1000, Earcons.pcmFor(FastTools.Status.VERIFIED).length);
        assertEquals(RATE * 160 / 1000, Earcons.pcmFor(FastTools.Status.UNVERIFIED).length);
        assertEquals(2 * RATE * 90 / 1000, Earcons.pcmFor(FastTools.Status.FAILED).length);
    }

    @Test
    public void everyStatusHasADistinctSignal() {
        short[] v = Earcons.pcmFor(FastTools.Status.VERIFIED);
        short[] u = Earcons.pcmFor(FastTools.Status.UNVERIFIED);
        short[] f = Earcons.pcmFor(FastTools.Status.FAILED);
        assertFalse(Arrays.equals(v, u));
        assertFalse(Arrays.equals(v, f));
        assertFalse(Arrays.equals(u, f));
        assertNotEquals(v.length, u.length);
        assertNotEquals(u.length, f.length);
        assertNotEquals(v.length, f.length);
    }

    @Test
    public void verifiedIsTwoRisingTones() {
        short[] v = Earcons.pcmFor(FastTools.Status.VERIFIED);
        int per = v.length / 2;
        assertEquals(880, dominant(v, 0, per, 330, 440, 660, 880, 1320));
        assertEquals(1320, dominant(v, per, per, 330, 440, 660, 880, 1320));
    }

    @Test
    public void unverifiedIsOneLowTone() {
        short[] u = Earcons.pcmFor(FastTools.Status.UNVERIFIED);
        int half = u.length / 2;
        // The same low tone throughout: both halves are 440 Hz, nothing rises or falls.
        assertEquals(440, dominant(u, 0, half, 330, 440, 660, 880, 1320));
        assertEquals(440, dominant(u, half, half, 330, 440, 660, 880, 1320));
    }

    @Test
    public void failedIsTwoFallingTones() {
        short[] f = Earcons.pcmFor(FastTools.Status.FAILED);
        int per = f.length / 2;
        assertEquals(660, dominant(f, 0, per, 330, 440, 660, 880, 1320));
        assertEquals(330, dominant(f, per, per, 330, 440, 660, 880, 1320));
    }

    @Test
    public void tonesAreQuietAndFadedSoNoClick() {
        for (FastTools.Status s : FastTools.Status.values()) {
            short[] pcm = Earcons.pcmFor(s);
            int peak = 0;
            for (short x : pcm) {
                peak = Math.max(peak, Math.abs(x));
            }
            assertTrue(s + " peak " + peak, peak > 3000 && peak <= 6000);
            assertEquals(s + " starts silent", 0, pcm[0]);
            assertEquals(s + " ends silent", 0, pcm[pcm.length - 1]);
        }
    }

    @Test
    public void doneEarconNeverPlaysForAnUnverifiedAct() {
        short[] done = Earcons.pcmFor(FastTools.Status.VERIFIED);
        // Every way the play oracle can fail to see playback.
        List<MediaPlatform> unseen = List.of(new MediaPlatform("none"), new MediaPlatform("paused"),
                new MediaPlatform("stopped"), new MediaPlatform(null));
        for (MediaPlatform p : unseen) {
            FastTools.Result r = play(p, new Intent());
            assertEquals(FastTools.Status.UNVERIFIED, r.status);
            short[] earcon = Earcons.pcmFor(r.status);
            assertFalse("the done earcon played for UNVERIFIED (state " + p.state + ")", Arrays.equals(done, earcon));
            // No trace of the "done" frequencies in the UNVERIFIED tone.
            double low = goertzel(earcon, 0, earcon.length, 440);
            assertTrue(goertzel(earcon, 0, earcon.length, 880) < low / 20);
            assertTrue(goertzel(earcon, 0, earcon.length, 1320) < low / 20);
        }
        // And a seen playback does get the done earcon.
        MediaPlatform ok = new MediaPlatform("paused");
        ok.stateAfterKey = "playing";
        assertArrayEquals(done, Earcons.pcmFor(play(ok, new Intent()).status));
    }

    @Test
    public void nullStatusFallsBackToTheFailedTones() {
        assertArrayEquals(Earcons.pcmFor(FastTools.Status.FAILED), Earcons.pcmFor(null));
    }

    // ------------------------------------------------------------------ signal helpers

    /** The candidate frequency with the most energy in {@code pcm[from, from+len)}. */
    private static int dominant(short[] pcm, int from, int len, int... candidates) {
        int best = -1;
        double bestPower = -1;
        for (int hz : candidates) {
            double p = goertzel(pcm, from, len, hz);
            if (p > bestPower) {
                bestPower = p;
                best = hz;
            }
        }
        return best;
    }

    /** Goertzel power at {@code hz} over {@code pcm[from, from+len)}. */
    private static double goertzel(short[] pcm, int from, int len, int hz) {
        double coeff = 2 * Math.cos(2 * Math.PI * hz / RATE);
        double s1 = 0;
        double s2 = 0;
        for (int i = from; i < from + len; i++) {
            double s0 = pcm[i] + coeff * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        return s1 * s1 + s2 * s2 - coeff * s1 * s2;
    }
}
