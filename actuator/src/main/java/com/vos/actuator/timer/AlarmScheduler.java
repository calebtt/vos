package com.vos.actuator.timer;

/**
 * The seam to Android's {@code AlarmManager} (row 23, S-37). The Android side arms owner timers and alarms
 * with {@code setAlarmClock} (shown in the status bar, exempt from Doze) and internal and revert entries with
 * {@code setExactAndAllowWhileIdle}, each as a {@code PendingIntent} keyed by the entry id, so arming an id
 * again replaces the earlier alarm. The JVM tests use a fake.
 */
public interface AlarmScheduler {
    /**
     * Arms {@code entry} at {@link TimerEntry#triggerAtWallMs}; arming the same id again replaces it.
     * {@code alarmClock} says to use {@code setAlarmClock} rather than {@code setExactAndAllowWhileIdle}.
     * May throw (for example {@code SecurityException} without the exact-alarm grant); the scheduler
     * refuses the set and audits it.
     */
    void arm(TimerEntry entry, boolean alarmClock);

    /** Disarms {@code id}; a no-op if nothing is armed for it. */
    void disarm(String id);
}
