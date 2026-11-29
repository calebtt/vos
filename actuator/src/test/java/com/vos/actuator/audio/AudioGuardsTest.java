package com.vos.actuator.audio;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.vos.actuator.audio.AudioFocusAnnounceGuard.AnnounceKind;
import com.vos.actuator.audio.AudioFocusAnnounceGuard.FocusAction;
import com.vos.actuator.audio.PlaybackCaptureRingBuffer.EgressTarget;
import com.vos.actuator.audio.PlaybackCaptureRingBuffer.Frame;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.Test;

/**
 * M4-AUD-01 (#187), M4-AUD-04 (#190) and M4-AUD-05 (#191), refs #4.
 * Focus policy, the 30s opt-out ring, and the loopback egress guard. Pure JVM.
 */
public class AudioGuardsTest {
    private static final class FakeHost implements AudioFocusAnnounceGuard.AudioFocusHost {
        boolean inCall;
        boolean mediaPlaying;
        boolean grantDuck = true;
        boolean grantExclusive = true;
        int duck;
        int exclusive;
        int abandon;
        int callChecks;
        int mediaChecks;
        final List<String> focusOps = new ArrayList<>();

        @Override
        public boolean requestTransientDuck() {
            duck++;
            focusOps.add("duck");
            return grantDuck;
        }

        @Override
        public boolean requestTransientExclusive() {
            exclusive++;
            focusOps.add("exclusive");
            return grantExclusive;
        }

        @Override
        public void abandonFocus() {
            abandon++;
            focusOps.add("abandon");
        }

        @Override
        public boolean activeMediaPlaying() {
            mediaChecks++;
            return mediaPlaying;
        }

        @Override
        public boolean inVoiceCall() {
            callChecks++;
            return inCall;
        }
    }

    @Test
    public void shortAlertDucksAndSpokenOrCriticalTakesExclusive() {
        List<Map<String, Object>> audit = new ArrayList<>();
        FakeHost host = new FakeHost();
        host.mediaPlaying = true;
        AudioFocusAnnounceGuard guard = new AudioFocusAnnounceGuard(host, audit::add);

        assertEquals(FocusAction.GRANTED_DUCK, guard.beginAnnouncement("alert", AnnounceKind.SHORT_ALERT, "full"));
        assertEquals(1, host.duck);
        assertEquals(0, host.exclusive);
        assertTrue(guard.focusHeld());
        Map<String, Object> begin = only(audit, AudioFocusAnnounceGuard.EVENT_BEGIN);
        assertEquals("GRANTED_DUCK", begin.get("action"));
        assertEquals("SHORT_ALERT", begin.get("kind"));
        assertEquals("full", begin.get("mode"));
        assertEquals(Boolean.TRUE, begin.get("mediaPlaying"));
        assertNoPcm(begin);

        guard.finishAnnouncement("alert");
        audit.clear();
        host.mediaPlaying = false;
        assertEquals(
                FocusAction.GRANTED_PAUSE_EXCLUSIVE,
                guard.beginAnnouncement("reply", AnnounceKind.SPOKEN_REPLY, "Full"));
        assertEquals(1, host.exclusive);
        assertEquals(Boolean.FALSE, only(audit, AudioFocusAnnounceGuard.EVENT_BEGIN).get("mediaPlaying"));

        guard.finishAnnouncement("reply");
        audit.clear();
        assertEquals(
                FocusAction.GRANTED_PAUSE_EXCLUSIVE,
                guard.beginAnnouncement("safety", AnnounceKind.CRITICAL_SAFETY, "full"));
        assertEquals(2, host.exclusive);
        assertEquals(1, host.duck);
        assertEquals(List.of("duck", "abandon", "exclusive", "abandon", "exclusive"), host.focusOps);
    }

