package com.vos.actuator.wake;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Tier S {@code ROLE_ASSISTANT} lifecycle monitor (M1-ROLE-01 #259, decision 45).
 *
 * <p>Feed it each poll of whether VOS holds the role. It tracks held, lost, and restored:
 * <ul>
 *   <li>Never held yet: {@link RoleState#NEEDS_SETUP} with {@link #SETUP_PROMPT} on every poll.
 *       {@value #AUDIT_NEEDS_SETUP} is audited once.</li>
 *   <li>Held, then not held: {@link RoleState#LOST_ROLE}. Only the transition poll carries
 *       {@link #LOST_NOTICE}, increments {@link #lostCount()}, and audits {@value #AUDIT_LOST}.
 *       Later polls while still lost return {@code LOST_ROLE} with no notice and no audit.</li>
 *   <li>Lost, then held: {@link RoleState#ACTIVE} and {@value #AUDIT_RESTORED}.</li>
 *   <li>First grant after setup: {@link RoleState#ACTIVE} and {@value #AUDIT_GRANTED}.</li>
 * </ul>
 * Thread-safe.
 */
public final class AssistantRoleGuard {
    public static final String SETUP_PROMPT =
            "Set VOS as your default digital assistant to enable hardware and wake-word summon.";
    public static final String LOST_NOTICE =
            "VOS is no longer the default assistant. Hardware button and wake-word summon are paused until you restore it in Settings.";

    public static final String AUDIT_LOST = "role.assistant_lost";
    public static final String AUDIT_RESTORED = "role.assistant_restored";
    public static final String AUDIT_GRANTED = "role.assistant_granted";
    public static final String AUDIT_NEEDS_SETUP = "role.assistant_needs_setup";

    public enum RoleState {
        NEEDS_SETUP,
        ACTIVE,
        LOST_ROLE
    }

    /**
     * @param setupPrompt {@link #SETUP_PROMPT} only for {@link RoleState#NEEDS_SETUP}
     * @param ownerNotice {@link #LOST_NOTICE} only on the poll where the role was lost
     */
    public record RoleObservation(RoleState state, String setupPrompt, String ownerNotice, int lostCount) {
        public RoleObservation {
            Objects.requireNonNull(state, "state");
            if ((state == RoleState.NEEDS_SETUP) != (setupPrompt != null)) {
                throw new IllegalArgumentException("setup prompt belongs to NEEDS_SETUP only");
            }
            if (ownerNotice != null && state != RoleState.LOST_ROLE) {
                throw new IllegalArgumentException("lost notice belongs to LOST_ROLE only");
            }
        }

        /** True only on the poll that should surface the lost-role notice to the owner. */
        public boolean notifyOwner() {
            return ownerNotice != null;
        }

        /** Hardware button and wake-word summon may proceed only while the role is active. */
        public boolean summonAllowed() {
            return state == RoleState.ACTIVE;
        }
    }

    private enum Phase { UNOBSERVED, NEVER_HELD, HELD, LOST }

    private final Consumer<Map<String, Object>> audit;
    private Phase phase = Phase.UNOBSERVED;
    private int lostCount;

    public AssistantRoleGuard(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public synchronized RoleObservation observe(boolean held) {
        switch (phase) {
            case UNOBSERVED:
                if (held) {
                    phase = Phase.HELD;
                    return active();
                }
                phase = Phase.NEVER_HELD;
                record(AUDIT_NEEDS_SETUP);
                return needsSetup();
            case NEVER_HELD:
                if (held) {
                    phase = Phase.HELD;
                    record(AUDIT_GRANTED);
                    return active();
                }
                return needsSetup();
            case HELD:
                if (held) {
                    return active();
                }
                phase = Phase.LOST;
                lostCount++;
                record(AUDIT_LOST);
                return new RoleObservation(RoleState.LOST_ROLE, null, LOST_NOTICE, lostCount);
            case LOST:
            default:
                if (held) {
                    phase = Phase.HELD;
                    record(AUDIT_RESTORED);
                    return active();
                }
                return new RoleObservation(RoleState.LOST_ROLE, null, null, lostCount);
        }
    }

    public synchronized int lostCount() {
        return lostCount;
    }

    private RoleObservation active() {
        return new RoleObservation(RoleState.ACTIVE, null, null, lostCount);
    }

    private RoleObservation needsSetup() {
        return new RoleObservation(RoleState.NEEDS_SETUP, SETUP_PROMPT, null, lostCount);
    }

    private void record(String event) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.put("role", "ROLE_ASSISTANT");
        line.put("lost_count", lostCount);
        audit.accept(Collections.unmodifiableMap(line));
    }
}
