package com.vos.actuator;

import com.vos.ipc.HighRiskRedactor;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Actuator-owned task record (§3.8) with decision 46 (#276, M2-CTX-01) end-of-task high-risk
 * string redaction.
 *
 * <p>Holds a task's model-readable text fields ({@code answer}, {@code actions}, {@code workLog})
 * plus compaction telemetry lines. On {@link #closeAndRedact}, every span matching any high-risk
 * string released during the task (decision 32 normalization, including codes split across adjacent
 * fields) is replaced with its placeholder naming the source app ("a code from Messages"), ONLY the
 * replacement count is recorded on the record and audited, and the hash-chained audit log itself is
 * never altered.
 *
 * <p>If saving the redacted record fails twice, any pre-existing unredacted on-disk file is deleted
 * or truncated so a restart can never restore unredacted high-risk strings.
 */
public final class TaskRecord {
    public record CompactionEntry(
            int tokensBefore,
            int tokensAfter,
            int budget,
            int compactedSteps,
            List<String> sources,
            String taint,
            String model) { }

    private final String taskId;
    private final String turnId;
    private final File file;
    private final Consumer<Map<String, Object>> audit;
    private final List<String> actions = new ArrayList<>();
    private final List<String> workLog = new ArrayList<>();
    private final List<CompactionEntry> compactions = new ArrayList<>();
    private String answer = "";
    private int highRiskReplacedCount;
    private boolean closed;

    public TaskRecord(String taskId, String turnId, File dir, Consumer<Map<String, Object>> audit) {
        if (taskId == null || !taskId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("bad taskId");
        }
        this.taskId = taskId;
        this.turnId = turnId == null ? "" : turnId;
        this.file = dir == null ? null : new File(dir, taskId + ".json");
        this.audit = audit == null ? line -> { } : audit;
    }

    public synchronized void setAnswer(String text) {
        requireOpen();
        this.answer = text == null ? "" : text;
    }

    public synchronized void addAction(String actionLine) {
        requireOpen();
        if (actionLine != null && !actionLine.isBlank()) {
            actions.add(actionLine);
        }
    }

    public synchronized void addWorkLog(String line) {
        requireOpen();
        if (line != null && !line.isBlank()) {
            workLog.add(line);
        }
    }

    public synchronized void addCompaction(CompactionEntry entry) {
        requireOpen();
        if (entry != null) {
            compactions.add(entry);
        }
    }

    public synchronized String answer() {
        return answer;
    }

    public synchronized List<String> actions() {
        return Collections.unmodifiableList(new ArrayList<>(actions));
    }

    public synchronized List<String> workLog() {
        return Collections.unmodifiableList(new ArrayList<>(workLog));
    }

    public synchronized List<CompactionEntry> compactions() {
        return Collections.unmodifiableList(new ArrayList<>(compactions));
    }

    public synchronized int highRiskReplacedCount() {
        return highRiskReplacedCount;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    /**
     * Closes the task record, applies decision 46 high-risk placeholder redaction across
     * {@code answer}, {@code actions}, and {@code workLog} as one turn sequence (catching codes
     * split across boundaries), persists atomically if backed by a file, and emits one count-only
     * audit line (never logging any high-risk string). Returns the number of replaced spans.
     */
    public synchronized int closeAndRedact(List<HighRiskRedactor.Released> released) {
        if (closed) {
            return highRiskReplacedCount;
        }
        closed = true;

        int replaced = 0;
        boolean hadReleased = released != null && !released.isEmpty();
        if (hadReleased) {
            List<String> fields = new ArrayList<>(1 + actions.size() + workLog.size());
            fields.add(answer);
            fields.addAll(actions);
            fields.addAll(workLog);

            HighRiskRedactor.TurnsResult res = HighRiskRedactor.redactTurns(fields, released);
            replaced = res.count();
            int idx = 0;
            answer = res.turns().get(idx++);
            for (int i = 0; i < actions.size(); i++) {
                actions.set(i, res.turns().get(idx++));
            }
            for (int i = 0; i < workLog.size(); i++) {
                workLog.set(i, res.turns().get(idx++));
            }
        }
        highRiskReplacedCount = replaced;

        boolean saved = true;
        boolean staleRemoved = false;
        if (file != null) {
            saved = save() || save();
            if (!saved) {
                staleRemoved = removeStale();
            }
        }

        if (hadReleased) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", "task_record.high_risk_redact");
            line.put("taskId", taskId);
            line.put("turnId", turnId);
            line.put("replaced", replaced); // count only, never the string (§3.8)
            line.put("saved", saved);
            if (!saved) {
                line.put("stale_removed", staleRemoved);
            }
            audit.accept(line);
        }
        return replaced;
    }

    public synchronized JSONObject toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("v", 1);
            o.put("task_id", taskId);
            o.put("turn_id", turnId);
            o.put("closed", closed);
            o.put("answer", answer);
            o.put("actions", new JSONArray(actions));
            o.put("work_log", new JSONArray(workLog));
            o.put("high_risk_replaced", highRiskReplacedCount);
            JSONArray ca = new JSONArray();
            for (CompactionEntry c : compactions) {
                ca.put(new JSONObject()
                        .put("tokens_before", c.tokensBefore())
                        .put("tokens_after", c.tokensAfter())
                        .put("budget", c.budget())
                        .put("compacted_steps", c.compactedSteps())
                        .put("sources", new JSONArray(c.sources()))
                        .put("taint", c.taint())
                        .put("model", c.model()));
            }
            o.put("compactions", ca);
            return o;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("task record is already closed");
        }
    }

    private boolean save() {
        if (file == null) {
            return true;
        }
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                return false;
            }
            File tmp = new File(dir, file.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(toJson().toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private boolean removeStale() {
        if (file == null) {
            return true;
        }
        File dir = file.getParentFile();
        if (dir != null) {
            new File(dir, file.getName() + ".tmp").delete();
        }
        if (file.delete() || !file.exists()) {
            return true;
        }
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.getFD().sync();
            return file.length() == 0;
        } catch (IOException e) {
            return false;
        }
    }
}
