package com.vos.actuator.undo;

/**
 * One reversible settings change (M2-UNDO-01, #155). The caller reads the previous value
 * <em>before</em> mutating the device, applies the change, then gives both ends to
 * {@link UndoJournal#record}. Undo restores the previous value and trusts the platform's
 * readback, not this record of what was applied.
 *
 * <p>Three kinds, and no others:
 * <ul>
 *   <li>{@link Kind#VOLUME}: an audio stream, the index before the change, and the index applied.
 *   <li>{@link Kind#DND}: the interruption filter before the change, and the filter applied.
 *       The ints are the platform's ({@code NotificationManager.INTERRUPTION_FILTER_*}:
 *       all 1, priority 2, none 3, alarms 4); this class does not import Android.
 *   <li>{@link Kind#BRIGHTNESS}: auto-brightness and the 0..255 level, before and after.
 *       0..255 is {@code Settings.System.SCREEN_BRIGHTNESS}.
 * </ul>
 * Reading a field that belongs to another kind throws. That is a caller bug, not a failed undo.
 */
public final class ReversibleSetting {
    public enum Kind { VOLUME, DND, BRIGHTNESS }

    /** Inclusive range of a brightness level. */
    public static final int BRIGHTNESS_MIN = 0;
    /** Inclusive range of a brightness level. */
    public static final int BRIGHTNESS_MAX = 255;

    private final Kind kind;
    private final int stream;
    private final int previousIndex;
    private final int appliedIndex;
    private final int previousFilter;
    private final int appliedFilter;
    private final boolean previousAuto;
    private final int previousLevel;
    private final boolean appliedAuto;
    private final int appliedLevel;

    private ReversibleSetting(Kind kind, int stream, int previousIndex, int appliedIndex, int previousFilter,
            int appliedFilter, boolean previousAuto, int previousLevel, boolean appliedAuto, int appliedLevel) {
        this.kind = kind;
        this.stream = stream;
        this.previousIndex = previousIndex;
        this.appliedIndex = appliedIndex;
        this.previousFilter = previousFilter;
        this.appliedFilter = appliedFilter;
        this.previousAuto = previousAuto;
        this.previousLevel = previousLevel;
        this.appliedAuto = appliedAuto;
        this.appliedLevel = appliedLevel;
    }

    /** A volume change. {@code stream} is an {@code AudioManager} stream constant. Indexes are {@code >= 0}. */
    public static ReversibleSetting volume(int stream, int previousIndex, int appliedIndex) {
        if (stream < 0) {
            throw new IllegalArgumentException("stream must be >= 0");
        }
        if (previousIndex < 0 || appliedIndex < 0) {
            throw new IllegalArgumentException("volume index must be >= 0");
        }
        return new ReversibleSetting(Kind.VOLUME, stream, previousIndex, appliedIndex, 0, 0, false, 0, false, 0);
    }

    /** A Do Not Disturb interruption-filter change. The ints are the platform's filter constants. */
    public static ReversibleSetting dnd(int previousFilter, int appliedFilter) {
        return new ReversibleSetting(Kind.DND, 0, 0, 0, previousFilter, appliedFilter, false, 0, false, 0);
    }

    /**
     * A brightness change. Both levels are 0..255. {@code previousAuto} and {@code appliedAuto} are
     * the screen's auto-brightness mode before and after the change.
     */
    public static ReversibleSetting brightness(boolean previousAuto, int previousLevel, boolean appliedAuto,
            int appliedLevel) {
        checkLevel(previousLevel);
        checkLevel(appliedLevel);
        return new ReversibleSetting(Kind.BRIGHTNESS, 0, 0, 0, 0, 0, previousAuto, previousLevel, appliedAuto,
                appliedLevel);
    }

    public Kind kind() {
        return kind;
    }

    public int stream() {
        require(Kind.VOLUME);
        return stream;
    }

    public int previousIndex() {
        require(Kind.VOLUME);
        return previousIndex;
    }

    public int appliedIndex() {
        require(Kind.VOLUME);
        return appliedIndex;
    }

    public int previousFilter() {
        require(Kind.DND);
        return previousFilter;
    }

    public int appliedFilter() {
        require(Kind.DND);
        return appliedFilter;
    }

    public boolean previousAuto() {
        require(Kind.BRIGHTNESS);
        return previousAuto;
    }

    public int previousLevel() {
        require(Kind.BRIGHTNESS);
        return previousLevel;
    }

    public boolean appliedAuto() {
        require(Kind.BRIGHTNESS);
        return appliedAuto;
    }

    public int appliedLevel() {
        require(Kind.BRIGHTNESS);
        return appliedLevel;
    }

    private void require(Kind expected) {
        if (kind != expected) {
            throw new IllegalStateException(kind + " has no " + expected + " fields");
        }
    }

    private static void checkLevel(int level) {
        if (level < BRIGHTNESS_MIN || level > BRIGHTNESS_MAX) {
            throw new IllegalArgumentException("brightness level must be 0..255");
        }
    }

    @Override
    public String toString() {
        switch (kind) {
            case VOLUME:
                return "VOLUME stream " + stream + " " + previousIndex + " -> " + appliedIndex;
            case DND:
                return "DND " + previousFilter + " -> " + appliedFilter;
            default:
                return "BRIGHTNESS auto " + previousAuto + " level " + previousLevel
                        + " -> auto " + appliedAuto + " level " + appliedLevel;
        }
    }
}