    @Test
    public void finishAndAbortAbandonFocusExactlyOnce() {
        List<Map<String, Object>> audit = new ArrayList<>();
        FakeHost host = new FakeHost();
        AudioFocusAnnounceGuard guard = new AudioFocusAnnounceGuard(host, audit::add);
        guard.beginAnnouncement("a1", AnnounceKind.SPOKEN_REPLY, "full");

        assertFalse(guard.finishAnnouncement("other"));
        assertEquals(0, host.abandon);
        assertEquals("a1", guard.activeAnnouncementId());
        assertEquals(Boolean.FALSE, last(audit, AudioFocusAnnounceGuard.EVENT_FINISHED).get("abandoned"));

        assertTrue(guard.finishAnnouncement("a1"));
        assertEquals(1, host.abandon);
        assertNull(guard.activeAnnouncementId());
        assertFalse(guard.focusHeld());
        assertEquals(Boolean.TRUE, last(audit, AudioFocusAnnounceGuard.EVENT_FINISHED).get("abandoned"));

        assertFalse(guard.finishAnnouncement("a1"));
        guard.abortAll();
        assertEquals(1, host.abandon);
        assertEquals(Boolean.FALSE, last(audit, AudioFocusAnnounceGuard.EVENT_ABORTED).get("abandoned"));

        guard.beginAnnouncement("a2", AnnounceKind.SHORT_ALERT, "full");
        guard.abortAll();
        assertEquals(2, host.abandon);
        assertNull(guard.activeAnnouncementId());
        guard.abortAll();
        guard.finishAnnouncement("a2");
        assertEquals(2, host.abandon);
        assertEquals(List.of("exclusive", "abandon", "duck", "abandon"), host.focusOps);
    }

    @Test
    public void refusesOverlapWhileAnnouncementActive() {
        List<Map<String, Object>> audit = new ArrayList<>();
        FakeHost host = new FakeHost();
        AudioFocusAnnounceGuard guard = new AudioFocusAnnounceGuard(host, audit::add);
        assertEquals(FocusAction.GRANTED_DUCK, guard.beginAnnouncement("first", AnnounceKind.SHORT_ALERT, "full"));

        FocusAction overlap = guard.beginAnnouncement("second", AnnounceKind.SPOKEN_REPLY, "full");
        assertEquals(FocusAction.REFUSED_OVERLAP, overlap);
        assertEquals(1, host.duck);
        assertEquals(0, host.exclusive);
        assertEquals(0, host.abandon);
        assertEquals("first", guard.activeAnnouncementId());
        assertEquals(AnnounceKind.SHORT_ALERT, guard.activeKind());
        Map<String, Object> refused = last(audit, AudioFocusAnnounceGuard.EVENT_REFUSED);
        assertEquals("REFUSED_OVERLAP", refused.get("action"));
        assertEquals("second", refused.get("announcementId"));

        assertTrue(guard.finishAnnouncement("first"));
        assertEquals(1, host.abandon);
        assertEquals(
                FocusAction.GRANTED_PAUSE_EXCLUSIVE,
                guard.beginAnnouncement("second", AnnounceKind.SPOKEN_REPLY, "full"));
        assertEquals(1, host.exclusive);
    }

    @Test
    public void activeCallNeverTouchesFocus() {
        for (AnnounceKind kind : AnnounceKind.values()) {
            List<Map<String, Object>> audit = new ArrayList<>();
            FakeHost host = new FakeHost();
            host.inCall = true;
            host.mediaPlaying = true;
            AudioFocusAnnounceGuard guard = new AudioFocusAnnounceGuard(host, audit::add);
            FocusAction action = guard.beginAnnouncement("call-" + kind, kind, "full");
            assertEquals(FocusAction.REFUSED_IN_CALL, action);
            assertEquals(0, host.duck);
            assertEquals(0, host.exclusive);
            assertEquals(0, host.abandon);
            assertEquals(0, host.mediaChecks);
            assertEquals(1, host.callChecks);
            assertNull(guard.activeAnnouncementId());
            assertFalse(guard.focusHeld());
            assertEquals("REFUSED_IN_CALL", only(audit, AudioFocusAnnounceGuard.EVENT_REFUSED).get("action"));

            guard.finishAnnouncement("call-" + kind);
            guard.abortAll();
            assertEquals(0, host.abandon);
        }
    }

