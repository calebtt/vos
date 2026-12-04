package com.vos.actuator;

import com.vos.actuator.audit.AuditSummaryReader;
import com.vos.actuator.comms.NotificationReader;
import com.vos.actuator.comms.NotificationReplier;
import com.vos.actuator.locked.LockedCommandGate;
import com.vos.actuator.memory.OwnerMemory;
import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.mode.ModeController;
import com.vos.actuator.mode.ModeSource;
import com.vos.actuator.screen.ScreenControl;
import com.vos.actuator.sensors.CameraLookController;
import com.vos.actuator.sensors.TypedDataQueryEngine;
import com.vos.actuator.timer.Stopwatch;
import com.vos.actuator.timer.TimerEntry;
import com.vos.actuator.timer.TimerScheduler;
import com.vos.actuator.tools.Scratchpad;
import com.vos.actuator.trust.TrustedPath;
import com.vos.actuator.undo.ReversibleSetting;
import com.vos.actuator.undo.SettingsPlatform;
import com.vos.actuator.undo.UndoJournal;
import com.vos.vtb.VtbRegistry;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Unified actuator-side tool dispatcher bridging all M2 subsystems ({@link ModeController},
 * {@link ScreenControl}, {@link UndoJournal}, {@link TimerScheduler}/{@link Stopwatch},
 * {@link OwnerMemory}, and {@link NotificationReader}/{@link NotificationReplier} via
 * {@link TrustedPath}) into the {@link FastTools.Result} wire format.
 *
 * <p>Security invariants enforced at every dispatch:
 * <ul>
 *   <li><b>Mode gate (§5.6, decision 20):</b> in {@link AgentMode#PAUSED}, every tool call is
 *       refused and audited as {@code PAUSED} with zero side effects. Session-origin
 *       {@code mode_set} is always refused (agent may only suggest Quiet, never change mode).</li>
 *   <li><b>Strict argument allowlisting:</b> every tool validates keys and ranges; unknown keys,
 *       malformed JSON, or missing required fields fail closed without acting.</li>
 *   <li><b>Undo recording (#155):</b> successful brightness / auto-brightness mutations via
 *       {@link ScreenControl} automatically record their pre-change state into {@link UndoJournal}
 *       so "undo that" restores both manual level and auto-brightness mode.</li>
 *   <li><b>TrustedPath &amp; quoted reads (#152, #157):</b> {@code notifications_read} returns
 *       explicitly framed {@code <notification_data>} (or locked count only);
 *       {@code notifications_reply} routes strictly through {@link TrustedPath}.</li>
 * </ul>
 */
public final class M2ToolBridge {
    /** Read-only M2..M5 tools (do not show acting indicator for state mutations). */
    public static final Set<String> READ_TOOLS = Set.of(
            "timer_list",
            "memory_lookup",
            "notifications_read",
            "audit_today",
            "scratchpad_read",
            "device_query",
            "camera_look",
            "vtb_list");

    /** State-changing M2..M5 tools. */
    public static final Set<String> STATE_TOOLS = Set.of(
            "screen_wake",
            "screen_sleep",
            "screen_keep_awake",
            "screen_release_keep_awake",
            "screen_brightness",
            "screen_auto_brightness",
            "screen_timeout",
            "dnd_set",
            "undo_last",
            "undo_count",
            "timer_set",
            "timer_alarm",
            "timer_cancel",
            "stopwatch",
            "memory_save",
            "memory_forget",
            "memory_forget_last",
            "notifications_reply",
            "mode_set",
            "scratchpad_write",
            "scratchpad_clear",
            "vtb_invoke");

    /** Optional M3/M5 actuator modules wired into the same mode/lock/audit bridge. */
    public record ExtendedModules(
            Scratchpad scratchpad,
            TypedDataQueryEngine queryEngine,
            CameraLookController cameraLook,
            VtbRuntimeBridge vtbBridge) {
        public static final ExtendedModules EMPTY = new ExtendedModules(null, null, null, null);
    }

    /** Context describing the actuator-verified caller invoking the tool (never parsed from session args). */
    public record CallContext(
            String turnId,
            int callingUid,
            boolean deviceLocked,
            boolean lockedPrivateReadPresent,
            boolean offTheRecord,
            boolean voiceTurn,
            OwnerMemory.Origin memoryOrigin,
            ModeSource modeSource) {
        public static CallContext unlocked(String turnId, int callingUid, boolean voiceTurn) {
            return new CallContext(
                    turnId, callingUid, false, true, false, voiceTurn,
                    OwnerMemory.Origin.OWNER_TURN, ModeSource.SESSION_TOOL);
        }

        public static CallContext withModeSource(
                String turnId, int callingUid, boolean deviceLocked, boolean voiceTurn, ModeSource modeSource) {
            return new CallContext(
                    turnId, callingUid, deviceLocked, !deviceLocked, false, voiceTurn,
                    OwnerMemory.Origin.OWNER_TURN, modeSource);
        }
    }

    private final ModeController modeController;
    private final ScreenControl screenControl;
    private final UndoJournal undoJournal;
    private final SettingsPlatform settingsPlatform;
    private final TimerScheduler timerScheduler;
    private final OwnerMemory ownerMemory;
    private final NotificationReader notificationReader;
    private final NotificationReplier notificationReplier;
    private final TrustedPath trustedPath;
    private final BooleanSupplier auditWritable;
    private final LockedCommandGate lockedCommandGate;
    private volatile ExtendedModules extended = ExtendedModules.EMPTY;
    private volatile AuditSummaryReader auditSummaryReader;

    public M2ToolBridge(
            ModeController modeController,
            ScreenControl screenControl,
            UndoJournal undoJournal,
            SettingsPlatform settingsPlatform,
            TimerScheduler timerScheduler,
            OwnerMemory ownerMemory,
            NotificationReader notificationReader,
            NotificationReplier notificationReplier,
            TrustedPath trustedPath,
            BooleanSupplier auditWritable) {
        this(
                modeController,
                screenControl,
                undoJournal,
                settingsPlatform,
                timerScheduler,
                ownerMemory,
                notificationReader,
                notificationReplier,
                trustedPath,
                auditWritable,
                new LockedCommandGate(fields -> { }));
    }

    public M2ToolBridge(
            ModeController modeController,
            ScreenControl screenControl,
            UndoJournal undoJournal,
            SettingsPlatform settingsPlatform,
            TimerScheduler timerScheduler,
            OwnerMemory ownerMemory,
            NotificationReader notificationReader,
            NotificationReplier notificationReplier,
            TrustedPath trustedPath,
            BooleanSupplier auditWritable,
            LockedCommandGate lockedCommandGate) {
        this.modeController = modeController;
        this.screenControl = screenControl;
        this.undoJournal = undoJournal;
        this.settingsPlatform = settingsPlatform;
        this.timerScheduler = timerScheduler;
        this.ownerMemory = ownerMemory;
        this.notificationReader = notificationReader;
        this.notificationReplier = notificationReplier;
        this.trustedPath = trustedPath;
        this.auditWritable = auditWritable == null ? () -> true : auditWritable;
        this.lockedCommandGate = lockedCommandGate == null
                ? new LockedCommandGate(fields -> { })
                : lockedCommandGate;
    }

    /** Attaches optional M3/M5 modules (scratchpad, typed queries, camera look, VTB) to this bridge. */
    public M2ToolBridge withExtendedModules(ExtendedModules modules) {
        this.extended = modules == null ? ExtendedModules.EMPTY : modules;
        return this;
    }

    /** Attaches the owner-facing audit summary reader ("what did you do today", M2 epic #2). */
    public M2ToolBridge withAuditSummaryReader(AuditSummaryReader reader) {
        this.auditSummaryReader = reader;
        return this;
    }

    public static boolean knows(String name) {
        return name != null && (READ_TOOLS.contains(name) || STATE_TOOLS.contains(name));
    }

    public static boolean changesState(String name) {
        return name != null && STATE_TOOLS.contains(name);
    }

    /** Dispatches an M2 tool call for {@code ctx}. Never throws for bad arguments or unavailable modules. */
    public FastTools.Result run(CallContext ctx, String name, String argsJson) {
        if (ctx == null || ctx.turnId() == null || ctx.turnId().isBlank()) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "missing turn id");
        }
        if (!knows(name)) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "unknown M2 tool");
        }
        if (modeController != null && !modeController.allowToolDispatch(name, ctx.turnId())) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "mode_paused");
        }
        if (changesState(name) && !auditWritable.getAsBoolean()) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", FastTools.AUDIT_REFUSED);
        }

        JSONObject args;
        try {
            args = (argsJson == null || argsJson.isBlank()) ? new JSONObject() : new JSONObject(argsJson);
        } catch (JSONException e) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "arguments are not a JSON object");
        }

        LockedCommandGate.LockedReadScope readScope = LockedCommandGate.LockedReadScope.NONE;
        if (ctx.deviceLocked()) {
            String gateCommand = mapLockedGateCommand(name, args);
            LockedCommandGate.Decision gateDecision = lockedCommandGate.evaluate(
                    gateCommand, null, true, ctx.lockedPrivateReadPresent());
            if (!gateDecision.allowed()) {
                return FastTools.Result.of(
                        FastTools.Status.FAILED,
                        "detail", "unlock_required",
                        "spoken", gateDecision.spokenMessage(),
                        "personal_data_spoken", gateDecision.personalDataSpoken(),
                        "tool_dispatches", gateDecision.toolDispatches());
            }
            readScope = gateDecision.readScope();
        }

        try {
            final LockedCommandGate.LockedReadScope enforcedReadScope = readScope;
            return switch (name) {
                case "screen_wake" -> handleScreenWake(ctx, args);
                case "screen_sleep" -> handleScreenSleep(ctx, args);
                case "screen_keep_awake" -> handleKeepAwake(ctx, args);
                case "screen_release_keep_awake" -> handleReleaseKeepAwake(ctx, args);
                case "screen_brightness" -> handleBrightness(ctx, args);
                case "screen_auto_brightness" -> handleAutoBrightness(ctx, args);
                case "screen_timeout" -> handleScreenTimeout(ctx, args);
                case "dnd_set" -> handleDndSet(ctx, args);
                case "undo_last" -> handleUndoLast(ctx, args);
                case "undo_count" -> handleUndoCount(ctx, args);
                case "audit_today" -> handleAuditToday(args);
                case "timer_set" -> handleTimerSet(args);
                case "timer_alarm" -> handleTimerAlarm(args);
                case "timer_cancel" -> handleTimerCancel(args);
                case "timer_list" -> handleTimerList(args);
                case "stopwatch" -> handleStopwatch(args);
                case "memory_save" -> handleMemorySave(ctx, args);
                case "memory_lookup" -> handleMemoryLookup(ctx, args);
                case "memory_forget" -> handleMemoryForget(args);
                case "memory_forget_last" -> handleMemoryForgetLast(args);
                case "notifications_read" -> handleNotificationsRead(ctx, args, enforcedReadScope);
                case "notifications_reply" -> handleNotificationsReply(ctx, args);
                case "mode_set" -> handleModeSet(ctx, args);
                case "scratchpad_write" -> handleScratchpadWrite(args);
                case "scratchpad_read" -> handleScratchpadRead(args);
                case "scratchpad_clear" -> handleScratchpadClear(args);
                case "device_query" -> handleDeviceQuery(args);
                case "camera_look" -> handleCameraLook(ctx, args);
                case "vtb_list" -> handleVtbList(args);
                case "vtb_invoke" -> handleVtbInvoke(ctx, args);
                default -> FastTools.Result.of(FastTools.Status.FAILED, "detail", "unknown M2 tool");
            };
        } catch (BadArgs e) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", e.getMessage());
        }
    }

    private String mapLockedGateCommand(String name, JSONObject args) {
        if (!"mode_set".equals(name)) {
            return name;
        }
        AgentMode target = AgentMode.fromWire(args.optString("mode", ""));
        AgentMode current = modeController == null ? AgentMode.FULL : modeController.mode();
        if (target != null && isModeTightening(current, target)) {
            return "mode_tighten";
        }
        return "mode_loosen";
    }

    private static boolean isModeTightening(AgentMode current, AgentMode target) {
        if (current == AgentMode.FULL) {
            return target == AgentMode.QUIET || target == AgentMode.PAUSED;
        }
        if (current == AgentMode.QUIET) {
            return target == AgentMode.PAUSED;
        }
        return false;
    }

    // ---- ScreenControl ----

    private FastTools.Result handleScreenWake(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args);
        if (screenControl == null) {
            return unavailable("screen");
        }
        ScreenControl.Outcome out = screenControl.wake(ctx.turnId());
        return FastTools.Result.of(out.status(), "detail", out.detail());
    }

    private FastTools.Result handleScreenSleep(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args);
        if (screenControl == null) {
            return unavailable("screen");
        }
        ScreenControl.Outcome out = screenControl.sleep(ctx.turnId());
        return FastTools.Result.of(out.status(), "detail", out.detail());
    }

    private FastTools.Result handleKeepAwake(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "duration_ms", "reason");
        if (screenControl == null) {
            return unavailable("screen");
        }
        long dur = args.has("duration_ms") ? requireLong(args, "duration_ms") : ScreenControl.DEFAULT_KEEP_AWAKE_MS;
        String reason = args.optString("reason", "owner request");
        ScreenControl.Outcome out = screenControl.keepAwake(ctx.turnId(), dur, reason);
        return FastTools.Result.of(out.status(), "detail", out.detail(),
                "revert_token", out.revertToken() == null ? "" : out.revertToken());
    }

    private FastTools.Result handleReleaseKeepAwake(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "reason");
        if (screenControl == null) {
            return unavailable("screen");
        }
        ScreenControl.Outcome out = screenControl.releaseKeepAwake(ctx.turnId(), args.optString("reason", "owner request"));
        return FastTools.Result.of(out.status(), "detail", out.detail());
    }

    private FastTools.Result handleBrightness(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "percent", "temporary_duration_ms");
        if (screenControl == null) {
            return unavailable("screen");
        }
        int percent = requireInt(args, "percent");
        long tempMs = args.has("temporary_duration_ms") ? requireLong(args, "temporary_duration_ms") : 0L;
        ScreenControl.Outcome out = screenControl.setBrightnessPercent(ctx.turnId(), percent, tempMs);
        if (out.status() == FastTools.Status.VERIFIED && undoJournal != null && out.previousState() != null
                && out.previousState().brightnessLevel() != null && out.previousState().autoBrightness() != null) {
            int appliedLevel = Math.max(0, Math.min(255, (int) Math.round(percent * 255.0 / 100.0)));
            undoJournal.record(ctx.turnId(), ReversibleSetting.brightness(
                    out.previousState().autoBrightness(),
                    out.previousState().brightnessLevel(),
                    false,
                    appliedLevel));
        }
        return FastTools.Result.of(out.status(), "detail", out.detail(), "percent", percent);
    }

    private FastTools.Result handleAutoBrightness(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "enabled");
        if (screenControl == null) {
            return unavailable("screen");
        }
        boolean enabled = requireBool(args, "enabled");
        ScreenControl.Outcome out = screenControl.setAutoBrightness(ctx.turnId(), enabled);
        if (out.status() == FastTools.Status.VERIFIED && undoJournal != null && out.previousState() != null
                && out.previousState().brightnessLevel() != null && out.previousState().autoBrightness() != null) {
            int level = out.previousState().brightnessLevel();
            undoJournal.record(ctx.turnId(), ReversibleSetting.brightness(
                    out.previousState().autoBrightness(), level, enabled, level));
        }
        return FastTools.Result.of(out.status(), "detail", out.detail(), "enabled", enabled);
    }

    private FastTools.Result handleScreenTimeout(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "timeout_ms");
        if (screenControl == null) {
            return unavailable("screen");
        }
        long timeoutMs = requireLong(args, "timeout_ms");
        ScreenControl.Outcome out = screenControl.setScreenTimeoutMs(ctx.turnId(), timeoutMs);
        return FastTools.Result.of(out.status(), "detail", out.detail(), "timeout_ms", timeoutMs);
    }

    // ---- Do Not Disturb (M2-UNDO-01 #155) ----

    private FastTools.Result handleDndSet(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "mode");
        if (settingsPlatform == null) {
            return unavailable("dnd");
        }
        String mode = requireNonBlank(args, "mode").trim().toLowerCase(Locale.ROOT);
        int target = switch (mode) {
            case "off", "all" -> 1; // NotificationManager.INTERRUPTION_FILTER_ALL
            case "on", "priority" -> 2; // NotificationManager.INTERRUPTION_FILTER_PRIORITY
            case "none", "total_silence" -> 3; // NotificationManager.INTERRUPTION_FILTER_NONE
            case "alarms", "alarms_only" -> 4; // NotificationManager.INTERRUPTION_FILTER_ALARMS
            default -> throw new BadArgs("mode must be off, all, on, priority, none, or alarms");
        };
        final int before;
        try {
            before = settingsPlatform.getInterruptionFilter();
        } catch (SecurityException e) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "notification policy access not granted");
        } catch (SettingsPlatform.UnobservableException e) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "interruption filter unreadable");
        }
        try {
            settingsPlatform.setInterruptionFilter(target);
        } catch (SecurityException e) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "notification policy access not granted");
        } catch (SettingsPlatform.UnobservableException e) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "interruption filter unavailable");
        }
        final int after;
        try {
            after = settingsPlatform.getInterruptionFilter();
        } catch (SecurityException | SettingsPlatform.UnobservableException e) {
            return FastTools.Result.of(FastTools.Status.UNVERIFIED,
                    "mode", mode,
                    "filter_before", before,
                    "detail", "DND set but readback unavailable");
        }
        if (before >= 1 && before <= 4 && after >= 1 && after <= 4 && after != before && undoJournal != null) {
            undoJournal.record(ctx.turnId(), ReversibleSetting.dnd(before, after));
        }
        FastTools.Status st = after == target ? FastTools.Status.VERIFIED : FastTools.Status.UNVERIFIED;
        return FastTools.Result.of(st,
                "mode", mode,
                "filter_before", before,
                "filter_after", after,
                "detail", st == FastTools.Status.VERIFIED ? "read back" : "readback mismatch");
    }

    // ---- "What Did You Do Today" Audit Summary (M2 epic #2) ----

    private FastTools.Result handleAuditToday(JSONObject args) throws BadArgs {
        allowOnly(args, "since_hours", "verify_chain");
        AuditSummaryReader reader = this.auditSummaryReader;
        if (reader == null) {
            return unavailable("audit_summary");
        }
        int sinceHours = args.has("since_hours")
                ? requireInt(args, "since_hours")
                : AuditSummaryReader.DEFAULT_WINDOW_HOURS;
        if (sinceHours < AuditSummaryReader.MIN_WINDOW_HOURS
                || sinceHours > AuditSummaryReader.MAX_WINDOW_HOURS) {
            throw new BadArgs("since_hours must be between " + AuditSummaryReader.MIN_WINDOW_HOURS
                    + " and " + AuditSummaryReader.MAX_WINDOW_HOURS);
        }
        boolean verifyChain = !args.has("verify_chain") || requireBool(args, "verify_chain");
        AuditSummaryReader.Summary s = reader.summarize(sinceHours, verifyChain);
        return FastTools.Result.of(s.readError() ? FastTools.Status.FAILED : FastTools.Status.VERIFIED,
                "window_hours", s.windowHours(),
                "total_events", s.totalEvents(),
                "verified_tools", s.verifiedTools(),
                "unverified_tools", s.unverifiedTools(),
                "failed_tools", s.failedTools(),
                "trusted_path_dispatched", s.trustedPathDispatched(),
                "trusted_path_cancelled", s.trustedPathCancelled(),
                "trusted_path_deferred", s.trustedPathDeferred(),
                "undo_actions", s.undoActions(),
                "security_refusals", s.securityRefusals(),
                "chain_checked", s.chainChecked(),
                "chain_ok", s.chainOk(),
                "chain_breaks", s.chainBreaks(),
                "spoken_summary", s.spokenSummary(),
                "summary", s.toJson());
    }

    // ---- UndoJournal ----

    private FastTools.Result handleUndoLast(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args);
        if (undoJournal == null || settingsPlatform == null) {
            return unavailable("undo");
        }
        UndoJournal.Outcome out = undoJournal.undoLast(ctx.turnId(), settingsPlatform);
        return FastTools.Result.of(out.status, "detail", out.detail);
    }

    private FastTools.Result handleUndoCount(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "count");
        if (undoJournal == null || settingsPlatform == null) {
            return unavailable("undo");
        }
        int count = requireInt(args, "count");
        List<UndoJournal.Outcome> outcomes = undoJournal.undoCount(ctx.turnId(), count, settingsPlatform);
        if (outcomes.isEmpty()) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", UndoJournal.NOTHING_TO_UNDO);
        }
        FastTools.Status worst = FastTools.Status.VERIFIED;
        JSONArray details = new JSONArray();
        for (UndoJournal.Outcome o : outcomes) {
            details.put(o.status + ": " + o.detail);
            if (o.status == FastTools.Status.FAILED) {
                worst = FastTools.Status.FAILED;
            } else if (o.status == FastTools.Status.UNVERIFIED && worst == FastTools.Status.VERIFIED) {
                worst = FastTools.Status.UNVERIFIED;
            }
        }
        return FastTools.Result.of(worst, "undone", outcomes.size(), "details", details);
    }

    // ---- TimerScheduler & Stopwatch ----

    private FastTools.Result handleTimerSet(JSONObject args) throws BadArgs {
        allowOnly(args, "duration_ms", "label");
        if (timerScheduler == null) {
            return unavailable("timer");
        }
        long durationMs = requireLong(args, "duration_ms");
        String label = args.optString("label", "");
        TimerScheduler.Result r = timerScheduler.setTimer(durationMs, label);
        if (!r.ok) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", r.reason);
        }
        TimerEntry e = timerScheduler.get(r.id);
        return FastTools.Result.of(FastTools.Status.VERIFIED,
                "id", r.id,
                "fire_at_ms", e == null ? 0L : e.triggerAtWallMs,
                "label", e == null ? label : e.label);
    }

    private FastTools.Result handleTimerAlarm(JSONObject args) throws BadArgs {
        allowOnly(args, "at_wall_ms", "label");
        if (timerScheduler == null) {
            return unavailable("timer");
        }
        long atWallMs = requireLong(args, "at_wall_ms");
        String label = args.optString("label", "");
        TimerScheduler.Result r = timerScheduler.setAlarm(atWallMs, label);
        if (!r.ok) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", r.reason);
        }
        TimerEntry e = timerScheduler.get(r.id);
        return FastTools.Result.of(FastTools.Status.VERIFIED,
                "id", r.id,
                "fire_at_ms", e == null ? atWallMs : e.triggerAtWallMs,
                "label", e == null ? label : e.label);
    }

    private FastTools.Result handleTimerCancel(JSONObject args) throws BadArgs {
        allowOnly(args, "id");
        if (timerScheduler == null) {
            return unavailable("timer");
        }
        String id = requireNonBlank(args, "id");
        TimerScheduler.Result r = timerScheduler.cancel(id);
        if (!r.ok) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", r.reason);
        }
        return FastTools.Result.of(FastTools.Status.VERIFIED, "id", id, "detail", "cancelled");
    }

    private FastTools.Result handleTimerList(JSONObject args) throws BadArgs {
        allowOnly(args);
        if (timerScheduler == null) {
            return unavailable("timer");
        }
        JSONArray arr = new JSONArray();
        for (TimerEntry e : timerScheduler.listOwner()) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", e.id);
                o.put("kind", e.kind.name());
                o.put("label", e.label);
                o.put("fire_at_ms", e.triggerAtWallMs);
                arr.put(o);
            } catch (JSONException ex) {
                throw new IllegalStateException(ex);
            }
        }
        return FastTools.Result.of(FastTools.Status.VERIFIED, "count", arr.length(), "timers", arr);
    }

    private FastTools.Result handleStopwatch(JSONObject args) throws BadArgs {
        allowOnly(args, "action");
        if (timerScheduler == null) {
            return unavailable("timer");
        }
        Stopwatch sw = timerScheduler.stopwatch();
        String act = requireNonBlank(args, "action").toLowerCase(Locale.ROOT);
        return switch (act) {
            case "start" -> sw.start()
                    ? FastTools.Result.of(FastTools.Status.VERIFIED, "state", sw.state().name(), "elapsed_ms", sw.elapsedMs())
                    : FastTools.Result.of(FastTools.Status.FAILED, "detail", "stopwatch cannot start");
            case "pause" -> sw.pause()
                    ? FastTools.Result.of(FastTools.Status.VERIFIED, "state", sw.state().name(), "elapsed_ms", sw.elapsedMs())
                    : FastTools.Result.of(FastTools.Status.FAILED, "detail", "stopwatch not running");
            case "resume" -> sw.resume()
                    ? FastTools.Result.of(FastTools.Status.VERIFIED, "state", sw.state().name(), "elapsed_ms", sw.elapsedMs())
                    : FastTools.Result.of(FastTools.Status.FAILED, "detail", "stopwatch not paused");
            case "lap" -> {
                long lapMs = sw.lap();
                yield lapMs >= 0
                        ? FastTools.Result.of(FastTools.Status.VERIFIED, "lap_ms", lapMs, "laps", sw.laps().size())
                        : FastTools.Result.of(FastTools.Status.FAILED, "detail", "stopwatch not running or lap cap reached");
            }
            case "reset" -> {
                sw.reset();
                yield FastTools.Result.of(FastTools.Status.VERIFIED, "state", sw.state().name(), "elapsed_ms", 0L);
            }
            case "read" -> FastTools.Result.of(FastTools.Status.VERIFIED,
                    "state", sw.state().name(), "elapsed_ms", sw.elapsedMs(), "laps", sw.laps().size());
            default -> throw new BadArgs("action must be start, pause, resume, lap, reset, or read");
        };
    }

    // ---- OwnerMemory ----

    private FastTools.Result handleMemorySave(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "fact");
        if (ownerMemory == null) {
            return unavailable("memory");
        }
        String fact = requireNonBlank(args, "fact");
        OwnerMemory.Origin origin = ctx.memoryOrigin() == null ? OwnerMemory.Origin.SESSION : ctx.memoryOrigin();
        OwnerMemory.WriteResult res = ownerMemory.ownerWrite(
                fact, ctx.turnId(), origin, ctx.offTheRecord(), false,
                origin == OwnerMemory.Origin.OWNER_TURN, false);
        if (!res.stored) {
            return FastTools.Result.of(FastTools.Status.FAILED,
                    "detail", res.refusal == null ? "refused" : res.refusal.name());
        }
        return FastTools.Result.of(FastTools.Status.VERIFIED,
                "id", res.item.id(),
                "read_back", res.readBack == null ? "" : res.readBack);
    }

    private FastTools.Result handleMemoryLookup(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "query");
        if (ownerMemory == null) {
            return unavailable("memory");
        }
        String query = args.optString("query", "");
        List<String> facts = ownerMemory.ownerLookup(query, ctx.turnId());
        return FastTools.Result.of(FastTools.Status.VERIFIED, "count", facts.size(), "facts", new JSONArray(facts));
    }

    private FastTools.Result handleMemoryForget(JSONObject args) throws BadArgs {
        allowOnly(args, "id");
        if (ownerMemory == null) {
            return unavailable("memory");
        }
        String id = requireNonBlank(args, "id");
        boolean removed = ownerMemory.forget(id, "owner_tool");
        return removed
                ? FastTools.Result.of(FastTools.Status.VERIFIED, "id", id, "detail", "forgotten")
                : FastTools.Result.of(FastTools.Status.FAILED, "detail", "not found");
    }

    private FastTools.Result handleMemoryForgetLast(JSONObject args) throws BadArgs {
        allowOnly(args);
        if (ownerMemory == null) {
            return unavailable("memory");
        }
        var removed = ownerMemory.forgetLast("owner_tool");
        return removed != null
                ? FastTools.Result.of(FastTools.Status.VERIFIED, "id", removed.id(), "detail", "forgotten")
                : FastTools.Result.of(FastTools.Status.FAILED, "detail", "memory empty");
    }

    // ---- Notifications (M2-INJ-01 & M2-REPLY-01) ----

    private FastTools.Result handleNotificationsRead(
            CallContext ctx, JSONObject args, LockedCommandGate.LockedReadScope enforcedScope) throws BadArgs {
        allowOnly(args, "filter");
        if (notificationReader == null) {
            return unavailable("notifications");
        }
        String filter = args.has("filter") && !args.isNull("filter") ? args.optString("filter", "") : null;
        // Decision 43 (M4-LOCK-01): while locked, COUNT_ONLY never releases personal content even if presence is claimed.
        boolean allowLockedPrivate = !ctx.deviceLocked()
                && ctx.lockedPrivateReadPresent()
                && enforcedScope != LockedCommandGate.LockedReadScope.COUNT_ONLY;
        NotificationReader.ReadResult r = notificationReader.readNotifications(
                ctx.turnId(), ctx.deviceLocked(), allowLockedPrivate, filter);
        if (r.released() == null || r.released().isEmpty()) {
            return FastTools.Result.of(r.status(),
                    "active_count", r.activeCount(),
                    "withheld_locked", r.contentWithheldLocked(),
                    "framed_data", r.framedData(),
                    "spoken_text", r.spokenText(),
                    "detail", r.detail());
        }
        // M2-CTX-01 (#277, decision 32/46): hand off actuator-extracted high-risk codes so
        // SharedConversation redacts them deterministically at task end (never logged to audit).
        JSONArray releasedArr = new JSONArray();
        for (com.vos.ipc.HighRiskRedactor.Released rel : r.released()) {
            try {
                releasedArr.put(new JSONObject()
                        .put("text", rel.text())
                        .put("source_app", rel.sourceApp()));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        return FastTools.Result.of(r.status(),
                "active_count", r.activeCount(),
                "withheld_locked", r.contentWithheldLocked(),
                "framed_data", r.framedData(),
                "spoken_text", r.spokenText(),
                "released_high_risk", releasedArr,
                "detail", r.detail());
    }

    private FastTools.Result handleNotificationsReply(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "sender", "body");
        if (notificationReplier == null || trustedPath == null) {
            return unavailable("notifications_reply");
        }
        String sender = requireNonBlank(args, "sender");
        String body = requireNonBlank(args, "body");
        NotificationReplier.ReplyResult r = notificationReplier.replyToSender(
                ctx.turnId(), ctx.callingUid(), sender, body, trustedPath);
        FastTools.Status status = switch (r.status()) {
            case VERIFIED -> FastTools.Status.VERIFIED;
            case UNVERIFIED -> FastTools.Status.UNVERIFIED;
            default -> FastTools.Status.FAILED;
        };
        return FastTools.Result.of(status,
                "trusted_path_status", r.status().name(),
                "detail", r.detail());
    }

    // ---- Agent Mode (decision 20) ----

    private FastTools.Result handleModeSet(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "mode");
        if (modeController == null) {
            return unavailable("mode");
        }
        AgentMode target = AgentMode.fromWire(requireNonBlank(args, "mode"));
        if (target == null) {
            throw new BadArgs("mode must be full, quiet, or paused");
        }
        // Origin comes strictly from actuator-owned CallContext (default SESSION_TOOL -> refused).
        ModeSource source = ctx.modeSource() == null ? ModeSource.SESSION_TOOL : ctx.modeSource();
        ModeController.TransitionResult tr = modeController.requestModeChange(target, source, ctx.deviceLocked());
        if (!tr.allowed()) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", tr.reason(), "mode", tr.from().wireValue());
        }
        return FastTools.Result.of(FastTools.Status.VERIFIED, "mode", tr.to().wireValue(), "detail", tr.reason());
    }

    // ---- M3 Scratchpad (M3-TOOL-01 #172) ----

    private FastTools.Result handleScratchpadWrite(JSONObject args) throws BadArgs {
        allowOnly(args, "goal_id", "kind", "text");
        Scratchpad sp = extended.scratchpad();
        if (sp == null) {
            return unavailable("scratchpad");
        }
        String goalId = requireNonBlank(args, "goal_id");
        String kind = args.optString("kind", "note");
        String text = requireNonBlank(args, "text");
        Scratchpad.WriteResult r = sp.write(goalId, kind, text);
        if (!r.ok()) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", r.detail(), "status", r.status().name());
        }
        return FastTools.Result.of(FastTools.Status.VERIFIED,
                "note_id", r.note().noteId(),
                "redactions", r.redactions(),
                "evicted", r.evicted());
    }

    private FastTools.Result handleScratchpadRead(JSONObject args) throws BadArgs {
        allowOnly(args, "goal_id");
        Scratchpad sp = extended.scratchpad();
        if (sp == null) {
            return unavailable("scratchpad");
        }
        String goalId = requireNonBlank(args, "goal_id");
        List<Scratchpad.Note> notes = sp.read(goalId);
        JSONArray arr = new JSONArray();
        for (Scratchpad.Note n : notes) {
            try {
                arr.put(new JSONObject()
                        .put("id", n.noteId())
                        .put("kind", n.kind())
                        .put("text", n.text())
                        .put("created_ms", n.createdMs()));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        return FastTools.Result.of(FastTools.Status.VERIFIED, "count", notes.size(), "notes", arr);
    }

    private FastTools.Result handleScratchpadClear(JSONObject args) throws BadArgs {
        allowOnly(args, "goal_id");
        Scratchpad sp = extended.scratchpad();
        if (sp == null) {
            return unavailable("scratchpad");
        }
        int removed = sp.clear(requireNonBlank(args, "goal_id"));
        if (removed < 0) {
            return FastTools.Result.of(FastTools.Status.FAILED, "detail", "scratchpad clear refused");
        }
        return FastTools.Result.of(FastTools.Status.VERIFIED, "removed", removed);
    }

    // ---- M5 Typed Device & Data Queries (M5-QUERY-01 #110) ----

    private FastTools.Result handleDeviceQuery(JSONObject args) throws BadArgs {
        allowOnly(args, "kind", "from_ms", "to_ms", "since_ms");
        TypedDataQueryEngine engine = extended.queryEngine();
        if (engine == null) {
            return unavailable("device_query");
        }
        String kind = requireNonBlank(args, "kind").trim().toLowerCase(Locale.ROOT);
        TypedDataQueryEngine.QueryResult r = switch (kind) {
            case "bluetooth_state" -> engine.queryBluetoothState();
            case "storage_free" -> engine.queryStorageFree();
            case "photos_count" -> engine.queryPhotosCount(requireLong(args, "from_ms"), requireLong(args, "to_ms"));
            case "installed_apps" -> engine.queryInstalledAppsSince(requireLong(args, "since_ms"));
            case "sms_count" -> engine.querySmsCountUnsupported();
            default -> throw new BadArgs("unknown query kind: " + kind);
        };
        FastTools.Status st = r.status() == TypedDataQueryEngine.Status.VERIFIED
                ? FastTools.Status.VERIFIED
                : FastTools.Status.FAILED;
        return FastTools.Result.of(st,
                "query_status", r.status().name(),
                "answer", r.plainAnswer(),
                "data", r.data(),
                "rung7_steps", r.rung7Steps(),
                "cloud_images", r.cloudImages());
    }

    // ---- M5 Ephemeral Camera Look (M5-CAM-01 #108) ----

    private FastTools.Result handleCameraLook(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "mode", "target_object");
        CameraLookController cam = extended.cameraLook();
        if (cam == null) {
            return unavailable("camera_look");
        }
        String modeStr = requireNonBlank(args, "mode").trim().toUpperCase(Locale.ROOT);
        CameraLookController.Mode mode;
        try {
            mode = CameraLookController.Mode.valueOf(modeStr);
        } catch (IllegalArgumentException e) {
            throw new BadArgs("mode must be read, describe, find, or guide_framing");
        }
        String target = args.has("target_object") && !args.isNull("target_object")
                ? args.optString("target_object", "") : null;
        CameraLookController.LookResult r = cam.look(ctx.turnId(), mode, target);
        FastTools.Status st = r.status() == CameraLookController.Status.VERIFIED
                ? FastTools.Status.VERIFIED
                : FastTools.Status.FAILED;
        return FastTools.Result.of(st,
                "camera_status", r.status().name(),
                "answer", r.answer(),
                "frame_kept", r.frameKept(),
                "record_note", r.recordNote());
    }

    // ---- M5 VOS Tool Bus (VTB v0, #6) ----

    private FastTools.Result handleVtbList(JSONObject args) throws BadArgs {
        allowOnly(args);
        VtbRuntimeBridge vtb = extended.vtbBridge();
        if (vtb == null) {
            return unavailable("vtb");
        }
        List<VtbRegistry.RegisteredTool> tools = vtb.listTools();
        JSONArray arr = new JSONArray();
        for (VtbRegistry.RegisteredTool t : tools) {
            try {
                arr.put(new JSONObject()
                        .put("tool_id", t.toolId())
                        .put("provider", t.providerPackage())
                        .put("effective_class", t.effectiveClass().wireName()));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        return FastTools.Result.of(FastTools.Status.VERIFIED, "count", tools.size(), "tools", arr);
    }

    private FastTools.Result handleVtbInvoke(CallContext ctx, JSONObject args) throws BadArgs {
        allowOnly(args, "tool_id", "args");
        VtbRuntimeBridge vtb = extended.vtbBridge();
        if (vtb == null) {
            return unavailable("vtb");
        }
        String toolId = requireNonBlank(args, "tool_id");
        String toolArgs = args.has("args") && !args.isNull("args") ? args.opt("args").toString() : "{}";
        return vtb.invokeTool(ctx.turnId(), toolId, toolArgs);
    }

    // ---- Helpers ----

    private static FastTools.Result unavailable(String subsystem) {
        return FastTools.Result.of(FastTools.Status.FAILED, "detail", subsystem + " subsystem unavailable");
    }

    private static void allowOnly(JSONObject args, String... allowed) throws BadArgs {
        Set<String> ok = Set.of(allowed);
        Iterator<String> it = args.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!ok.contains(k)) {
                throw new BadArgs("unknown argument: " + k);
            }
        }
    }

    private static String requireNonBlank(JSONObject args, String key) throws BadArgs {
        if (!args.has(key) || args.isNull(key)) {
            throw new BadArgs("missing required argument: " + key);
        }
        Object v = args.opt(key);
        if (!(v instanceof String s) || s.isBlank()) {
            throw new BadArgs(key + " must be a non-empty string");
        }
        return s;
    }

    private static int requireInt(JSONObject args, String key) throws BadArgs {
        if (!args.has(key) || args.isNull(key)) {
            throw new BadArgs("missing required argument: " + key);
        }
        Object v = args.opt(key);
        if (v instanceof Integer i) {
            return i;
        }
        if (v instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
            return l.intValue();
        }
        throw new BadArgs(key + " must be an integer");
    }

    private static long requireLong(JSONObject args, String key) throws BadArgs {
        if (!args.has(key) || args.isNull(key)) {
            throw new BadArgs("missing required argument: " + key);
        }
        Object v = args.opt(key);
        if (v instanceof Integer i) {
            return i.longValue();
        }
        if (v instanceof Long l) {
            return l;
        }
        throw new BadArgs(key + " must be an integer");
    }

    private static boolean requireBool(JSONObject args, String key) throws BadArgs {
        if (!args.has(key) || args.isNull(key)) {
            throw new BadArgs("missing required argument: " + key);
        }
        Object v = args.opt(key);
        if (v instanceof Boolean b) {
            return b;
        }
        throw new BadArgs(key + " must be a boolean");
    }

    private static final class BadArgs extends Exception {
        BadArgs(String message) {
            super(message);
        }
    }
}
