package com.vos.actuator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.os.PowerManager;
import com.vos.actuator.sensors.TypedDataQueryEngine;
import com.vos.actuator.sensors.TypedDataQueryEngine.InstalledApp;
import com.vos.actuator.sensors.TypedDataQueryEngine.QueryResult;
import com.vos.actuator.sensors.TypedDataQueryEngine.Status;
import com.vos.actuator.sensors.TypedDataQueryEngine.StorageStats;
import com.vos.actuator.ui.UiAgentBridge;
import com.vos.actuator.worklog.ThermalGuard;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.Test;

/**
 * Pure-JVM coverage for {@link AndroidThermalReader} and {@link AndroidTypedDataQueryPlatform}
 * (M3-THERM-01 #100, M5-QUERY-01 #110). The Android reads stay on device; these tests call the
 * conversion helpers and hand them to {@link TypedDataQueryEngine} and
 * {@link UiAgentBridge.ThermalReading}.
 */
public class AndroidThermalAndQueryAdapterTest {
    @Test
    public void mapReadingKeepsFiniteNonNegativeHeadroom() {
        UiAgentBridge.ThermalReading cool = AndroidThermalReader.mapReading(0f, PowerManager.THERMAL_STATUS_NONE);
        assertEquals(0f, cool.headroom(), 0f);
        assertEquals(ThermalGuard.Status.NONE, cool.status());

        UiAgentBridge.ThermalReading slow = AndroidThermalReader.mapReading(
                ThermalGuard.SLOW_HEADROOM, PowerManager.THERMAL_STATUS_LIGHT);
        assertEquals(0.8f, slow.headroom(), 0f);
        assertEquals(ThermalGuard.Status.LIGHT, slow.status());

        UiAgentBridge.ThermalReading stop = AndroidThermalReader.mapReading(
                ThermalGuard.STOP_HEADROOM, PowerManager.THERMAL_STATUS_SEVERE);
        assertEquals(1f, stop.headroom(), 0f);
        assertEquals(ThermalGuard.Status.SEVERE, stop.status());

        // Headroom may exceed 1.0; that is still a real forecast, not "unsupported".
        UiAgentBridge.ThermalReading over = AndroidThermalReader.mapReading(1.5f, PowerManager.THERMAL_STATUS_CRITICAL);
        assertEquals(1.5f, over.headroom(), 0f);
        assertEquals(ThermalGuard.Status.CRITICAL, over.status());
    }

    @Test
    public void mapReadingTurnsNegativeAndNonFiniteHeadroomIntoNaN() {
        float[] unsupported = {
            Float.NaN, -0.01f, -1f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY
        };
        for (float raw : unsupported) {
            UiAgentBridge.ThermalReading reading =
                    AndroidThermalReader.mapReading(raw, PowerManager.THERMAL_STATUS_SEVERE);
            assertTrue("headroom " + raw, Float.isNaN(reading.headroom()));
            // Status still counts: an unknown headroom is decided by status alone.
            assertEquals(ThermalGuard.Status.SEVERE, reading.status());
        }
    }

    @Test
    public void mapReadingMapsEveryThermalStatusAndTreatsOutOfRangeAsShutdown() {
        int[] codes = {
            PowerManager.THERMAL_STATUS_NONE,
            PowerManager.THERMAL_STATUS_LIGHT,
            PowerManager.THERMAL_STATUS_MODERATE,
            PowerManager.THERMAL_STATUS_SEVERE,
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN
        };
        ThermalGuard.Status[] expected = ThermalGuard.Status.values();
        assertEquals(7, expected.length);
        assertEquals(expected.length, codes.length);
        for (int code = 0; code < codes.length; code++) {
            assertEquals(code, codes[code]);
            assertEquals(expected[code], AndroidThermalReader.mapReading(0.2f, code).status());
            assertEquals(expected[code], AndroidThermalReader.mapReading(0.2f, codes[code]).status());
        }
        assertEquals(ThermalGuard.Status.SHUTDOWN, AndroidThermalReader.mapReading(0.2f, -1).status());
        assertEquals(ThermalGuard.Status.SHUTDOWN, AndroidThermalReader.mapReading(0.2f, 7).status());
        assertEquals(ThermalGuard.Status.SHUTDOWN,
                AndroidThermalReader.mapReading(0.2f, Integer.MAX_VALUE).status());
        assertEquals(0.2f, AndroidThermalReader.mapReading(0.2f, 99).headroom(), 0f);
    }

