package com.vos.actuator.ui;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pre-observation {@code task_scope} written by the Conductor/Planner from trusted inputs only
 * before any untrusted screen content is released (decision 32, §3.5.1, M3-INJ-02/03).
 *
 * <p>Never widened silently mid-task: if a needed package or data flow is outside scope, the
 * actuator vetoes with {@code scope_violation} / {@code taint_flow} and the task stops with
 * {@code NEEDS_USER}.
 */
public final class TaskScope {
    public record Flow(String fromApp, String toApp) { }

    public final Set<String> apps;
    public final Set<String> effectClasses;
    public final List<Flow> flows;

    public TaskScope(Set<String> apps, Set<String> effectClasses, List<Flow> flows) {
        this.apps = Collections.unmodifiableSet(new LinkedHashSet<>(apps == null ? Set.of() : apps));
        this.effectClasses = Collections.unmodifiableSet(
                new LinkedHashSet<>(effectClasses == null ? Set.of() : effectClasses));
        this.flows = flows == null ? List.of() : List.copyOf(flows);
    }

    public boolean allowsApp(String pkg) {
        return pkg != null && !pkg.isBlank() && apps.contains(pkg);
    }

    /** Whether data released from {@code fromApp} may flow to {@code toApp} (same app always allowed). */
    public boolean allowsFlow(String fromApp, String toApp) {
        if (fromApp == null || toApp == null || fromApp.equals(toApp)) {
            return true;
        }
        for (Flow f : flows) {
            if (fromApp.equals(f.fromApp()) && toApp.equals(f.toApp())) {
                return true;
            }
        }
        return false;
    }
}
