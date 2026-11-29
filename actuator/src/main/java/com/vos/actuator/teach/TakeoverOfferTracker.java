package com.vos.actuator.teach;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Decides when VOS may offer "Want me to learn that?" after the owner manually takes over and
 * finishes a task (M3-TEACH-01 (c), decision 44, #251, #252).
 *
 * <p>Anti-nag rules, all enforced by {@link #shouldOfferOnce}:
 * <ul>
 *   <li><b>Verified only.</b> Never offer unless the task's done condition was verified (an unverified
 *       takeover would teach a flow that may not work; decision 24).</li>
 *   <li><b>Once per task.</b> A given {@code taskId} is offered at most once (bounded memory of the
 *       last {@link #MAX_REMEMBERED_TASKS} task ids).</li>
 *   <li><b>Rate limit.</b> At most one offer per {@code minOfferIntervalMs}, across all tasks.</li>
 *   <li><b>Decline cooldown.</b> After the owner declines, no offer for {@code declineCooldownMs}.
 *       After {@link #MAX_CONSECUTIVE_DECLINES} consecutive declines, offers stop entirely until the
 *       owner accepts one or explicitly re-enables them ({@link #reset}).</li>
 * </ul>
 * Thread-safe.
 */
public final class TakeoverOfferTracker {
    public static final long DEFAULT_MIN_OFFER_INTERVAL_MS = 10 * 60 * 1000L;
    public static final long DEFAULT_DECLINE_COOLDOWN_MS = 24 * 60 * 60 * 1000L;
    public static final int MAX_CONSECUTIVE_DECLINES = 3;
    public static final int MAX_REMEMBERED_TASKS = 256;

    private final LongSupplier clockMs;
    private final long minOfferIntervalMs;
    private final long declineCooldownMs;
    private final Set<String> offeredTaskIds = new LinkedHashSet<>();
    private long lastOfferAtMs = Long.MIN_VALUE;
    private long lastDeclineAtMs = Long.MIN_VALUE;
    private int consecutiveDeclines;

    /** Production tracker on the wall clock with default intervals. */
    public TakeoverOfferTracker() {
        this(System::currentTimeMillis, DEFAULT_MIN_OFFER_INTERVAL_MS, DEFAULT_DECLINE_COOLDOWN_MS);
    }

    public TakeoverOfferTracker(LongSupplier clockMs, long minOfferIntervalMs, long declineCooldownMs) {
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        if (minOfferIntervalMs < 0 || declineCooldownMs < 0) {
            throw new IllegalArgumentException("intervals must be >= 0");
        }
        this.minOfferIntervalMs = minOfferIntervalMs;
        this.declineCooldownMs = declineCooldownMs;
    }

    /**
     * Returns {@code true} exactly when VOS should offer to learn the just-finished takeover task now;
     * a {@code true} result records the offer (so the same task is never offered again).
     */
    public synchronized boolean shouldOfferOnce(String taskId, boolean doneConditionVerified) {
        if (!doneConditionVerified || taskId == null || taskId.isBlank()) {
            return false;
        }
        String id = taskId.trim();
        if (offeredTaskIds.contains(id) || consecutiveDeclines >= MAX_CONSECUTIVE_DECLINES) {
            return false;
        }
        long now = clockMs.getAsLong();
        if (lastOfferAtMs != Long.MIN_VALUE && now - lastOfferAtMs < minOfferIntervalMs) {
            return false;
        }
        if (lastDeclineAtMs != Long.MIN_VALUE && now - lastDeclineAtMs < declineCooldownMs) {
            return false;
        }
        offeredTaskIds.add(id);
        if (offeredTaskIds.size() > MAX_REMEMBERED_TASKS) {
            Iterator<String> oldest = offeredTaskIds.iterator();
            oldest.next();
            oldest.remove();
        }
        lastOfferAtMs = now;
        return true;
    }

    /** The owner said no to an offer: start the decline cooldown. */
    public synchronized void recordDeclined() {
        lastDeclineAtMs = clockMs.getAsLong();
        consecutiveDeclines++;
    }

    /** The owner accepted an offer: clear the decline streak and cooldown. */
    public synchronized void recordAccepted() {
        consecutiveDeclines = 0;
        lastDeclineAtMs = Long.MIN_VALUE;
    }

    /** True once the owner has declined so often that offers are suppressed until {@link #reset}. */
    public synchronized boolean isSuppressed() {
        return consecutiveDeclines >= MAX_CONSECUTIVE_DECLINES;
    }

    /** Owner explicitly re-enables offers: clears declines and the rate limit (offered tasks stay offered). */
    public synchronized void reset() {
        consecutiveDeclines = 0;
        lastDeclineAtMs = Long.MIN_VALUE;
        lastOfferAtMs = Long.MIN_VALUE;
    }
}
