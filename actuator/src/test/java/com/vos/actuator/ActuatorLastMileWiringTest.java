package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.sensors.TypedDataQueryEngine;
import com.vos.actuator.ui.UiAgentBridge;
import com.vos.actuator.worklog.ThermalGuard;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/**
 * Verifies pure-JVM last-mile wiring helpers used by {@link ActuatorApp}.
 */
public final class ActuatorLastMileWiringTest {

    @Test
    public void thermalReaderMapsInvalidHeadroomToNan() {
        UiAgentBridge.ThermalReading reading = AndroidThermalReader.mapReading(-1f, 0);
        assertTrue(Float.isNaN(reading.headroom()));
        assertEquals(ThermalGuard.Status.NONE, reading.status());
    }

    @Test
    public void extendedModulesWireTypedDataQueryEngine() {
        List<Map<String, Object>> audited = new ArrayList<>();
        TypedDataQueryEngine engine = new TypedDataQueryEngine(
                new TypedDataQueryEngine.Platform() {
                    @Override
                    public int countPhotosBetween(long fromWallMs, long toWallMs) {
                        return 0;
                    }

                    @Override
                    public Boolean isBluetoothEnabled() {
                        return Boolean.TRUE;
                    }

                    @Override
                    public TypedDataQueryEngine.StorageStats readInternalStorage() {
                        return new TypedDataQueryEngine.StorageStats(1024L, 2048L);
                    }

                    @Override
                    public List<TypedDataQueryEngine.InstalledApp> listAppsInstalledSince(long sinceWallMs) {
                        return List.of();
                    }
                },
                audited::add);
        M2ToolBridge.ExtendedModules modules = new M2ToolBridge.ExtendedModules(null, engine, null, null);
        assertEquals(engine, modules.queryEngine());
        TypedDataQueryEngine.QueryResult result = modules.queryEngine().queryBluetoothState();
        assertEquals(TypedDataQueryEngine.Status.VERIFIED, result.status());
        assertEquals(1, audited.size());
    }
}
