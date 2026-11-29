package com.vos.actuator.undo;

/**
 * The settings {@link UndoJournal} restores, behind a seam so the JVM tests need no Android.
 * An implementation talks to {@code AudioManager}, {@code NotificationManager} and
 * {@code Settings.System}. Nothing in this package imports {@code android.*}.
 *
 * <p>A method throws {@link SecurityException} when the platform refuses the call: a missing
 * permission, or Do Not Disturb refusing a stream or the interruption filter. That is a refusal.
 * A read throws {@link UnobservableException} when the value cannot be observed at all. That is
 * not a refusal: the undo was issued, and the journal reports it UNVERIFIED (P3, oracle over
 * confession) instead of claiming the previous value came back.
 *
 * <p>The journal calls these while it holds its own lock. An implementation must not call back
 * into the journal.
 */
public interface SettingsPlatform {
    /** Throws {@link SecurityException} when the platform refuses (Do Not Disturb, or no permission). */
    void setStreamVolume(int stream, int index);

    /** The stream's current index. Throws {@link UnobservableException} when it cannot be read. */
    int getStreamVolume(int stream);

    /** Throws {@link SecurityException} when notification-policy access refuses the filter. */
    void setInterruptionFilter(int filter);

    /** The current interruption filter. Throws {@link UnobservableException} when it cannot be read. */
    int getInterruptionFilter();

    /** Turns auto-brightness on or off. Throws {@link SecurityException} when the write is refused. */
    void setAutoBrightness(boolean auto);

    /** Whether auto-brightness is on. Throws {@link UnobservableException} when it cannot be read. */
    boolean isAutoBrightness();

    /**
     * Sets the manual brightness level, 0..255 ({@code Settings.System.SCREEN_BRIGHTNESS}).
     * Throws {@link SecurityException} when the write is refused.
     */
    void setBrightness(int level);

    /** The current brightness level. Throws {@link UnobservableException} when it cannot be read. */
    int getBrightness();

    /**
     * The read ran, but the value cannot be observed. Not a {@link SecurityException}: the platform
     * did not refuse, it had nothing to report. The journal treats that undo as UNVERIFIED.
     */
    final class UnobservableException extends RuntimeException {
        public UnobservableException(String detail) {
            super(detail == null ? "readback unavailable" : detail);
        }
    }
}