    @Test
    public void fullQuietAndPausedModeGates() {
        List<Map<String, Object>> audit = new ArrayList<>();
        for (String pausedWire : new String[] {"paused", "PAUSED", "nope", "  ", null}) {
            for (AnnounceKind kind : AnnounceKind.values()) {
                FakeHost host = new FakeHost();
                AudioFocusAnnounceGuard guard = new AudioFocusAnnounceGuard(host, audit::add);
                FocusAction action = guard.beginAnnouncement("p-" + kind, kind, pausedWire);
                assertEquals(pausedWire + " " + kind, FocusAction.REFUSED_MODE_QUIET_OR_PAUSED, action);
                assertEquals(0, host.duck + host.exclusive + host.abandon + host.callChecks + host.mediaChecks);
                assertNull(guard.activeAnnouncementId());
            }
        }
        for (String quietWire : new String[] {"quiet", "QUIET"}) {
            FakeHost alerts = new FakeHost();
            AudioFocusAnnounceGuard quiet = new AudioFocusAnnounceGuard(alerts, audit::add);
            assertEquals(
                    FocusAction.REFUSED_MODE_QUIET_OR_PAUSED,
                    quiet.beginAnnouncement("q-alert", AnnounceKind.SHORT_ALERT, quietWire));
            assertEquals(
                    FocusAction.REFUSED_MODE_QUIET_OR_PAUSED,
                    quiet.beginAnnouncement("q-reply", AnnounceKind.SPOKEN_REPLY, quietWire));
            assertEquals(0, alerts.duck + alerts.exclusive + alerts.abandon + alerts.callChecks);

            FakeHost safety = new FakeHost();
            AudioFocusAnnounceGuard critical = new AudioFocusAnnounceGuard(safety, audit::add);
            assertEquals(
                    FocusAction.GRANTED_PAUSE_EXCLUSIVE,
                    critical.beginAnnouncement("q-safety", AnnounceKind.CRITICAL_SAFETY, quietWire));
            assertEquals(1, safety.exclusive);
            assertEquals(0, safety.duck);
            assertEquals("quiet", last(audit, AudioFocusAnnounceGuard.EVENT_BEGIN).get("mode"));
        }
        assertNoPcm(audit);
    }

    @Test
    public void hostFocusDenialDoesNotHoldAnnouncement() {
        List<Map<String, Object>> audit = new ArrayList<>();
        FakeHost host = new FakeHost();
        host.grantDuck = false;
        host.grantExclusive = false;
        AudioFocusAnnounceGuard guard = new AudioFocusAnnounceGuard(host, audit::add);

        assertEquals(
                FocusAction.REFUSED_FOCUS_DENIED,
                guard.beginAnnouncement("denied-duck", AnnounceKind.SHORT_ALERT, "full"));
        assertEquals(1, host.duck);
        assertEquals(0, host.exclusive);
        assertEquals(0, host.abandon);
        assertNull(guard.activeAnnouncementId());
        assertFalse(guard.focusHeld());
        Map<String, Object> refused = only(audit, AudioFocusAnnounceGuard.EVENT_REFUSED);
        assertEquals("REFUSED_FOCUS_DENIED", refused.get("action"));
        assertEquals(Boolean.FALSE, refused.get("mediaPlaying"));

        guard.finishAnnouncement("denied-duck");
        guard.abortAll();
        assertEquals(0, host.abandon);

        audit.clear();
        assertEquals(
                FocusAction.REFUSED_FOCUS_DENIED,
                guard.beginAnnouncement("denied-exclusive", AnnounceKind.CRITICAL_SAFETY, "full"));
        assertEquals(1, host.exclusive);
        assertEquals(0, host.abandon);
        assertEquals("REFUSED_FOCUS_DENIED", only(audit, AudioFocusAnnounceGuard.EVENT_REFUSED).get("action"));

        host.grantDuck = true;
        assertEquals(FocusAction.GRANTED_DUCK, guard.beginAnnouncement("later", AnnounceKind.SHORT_ALERT, "full"));
        assertTrue(guard.focusHeld());
        assertEquals(0, host.abandon);
    }

