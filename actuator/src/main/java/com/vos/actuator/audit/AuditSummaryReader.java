package com.vos.actuator.audit;

import com.vos.ipc.AuditChain;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Owner-facing "what did you do today" summary reader over the actuator's hash-chained
 * {@code audit.jsonl} (M2 epic #2, Audit v2, §3.8 / §5.8).
 *
 * <p>Privacy &amp; safety invariants:
 * <ul>
 *   <li><b>Zero secret/content leakage:</b> reads ONLY fixed metadata fields ({@code ts},
 *       {@code event}, {@code tool}, {@code status}, {@code path}). Raw tool {@code args},
 *       {@code result}, message bodies, notification text, and phone numbers are never read into
 *       summaries or spoken output.</li>
 *   <li><b>Bounded I/O:</b> scans at most {@link #MAX_SCAN_BYTES} from the tail of the log so a
 *       large audit file never stalls a voice turn or OOMs the actuator.</li>
 *   <li><b>Corrupt-line tolerance:</b> malformed JSON lines are skipped and counted in
 *       {@code skipped_lines}; optional hash-chain verification delegates to
 *       {@link AuditChain#verify(File, String)}.</li>
 * </ul>
 */
public final class AuditSummaryReader {
    public static final int DEFAULT_WINDOW_HOURS = 24;
    public static final int MIN_WINDOW_HOURS = 1;
    public static final int MAX_WINDOW_HOURS = 168;
    public static final int MAX_RECENT_ACTIONS = 20;
    public static final long MAX_SCAN_BYTES = 2L * 1024L * 1024L;
    public static final long MAX_VERIFY_BYTES = 4L * 1024L * 1024L;

    /** One sanitized action entry (strictly fixed safe fields; no raw args or results). */
    public record ActionItem(long ts, String event, String tool, String status) {
        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("ts", ts);
                o.put("event", event);
                if (!tool.isEmpty()) {
                    o.put("tool", tool);
                }
                if (!status.isEmpty()) {
                    o.put("status", status);
                }
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
            return o;
        }
    }

    /** Structured owner audit summary for a time window. */
    public record Summary(
            int windowHours,
            int totalEvents,
            int verifiedTools,
            int unverifiedTools,
            int failedTools,
            Map<String, Integer> verifiedByTool,
            int trustedPathDispatched,
            int trustedPathCancelled,
            int trustedPathDeferred,
            int undoActions,
            int modeChanges,
            int securityRefusals,
            int skippedLines,
            boolean truncatedScan,
            boolean chainChecked,
            boolean chainOk,
            int chainBreaks,
            int chainRecords,
            List<ActionItem> recentActions,
            String spokenSummary) {

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("window_hours", windowHours);
                o.put("total_events", totalEvents);
                o.put("verified_tools", verifiedTools);
                o.put("unverified_tools", unverifiedTools);
                o.put("failed_tools", failedTools);
                JSONObject byTool = new JSONObject();
                for (Map.Entry<String, Integer> e : verifiedByTool.entrySet()) {
                    byTool.put(e.getKey(), e.getValue());
                }
                o.put("verified_by_tool", byTool);
                o.put("trusted_path_dispatched", trustedPathDispatched);
                o.put("trusted_path_cancelled", trustedPathCancelled);
                o.put("trusted_path_deferred", trustedPathDeferred);
                o.put("undo_actions", undoActions);
                o.put("mode_changes", modeChanges);
                o.put("security_refusals", securityRefusals);
                o.put("skipped_lines", skippedLines);
                o.put("truncated_scan", truncatedScan);
                o.put("chain_checked", chainChecked);
                if (chainChecked) {
                    o.put("chain_ok", chainOk);
                    o.put("chain_breaks", chainBreaks);
                    o.put("chain_records", chainRecords);
                }
                JSONArray recent = new JSONArray();
                for (ActionItem item : recentActions) {
                    recent.put(item.toJson());
                }
                o.put("recent_actions", recent);
                o.put("spoken_summary", spokenSummary);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
            return o;
        }
    }

    private final File auditFile;
    private final Supplier<String> expectedHead;
    private final LongSupplier clockMs;

    public AuditSummaryReader(File auditFile, Supplier<String> expectedHead, LongSupplier clockMs) {
        this.auditFile = Objects.requireNonNull(auditFile, "auditFile");
        this.expectedHead = expectedHead == null ? () -> null : expectedHead;
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    /** Summarizes audit activity over the last {@code windowHours} (clamped to 1..168). */
    public Summary summarize(int windowHours, boolean verifyChain) {
        int clampedHours = Math.max(MIN_WINDOW_HOURS, Math.min(MAX_WINDOW_HOURS, windowHours));
        long now = clockMs.getAsLong();
        long cutoffMs = now - clampedHours * 3_600_000L;

        int totalEvents = 0;
        int verifiedTools = 0;
        int unverifiedTools = 0;
        int failedTools = 0;
        Map<String, Integer> verifiedByTool = new LinkedHashMap<>();
        int trustedPathDispatched = 0;
        int trustedPathCancelled = 0;
        int trustedPathDeferred = 0;
        int undoActions = 0;
        int modeChanges = 0;
        int securityRefusals = 0;
        int skippedLines = 0;
        boolean truncatedScan = false;
        List<ActionItem> allActions = new ArrayList<>();

        if (auditFile.isFile()) {
            TailRead tail = readBoundedTail(auditFile, MAX_SCAN_BYTES);
            truncatedScan = tail.truncated;
            if (tail.text != null && !tail.text.isEmpty()) {
                String[] lines = tail.text.split("\n");
                for (String raw : lines) {
                    String line = raw.trim();
                    if (line.isEmpty()) {
                        continue;
                    }
                    final JSONObject obj;
                    try {
                        obj = new JSONObject(line);
                    } catch (JSONException e) {
                        skippedLines++;
                        continue;
                    }
                    long ts = obj.optLong("ts", -1L);
                    if (ts < cutoffMs) {
                        continue;
                    }
                    String event = sanitizeToken(obj.optString("event", ""));
                    if (event.isEmpty()) {
                        continue;
                    }
                    totalEvents++;
                    switch (event) {
                        case "tool.call" -> {
                            String tool = sanitizeToken(obj.optString("tool", "unknown"));
                            String status = sanitizeToken(obj.optString("status", ""));
                            if ("VERIFIED".equals(status)) {
                                verifiedTools++;
                                verifiedByTool.merge(tool, 1, Integer::sum);
                            } else if ("UNVERIFIED".equals(status)) {
                                unverifiedTools++;
                            } else if ("FAILED".equals(status)) {
                                failedTools++;
                            }
                            allActions.add(new ActionItem(ts, event, tool, status));
                        }
                        case "trusted_path.dispatched" -> {
                            trustedPathDispatched++;
                            allActions.add(new ActionItem(ts, event,
                                    sanitizeToken(obj.optString("tool", "")), "DISPATCHED"));
                        }
                        case "trusted_path.cancelled" -> {
                            trustedPathCancelled++;
                            allActions.add(new ActionItem(ts, event,
                                    sanitizeToken(obj.optString("tool", "")), "CANCELLED"));
                        }
                        case "trusted_path.deferred" -> {
                            trustedPathDeferred++;
                            allActions.add(new ActionItem(ts, event,
                                    sanitizeToken(obj.optString("tool", "")), "DEFERRED"));
                        }
                        case "undo.verified" -> {
                            undoActions++;
                            allActions.add(new ActionItem(ts, event, "undo", "VERIFIED"));
                        }
                        case "mode.changed", "mode.transition" -> {
                            modeChanges++;
                            allActions.add(new ActionItem(ts, event, "mode",
                                    sanitizeToken(obj.optString("to", ""))));
                        }
                        case "binder.unauthorized", "typed.reply_refused",
                                "origin.unauthorized", "resend.wake_unauthorized" -> {
                            securityRefusals++;
                            allActions.add(new ActionItem(ts, event, "", "REFUSED"));
                        }
                        default -> {
                            // Other internal lifecycle events still count in totalEvents.
                        }
                    }
                }
            }
        }

        List<ActionItem> recent = allActions.size() <= MAX_RECENT_ACTIONS
                ? List.copyOf(allActions)
                : List.copyOf(allActions.subList(allActions.size() - MAX_RECENT_ACTIONS, allActions.size()));

        boolean chainChecked = false;
        boolean chainOk = false;
        int chainBreaks = 0;
        int chainRecords = 0;
        if (verifyChain) {
            if (!auditFile.exists() || auditFile.length() <= MAX_VERIFY_BYTES) {
                try {
                    AuditChain.Result res = AuditChain.verify(auditFile, expectedHead.get());
                    chainChecked = true;
                    chainOk = res.ok();
                    chainBreaks = res.breaks.size();
                    chainRecords = res.records;
                } catch (IOException ignored) {
                    chainChecked = false;
                }
            }
        }

        String spoken = buildSpokenSummary(
                clampedHours,
                verifiedTools,
                unverifiedTools,
                failedTools,
                verifiedByTool,
                trustedPathDispatched,
                trustedPathCancelled,
                trustedPathDeferred,
                undoActions,
                securityRefusals,
                chainChecked,
                chainOk,
                chainBreaks);

        return new Summary(
                clampedHours,
                totalEvents,
                verifiedTools,
                unverifiedTools,
                failedTools,
                Collections.unmodifiableMap(verifiedByTool),
                trustedPathDispatched,
                trustedPathCancelled,
                trustedPathDeferred,
                undoActions,
                modeChanges,
                securityRefusals,
                skippedLines,
                truncatedScan,
                chainChecked,
                chainOk,
                chainBreaks,
                chainRecords,
                recent,
                spoken);
    }

    private static String buildSpokenSummary(
            int hours,
            int verifiedTools,
            int unverifiedTools,
            int failedTools,
            Map<String, Integer> verifiedByTool,
            int tpDispatched,
            int tpCancelled,
            int tpDeferred,
            int undoActions,
            int securityRefusals,
            boolean chainChecked,
            boolean chainOk,
            int chainBreaks) {
        String windowLabel = hours == 24 ? "in the last 24 hours" : "in the last " + hours + " hours";
        int totalNotable = verifiedTools + unverifiedTools + failedTools + tpDispatched
                + tpCancelled + tpDeferred + undoActions + securityRefusals;
        StringBuilder sb = new StringBuilder();
        if (totalNotable == 0) {
            sb.append("I haven't run any actions ").append(windowLabel).append('.');
        } else {
            sb.append("Here is what I did ").append(windowLabel).append(": ");
            sb.append(verifiedTools).append(verifiedTools == 1 ? " verified action" : " verified actions");
            if (!verifiedByTool.isEmpty()) {
                sb.append(" (");
                int shown = 0;
                for (Map.Entry<String, Integer> e : verifiedByTool.entrySet()) {
                    if (shown >= 5) {
                        sb.append(", ...");
                        break;
                    }
                    if (shown > 0) {
                        sb.append(", ");
                    }
                    sb.append(e.getKey()).append(": ").append(e.getValue());
                    shown++;
                }
                sb.append(')');
            }
            if (unverifiedTools > 0) {
                sb.append(", ").append(unverifiedTools).append(" unverified");
            }
            if (failedTools > 0) {
                sb.append(", ").append(failedTools).append(" failed");
            }
            if (tpDispatched > 0) {
                sb.append(", ").append(tpDispatched).append(" trusted-path ");
                sb.append(tpDispatched == 1 ? "dispatch" : "dispatches");
            }
            if (tpCancelled > 0) {
                sb.append(", ").append(tpCancelled).append(" cancelled");
            }
            if (tpDeferred > 0) {
                sb.append(", ").append(tpDeferred).append(" deferred");
            }
            if (undoActions > 0) {
                sb.append(", ").append(undoActions).append(undoActions == 1 ? " undo" : " undos");
            }
            if (securityRefusals > 0) {
                sb.append(", ").append(securityRefusals).append(" security ");
                sb.append(securityRefusals == 1 ? "refusal" : "refusals");
            }
            sb.append('.');
        }
        if (chainChecked) {
            if (chainOk) {
                sb.append(" Audit chain verified intact.");
            } else {
                sb.append(" Warning: audit chain has ").append(chainBreaks)
                        .append(chainBreaks == 1 ? " break." : " breaks.");
            }
        }
        return sb.toString();
    }

    private record TailRead(String text, boolean truncated) { }

    private static TailRead readBoundedTail(File file, long maxBytes) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long len = raf.length();
            if (len == 0L) {
                return new TailRead("", false);
            }
            boolean truncated = len > maxBytes;
            long start = truncated ? len - maxBytes : 0L;
            int toRead = (int) (len - start);
            byte[] buf = new byte[toRead];
            raf.seek(start);
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            if (truncated) {
                // Drop the potentially split first line so we only parse complete JSON records.
                int nl = text.indexOf('\n');
                text = nl >= 0 ? text.substring(nl + 1) : "";
            }
            return new TailRead(text, truncated);
        } catch (IOException e) {
            return new TailRead("", false);
        }
    }

    private static String sanitizeToken(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(Math.min(64, s.length()));
        for (int i = 0; i < s.length() && b.length() < 64; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
                b.append(c);
            }
        }
        return b.toString();
    }
}
