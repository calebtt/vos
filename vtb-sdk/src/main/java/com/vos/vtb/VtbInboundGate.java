package com.vos.vtb;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Decides what happens to a goal a provider hands to the OS agent (TARGET-PLAN §3.4 app → OS,
 * M5-VTB-05 #211, M5-VTB-06 #212). Checks run in this order, and each decision is audited as
 * {@link VtbAudit#INBOUND}:
 *
 * <ol>
 *   <li>The caller must be a registered provider ({@link Status#UNKNOWN_PROVIDER}). Callers
 *       authenticate with {@link VtbBinderAuth} before reaching this gate.</li>
 *   <li>Owner revocation, "stop letting X ask": {@link Status#BLOCKED_BY_OWNER} until the owner
 *       unblocks it. Blocked requests do not use the rate budget.</li>
 *   <li>Sliding-window rate limit per provider: more than {@code maxRequestsPerWindow} accepted
 *       requests within {@code windowMs} gives {@link Status#RATE_LIMITED}. Refused requests are
 *       not counted, so a flood does not extend its own lockout.</li>
 *   <li>Effect class after {@link VtbEffectFloor}: READ and REVERSIBLE are {@link
 *       Status#ALLOWED}; IRREVERSIBLE and CATASTROPHIC are never auto-run and come back
 *       {@link Status#DEFERRED} for an owner turn and the trusted path.</li>
 * </ol>
 *
 * The blocked set is held in memory; the actuator persists {@link #blockedProviders()} and
 * passes it back to the constructor on start. Thread-safe.
 */
public final class VtbInboundGate {
    /** Decision for one inbound goal. */
    public enum Status {
        ALLOWED,
        DEFERRED,
        RATE_LIMITED,
        BLOCKED_BY_OWNER,
        UNKNOWN_PROVIDER
    }

    /** Decision plus the effect class it was judged at (null when not judged). */
    public static final class Decision {
        private final Status status;
        private final VtbEffectClass effectiveClass;

        Decision(Status status, VtbEffectClass effectiveClass) {
            this.status = status;
            this.effectiveClass = effectiveClass;
        }

        public Status status() {
            return status;
        }

        public VtbEffectClass effectiveClass() {
            return effectiveClass;
        }
    }

    private final VtbRegistry registry;
    private final VtbClock clock;
    private final int maxRequestsPerWindow;
    private final long windowMs;
    private final VtbAudit audit;
    private final VtbEffectFloor floor;
    private final Set<String> blocked = new TreeSet<>();
    private final Map<String, Deque<Long>> recent = new HashMap<>();

    public VtbInboundGate(VtbRegistry registry, VtbClock clock, int maxRequestsPerWindow,
            long windowMs, Collection<String> initiallyBlocked, VtbAudit audit) {
        if (maxRequestsPerWindow < 1 || windowMs < 1) {
            throw new IllegalArgumentException("rate limit must be positive");
        }
        this.registry = Objects.requireNonNull(registry, "registry");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxRequestsPerWindow = maxRequestsPerWindow;
        this.windowMs = windowMs;
        this.audit = Objects.requireNonNull(audit, "audit");
        this.floor = new VtbEffectFloor(audit);
        if (initiallyBlocked != null) {
            for (String p : initiallyBlocked) {
                if (p != null) {
                    blocked.add(p);
                }
            }
        }
    }

    public VtbInboundGate(VtbRegistry registry, VtbClock clock, int maxRequestsPerWindow,
            long windowMs, VtbAudit audit) {
        this(registry, clock, maxRequestsPerWindow, windowMs, null, audit);
    }

    /**
     * Judges an inbound goal.
     *
     * @param providerPackage authenticated caller package
     * @param goalTool the tool or category the goal amounts to ({@code notes.search},
     *     {@code messages.send}); the OS floor is applied to it
     * @param declaredClass the provider's own claim; may be null (treated as the floor)
     */
    public synchronized Decision submit(String providerPackage, String goalTool,
            VtbEffectClass declaredClass) {
        if (!registry.isRegistered(providerPackage)) {
            return decide(providerPackage, goalTool, Status.UNKNOWN_PROVIDER, null);
        }
        if (blocked.contains(providerPackage)) {
            return decide(providerPackage, goalTool, Status.BLOCKED_BY_OWNER, null);
        }
        long now = clock.nowMs();
        Deque<Long> times = recent.computeIfAbsent(providerPackage, k -> new ArrayDeque<>());
        while (!times.isEmpty() && times.peekFirst() <= now - windowMs) {
            times.pollFirst();
        }
        if (times.size() >= maxRequestsPerWindow) {
            return decide(providerPackage, goalTool, Status.RATE_LIMITED, null);
        }
        times.addLast(now);
        VtbEffectClass effective = floor.effectiveClass(providerPackage, goalTool, declaredClass);
        Status s = effective.requiresConfirmation() ? Status.DEFERRED : Status.ALLOWED;
        return decide(providerPackage, goalTool, s, effective);
    }

    /** Owner said "stop letting X ask". Returns false if it was already blocked. */
    public synchronized boolean blockProvider(String packageName) {
        Objects.requireNonNull(packageName, "packageName");
        boolean changed = blocked.add(packageName);
        recent.remove(packageName);
        audit.record(VtbAudit.INBOUND_BLOCK_CHANGED, VtbAudit.fields(
                "provider", packageName, "blocked", "true", "changed", Boolean.toString(changed),
                "by", "owner"));
        return changed;
    }

    /** Owner lifts a block. Returns false if it was not blocked. */
    public synchronized boolean unblockProvider(String packageName) {
        Objects.requireNonNull(packageName, "packageName");
        boolean changed = blocked.remove(packageName);
        audit.record(VtbAudit.INBOUND_BLOCK_CHANGED, VtbAudit.fields(
                "provider", packageName, "blocked", "false", "changed", Boolean.toString(changed),
                "by", "owner"));
        return changed;
    }

    public synchronized boolean isBlocked(String packageName) {
        return blocked.contains(packageName);
    }

    /** Snapshot for persistence. */
    public synchronized Set<String> blockedProviders() {
        return Collections.unmodifiableSet(new TreeSet<>(blocked));
    }

    private Decision decide(String pkg, String goalTool, Status s, VtbEffectClass effective) {
        audit.record(VtbAudit.INBOUND, VtbAudit.fields(
                "provider", pkg, "goal", goalTool, "status", s.name(),
                "effective", effective == null ? "" : effective.wireName()));
        return new Decision(s, effective);
    }
}
