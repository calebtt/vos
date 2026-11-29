package com.vos.session.transparency;

import com.vos.session.EgressAllowlist;
import com.vos.session.privacy.VendorRetentionCatalog;
import com.vos.session.privacy.VendorRetentionCatalog.VendorRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Per-vendor data-flow page generator (M6-DATA-01 #222, refs #7, §5.8).
 *
 * <p>Joins the egress allowlist, the {@link VendorRetentionCatalog}, and the documented
 * {@link DataFlowRoute}s into one owner-facing page. {@link #verify()} enforces 100% coverage:
 * every allowlisted host must have a vendor record AND a route; any undocumented host fails
 * verification, so CI or Settings can never ship an undocumented egress host. Routes for hosts
 * that are not allowlisted are reported as orphans.
 *
 * <p>Output is deterministic: vendors are ordered by host, task classes alphabetically.
 */
public final class DataFlowPageGenerator {

    /** Outcome of the coverage check. {@code ok} iff there are no undocumented hosts and no orphans. */
    public record VerificationResult(
            boolean ok,
            List<String> undocumentedHosts,
            List<String> orphanRoutes,
            List<String> hostsMissingVendorRecord,
            List<String> hostsMissingRoute) {
        public VerificationResult {
            undocumentedHosts = List.copyOf(undocumentedHosts);
            orphanRoutes = List.copyOf(orphanRoutes);
            hostsMissingVendorRecord = List.copyOf(hostsMissingVendorRecord);
            hostsMissingRoute = List.copyOf(hostsMissingRoute);
        }
    }

    /** Thrown by the render methods when the page would document an incomplete egress set. */
    public static final class UndocumentedEgressException extends IllegalStateException {
        public final VerificationResult result;

        UndocumentedEgressException(VerificationResult result) {
            super("undocumented egress hosts " + result.undocumentedHosts()
                    + ", orphan routes " + result.orphanRoutes());
            this.result = result;
        }
    }

    private final TreeSet<String> allowlistedHosts;
    private final VendorRetentionCatalog catalog;
    private final TreeMap<String, DataFlowRoute> routesByHost;

    /**
     * @param allowlistedHosts the exact hosts configured in the session {@link EgressAllowlist}
     */
    public DataFlowPageGenerator(
            Set<String> allowlistedHosts, VendorRetentionCatalog catalog, List<DataFlowRoute> routes) {
        Objects.requireNonNull(allowlistedHosts, "allowlistedHosts");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(routes, "routes");
        this.allowlistedHosts = new TreeSet<>();
        for (String h : allowlistedHosts) {
            String n = DataFlowRoute.normalizeHost(h);
            if (n != null) {
                this.allowlistedHosts.add(n);
            }
        }
        this.routesByHost = new TreeMap<>();
        List<String> dups = new ArrayList<>();
        for (DataFlowRoute r : routes) {
            Objects.requireNonNull(r, "route");
            if (routesByHost.putIfAbsent(r.host(), r) != null) {
                dups.add(r.host());
            }
        }
        if (!dups.isEmpty()) {
            throw new IllegalArgumentException("duplicate data-flow routes for hosts " + dups);
        }
    }

    /**
     * Builds a generator directly from the live {@link EgressAllowlist} without trusting a
     * separately passed host list, guaranteeing 100% coverage of every actually allowlisted host.
     */
    public static DataFlowPageGenerator fromAllowlist(
            EgressAllowlist allowlist,
            VendorRetentionCatalog catalog,
            List<DataFlowRoute> routes) {
        Objects.requireNonNull(allowlist, "allowlist");
        return new DataFlowPageGenerator(allowlist.hosts(), catalog, routes);
    }

    /**
     * Builds a generator from the live {@link EgressAllowlist} filtered against {@code configuredHosts}.
     */
    public static DataFlowPageGenerator fromAllowlist(
            EgressAllowlist allowlist,
            Set<String> configuredHosts,
            VendorRetentionCatalog catalog,
            List<DataFlowRoute> routes) {
        Objects.requireNonNull(allowlist, "allowlist");
        Objects.requireNonNull(configuredHosts, "configuredHosts");
        Set<String> admitted = new TreeSet<>();
        for (String h : configuredHosts) {
            if (allowlist.isAllowed(h)) {
                admitted.add(DataFlowRoute.normalizeHost(h));
            }
        }
        return new DataFlowPageGenerator(admitted, catalog, routes);
    }

    /** Checks 100% coverage of the allowlist by vendor records and routes. */
    public VerificationResult verify() {
        List<String> undocumented = new ArrayList<>();
        List<String> missingVendor = new ArrayList<>();
        List<String> missingRoute = new ArrayList<>();
        for (String host : allowlistedHosts) {
            boolean hasVendor = catalog.forHost(host) != null;
            boolean hasRoute = routesByHost.containsKey(host);
            if (!hasVendor) {
                missingVendor.add(host);
            }
            if (!hasRoute) {
                missingRoute.add(host);
            }
            if (!hasVendor || !hasRoute) {
                undocumented.add(host);
            }
        }
        TreeSet<String> orphans = new TreeSet<>();
        for (String host : routesByHost.keySet()) {
            if (!allowlistedHosts.contains(host)) {
                orphans.add(host);
            }
        }
        boolean ok = undocumented.isEmpty() && orphans.isEmpty();
        return new VerificationResult(ok, undocumented, new ArrayList<>(orphans), missingVendor, missingRoute);
    }

    /** Renders the owner-facing Markdown page. Throws if {@link #verify()} fails. */
    public String generateMarkdown() {
        requireVerified();
        StringBuilder sb = new StringBuilder();
        sb.append("# Where your data goes\n\n");
        sb.append("VOS only sends data to the hosts below. Every host on the egress allowlist is listed; ")
                .append("anything not listed here is blocked.\n\n");
        sb.append("Allowlisted hosts: ").append(allowlistedHosts.size()).append("\n");
        for (String host : allowlistedHosts) {
            VendorRecord v = catalog.forHost(host);
            DataFlowRoute r = routesByHost.get(host);
            sb.append("\n## ").append(md(v.displayName())).append(" (`").append(host).append("`)\n\n");
            sb.append("- Vendor ID: ").append(md(v.vendorId())).append('\n');
            sb.append("- Task classes: ").append(md(String.join(", ", r.taskClasses()))).append('\n');
            sb.append("- Data sent: ").append(md(r.dataSentSummary())).append('\n');
            sb.append("- Local-only alternative: ").append(md(r.localOnlyAlternative())).append('\n');
            sb.append("- Retention: ").append(md(v.retentionPolicy())).append('\n');
            sb.append("- Training use: ").append(md(v.trainingUsePolicy())).append('\n');
            sb.append("- Zero data retention: ").append(v.zdrStatus().name())
                    .append(" (header `").append(v.zdrHeaderName()).append(": ")
                    .append(v.zdrHeaderValue().isEmpty() ? "not sent" : v.zdrHeaderValue())
                    .append("`)\n");
            sb.append("- Policy source date: ").append(md(v.sourceDate())).append('\n');
        }
        return sb.toString();
    }

    /** Renders the structured JSON form (stable key order). Throws if {@link #verify()} fails. */
    public String generateJson() {
        requireVerified();
        StringBuilder sb = new StringBuilder();
        sb.append("{\"schema\":\"vos.dataflow.v1\",\"vendors\":[");
        boolean first = true;
        for (String host : allowlistedHosts) {
            VendorRecord v = catalog.forHost(host);
            DataFlowRoute r = routesByHost.get(host);
            if (!first) {
                sb.append(',');
            }
            first = false;
            Map<String, Object> o = new java.util.LinkedHashMap<>();
            o.put("host", host);
            o.put("vendor_id", v.vendorId());
            o.put("display_name", v.displayName());
            o.put("task_classes", r.taskClasses());
            o.put("data_sent", r.dataSentSummary());
            o.put("local_only_alternative", r.localOnlyAlternative());
            o.put("retention_policy", v.retentionPolicy());
            o.put("training_use_policy", v.trainingUsePolicy());
            o.put("zdr_status", v.zdrStatus().name());
            o.put("zdr_header_name", v.zdrHeaderName());
            o.put("zdr_header_value", v.zdrHeaderValue());
            o.put("source_date", v.sourceDate());
            writeObject(sb, o);
        }
        sb.append("]}");
        return sb.toString();
    }

    /** Sorted, normalized allowlisted hosts covered by this page. */
    public List<String> hosts() {
        return Collections.unmodifiableList(new ArrayList<>(allowlistedHosts));
    }

    private void requireVerified() {
        VerificationResult result = verify();
        if (!result.ok()) {
            throw new UndocumentedEgressException(result);
        }
    }

    private static String md(String s) {
        // Keep owner text literal: neutralize newlines so one field cannot inject headings.
        return s.replace('\r', ' ').replace('\n', ' ');
    }

    private static void writeObject(StringBuilder sb, Map<String, Object> o) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, Object> e : o.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            writeString(sb, e.getKey());
            sb.append(':');
            Object val = e.getValue();
            if (val instanceof List<?> list) {
                sb.append('[');
                for (int i = 0; i < list.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    writeString(sb, String.valueOf(list.get(i)));
                }
                sb.append(']');
            } else {
                writeString(sb, String.valueOf(val));
            }
        }
        sb.append('}');
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
