package com.vos.vtb;

/** Monotonic time seam (the actuator binds {@code SystemClock.elapsedRealtime}). */
public interface VtbClock {
    /** Milliseconds on a monotonic clock. */
    long nowMs();

    /** JVM monotonic clock. */
    VtbClock SYSTEM = () -> System.nanoTime() / 1_000_000L;
}
