package com.vos.session;

import android.util.Log;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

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
    /**
     * Explicit OTP / verification-code label words required before auto-extracting numeric codes.
     * Excludes common non-OTP compound labels (zip/postal/area/promo/error/discount/country/status
     * code, etc.) so ordinary numbers in maps, weather, or error replies are never falsely redacted.
     */
    private static final Pattern OTP_LABEL_PATTERN = Pattern.compile(
            "(?i)(?:\\b(?:otp|passcode|pin|verification|verify|one[- ]time|2fa|two[- ]factor|"
                    + "sign[- ]?in|log[- ]?in|auth(?:entication)?\\s+code|security\\s+code|"
                    + "confirmation\\s+code)\\b|"
                    + "(?<!\\b(?:zip|postal|area|promo|error|discount|country|status|http|exit|"
                    + "color|coupon|referral|invite|dress|source|qr|bar)[\\s-])\\bcode\\b)");
    /**
     * Splits parsed string values into isolated sentences (keeping dotted codes like 482.913 and
     * quoted/bracketed codes like {@code Your code is "482913"} intact).
     */
    private static final Pattern SENTENCE_SPLIT_PATTERN = Pattern.compile(
            "(?:\\r\\n?|\\n|[!?;]|\\.(?!\\d))");
    /**
     * Splits raw/truncated non-JSON tool output on both sentence punctuation and JSON structural
     * delimiters so an OTP label in one truncated record cannot bleed into a neighbouring record.
     */
    private static final Pattern RAW_SEGMENT_SPLIT_PATTERN = Pattern.compile(
            "(?:\\r\\n?|\\n|[!?;{}\\[\\]]|(?<!\\\\)\"|\\.(?!\\d))");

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
        String trimmed = result.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.startsWith("\"")) {
            try {
                JSONTokener tokener = new JSONTokener(trimmed);
                Object parsed = tokener.nextValue();
                if (tokener.nextClean() == 0
                        && (parsed instanceof JSONObject || parsed instanceof JSONArray || parsed instanceof String)) {
                    extractFromJsonValue(turnId, parsed, fallbackSource);
                    return;
                }
            } catch (JSONException ignored) {
                // Truncated or non-JSON tool result: fall through to segmented text extraction.
            }
        }
        extractLabeledOtpCodes(turnId, result, fallbackSource, RAW_SEGMENT_SPLIT_PATTERN);
    }

    private void extractFromJsonValue(String turnId, Object value, String inheritedSource) {
        if (value instanceof JSONObject obj) {
            String localSource = firstNonBlank(
                    obj.optString("source_app", ""),
                    obj.optString("app", ""),
                    obj.optString("package", ""),
                    inheritedSource);
            JSONArray explicit = obj.optJSONArray("released_high_risk");
            if (explicit != null) {
                for (int i = 0; i < explicit.length(); i++) {
                    Object item = explicit.opt(i);
                    if (item instanceof JSONObject jo) {
                        String t = jo.optString("text", "");
                        String s = firstNonBlank(jo.optString("source_app", ""), localSource);
                        recordHighRisk(turnId, t, s);
                    } else if (item instanceof String s) {
                        recordHighRisk(turnId, s, localSource);
                    }
                }
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if ("source_app".equals(k) || "app".equals(k) || "package".equals(k)
                        || "released_high_risk".equals(k)) {
                    continue;
                }
                extractFromJsonValue(turnId, obj.opt(k), localSource);
            }
        } else if (value instanceof JSONArray arr) {
            for (int i = 0; i < arr.length(); i++) {
                extractFromJsonValue(turnId, arr.opt(i), inheritedSource);
            }
        } else if (value instanceof String s) {
            extractLabeledOtpCodes(turnId, s, inheritedSource, SENTENCE_SPLIT_PATTERN);
        }
    }

    private void extractLabeledOtpCodes(String turnId, String text, String sourceApp, Pattern splitter) {
        if (text == null || text.isEmpty() || !OTP_LABEL_PATTERN.matcher(text).find()) {
            return;
        }
        for (String segment : splitter.split(text)) {
            if (segment.isEmpty() || !OTP_LABEL_PATTERN.matcher(segment).find()) {
                continue;
            }
            // Run ipc's HighRiskRedactor.extractOtpCodes on the complete segment first so its
            // phone/card/date/price filters see complete digit runs (never splitting 555-123-4567).
            for (com.vos.ipc.HighRiskRedactor.Released otp
                    : com.vos.ipc.HighRiskRedactor.extractOtpCodes(segment, sourceApp)) {
                if (hasNearbyOtpLabel(segment, otp.text())) {
                    recordHighRisk(turnId, otp.text(), otp.sourceApp());
                }
            }
        }
    }

    private static boolean hasNearbyOtpLabel(String segment, String rawCode) {
        if (rawCode == null || rawCode.isEmpty()) {
            return false;
        }
        int pos = segment.indexOf(rawCode);
        if (pos < 0) {
            // Code was matched after NFKC/format-char preprocessing (e.g. fullwidth digits or
            // zero-width spaces); segment itself already matched OTP_LABEL_PATTERN.
            return true;
        }
        while (pos >= 0) {
            int start = Math.max(0, pos - OTP_LABEL_LOOKBEHIND);
            int end = Math.min(segment.length(), pos + rawCode.length() + OTP_LABEL_LOOKAHEAD);
            if (OTP_LABEL_PATTERN.matcher(segment)
                    .region(start, end)
                    .useTransparentBounds(true)
                    .find()) {
                return true;
            }
            pos = segment.indexOf(rawCode, pos + 1);
        }
        return false;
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