    @Test
    public void rollingWindowEvictsAndZeroesFramesOlderThanThirtySeconds() {
        assertEquals(30_000L, PlaybackCaptureRingBuffer.MAX_WINDOW_MS);
        List<Map<String, Object>> audit = new ArrayList<>();
        PlaybackCaptureRingBuffer buffer = new PlaybackCaptureRingBuffer(audit::add);
        long t0 = 5_000L;
        byte[] older = new byte[] {11, 12, 13, 14};
        byte[] boundary = new byte[] {21, 22, 23, 24};
        assertTrue(buffer.ingest(new Frame(t0, "com.example.player", true, older), t0));
        byte[] storedOld = buffer.bufferedFrames().get(0).pcmBytes;
        assertNotSame(older, storedOld);
        older[0] = 99;
        assertEquals(11, storedOld[0]);

        long atBoundary = t0 + PlaybackCaptureRingBuffer.MAX_WINDOW_MS;
        assertTrue(buffer.ingest(new Frame(atBoundary, "com.example.player", true, boundary), atBoundary));
        assertEquals(2, buffer.storedFrameCount());
        byte[] storedBoundary = buffer.bufferedFrames().get(1).pcmBytes;

        long justPast = atBoundary + 1;
        byte[] fresh = new byte[] {31, 32};
        assertTrue(buffer.ingest(new Frame(justPast, "com.example.player", true, fresh), justPast));
        assertArrayEquals(new byte[] {0, 0, 0, 0}, storedOld);
        assertArrayEquals(boundary, storedBoundary);
        assertEquals(2, buffer.storedFrameCount());
        assertEquals(atBoundary, buffer.bufferedFrames().get(0).capturedAtMs);
        assertEquals(justPast, buffer.bufferedFrames().get(1).capturedAtMs);
        assertEquals(boundary.length + fresh.length, buffer.storedBytes());
        assertTrue(PlaybackCaptureRingBuffer.withinWindow(atBoundary, justPast));
        assertFalse(PlaybackCaptureRingBuffer.withinWindow(t0, justPast));
        // Already-expired frames are never stored.
        assertFalse(buffer.ingest(new Frame(t0, "com.example.player", true, new byte[] {41, 42}), justPast));
        assertEquals(2, buffer.storedFrameCount());
    }

    @Test
    public void maxBytesCapDropsAndZeroesOldestFrames() {
        assertEquals(2 * 1024 * 1024, PlaybackCaptureRingBuffer.DEFAULT_MAX_BYTES);
        List<Map<String, Object>> audit = new ArrayList<>();
        PlaybackCaptureRingBuffer buffer = new PlaybackCaptureRingBuffer(5, audit::add);
        assertEquals(5, buffer.maxBytes());
        byte[] first = new byte[] {1, 1};
        byte[] second = new byte[] {2, 2};
        byte[] third = new byte[] {3, 3, 3, 3};
        assertTrue(buffer.ingest(new Frame(10L, "com.example.player", true, first), 10L));
        assertTrue(buffer.ingest(new Frame(20L, "com.example.player", true, second), 20L));
        byte[] storedFirst = buffer.bufferedFrames().get(0).pcmBytes;
        byte[] storedSecond = buffer.bufferedFrames().get(1).pcmBytes;

        // 4 + 4 would exceed 5, so both older frames are wiped before the newest is kept.
        assertTrue(buffer.ingest(new Frame(30L, "com.example.player", true, third), 30L));
        assertArrayEquals(new byte[] {0, 0}, storedFirst);
        assertArrayEquals(new byte[] {0, 0}, storedSecond);
        assertEquals(1, buffer.storedFrameCount());
        assertEquals(30L, buffer.bufferedFrames().get(0).capturedAtMs);
        assertEquals(4, buffer.storedBytes());
        assertArrayEquals(third, buffer.bufferedFrames().get(0).pcmBytes);

        byte[] kept = buffer.bufferedFrames().get(0).pcmBytes;
        assertFalse(buffer.ingest(new Frame(40L, "com.example.player", true, new byte[6]), 40L));
        assertEquals(1, buffer.storedFrameCount());
        assertArrayEquals(third, kept);
        assertEquals(0, buffer.optOutSkippedCount());
        Map<String, Object> oversize = last(audit, PlaybackCaptureRingBuffer.EVENT_REJECTED_OVERSIZE);
        assertEquals(6L, num(oversize.get("byteLength")));
        assertNoPcm(audit);
    }

