package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.ui.UiAgentBridge;
import com.vos.actuator.worklog.ThermalGuard;
import org.junit.Test;

/**
 * Verifies pure-JVM last-mile wiring helpers on {@link ActuatorApp}.
 */
public final class ActuatorLastMileWiringTest {

    @Test
    public void nullPowerManagerFailsSafeToNanNoneThermalReading() {
        UiAgentBridge.ThermalReading reading = ActuatorApp.readThermalReading(null);
        assertTrue(Float.isNaN(reading.headroom()));
        assertEquals(ThermalGuard.Status.NONE, reading.status());
    }
}
