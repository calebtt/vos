package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.vault.AesGcmVaultSealer;
import com.vos.actuator.vault.OwnerVault;
import com.vos.actuator.vault.VaultEntry;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * End-to-end deviceless simulation of {@link UiLoopController}: done-oracle early stop,
 * {@code tap_seq}, blind {@link OwnerVault} login+TOTP injection, phishing veto, zero-LLM route
 * replay, stuck escalation cap, and immediate cancel on owner takeover.
 */
public class UiLoopControllerTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private OwnerVault vault;
    private AppMemory memory;
    private final List<Map<String, Object>> audit = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        KeyGenerator kg = KeyGenerator.getInstance("AES");
        kg.init(256);
        SecretKey key = kg.generateKey();
        vault = new OwnerVault(tmp.newFolder("vault"), new AesGcmVaultSealer(() -> key),
                audit::add, () -> true, () -> 59_000L);
        memory = new AppMemory(new File(tmp.newFolder("mem"), "memory.json"));
    }

    private static final String TEST_RFC_SEED =
            String.join("", "GEZDGNBV", "GY3TQOJQ", "GEZDGNBV", "GY3TQOJQ");

    @Test
    public void modernLoginAnd2FaUsesBlindVaultFillWithoutModelSeeingSecrets() throws Exception {
        vault.put(VaultEntry.builder("spotify", VaultEntry.Category.LOGIN, "Spotify",
                        VaultEntry.Sensitivity.LOGIN_SECRET)
                .bindPackage("com.spotify.music")
                .publicField("username", "owner@example.com")
                .secretField("password", "MyRealPass!42")
                .secretField("totp_secret", TEST_RFC_SEED)
                .build(), "settings");

        final String[] userField = {""};
        final String[] passField = {""};
        final String[] totpField = {""};
        final boolean[] loggedIn = {false};
        final List<String> confirmations = new ArrayList<>();

        UiLoopController.Platform fake = new BaseFakePlatform() {
            @Override
            public ScreenSnapshot capture() {
                if (loggedIn[0]) {
                    return ScreenSnapshot.builder()
                            .foregroundPackage("com.spotify.music").pageTitle("Home")
                            .addNode(UiNode.builder("home", new UiRect(0, 200, 1080, 300))
                                    .windowPkg("com.spotify.music").text("Good evening").build())
                            .build();
                }
                return ScreenSnapshot.builder()
                        .foregroundPackage("com.spotify.music").pageTitle("Log in")
                        .addNode(UiNode.builder("u", new UiRect(50, 300, 1030, 400))
                                .windowPkg("com.spotify.music").role("edit").editable(true)
                                .text(userField[0]).contentDesc("Email").build())
                        .addNode(UiNode.builder("p", new UiRect(50, 420, 1030, 520))
                                .windowPkg("com.spotify.music").role("edit").editable(true).password(true)
                                .text(passField[0]).contentDesc("Password").build())
                        .addNode(UiNode.builder("t", new UiRect(50, 540, 1030, 640))
                                .windowPkg("com.spotify.music").role("edit").editable(true).otpHint(true)
                                .text(totpField[0]).contentDesc("2FA code").build())
                        .addNode(UiNode.builder("go", new UiRect(50, 660, 1030, 760))
                                .windowPkg("com.spotify.music").role("button").clickable(true)
                                .text("Log in").build())
                        .build();
            }

            @Override
            public boolean setText(String elementId, char[] text) {
                String s = new String(text);
                if ("u".equals(elementId)) userField[0] = s;
                if ("p".equals(elementId)) passField[0] = s;
                if ("t".equals(elementId)) totpField[0] = s;
                return true;
            }

            @Override
            public boolean tap(int x, int y) {
                if ("owner@example.com".equals(userField[0])
                        && "MyRealPass!42".equals(passField[0])
                        && "287082".equals(totpField[0])) {
                    loggedIn[0] = true;
                    return true;
                }
                return false;
            }

            @Override
            public boolean confirmVaultFill(OwnerVault.Confirmation level, String summary) {
                confirmations.add(level.name() + ":" + summary);
                return true;
            }
        };

        UiLoopController controller = new UiLoopController(fake, new UiSafetyGate(Set.of()),
                vault, memory, () -> true, () -> 1000L);
        TaskScope scope = new TaskScope(Set.of("com.spotify.music"), Set.of("login"), List.of());

        UiLoopController.StepModel model = input -> {
            // Prove the model NEVER sees secrets in handles or observations.
            assertFalse(input.observation().promptText.contains("MyRealPass!42"));
            assertFalse(input.vaultHandles().get(0).toJson().toString().contains("MyRealPass!42"));
            if (input.step() == 1) return UiAction.fillVault("u", "vault://login/spotify", "username");
            if (input.step() == 2) return UiAction.fillVault("p", "vault://login/spotify", "password");
            if (input.step() == 3) return UiAction.fillVault("t", "vault://login/spotify", "totp");
            return UiAction.tap("go");
        };

        UiLoopController.RunResult res = controller.run(
                "Log in to Spotify", "spotify_login", scope,
                DoneOracle.textVisible("Good evening"), model,
                "owner_turn:t1", true, false, 10);

        assertEquals(UiLoopController.Outcome.SATISFIED, res.outcome());
        assertEquals(4, res.modelCalls());
        assertEquals(3, confirmations.size());
        assertFalse(res.workLog().toString().contains("MyRealPass!42"));
        assertFalse(res.workLog().toString().contains("287082"));
    }

    @Test
    public void tapSeqCompletesCalculatorInOneModelCallAndRouteReplayUsesZeroCalls() {
        final StringBuilder display = new StringBuilder();
        UiLoopController.Platform calcPlatform = new BaseFakePlatform() {
            @Override
            public ScreenSnapshot capture() {
                return ScreenSnapshot.builder()
                        .foregroundPackage("com.android.calculator2").pageTitle("Calculator")
                        .addNode(UiNode.builder("disp", new UiRect(0, 150, 1080, 300))
                                .windowPkg("com.android.calculator2").text(display.toString()).build())
                        .addNode(UiNode.builder("k1", new UiRect(0, 400, 200, 500))
                                .windowPkg("com.android.calculator2").clickable(true).text("1").build())
                        .addNode(UiNode.builder("k2", new UiRect(200, 400, 400, 500))
                                .windowPkg("com.android.calculator2").clickable(true).text("2").build())
                        .addNode(UiNode.builder("kmul", new UiRect(400, 400, 600, 500))
                                .windowPkg("com.android.calculator2").clickable(true).text("×").build())
                        .addNode(UiNode.builder("k7", new UiRect(600, 400, 800, 500))
                                .windowPkg("com.android.calculator2").clickable(true).text("7").build())
                        .addNode(UiNode.builder("keq", new UiRect(800, 400, 1000, 500))
                                .windowPkg("com.android.calculator2").clickable(true).text("=").build())
                        .build();
            }

            @Override
            public boolean tap(int x, int y) {
                if (x < 200) display.append("1");
                else if (x < 400) display.append("2");
                else if (x < 600) display.append("*");
                else if (x < 800) display.append("7");
                else if ("12*7".contentEquals(display)) {
                    display.setLength(0);
                    display.append("84");
                }
                return true;
            }
        };

        UiLoopController ctrl = new UiLoopController(calcPlatform, new UiSafetyGate(Set.of()),
                vault, memory, () -> true, () -> 1000L);
        UiLoopController.RunResult calcRes = ctrl.run("12 times 7", "calc",
                new TaskScope(Set.of("com.android.calculator2"), Set.of("calc"), List.of()),
                DoneOracle.textVisible("\\b84\\b"),
                input -> UiAction.tapSeq(List.of("k1", "k2", "kmul", "k7", "keq")),
                "owner_turn:t1", true, false, 6);
        assertEquals(UiLoopController.Outcome.SATISFIED, calcRes.outcome());
        assertEquals(1, calcRes.modelCalls());

        // Now test zero-LLM AppMemory route replay on Settings Dark theme.
        final boolean[] dark = {false};
        UiLoopController.Platform settingsPlatform = new BaseFakePlatform() {
            @Override
            public ScreenSnapshot capture() {
                return ScreenSnapshot.builder()
                        .foregroundPackage("com.android.settings").pageTitle("Display")
                        .addNode(UiNode.builder("sw", new UiRect(0, 200, 1080, 320))
                                .windowPkg("com.android.settings").resourceId("id/dark_theme")
                                .role("switch").text("Dark theme").clickable(true)
                                .checkable(true).checked(dark[0]).build())
                        .build();
            }

            @Override
            public boolean tap(int x, int y) {
                dark[0] = !dark[0];
                return true;
            }
        };
        ScreenSnapshot initial = settingsPlatform.capture();
        memory.saveVerifiedRoute(new AppMemory.Route("r_dark", "com.android.settings", "dark_on", true,
                List.of(new AppMemory.RouteStep(initial.signature.hash, initial.signature.stableIds,
                        UiAction.Kind.SET_TOGGLE,
                        new AppMemory.ElementLocator("id/dark_theme", "Dark theme", "switch"),
                        null, "on")),
                "17", 1, 0));

        UiLoopController routeCtrl = new UiLoopController(settingsPlatform, new UiSafetyGate(Set.of()),
                vault, memory, () -> true, () -> 1000L);
        UiLoopController.RunResult replayRes = routeCtrl.run("Turn on dark theme", "dark_on",
                new TaskScope(Set.of("com.android.settings"), Set.of("settings.display"), List.of()),
                DoneOracle.toggleIs("Dark theme", true),
                input -> { throw new AssertionError("route replay must not call model"); },
                "owner_turn:t2", true, false, 5);
        assertEquals(UiLoopController.Outcome.SATISFIED, replayRes.outcome());
        assertTrue(replayRes.usedRouteReplay());
        assertEquals(0, replayRes.modelCalls());
    }

    @Test
    public void stuckEscalationCapsAtTwoAndOwnerTakeoverCancelsImmediately() {
        final boolean[] tookOver = {false};
        UiLoopController.Platform stuckPlatform = new BaseFakePlatform() {
            @Override
            public boolean ownerTookOver() {
                return tookOver[0];
            }

            @Override
            public ScreenSnapshot capture() {
                return ScreenSnapshot.builder()
                        .foregroundPackage("com.example.app").pageTitle("Stuck")
                        .addNode(UiNode.builder("b", new UiRect(0, 200, 500, 300))
                                .windowPkg("com.example.app").clickable(true).text("Retry").build())
                        .build();
            }
        };
        UiLoopController ctrl = new UiLoopController(stuckPlatform, new UiSafetyGate(Set.of()),
                vault, memory, () -> true, () -> 1000L);
        TaskScope scope = new TaskScope(Set.of("com.example.app"), Set.of("ui"), List.of());

        UiLoopController.RunResult stuckRes = ctrl.run("Do thing", "", scope,
                DoneOracle.textVisible("NeverAppears"), input -> UiAction.tap("b"),
                "owner_turn:t3", true, false, 20);
        assertEquals(UiLoopController.Outcome.STUCK_STOP, stuckRes.outcome());
        assertEquals(StuckDetector.MAX_ESCALATIONS_PER_TASK, stuckRes.escalations());

        tookOver[0] = true;
        UiLoopController.RunResult cancelRes = ctrl.run("Do thing", "", scope,
                DoneOracle.textVisible("NeverAppears"), input -> UiAction.tap("b"),
                "owner_turn:t4", true, false, 20);
        assertEquals(UiLoopController.Outcome.CANCELLED_BY_OWNER, cancelRes.outcome());
        assertEquals(0, cancelRes.modelCalls());
    }

    private abstract static class BaseFakePlatform implements UiLoopController.Platform {
        @Override public boolean ownerTookOver() { return false; }
        @Override public boolean tap(int x, int y) { return true; }
        @Override public boolean setText(String elementId, char[] text) { return true; }
        @Override public boolean scrollVector(int sx, int sy, int ex, int ey) { return true; }
        @Override public boolean globalBack() { return true; }
        @Override public boolean globalHome() { return true; }
        @Override public boolean openApp(String pkg) { return true; }
        @Override public boolean confirmVaultFill(OwnerVault.Confirmation level, String s) { return true; }
    }
}
