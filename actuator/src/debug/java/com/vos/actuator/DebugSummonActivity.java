package com.vos.actuator;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import com.vos.actuator.ui.UiAgentBridge;
import com.vos.actuator.ui.UiSafetyGate;
import com.vos.actuator.vault.OwnerVault;
import com.vos.actuator.vault.VaultEntry;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Debug builds only: summon or stop a turn from the shell, as the QS tile would, or drive
 * actuator-local UI/Vault smoke tests on an emulator/device without paid API calls.
 *
 * <pre>
 * am start -n com.vos.actuator/.DebugSummonActivity --es op start [--ez mic_file true | --ez mic_file_then_live true] [--ez raw_mic true] [--ez speaker_file true]
 * am start -n com.vos.actuator/.DebugSummonActivity --es op stop
 * am start -n com.vos.actuator/.DebugSummonActivity --es op tile
 * am start -n com.vos.actuator/.DebugSummonActivity --es op typed --es text "what time is it"
 * am start -n com.vos.actuator/.DebugSummonActivity --es op reply --es text "and now?"
 * am start -n com.vos.actuator/.DebugSummonActivity --es op volume --ei stream 3 --ei index 7
 * am start -n com.vos.actuator/.DebugSummonActivity --es op setting [--es key agent_mode --es value quiet]
 * am start -n com.vos.actuator/.DebugSummonActivity --es op ui_observe [--es scope '{"apps":["com.android.settings"]}']
 * am start -n com.vos.actuator/.DebugSummonActivity --es op ui_exec --es action '{"action":"back"}' [--es scope '{"apps":["com.android.settings"]}']
 * am start -n com.vos.actuator/.DebugSummonActivity --es op vault_seed --es id demo --es label Demo --es pkg com.example.demo --es user u@e.co --es pass p --es totp JBSWY3DPEHPK3PXP
 * am start -n com.vos.actuator/.DebugSummonActivity --es op vault_dir
 * am start -n com.vos.actuator/.DebugSummonActivity --es op vault_fill_test --es ref vault://login/demo --es field password --es pkg com.example.demo [--ez password true]
 * am start -n com.vos.actuator/.DebugSummonActivity --es op vault_delete --es id demo
 * </pre>
 */
