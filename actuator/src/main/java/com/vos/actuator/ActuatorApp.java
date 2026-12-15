package com.vos.actuator;

import android.app.Activity;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy;
import com.vos.actuator.a11y.ScreenReaderSmokeEvaluator;
import com.vos.actuator.audit.AuditSummaryReader;
import com.vos.actuator.audio.PlaybackCaptureRingBuffer;
import com.vos.actuator.comms.NotificationReader;
import com.vos.actuator.comms.NotificationReplier;
import com.vos.actuator.comms.resend.FailedTextResendManager;
import com.vos.actuator.comms.resend.ResendPlatform;
import com.vos.actuator.comms.resend.ResendStore;
import com.vos.actuator.locked.LockedCommandGate;
import com.vos.actuator.locked.WakeRoutePolicy;
import com.vos.actuator.memory.KeystoreSealer;
import com.vos.actuator.memory.OwnerMemory;
import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.mode.ModeController;
import com.vos.actuator.screen.ScreenControl;
import com.vos.actuator.sensors.TypedDataQueryEngine;
import com.vos.actuator.sessionguard.UnlockPresenceLease;
import com.vos.actuator.teach.SkillLibrary;
import com.vos.actuator.timer.TimerScheduler;
import com.vos.actuator.tools.Scratchpad;
import com.vos.actuator.trust.ActuatorTrustCoordinator;
import com.vos.actuator.trust.DeferQueue;
import com.vos.actuator.trust.GcmDeferQueueSealer;
import com.vos.actuator.trust.OwnerPresence;
import com.vos.actuator.trust.TrustedPath;
import com.vos.actuator.trust.TypedConfirmationController;
import com.vos.actuator.ui.AppMemory;
import com.vos.actuator.ui.ScreenSettler;
import com.vos.actuator.ui.UiAgentBridge;
import com.vos.actuator.ui.UiSafetyGate;
import com.vos.actuator.undo.UndoJournal;
import com.vos.actuator.update.OtaChannelPolicy;
import com.vos.actuator.vault.ActuatorKeystoreKeys;
import com.vos.actuator.vault.AesGcmVaultSealer;
import com.vos.actuator.vault.OwnerVault;
import com.vos.actuator.vision.TreeBlindnessAnalyzer;
import com.vos.actuator.worklog.TakeoverController;
import com.vos.actuator.worklog.ThermalGuard;
import com.vos.actuator.worklog.WorkLog;
import com.vos.ipc.AndroidGuardPlatform;
import com.vos.ipc.BinderGuard;
import com.vos.ipc.Grant;
import com.vos.ipc.GrantTable;
import com.vos.ipc.Ipc;
import com.vos.ipc.JsonlAudit;
import java.io.File;

/** Actuator process: AudioPlane, Hands, Shell, Oracles, Audit live here (§3.1). M0 has no planes yet. */
public final class ActuatorApp extends Application {
    private BinderGuard sessionGuard;
    private AudioPlane audioPlane;
    private FastTools fastTools;
    private JsonlAudit audit;
    private AndroidAudioPlatform audioPlatform;
    private RoleWatch roleWatch;
    private OwnerSettings ownerSettings;
    private ModeController modeController;
    private OwnerPresence ownerPresence;
    private final Indicator indicator = new Indicator(new IndicatorView());
    private final java.util.Set<Activity> resumedActivities =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    @Override
    public void onCreate() {
        super.onCreate();
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) { }

            @Override
            public void onActivityStarted(Activity activity) { }

            @Override
            public void onActivityResumed(Activity activity) {
                synchronized (resumedActivities) {
                    resumedActivities.add(activity);
                }
            }

