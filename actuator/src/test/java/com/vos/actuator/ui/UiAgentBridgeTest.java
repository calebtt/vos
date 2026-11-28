package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import com.vos.actuator.vault.OwnerVault;
import com.vos.actuator.vault.VaultEntry;
import com.vos.actuator.vault.VaultSealer;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.Test;

public class UiAgentBridgeTest {
    private static final VaultSealer TEST_SEALER = new VaultSealer() {
        @Override
        public byte[] seal(byte[] plain, byte[] aad) {
            byte[] out = new byte[plain.length];
            for (int i = 0; i < plain.length; i++) out[i] = (byte) (plain[i] ^ 0x5A);
            return out;
        }

        @Override
        public byte[] open(byte[] blob, byte[] aad) {
            return seal(blob, aad);
        }
    };

    private static final class FakePlatform implements UiLoopController.Platform {
        ScreenSnapshot snap;
        String lastSetTextNode;
        String lastSetTextValue;
        int taps;
        boolean confirmReturn = true;

        @Override
        public ScreenSnapshot capture() { return snap; }
        @Override
        public boolean ownerTookOver() { return false; }
        @Override
        public boolean tap(int x, int y) { taps++; return true; }
        @Override
        public boolean setText(String elementId, char[] text) {
            lastSetTextNode = elementId;
            lastSetTextValue = new String(text);
            return true;
        }
        @Override
        public boolean scrollVector(int sx, int sy, int ex, int ey) { return true; }
        @Override
        public boolean globalBack() { return true; }
        @Override
        public boolean globalHome() { return true; }
        @Override
        public boolean openApp(String pkg) { return true; }
        @Override
        public boolean confirmVaultFill(OwnerVault.Confirmation level, String summary) { return confirmReturn; }
    }

    @Test
    public void enforcesTurnAuthPausedModeSafetyVetoesAndBlindVaultFill() throws Exception {
        File tmp = Files.createTempDirectory("vos-bridge-test").toFile();
        List<Map<String, Object>> audits = new ArrayList<>();
        AtomicBoolean paused = new AtomicBoolean(false);
        AtomicBoolean auditWritable = new AtomicBoolean(true);
        AtomicInteger actingStarts = new AtomicInteger();
        AtomicInteger actingEnds = new AtomicInteger();

        OwnerVault vault = new OwnerVault(new File(tmp, "vault"), TEST_SEALER,
                audits::add, auditWritable::get, () -> 1_700_000_000_000L);
        VaultEntry entry = VaultEntry.builder("demo", VaultEntry.Category.LOGIN, "Demo",
                        VaultEntry.Sensitivity.LOGIN_SECRET)
                .bindPackage("com.example.demo")
                .publicField("username", "owner@example.com")
                .secretField("password", "UltraSecret!77")
                .build();
        vault.put(entry, "unit_test");

        FakePlatform plat = new FakePlatform();
        plat.snap = ScreenSnapshot.builder()
                .treeGen(1).foregroundPackage("com.example.demo").pageTitle("Login").displaySize(1080, 2400)
                .addNode(UiNode.builder("e1", new UiRect(100, 300, 900, 420))
                        .windowPkg("com.example.demo").role("edit").editable(true).password(true).build())
                .addNode(UiNode.builder("e2", new UiRect(100, 500, 900, 620))
                        .windowPkg("com.example.demo").role("button").clickable(true).text("Continue").build())
                .build();

        UiAgentBridge bridge = new UiAgentBridge(
                plat, new ScreenSettler(0L), new UiSafetyGate(), vault, null,
                "turn-1"::equals, paused::get, () -> true, auditWritable::get, audits::add,
                new UiAgentBridge.ActingHook() {
                    @Override public void started(String turnId) { actingStarts.incrementAndGet(); }
                    @Override public void ended(String turnId) { actingEnds.incrementAndGet(); }
                }, () -> 500L);

        String scope = "{\"apps\":[\"com.example.demo\"]}";

        // 1. Forged turnId refused
        JSONObject denied = new JSONObject(bridge.observe("forged-turn", scope));
        assertEquals("FAILED", denied.getString("status"));
        assertEquals("permission_denied", denied.getString("reason"));

        // 2. Authorized observe returns zero secrets and vault handle
        String obsRaw = bridge.observe("turn-1", scope);
        assertFalse(obsRaw.contains("UltraSecret!77"));
        JSONObject obs = new JSONObject(obsRaw);
        assertEquals("OK", obs.getString("status"));
        assertEquals(1, obs.getJSONArray("vault_directory").length());

        // 3. Blind vault fill injects secret into password field without leaking it in response or audit
        String fillRaw = bridge.execute("turn-1",
                "{\"action\":\"fill_vault\",\"id\":\"e1\",\"ref\":\"vault://login/demo\",\"field\":\"password\"}", scope);
        JSONObject fill = new JSONObject(fillRaw);
        assertEquals("VERIFIED", fill.getString("status"));
        assertEquals("UltraSecret!77", plat.lastSetTextValue);
        assertFalse(fillRaw.contains("UltraSecret!77"));
        for (Map<String, Object> line : audits) {
            assertFalse("audit must never contain secret", line.toString().contains("UltraSecret!77"));
        }
        assertEquals(1, actingStarts.get());
        assertEquals(1, actingEnds.get());

        // 4. Anti-phishing: same vault ref on wrong package is VETOED
        plat.snap = ScreenSnapshot.builder()
                .treeGen(2).foregroundPackage("com.evil.phish").pageTitle("Login").displaySize(1080, 2400)
                .addNode(UiNode.builder("e1", new UiRect(100, 300, 900, 420))
                        .windowPkg("com.evil.phish").role("edit").editable(true).password(true).build())
                .build();
        JSONObject phish = new JSONObject(bridge.execute("turn-1",
                "{\"action\":\"fill_vault\",\"id\":\"e1\",\"ref\":\"vault://login/demo\",\"field\":\"password\"}",
                "{\"apps\":[\"com.evil.phish\"]}"));
        assertEquals("VETOED", phish.getString("status"));
        assertEquals("scope_violation", phish.getString("reason"));

        // 5. Paused mode vetoes immediately
        paused.set(true);
        JSONObject p = new JSONObject(bridge.execute("turn-1", "{\"action\":\"back\"}", scope));
        assertEquals("VETOED", p.getString("status"));
        assertEquals("mode_paused", p.getString("reason"));
    }
}