    @Test
    public void filterAndSortAppsDropsOlderRowsDedupsPackagesAndSortsNewestFirst() {
        long since = 1_000L;
        List<InstalledApp> raw = new ArrayList<>();
        raw.add(null);
        raw.add(new InstalledApp(null, "Nope", 9_000L));
        raw.add(new InstalledApp("  ", "Blank", 9_000L));
        raw.add(new InstalledApp("com.old", "Old", 999L));
        raw.add(new InstalledApp("com.z", "Zee", 5_000L));
        raw.add(new InstalledApp("com.a", "", 5_000L));
        raw.add(new InstalledApp("com.a", "Aay", 5_000L));
        raw.add(new InstalledApp("com.a", "Aay again", 5_000L));
        raw.add(new InstalledApp("com.m", "Emm", 5_000L));
        raw.add(new InstalledApp("com.maps", "Maps", 8_000L));
        raw.add(new InstalledApp("com.maps", "Maps Go", 8_000L));
        raw.add(new InstalledApp("com.edge", "Edge", since));

        List<InstalledApp> snapshot = new ArrayList<>(raw);
        List<InstalledApp> out = AndroidTypedDataQueryPlatform.filterAndSortApps(raw, since);
        assertEquals(snapshot, raw);

        assertEquals(List.of(
                new InstalledApp("com.maps", "Maps", 8_000L),
                new InstalledApp("com.a", "Aay", 5_000L),
                new InstalledApp("com.m", "Emm", 5_000L),
                new InstalledApp("com.z", "Zee", 5_000L),
                new InstalledApp("com.edge", "Edge", 1_000L)), out);
        assertTrue(AndroidTypedDataQueryPlatform.filterAndSortApps(null, since).isEmpty());
        assertTrue(AndroidTypedDataQueryPlatform.filterAndSortApps(List.of(), since).isEmpty());
    }

    @Test
    public void dateWindowArgsConvertsMillisecondsToSecondsAndRejectsAnInvalidWindow() {
        assertArrayEquals(new String[] {"0", "0", "0", "0"},
                AndroidTypedDataQueryPlatform.dateWindowArgs(0L, 0L));
        // Remainder truncates; an exact second stays in that second and does not round up.
        assertArrayEquals(new String[] {"0", "0", "999", "999"},
                AndroidTypedDataQueryPlatform.dateWindowArgs(999L, 999L));
        assertArrayEquals(new String[] {"1", "1", "1000", "1000"},
                AndroidTypedDataQueryPlatform.dateWindowArgs(1_000L, 1_000L));
        assertArrayEquals(new String[] {"1", "2", "1999", "2000"},
                AndroidTypedDataQueryPlatform.dateWindowArgs(1_999L, 2_000L));
        assertArrayEquals(new String[] {"1", "2", "1500", "2500"},
                AndroidTypedDataQueryPlatform.dateWindowArgs(1_500L, 2_500L));
        assertArrayEquals(new String[] {"3600", "3600", "3600000", "3600000"},
                AndroidTypedDataQueryPlatform.dateWindowArgs(3_600_000L, 3_600_000L));

        long lastSec = Long.MAX_VALUE / 1000L;
        long prevMs = lastSec * 1000L - 1L;
        assertArrayEquals(new String[] {
                Long.toString(lastSec - 1), Long.toString(lastSec),
                Long.toString(prevMs), Long.toString(prevMs + 1L)},
                AndroidTypedDataQueryPlatform.dateWindowArgs(prevMs, prevMs + 1L));
        assertArrayEquals(new String[] {
                Long.toString(Long.MAX_VALUE / 1000L), Long.toString(Long.MAX_VALUE / 1000L),
                Long.toString(Long.MAX_VALUE), Long.toString(Long.MAX_VALUE)},
                AndroidTypedDataQueryPlatform.dateWindowArgs(Long.MAX_VALUE, Long.MAX_VALUE));

        assertNull(AndroidTypedDataQueryPlatform.dateWindowArgs(5_000L, 4_999L));
        assertNull(AndroidTypedDataQueryPlatform.dateWindowArgs(-1L, 1_000L));
        assertNull(AndroidTypedDataQueryPlatform.dateWindowArgs(-100L, -50L));
        assertNull(AndroidTypedDataQueryPlatform.dateWindowArgs(0L, -1L));
    }