    @Test
    public void optOutAppsStoreNothingAndIncrementSkipped() {
        List<Map<String, Object>> audit = new ArrayList<>();
        PlaybackCaptureRingBuffer buffer = new PlaybackCaptureRingBuffer(audit::add);
        byte[] bank = new byte[] {5, 6, 7, 8};
        byte[] drm = new byte[] {9, 9, 9};
        assertFalse(buffer.ingest(new Frame(1L, "com.example.bank", false, bank), 1L));
        assertEquals(0, buffer.storedBytes());
        assertEquals(0, buffer.storedFrameCount());
        assertEquals(1L, buffer.optOutSkippedCount());
        assertArrayEquals(new byte[] {5, 6, 7, 8}, bank);
        Map<String, Object> skipped = only(audit, PlaybackCaptureRingBuffer.EVENT_SKIPPED_OPT_OUT);
        assertEquals("com.example.bank", skipped.get("sourcePackage"));
        assertEquals(4L, num(skipped.get("byteLength")));
        assertEquals(0L, num(skipped.get("storedBytes")));
        assertNoPcm(skipped);

        assertFalse(buffer.ingest(new Frame(2L, "com.example.drm", false, drm), 2L));
        assertEquals(2L, buffer.optOutSkippedCount());
        assertEquals(0, buffer.storedBytes());

        byte[] allowed = new byte[] {1, 2};
        assertTrue(buffer.ingest(new Frame(3L, "com.example.player", true, allowed), 3L));
        assertEquals(1, buffer.storedFrameCount());
        assertEquals(2, buffer.storedBytes());
        assertEquals("com.example.player", buffer.bufferedFrames().get(0).sourcePackage);
        assertTrue(buffer.bufferedFrames().get(0).allowPlaybackCapture);
        assertNoPcm(audit);
    }

    @Test
    public void zeroAndClearWipesStoredArrays() {
        List<Map<String, Object>> audit = new ArrayList<>();
        PlaybackCaptureRingBuffer buffer = new PlaybackCaptureRingBuffer(audit::add);
        assertTrue(buffer.ingest(new Frame(1L, "com.example.player", true, new byte[] {4, 5, 6}), 1L));
        assertTrue(buffer.ingest(new Frame(2L, "com.example.player", true, new byte[] {7, 8}), 2L));
        byte[] first = buffer.bufferedFrames().get(0).pcmBytes;
        byte[] second = buffer.bufferedFrames().get(1).pcmBytes;

        buffer.zeroAndClear();
        assertEquals(0, buffer.storedFrameCount());
        assertEquals(0, buffer.storedBytes());
        assertTrue(buffer.bufferedFrames().isEmpty());
        assertArrayEquals(new byte[] {0, 0, 0}, first);
        assertArrayEquals(new byte[] {0, 0}, second);
        Map<String, Object> cleared = only(audit, PlaybackCaptureRingBuffer.EVENT_CLEARED);
        assertEquals(2L, num(cleared.get("frameCount")));
        assertEquals(5L, num(cleared.get("bytesWiped")));
        assertNoPcm(cleared);

        buffer.zeroAndClear();
        assertEquals(0, buffer.storedFrameCount());
        assertEquals(0L, num(last(audit, PlaybackCaptureRingBuffer.EVENT_CLEARED).get("frameCount")));
    }

