package com.vos.actuator;

import android.content.Context;
import android.os.PowerManager;
import com.vos.actuator.ui.UiAgentBridge;
import com.vos.actuator.worklog.ThermalGuard;
import java.util.function.Supplier;

/**
 * Reads {@code PowerManager.getThermalHeadroom(30)} and {@code getCurrentThermalStatus()} into
 * the {@link UiAgentBridge.ThermalReading} {@link ThermalGuard} consumes (M3-THERM-01 #100).
 * No extra permission. A missing or failing {@link PowerManager} is an unknown headroom and
 * {@link ThermalGuard.Status#NONE}, which the guard decides by status alone.
 */
final class AndroidThermalReader implements Supplier<UiAgentBridge.ThermalReading> {
    private final Context context;

    AndroidThermalReader(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public UiAgentBridge.ThermalReading get() {
        try {
            PowerManager power = context.getSystemService(PowerManager.class);
            if (power == null) {
                return unavailable();
            }
            return mapReading(power.getThermalHeadroom(30), power.getCurrentThermalStatus());
        } catch (RuntimeException e) {
            return unavailable();
        }
    }

    /**
     * A negative or non-finite headroom ({@code NaN}, or {@code < 0} when the device cannot
     * forecast) becomes {@link Float#NaN}. {@code platformThermalStatus} is a
     * {@code PowerManager.THERMAL_STATUS_*} code.
     */
    static UiAgentBridge.ThermalReading mapReading(float rawHeadroom, int platformThermalStatus) {
        float headroom = rawHeadroom < 0f || !Float.isFinite(rawHeadroom) ? Float.NaN : rawHeadroom;
        return new UiAgentBridge.ThermalReading(
                headroom, ThermalGuard.Status.fromPlatform(platformThermalStatus));
    }

    private static UiAgentBridge.ThermalReading unavailable() {
        return new UiAgentBridge.ThermalReading(Float.NaN, ThermalGuard.Status.NONE);
    }
}
