package com.vos.actuator.teach;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A finished, sanitized demonstration (M3-TEACH-01, decision 44): the ordered steps, the exact set of
 * packages observed while recording, the demonstrated defaults of non-secret parameter slots, and
 * whether the demonstration overflowed its bounds (in which case it can never be compiled).
 *
 * <p>No raw secret text is ever present: {@link DemonstrationRecorder} replaced it with slot tokens.
 */
public record DemoTrace(
        List<DemoStep> steps,
        Set<String> allowedPackages,
        Map<String, String> slotDefaults,
        boolean overflowed) {

    public DemoTrace {
        steps = List.copyOf(steps);
        allowedPackages = Collections.unmodifiableSet(new LinkedHashSet<>(allowedPackages));
        slotDefaults = Collections.unmodifiableMap(new LinkedHashMap<>(slotDefaults));
    }

    public boolean isEmpty() {
        return steps.isEmpty();
    }

    /** Slots with no stored value: they must be supplied at replay time. */
    public Set<String> runtimeOnlySlots() {
        Set<String> out = new LinkedHashSet<>();
        for (DemoStep s : steps) {
            if (s.requiresRuntimeInput()) {
                out.addAll(s.slotNames());
            }
        }
        return out;
    }
}
