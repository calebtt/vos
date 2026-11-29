package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.OfflinePlaneDispatcher.DispatchResult;
import com.vos.actuator.OfflinePlaneDispatcher.Status;
import com.vos.actuator.OfflinePlaneDispatcher.Variant;
import com.vos.actuator.OfflineRecognizer.Hypothesis;
import com.vos.actuator.OfflineRecognizer.Recognition;
import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.mode.ModeController;
import com.vos.actuator.mode.ModeSource;
import com.vos.actuator.timer.AlarmScheduler;
import com.vos.actuator.timer.TimerEntry;
import com.vos.actuator.timer.TimerScheduler;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** M1-OFF-01 (#137): the OfflinePlane dispatcher, all in the actuator, no network, no session. */
public class OfflinePlaneDispatcherTest {
    private static final int MEDIA = 3;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** Media keys and volume with an immediate, observable reaction. */
    private static final class FakePlatform implements FastTools.Platform {
        final Map<Integer, Integer> volume = new HashMap<>(Map.of(MEDIA, 7));
        final List<String> acts = new ArrayList<>();
        String state = "playing";
        String title = "Track 1";
        int track = 1;

        @Override public long nowMillis() { return 1792501200000L; }
        @Override public String zoneId() { return "America/Chicago"; }
        @Override public int streamMin(int s) { return 0; }
        @Override public int streamMax(int s) { return 25; }
        @Override public int streamVolume(int s) { return volume.getOrDefault(s, 0); }

        @Override
        public void setStreamVolume(int s, int index) {
            acts.add("volume " + s + " " + index);
            volume.put(s, index);
        }

        @Override
        public void mediaKey(int keyCode) {
            acts.add("key " + keyCode);
            switch (keyCode) {
                case 127: state = "paused"; break;
                case 126: state = "playing"; break;
                case 87: track++; title = "Track " + track; break;
                case 88: track--; title = "Track " + track; break;
                default: break;
            }
        }

        @Override public String mediaState() { return state; }
        @Override public String mediaId() { return null; }
        @Override public String mediaTitle() { return title; }
        @Override public void sleep(long ms) { }
        @Override public boolean globalAction(int action) { return false; }
        @Override public String foregroundPackage() { return null; }
        @Override public String homePackage() { return null; }
        @Override public List<String[]> launchableApps() { return List.of(); }
        @Override public boolean launch(String pkg, String activity) { return false; }
    }

    private final FakePlatform platform = new FakePlatform();
    private final List<Map<String, Object>> audit = new ArrayList<>();
    private final AtomicBoolean writable = new AtomicBoolean(true);
    private final AtomicInteger stops = new AtomicInteger();
    private final AtomicReference<String> storedMode = new AtomicReference<>("full");
    private final List<TimerEntry> armed = new ArrayList<>();
    private ModeController mode;
    private TimerScheduler timers;
    private OfflinePlaneDispatcher dispatcher;

    @Before
    public void setUp() throws Exception {
        mode = new ModeController(
                new ModeController.ModeStore() {
                    @Override public String readModeWire() { return storedMode.get(); }
                    @Override public String writeModeWire(String w, String s) { storedMode.set(w); return null; }
                },
                () -> false, ModeController.Hooks.NOOP, () -> 1_000L, audit::add);
        File file = new File(tmp.getRoot(), "timers.json");
        timers = new TimerScheduler(file,
                new TimerScheduler.Clock() {
                    @Override public long wallMs() { return 1_800_000_000_000L; }
                    @Override public long monotonicMs() { return 5_000L; }
                },
                new AlarmScheduler() {
                    @Override public void arm(TimerEntry entry, boolean alarmClock) { armed.add(entry); }
                    @Override public void disarm(String id) { }
                },
                writable::get, audit::add);
        dispatcher = new OfflinePlaneDispatcher(
                new FastTools(platform, writable::get), timers, null, mode,
                stops::incrementAndGet, writable::get, audit::add);
    }

    private List<Map<String, Object>> dispatchLines() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> l : audit) {
            if (OfflinePlaneDispatcher.AUDIT_EVENT.equals(l.get("event"))) {
                out.add(l);
            }
        }
        return out;
    }

    private Map<String, Object> lastDispatchLine() {
        List<Map<String, Object>> l = dispatchLines();
        return l.isEmpty() ? null : l.get(l.size() - 1);
    }

    private void enterPaused() {
        assertTrue(mode.requestModeChange(AgentMode.PAUSED, ModeSource.QS_TILE, false).allowed());
        assertTrue(mode.isPaused());
    }

    // ---- defaults & variants ----

    @Test
    public void defaultsToExtendedAndVariantSwitchIsAudited() {
        assertEquals(Variant.EXTENDED, dispatcher.variant());
        assertEquals("actuator:offline_grammar_strict", Variant.STRICT.id);
        assertEquals("actuator:offline_grammar_extended", Variant.EXTENDED.id);
        assertTrue(dispatcher.withVariant(Variant.STRICT) == dispatcher);
        assertEquals(Variant.STRICT, dispatcher.variant());
        Map<String, Object> l = audit.get(audit.size() - 1);
        assertEquals(OfflinePlaneDispatcher.VARIANT_AUDIT_EVENT, l.get("event"));
        assertEquals(Variant.EXTENDED.id, l.get("from"));
        assertEquals(Variant.STRICT.id, l.get("to"));
        assertEquals(true, l.get("offline"));
    }

    // ---- fail-safe core ----

    @Test
    public void stopAndCancelAlwaysRunEvenPausedAndAuditUnwritable() {
        enterPaused();
        writable.set(false);
        DispatchResult r = dispatcher.dispatchFinalText("stop", 0.95);
        assertEquals(Status.VERIFIED, r.status());
        assertEquals("stop", r.command());
        r = dispatcher.dispatchFinalText("cancel", 0.95);
        assertEquals(Status.VERIFIED, r.status());
        assertEquals("cancel", r.command());
        assertEquals(2, stops.get());
        Map<String, Object> l = lastDispatchLine();
        assertEquals("cancel", l.get("command"));
        assertEquals("VERIFIED", l.get("status"));
        assertEquals(true, l.get("offline"));
        assertTrue(platform.acts.isEmpty());
    }

    @Test
    public void stopFiresOnPartialsAndInsideLongerPhrases() {
        DispatchResult r = dispatcher.dispatch(new Recognition(List.of(new Hypothesis("please stop now", 0.6)), false));
        assertEquals(Status.VERIFIED, r.status());
        assertEquals(1, stops.get());
        // In STRICT too: the fail-safe core is shared.
        dispatcher.setVariant(Variant.STRICT);
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("stop the music", 0.8).status());
        assertEquals(2, stops.get());
    }

    @Test
    public void pauseAndVolumeGoThroughFastTools() {
        DispatchResult r = dispatcher.dispatchFinalText("pause", 0.9);
        assertEquals(Status.VERIFIED, r.status());
        assertEquals("pause", r.command());
        assertEquals("paused", platform.state);
        assertTrue(platform.acts.contains("key 127"));

        int before = platform.volume.get(MEDIA);
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("volume up", 0.9).status());
        assertTrue(platform.volume.get(MEDIA) > before);
        int mid = platform.volume.get(MEDIA);
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("Volume down.", 0.9).status());
        assertTrue(platform.volume.get(MEDIA) < mid);
        assertEquals("volume_down", lastDispatchLine().get("command"));
    }

    @Test
    public void yesAndNoAreNeverStandaloneCommands() {
        assertEquals(Status.UNMATCHED, dispatcher.dispatchFinalText("yes", 0.99).status());
        assertEquals(Status.UNMATCHED, dispatcher.dispatchFinalText("no", 0.99).status());
        assertTrue(platform.acts.isEmpty());
        assertTrue(dispatchLines().isEmpty());
        assertEquals(0, stops.get());
    }

    // ---- utility commands ----

    @Test
    public void playNextPreviousInBothVariants() {
        for (Variant v : Variant.values()) {
            dispatcher.setVariant(v);
            platform.state = "paused";
            assertEquals(v.name(), Status.VERIFIED, dispatcher.dispatchFinalText("play", 0.9).status());
            assertEquals("playing", platform.state);
            int t = platform.track;
            assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("next", 0.9).status());
            assertEquals(t + 1, platform.track);
            assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("previous", 0.9).status());
            assertEquals(t, platform.track);
            assertEquals(v.id, lastDispatchLine().get("variant"));
        }
    }

    @Test
    public void extendedPhrasingsOnlyInExtended() {
        platform.state = "paused";
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("resume", 0.9).status());
        assertEquals("play", lastDispatchLine().get("command"));
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("skip", 0.9).status());
        assertEquals("next", lastDispatchLine().get("command"));
        int v0 = platform.volume.get(MEDIA);
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("louder", 0.9).status());
        assertTrue(platform.volume.get(MEDIA) > v0);
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("quieter", 0.9).status());
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("What time is it?", 0.9).status());
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("what is the time", 0.9).status());
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("What's the time", 0.9).status());

        dispatcher.setVariant(Variant.STRICT);
        int acts = platform.acts.size();
        for (String s : List.of("resume", "skip", "louder", "quieter", "what time is it",
                "wifi on", "wifi off", "set a timer for 5 minutes", "timer five minutes")) {
            assertEquals(s, Status.UNMATCHED, dispatcher.dispatchFinalText(s, 0.95).status());
        }
        assertEquals(acts, platform.acts.size());
        assertTrue(armed.isEmpty());
    }

    @Test
    public void timeIsReadOnlyAndRunsPausedAndWithAuditUnwritable() {
        DispatchResult r = dispatcher.dispatchFinalText("time", 0.9);
        assertEquals(Status.VERIFIED, r.status());
        assertTrue(r.detail().contains("2026-10-20"));
        enterPaused();
        writable.set(false);
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("time", 0.9).status());
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("what time is it", 0.9).status());
    }

    @Test
    public void timerFiveMinutesStrictAndExtended() {
        dispatcher.setVariant(Variant.STRICT);
        DispatchResult r = dispatcher.dispatchFinalText("timer 5 minutes", 0.9);
        assertEquals(Status.VERIFIED, r.status());
        assertEquals("timer", r.command());
        assertEquals(1, timers.listOwner().size());
        TimerEntry e = timers.listOwner().get(0);
        assertEquals(1_800_000_000_000L + 5 * 60_000L, e.triggerAtWallMs);
        assertEquals(300L, lastDispatchLine().get("duration_s"));

        dispatcher.setVariant(Variant.EXTENDED);
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("set a timer for 10 seconds", 0.9).status());
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("set timer for twenty five minutes", 0.9).status());
        assertEquals(1500L, lastDispatchLine().get("duration_s"));
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("timer sixty seconds", 0.9).status());
        assertEquals(60L, lastDispatchLine().get("duration_s"));
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("set a timer for one hour", 0.9).status());
        assertEquals(3600L, lastDispatchLine().get("duration_s"));
        assertEquals(5, timers.listOwner().size());
        // The owner's words never become a label.
        for (TimerEntry t : timers.listOwner()) {
            assertEquals(OfflinePlaneDispatcher.TIMER_LABEL, t.label);
        }
    }

    @Test
    public void timerRejectsZeroAndOverADay() {
        DispatchResult r = dispatcher.dispatchFinalText("timer 0 minutes", 0.9);
        assertEquals(Status.FAILED, r.status());
        assertEquals("bad_args", r.reason());
        r = dispatcher.dispatchFinalText("timer 25 hours", 0.9);
        assertEquals(Status.FAILED, r.status());
        assertEquals("bad_args", r.reason());
        r = dispatcher.dispatchFinalText("timer 99999999999 hours", 0.9);
        assertEquals(Status.FAILED, r.status());
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("timer 24 hours", 0.9).status());
        assertEquals(1, timers.listOwner().size());
        // Not a timer phrase at all.
        assertEquals(Status.UNMATCHED, dispatcher.dispatchFinalText("timer 5 fortnights", 0.9).status());
        assertEquals(Status.UNMATCHED, dispatcher.dispatchFinalText("timer minutes", 0.9).status());
        assertEquals(Status.UNMATCHED, dispatcher.dispatchFinalText("timer 5 minutes please", 0.9).status());
    }

    // ---- wifi ----

    private static final class FakeWifi implements OfflinePlaneDispatcher.WifiControl {
        Boolean on = false;
        boolean applies = true;
        boolean accepts = true;
        final List<Boolean> requests = new ArrayList<>();

        @Override public Boolean isWifiEnabled() { return on; }

        @Override
        public boolean requestWifi(boolean want) {
            requests.add(want);
            if (accepts && applies) {
                on = want;
            }
            return accepts;
        }
    }

    @Test
    public void wifiOnOffThroughWifiControl() {
        FakeWifi wifi = new FakeWifi();
        dispatcher.withWifiControl(wifi);
        DispatchResult r = dispatcher.dispatchFinalText("turn on wifi", 0.9);
        assertEquals(Status.VERIFIED, r.status());
        assertEquals("wifi_on", r.command());
        assertEquals(Boolean.TRUE, wifi.on);
        // Already on: verified without a second request.
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("wifi on", 0.9).status());
        assertEquals(1, wifi.requests.size());
        assertEquals(Status.VERIFIED, dispatcher.dispatchFinalText("turn off wifi", 0.9).status());
        assertEquals(Boolean.FALSE, wifi.on);

        // Panel shown but the owner has not flipped it yet: honest UNVERIFIED.
        wifi.applies = false;
        r = dispatcher.dispatchFinalText("wifi on", 0.9);
        assertEquals(Status.UNVERIFIED, r.status());
        assertEquals("owner_toggle_required", r.reason());
        wifi.accepts = false;
        r = dispatcher.dispatchFinalText("turn on wifi", 0.9);
        assertEquals(Status.FAILED, r.status());
        assertEquals("wifi_refused", r.reason());
    }

    @Test
    public void wifiWithoutControlFailsHonestly() {
        DispatchResult r = dispatcher.dispatchFinalText("turn on wifi", 0.9);
        assertEquals(Status.FAILED, r.status());
        assertEquals("wifi_unsupported", r.reason());
    }

    // ---- fail closed ----

    @Test
    public void pausedModeVetoesEveryStateChange() {
        FakeWifi wifi = new FakeWifi();
        dispatcher.withWifiControl(wifi);
        enterPaused();
        for (String s : List.of("pause", "play", "next", "previous", "volume up", "volume down",
                "timer 5 minutes", "turn on wifi", "louder", "skip")) {
            DispatchResult r = dispatcher.dispatchFinalText(s, 0.95);
            assertEquals(s, Status.VETOED, r.status());
            assertEquals(s, "mode_paused", r.reason());
        }
        assertTrue(platform.acts.isEmpty());
        assertTrue(timers.listOwner().isEmpty());
        assertTrue(wifi.requests.isEmpty());
        assertEquals("mode_paused", lastDispatchLine().get("reason"));
    }

    @Test
    public void auditUnwritableFailsClosedOnStateChanges() {
        FakeWifi wifi = new FakeWifi();
        dispatcher.withWifiControl(wifi);
        writable.set(false);
        for (String s : List.of("pause", "play", "next", "volume up", "timer 5 minutes", "wifi on")) {
            DispatchResult r = dispatcher.dispatchFinalText(s, 0.95);
            assertEquals(s, Status.FAILED, r.status());
            assertEquals(s, "audit_unwritable", r.reason());
        }
        assertTrue(platform.acts.isEmpty());
        assertTrue(timers.listOwner().isEmpty());
        assertTrue(wifi.requests.isEmpty());
    }

    @Test
    public void lowConfidenceAndPartialsDoNotDispatchUtilities() {
        assertEquals(Status.UNMATCHED, dispatcher.dispatchFinalText("play", 0.69).status());
        assertEquals(Status.UNMATCHED, dispatcher.dispatchFinalText("timer 5 minutes", 0.5).status());
        assertEquals(Status.UNMATCHED,
                dispatcher.dispatch(new Recognition(List.of(new Hypothesis("next", 0.99)), false)).status());
        assertEquals(Status.UNMATCHED, dispatcher.dispatchFinalText("pause", 0.6).status());
        assertEquals(Status.UNMATCHED, dispatcher.dispatchFinalText("", 0.99).status());
        assertEquals(Status.UNMATCHED, dispatcher.dispatch(null).status());
        assertEquals(Status.UNMATCHED, dispatcher.dispatchFinalText("play", Double.NaN).status());
        // The top alternative decides, not a lower-scored one.
        Recognition r = new Recognition(List.of(new Hypothesis("play", 0.75), new Hypothesis("plate", 0.9)), true);
        assertEquals(Status.UNMATCHED, dispatcher.dispatch(r).status());
        assertTrue(platform.acts.isEmpty());
    }

    @Test
    public void auditCarriesNoRecognizedTextOrLabels() {
        dispatcher.withWifiControl(new FakeWifi());
        dispatcher.dispatchFinalText("set a timer for 5 minutes", 0.9);
        dispatcher.dispatchFinalText("stop the secret project", 0.9);
        dispatcher.dispatchFinalText("wifi on", 0.9);
        for (Map<String, Object> l : dispatchLines()) {
            assertEquals(true, l.get("offline"));
            for (Map.Entry<String, Object> e : l.entrySet()) {
                String v = String.valueOf(e.getValue());
                assertFalse(e.getKey(), v.contains("secret"));
                assertFalse(e.getKey(), v.contains("set a timer"));
                assertFalse(e.getKey(), v.contains(OfflinePlaneDispatcher.TIMER_LABEL));
            }
            assertTrue(l.keySet().stream().allMatch(k -> List.of(
                    "event", "command", "variant", "status", "offline", "reason", "duration_s").contains(k)));
        }
    }

    // ---- zero network / zero session ----

    @Test
    public void hasZeroNetworkOrSessionDependency() {
        List<Class<?>> types = new ArrayList<>();
        for (Constructor<?> c : OfflinePlaneDispatcher.class.getDeclaredConstructors()) {
            types.addAll(List.of(c.getParameterTypes()));
        }
        for (Field f : OfflinePlaneDispatcher.class.getDeclaredFields()) {
            types.add(f.getType());
        }
        for (Class<?> t : types) {
            String n = t.getName();
            assertFalse(n, n.startsWith("com.vos.session"));
            assertFalse(n, n.startsWith("com.vos.ipc"));
            assertFalse(n, n.startsWith("java.net"));
            assertFalse(n, n.startsWith("android.net"));
            assertFalse(n, n.startsWith("javax.net"));
            assertFalse(n, n.equals("com.vos.actuator.TurnService") || n.equals("com.vos.actuator.TypedChat"));
        }
    }

    @Test
    public void stopRunsEvenWhenAuditSinkThrows() {
        OfflinePlaneDispatcher broken = new OfflinePlaneDispatcher(
                null, null, null, null, stops::incrementAndGet, () -> false,
                line -> { throw new IllegalStateException("disk full"); });
        assertEquals(Status.VERIFIED, broken.dispatchFinalText("stop", 0.9).status());
        assertEquals(1, stops.get());
        // No fast tools or timers bound: honest failures, never a crash.
        assertEquals(Status.FAILED, broken.dispatchFinalText("time", 0.9).status());
        assertNull(broken.dispatchFinalText("hello", 0.9).command());
    }
}
