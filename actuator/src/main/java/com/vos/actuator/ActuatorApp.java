package com.vos.actuator;

import android.app.Application;
import android.app.KeyguardManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy;
import com.vos.actuator.audio.PlaybackCaptureRingBuffer;
import com.vos.actuator.comms.NotificationReader;
import com.vos.actuator.locked.LockedCommandGate;
import com.vos.actuator.locked.WakeRoutePolicy;
import com.vos.actuator.memory.KeystoreSealer;
import com.vos.actuator.memory.OwnerMemory;
import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.mode.ModeController;
import com.vos.actuator.screen.ScreenControl;
import com.vos.actuator.teach.SkillLibrary;
import com.vos.actuator.tools.Scratchpad;
import com.vos.actuator.trust.OwnerPresence;
import com.vos.actuator.ui.AppMemory;
import com.vos.actuator.ui.ScreenSettler;
import com.vos.actuator.ui.UiAgentBridge;
import com.vos.actuator.ui.UiSafetyGate;
import com.vos.actuator.undo.UndoJournal;
import com.vos.actuator.update.OtaChannelPolicy;
import com.vos.actuator.vault.ActuatorKeystoreKeys;
import com.vos.actuator.vault.AesGcmVaultSealer;
import com.vos.actuator.vault.OwnerVault;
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

    @Override
    public void onCreate() {
        super.onCreate();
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

                    @Override public void holdInternalTimers() { }
                    @Override public void releaseHeldInternalTimers() { }
                    @Override public void notifyQuietSuggestion(ModeController.QuietSuggestionReason r, String d) { }
                },
                SystemClock::uptimeMillis,
                line -> audit.record(line));
        ownerPresence = new OwnerPresence(SystemClock::uptimeMillis, line -> audit.record(line));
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
    private ScreenControl screenControl;
    private OwnerMemory ownerMemory;
    private NotificationReader notificationReader;
    private LockedCommandGate lockedCommandGate;
    private WakeRoutePolicy wakeRoutePolicy;
    private Scratchpad scratchpad;
    private VtbRuntimeBridge vtbRuntimeBridge;
    private SkillLibrary skillLibrary;
    private ScreenReaderCoexistencePolicy screenReaderPolicy;
    private PlaybackCaptureRingBuffer playbackCaptureRingBuffer;
    private OtaChannelPolicy otaChannelPolicy;
    private M2ToolBridge m2ToolBridge;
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
                    () -> {
                        // TODO(§5.7): replace with verified headset-ACL / physical-panel touch <=60 s
                        // presence source once OwnerPresence lands; fail closed when KeyguardManager is null.
                        KeyguardManager km = getSystemService(KeyguardManager.class);
                        return km != null && !km.isKeyguardLocked();
                    },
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
                    SystemClock::uptimeMillis);
        }
        return uiAgentBridge;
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
                    ScreenControl.RevertScheduler.NOOP,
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
                    null);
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

    /** Unified M2..M5 tool bridge dispatched by {@link TurnService} and {@link TypedChat}. */
    synchronized M2ToolBridge m2ToolBridge() {
        if (m2ToolBridge == null) {
            if (settingsPlatform == null) {
                settingsPlatform = new AndroidSettingsPlatform(this);
            }
            m2ToolBridge = new M2ToolBridge(
                    modeController,
                    screenControl(),
                    undoJournal(),
                    settingsPlatform,
                    null,
                    ownerMemory(),
                    notificationReader(),
                    null,
                    null,
                    audit::writable,
                    lockedCommandGate())
                    .withExtendedModules(new M2ToolBridge.ExtendedModules(
                            scratchpad(), null, null, vtbRuntimeBridge()));
        }
        return m2ToolBridge;
    }

    /** Guards ActuatorService: only the session package, signed with this app's cert (§5.3). */
    BinderGuard sessionGuard() {
        return sessionGuard;
    }
}
