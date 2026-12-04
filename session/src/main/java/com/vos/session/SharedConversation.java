package com.vos.session;

import android.util.Log;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The voice turns' shared conversation (decision 46, #270, M2-CTX-01 #277): one
 * {@link Conversation} for every turn, kept under the {@code chat_voice} budget by the
 * {@code compact} task class. High-risk strings released during a turn (explicit
 * {@code released_high_risk} payloads, {@link #recordHighRisk}, or labeled OTP codes observed in
 * tool results) are redacted synchronously in {@link #afterTurn(String)} before compaction and
 * before the next turn can seed, so high-risk codes become placeholders across kept items and
 * summary. Late tool results arriving for an already-closed turn are redacted immediately rather
 * than queued. Compaction runs in the background after a turn; the next turn waits for it, then
 * checks the budget once more, and does not start if the conversation still cannot fit (no request
 * ever goes out over the window).
 */
final class SharedConversation implements ContextKeeper {
    static final String TAG = "VOS_CONTEXT";
    /** How long a new turn waits for the last turn's compaction before checking for itself. */
    static final long WAIT_MS = 20_000;
    private static final int MAX_CLOSED_TURNS = 256;
    private static final int OTP_LABEL_LOOKBEHIND = 48;
    private static final int OTP_LABEL_LOOKAHEAD = 24;
    /** Explicit OTP / verification-code label words required before auto-extracting numeric codes. */
    private static final Pattern OTP_LABEL_PATTERN = Pattern.compile(
            "(?i)\\b(?:otp|passcode|pin|verification|verify|one[- ]time|2fa|two[- ]factor|"
                    + "auth(?:entication)?\\s+code|security\\s+code|login\\s+code|sign[- ]in\\s+code|"
                    + "confirmation\\s+code|code)\\b");
    /** Candidate numeric/hyphenated/spaced 4–8 digit token for local context window matching. */
    private static final Pattern CODE_SPAN_PATTERN = Pattern.compile("\\b\\d(?:[\\s-]?\\d){3,7}\\b");

    private final Conversation conversation;
    private final Supplier<ContextBudget> budget;
    private final Supplier<Conversation.Compactor> compactor; // null when no compact model is available
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "vos-context"));
    private final Map<String, Map<String, HighRiskRedactor.Released>> turnHighRisk = new LinkedHashMap<>();
    private final LinkedHashSet<String> closedTurns = new LinkedHashSet<>();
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
        if (text == null) {
            return;
        }
        String norm = HighRiskRedactor.normalize(text);
        if (norm.isEmpty()) {
            return;
        }
        String key = turnId == null ? "" : turnId;
        String src = sourceApp == null ? "" : sourceApp;
        HighRiskRedactor.Released entry = new HighRiskRedactor.Released(text, src);
        boolean alreadyClosed;
        synchronized (turnHighRisk) {
            alreadyClosed = !key.isEmpty() && closedTurns.contains(key);
            if (!alreadyClosed) {
                turnHighRisk.computeIfAbsent(key, k -> new LinkedHashMap<>()).putIfAbsent(norm, entry);
            }
        }
        if (alreadyClosed) {
            // Late tool result after afterTurn(turnId): redact immediately outside turnHighRisk lock
            // so plaintext never lingers in memory or on disk (M2-CTX-01).
            int replaced = conversation.redactHighRisk(List.of(entry));
            Log.i(TAG, "late high-risk redact for closed turn " + turnId + " replaced=" + replaced);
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
        List<HighRiskRedactor.Released> released = markClosedAndDrainHighRisk(turnId);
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

    private List<HighRiskRedactor.Released> markClosedAndDrainHighRisk(String turnId) {
        String key = turnId == null ? "" : turnId;
        List<HighRiskRedactor.Released> out = new ArrayList<>();
        synchronized (turnHighRisk) {
            if (!key.isEmpty()) {
                closedTurns.remove(key);
                closedTurns.add(key);
                while (closedTurns.size() > MAX_CLOSED_TURNS) {
                    String oldest = closedTurns.iterator().next();
                    closedTurns.remove(oldest);
                }
            }
            Map<String, HighRiskRedactor.Released> forTurn = turnHighRisk.remove(key);
            if (forTurn != null) {
                out.addAll(forTurn.values());
            }
            if (!key.isEmpty()) {
                Map<String, HighRiskRedactor.Released> unscoped = turnHighRisk.remove("");
                if (unscoped != null) {
                    out.addAll(unscoped.values());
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
                // Non-JSON or truncated tool result: fall through to labeled OTP extraction below.
            }
        }
        // Only auto-extract numeric OTPs that appear near an explicit OTP/code label word so
        // ordinary numbers (years, step counts, order IDs, flight numbers, street addresses) are
        // never falsely redacted across the conversation.
        extractLabeledOtpCodes(turnId, result, detectedSource);
    }

    private void extractLabeledOtpCodes(String turnId, String text, String sourceApp) {
        if (!OTP_LABEL_PATTERN.matcher(text).find()) {
            return;
        }
        Matcher m = CODE_SPAN_PATTERN.matcher(text);
        while (m.find()) {
            int start = Math.max(0, m.start() - OTP_LABEL_LOOKBEHIND);
            int end = Math.min(text.length(), m.end() + OTP_LABEL_LOOKAHEAD);
            String window = text.substring(start, end);
            if (!OTP_LABEL_PATTERN.matcher(window).find()) {
                continue;
            }
            for (com.vos.ipc.HighRiskRedactor.Released otp
                    : com.vos.ipc.HighRiskRedactor.extractOtpCodes(m.group(), sourceApp)) {
                recordHighRisk(turnId, otp.text(), otp.sourceApp());
            }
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
