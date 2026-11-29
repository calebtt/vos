package com.vos.actuator;

import com.vos.actuator.audio.AudioFocusAnnounceGuard;
import com.vos.actuator.locked.WakeRoutePolicy;
import com.vos.actuator.sessionguard.AppAssistStopGuard;
import com.vos.actuator.wake.WakeAecController;
import com.vos.actuator.wake.WakeSettingsSchema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * The one component that decides what is heard, through which device, and who holds the mic
 * (§3.3). This is the M1 skeleton: IDLE → CAPTURE → CONVERSE → RESTORE → IDLE, with one audit
 * line per transition and RESTORE of everything a turn changed. ANNOUNCE is live through
 * {@link AudioFocusAnnounceGuard} (M4-AUD-01, #187) and APP_ASSIST through {@link AppAssistStopGuard}
 * (M4-AUD-09, #195); each is entered only from IDLE and returns to IDLE. Wake-word decisions combine
 * {@link WakeRoutePolicy} (#198) and {@link WakeAecController} (#199) in {@link #evaluateWake}.
 * NOTICE and HOLD's offline-only summon are declared but not reachable yet: a summon during a call
 * is refused.
 *
 * <p>Media: at the summon a playing session is paused explicitly through its MediaController and
 * recorded as {@code pausedPkg}; RESTORE resumes it only if this turn paused it and the owner did
 * not ask for a pause during the turn. If the owner did, a player that resumes itself after VOS
 * abandons focus (its transient-loss resume, ~100 ms later) is paused again: RESTORE re-checks at
 * {@link #RECHECK_MS} (the July bug, where an owner's "pause" was undone at turn end).
 */
public final class AudioPlane {
    public enum State { IDLE, CAPTURE, CONVERSE, NOTICE, ANNOUNCE, APP_ASSIST, HOLD, RESTORE }

    /** AudioManager / MediaSession operations, behind a seam for the JVM tests. */
    public interface Platform {
        /** A call (telephony or another app's VoIP) owns the audio mode. */
        boolean callActive();

        int mode();

        void setMode(int mode);

        /** Picks and sets the communication device (a headset if present, else the speaker); returns its type name. */
        String setCommunicationDevice();

        void clearCommunicationDevice();

        /** The input device the capture will use, for the audit line. */
        String inputDevice();

        boolean requestFocus();

        void abandonFocus();

        /** The package of a MediaSession that is playing now, or null (also when media control is not granted). */
        String playingMediaPackage();

        boolean pauseMedia(String pkg);

        boolean playMedia(String pkg);

        boolean isMediaPlaying(String pkg);

        /** Runs {@code task} after {@code delayMs} (RESTORE's media re-checks). */
        void schedule(Runnable task, long delayMs);
    }

    public interface Audit {
        void transition(Map<String, Object> line);
    }

    /**
     * One wake evaluation: the route and gate decision, and the wake-stream AEC configuration.
     * {@code aecDecision} is null when the route decision keeps the mic closed (no stream to configure).
     */
    public record WakeEvaluation(
            WakeRoutePolicy.WakeDecision routeDecision, WakeAecController.AecDecision aecDecision) {
        public WakeEvaluation {
            Objects.requireNonNull(routeDecision, "routeDecision");
        }

        public boolean micOpens() {
            return routeDecision.micOpens();
        }
    }

    /** {@code AudioManager.MODE_IN_COMMUNICATION}, kept here so the class stays free of android.* */
    static final int MODE_IN_COMMUNICATION = 3;
    /** {@code AudioManager} modes that mean a call: RINGTONE, IN_CALL, CALL_SCREENING, CALL_REDIRECT, COMMUNICATION_REDIRECT. */
    private static final int[] CALL_MODES = {1, 2, 4, 5, 6};
    static final long[] RECHECK_MS = {600, 2000};

    private final Platform platform;
    private final Audit audit;
    private State state = State.IDLE;
    private String turnId;
    private int savedMode;
    private boolean commDeviceSet;
    private String outDev;
    private String inDev;
    private boolean focusHeld;
    private String pausedPkg;
    private boolean ownerPausedMedia;
    /** The package a play that stood took back from the turn; a later pause re-pauses it. */
    private String ownerPlayedPkg;
    /** Bumped by every summon, so RESTORE's media re-checks never act after a later turn has begun. */
    private long epoch;

    private final AudioFocusAnnounceGuard announceGuard;
    private final AppAssistStopGuard appAssistGuard;
    private final WakeRoutePolicy wakeRoutePolicy;
    private final WakeAecController wakeAecController;

    public AudioPlane(Platform platform, Audit audit) {
        this(platform, audit, () -> System.nanoTime() / 1_000_000L);
    }

    /** As {@link #AudioPlane(Platform, Audit)} with an injected monotonic clock (deterministic tests). */
    public AudioPlane(Platform platform, Audit audit, LongSupplier monotonicClockMs) {
        this.platform = platform;
        this.audit = audit;
        Objects.requireNonNull(monotonicClockMs, "monotonicClockMs");
        this.announceGuard = new AudioFocusAnnounceGuard(new AudioFocusAnnounceGuard.AudioFocusHost() {
            @Override
            public boolean requestTransientDuck() {
                return platform.requestFocus();
            }

            @Override
            public boolean requestTransientExclusive() {
                return platform.requestFocus();
            }

            @Override
            public void abandonFocus() {
                platform.abandonFocus();
            }

            @Override
            public boolean activeMediaPlaying() {
                return platform.playingMediaPackage() != null;
            }

            @Override
            public boolean inVoiceCall() {
                return platform.callActive();
            }
        }, audit::transition);
        this.appAssistGuard = new AppAssistStopGuard(monotonicClockMs, null, audit::transition);
        this.wakeRoutePolicy = new WakeRoutePolicy(audit::transition);
        this.wakeAecController = new WakeAecController(audit::transition);
    }

    public synchronized State state() {
        return state;
    }

    public synchronized String turnId() {
        return turnId;
    }

    /**
     * A summon: mints a turn and moves IDLE → CAPTURE (pause media, take focus, communication mode
     * and device). Returns the new {@code turnId}, or null if refused (a turn is open, or a call).
     */
    public synchronized String summon(String source) {
        if (state != State.IDLE) {
            refuse("summon", "turn already open", source);
            return null;
        }
        String id = UUID.randomUUID().toString();
        boolean modeSet = false;
        try {
            if (platform.callActive()) {
                refuse("summon", "call active (HOLD: offline grammar only, not built yet)", source);
                return null;
            }
            turnId = id;
            ownerPausedMedia = false;
            pausedPkg = null;
            ownerPlayedPkg = null;
            String playing = platform.playingMediaPackage();
            if (playing != null && platform.pauseMedia(playing)) {
                pausedPkg = playing;
            }
            focusHeld = platform.requestFocus();
            savedMode = platform.mode(); // read again just before taking the mode: a call may have started
            // Before VOS sets it, MODE_IN_COMMUNICATION is another app's VoIP call (as in callActive()).
            if (isCallMode(savedMode) || savedMode == MODE_IN_COMMUNICATION) {
                undo(false); // the music this attempt paused stays paused: never start it into a call
                turnId = null;
                refuse("summon", "call started during summon", source);
                return null;
            }
            platform.setMode(MODE_IN_COMMUNICATION);
            modeSet = true;
            outDev = platform.setCommunicationDevice();
            commDeviceSet = outDev != null;
            inDev = platform.inputDevice();
        } catch (RuntimeException e) { // the audio server is down: give back what was taken, open no turn
            List<String> failed = new ArrayList<>();
            String paused = pausedPkg;
            if (paused != null) { // this attempt paused it; nothing else will resume it
                try {
                    platform.playMedia(paused);
                } catch (RuntimeException e2) {
                    failed.add("playMedia");
                }
            }
            failed.addAll(undo(modeSet));
            turnId = null;
            refuse("summon", "audio error: " + e.getClass().getSimpleName()
                    + (failed.isEmpty() ? "" : ", undo failed: " + String.join(" ", failed)), source);
            return null;
        }
        epoch++; // only a turn that opened retires the last turn's re-pause checks
        move(State.CAPTURE, source);
        return id;
    }

    /** The session's voice backend is ready: CAPTURE → CONVERSE. */
    public synchronized boolean ready(String id) {
        if (state != State.CAPTURE || !id.equals(turnId)) {
            refuse("ready", "not in CAPTURE for this turn", id);
            return false;
        }
        move(State.CONVERSE, "vendor ready");
        return true;
    }

    /** The owner asked for a media pause or stop during the turn (fast tools); RESTORE must not resume. */
    public synchronized void ownerPausedMedia(String id) {
        ownerPausing(id);
    }

    /** The owner asked for playback during the turn; media is theirs again, not ours to resume. */
    public synchronized void ownerResumedMedia(String id) {
        ownerPlaying(id);
    }

    /**
     * {@link #ownerPausedMedia}, taken before the media key is sent, so a turn that ends while the
     * oracle waits leaves the media paused. If the turn holds no paused package (nothing was playing
     * at summon, or the owner's play took it back), the package playing now is the one this pause
     * stops, so RESTORE arms the re-pause checks for it too. Returns the undo for a pause that did not
     * stand; it does nothing once the turn has ended.
     */
    public synchronized Runnable ownerPausing(String id) {
        if (!id.equals(turnId)) {
            return () -> { };
        }
        boolean before = ownerPausedMedia;
        String pkgBefore = pausedPkg;
        ownerPausedMedia = true;
        if (pausedPkg == null) {
            try {
                pausedPkg = platform.playingMediaPackage();
            } catch (RuntimeException e) {
                // the media session is gone: fall back below
            }
            if (pausedPkg == null) { // not STATE_PLAYING right now (buffering, or already paused)
                pausedPkg = ownerPlayedPkg;
            }
        }
        return () -> {
            synchronized (this) {
                if (id.equals(turnId)) {
                    ownerPausedMedia = before;
                    pausedPkg = pkgBefore;
                }
            }
        };
    }

    /**
     * {@link #ownerResumedMedia}, taken before the media key; as {@link #ownerPausing}. If the turn
     * ended while the oracle waited, RESTORE acted on the cleared fields, so a play that did not stand
     * puts back what RESTORE would have done: it resumes the package the turn paused, or, if the owner
     * had paused it, arms the re-pause checks (never into a call, never after a later turn opened).
     */
    public synchronized Runnable ownerPlaying(String id) {
        if (!id.equals(turnId)) {
            return () -> { };
        }
        boolean before = ownerPausedMedia;
        String pkg = pausedPkg;
        String playedBefore = ownerPlayedPkg;
        long armed = epoch;
        ownerPausedMedia = false;
        pausedPkg = null;
        if (pkg != null) {
            ownerPlayedPkg = pkg;
        }
        return () -> {
            synchronized (this) {
                if (id.equals(turnId)) {
                    ownerPausedMedia = before;
                    pausedPkg = pkg;
                    ownerPlayedPkg = playedBefore;
                } else if (turnId == null && epoch == armed && pkg != null) {
                    if (before) {
                        repauseAfterTurn(id, pkg, armed);
                    } else {
                        resumeAfterTurn(id, pkg);
                    }
                }
            }
        };
    }

    /** Arms the re-pause checks RESTORE would have armed for {@code pkg}, unless a call has the audio. */
    private void repauseAfterTurn(String id, String pkg, long armed) {
        try {
            int mode = platform.mode();
            if (isCallMode(mode) || mode == MODE_IN_COMMUNICATION) {
                return;
            }
        } catch (RuntimeException e) {
            return; // the mode cannot be read: as at RESTORE, leave media alone
        }
        for (long ms : RECHECK_MS) {
            platform.schedule(() -> keepOwnerPause(id, pkg, armed), ms);
        }
    }

    /** Resumes {@code pkg} for turn {@code id} after it ended, unless a call has the audio. Never throws. */
    private void resumeAfterTurn(String id, String pkg) {
        try {
            int mode = platform.mode();
            if (isCallMode(mode) || mode == MODE_IN_COMMUNICATION) {
                return;
            }
            if (platform.playMedia(pkg)) {
                Map<String, Object> l = line("audio.media_resumed", "the owner's play did not stand and the turn had ended");
                l.put("turnId", id);
                l.put("pausedPkg", pkg);
                audit.transition(l);
            }
        } catch (RuntimeException e) {
            // the audio server or the player is gone; nothing to resume
        }
    }

    /**
     * Ends the turn: RESTORE (mode, communication device, focus, media) → IDLE. Returns false for an
     * unknown or already-ended turn (audited, nothing changes).
     */
    public synchronized boolean end(String id, String reason) {
        if (turnId == null || !turnId.equals(id) || state == State.IDLE || state == State.RESTORE) {
            refuse("end", "no such open turn", id + " (" + reason + ")");
            return false;
        }
        move(State.RESTORE, reason);
        boolean callNow = false;
        boolean modeKnown = true;
        String resumed = null;
        String pkg = pausedPkg;
        List<String> failed = new ArrayList<>();
        try {
            callNow = isCallMode(platform.mode());
        } catch (RuntimeException e) {
            modeKnown = false; // a call may have started: media stays paused (setMode from VOS cannot take a call's mode)
            failed.add("mode");
        }
        boolean mediaOk = modeKnown && !callNow;
        // Each undo is tried on its own: an audio-server failure in one (the same restart that kills
        // a recording) must not skip the others or leave the plane stuck in RESTORE.
        failed.addAll(undo(!callNow)); // a call that started during the turn owns the mode now
        if (mediaOk && pkg != null && !ownerPausedMedia) { // never start media into a (possible) call
            try {
                if (platform.playMedia(pkg)) {
                    resumed = pkg;
                }
            } catch (RuntimeException e) {
                failed.add("playMedia");
            }
        }
        if (mediaOk && ownerPausedMedia && pkg != null) {
            long armed = epoch;
            for (long ms : RECHECK_MS) {
                platform.schedule(() -> keepOwnerPause(id, pkg, armed), ms);
            }
        }
        String left = !mediaOk && pkg != null && !ownerPausedMedia
                ? ", " + pkg + " left paused" + (callNow ? " for the call" : "") : "";
        move(State.IDLE, "restored" + (resumed != null ? ", resumed " + resumed : "")
                + (callNow ? ", mode left to the call" : "") + left
                + (failed.isEmpty() ? "" : ", failed: " + String.join(" ", failed)));
        turnId = null;
        return true;
    }

    /**
     * Gives back the mode (if {@code restoreMode}), VOS's communication-device request and focus, each
     * in its own try, and clears what the plane holds. Returns the steps that failed; media is the
     * caller's.
     */
    private List<String> undo(boolean restoreMode) {
        List<String> failed = new ArrayList<>();
        try {
            if (restoreMode) {
                platform.setMode(savedMode);
            }
        } catch (RuntimeException e) {
            failed.add("setMode");
        }
        try {
            if (commDeviceSet) { // VOS's own request only; a call's route is the call's own
                platform.clearCommunicationDevice();
            }
        } catch (RuntimeException e) {
            failed.add("clearCommunicationDevice");
        }
        try {
            if (focusHeld) {
                platform.abandonFocus();
            }
        } catch (RuntimeException e) {
            failed.add("abandonFocus");
        }
        commDeviceSet = false;
        focusHeld = false;
        outDev = null;
        inDev = null;
        pausedPkg = null;
        return failed;
    }

    /**
     * After RESTORE: the owner paused {@code pkg} during turn {@code id}; pause it again if it resumed
     * itself. Ignored once any later summon has happened ({@code armed} is the epoch at RESTORE).
     */
    private synchronized void keepOwnerPause(String id, String pkg, long armed) {
        boolean repaused;
        try {
            repaused = epoch == armed && turnId == null && platform.isMediaPlaying(pkg) && platform.pauseMedia(pkg);
        } catch (RuntimeException e) { // runs later on the main thread: never throw from here
            return;
        }
        if (repaused) {
            Map<String, Object> l = line("audio.media_repaused", "player resumed itself after the turn; owner had paused it");
            l.put("turnId", id);
            l.put("pausedPkg", pkg);
            audit.transition(l);
        }
    }

    // ---- ANNOUNCE (M4-AUD-01, #187) ----

    /**
     * Opens an ANNOUNCE window: IDLE → ANNOUNCE when {@link AudioFocusAnnounceGuard} grants focus
     * (duck for a short alert, transient exclusive otherwise). Refused (audited, state unchanged)
     * when a turn, announcement or app-assist session already holds the plane, in Quiet/Paused
     * (except critical safety), during a call, or when the platform denies focus.
     */
    public synchronized AudioFocusAnnounceGuard.FocusAction beginAnnounce(
            String announcementId, AudioFocusAnnounceGuard.AnnounceKind kind, String agentModeWire) {
        if (state != State.IDLE) {
            refuse("announce", "plane busy (" + state.name() + ")", announcementId);
            return AudioFocusAnnounceGuard.FocusAction.REFUSED_OVERLAP;
        }
        AudioFocusAnnounceGuard.FocusAction action;
        try {
            action = announceGuard.beginAnnouncement(announcementId, kind, agentModeWire);
        } catch (RuntimeException e) { // the audio server is down: no window, nothing held
            refuse("announce", "audio error: " + e.getClass().getSimpleName(), announcementId);
            return AudioFocusAnnounceGuard.FocusAction.REFUSED_FOCUS_DENIED;
        }
        if (action == AudioFocusAnnounceGuard.FocusAction.GRANTED_DUCK
                || action == AudioFocusAnnounceGuard.FocusAction.GRANTED_PAUSE_EXCLUSIVE) {
            move(State.ANNOUNCE, "announce " + kind.name() + " " + action.name());
        }
        return action;
    }

    /** Ends the announcement {@code announcementId} owns: focus is abandoned once, ANNOUNCE → IDLE. */
    public synchronized boolean finishAnnounce(String announcementId) {
        boolean abandoned;
        try {
            abandoned = announceGuard.finishAnnouncement(announcementId);
        } catch (RuntimeException e) { // the guard released its hold before the host call failed
            abandoned = true;
        }
        if (abandoned && state == State.ANNOUNCE) {
            move(State.IDLE, "announce finished");
        }
        return abandoned;
    }

    /** Drops any announce window (barge-in, stop): ANNOUNCE → IDLE once the guard holds no focus. */
    public synchronized void abortAnnounce() {
        try {
            announceGuard.abortAll();
        } catch (RuntimeException e) {
            // the guard cleared its hold before the host call failed
        }
        if (state == State.ANNOUNCE && !announceGuard.focusHeld()) {
            move(State.IDLE, "announce aborted");
        }
    }

    // ---- APP_ASSIST (M4-AUD-09, #195) ----

    /**
     * Starts an APP_ASSIST session: IDLE → APP_ASSIST. Returns the token every step must present, or
     * null if refused (the plane is busy, or a call is active).
     */
    public synchronized AppAssistStopGuard.AssistToken beginAppAssist(String turnId, String targetPackage) {
        if (state != State.IDLE) {
            refuse("app_assist", "plane busy (" + state.name() + ")", turnId);
            return null;
        }
        boolean call;
        try {
            call = platform.callActive();
        } catch (RuntimeException e) {
            refuse("app_assist", "audio error: " + e.getClass().getSimpleName(), turnId);
            return null;
        }
        if (call) {
            refuse("app_assist", "call active", turnId);
            return null;
        }
        AppAssistStopGuard.AssistToken token = appAssistGuard.beginAppAssist(turnId, targetPackage);
        move(State.APP_ASSIST, "app assist session " + token.sessionId());
        return token;
    }

    /** True only while in APP_ASSIST and {@code token} is the current, un-stopped session. Call before every step. */
    public synchronized boolean canExecuteAppAssistStep(AppAssistStopGuard.AssistToken token) {
        return state == State.APP_ASSIST && appAssistGuard.canExecuteStep(token);
    }

    /**
     * Stops the APP_ASSIST session from any thread. The guard's cancel flag is set before this
     * method takes the plane's lock, so no step passes {@link #canExecuteAppAssistStep} after the
     * stop begins; then APP_ASSIST → IDLE.
     */
    public AppAssistStopGuard.StopResult stopAppAssist(String reason) {
        AppAssistStopGuard.StopResult result = appAssistGuard.requestStop(reason);
        synchronized (this) {
            if (state == State.APP_ASSIST && appAssistGuard.activeSessionId() == 0L) {
                move(State.IDLE, "app assist stopped");
            }
        }
        return result;
    }

    /** Normal completion of the session {@code token} names: APP_ASSIST → IDLE. False for a stale or stopped token. */
    public synchronized boolean finishAppAssist(AppAssistStopGuard.AssistToken token) {
        boolean finished = appAssistGuard.finish(token);
        if (finished && state == State.APP_ASSIST) {
            move(State.IDLE, "app assist finished");
        }
        return finished;
    }

    // ---- Wake (M4-WAKE-01 #198, M4-WAKE-02 #199) ----

    /**
     * Evaluates a wake-word hit or direct summon: the route and gates first, then (only if the mic
     * opens) the wake-stream AEC configuration. Both decisions are audited.
     */
    public WakeEvaluation evaluateWake(
            WakeRoutePolicy.WakeInput wakeInput,
            boolean directSummon,
            WakeSettingsSchema.WakeSettings settings,
            boolean mediaOrNavPlaying,
            boolean hardwareAecAvailable,
            boolean bluetoothScoActive) {
        WakeRoutePolicy.WakeDecision route = wakeRoutePolicy.evaluate(wakeInput, directSummon);
        WakeAecController.AecDecision aec = null;
        if (route.micOpens()) {
            aec = wakeAecController.evaluate(new WakeAecController.AecInput(
                    settings, mediaOrNavPlaying, hardwareAecAvailable, bluetoothScoActive,
                    wakeInput.agentModeWire()));
        }
        return new WakeEvaluation(route, aec);
    }

    static boolean isCallMode(int mode) {
        for (int m : CALL_MODES) {
            if (m == mode) {
                return true;
            }
        }
        return false;
    }

    private void move(State to, String reason) {
        State from = state;
        state = to;
        Map<String, Object> l = line("audio.transition", reason);
        l.put("from", from.name());
        audit.transition(l);
    }

    private void refuse(String op, String why, String detail) {
        Map<String, Object> l = line("audio.refused", why);
        l.put("op", op);
        l.put("detail", detail);
        audit.transition(l);
    }

    /** The mode for an audit line, or -1 if the audio server cannot say (a line must never throw). */
    private int modeForAudit() {
        try {
            return platform.mode();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private Map<String, Object> line(String event, String reason) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("event", event);
        l.put("state", state.name());
        l.put("focus", focusHeld || announceGuard.focusHeld() ? "GAIN_TRANSIENT" : "none");
        l.put("mode", modeForAudit());
        l.put("inDev", inDev);
        l.put("outDev", outDev);
        l.put("pausedPkg", pausedPkg);
        l.put("mixes", List.of());
        l.put("turnId", turnId);
        l.put("reason", reason);
        return l;
    }
}
