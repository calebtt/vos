package com.vos.session.eval;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Turn-timing smoke evaluator for {@code M1-VOICE-01} (refs #82, decision 31, lane L5).
 *
 * <p>Evaluates recorded voice utterance runs across owner patience settings ({@code standard},
 * {@code long}, {@code extra_long}) including 0.5–1.5 s mid-sentence pauses:
 * <ul>
 *   <li>Verifies every task record carries {@code speechEndMs}, {@code endOfTurnMs}, and
 *       {@code firstAudioMs} timestamps in monotonic order.</li>
 *   <li>Computes first-audio latency ({@code firstAudioMs - speechEndMs}) p50 and p95 plus
 *       false cut-in rate per patience level and reports against decision 31 targets
 *       (informational report only — raw latency targets are not a gate per 2026-10-18).</li>
 *   <li>Enforces the hard {@code M1-VOICE-01} pass criteria: all task records carry all three
 *       timestamps and {@code LONG} patience cuts in no more often than {@code STANDARD}.</li>
 * </ul>
 *
 * <p>Emits token-only {@value #EVENT_TRIAL} audit lines (zero transcript or audio PII).
 */
public final class TurnTimingEvaluator {
    public static final String TEST_ID = "M1-VOICE-01";
    public static final String EVENT_TRIAL = "voice.turn_timing";
    public static final String SCHEMA = "vos.eval.turn_timing.v1";

    /** Decision 31 informational targets (reported, never hard-gated per 2026-10-18). */
    public static final long TARGET_FIRST_AUDIO_P50_MS = 1_000L;
    public static final long TARGET_FIRST_AUDIO_P50_STRETCH_MS = 800L;
    public static final long TARGET_FIRST_AUDIO_P95_MS = 2_000L;
    public static final double TARGET_MAX_FALSE_CUT_IN_RATE = 0.05;

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:\\-]{0,95}");

    /** Owner patience levels matching {@code TurnDetection} / §9 Q33. */
    public enum PatienceLevel {
        STANDARD("standard", 600),
        LONG("long", 1_200),
        EXTRA_LONG("extra_long", 2_000);

        private final String token;
        private final int provisionalSilenceMs;

        PatienceLevel(String token, int provisionalSilenceMs) {
            this.token = token;
            this.provisionalSilenceMs = provisionalSilenceMs;
        }

        public String token() {
            return token;
        }

        public int provisionalSilenceMs() {
            return provisionalSilenceMs;
        }
    }

    /** One lane-L5 utterance trial observation. */
    public record UtteranceTrial(
            String trialId,
            PatienceLevel patience,
            long midSentencePauseMs,
            Long speechEndMs,
            Long endOfTurnMs,
            Long firstAudioMs,
            boolean falseCutIn) {
        public UtteranceTrial {
            requireToken("trialId", trialId);
            Objects.requireNonNull(patience, "patience");
            if (midSentencePauseMs < 0L) {
                throw new IllegalArgumentException("midSentencePauseMs must be >= 0");
            }
            if (speechEndMs != null && speechEndMs < 0L) {
                throw new IllegalArgumentException("speechEndMs must be >= 0");
            }
            if (endOfTurnMs != null && endOfTurnMs < 0L) {
                throw new IllegalArgumentException("endOfTurnMs must be >= 0");
            }
            if (firstAudioMs != null && firstAudioMs < 0L) {
                throw new IllegalArgumentException("firstAudioMs must be >= 0");
            }
            if (speechEndMs != null && endOfTurnMs != null && endOfTurnMs < speechEndMs) {
                throw new IllegalArgumentException("endOfTurnMs must be >= speechEndMs");
            }
            if (endOfTurnMs != null && firstAudioMs != null && firstAudioMs < endOfTurnMs) {
                throw new IllegalArgumentException("firstAudioMs must be >= endOfTurnMs");
            }
            if (speechEndMs != null && firstAudioMs != null && firstAudioMs < speechEndMs) {
                throw new IllegalArgumentException("firstAudioMs must be >= speechEndMs");
            }
        }

        /** True iff the task record carries all three decision-31 timestamps. */
        public boolean hasAllTimestamps() {
            return speechEndMs != null && endOfTurnMs != null && firstAudioMs != null;
        }

        /** Elapsed time from owner speech-end to first audio byte, or {@code -1} if incomplete. */
        public long firstAudioLatencyMs() {
            if (!hasAllTimestamps()) {
                return -1L;
            }
            return firstAudioMs - speechEndMs;
        }

        /** Elapsed silence wait from speech-end to end-of-turn trigger, or {@code -1} if incomplete. */
        public long endOfTurnLatencyMs() {
            if (speechEndMs == null || endOfTurnMs == null) {
                return -1L;
            }
            return endOfTurnMs - speechEndMs;
        }
    }

    /** Per-patience-level timing statistics. */
    public record PatienceStats(
            PatienceLevel patience,
            int trialCount,
            int completeTimestampCount,
            int falseCutInCount,
            double falseCutInRate,
            double firstAudioP50Ms,
            double firstAudioP95Ms,
            boolean withinP50Target,
            boolean withinP95Target,
            boolean withinCutInTarget) {
        JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("patience", patience.token())
                    .put("provisionalSilenceMs", patience.provisionalSilenceMs())
                    .put("trialCount", trialCount)
                    .put("completeTimestampCount", completeTimestampCount)
                    .put("falseCutInCount", falseCutInCount)
                    .put("falseCutInRate", falseCutInRate)
                    .put("firstAudioP50Ms", firstAudioP50Ms)
                    .put("firstAudioP95Ms", firstAudioP95Ms)
                    .put("withinP50Target", withinP50Target)
                    .put("withinP95Target", withinP95Target)
                    .put("withinCutInTarget", withinCutInTarget);
        }
    }

    /** Immutable M1-VOICE-01 evaluation report. */
    public record Report(
            int totalTrials,
            boolean allTaskRecordsHaveTimestamps,
            boolean latencyTargetsGated,
            boolean longPatienceNoWorseThanStandard,
            boolean passesSmokeGate,
            List<PatienceStats> perPatience) {
        public Report {
            perPatience = List.copyOf(perPatience);
        }

        public JSONObject toJson() {
            try {
                JSONArray levels = new JSONArray();
                for (PatienceStats ps : perPatience) {
                    levels.put(ps.toJson());
                }
                return new JSONObject()
                        .put("schema", SCHEMA)
                        .put("test", TEST_ID)
                        .put("totalTrials", totalTrials)
                        .put("allTaskRecordsHaveTimestamps", allTaskRecordsHaveTimestamps)
                        .put("latencyTargetsGated", latencyTargetsGated)
                        .put("longPatienceNoWorseThanStandard", longPatienceNoWorseThanStandard)
                        .put("passesSmokeGate", passesSmokeGate)
                        .put("targetFirstAudioP50Ms", TARGET_FIRST_AUDIO_P50_MS)
                        .put("targetFirstAudioP50StretchMs", TARGET_FIRST_AUDIO_P50_STRETCH_MS)
                        .put("targetFirstAudioP95Ms", TARGET_FIRST_AUDIO_P95_MS)
                        .put("targetMaxFalseCutInRate", TARGET_MAX_FALSE_CUT_IN_RATE)
                        .put("perPatience", levels);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private final Consumer<Map<String, Object>> audit;
    private final List<UtteranceTrial> trials = new ArrayList<>();

    public TurnTimingEvaluator(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** Records one lane-L5 utterance trial and emits a token-only audit event outside the lock. */
    public void record(UtteranceTrial trial) {
        Objects.requireNonNull(trial, "trial");
        synchronized (this) {
            trials.add(trial);
        }
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", EVENT_TRIAL);
        ev.put("trialId", trial.trialId());
        ev.put("patience", trial.patience().token());
        ev.put("hasAllTimestamps", trial.hasAllTimestamps());
        ev.put("firstAudioLatencyMs", trial.firstAudioLatencyMs());
        ev.put("falseCutIn", trial.falseCutIn());
        audit.accept(Collections.unmodifiableMap(ev));
    }

    /** Computes the immutable M1-VOICE-01 report over all recorded trials. */
    public synchronized Report report() {
        Map<PatienceLevel, List<UtteranceTrial>> grouped = new EnumMap<>(PatienceLevel.class);
        boolean allTimestamps = !trials.isEmpty();

        for (UtteranceTrial t : trials) {
            grouped.computeIfAbsent(t.patience(), k -> new ArrayList<>()).add(t);
            if (!t.hasAllTimestamps()) {
                allTimestamps = false;
            }
        }

        List<PatienceStats> statsList = new ArrayList<>();
        PatienceStats standardStats = null;
        PatienceStats longStats = null;

        for (PatienceLevel level : PatienceLevel.values()) {
            List<UtteranceTrial> bucket = grouped.get(level);
            if (bucket == null || bucket.isEmpty()) {
                continue;
            }
            int complete = 0;
            int cutIns = 0;
            List<Long> firstAudioLatencies = new ArrayList<>(bucket.size());
            for (UtteranceTrial t : bucket) {
                if (t.hasAllTimestamps()) {
                    complete++;
                    firstAudioLatencies.add(t.firstAudioLatencyMs());
                }
                if (t.falseCutIn()) {
                    cutIns++;
                }
            }
            double cutInRate = (double) cutIns / bucket.size();
            double p50 = percentile(firstAudioLatencies, 0.50);
            double p95 = percentile(firstAudioLatencies, 0.95);
            PatienceStats ps = new PatienceStats(
                    level,
                    bucket.size(),
                    complete,
                    cutIns,
                    cutInRate,
                    p50,
                    p95,
                    !firstAudioLatencies.isEmpty() && p50 <= TARGET_FIRST_AUDIO_P50_MS,
                    !firstAudioLatencies.isEmpty() && p95 <= TARGET_FIRST_AUDIO_P95_MS,
                    cutInRate <= TARGET_MAX_FALSE_CUT_IN_RATE);
            statsList.add(ps);
            if (level == PatienceLevel.STANDARD) {
                standardStats = ps;
            } else if (level == PatienceLevel.LONG) {
                longStats = ps;
            }
        }

        // M1-VOICE-01 requires comparing STANDARD and LONG patience: LONG cuts in no more often than STANDARD.
        boolean longNoWorse = standardStats != null
                && longStats != null
                && longStats.falseCutInRate() <= standardStats.falseCutInRate();

        // Decision 31 targets are reported, NOT gated (2026-10-18).
        boolean passes = !trials.isEmpty() && allTimestamps && longNoWorse;

        return new Report(
                trials.size(),
                allTimestamps,
                false,
                longNoWorse,
                passes,
                statsList);
    }

    /** Nearest-rank percentile ({@code p} in {@code (0, 1]}), returning {@code 0.0} when empty. */
    static double percentile(List<Long> values, double p) {
        if (values.isEmpty()) {
            return 0.0;
        }
        if (!Double.isFinite(p) || p <= 0.0 || p > 1.0) {
            throw new IllegalArgumentException("percentile p must be in (0, 1]");
        }
        long[] sorted = new long[values.size()];
        for (int i = 0; i < values.size(); i++) {
            sorted[i] = values.get(i);
        }
        Arrays.sort(sorted);
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        idx = Math.max(0, Math.min(sorted.length - 1, idx));
        return sorted[idx];
    }

    private static void requireToken(String field, String value) {
        Objects.requireNonNull(value, field);
        if (!TOKEN.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be a structured token");
        }
    }
}
