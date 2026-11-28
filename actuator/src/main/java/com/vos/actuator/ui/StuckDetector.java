package com.vos.actuator.ui;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Actuator-side stuck detector (decision 26, §3.7, M3-ESC-01). Counts in the actuator so it never
 * depends on compacted session history. Emits typed signals to the Conductor, which decides whether
 * to replan or escalate (capped at {@link #MAX_ESCALATIONS_PER_TASK}).
 */
public final class StuckDetector {
    public static final int REPEAT_THRESHOLD = 3;
    public static final int UNCHANGED_THRESHOLD = 3;
    public static final int OSCILLATION_WINDOW = 8;
    public static final int OSCILLATION_COUNT = 3;
    public static final int MAX_ESCALATIONS_PER_TASK = 2;

    public enum Signal { NONE, REPEAT_ACTION, UNCHANGED_SCREEN, OSCILLATION }

    private final Deque<String> recentActions = new ArrayDeque<>();
    private String lastActionKey;
    private int consecutiveSameAction;
    private String lastScreenSig;
    private int consecutiveSameScreen;

    /** Records one executed step and returns the highest-priority stuck signal (or {@link Signal#NONE}). */
    public Signal recordStep(String actionKey, String afterScreenSig) {
        if (actionKey != null && actionKey.equals(lastActionKey)) {
            consecutiveSameAction++;
        } else {
            lastActionKey = actionKey;
            consecutiveSameAction = 1;
        }

        if (afterScreenSig != null && afterScreenSig.equals(lastScreenSig)) {
            consecutiveSameScreen++;
        } else {
            lastScreenSig = afterScreenSig;
            consecutiveSameScreen = 1;
        }

        if (actionKey != null) {
            recentActions.addLast(actionKey);
            while (recentActions.size() > OSCILLATION_WINDOW) {
                recentActions.removeFirst();
            }
        }

        if (consecutiveSameAction >= REPEAT_THRESHOLD) {
            return Signal.REPEAT_ACTION;
        }
        if (consecutiveSameScreen >= UNCHANGED_THRESHOLD) {
            return Signal.UNCHANGED_SCREEN;
        }
        if (actionKey != null) {
            int count = 0;
            for (String a : recentActions) {
                if (actionKey.equals(a)) {
                    count++;
                }
            }
            if (count >= OSCILLATION_COUNT) {
                return Signal.OSCILLATION;
            }
        }
        return Signal.NONE;
    }

    public void reset() {
        recentActions.clear();
        lastActionKey = null;
        consecutiveSameAction = 0;
        lastScreenSig = null;
        consecutiveSameScreen = 0;
    }
}
