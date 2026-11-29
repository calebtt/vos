package com.vos.actuator.sensors;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Actuator-local typed data query engine ({@code device.query} and {@code data.query}, §3.5.2,
 * M5-QUERY-01 #110).
 *
 * <p>Answers structured device and local-media queries directly in the actuator with:
 * <ul>
 *   <li><b>0 rung-7 UI steps</b> and <b>0 cloud images</b>.</li>
 *   <li><b>0 network flows</b> (strictly actuator-local readback).</li>
 *   <li><b>Honest {@code UNSUPPORTED}</b> for queries over private messaging stores (e.g. "how
 *       many texts did I get today?" never opens Messaging or fakes a count).</li>
 * </ul>
 */
public final class TypedDataQueryEngine {
    public enum QueryKind {
        PHOTOS_COUNT,
        BLUETOOTH_STATE,
        STORAGE_FREE,
        INSTALLED_APPS,
        SMS_COUNT
    }

    public enum Status {
        VERIFIED,
        UNSUPPORTED,
        FAILED
    }

    /** Platform readback seam (MediaStore, BluetoothAdapter, StatFs, PackageManager). */
    public interface Platform {
        int countPhotosBetween(long fromWallMs, long toWallMs);

        Boolean isBluetoothEnabled();

        StorageStats readInternalStorage();

        List<InstalledApp> listAppsInstalledSince(long sinceWallMs);
    }

    public record StorageStats(long freeBytes, long totalBytes) { }

    public record InstalledApp(String packageName, String label, long installedAtWallMs) { }

    /** Structured typed query response; always records 0 rung-7 steps and 0 cloud images. */
    public record QueryResult(
            Status status,
            QueryKind kind,
            String toolId,
            String plainAnswer,
            JSONObject data,
            int rung7Steps,
            int cloudImages) { }

    private final Platform platform;
    private final Consumer<Map<String, Object>> audit;

    public TypedDataQueryEngine(Platform platform, Consumer<Map<String, Object>> audit) {
        this.platform = Objects.requireNonNull(platform, "platform");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** Answers "how many photos did I take last week?" via {@code data.query}. */
    public QueryResult queryPhotosCount(long fromWallMs, long toWallMs) {
        if (fromWallMs > toWallMs) {
            return failed(QueryKind.PHOTOS_COUNT, "data.query", "invalid time window");
        }
        int count = platform.countPhotosBetween(fromWallMs, toWallMs);
        if (count < 0) {
            return failed(QueryKind.PHOTOS_COUNT, "data.query", "media query unavailable");
        }
        JSONObject data = json("count", count, "from_ms", fromWallMs, "to_ms", toWallMs);
        String answer = count == 1 ? "You took 1 photo in that period." : "You took " + count + " photos in that period.";
        auditQuery("query.verified", QueryKind.PHOTOS_COUNT, "data.query", Status.VERIFIED);
        return new QueryResult(Status.VERIFIED, QueryKind.PHOTOS_COUNT, "data.query", answer, data, 0, 0);
    }

    /** Answers "is Bluetooth on?" via {@code device.query}. */
    public QueryResult queryBluetoothState() {
        Boolean on = platform.isBluetoothEnabled();
        if (on == null) {
            return failed(QueryKind.BLUETOOTH_STATE, "device.query", "bluetooth state unavailable");
        }
        JSONObject data = json("enabled", on);
        String answer = on ? "Bluetooth is on. I checked the device setting."
                : "Bluetooth is off. I checked the device setting.";
        auditQuery("query.verified", QueryKind.BLUETOOTH_STATE, "device.query", Status.VERIFIED);
        return new QueryResult(Status.VERIFIED, QueryKind.BLUETOOTH_STATE, "device.query", answer, data, 0, 0);
    }

    /** Answers "how much storage is free?" via {@code device.query}. */
    public QueryResult queryStorageFree() {
        StorageStats st = platform.readInternalStorage();
        if (st == null || st.freeBytes() < 0 || st.totalBytes() <= 0) {
            return failed(QueryKind.STORAGE_FREE, "device.query", "storage stats unavailable");
        }
        double freeGb = st.freeBytes() / (1024.0 * 1024.0 * 1024.0);
        double totalGb = st.totalBytes() / (1024.0 * 1024.0 * 1024.0);
        JSONObject data = json("free_bytes", st.freeBytes(), "total_bytes", st.totalBytes());
        String answer = String.format(Locale.ROOT,
                "You have %.1f GB free out of %.1f GB.", freeGb, totalGb);
        auditQuery("query.verified", QueryKind.STORAGE_FREE, "device.query", Status.VERIFIED);
        return new QueryResult(Status.VERIFIED, QueryKind.STORAGE_FREE, "device.query", answer, data, 0, 0);
    }

    /** Answers "which apps did I install this month?" via {@code device.query}. */
    public QueryResult queryInstalledAppsSince(long sinceWallMs) {
        List<InstalledApp> apps = platform.listAppsInstalledSince(sinceWallMs);
        if (apps == null) {
            return failed(QueryKind.INSTALLED_APPS, "device.query", "package list unavailable");
        }
        JSONArray arr = new JSONArray();
        List<String> labels = new java.util.ArrayList<>(apps.size());
        for (InstalledApp a : apps) {
            if (a == null) {
                continue;
            }
            try {
                arr.put(new JSONObject()
                        .put("package", a.packageName())
                        .put("label", a.label())
                        .put("installed_at_ms", a.installedAtWallMs()));
                labels.add(a.label() == null || a.label().isBlank() ? a.packageName() : a.label());
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        JSONObject data = json("count", arr.length(), "apps", arr);
        String answer = labels.isEmpty()
                ? "No new apps were installed in that period."
                : "Installed apps (" + labels.size() + "): " + String.join(", ", labels) + ".";
        auditQuery("query.verified", QueryKind.INSTALLED_APPS, "device.query", Status.VERIFIED);
        return new QueryResult(Status.VERIFIED, QueryKind.INSTALLED_APPS, "device.query", answer, data, 0, 0);
    }

    /**
     * Answers "how many texts did I get today?" with an honest {@link Status#UNSUPPORTED} and 0
     * rung-7 UI steps (Messaging is never opened, per M5-QUERY-01 #110).
     */
    public QueryResult querySmsCountUnsupported() {
        JSONObject data = json("reason", "sms_store_not_accessible_by_design");
        auditQuery("query.unsupported", QueryKind.SMS_COUNT, "data.query", Status.UNSUPPORTED);
        return new QueryResult(
                Status.UNSUPPORTED,
                QueryKind.SMS_COUNT,
                "data.query",
                "I can't count your text messages directly without opening your messaging app.",
                data,
                0,
                0);
    }

    private QueryResult failed(QueryKind kind, String toolId, String reason) {
        auditQuery("query.failed", kind, toolId, Status.FAILED);
        return new QueryResult(Status.FAILED, kind, toolId, reason, json("reason", reason), 0, 0);
    }

    private void auditQuery(String event, QueryKind kind, String toolId, Status status) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.put("tool", toolId);
        line.put("kind", kind.name());
        line.put("status", status.name());
        line.put("rung7_steps", 0);
        line.put("cloud_images", 0);
        audit.accept(line);
    }

    private static JSONObject json(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) {
                o.put((String) kv[i], kv[i + 1]);
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }
}
