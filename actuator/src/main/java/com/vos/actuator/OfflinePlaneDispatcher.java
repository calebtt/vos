package com.vos.actuator;

import com.vos.actuator.OfflineRecognizer.Hypothesis;
import com.vos.actuator.OfflineRecognizer.Recognition;
import com.vos.actuator.mode.ModeController;
import com.vos.actuator.timer.TimerScheduler;
import com.vos.actuator.undo.SettingsPlatform;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The OfflinePlane command dispatcher (M1-OFF-01 #137, §3.3): what the owner says in airplane mode
 * runs here, inside {@code :actuator}, with no network and no session. It turns an
 * {@link OfflineRecognizer.Recognition} into one local act: stop, cancel, pause, play, next,
 * previous, volume up/down, the time, a countdown timer, or a wifi request.
 *
 * <p>Order of evaluation, safest first:
 * <ol>
 *   <li>{@link OfflineGrammar#match} always goes first. {@code stop}/{@code cancel} run
 *       {@code onStop} in every mode, Paused included, and even while the audit is unwritable (P5:
 *       the owner can always say stop). {@code pause} and {@code volume up/down} go to
 *       {@link FastTools}. {@code yes}/{@code no} are never commands on their own: they belong to
 *       {@link OfflineGrammar#confirm} and come back {@link Status#UNMATCHED}.
 *   <li>Everything else needs a final result whose top alternative scores at least
 *       {@link OfflineGrammar#COMMAND_MIN_CONFIDENCE}, and is a whole-utterance match against the
 *       active {@link Variant}.
 *   <li>A state-changing command is {@link Status#VETOED} ({@code mode_paused}) in Paused mode and
 *       {@link Status#FAILED} ({@code audit_unwritable}) while the audit cannot take its line
 *       (#340, fail closed). Reading the time changes nothing and always runs.
 * </ol>
 *
 * <p>Every handled command writes one {@code offline.dispatch} audit line ({@code command},
 * {@code variant}, {@code status}, {@code offline=true}, and a closed-set {@code reason}). The
 * line never carries the recognized text, a timer label, or any other owner content.
 *
 * <p>Wifi: no API in the actuator's permission set can flip wifi directly (Android 10+ refuses
 * {@code WifiManager.setWifiEnabled} to non-system apps, and {@link SettingsPlatform} has no wifi
 * method). A {@link WifiControl} seam does the request instead: given by
 * {@link #withWifiControl}, or by a {@code settingsPlatform} that also implements it. With neither
 * the command is {@link Status#FAILED} ({@code wifi_unsupported}); a request the oracle cannot see
 * land (the owner still has to flip the panel) is {@link Status#UNVERIFIED}.
 *
 * <p>Thread-safe: the only mutable state is the volatile variant and wifi seam. {@code dispatch}
 * holds no lock, so a stop never waits behind a media oracle.
 */
public final class OfflinePlaneDispatcher {
    /** The two bundled grammar variants (aligned with M1-MODEL-01 #143). */
    public enum Variant {
        /** Fail-safe core plus the exact utility phrases only. */
        STRICT("actuator:offline_grammar_strict"),
        /** Fail-safe core plus natural phrasings and English number words one..sixty. */
        EXTENDED("actuator:offline_grammar_extended");

        public final String id;

        Variant(String id) {
            this.id = id;
        }
    }

    public enum Status { VERIFIED, UNVERIFIED, FAILED, VETOED, UNMATCHED }

    /** One dispatch outcome. {@code command} is null when nothing matched. */
    public record DispatchResult(Status status, String command, String reason, String detail) {
        static DispatchResult unmatched() {
            return new DispatchResult(Status.UNMATCHED, null, null, null);
        }
    }

    /**
     * Requests a wifi state change. Implementations must not block for long and must never throw for
     * an ordinary refusal: they return false instead.
     */
    public interface WifiControl {
        /** Whether wifi is on now, or null when it cannot be observed. */
        Boolean isWifiEnabled();

        /** Asks for wifi on or off; true if the request was dispatched (not necessarily applied). */
        boolean requestWifi(boolean on);
    }

    public static final String AUDIT_EVENT = "offline.dispatch";
    public static final String VARIANT_AUDIT_EVENT = "offline.variant";
    public static final long MAX_TIMER_MS = 24L * 3600 * 1000;
    /** The fixed label every offline timer carries; the owner's words never become a label. */
    static final String TIMER_LABEL = "offline timer";

    public static final String CMD_STOP = "stop";
    public static final String CMD_CANCEL = "cancel";
    public static final String CMD_PAUSE = "pause";
    public static final String CMD_PLAY = "play";
    public static final String CMD_NEXT = "next";
    public static final String CMD_PREVIOUS = "previous";
    public static final String CMD_VOLUME_UP = "volume_up";
    public static final String CMD_VOLUME_DOWN = "volume_down";
    public static final String CMD_TIME = "time";
    public static final String CMD_TIMER = "timer";
    public static final String CMD_WIFI_ON = "wifi_on";
    public static final String CMD_WIFI_OFF = "wifi_off";

    private static final Map<String, String> STRICT_PHRASES = Map.of(
            "play", CMD_PLAY,
            "next", CMD_NEXT,
            "previous", CMD_PREVIOUS,
            "time", CMD_TIME,
            "turn on wifi", CMD_WIFI_ON,
            "turn off wifi", CMD_WIFI_OFF);

    private static final Map<String, String> EXTENDED_PHRASES = Map.ofEntries(
            Map.entry("resume", CMD_PLAY),
            Map.entry("skip", CMD_NEXT),
            Map.entry("louder", CMD_VOLUME_UP),
            Map.entry("quieter", CMD_VOLUME_DOWN),
            Map.entry("what time is it", CMD_TIME),
            Map.entry("what is the time", CMD_TIME),
            Map.entry("whats the time", CMD_TIME),
            Map.entry("wifi on", CMD_WIFI_ON),
            Map.entry("wifi off", CMD_WIFI_OFF));

    private static final Map<String, Integer> UNIT_WORDS = Map.ofEntries(
            Map.entry("one", 1), Map.entry("two", 2), Map.entry("three", 3), Map.entry("four", 4),
            Map.entry("five", 5), Map.entry("six", 6), Map.entry("seven", 7), Map.entry("eight", 8),
            Map.entry("nine", 9), Map.entry("ten", 10), Map.entry("eleven", 11), Map.entry("twelve", 12),
            Map.entry("thirteen", 13), Map.entry("fourteen", 14), Map.entry("fifteen", 15),
            Map.entry("sixteen", 16), Map.entry("seventeen", 17), Map.entry("eighteen", 18),
            Map.entry("nineteen", 19));
    private static final Map<String, Integer> TENS_WORDS = Map.of(
            "twenty", 20, "thirty", 30, "forty", 40, "fifty", 50, "sixty", 60);

    private final FastTools fastTools;
    private final TimerScheduler timerScheduler;
    private final SettingsPlatform settingsPlatform;
    private final ModeController modeController;
    private final Runnable onStop;
    private final BooleanSupplier auditWritable;
    private final Consumer<Map<String, Object>> audit;
    private volatile Variant variant = Variant.EXTENDED;
    private volatile WifiControl wifiControl;

    public OfflinePlaneDispatcher(
            FastTools fastTools,
            TimerScheduler timerScheduler,
            SettingsPlatform settingsPlatform,
            ModeController modeController,
            Runnable onStop,
            BooleanSupplier auditWritable,
            Consumer<Map<String, Object>> audit) {
        this.fastTools = fastTools;
        this.timerScheduler = timerScheduler;
        this.settingsPlatform = settingsPlatform;
        this.modeController = modeController;
        this.onStop = onStop == null ? () -> { } : onStop;
        this.auditWritable = auditWritable == null ? () -> true : auditWritable;
        this.audit = Objects.requireNonNull(audit, "audit");
        this.wifiControl = settingsPlatform instanceof WifiControl w ? w : null;
    }

    public Variant variant() {
        return variant;
    }

    /** Switches the grammar variant and audits the switch ({@code offline.variant}). */
    public void setVariant(Variant v) {
        Variant next = Objects.requireNonNull(v, "variant");
        Variant prev = variant;
        variant = next;
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", VARIANT_AUDIT_EVENT);
        line.put("from", prev.id);
        line.put("to", next.id);
        line.put("offline", true);
        audit.accept(line);
    }

    public OfflinePlaneDispatcher withVariant(Variant v) {
        setVariant(v);
        return this;
    }

    /** Binds the wifi request seam (overrides a {@code settingsPlatform} that implements it). */
    public OfflinePlaneDispatcher withWifiControl(WifiControl control) {
        this.wifiControl = control;
        return this;
    }

    /** Convenience for one final reading at {@code confidence}. */
    public DispatchResult dispatchFinalText(String text, double confidence) {
        return dispatch(new Recognition(List.of(new Hypothesis(text, confidence)), true));
    }

    /** Dispatches one recognition. Never throws for what the engine heard. */
    public DispatchResult dispatch(Recognition recognition) {
        if (recognition == null) {
            return DispatchResult.unmatched();
        }
        Variant v = variant;
        OfflineGrammar.Command core = OfflineGrammar.match(recognition);
        if (core != null) {
            switch (core) {
                case STOP:
                case CANCEL:
                    return runStop(core == OfflineGrammar.Command.STOP ? CMD_STOP : CMD_CANCEL, v);
                case PAUSE:
                    return runMedia(CMD_PAUSE, "pause", v);
                case VOLUME_UP:
                    return runVolume(CMD_VOLUME_UP, "up", v);
                case VOLUME_DOWN:
                    return runVolume(CMD_VOLUME_DOWN, "down", v);
                case YES:
                case NO:
                default:
                    return DispatchResult.unmatched();
            }
        }
        if (!recognition.isFinal()) {
            return DispatchResult.unmatched();
        }
        Top top = top(recognition);
        if (top == null || top.confidence < OfflineGrammar.COMMAND_MIN_CONFIDENCE) {
            return DispatchResult.unmatched();
        }
        String phrase = String.join(" ", top.tokens);
        String cmd = STRICT_PHRASES.get(phrase);
        if (cmd == null && v == Variant.EXTENDED) {
            cmd = EXTENDED_PHRASES.get(phrase);
        }
        if (cmd != null) {
            return switch (cmd) {
                case CMD_PLAY -> runMedia(CMD_PLAY, "play", v);
                case CMD_NEXT -> runMedia(CMD_NEXT, "next", v);
                case CMD_PREVIOUS -> runMedia(CMD_PREVIOUS, "previous", v);
                case CMD_VOLUME_UP -> runVolume(CMD_VOLUME_UP, "up", v);
                case CMD_VOLUME_DOWN -> runVolume(CMD_VOLUME_DOWN, "down", v);
                case CMD_TIME -> runTime(v);
                case CMD_WIFI_ON -> runWifi(true, v);
                case CMD_WIFI_OFF -> runWifi(false, v);
                default -> DispatchResult.unmatched();
            };
        }
        TimerAsk ask = parseTimer(top.tokens, v);
        if (ask != null) {
            return runTimer(ask, v);
        }
        return DispatchResult.unmatched();
    }

    // ---- handlers ----

    private DispatchResult runStop(String cmd, Variant v) {
        String reason = null;
        Status status = Status.VERIFIED;
        try {
            onStop.run();
        } catch (RuntimeException e) {
            status = Status.FAILED;
            reason = "stop_threw";
        }
        return done(cmd, v, status, reason, status == Status.VERIFIED ? "stopped" : "stop failed");
    }

    private DispatchResult runMedia(String cmd, String action, Variant v) {
        DispatchResult refused = refuseStateChange(cmd, v);
        if (refused != null) {
            return refused;
        }
        return runTool(cmd, v, "media_control", "{\"action\":\"" + action + "\"}");
    }

    private DispatchResult runVolume(String cmd, String direction, Variant v) {
        DispatchResult refused = refuseStateChange(cmd, v);
        if (refused != null) {
            return refused;
        }
        return runTool(cmd, v, "volume_step", "{\"direction\":\"" + direction + "\"}");
    }

    private DispatchResult runTime(Variant v) {
        // Read-only: runs in Paused mode and with the audit unwritable.
        return runTool(CMD_TIME, v, "time_get", "{}");
    }

    private DispatchResult runTool(String cmd, Variant v, String tool, String args) {
        if (fastTools == null) {
            return done(cmd, v, Status.FAILED, "unavailable", "fast tools unavailable");
        }
        FastTools.Result r;
        try {
            r = fastTools.run(tool, args, FastTools.MediaIntent.NONE);
        } catch (RuntimeException e) {
            return done(cmd, v, Status.FAILED, "tool_threw", tool + " threw");
        }
        Status s = switch (r.status) {
            case VERIFIED -> Status.VERIFIED;
            case UNVERIFIED -> Status.UNVERIFIED;
            default -> Status.FAILED;
        };
        String detail = r.json == null ? null : r.json.toString();
        return done(cmd, v, s, s == Status.FAILED ? "tool_failed" : null, detail);
    }

    private DispatchResult runTimer(TimerAsk ask, Variant v) {
        DispatchResult refused = refuseStateChange(CMD_TIMER, v);
        if (refused != null) {
            return refused;
        }
        if (ask.durationMs <= 0 || ask.durationMs > MAX_TIMER_MS) {
            return done(CMD_TIMER, v, Status.FAILED, "bad_args", "timer must be > 0 and <= 24h", ask.durationMs);
        }
        if (timerScheduler == null) {
            return done(CMD_TIMER, v, Status.FAILED, "unavailable", "timer scheduler unavailable", ask.durationMs);
        }
        TimerScheduler.Result r;
        try {
            r = timerScheduler.setTimer(ask.durationMs, TIMER_LABEL);
        } catch (RuntimeException e) {
            return done(CMD_TIMER, v, Status.FAILED, "timer_threw", "timer scheduler threw", ask.durationMs);
        }
        if (r == null || !r.ok) {
            String reason = r == null || r.reason == null ? "timer_refused" : r.reason;
            return done(CMD_TIMER, v, Status.FAILED, reason, "timer refused", ask.durationMs);
        }
        return done(CMD_TIMER, v, Status.VERIFIED, null, r.id, ask.durationMs);
    }

    private DispatchResult runWifi(boolean on, Variant v) {
        String cmd = on ? CMD_WIFI_ON : CMD_WIFI_OFF;
        DispatchResult refused = refuseStateChange(cmd, v);
        if (refused != null) {
            return refused;
        }
        WifiControl w = wifiControl;
        if (w == null) {
            return done(cmd, v, Status.FAILED, "wifi_unsupported", "no wifi control on this device");
        }
        try {
            Boolean before = w.isWifiEnabled();
            if (before != null && before == on) {
                return done(cmd, v, Status.VERIFIED, null, "wifi already " + (on ? "on" : "off"));
            }
            if (!w.requestWifi(on)) {
                return done(cmd, v, Status.FAILED, "wifi_refused", "wifi request refused");
            }
            Boolean after = w.isWifiEnabled();
            if (after != null && after == on) {
                return done(cmd, v, Status.VERIFIED, null, "wifi " + (on ? "on" : "off"));
            }
            return done(cmd, v, Status.UNVERIFIED, "owner_toggle_required",
                    "wifi request shown; state not yet confirmed");
        } catch (RuntimeException e) {
            return done(cmd, v, Status.FAILED, "wifi_refused", "wifi request threw");
        }
    }

    /** Paused mode, then the audit gate (#340): null if the state change may go ahead. */
    private DispatchResult refuseStateChange(String cmd, Variant v) {
        if (modeController != null && modeController.isPaused()) {
            return done(cmd, v, Status.VETOED, "mode_paused", "agent is in Paused mode");
        }
        if (!auditWritable.getAsBoolean()) {
            return done(cmd, v, Status.FAILED, "audit_unwritable", FastTools.AUDIT_REFUSED);
        }
        return null;
    }

    private DispatchResult done(String cmd, Variant v, Status s, String reason, String detail) {
        return done(cmd, v, s, reason, detail, -1);
    }

    private DispatchResult done(String cmd, Variant v, Status s, String reason, String detail, long durationMs) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", AUDIT_EVENT);
        line.put("command", cmd);
        line.put("variant", v.id);
        line.put("status", s.name());
        line.put("offline", true);
        if (reason != null) {
            line.put("reason", reason);
        }
        if (durationMs > 0) {
            line.put("duration_s", durationMs / 1000);
        }
        try {
            audit.accept(line);
        } catch (RuntimeException ignored) {
            // A broken audit sink never blocks a stop; state changes already checked auditWritable.
        }
        return new DispatchResult(s, cmd, reason, detail);
    }

    // ---- grammar ----

    private record Top(List<String> tokens, double confidence) { }

    private record TimerAsk(long durationMs) { }

    /** The highest-confidence non-empty alternative (the engine's order breaks ties). */
    private static Top top(Recognition r) {
        List<Top> all = new ArrayList<>();
        for (Hypothesis h : r.alternatives()) {
            List<String> tokens = OfflineGrammar.normalize(h.text());
            if (!tokens.isEmpty()) {
                double c = h.confidence();
                all.add(new Top(tokens, c >= 0 && c <= 1 ? c : 0));
            }
        }
        if (all.isEmpty()) {
            return null;
        }
        all.sort(Comparator.comparingDouble((Top t) -> t.confidence).reversed());
        return all.get(0);
    }

    /**
     * STRICT: {@code timer <digits> <unit>}. EXTENDED also: {@code set [a] timer [for] <N> <unit>},
     * {@code timer for <N> <unit>}, and number words. Returns null for no timer phrase; a timer
     * phrase with an out-of-range amount comes back with a non-positive or over-limit duration so
     * the caller can refuse it as {@code bad_args}.
     */
    static TimerAsk parseTimer(List<String> tokens, Variant v) {
        int i = 0;
        int n = tokens.size();
        if (v == Variant.EXTENDED && i < n && tokens.get(i).equals("set")) {
            i++;
            if (i < n && tokens.get(i).equals("a")) {
                i++;
            }
            if (i >= n || !tokens.get(i).equals("timer")) {
                return null;
            }
        } else if (i >= n || !tokens.get(i).equals("timer")) {
            return null;
        }
        i++; // "timer"
        if (v == Variant.EXTENDED && i < n && tokens.get(i).equals("for")) {
            i++;
        }
        if (i >= n) {
            return null;
        }
        long amount;
        int consumed;
        String first = tokens.get(i);
        if (first.chars().allMatch(Character::isDigit)) {
            if (first.length() > 6) {
                amount = Long.MAX_VALUE / 4;
            } else {
                amount = Long.parseLong(first);
            }
            consumed = 1;
        } else if (v == Variant.EXTENDED) {
            int[] w = parseNumberWords(tokens, i);
            if (w == null) {
                return null;
            }
            amount = w[0];
            consumed = w[1];
        } else {
            return null;
        }
        i += consumed;
        if (i != n - 1) {
            return null;
        }
        long unitMs = unitMs(tokens.get(i), v);
        if (unitMs <= 0) {
            return null;
        }
        long ms = amount > MAX_TIMER_MS ? MAX_TIMER_MS + 1 : amount * unitMs;
        if (ms > MAX_TIMER_MS || ms < 0) {
            ms = MAX_TIMER_MS + 1;
        }
        return new TimerAsk(ms);
    }

    /** {value, tokensConsumed} for one..sixty ("twenty five" is two tokens), or null. */
    private static int[] parseNumberWords(List<String> tokens, int i) {
        String t = tokens.get(i);
        Integer unit = UNIT_WORDS.get(t);
        if (unit != null) {
            return new int[]{unit, 1};
        }
        Integer tens = TENS_WORDS.get(t);
        if (tens == null) {
            return null;
        }
        if (tens < 60 && i + 1 < tokens.size()) {
            Integer ones = UNIT_WORDS.get(tokens.get(i + 1));
            if (ones != null && ones <= 9) {
                return new int[]{tens + ones, 2};
            }
        }
        return new int[]{tens, 1};
    }

    private static long unitMs(String unit, Variant v) {
        switch (unit) {
            case "second":
            case "seconds":
                return 1_000L;
            case "minute":
            case "minutes":
                return 60_000L;
            case "hour":
            case "hours":
                return 3_600_000L;
            default:
                break;
        }
        if (v == Variant.EXTENDED) {
            switch (unit) {
                case "sec":
                case "secs":
                    return 1_000L;
                case "min":
                case "mins":
                    return 60_000L;
                default:
                    break;
            }
        }
        return 0;
    }
}
