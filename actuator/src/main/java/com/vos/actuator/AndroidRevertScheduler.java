package com.vos.actuator;

import android.os.Handler;
import android.os.Looper;
import com.vos.actuator.screen.ScreenControl;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * {@link ScreenControl.RevertScheduler} on the main-thread {@link Handler} (row 23 {@code timer.internal}
 * auto-revert, M2-SCREEN-01). One pending revert per token: scheduling a token again replaces the earlier
 * revert, and cancelling an unknown token is a no-op. Reverts are in-process only, so a process death drops
 * them along with the keep-awake / boost they would undo.
 *
 * <p>The {@link Poster} seam keeps the bookkeeping pure-JVM testable.
 */
final class AndroidRevertScheduler implements ScreenControl.RevertScheduler {
    /** The two {@link Handler} calls this class needs. */
    interface Poster {
        void postDelayed(Runnable r, long delayMs);

        void removeCallbacks(Runnable r);
    }

    private final Poster poster;
    private final Map<String, Runnable> pending = new HashMap<>();

    AndroidRevertScheduler(Poster poster) {
        this.poster = Objects.requireNonNull(poster, "poster");
    }

    /** Posts reverts on the main looper. */
    static AndroidRevertScheduler onMainLooper() {
        Handler main = new Handler(Looper.getMainLooper());
        return new AndroidRevertScheduler(new Poster() {
            @Override
            public void postDelayed(Runnable r, long delayMs) {
                main.postDelayed(r, delayMs);
            }

            @Override
            public void removeCallbacks(Runnable r) {
                main.removeCallbacks(r);
            }
        });
    }

    /** Negative delays run as soon as possible; a {@code Handler} would treat them the same way. */
    static long clampDelay(long delayMs) {
        return Math.max(0L, delayMs);
    }

    @Override
    public void scheduleRevert(String token, long delayMs, Runnable onExpire) {
        if (token == null || onExpire == null) {
            return;
        }
        Runnable[] self = new Runnable[1];
        self[0] = () -> {
            synchronized (pending) {
                // A replaced or cancelled revert that already ran past removeCallbacks does nothing.
                if (pending.get(token) != self[0]) {
                    return;
                }
                pending.remove(token);
            }
            onExpire.run();
        };
        Runnable previous;
        synchronized (pending) {
            previous = pending.put(token, self[0]);
        }
        if (previous != null) {
            poster.removeCallbacks(previous);
        }
        poster.postDelayed(self[0], clampDelay(delayMs));
    }

    @Override
    public void cancelRevert(String token) {
        if (token == null) {
            return;
        }
        Runnable previous;
        synchronized (pending) {
            previous = pending.remove(token);
        }
        if (previous != null) {
            poster.removeCallbacks(previous);
        }
    }

    /** How many reverts are waiting (tests and diagnostics). */
    int pendingCount() {
        synchronized (pending) {
            return pending.size();
        }
    }
}
