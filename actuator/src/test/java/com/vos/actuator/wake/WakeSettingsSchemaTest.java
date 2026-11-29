package com.vos.actuator.wake;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.locked.WakeRoutePolicy.WakeMicSetting;
import com.vos.actuator.wake.WakeSettingsSchema.ParseResult;
import com.vos.actuator.wake.WakeSettingsSchema.WakeSettings;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Test;

/** M1-CFG-01 (#200, #4). */
public final class WakeSettingsSchemaTest {
    private final List<Map<String, Object>> audit = new ArrayList<>();

    @Test
    public void keysMatchWireNames() {
        assertEquals("wake_word_after_unlock", WakeSettingsSchema.KEY_WAKE_WORD_AFTER_UNLOCK);
        assertEquals("wake_locked", WakeSettingsSchema.KEY_WAKE_LOCKED);
        assertEquals("wake_stream_aec", WakeSettingsSchema.KEY_WAKE_STREAM_AEC);
        assertEquals("wake_mic_source", WakeSettingsSchema.KEY_WAKE_MIC_SOURCE);
    }

    @Test
    public void defaultsAreConservative() {
        WakeSettings d = WakeSettings.defaults();
        assertTrue(d.wakeWordAfterUnlock());
        assertFalse("locked-screen wake must default off", d.wakeLocked());
        assertTrue(d.wakeStreamAec());
        assertEquals(WakeMicSetting.PHONE_MIC, d.wakeMicSource());
    }

    @Test
    public void nullAndEmptyMapGiveDefaultsWithoutAudit() {
        assertEquals(WakeSettings.defaults(), WakeSettingsSchema.parse((Map<String, ?>) null, audit::add).settings());
        ParseResult r = WakeSettingsSchema.parse(Map.of(), audit::add);
        assertEquals(WakeSettings.defaults(), r.settings());
        assertTrue(r.clean());
        assertTrue(audit.isEmpty());
    }

    @Test
    public void validMapParses() {
        ParseResult r = WakeSettingsSchema.parse(Map.of(
                "wake_word_after_unlock", false,
                "wake_locked", true,
                "wake_stream_aec", false,
                "wake_mic_source", "headset_mic"), audit::add);
        assertTrue(r.clean());
        assertEquals(new WakeSettings(false, true, false, WakeMicSetting.HEADSET_MIC), r.settings());
        assertTrue(audit.isEmpty());
    }

    @Test
    public void booleanStringsAndMicCaseAreTolerated() {
        ParseResult r = WakeSettingsSchema.parse(Map.of(
                "wake_locked", " TRUE ",
                "wake_stream_aec", "false",
                "wake_mic_source", " Headset_Mic "), audit::add);
        assertTrue(r.clean());
        assertTrue(r.settings().wakeLocked());
        assertFalse(r.settings().wakeStreamAec());
        assertEquals(WakeMicSetting.HEADSET_MIC, r.settings().wakeMicSource());
    }

    @Test
    public void corruptValuesFallBackAndAuditOnce() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("wake_word_after_unlock", 7);
        raw.put("wake_locked", "yes please");
        raw.put("wake_stream_aec", null);
        raw.put("wake_mic_source", "car_mic");
        ParseResult r = WakeSettingsSchema.parse(raw, audit::add);
        assertEquals(WakeSettings.defaults(), r.settings());
        assertEquals(4, r.warnings().size());
        assertEquals(1, audit.size());
        Map<String, Object> line = audit.get(0);
        assertEquals(WakeSettingsSchema.AUDIT_EVENT_FALLBACK, line.get("event"));
        assertEquals(r.warnings(), line.get("warnings"));
        assertEquals(WakeSettings.defaults().toMap(), line.get("applied"));
    }

    @Test
    public void corruptLockedNeverEnablesLockedWake() {
        ParseResult r = WakeSettingsSchema.parse(Map.of("wake_locked", 1), audit::add);
        assertFalse(r.settings().wakeLocked());
        assertFalse(r.clean());
    }

    @Test
    public void warningsDoNotEchoRawValues() {
        String secretish = "SEEDED_PERSONAL_value_771";
        ParseResult r = WakeSettingsSchema.parse(Map.of("wake_mic_source", secretish), audit::add);
        assertFalse(r.warnings().get(0).contains(secretish));
        assertFalse(audit.get(0).toString().contains(secretish));
    }

    @Test
    public void unknownKeysAreIgnored() {
        ParseResult r = WakeSettingsSchema.parse(Map.of("something_else", "x", "wake_locked", true), audit::add);
        assertTrue(r.clean());
        assertTrue(r.settings().wakeLocked());
    }

    @Test
    public void jsonParsesAndJsonNullFallsBack() throws Exception {
        JSONObject ok = new JSONObject()
                .put("wake_locked", true)
                .put("wake_mic_source", "headset_mic");
        ParseResult r = WakeSettingsSchema.parse(ok, audit::add);
        assertTrue(r.clean());
        assertTrue(r.settings().wakeLocked());
        assertEquals(WakeMicSetting.HEADSET_MIC, r.settings().wakeMicSource());

        JSONObject bad = new JSONObject().put("wake_stream_aec", JSONObject.NULL).put("wake_locked", new JSONObject());
        ParseResult b = WakeSettingsSchema.parse(bad, audit::add);
        assertTrue(b.settings().wakeStreamAec());
        assertFalse(b.settings().wakeLocked());
        assertEquals(2, b.warnings().size());
        assertEquals(1, audit.size());

        assertEquals(WakeSettings.defaults(), WakeSettingsSchema.parse((JSONObject) null, audit::add).settings());
    }

    @Test
    public void toMapRoundTrips() {
        WakeSettings s = new WakeSettings(false, true, false, WakeMicSetting.HEADSET_MIC);
        assertEquals(s, WakeSettingsSchema.parse(s.toMap(), audit::add).settings());
        assertEquals(s, WakeSettingsSchema.parse(new JSONObject(s.toMap()), audit::add).settings());
    }

    @Test
    public void nullMicInRecordUsesDefault() {
        assertEquals(WakeMicSetting.PHONE_MIC, new WakeSettings(true, false, true, null).wakeMicSource());
    }

    @Test(expected = UnsupportedOperationException.class)
    public void warningsAreImmutable() {
        WakeSettingsSchema.parse(Map.of("wake_locked", 3), audit::add).warnings().add("x");
    }
}
