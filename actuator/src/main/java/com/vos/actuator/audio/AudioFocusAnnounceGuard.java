package com.vos.actuator.audio;

import com.vos.actuator.mode.AgentMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Announce-window audio-focus guard (M4-AUD-01, refs #187, #4).
 *
 * <p>Holds transient focus for one VOS ANNOUNCE utterance and releases it exactly once so ducked
 * or paused media resumes. A third-party announcement cannot take the window while one is active.
 * Pure JVM: the Android {@code AudioManager} stays behind {@link AudioFocusHost}. No disk, no
 * network.
 *
 * <ul>
 *   <li>{@link AgentMode#PAUSED} refuses every announcement.</li>
 *   <li>{@link AgentMode#QUIET} refuses {@link AnnounceKind#SHORT_ALERT} and
 *       {@link AnnounceKind#SPOKEN_REPLY}. {@link AnnounceKind#CRITICAL_SAFETY} is the only kind
 *       that may speak.</li>
 *   <li>An unknown wire mode fails closed the same way ({@code fromWire} returns null).</li>
 *   <li>An active voice call is never interrupted: no focus request and no abandon.</li>
 *   <li>{@link AnnounceKind#SHORT_ALERT} ducks. {@link AnnounceKind#SPOKEN_REPLY} and
 *       {@link AnnounceKind#CRITICAL_SAFETY} take transient exclusive focus (media pauses).</li>
 * </ul>
 */
public final class AudioFocusAnnounceGuard {
    /** Begin that acquired focus. */
    public static final String EVENT_BEGIN = "announce.begin";
    /** Begin that did not acquire focus. */
    public static final String EVENT_REFUSED = "announce.refused";
    /** {@link #finishAnnouncement} result. {@code abandoned} is true only when focus was released. */
    public static final String EVENT_FINISHED = "announce.finished";
    /** {@link #abortAll} result. {@code abandoned} is true only when focus was released. */
    public static final String EVENT_ABORTED = "announce.aborted";

    /**
     * Platform seam. Production binds {@code AudioManager} / telecom; tests bind a fake.
     * Focus methods are the only ones that change what the device is playing.
     */
    public interface AudioFocusHost {
        /** {@code AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK}. Returns false when the platform denies it. */
        boolean requestTransientDuck();

        /** {@code AUDIOFOCUS_GAIN_TRANSIENT} (exclusive). Returns false when the platform denies it. */
        boolean requestTransientExclusive();

        /** Drops the focus this guard acquired. Must be safe to call only while we hold it. */
        void abandonFocus();

        /** A media session is playing now. Recorded on grant; does not change the focus decision. */
        boolean activeMediaPlaying();

        /** Telephony or another app's VoIP call owns audio. */
        boolean inVoiceCall();
    }

    public enum AnnounceKind {
        SHORT_ALERT,
        SPOKEN_REPLY,
        CRITICAL_SAFETY
    }

    public enum FocusAction {
        GRANTED_DUCK,
        GRANTED_PAUSE_EXCLUSIVE,
        REFUSED_MODE_QUIET_OR_PAUSED,
        REFUSED_IN_CALL,
        REFUSED_OVERLAP,
        REFUSED_FOCUS_DENIED
    }

    private final AudioFocusHost host;
    private final Consumer<Map<String, Object>> audit;

    private String activeAnnouncementId;
    private AnnounceKind activeKind;
    /** True only after a host grant. Release paths consult this so abandon runs at most once. */
    private boolean focusHeld;

    public AudioFocusAnnounceGuard(AudioFocusHost host, Consumer<Map<String, Object>> audit) {
        this.host = Objects.requireNonNull(host, "host");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public synchronized String activeAnnouncementId() {
        return activeAnnouncementId;
    }

    public synchronized AnnounceKind activeKind() {
        return activeKind;
    }

    public synchronized boolean focusHeld() {
        return focusHeld;
    }

    /**
     * Opens the announce window for {@code announcementId}, or refuses without changing focus.
     * The id is the caller's utterance id; only a matching {@link #finishAnnouncement} releases it.
     */
    public synchronized FocusAction beginAnnouncement(
            String announcementId, AnnounceKind kind, String agentModeWire) {
        Objects.requireNonNull(announcementId, "announcementId");
        Objects.requireNonNull(kind, "kind");
        AgentMode mode = AgentMode.fromWire(agentModeWire);
        if (refusedByMode(mode, kind)) {
            emitRefusal(announcementId, kind, mode, agentModeWire, FocusAction.REFUSED_MODE_QUIET_OR_PAUSED);
            return FocusAction.REFUSED_MODE_QUIET_OR_PAUSED;
        }
        // Call check before any focus request. Do not abandon focus we do not hold.
        if (host.inVoiceCall()) {
            emitRefusal(announcementId, kind, mode, agentModeWire, FocusAction.REFUSED_IN_CALL);
            return FocusAction.REFUSED_IN_CALL;
        }
        if (activeAnnouncementId != null) {
            emitRefusal(announcementId, kind, mode, agentModeWire, FocusAction.REFUSED_OVERLAP);
            return FocusAction.REFUSED_OVERLAP;
        }
        boolean mediaPlaying = host.activeMediaPlaying();
        boolean exclusive = kind != AnnounceKind.SHORT_ALERT;
        boolean granted = exclusive ? host.requestTransientExclusive() : host.requestTransientDuck();
        if (!granted) {
            emitRefusal(announcementId, kind, mode, agentModeWire, FocusAction.REFUSED_FOCUS_DENIED, mediaPlaying);
            return FocusAction.REFUSED_FOCUS_DENIED;
        }
        FocusAction action = exclusive ? FocusAction.GRANTED_PAUSE_EXCLUSIVE : FocusAction.GRANTED_DUCK;
        activeAnnouncementId = announcementId;
        activeKind = kind;
        focusHeld = true;
        Map<String, Object> line = event(EVENT_BEGIN);
        line.put("announcementId", announcementId);
        line.put("kind", kind.name());
        line.put("action", action.name());
        line.put("mode", mode.wireValue());
        line.put("agentModeWire", clip(agentModeWire));
        line.put("mediaPlaying", mediaPlaying);
        line.put("focusHeld", true);
        audit.accept(line);
        return action;
    }

    /**
     * Ends the announcement {@code announcementId} owns. Abandons focus once when the id matches
     * the active window. A mismatch, a second finish, or a finish after {@link #abortAll} does not
     * touch focus, so an in-call refusal cannot drop someone else's audio.
     */
    public synchronized boolean finishAnnouncement(String announcementId) {
        Objects.requireNonNull(announcementId, "announcementId");
        if (activeAnnouncementId == null || !activeAnnouncementId.equals(announcementId)) {
            Map<String, Object> line = event(EVENT_FINISHED);
            line.put("announcementId", announcementId);
            line.put("matched", false);
            line.put("abandoned", false);
            line.put("focusHeld", focusHeld);
            audit.accept(line);
            return false;
        }
        return abandonOnce(EVENT_FINISHED, announcementId, true);
    }

    /**
     * Drops the active window, whatever its id is. Abandons focus once if this guard holds it.
     * Idle, refused, and repeated aborts do not call the host.
     */
    public synchronized void abortAll() {
        if (!focusHeld) {
            Map<String, Object> line = event(EVENT_ABORTED);
            line.put("announcementId", activeAnnouncementId == null ? "" : activeAnnouncementId);
            line.put("abandoned", false);
            line.put("focusHeld", false);
            audit.accept(line);
            return;
        }
        abandonOnce(EVENT_ABORTED, activeAnnouncementId, true);
    }

    private boolean abandonOnce(String eventName, String announcementId, boolean matched) {
        String id = announcementId == null ? "" : announcementId;
        String kind = activeKind == null ? "" : activeKind.name();
        // Clear before the host call so a re-entrant abort cannot abandon twice.
        activeAnnouncementId = null;
        activeKind = null;
        focusHeld = false;
        try {
            host.abandonFocus();
        } finally {
            Map<String, Object> line = event(eventName);
            line.put("announcementId", id);
            line.put("kind", kind);
            line.put("matched", matched);
            line.put("abandoned", true);
            line.put("focusHeld", false);
            audit.accept(line);
        }
        return true;
    }

    private static boolean refusedByMode(AgentMode mode, AnnounceKind kind) {
        if (mode == null || mode == AgentMode.PAUSED) {
            return true;
        }
        return mode == AgentMode.QUIET && kind != AnnounceKind.CRITICAL_SAFETY;
    }

    private void emitRefusal(
            String announcementId, AnnounceKind kind, AgentMode mode, String agentModeWire, FocusAction action) {
        emitRefusal(announcementId, kind, mode, agentModeWire, action, null);
    }

    private void emitRefusal(
            String announcementId,
            AnnounceKind kind,
            AgentMode mode,
            String agentModeWire,
            FocusAction action,
            Boolean mediaPlaying) {
        Map<String, Object> line = event(EVENT_REFUSED);
        line.put("announcementId", announcementId);
        line.put("kind", kind.name());
        line.put("action", action.name());
        line.put("mode", mode == null ? "unknown" : mode.wireValue());
        line.put("agentModeWire", clip(agentModeWire));
        line.put("focusHeld", focusHeld);
        if (mediaPlaying != null) {
            line.put("mediaPlaying", mediaPlaying);
        }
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