            @Override
            public void onActivityPaused(Activity activity) {
                synchronized (resumedActivities) {
                    resumedActivities.remove(activity);
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {
                synchronized (resumedActivities) {
                    resumedActivities.remove(activity);
                }
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) { }

            @Override
            public void onActivityDestroyed(Activity activity) {
                synchronized (resumedActivities) {
                    resumedActivities.remove(activity);
                }
            }
        });
        audit = new JsonlAudit(this);
        sessionGuard = new BinderGuard("ActuatorService", Ipc.SESSION_PACKAGE,
                AndroidGuardPlatform.ownCertSha256(this), GrantTable.of(Ipc.SESSION_PACKAGE, Grant.SESSION_CORE),
                new AndroidGuardPlatform(getPackageManager()), audit);
        audioPlatform = new AndroidAudioPlatform(this);
        audioPlane = new AudioPlane(audioPlatform, line -> audit.record(line));
        // Fails closed (#340): a state-changing tool is refused while the audit cannot take its line.
        fastTools = new FastTools(new AndroidFastToolsPlatform(this), audit::writable);
        roleWatch = new RoleWatch(new AndroidRolePlatform(this), line -> audit.record(line));
        roleWatch.check("actuator start");
        // Device-protected storage: the agent mode is honored before the first unlock (decision 20).
        ownerSettings = new OwnerSettings(new java.io.File(createDeviceProtectedStorageContext().getFilesDir(),
                "settings/owner.json"), line -> audit.record(line));
        modeController = new ModeController(
                new ModeController.ModeStore() {
                    @Override
                    public String readModeWire() {
                        return ownerSettings.get("agent_mode");
                    }

                    @Override
                    public String writeModeWire(String modeWire, String sourceAuditName) {
                        return ownerSettings.set("agent_mode", modeWire, sourceAuditName);
                    }
                },
                () -> ownerSettings.on("quiet_headset_speech"),
                new ModeController.Hooks() {
                    private final Handler main = new Handler(Looper.getMainLooper());

                    @Override
                    public void releaseMicAndStopHotword(AgentMode newMode) {
                        TurnService.stopForModeChange("mode_" + newMode.wireValue());
                    }

                    @Override
                    public void abortActiveWorkForPause(String sourceAuditName) {
                        TurnService.stopForModeChange("mode_paused:" + sourceAuditName);
                        main.post(() -> {
                            TypedChat chat;
                            synchronized (ActuatorApp.this) {
                                chat = typedChat;
                            }
                            if (chat != null) {
                                chat.stop("mode_paused:" + sourceAuditName);
                            }
                        });
                    }

                    // TimerScheduler holds internal wakeups itself when one fires in Paused, so entering
                    // Paused only audits. Leaving Paused releases the held wakeups through the real
                    // TimerFireAudit handler. The hook runs under the ModeController lock, so the release
                    // is posted to the main looper and re-reads the mode there (Paused again: no-op).
                    @Override
                    public void holdInternalTimers() {
                        audit.record(modeTimersAuditLine(true));
                    }

                    @Override
                    public void releaseHeldInternalTimers() {
                        audit.record(modeTimersAuditLine(false));
                        main.post(() -> releaseHeldTimers(
                                timerScheduler(), modeController.mode(), timerFireHandler()));
                    }

                    @Override
                    public void notifyQuietSuggestion(ModeController.QuietSuggestionReason reason, String detail) {
                        audit.record(quietSuggestionAuditLine(reason, detail));
                    }

                    @Override
                    public void onModeChanged(AgentMode from, AgentMode to, String sourceAuditName) {
                        ActuatorTrustCoordinator tc = trustCoordinator;
                        if (tc != null) {
                            tc.onModeChanged(to);
                        }
                    }
                },
                SystemClock::uptimeMillis,
                line -> audit.record(line));
        ownerPresence = new OwnerPresence(SystemClock::uptimeMillis, line -> audit.record(line));
    }

    /**
     * Releases the internal wakeups held while Paused (decision 20) via {@link TimerScheduler#onModeResumed}.
     * A null or Paused {@code mode} releases nothing. Returns how many fired.
     */
    static int releaseHeldTimers(TimerScheduler scheduler, com.vos.actuator.mode.AgentMode mode,
            TimerScheduler.FireHandler handler) {
        if (scheduler == null || handler == null || mode == null
                || mode == com.vos.actuator.mode.AgentMode.PAUSED) {
            return 0;
        }
        return scheduler.onModeResumed(TimerFireAudit.schedulerMode(mode), handler);
    }

    /** Max characters of a Quiet suggestion detail kept in the audit line. */
    static final int QUIET_DETAIL_MAX = 120;

    /** The audit line for {@link ModeController.Hooks#holdInternalTimers} / {@code releaseHeldInternalTimers}. */
    static java.util.Map<String, Object> modeTimersAuditLine(boolean held) {
        java.util.Map<String, Object> line = new java.util.LinkedHashMap<>();
        line.put("event", held ? "mode.timers_held" : "mode.timers_released");
        line.put("audit_class", "mode");
        return line;
    }

    /** The audit line for {@link ModeController.Hooks#notifyQuietSuggestion} (non-binding, decision 20). */
    static java.util.Map<String, Object> quietSuggestionAuditLine(
            ModeController.QuietSuggestionReason reason, String detail) {
        String d = detail == null ? "" : detail.replaceAll("\\p{Cntrl}", " ").trim();
        if (d.length() > QUIET_DETAIL_MAX) {
            d = d.substring(0, QUIET_DETAIL_MAX);
        }
        java.util.Map<String, Object> line = new java.util.LinkedHashMap<>();
        line.put("event", "mode.quiet_suggestion");
        line.put("audit_class", "mode");
        line.put("reason", reason == null ? "unknown" : reason.wire);
        line.put("detail", d);
        return line;
    }

    /**
     * The {@code ownerPresent} gate for {@link UiAgentBridge} (§5.7). Locked: only
     * {@link OwnerPresence.SummonSource#PHONE_LOCKED} presence counts (a trusted headset unbroken since a human
     * unlock; never an unlock). Unlocked: once a presence source is wired (a pinned panel, an allowlisted
     * headset, or a live unbroken headset link) {@link OwnerPresence.SummonSource#PHONE_UNLOCKED} presence is
     * required; before that, unlocked and interactive is enough so Tier S and emulator flows keep working.
     * A null tracker fails closed.
     */
    static boolean evaluateOwnerPresence(OwnerPresence presence, boolean keyguardLocked, boolean interactive) {
        if (presence == null) {
            return false;
        }
        if (keyguardLocked) {
            return presence.check(OwnerPresence.SummonSource.PHONE_LOCKED, null).present();
        }
        boolean sourcesWired = presence.isPanelPinned()
                || !presence.allowlistedHeadsets().isEmpty()
                || presence.hasAnyUnbrokenHeadsetAcl();
        if (sourcesWired) {
            return presence.check(OwnerPresence.SummonSource.PHONE_UNLOCKED, null).present();
        }
        return interactive;
    }

    /** Live keyguard / interactive reads for {@link #evaluateOwnerPresence}; a missing service fails closed. */
    private boolean ownerPresentNow() {
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (km == null) {
            return false;
        }
        android.os.PowerManager pm = getSystemService(android.os.PowerManager.class);
        boolean interactive = pm != null && pm.isInteractive();
        return evaluateOwnerPresence(ownerPresence, km.isKeyguardLocked(), interactive);
    }

    /** The owner's settings (decision 19, M1-CFG-01). */
    OwnerSettings ownerSettings() {
        return ownerSettings;
    }

    /** Actuator-owned agent mode controller: Full / Quiet / Paused (decision 20, M2-MODE-01). */
    public ModeController modeController() {
        return modeController;
    }

    /** Actuator-owned owner presence tracker (§5.7). */
    public OwnerPresence ownerPresence() {
        return ownerPresence;
    }

    /** The generating / acting indicator (Shell Contract row 13). */
    Indicator indicator() {
        return indicator;
    }

    /** Whether VOS holds the assistant role, and the notice when it does not (decision 45). */
    RoleWatch roleWatch() {
        return roleWatch;
    }

    AndroidAudioPlatform audioPlatform() {
        return audioPlatform;
    }

    FastTools fastTools() {
        return fastTools;
    }

    JsonlAudit audit() {
        return audit;
    }

    private ActuatorTeamWiring teamWiring; // guarded by this

    /**
     * The actuator UID's agent team runtime (§3.7) with the live Operator and Announcer roles
     * installed once and cross-UID routing wired to {@link #sessionAgentLink()}: the Operator
     * executes through {@link #uiAgentBridge()}, the Announcer holds irreversible acts for the
     * owner's trusted-path confirmation.
     */
    public synchronized ActuatorTeamRuntime teamRuntime() {
        ActuatorTeamRuntime rt = ActuatorTeamRuntime.shared(this);
        if (teamWiring == null) {
            teamWiring = ActuatorTeamWiring.install(rt,
                    (turnId, actionJson, scopeJson) -> uiAgentBridge().execute(turnId, actionJson, scopeJson),
                    line -> audit.record(line));
            rt.routeCrossUidTo(msg -> sessionAgentLink().sendAgentMsg(msg));
        }
        return rt;
    }

    /** Cross-UID Binder client to {@code IVosSession.sendAgentMsg} (protocol v8). */
    synchronized SessionAgentLink sessionAgentLink() {
        if (sessionAgentLink == null) {
            sessionAgentLink = new SessionAgentLink(this);
        }
        return sessionAgentLink;
    }

    /** The live Operator/Announcer wiring ({@link #teamRuntime()} installs it). */
    synchronized ActuatorTeamWiring teamWiring() {
        teamRuntime();
        return teamWiring;
    }

    /** The one owner of the audio session (§3.3). */
    AudioPlane audioPlane() {
        return audioPlane;
    }

    private TypedChat typedChat;
    private OwnerVault ownerVault;
    private AppMemory appMemory;
    private AndroidScreenPlatform screenPlatform;
    private UiAgentBridge uiAgentBridge;
    private AndroidSettingsPlatform settingsPlatform;
    private UndoJournal undoJournal;
    private AuditSummaryReader auditSummaryReader;
    private ScreenControl screenControl;
    private OwnerMemory ownerMemory;
    private NotificationReader notificationReader;
    private NotificationReplier notificationReplier;
    private volatile TypedConfirmationController typedConfirmationController;
    private volatile ActuatorTrustCoordinator trustCoordinator;
    private FailedTextResendManager failedTextResendManager;
    private TimerScheduler timerScheduler;
    private WorkLog workLog;
    private TakeoverController takeoverController;
    private ThermalGuard thermalGuard;
    private UnlockPresenceLease unlockPresenceLease;
    private LockedCommandGate lockedCommandGate;
    private WakeRoutePolicy wakeRoutePolicy;
    private Scratchpad scratchpad;
    private TypedDataQueryEngine typedDataQueryEngine;
    private VtbRuntimeBridge vtbRuntimeBridge;
    private SkillLibrary skillLibrary;
    private ScreenReaderCoexistencePolicy screenReaderPolicy;
    private PlaybackCaptureRingBuffer playbackCaptureRingBuffer;
    private OtaChannelPolicy otaChannelPolicy;
    private M2ToolBridge m2ToolBridge;
    private OfflinePlaneDispatcher offlinePlaneDispatcher;
    private SessionAgentLink sessionAgentLink;
    private TreeBlindnessAnalyzer treeBlindnessAnalyzer;
    private final ScreenSettler screenSettler = new ScreenSettler(SystemClock.uptimeMillis());

    /** Typed chat (decision 21): the actuator-owned typed turns and the chat thread. */
    synchronized TypedChat typedChat() {
        if (typedChat == null) {
            typedChat = new TypedChat(this);
        }
        return typedChat;
    }

    /** Encrypted actuator-owned vault for logins, TOTP, and personal info (no network). */
    public synchronized OwnerVault ownerVault() {
        if (ownerVault == null) {
            ownerVault = new OwnerVault(
                    new File(getFilesDir(), "vault"),
                    new AesGcmVaultSealer(ActuatorKeystoreKeys::vaultWrapper),
                    line -> audit.record(line),
                    audit::writable,
                    System::currentTimeMillis);
        }
        return ownerVault;
    }

    /** Per-app memory and actuator-verified routes (decisions 24 & 44). */
    public synchronized AppMemory appMemory() {
        if (appMemory == null) {
            appMemory = new AppMemory(new File(getFilesDir(), "app_memory/memory.json"));
        }
        return appMemory;
    }

    /** Event-driven {@code screen.settled} / {@code screen.loading} quiescence tracker (decision 28). */
    public ScreenSettler screenSettler() {
        return screenSettler;
    }

    /** Live Android Accessibility bridge for UI observation and execution. */
    synchronized AndroidScreenPlatform screenPlatform() {
        if (screenPlatform == null) {
            screenPlatform = new AndroidScreenPlatform(this, UiSafetyGate.DEFAULT_SENSITIVE_PACKAGES);
        }
        return screenPlatform;
    }

    private void recordWorkLogAudit(String event, java.util.Map<String, Object> fields) {
        java.util.Map<String, Object> line = new java.util.LinkedHashMap<>();
        line.put("event", event);
        if (fields != null) {
            line.putAll(fields);
        }
        audit.record(line);
    }

    /** Durable M3 work log (decision 34, #99). */
    public synchronized WorkLog workLog() {
        if (workLog == null) {
            workLog = WorkLog.builder()
                    .file(new File(getFilesDir(), "worklog/records.json"))
                    .audit(this::recordWorkLogAudit)
                    .build();
        }
        return workLog;
    }

    /** Owner takeover & stray-touch pause controller (decision 34, M3-TAKEOVER-01 #99). */
    public synchronized TakeoverController takeoverController() {
        if (takeoverController == null) {
            Handler main = new Handler(Looper.getMainLooper());
            takeoverController = TakeoverController.builder()
                    .log(workLog())
                    .audit(this::recordWorkLogAudit)
                    .scheduler((delayMs, r) -> {
                        main.postDelayed(r, delayMs);
                        return () -> main.removeCallbacks(r);
                    })
                    .injection(new TakeoverController.Injection() {
                        @Override
                        public void halt() {
                            audioPlane.stopAppAssist("owner_takeover");
                        }

                        @Override
                        public void resume() {
                            // Resumption happens on the next verified executeUiAction call.
                        }
                    })
                    .build();
        }
        return takeoverController;
    }

    /** Thermal guard for UI step loops (M3-THERM-01 #100). */
    public synchronized ThermalGuard thermalGuard() {
        if (thermalGuard == null) {
            thermalGuard = new ThermalGuard(workLog(), this::recordWorkLogAudit);
        }
        return thermalGuard;
    }

    /** Presence-held unlock lease (M4-UNL-01 #197). */
    public synchronized UnlockPresenceLease unlockPresenceLease() {
        if (unlockPresenceLease == null) {
            unlockPresenceLease = new UnlockPresenceLease(
                    new UnlockPresenceLease.WakeLockHost() {
                        @Override
                        public void acquireHold(String reason) {
                            screenControl().keepAwake("unlock-lease", UnlockPresenceLease.MAX_LEASE_MS, reason);
                        }

                        @Override
                        public void releaseHold(String reason) {
                            screenControl().releaseKeepAwake("unlock-lease", reason);
                        }
                    },
                    SystemClock::uptimeMillis,
                    line -> audit.record(line));
        }
        return unlockPresenceLease;
    }

    /** Actuator-side bridge backing {@code IVosActuator.observeScreen} and {@code executeUiAction}. */
    synchronized UiAgentBridge uiAgentBridge() {
        if (uiAgentBridge == null) {
            uiAgentBridge = new UiAgentBridge(
                    screenPlatform(),
                    screenSettler,
                    new UiSafetyGate(UiSafetyGate.DEFAULT_SENSITIVE_PACKAGES),
                    ownerVault(),
                    appMemory(),
                    turnId -> typedChat().isOpen(turnId) || TurnService.isOpen(turnId),
                    () -> modeController.isPaused(),
                    this::ownerPresentNow,
                    audit::writable,
                    line -> audit.record(line),
                    new UiAgentBridge.ActingHook() {
                        @Override
                        public void started(String turnId) {
                            indicator.actingStarted(turnId);
                        }

                        @Override
                        public void ended(String turnId) {
                            indicator.actingEnded(turnId);
                        }
                    },
                    SystemClock::uptimeMillis,
                    workLog(),
                    takeoverController(),
                    thermalGuard(),
                    new AndroidThermalReader(this))
                    .withTreeBlindnessAnalyzer(treeBlindnessAnalyzer());
        }
        return uiAgentBridge;
    }

    /** Resolves the session app's Linux UID via PackageManager, or -1 if unavailable (fails closed). */
    int sessionUid() {
        try {
            return getPackageManager().getPackageUid(Ipc.SESSION_PACKAGE, 0);
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
            return -1;
        }
    }

    /**
     * True iff at least one actuator {@link Activity} (for example {@link ChatActivity}) is
     * currently resumed in the foreground. Used by {@link TrustedConfirmActivity#launcher} to fail
     * closed fast when Android's background activity launch restrictions would otherwise silently
     * drop {@code startActivity} (preferring an explicit resumed-activity set over
     * {@code ActivityManager.getMyMemoryState}, which system-bound services such as
     * {@link HandsService} or {@link VosAssistService} can elevate even with no visible activity).
     */
    boolean hasResumedActivity() {
        synchronized (resumedActivities) {
            return !resumedActivities.isEmpty();
        }
    }

    /**
     * Actuator-owned typed confirmation card controller (§5.5 step 6b, #71).
     *
     * <p>The confirmation card currently shows only when an actuator activity (for example
     * {@link ChatActivity} typed chat) is in the foreground. Typed/Quiet confirmations started
     * while another app is in front fail closed immediately ({@code background_start_not_allowed} /
     * {@code launch_failed}) until a sanctioned background launch path is chosen.
     */
    public synchronized TypedConfirmationController typedConfirmationController() {
        if (typedConfirmationController == null) {
            typedConfirmationController = new TypedConfirmationController(
                    TrustedConfirmActivity.launcher(this, this::hasResumedActivity),
                    SystemClock::uptimeMillis,
                    () -> Looper.getMainLooper().isCurrentThread(),
                    line -> audit.record(line));
        }
        return typedConfirmationController;
    }

    /**
     * Single actuator-wide coordinator unifying {@code OriginGate}, Keystore-sealed
     * {@code DeferQueue}, and {@code TrustedPath} across {@code M2ToolBridge},
     * {@code FailedTextResendManager}, {@code TurnService}, {@code TypedChat}, and
     * {@code ModeController} (ADR-0005).
     *
     * <p>Typed confirmation UI is bound to {@link TypedConfirmationController} and
     * {@link TrustedConfirmActivity} (§5.5 step 6b, #71). The card currently shows only when an
     * actuator activity (such as {@link ChatActivity}) is in the foreground; typed/Quiet
     * confirmations started while another app is in front fail closed until a sanctioned launch
     * path is chosen. Spoken house-voice TTS/VAD and offline spoken-"yes" adapters remain
     * {@code null} (fail closed) until the Android audio adapters land.
     */
    public synchronized ActuatorTrustCoordinator trustCoordinator() {
        if (trustCoordinator == null) {
            String bootId;
            try {
                int bootCount = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT);
                bootId = bootCount > 0 ? "boot-" + bootCount : "boot-proc-" + android.os.Process.myPid();
            } catch (Settings.SettingNotFoundException | RuntimeException e) {
                bootId = "boot-proc-" + android.os.Process.myPid();
            }
            DeferQueue.Sealer deferSealer = new GcmDeferQueueSealer(
                    new AesGcmVaultSealer(ActuatorKeystoreKeys::vaultWrapper),
                    "vos.defer_queue.v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            DeferQueue deferQueue = new DeferQueue(
                    new File(getFilesDir(), "trust/defer_queue.enc"),
                    System::currentTimeMillis,
                    line -> audit.record(line),
                    DeferQueue.DEFAULT_TTL_MS,
                    bootId,
                    deferSealer);
            ActuatorTrustCoordinator tc = new ActuatorTrustCoordinator(
                    modeController.mode(),
                    ownerPresence,
                    deferQueue,
                    audit::writable,
                    line -> audit.record(line),
                    null,
                    null,
                    null,
                    typedConfirmationController(),
                    TrustedPath.VerifiedEarcon.NOOP);
            tc.attachNotificationReplier(notificationReplier());
            trustCoordinator = tc;
            // Re-sync atomically under ModeController's lock after volatile publish so neither a
            // missed transition nor a stale-value overwrite can occur.
            modeController.syncCurrentModeTo(tc::onModeChanged);
        }
        return trustCoordinator;
    }

    /**
     * Actuator-owned Failed-Text Resend state machine (#348, #443, ADR-0004), unified with the
     * app-wide {@link #trustCoordinator()} ({@code OriginGate} + {@code TrustedPath}).
     *
     * <p>TODO(#443): Remains fail-closed with {@link ResendPlatform.SendSink#DISABLED} and empty
     * carrier seams until real Android {@code SmsManager}/{@code ContentObserver}/{@code JobScheduler}
     * adapters are bound for SIM hardware bring-up.
     */
    public synchronized FailedTextResendManager failedTextResendManager() {
        if (failedTextResendManager == null) {
            ActuatorTrustCoordinator tc = trustCoordinator();
            ResendStore store = new ResendStore(
                    new File(getFilesDir(), "comms/resend_jobs.json"),
                    line -> audit.record(line));
            failedTextResendManager = new FailedTextResendManager(
                    tc.originGate(),
                    ownerPresence,
                    store,
                    ResendPlatform.SmsProviderReader.EMPTY,
                    ResendPlatform.ServiceStateReader.OUT_OF_SERVICE,
                    ResendPlatform.JobSchedulerPort.NOOP,
                    ResendPlatform.OwnerNotifier.NOOP,
                    ResendPlatform.SendSink.DISABLED,
                    audit::writable,
                    line -> audit.record(line),
                    System::currentTimeMillis);
            tc.attachFailedTextResendManager(failedTextResendManager);
        }
        return failedTextResendManager;
    }

    /** Undo journal for reversible volume, DND, and brightness changes (M2-UNDO-01 #155). */
    public synchronized UndoJournal undoJournal() {
        if (undoJournal == null) {
            undoJournal = new UndoJournal(
                    audit::writable,
                    line -> audit.record(line),
                    System::currentTimeMillis,
                    new File(getFilesDir(), "undo/journal.json"));
        }
        return undoJournal;
    }

    /** Screen wake/sleep/keep-awake/brightness controller (M2-SCREEN-01 #59/#60). */
    public synchronized ScreenControl screenControl() {
        if (screenControl == null) {
            screenControl = new ScreenControl(
                    new AndroidScreenControlPlatform(this),
                    AndroidRevertScheduler.onMainLooper(),
                    audit::writable,
                    line -> audit.record(line));
        }
        return screenControl;
    }

    /** Actuator-owned encrypted OwnerMemory store (M2-MEM-01 #83). */
    public synchronized OwnerMemory ownerMemory() {
        if (ownerMemory == null) {
            ownerMemory = new OwnerMemory(
                    new File(getFilesDir(), "memory/owner_memory.enc"),
                    new KeystoreSealer("vos_owner_memory_v1"),
                    line -> audit.record(line),
                    audit::writable,
                    turnId -> typedChat().isOpen(turnId) || TurnService.isOpen(turnId),
                    () -> true,
                    System::currentTimeMillis);
        }
        return ownerMemory;
    }

    /** Quoted notification reader backed by {@link NotificationsService} (M2-INJ-01 #152). */
    public synchronized NotificationReader notificationReader() {
        if (notificationReader == null) {
            notificationReader = new NotificationReader(
                    NotificationsService.platform(),
                    audit::writable,
                    line -> audit.record(line));
        }
        return notificationReader;
    }

    /** Rung-4 notification replier backed by {@link NotificationsService} (M2-REPLY-01 #157). */
    public synchronized NotificationReplier notificationReplier() {
        if (notificationReplier == null) {
            notificationReplier = new NotificationReplier(
                    NotificationsService.platform(),
                    audit::writable,
                    line -> audit.record(line));
        }
        return notificationReplier;
    }

    /** Offline timer, alarm & stopwatch scheduler in device-protected storage (M2-TIMER-01 #58). */
    public synchronized TimerScheduler timerScheduler() {
        if (timerScheduler == null) {
            File deDir = createDeviceProtectedStorageContext().getFilesDir();
            timerScheduler = new TimerScheduler(
                    new File(deDir, "timers/schedule.json"),
                    TimerScheduler.Clock.SYSTEM,
                    AndroidAlarmScheduler.forContext(this, line -> audit.record(line)),
                    audit::writable,
                    line -> audit.record(line));
        }
        return timerScheduler;
    }

    private TimerFireAudit timerFireHandler;

    /**
     * Delivers timer fires as {@code timer.delivered} audit lines under the live agent mode, plus the owner's
     * local notification (and, in Full, a brief alarm tone) via {@link AndroidTimerAlert} (#58).
     */
    synchronized TimerScheduler.FireHandler timerFireHandler() {
        if (timerFireHandler == null) {
            timerFireHandler = new TimerFireAudit(line -> audit.record(line), () -> modeController.mode(),
                    new AndroidTimerAlert(this, line -> audit.record(line)));
        }
        return timerFireHandler;
    }

    /** Strict locked-screen command allowlist (M4-LOCK-01, decision 43). */
    public synchronized LockedCommandGate lockedCommandGate() {
        if (lockedCommandGate == null) {
            lockedCommandGate = new LockedCommandGate(fields -> audit.record(fields));
        }
        return lockedCommandGate;
    }

    /** Wake-word route & mic gate policy (M4-WAKE-01, M4-BFU-01, M4-ROLE-01). */
    public synchronized WakeRoutePolicy wakeRoutePolicy() {
        if (wakeRoutePolicy == null) {
            wakeRoutePolicy = new WakeRoutePolicy(fields -> audit.record(fields));
        }
        return wakeRoutePolicy;
    }

    /** Actuator-local multi-step scratchpad in CE storage (M3-TOOL-01 #172). */
    public synchronized Scratchpad scratchpad() {
        if (scratchpad == null) {
            scratchpad = new Scratchpad(
                    getFilesDir(),
                    System::currentTimeMillis,
                    audit::writable,
                    line -> audit.record(line),
                    java.util.List::of,
                    Scratchpad.Limits.DEFAULT);
        }
        return scratchpad;
    }

    /** Actuator-local typed data query engine (M5-QUERY-01 #110). */
    public synchronized TypedDataQueryEngine typedDataQueryEngine() {
        if (typedDataQueryEngine == null) {
            typedDataQueryEngine = new TypedDataQueryEngine(
                    new AndroidTypedDataQueryPlatform(this),
                    line -> audit.record(line));
        }
        return typedDataQueryEngine;
    }

    /** VOS Tool Bus (VTB v0) runtime bridge (M5-VTB-01..08, M5-TEAM-01). */
    public synchronized VtbRuntimeBridge vtbRuntimeBridge() {
        if (vtbRuntimeBridge == null) {
            vtbRuntimeBridge = new VtbRuntimeBridge(
                    modeController,
                    audit::writable,
                    line -> audit.record(line),
                    System::currentTimeMillis,
                    null,
                    null,
                    null,
                    AndroidVtbCallerResolver.forPackageManager(getPackageManager()));
        }
        return vtbRuntimeBridge;
    }

    /** Persisted teach-by-demonstration skill library (M3-TEACH-01, decision 44). */
    public synchronized SkillLibrary skillLibrary() {
        if (skillLibrary == null) {
            skillLibrary = new SkillLibrary(
                    new File(getFilesDir(), "teach/skills.json"),
                    line -> audit.record(line));
        }
        return skillLibrary;
    }

    /** Screen-reader coexistence policy (M6-A11Y-01 #220). */
    public synchronized ScreenReaderCoexistencePolicy screenReaderPolicy() {
        if (screenReaderPolicy == null) {
            screenReaderPolicy = new ScreenReaderCoexistencePolicy(line -> audit.record(line));
        }
        return screenReaderPolicy;
    }

    /** Screen-reader coexistence smoke evaluator factory (M3-A11Y-01 #84, P13 + S-43). */
    public ScreenReaderSmokeEvaluator newScreenReaderSmokeEvaluator(boolean s43InstallPathFound) {
        return new ScreenReaderSmokeEvaluator(s43InstallPathFound, line -> audit.record(line));
    }

    /** Accessibility tree blind-rate analyzer (S-UI-TREE #224). */
    public synchronized TreeBlindnessAnalyzer treeBlindnessAnalyzer() {
        if (treeBlindnessAnalyzer == null) {
            treeBlindnessAnalyzer = new TreeBlindnessAnalyzer(line -> audit.record(line));
        }
        return treeBlindnessAnalyzer;
    }

    /** RAM-only 30s playback capture ring buffer & loopback egress guard (M4-AUD-04/05). */
    public synchronized PlaybackCaptureRingBuffer playbackCaptureRingBuffer() {
        if (playbackCaptureRingBuffer == null) {
            playbackCaptureRingBuffer = new PlaybackCaptureRingBuffer(line -> audit.record(line));
        }
        return playbackCaptureRingBuffer;
    }

    /** VOS OTA update channel & 3-build no-wipe rollback policy (M4-IMG-03/04, decision 41). */
    public synchronized OtaChannelPolicy otaChannelPolicy() {
        if (otaChannelPolicy == null) {
            otaChannelPolicy = new OtaChannelPolicy(
                    "vos-release-v1", line -> audit.record(line), System::currentTimeMillis);
        }
        return otaChannelPolicy;
    }

    /** Owner-facing "what did you do today" audit summary reader (M2 epic #2). */
    public synchronized AuditSummaryReader auditSummaryReader() {
        if (auditSummaryReader == null) {
            File auditFile = new File(new File(getFilesDir(), "audit"), "audit.jsonl");
            auditSummaryReader = new AuditSummaryReader(auditFile, audit::snapshot, System::currentTimeMillis);
        }
        return auditSummaryReader;
    }

    /** Unified M2..M5 tool bridge dispatched by {@link TurnService} and {@link TypedChat}. */
    synchronized M2ToolBridge m2ToolBridge() {
        if (m2ToolBridge == null) {
            if (settingsPlatform == null) {
                settingsPlatform = new AndroidSettingsPlatform(this);
            }
            ActuatorTrustCoordinator tc = trustCoordinator();
            m2ToolBridge = new M2ToolBridge(
                    modeController,
                    screenControl(),
                    undoJournal(),
                    settingsPlatform,
                    timerScheduler(),
                    ownerMemory(),
                    notificationReader(),
                    notificationReplier(),
                    tc.trustedPath(),
                    audit::writable,
                    lockedCommandGate())
                    .withAuditSummaryReader(auditSummaryReader())
                    .withExtendedModules(new M2ToolBridge.ExtendedModules(
                            scratchpad(), typedDataQueryEngine(), null, vtbRuntimeBridge()));
        }
        return m2ToolBridge;
    }

    /**
     * OfflinePlane command dispatcher (M1-OFF-01 #137): airplane-mode stop/pause/media/volume/time/
     * timer/wifi, run entirely inside the actuator with no network and no session.
     */
    public synchronized OfflinePlaneDispatcher offlinePlaneDispatcher() {
        if (offlinePlaneDispatcher == null) {
            if (settingsPlatform == null) {
                settingsPlatform = new AndroidSettingsPlatform(this);
            }
            Handler main = new Handler(Looper.getMainLooper());
            offlinePlaneDispatcher = new OfflinePlaneDispatcher(
                    fastTools(),
                    timerScheduler(),
                    settingsPlatform,
                    modeController(),
                    () -> {
                        TurnService.stopForModeChange("offline_stop");
                        main.post(() -> {
                            TypedChat chat;
                            synchronized (ActuatorApp.this) {
                                chat = typedChat;
                            }
                            if (chat != null) {
                                chat.stop("offline_stop");
                            }
                        });
                    },
                    audit::writable,
                    line -> audit.record(line))
                    .withWifiControl(new OfflinePlaneDispatcher.WifiControl() {
                        @Override
                        public Boolean isWifiEnabled() {
                            // Settings.Global is world-readable; no ACCESS_WIFI_STATE needed.
                            try {
                                return Settings.Global.getInt(getContentResolver(), Settings.Global.WIFI_ON) != 0;
                            } catch (Settings.SettingNotFoundException | RuntimeException e) {
                                return null;
                            }
                        }

                        @Override
                        public boolean requestWifi(boolean on) {
                            // No permission in the fixed manifest flips wifi directly: show the
                            // system wifi panel so the owner makes the change (UNVERIFIED until seen).
                            try {
                                startActivity(new Intent(Settings.Panel.ACTION_WIFI)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                                return true;
                            } catch (RuntimeException e) {
                                return false;
                            }
                        }
                    });
        }
        return offlinePlaneDispatcher;
    }

    /** Guards ActuatorService: only the session package, signed with this app's cert (§5.3). */
    BinderGuard sessionGuard() {
        return sessionGuard;
    }
}