    @Test
    public void refusesBackgroundPassiveUnconditionally() {
        List<Map<String, Object>> audit = new ArrayList<>();
        PlaybackCaptureRingBuffer buffer = loaded(audit, 1_000L, new byte[] {1, 2, 3, 4});
        for (boolean explicit : new boolean[] {true, false}) {
            for (String mode : new String[] {"full", "quiet", "paused"}) {
                audit.clear();
                List<Frame> out = buffer.snapshotForEgress(
                        1_000L, explicit, EgressTarget.BACKGROUND_PASSIVE, "nowhere", mode);
                assertTrue(out.isEmpty());
                Map<String, Object> refused = only(audit, PlaybackCaptureRingBuffer.EVENT_EGRESS_REFUSED);
                assertEquals(PlaybackCaptureRingBuffer.REASON_BACKGROUND_PASSIVE, refused.get("reason"));
                assertEquals(0L, num(refused.get("frameCount")));
                assertEquals(0L, num(refused.get("totalBytes")));
                assertEquals("BACKGROUND_PASSIVE", refused.get("targetKind"));
                assertNoPcm(refused);
            }
        }
        assertEquals(1, buffer.storedFrameCount());
        assertEquals(4, buffer.storedBytes());

        PlaybackCaptureRingBuffer empty = new PlaybackCaptureRingBuffer(audit::add);
        audit.clear();
        List<Frame> denied = empty.snapshotForEgress(
                1_000L, true, EgressTarget.BACKGROUND_PASSIVE, "nowhere", "paused");
        assertTrue(denied.isEmpty());
        assertEquals(
                PlaybackCaptureRingBuffer.REASON_BACKGROUND_PASSIVE,
                only(audit, PlaybackCaptureRingBuffer.EVENT_EGRESS_REFUSED).get("reason"));
    }

    @Test
    public void refusesCloudWithoutExplicitOwnerRequest() {
        List<Map<String, Object>> audit = new ArrayList<>();
        PlaybackCaptureRingBuffer buffer = loaded(audit, 2_000L, new byte[] {8, 8, 8});
        audit.clear();
        List<Frame> out = buffer.snapshotForEgress(
                2_000L, false, EgressTarget.CLOUD_EXPLICIT_OWNER, "song-id.example", "full");
        assertTrue(out.isEmpty());
        Map<String, Object> refused = only(audit, PlaybackCaptureRingBuffer.EVENT_EGRESS_REFUSED);
        assertEquals(PlaybackCaptureRingBuffer.REASON_OWNER_REQUEST_REQUIRED, refused.get("reason"));
        assertEquals(Boolean.FALSE, refused.get("explicitOwnerRequest"));
        assertEquals("CLOUD_EXPLICIT_OWNER", refused.get("targetKind"));
        assertEquals(0L, num(refused.get("totalBytes")));
        assertNoPcm(refused);
        assertEquals(1, buffer.storedFrameCount());
        assertArrayEquals(new byte[] {8, 8, 8}, buffer.bufferedFrames().get(0).pcmBytes);
    }

