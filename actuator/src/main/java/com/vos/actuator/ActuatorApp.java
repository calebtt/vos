package com.vos.actuator;

import android.app.Application;
import android.app.KeyguardManager;
import android.os.SystemClock;
import com.vos.actuator.mode.ModeController;
import com.vos.actuator.trust.OwnerPresence;
import com.vos.actuator.ui.AppMemory;
import com.vos.actuator.ui.ScreenSettler;
import com.vos.actuator.ui.UiAgentBridge;
import com.vos.actuator.ui.UiSafetyGate;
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
                ModeController.Hooks.NOOP,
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

    /** Guards ActuatorService: only the session package, signed with this app's cert (§5.3). */
    BinderGuard sessionGuard() {
        return sessionGuard;
    }
}
