package com.vos.session.transparency;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * One documented egress route for the per-vendor data-flow page (M6-DATA-01 #222, refs #7): which
 * allowlisted host receives data, for which task classes, what is sent, and the local-only
 * alternative the owner can choose instead.
 */
public record DataFlowRoute(
        String host,
        List<String> taskClasses,
        String dataSentSummary,
        String localOnlyAlternative) {
    public DataFlowRoute {
        host = normalizeHost(host);
        if (host == null) {
            throw new IllegalArgumentException("host must be a non-blank exact hostname (no wildcards)");
        }
        Objects.requireNonNull(taskClasses, "taskClasses");
        List<String> classes = new ArrayList<>();
        for (String c : taskClasses) {
            if (c == null || c.isBlank()) {
                throw new IllegalArgumentException("taskClasses must not contain blank entries");
            }
            classes.add(c.trim());
        }
        if (classes.isEmpty()) {
            throw new IllegalArgumentException("taskClasses must not be empty");
        }
        Collections.sort(classes);
        taskClasses = List.copyOf(classes);
        dataSentSummary = requireNonBlank(dataSentSummary, "dataSentSummary");
        localOnlyAlternative = requireNonBlank(localOnlyAlternative, "localOnlyAlternative");
    }

    /** Same normalization as {@code EgressAllowlist}: trim, lowercase, strip trailing dot, no wildcards. */
    static String normalizeHost(String host) {
        if (host == null) {
            return null;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h.isEmpty() || h.contains("*") ? null : h;
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim();
    }
}