    @Test
    public void refusesEgressInQuietAndPaused() {
        List<Map<String, Object>> audit = new ArrayList<>();
        PlaybackCaptureRingBuffer buffer = loaded(audit, 3_000L, new byte[] {1, 1});
        for (String mode : new String[] {"quiet", "QUIET", "paused", "Paused", "unknown-mode"}) {
            audit.clear();
            List<Frame> local = buffer.snapshotForEgress(3_000L, true, EgressTarget.ON_DEVICE_LOCAL, "local", mode);
            assertTrue(local.isEmpty());
            Map<String, Object> refused = only(audit, PlaybackCaptureRingBuffer.EVENT_EGRESS_REFUSED);
            assertEquals(PlaybackCaptureRingBuffer.REASON_MODE_NOT_FULL, refused.get("reason"));
            assertNoPcm(refused);

            audit.clear();
            List<Frame> cloud = buffer.snapshotForEgress(
                    3_000L, true, EgressTarget.CLOUD_EXPLICIT_OWNER, "song-id.example", mode);
            assertTrue(cloud.isEmpty());
            assertEquals(
                    PlaybackCaptureRingBuffer.REASON_MODE_NOT_FULL,
                    only(audit, PlaybackCaptureRingBuffer.EVENT_EGRESS_REFUSED).get("reason"));
        }
        assertEquals(1, buffer.storedFrameCount());
        assertArrayEquals(new byte[] {1, 1}, buffer.bufferedFrames().get(0).pcmBytes);
    }

    @Test
    public void allowsOnDeviceAndExplicitCloudWithinThirtySeconds() {
        List<Map<String, Object>> audit = new ArrayList<>();
        PlaybackCaptureRingBuffer buffer = new PlaybackCaptureRingBuffer(audit::add);
        long now = 100_000L;
        long expiredAt = now - PlaybackCaptureRingBuffer.MAX_WINDOW_MS - 1;
        long edgeAt = now - PlaybackCaptureRingBuffer.MAX_WINDOW_MS;
        long recentAt = now - 1_000L;
        byte[] expired = new byte[] {1, 1, 1};
        byte[] edge = new byte[] {2, 2};
        byte[] recent = new byte[] {3, 3, 3, 3};
        assertTrue(buffer.ingest(new Frame(expiredAt, "com.example.player", true, expired), expiredAt));
        assertTrue(buffer.ingest(new Frame(edgeAt, "com.example.player", true, edge), edgeAt));
        assertTrue(buffer.ingest(new Frame(recentAt, "com.example.radio", true, recent), recentAt));
        byte[] storedExpired = buffer.bufferedFrames().get(0).pcmBytes;
        audit.clear();

        List<Frame> local = buffer.snapshotForEgress(now, false, EgressTarget.ON_DEVICE_LOCAL, "on-device", "full");
        assertEquals(2, local.size());
        assertEquals(edgeAt, local.get(0).capturedAtMs);
        assertEquals(recentAt, local.get(1).capturedAtMs);
        assertArrayEquals(edge, local.get(0).pcmBytes);
        assertArrayEquals(recent, local.get(1).pcmBytes);
        assertNotSame(buffer.bufferedFrames().get(0).pcmBytes, local.get(0).pcmBytes);
        assertArrayEquals(new byte[] {0, 0, 0}, storedExpired);
        try {
            local.add(new Frame(now, "com.example.player", true, new byte[] {9}));
            fail("snapshot list must be immutable");
        } catch (UnsupportedOperationException expected) {
            // List.copyOf
        }
        Map<String, Object> allowed = only(audit, PlaybackCaptureRingBuffer.EVENT_EGRESS_ALLOWED);
        assertEquals(2L, num(allowed.get("frameCount")));
        assertEquals(edge.length + recent.length, num(allowed.get("totalBytes")));
        assertEquals(PlaybackCaptureRingBuffer.MAX_WINDOW_MS, num(allowed.get("windowMs")));
        assertEquals("ON_DEVICE_LOCAL", allowed.get("targetKind"));
        assertEquals("on-device", allowed.get("targetHost"));
        assertEquals(Boolean.FALSE, allowed.get("explicitOwnerRequest"));
        assertEquals("full", allowed.get("mode"));
        assertNoPcm(allowed);

        local.get(0).pcmBytes[0] = 77;
        assertEquals(2, buffer.bufferedFrames().get(0).pcmBytes[0]);

        audit.clear();
        List<Frame> cloud = buffer.snapshotForEgress(
                now, true, EgressTarget.CLOUD_EXPLICIT_OWNER, "song-id.example", "full");
        assertEquals(2, cloud.size());
        assertArrayEquals(new byte[] {2, 2}, cloud.get(0).pcmBytes);
        Map<String, Object> cloudAudit = only(audit, PlaybackCaptureRingBuffer.EVENT_EGRESS_ALLOWED);
        assertEquals("CLOUD_EXPLICIT_OWNER", cloudAudit.get("targetKind"));
        assertEquals(Boolean.TRUE, cloudAudit.get("explicitOwnerRequest"));
        assertEquals(2L, num(cloudAudit.get("frameCount")));
        assertEquals(6L, num(cloudAudit.get("totalBytes")));
        assertEquals(30_000L, num(cloudAudit.get("windowMs")));
        assertNoPcm(cloudAudit);

        byte[] edgeLive = buffer.bufferedFrames().get(0).pcmBytes;
        byte[] recentLive = buffer.bufferedFrames().get(1).pcmBytes;
        buffer.zeroAndClear();
        assertArrayEquals(new byte[] {0, 0}, edgeLive);
        assertArrayEquals(new byte[] {0, 0, 0, 0}, recentLive);
        // The caller's snapshot is a clone, so the wipe does not blank an egress already handed out.
        assertArrayEquals(new byte[] {77, 2}, local.get(0).pcmBytes);
        assertArrayEquals(recent, local.get(1).pcmBytes);

        audit.clear();
        List<Frame> afterClear = buffer.snapshotForEgress(now, true, EgressTarget.ON_DEVICE_LOCAL, "on-device", "full");
        assertTrue(afterClear.isEmpty());
        assertEquals(
                PlaybackCaptureRingBuffer.REASON_EMPTY,
                only(audit, PlaybackCaptureRingBuffer.EVENT_EGRESS_REFUSED).get("reason"));
    }

