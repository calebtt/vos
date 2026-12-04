package com.vos.session;

import android.util.Log;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The voice turns' shared conversation (decision 46, #270, M2-CTX-01 #277): one
 * {@link Conversation} for every turn, kept under the {@code chat_voice} budget by the
 * {@code compact} task class. High-risk strings released during a turn (explicit
 * {@code released_high_risk} payloads, {@link #recordHighRisk}, or OTP codes observed in tool
 * results) are redacted synchronously in {@link #afterTurn(String)} before compaction and before
 * the next turn can seed, so high-risk codes become placeholders across kept items and summary.
 * Compaction runs in the background after a turn; the next turn waits for it, then checks the
 * budget once more, and does not start if the conversation still cannot fit (no request ever goes
 * out over the window).
 */
final class SharedConversation implements ContextKeeper {
    static final String TAG = "VOS_CONTEXT";
    /** How long a new turn waits for the last turn's compaction before checking for itself. */
    static final long WAIT_MS = 20_000;

    private final Conversation conversation;
    private final Supplier<ContextBudget> budget;
    private final Supplier<Conversation.Compactor> compactor; // null when no compact model is available
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "vos-context"));
    private final Map<String, List<HighRiskRedactor.Released>> turnHighRisk = new LinkedHashMap<>();
    private Future<?> pending;

    SharedConversation(Conversation conversation, Supplier<ContextBudget> budget,
            Supplier<Conversation.Compactor> compactor) {
        this.conversation = conversation;
        this.budget = budget;
        this.compactor = compactor;
    }

    @Override
    public String beforeTurn(String turnId) {
        Future<?> f;
        synchronized (this) {
            f = pending;
        }
        boolean busy = false;
        if (f != null) {
            try {
                f.get(WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                busy = true; // the last turn's compaction is still running: do not queue behind it
            } catch (Exception e) {
                // checked below, on this thread
            }
        }
        ContextBudget b = budget.get();
        if (b.fits(conversation.summary(), conversation.items())) {
            Log.i(TAG, "turn " + turnId + " context tokens~" + conversation.tokens() + " budget=" + b.budget);
            return null;
        }
        Conversation.Compactor c = busy ? null : compactor.get();
        boolean ok = c != null && conversation.fit(b, c);
        Log.i(TAG, "turn " + turnId + " context tokens~" + conversation.tokens() + " budget=" + b.budget
                + (ok ? "" : busy ? " over budget (compaction still running)" : " over budget"));
        return ok ? null : "context over budget";
    }

    /** The chat window's thread: recent owner and VOS lines (IVosSession.recentThread). */
    String recentThread(int max) {
        return conversation.recentThread(max);
    }

    @Override
    public List<JSONObject> seed() {
        return conversation.seed();
    }

    @Override
    public void owner(String turnId, String text) {
        conversation.add(Conversation.Role.OWNER, turnId, text);
    }

    @Override
    public void vos(String turnId, String text) {
        conversation.add(Conversation.Role.VOS, turnId, text);
    }

    @Override
    public void tool(String turnId, String name, String result) {
        conversation.add(Conversation.Role.TOOL, turnId, name + " -> " + result);
        extractHighRiskFromTool(turnId, name, result);
    }

    @Override
    public void recordHighRisk(String turnId, String text, String sourceApp) {
        if (text == null || HighRiskRedactor.normalize(text).isEmpty()) {
            return;
        }
        String key = turnId == null ? "" : turnId;
        String src = sourceApp == null ? "" : sourceApp;
        synchronized (turnHighRisk) {
            List<HighRiskRedactor.Released> list = turnHighRisk.computeIfAbsent(key, k -> new ArrayList<>());
            String norm = HighRiskRedactor.normalize(text);
            for (HighRiskRedactor.Released existing : list) {
                if (HighRiskRedactor.normalize(existing.text()).equals(norm)) {
                    return;
                }
            }
            list.add(new HighRiskRedactor.Released(text, src));
        }
    }

    @Override
    public void note(String turnId, String text) {
        conversation.add(Conversation.Role.NOTE, turnId, text);
    }

    @Override
    public void afterTurn(String turnId) {
        // M2-CTX-01 (#277, decision 46): redact high-risk strings released during this turn
        // synchronously BEFORE submitting compaction and before returning, so neither the
        // compactor nor the next turn's seed() can ever observe raw one-time codes.
        // Conversation.redactHighRisk synchronizes on fitLock, serializing safely with any
        // prior compaction already running on worker.
        List<HighRiskRedactor.Released> released = drainHighRisk(turnId);
        if (!released.isEmpty()) {
            int replaced = conversation.redactHighRisk(released);
            Log.i(TAG, "after turn " + turnId + " high-risk redact replaced=" + replaced);
        }
        synchronized (this) {
            pending = worker.submit(() -> {
                ContextBudget b = budget.get();
                String outcome = "under budget";
                try {
                    if (!b.fits(conversation.summary(), conversation.items())) {
                        Conversation.Compactor c = compactor.get();
                        outcome = c != null && conversation.fit(b, c) ? "compacted" : "still over (the next turn retries)";
                    }
                } finally { // always logged, so eval/m1 knows the post-turn work is over
                    Log.i(TAG, "after turn " + turnId + " done: " + outcome + " tokens~" + conversation.tokens()
                            + " budget=" + b.budget);
                }
            });
        }
    }

    /** Waits for any background post-turn compaction task (for deterministic JVM tests). */
    void awaitBackgroundForTest(long timeoutMs) throws Exception {
        Future<?> f;
        synchronized (this) {
            f = pending;
        }
        if (f != null) {
            f.get(timeoutMs, TimeUnit.MILLISECONDS);
        }
    }

    private List<HighRiskRedactor.Released> drainHighRisk(String turnId) {
        String key = turnId == null ? "" : turnId;
        List<HighRiskRedactor.Released> out = new ArrayList<>();
        synchronized (turnHighRisk) {
            List<HighRiskRedactor.Released> forTurn = turnHighRisk.remove(key);
            if (forTurn != null) {
                out.addAll(forTurn);
            }
            if (!key.isEmpty()) {
                List<HighRiskRedactor.Released> unscoped = turnHighRisk.remove("");
                if (unscoped != null) {
                    out.addAll(unscoped);
                }
            }
        }
        return out;
    }

    private void extractHighRiskFromTool(String turnId, String toolName, String result) {
        if (result == null || result.isEmpty()) {
            return;
        }
        String fallbackSource = toolName == null ? "" : toolName;
        String detectedSource = fallbackSource;
        String trimmed = result.trim();
        if (trimmed.startsWith("{")) {
            try {
                JSONObject obj = new JSONObject(trimmed);
                String src = firstNonBlank(
                        obj.optString("source_app", ""),
                        obj.optString("app", ""),
                        obj.optString("package", ""));
                if (!src.isEmpty()) {
                    detectedSource = src;
                }
                JSONArray explicit = obj.optJSONArray("released_high_risk");
                if (explicit != null) {
                    for (int i = 0; i < explicit.length(); i++) {
                        Object item = explicit.opt(i);
                        if (item instanceof JSONObject jo) {
                            String t = jo.optString("text", "");
                            String s = firstNonBlank(jo.optString("source_app", ""), detectedSource);
                            recordHighRisk(turnId, t, s);
                        } else if (item instanceof String s) {
                            recordHighRisk(turnId, s, detectedSource);
                        }
                    }
                }
            } catch (JSONException ignored) {
                // Non-JSON or truncated tool result: fall through to OTP extraction below.
            }
        }
        for (com.vos.ipc.HighRiskRedactor.Released otp
                : com.vos.ipc.HighRiskRedactor.extractOtpCodes(result, detectedSource)) {
            recordHighRisk(turnId, otp.text(), otp.sourceApp());
        }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }
}
