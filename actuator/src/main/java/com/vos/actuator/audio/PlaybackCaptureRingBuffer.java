package com.vos.actuator.audio;

import com.vos.actuator.mode.AgentMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * RAM-only rolling playback-capture buffer (M4-AUD-04 #190, M4-AUD-05 #191, refs #4).
 *
 * <p>Keeps at most {@link #MAX_WINDOW_MS} of PCM and at most {@code maxBytes} of it. Bytes live
 * only in this process: no file path, no stream, no disk. Opt-out apps
 * ({@code allowPlaybackCapture == false}, the {@code ALLOW_CAPTURE_BY_NONE} case) are not stored.
 * Egress of the bytes is a separate decision from storage. Background passive upload is always
 * refused. Cloud egress needs an explicit owner request in the same turn ("what song is this?").
 * Quiet, Paused, and unknown modes refuse. Audit lines carry lengths and decisions, never PCM.
 *
 * <p>Call {@link #zeroAndClear()} on the transition to Quiet or Paused and on screen lock.
 * {@link #snapshotForEgress} does not wipe on refusal; the caller owns that transition.
 */
public final class PlaybackCaptureRingBuffer {
    /** Rolling window. A frame is kept while {@code nowMs - capturedAtMs <= MAX_WINDOW_MS}. */
    public static final long MAX_WINDOW_MS = 30_000L;

    /** Default RAM cap (2 MiB). Older frames are wiped first when a new one would exceed it. */
    public static final int DEFAULT_MAX_BYTES = 2 * 1024 * 1024;

    public static final String EVENT_SKIPPED_OPT_OUT = "playback_capture.skipped_opt_out";
    public static final String EVENT_EGRESS_ALLOWED = "playback_capture.egress_allowed";
    public static final String EVENT_EGRESS_REFUSED = "playback_capture.egress_refused";
    public static final String EVENT_CLEARED = "playback_capture.cleared";
    public static final String EVENT_REJECTED_OVERSIZE = "playback_capture.rejected_oversize";

    public static final String REASON_BACKGROUND_PASSIVE = "background_passive";
    public static final String REASON_OWNER_REQUEST_REQUIRED = "owner_request_required";
    public static final String REASON_MODE_NOT_FULL = "mode_not_full";
    public static final String REASON_EMPTY = "empty";

    /**
     * Where a snapshot would go. {@link #ON_DEVICE_LOCAL} stays on the phone.
     * {@link #CLOUD_EXPLICIT_OWNER} may leave only after an explicit in-turn owner request.
     * {@link #BACKGROUND_PASSIVE} is never allowed.
     */
    public enum EgressTarget {
        ON_DEVICE_LOCAL,
        CLOUD_EXPLICIT_OWNER,
        BACKGROUND_PASSIVE
    }

    /**
     * One captured chunk. {@link #pcmBytes} is owned by whoever constructed the frame.
     * The ring stores its own clone and wipes that clone in place on eviction, expiry, or clear.
     * {@link #toString()} prints the length, not the samples.
     */
    public static final class Frame {
        public final long capturedAtMs;
        public final String sourcePackage;
        public final boolean allowPlaybackCapture;
        public final byte[] pcmBytes;

        public Frame(long capturedAtMs, String sourcePackage, boolean allowPlaybackCapture, byte[] pcmBytes) {
            this(capturedAtMs, sourcePackage, allowPlaybackCapture, pcmBytes, true);
        }

        private Frame(
                long capturedAtMs,
                String sourcePackage,
                boolean allowPlaybackCapture,
                byte[] pcmBytes,
                boolean clone) {
            if (pcmBytes == null) {
                throw new NullPointerException("pcmBytes");
            }
            this.capturedAtMs = capturedAtMs;
            this.sourcePackage = sourcePackage == null ? "" : sourcePackage;
            this.allowPlaybackCapture = allowPlaybackCapture;
            this.pcmBytes = clone ? pcmBytes.clone() : pcmBytes;
        }

        private static Frame adopt(long capturedAtMs, String sourcePackage, boolean allowPlaybackCapture, byte[] owned) {
            return new Frame(capturedAtMs, sourcePackage, allowPlaybackCapture, owned, false);
        }

        @Override
        public String toString() {
            return "Frame{capturedAtMs=" + capturedAtMs
                    + ", sourcePackage=" + sourcePackage
                    + ", allowPlaybackCapture=" + allowPlaybackCapture
                    + ", pcmBytes=" + pcmBytes.length + " bytes}";
        }
    }

    private final Consumer<Map<String, Object>> audit;
    private final int maxBytes;
    private final ArrayDeque<Frame> frames = new ArrayDeque<>();
    private long storedBytes;
    private long optOutSkippedCount;

    public PlaybackCaptureRingBuffer(Consumer<Map<String, Object>> audit) {
        this(DEFAULT_MAX_BYTES, audit);
    }

    public PlaybackCaptureRingBuffer(int maxBytes, Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes");
        }
        this.maxBytes = maxBytes;
    }

    public int maxBytes() {
        return maxBytes;
    }

    public synchronized long storedBytes() {
        return storedBytes;
    }

    public synchronized int storedFrameCount() {
        return frames.size();
    }

    public synchronized long optOutSkippedCount() {
        return optOutSkippedCount;
    }

    /** Live frames in capture order. The list is a snapshot; the byte arrays are the stored ones. */
    public synchronized List<Frame> bufferedFrames() {
        return List.copyOf(frames);
    }

    /**
     * Copies {@code frame} into the ring when capture is allowed and the chunk fits.
     * Rolls off anything older than the window at {@code nowMs} before accepting the new chunk.
     * Returns false when the app opted out, the chunk is larger than {@code maxBytes}, or it was
     * empty of capacity after eviction. Opt-out audio is not copied into the ring.
     */
    public synchronized boolean ingest(Frame frame, long nowMs) {
        Objects.requireNonNull(frame, "frame");
        evictExpired(nowMs);
        if (!frame.allowPlaybackCapture) {
            optOutSkippedCount++;
            Map<String, Object> line = event(EVENT_SKIPPED_OPT_OUT);
            line.put("sourcePackage", clip(frame.sourcePackage));
            line.put("capturedAtMs", frame.capturedAtMs);
            line.put("byteLength", frame.pcmBytes.length);
            line.put("storedBytes", storedBytes);
            audit.accept(line);
            return false;
        }
        if (!withinWindow(frame.capturedAtMs, nowMs)) {
            return false;
        }
        byte[] copy = frame.pcmBytes.clone();
        boolean stored = false;
        try {
            if (copy.length > maxBytes) {
                Map<String, Object> line = event(EVENT_REJECTED_OVERSIZE);
                line.put("byteLength", copy.length);
                line.put("maxBytes", maxBytes);
                line.put("sourcePackage", clip(frame.sourcePackage));
                audit.accept(line);
                return false;
            }
            while (storedBytes + copy.length > maxBytes && !frames.isEmpty()) {
                dropOldest();
            }
            if (storedBytes + copy.length > maxBytes) {
                return false;
            }
            frames.addLast(Frame.adopt(frame.capturedAtMs, frame.sourcePackage, true, copy));
            storedBytes += copy.length;
            stored = true;
            return true;
        } finally {
            if (!stored) {
                Arrays.fill(copy, (byte) 0);
            }
        }
    }

    /**
     * Copies non-expired frames for an egress attempt, or returns an empty list when the policy
     * refuses. Refused calls do not include PCM. Allowed calls return an immutable list of new
     * frames whose samples are clones, so a later {@link #zeroAndClear} does not wipe the copy
     * the caller is already using.
     *
     * @param explicitOwnerRequest true only for an in-turn owner ask (for example "what song is this?")
     * @param targetHost destination label for the audit; never interpreted as a place to open
     * @param agentModeWire {@link AgentMode#fromWire} value; only {@code full} may egress
     */
    public synchronized List<Frame> snapshotForEgress(
            long nowMs,
            boolean explicitOwnerRequest,
            EgressTarget targetKind,
            String targetHost,
            String agentModeWire) {
        Objects.requireNonNull(targetKind, "targetKind");
        evictExpired(nowMs);
        AgentMode mode = AgentMode.fromWire(agentModeWire);
        if (targetKind == EgressTarget.BACKGROUND_PASSIVE) {
            auditEgressRefused(REASON_BACKGROUND_PASSIVE, targetKind, targetHost, explicitOwnerRequest, mode);
            return List.of();
        }
        if (targetKind == EgressTarget.CLOUD_EXPLICIT_OWNER && !explicitOwnerRequest) {
            auditEgressRefused(
                    REASON_OWNER_REQUEST_REQUIRED, targetKind, targetHost, explicitOwnerRequest, mode);
            return List.of();
        }
        if (mode != AgentMode.FULL) {
            auditEgressRefused(REASON_MODE_NOT_FULL, targetKind, targetHost, explicitOwnerRequest, mode);
            return List.of();
        }
        List<Frame> eligible = new ArrayList<>();
        for (Frame frame : frames) {
            if (!frame.allowPlaybackCapture || !withinWindow(frame.capturedAtMs, nowMs)) {
                continue;
            }
            eligible.add(frame);
        }
        if (eligible.isEmpty()) {
            auditEgressRefused(REASON_EMPTY, targetKind, targetHost, explicitOwnerRequest, mode);
            return List.of();
        }
        List<Frame> copies = new ArrayList<>(eligible.size());
        long totalBytes = 0L;
        for (Frame frame : eligible) {
            Frame copy = new Frame(frame.capturedAtMs, frame.sourcePackage, frame.allowPlaybackCapture, frame.pcmBytes);
            copies.add(copy);
            totalBytes += copy.pcmBytes.length;
        }
        Map<String, Object> line = event(EVENT_EGRESS_ALLOWED);
        line.put("frameCount", copies.size());
        line.put("totalBytes", totalBytes);
        line.put("windowMs", MAX_WINDOW_MS);
        line.put("targetKind", targetKind.name());
        line.put("targetHost", clip(targetHost));
        line.put("explicitOwnerRequest", explicitOwnerRequest);
        line.put("mode", mode.wireValue());
        audit.accept(line);
        return List.copyOf(copies);
    }

    /** Wipes every stored sample and drops the frames. Safe to call when already empty. */
    public synchronized void zeroAndClear() {
        int frameCount = frames.size();
        long bytes = storedBytes;
        for (Frame frame : frames) {
            Arrays.fill(frame.pcmBytes, (byte) 0);
        }
        frames.clear();
        storedBytes = 0L;
        Map<String, Object> line = event(EVENT_CLEARED);
        line.put("frameCount", frameCount);
        line.put("bytesWiped", bytes);
        audit.accept(line);
    }

    private void evictExpired(long nowMs) {
        var it = frames.iterator();
        while (it.hasNext()) {
            Frame frame = it.next();
            if (!withinWindow(frame.capturedAtMs, nowMs)) {
                int length = frame.pcmBytes.length;
                Arrays.fill(frame.pcmBytes, (byte) 0);
                storedBytes -= length;
                it.remove();
            }
        }
    }

    private void dropOldest() {
        Frame oldest = null;
        for (Frame frame : frames) {
            if (oldest == null || frame.capturedAtMs < oldest.capturedAtMs) {
                oldest = frame;
            }
        }
        if (oldest == null) {
            return;
        }
        int length = oldest.pcmBytes.length;
        Arrays.fill(oldest.pcmBytes, (byte) 0);
        storedBytes -= length;
        frames.remove(oldest);
    }

    static boolean withinWindow(long capturedAtMs, long nowMs) {
        if (capturedAtMs > nowMs) {
            return true;
        }
        return nowMs - capturedAtMs <= MAX_WINDOW_MS;
    }

    private void auditEgressRefused(
            String reason,
            EgressTarget targetKind,
            String targetHost,
            boolean explicitOwnerRequest,
            AgentMode mode) {
        Map<String, Object> line = event(EVENT_EGRESS_REFUSED);
        line.put("reason", reason);
        line.put("frameCount", 0);
        line.put("totalBytes", 0L);
        line.put("windowMs", MAX_WINDOW_MS);
        line.put("targetKind", targetKind.name());
        line.put("targetHost", clip(targetHost));
        line.put("explicitOwnerRequest", explicitOwnerRequest);
        line.put("mode", mode == null ? "unknown" : mode.wireValue());
        audit.accept(line);
    }

    private static Map<String, Object> event(String name) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", name);
        return line;
    }

    private static String clip(String raw) {
        if (raw == null) {
            return "";
        }
        String clean = raw.replaceAll("[\\r\\n\\t]+", " ").trim();
        return clean.length() > 120 ? clean.substring(0, 120) : clean;
    }
}