    private static PlaybackCaptureRingBuffer loaded(List<Map<String, Object>> audit, long at, byte[] pcm) {
        PlaybackCaptureRingBuffer buffer = new PlaybackCaptureRingBuffer(audit::add);
        assertTrue(buffer.ingest(new Frame(at, "com.example.player", true, pcm), at));
        return buffer;
    }

    private static Map<String, Object> only(List<Map<String, Object>> audit, String event) {
        Map<String, Object> found = null;
        int count = 0;
        for (Map<String, Object> line : audit) {
            if (event.equals(line.get("event"))) {
                found = line;
                count++;
            }
        }
        assertEquals(event, 1, count);
        assertNotNull(found);
        return found;
    }

    private static Map<String, Object> last(List<Map<String, Object>> audit, String event) {
        Map<String, Object> found = null;
        for (Map<String, Object> line : audit) {
            if (event.equals(line.get("event"))) {
                found = line;
            }
        }
        assertNotNull(event, found);
        return found;
    }

    private static long num(Object value) {
        return ((Number) value).longValue();
    }

    private static void assertNoPcm(List<Map<String, Object>> audit) {
        for (Map<String, Object> line : audit) {
            assertNoPcm(line);
        }
    }

    private static void assertNoPcm(Map<String, Object> line) {
        for (Map.Entry<String, Object> entry : line.entrySet()) {
            assertFalse(entry.getKey(), entry.getValue() instanceof byte[]);
            String key = entry.getKey().toLowerCase(Locale.ROOT);
            assertFalse(key, key.contains("pcm") || key.contains("sample"));
            if (entry.getValue() instanceof List<?> list) {
                for (Object item : list) {
                    assertFalse(item instanceof byte[]);
                    assertFalse(item instanceof Frame);
                }
            }
        }
    }
}
