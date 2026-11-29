package com.vos.session.privacy;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Per-task cloud upload budget enforcement and step budget log (decision 33, decision 39,
 * M3-PRIV-03 #98, M3-IMG-02 #92).
 *
 * <p>Checks every proposed cloud step against configured limits ({@code maxSteps},
 * {@code maxImages}, {@code maxImageBytes}, {@code maxTextBytes}). Exceeding any budget refuses
 * the upload honestly with {@link DecisionStatus#NEEDS_BUDGET} (never silently exceeding or
 * uploading over budget) and emits an audit line carrying {@code text_bytes}, {@code image_bytes},
 * and the exact reason. Accepted steps are appended to a durable step budget log persisted
 * atomically (fsync + {@code ATOMIC_MOVE}).
 */
public final class StepBudgetTracker {
    public static final String SCHEMA = "vos.step_budget/0";

    public record Budget(int maxSteps, int maxImages, long maxImageBytes, long maxTextBytes) {
        public static final Budget DEFAULT = new Budget(30, 12, 4L * 1024 * 1024, 256L * 1024);

        public Budget {
            if (maxSteps < 1 || maxImages < 0 || maxImageBytes < 0 || maxTextBytes < 1) {
                throw new IllegalArgumentException("invalid step budget limits");
            }
        }
    }

    public enum DecisionStatus {
        ALLOWED,
        /** Honest {@code NEEDS_*} stop when a task exceeds its step, image, or byte budget. */
        NEEDS_BUDGET
    }

    /** One recorded cloud step entry in the durable step budget log. */
    public record StepEntry(
            String taskId,
            int step,
            int textBytes,
            int imageBytes,
            boolean hasImage,
            String host,
            String zdrHeaderValue,
            long atMs) { }

    /** Outcome of checking and recording a proposed cloud step upload. */
    public record CheckResult(
            DecisionStatus status,
            String stopCode,
            String reason,
            int totalSteps,
            int totalImages,
            long totalTextBytes,
            long totalImageBytes) {
        public boolean allowed() {
            return status == DecisionStatus.ALLOWED;
        }
    }

    private final String taskId;
    private final Budget budget;
    private final File logFile;
    private final LongSupplier clockMs;
    private final Consumer<Map<String, Object>> audit;

    private final List<StepEntry> entries = new ArrayList<>();
    private int totalSteps = 0;
    private int totalImages = 0;
    private long totalTextBytes = 0;
    private long totalImageBytes = 0;

    public StepBudgetTracker(
            String taskId,
            Budget budget,
            File logFile,
            LongSupplier clockMs,
            Consumer<Map<String, Object>> audit) {
        this.taskId = Objects.requireNonNull(taskId, "taskId");
        this.budget = budget == null ? Budget.DEFAULT : budget;
        this.logFile = logFile;
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.audit = Objects.requireNonNull(audit, "audit");
        if (logFile != null && logFile.isFile()) {
            load();
        }
    }

    /**
     * Checks whether adding this cloud step stays within budget. If so, records it and persists the
     * step budget log; if not, refuses honestly with {@link DecisionStatus#NEEDS_BUDGET} and audits
     * the refusal with {@code text_bytes} and {@code image_bytes}.
     */
    public synchronized CheckResult checkAndRecord(
            int step,
            int textBytes,
            int imageBytes,
            boolean hasImage,
            String host,
            String zdrHeaderValue) {
        int safeText = Math.max(0, textBytes);
        int safeImg = hasImage ? Math.max(0, imageBytes) : 0;
        int imgInc = hasImage ? 1 : 0;

        String violation = null;
        if (totalSteps + 1 > budget.maxSteps()) {
            violation = "max_steps_exceeded";
        } else if (totalImages + imgInc > budget.maxImages()) {
            violation = "max_images_exceeded";
        } else if (totalImageBytes + safeImg > budget.maxImageBytes()) {
            violation = "max_image_bytes_exceeded";
        } else if (totalTextBytes + safeText > budget.maxTextBytes()) {
            violation = "max_text_bytes_exceeded";
        }

        if (violation != null) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", "budget.needs_budget");
            line.put("stop_code", "NEEDS_BUDGET");
            line.put("task_id", taskId);
            line.put("step", step);
            line.put("reason", violation);
            line.put("text_bytes", safeText);
            line.put("image_bytes", safeImg);
            line.put("total_text_bytes", totalTextBytes);
            line.put("total_image_bytes", totalImageBytes);
            line.put("total_images", totalImages);
            audit.accept(line);
            return new CheckResult(
                    DecisionStatus.NEEDS_BUDGET, "NEEDS_BUDGET", violation,
                    totalSteps, totalImages, totalTextBytes, totalImageBytes);
        }

        totalSteps++;
        totalImages += imgInc;
        totalTextBytes += safeText;
        totalImageBytes += safeImg;

        StepEntry entry = new StepEntry(
                taskId, step, safeText, safeImg, hasImage,
                host == null ? "" : host,
                zdrHeaderValue == null || zdrHeaderValue.isBlank() ? "absent" : zdrHeaderValue,
                clockMs.getAsLong());
        entries.add(entry);
        save();

        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "budget.step_logged");
        line.put("task_id", taskId);
        line.put("step", step);
        line.put("text_bytes", safeText);
        line.put("image_bytes", safeImg);
        line.put("has_image", hasImage);
        line.put("total_text_bytes", totalTextBytes);
        line.put("total_image_bytes", totalImageBytes);
        line.put("total_images", totalImages);
        line.put(VendorRetentionCatalog.ZDR_HEADER, entry.zdrHeaderValue());
        audit.accept(line);

        return new CheckResult(
                DecisionStatus.ALLOWED, null, "allowed",
                totalSteps, totalImages, totalTextBytes, totalImageBytes);
    }

    public synchronized List<StepEntry> entries() {
        return List.copyOf(entries);
    }

    public synchronized int totalSteps() {
        return totalSteps;
    }

    public synchronized int totalImages() {
        return totalImages;
    }

    public synchronized long totalTextBytes() {
        return totalTextBytes;
    }

    public synchronized long totalImageBytes() {
        return totalImageBytes;
    }

    private void save() {
        if (logFile == null) {
            return;
        }
        File parent = logFile.getParentFile();
        File tmp = new File(parent, logFile.getName() + ".tmp");
        try {
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("cannot create " + parent);
            }
            JSONObject root = new JSONObject();
            root.put("schema", SCHEMA);
            root.put("task_id", taskId);
            root.put("total_steps", totalSteps);
            root.put("total_images", totalImages);
            root.put("total_text_bytes", totalTextBytes);
            root.put("total_image_bytes", totalImageBytes);
            JSONArray arr = new JSONArray();
            for (StepEntry e : entries) {
                JSONObject o = new JSONObject();
                o.put("task_id", e.taskId());
                o.put("step", e.step());
                o.put("text_bytes", e.textBytes());
                o.put("image_bytes", e.imageBytes());
                o.put("has_image", e.hasImage());
                o.put("host", e.host());
                o.put(VendorRetentionCatalog.ZDR_HEADER, e.zdrHeaderValue());
                o.put("at_ms", e.atMs());
                arr.put(o);
            }
            root.put("steps", arr);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), logFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | JSONException e) {
            tmp.delete();
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", "budget.save_failed");
            line.put("task_id", taskId);
            line.put("error", e.getClass().getSimpleName());
            audit.accept(line);
        }
    }

    private void load() {
        try {
            String raw = new String(Files.readAllBytes(logFile.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(raw);
            if (!SCHEMA.equals(root.optString("schema"))) {
                return;
            }
            JSONArray arr = root.getJSONArray("steps");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                StepEntry e = new StepEntry(
                        o.getString("task_id"),
                        o.getInt("step"),
                        o.getInt("text_bytes"),
                        o.getInt("image_bytes"),
                        o.getBoolean("has_image"),
                        o.optString("host", ""),
                        o.optString(VendorRetentionCatalog.ZDR_HEADER, "absent"),
                        o.optLong("at_ms", 0L));
                entries.add(e);
                totalSteps++;
                if (e.hasImage()) {
                    totalImages++;
                }
                totalTextBytes += e.textBytes();
                totalImageBytes += e.imageBytes();
            }
        } catch (IOException | JSONException e) {
            entries.clear();
            totalSteps = 0;
            totalImages = 0;
            totalTextBytes = 0;
            totalImageBytes = 0;
        }
    }
}
