package com.vos.actuator;

import com.vos.actuator.wake.AssistantRoleGuard;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps track of whether VOS holds the assistant role (decision 45). On Tier S VOS cannot lock the
 * setting, so while the actuator is not the holder (another app, or none) a persistent notice says so
 * and links to the setup screen. Each change of state is audited once; repeated checks are quiet.
 *
 * <p>Each successful read is fed to {@link AssistantRoleGuard} (M1-ROLE-01 #259), which classifies it
 * as NEEDS_SETUP, ACTIVE or LOST_ROLE and carries the one-shot lost-role notice; see
 * {@link #lastObservation()}. The guard's audit event (needs setup, granted, lost, restored) rides on
 * the same {@code role.assistant} line as {@code guard_event}, so one change still writes one line.
 */
final class RoleWatch {
    /** The Android side: the role check and the notice. */
    interface Platform {
        boolean holdsAssistantRole();

        void showNotice();

        void clearNotice();
    }

    /** Where role changes are audited. */
    interface Audit {
        void record(Map<String, Object> line);
    }

    private final Platform platform;
    private final Audit audit;
    private final AssistantRoleGuard guard;
    /** Guard audit lines from the current check, folded into its {@code role.assistant} line. */
    private final List<Map<String, Object>> guardLines = new ArrayList<>();
    private Boolean held; // null until the first check
    private AssistantRoleGuard.RoleObservation lastObservation;

    RoleWatch(Platform platform, Audit audit) {
        this.platform = platform;
        this.audit = audit;
        this.guard = new AssistantRoleGuard(guardLines::add);
    }

    /** Reads the role and updates the notice; {@code why} names what prompted the check, for the audit. */
    synchronized boolean check(String why) {
        boolean now;
        try {
            now = platform.holdsAssistantRole();
        } catch (RuntimeException e) {
            return held != null && held; // the role service is unavailable: keep the last state
        }
        guardLines.clear();
        lastObservation = guard.observe(now);
        if (now) {
            platform.clearNotice();
        } else {
            platform.showNotice();
        }
        boolean changed = held == null || held != now;
        if (changed) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("event", "role.assistant");
            l.put("held", now);
            l.put("reason", why);
            l.put("role_state", lastObservation.state().name());
            l.put("lost_count", lastObservation.lostCount());
            if (!guardLines.isEmpty()) {
                l.put("guard_event", guardLines.get(guardLines.size() - 1).get("event"));
            }
            audit.record(l);
        } else {
            for (Map<String, Object> g : guardLines) { // not expected: the guard changes only when held does
                audit.record(g);
            }
        }
        guardLines.clear();
        held = now;
        return now;
    }

    /** The guard's reading of the last successful check, or null before the first one. */
    synchronized AssistantRoleGuard.RoleObservation lastObservation() {
        return lastObservation;
    }

    /** How many times the role has been lost since the actuator started. */
    synchronized int lostCount() {
        return guard.lostCount();
    }
}
