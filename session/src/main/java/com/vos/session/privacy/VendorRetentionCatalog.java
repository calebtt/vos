package com.vos.session.privacy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Vendor retention record and {@code x-zero-data-retention} upload audit helper (§5.8,
 * M3-PRIV-02 #97).
 *
 * <p>Every configured cloud vendor exposes retention, training use, ZDR status, and a source date
 * for the Settings destinations list. Every cloud upload's audit line carries the observed/sent
 * {@code x-zero-data-retention} header value (or {@code "absent"} if missing).
 */
public final class VendorRetentionCatalog {
    public static final String ZDR_HEADER = "x-zero-data-retention";

    public enum ZdrStatus {
        SUPPORTED_REQUESTED,
        CONTRACTUAL,
        NOT_SUPPORTED,
        UNKNOWN
    }

    /** Immutable retention & ZDR disclosure for one cloud destination in Settings. */
    public record VendorRecord(
            String vendorId,
            String displayName,
            String host,
            String retentionPolicy,
            String trainingUsePolicy,
            ZdrStatus zdrStatus,
            String zdrHeaderName,
            String zdrHeaderValue,
            String sourceDate) {
        public VendorRecord {
            vendorId = requireNonBlank(vendorId, "vendorId");
            displayName = requireNonBlank(displayName, "displayName");
            host = requireNonBlank(host, "host").toLowerCase(Locale.ROOT);
            retentionPolicy = requireNonBlank(retentionPolicy, "retentionPolicy");
            trainingUsePolicy = requireNonBlank(trainingUsePolicy, "trainingUsePolicy");
            zdrStatus = Objects.requireNonNull(zdrStatus, "zdrStatus");
            zdrHeaderName = (zdrHeaderName == null || zdrHeaderName.isBlank()) ? ZDR_HEADER : zdrHeaderName.trim();
            zdrHeaderValue = zdrHeaderValue == null ? "" : zdrHeaderValue.trim();
            sourceDate = requireNonBlank(sourceDate, "sourceDate");
        }
    }

    /** Default VOS vendor catalog matching §5.8 (xAI API). */
    public static final VendorRecord XAI = new VendorRecord(
            "xai",
            "xAI (Grok API)",
            "api.x.ai",
            "Zero Data Retention requested per API call; 30-day abuse/safety log retention only when ZDR is not enabled on account",
            "API traffic not used for model training",
            ZdrStatus.SUPPORTED_REQUESTED,
            ZDR_HEADER,
            "true",
            "2026-10-18");

    private final Map<String, VendorRecord> byHost;
    private final List<VendorRecord> records;

    public VendorRetentionCatalog(List<VendorRecord> records) {
        Objects.requireNonNull(records, "records");
        if (records.isEmpty()) {
            throw new IllegalArgumentException("catalog must contain at least one vendor record");
        }
        Map<String, VendorRecord> map = new LinkedHashMap<>();
        for (VendorRecord r : records) {
            Objects.requireNonNull(r, "record");
            map.put(r.host(), r);
        }
        this.byHost = Collections.unmodifiableMap(map);
        this.records = List.copyOf(records);
    }

    public static VendorRetentionCatalog defaultCatalog() {
        return new VendorRetentionCatalog(List.of(XAI));
    }

    /** All configured destinations for the Settings destinations screen. */
    public List<VendorRecord> destinations() {
        return records;
    }

    /** Looks up a vendor record by hostname (case-insensitive), or {@code null} if unknown. */
    public VendorRecord forHost(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        return byHost.get(host.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Builds the structured upload audit line for one cloud step (§5.8, M3-PRIV-02 #97). Always
     * populates {@code x-zero-data-retention} from response or request headers (case-insensitive),
     * falling back to {@code "absent"} if missing.
     */
    public Map<String, Object> buildUploadAuditFields(
            String host,
            Map<String, String> requestHeaders,
            Map<String, String> responseHeaders,
            String taskId,
            int step,
            int textBytes,
            int imageBytes) {
        String normHost = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        VendorRecord rec = forHost(normHost);

        String respZdr = findHeaderIgnoreCase(responseHeaders, ZDR_HEADER);
        String reqZdr = findHeaderIgnoreCase(requestHeaders, ZDR_HEADER);
        String zdrValue = respZdr != null ? respZdr : (reqZdr != null ? reqZdr : "absent");

        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "egress.cloud_step");
        line.put("vendor", rec != null ? rec.vendorId() : "unknown");
        line.put("host", normHost);
        if (taskId != null && !taskId.isBlank()) {
            line.put("task_id", taskId);
        }
        line.put("step", step);
        line.put("text_bytes", Math.max(0, textBytes));
        line.put("image_bytes", Math.max(0, imageBytes));
        line.put(ZDR_HEADER, zdrValue);
        line.put("zdr_status", rec != null ? rec.zdrStatus().name() : ZdrStatus.UNKNOWN.name());
        if (rec != null) {
            line.put("retention_source_date", rec.sourceDate());
        }
        return line;
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String name) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name) && e.getValue() != null) {
                String v = e.getValue().trim();
                if (!v.isEmpty()) {
                    return v;
                }
            }
        }
        return null;
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim();
    }
}