    @Test
    public void helpersWireIntoTypedDataQueryEngineAndThermalReading() throws Exception {
        List<InstalledApp> raw = List.of(
                new InstalledApp("com.old", "Old", 100L),
                new InstalledApp("org.example.notes", "Notes", 5_000L),
                new InstalledApp("org.example.notes", "Notes extra", 5_000L),
                new InstalledApp("org.example.maps", "Maps", 9_000L));
        List<Map<String, Object>> audit = new ArrayList<>();
        TypedDataQueryEngine engine = new TypedDataQueryEngine(new TypedDataQueryEngine.Platform() {
            @Override
            public int countPhotosBetween(long fromWallMs, long toWallMs) {
                String[] args = AndroidTypedDataQueryPlatform.dateWindowArgs(fromWallMs, toWallMs);
                if (args == null) {
                    return -1;
                }
                long fromSec = Long.parseLong(args[0]);
                long toSec = Long.parseLong(args[1]);
                long span = toSec - fromSec + 1L;
                return span > Integer.MAX_VALUE ? -1 : (int) span;
            }

            @Override
            public Boolean isBluetoothEnabled() {
                return Boolean.FALSE;
            }

            @Override
            public StorageStats readInternalStorage() {
                return new StorageStats(1L << 30, 4L << 30);
            }

            @Override
            public List<InstalledApp> listAppsInstalledSince(long sinceWallMs) {
                return AndroidTypedDataQueryPlatform.filterAndSortApps(raw, sinceWallMs);
            }
        }, audit::add);

        // 1999ms..2000ms covers DATE_ADDED seconds 1 and 2.
        QueryResult photos = engine.queryPhotosCount(1_999L, 2_000L);
        assertEquals(Status.VERIFIED, photos.status());
        assertEquals(2, photos.data().getInt("count"));
        assertEquals("You took 2 photos in that period.", photos.plainAnswer());
        assertEquals(0, photos.rung7Steps());
        assertEquals(0, photos.cloudImages());

        QueryResult inverted = engine.queryPhotosCount(3_000L, 1_000L);
        assertEquals(Status.FAILED, inverted.status());
        assertEquals("invalid time window", inverted.plainAnswer());

        QueryResult negative = engine.queryPhotosCount(-10L, 1_000L);
        assertEquals(Status.FAILED, negative.status());
        assertEquals("media query unavailable", negative.plainAnswer());

        QueryResult bluetooth = engine.queryBluetoothState();
        assertEquals(Status.VERIFIED, bluetooth.status());
        assertFalse(bluetooth.data().getBoolean("enabled"));
        assertEquals("Bluetooth is off. I checked the device setting.", bluetooth.plainAnswer());

        QueryResult storage = engine.queryStorageFree();
        assertEquals(Status.VERIFIED, storage.status());
        assertEquals("You have 1.0 GB free out of 4.0 GB.", storage.plainAnswer());

        QueryResult apps = engine.queryInstalledAppsSince(5_000L);
        assertEquals(Status.VERIFIED, apps.status());
        assertEquals(2, apps.data().getInt("count"));
        assertEquals("Installed apps (2): Maps, Notes.", apps.plainAnswer());
        assertEquals(0, apps.rung7Steps());
        assertEquals(0, apps.cloudImages());
        assertTrue(audit.stream().anyMatch(m -> "query.verified".equals(m.get("event"))
                && Integer.valueOf(0).equals(m.get("rung7_steps"))
                && Integer.valueOf(0).equals(m.get("cloud_images"))));

        Supplier<UiAgentBridge.ThermalReading> thermal = () -> AndroidThermalReader.mapReading(
                0.85f, PowerManager.THERMAL_STATUS_MODERATE);
        UiAgentBridge.ThermalReading reading = thermal.get();
        assertEquals(new UiAgentBridge.ThermalReading(0.85f, ThermalGuard.Status.MODERATE), reading);
    }
}