public final class DebugSummonActivity extends Activity {
    private static final String TAG_UI = "VOS_UI";
    private static final String TAG_VAULT = "VOS_VAULT";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        String op = in.getStringExtra("op");
        ActuatorApp app = (ActuatorApp) getApplication();
        Intent i = new Intent(this, TurnService.class).putExtra(TurnService.EXTRA_SOURCE, "debug_shell");
        if ("volume".equals(op)) {
            getSystemService(android.media.AudioManager.class).setStreamVolume(
                    in.getIntExtra("stream", android.media.AudioManager.STREAM_MUSIC), in.getIntExtra("index", 0), 0);
        } else if ("setting".equals(op)) {
            OwnerSettings s = app.ownerSettings();
            if (in.getStringExtra("key") != null) {
                String why = s.set(in.getStringExtra("key"), in.getStringExtra("value"), "debug_shell");
                Log.i("VOS_SETTINGS", "set " + in.getStringExtra("key") + ": " + (why == null ? "ok" : why));
            }
            Log.i("VOS_SETTINGS", "settings " + new JSONObject(s.all()));
        } else if ("typed".equals(op)) {
            String why = app.typedChat().send(in.getStringExtra("text"), "debug_window");
            Log.i(TypedChat.TAG, "debug typed: " + (why == null ? "sent" : why));
        } else if ("reply".equals(op)) {
            ChatNotification.Reply.handle(this, in.getStringExtra("text"), "debug_notification");
        } else if ("stop".equals(op)) {
            startService(i.setAction(TurnService.ACTION_STOP));
        } else if ("tile".equals(op)) {
            TurnService.toggle(this, "debug_tile");
        } else if ("ui_observe".equals(op)) {
            String scope = in.getStringExtra("scope");
            runOffMainAfterClose(() -> runUiObserve(app, scope));
        } else if ("ui_exec".equals(op)) {
            String action = in.getStringExtra("action");
            String scope = in.getStringExtra("scope");
            runOffMainAfterClose(() -> runUiExec(app, action, scope));
        } else if ("vault_seed".equals(op)) {
            runVaultSeed(app, in);
        } else if ("vault_dir".equals(op)) {
            runVaultDir(app);
        } else if ("vault_fill_test".equals(op)) {
            runVaultFillTest(app, in);
        } else if ("vault_delete".equals(op)) {
            boolean removed = app.ownerVault().delete(in.getStringExtra("id"), "debug_shell");
            Log.i(TAG_VAULT, "vault_delete id=" + in.getStringExtra("id") + " removed=" + removed);
        } else {
            TurnService.startSummon(this, i.setAction(TurnService.ACTION_SUMMON)
                    .putExtra(TurnService.EXTRA_DEBUG_MIC_FILE, in.getBooleanExtra("mic_file", false))
                    .putExtra(TurnService.EXTRA_DEBUG_MIC_FILE_THEN_LIVE, in.getBooleanExtra("mic_file_then_live", false))
                    .putExtra(TurnService.EXTRA_DEBUG_RAW_MIC, in.getBooleanExtra("raw_mic", false))
                    .putExtra(TurnService.EXTRA_DEBUG_SPEAKER_FILE, in.getBooleanExtra("speaker_file", false)));
        }
        finish();
    }

    /**
     * Runs {@code task} on a background thread 350 ms after this activity finishes, so the target
     * app is back in the foreground and {@code dispatchGesture} callbacks on the main looper never
     * contend with the caller.
     */
    private static void runOffMainAfterClose(Runnable task) {
        new Thread(() -> {
            try {
                Thread.sleep(350L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                task.run();
            } catch (Throwable t) {
                Log.e(TAG_UI, "debug ui op failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }, "vos-debug-ui").start();
    }

    private static UiAgentBridge debugBridge(ActuatorApp app) {
        return new UiAgentBridge(
                app.screenPlatform(),
                app.screenSettler(),
                new UiSafetyGate(),
                app.ownerVault(),
                app.appMemory(),
                "debug-ui"::equals,
                () -> "paused".equals(app.ownerSettings().get("agent_mode")),
                () -> true,
                app.audit()::writable,
                line -> app.audit().record(line),
                null,
                SystemClock::uptimeMillis);
    }

    private static void runUiObserve(ActuatorApp app, String scope) {
        String raw = debugBridge(app).observe("debug-ui", scope == null ? "{}" : scope);
        try {
            JSONObject o = new JSONObject(raw);
            JSONObject summary = new JSONObject()
                    .put("status", o.optString("status"))
                    .put("reason", o.optString("reason", ""))
                    .put("settled", o.optString("settled", ""))
                    .put("foreground_pkg", o.optString("foreground_pkg", ""))
                    .put("screen_sig", o.optString("screen_sig", ""))
                    .put("element_count", o.optInt("element_count", -1))
                    .put("vault_handles", o.optJSONArray("vault_directory") == null
                            ? 0 : o.optJSONArray("vault_directory").length());
            Log.i(TAG_UI, "ui_observe " + summary);
        } catch (Exception e) {
            Log.w(TAG_UI, "ui_observe parse_err=" + e.getClass().getSimpleName());
        }
    }

    private static void runUiExec(ActuatorApp app, String action, String scope) {
        String raw = debugBridge(app).execute("debug-ui", action, scope == null ? "{}" : scope);
        // Safe to log: UiAgentBridge never includes secrets in its response JSON.
        Log.i(TAG_UI, "ui_exec " + raw);
    }

    private static void runVaultSeed(ActuatorApp app, Intent in) {
        try {
            String id = in.getStringExtra("id");
            String label = in.getStringExtra("label");
            String pkg = in.getStringExtra("pkg");
            String domain = in.getStringExtra("domain");
            String user = in.getStringExtra("user");
            String pass = in.getStringExtra("pass");
            String totp = in.getStringExtra("totp");
            VaultEntry.Builder b = VaultEntry.builder(
                    id == null ? "demo" : id,
                    VaultEntry.Category.LOGIN,
                    label == null ? "Demo" : label,
                    VaultEntry.Sensitivity.LOGIN_SECRET)
                    .updatedAtMs(System.currentTimeMillis());
            if (pkg != null && !pkg.isEmpty()) {
                b.bindPackage(pkg);
            }
            if (domain != null && !domain.isEmpty()) {
                b.bindDomain(domain);
            }
            if (user != null && !user.isEmpty()) {
                b.publicField("username", user);
            }
            if (pass != null && !pass.isEmpty()) {
                b.secretField("password", pass);
            }
            if (totp != null && !totp.isEmpty()) {
                b.secretField("totp_secret", totp);
            }
            VaultEntry entry = b.build();
            app.ownerVault().put(entry, "debug_shell");
            // Never log secret values — metadata handle only!
            Log.i(TAG_VAULT, "vault_seed ok ref=" + entry.ref() + " fields=" + entry.redactedHandle().fieldNames);
        } catch (Exception e) {
            Log.w(TAG_VAULT, "vault_seed err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
        }
    }

    private static void runVaultDir(ActuatorApp app) {
        List<VaultEntry.Handle> dir = app.ownerVault().listDirectory();
        JSONArray a = new JSONArray();
        for (VaultEntry.Handle h : dir) {
            a.put(h.toJson());
        }
        Log.i(TAG_VAULT, "vault_dir count=" + dir.size() + " handles=" + a);
    }

    private static void runVaultFillTest(ActuatorApp app, Intent in) {
        String ref = in.getStringExtra("ref");
        String field = in.getStringExtra("field");
        String pkg = in.getStringExtra("pkg");
        String domain = in.getStringExtra("domain");
        boolean isPassword = in.getBooleanExtra("password", true);
        boolean isOtp = in.getBooleanExtra("otp", false);
        OwnerVault.FillRequest req = new OwnerVault.FillRequest(
                ref, field, "owner_turn:debug-ui", true,
                "paused".equals(app.ownerSettings().get("agent_mode")),
                pkg == null ? Set.of() : Set.of(pkg),
                pkg, domain, true, isPassword, isPassword, isOtp);
        try (OwnerVault.FillResolution res = app.ownerVault().resolveForFill(req)) {
            char[] val = res.valueChars();
            int len = val == null ? 0 : val.length;
            if (val != null) {
                java.util.Arrays.fill(val, '\0');
            }
            // NEVER log the decrypted value — only metadata & length!
            Log.i(TAG_VAULT, "vault_fill_test allowed=" + res.allowed
                    + " reason=" + res.vetoReason
                    + " confirm=" + res.confirmation
                    + " len=" + len);
        }
    }
}
