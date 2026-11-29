package com.vos.session.vision;

import com.vos.ipc.HighRiskRedactor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;

/**
 * Online adaptive control-list reference evaluator &amp; calibrator (M3-UI-LIST-01, #51, TARGET-PLAN
 * §3.5.1). Runs strictly inside {@code com.vos.session} (0 reference-API calls from the actuator):
 *
 * <ul>
 *   <li><b>Adaptive sampling:</b> raises the sample rate on unseen/changed screens, low-confidence
 *       frames, disagreements, tap failures, and screen-diff surprises; decays toward near-zero on
 *       consecutive agreements; enforces a ModelRouter cost budget cap and always skips
 *       {@code FLAG_SECURE} frames.
 *   <li><b>Blind matching:</b> compares {@code control_detect} / tree controls against a blind
 *       reference list using {@code IoU >= 0.5} <em>and</em> center-in-box (computed outside the
 *       evaluator monitor), accumulating immutable per-{@link ScreenClass} recall, precision, type
 *       accuracy, and label match snapshots.
 *   <li><b>Online adaptation &amp; distrust:</b> disagreements (box, type, or label) and
 *       {@code action_outcome_mismatch} events immediately lower tree trust for that
 *       {@code (app, screenClass, screenSig)} screen, flip repeated-distrust screens to
 *       pixel-first, queue redacted {@link TrainingRecord}s (via both the {@code sensitive} flag
 *       and {@link HighRiskRedactor}), and track time-to-adapt until agreement recovers.
 *   <li><b>Opportunistic adjudication:</b> reference output is never assumed to be ground truth;
 *       adjudication independently tracks accuracy for both our list and the API reference list.
 * </ul>
 */
public final class ControlListReferenceEvaluator {
    public static final double MATCH_IOU_THRESHOLD = 0.5;
    public static final double LOW_CONFIDENCE_THRESHOLD = 0.65;
    public static final double MIN_SAMPLE_RATE = 0.02;
    public static final double AGREEMENT_DECAY = 0.5;
    public static final int DISTRUST_FLIP_STREAK = 2;
    public static final int RECOVERY_AGREE_STREAK = 2;
    public static final int MAX_TRAINING_QUEUE = 256;
    public static final int MAX_TRACKED_SCREENS = 256;

    public enum ScreenClass {
        TREE_COMPLETE, ROW_MERGED, BLIND, GL, DENSE_LIST
    }

    public enum DiffLabel {
        MISSED_CONTROL,
        FALSE_CONTROL,
        TYPE_MISMATCH,
        LABEL_MISMATCH,
        BAD_BOUNDS_FROM_TREE,
        ACTION_OUTCOME_MISMATCH
    }

    public enum Provenance {
        API_REFERENCE, ADJUDICATED, OWNER_LABEL, ACTION_OUTCOME
    }

    public record Box(int left, int top, int right, int bottom) {
        public Box {
            if (right < left || bottom < top) {
                throw new IllegalArgumentException("invalid box: " + left + "," + top + "," + right + "," + bottom);
            }
        }

        public int width() {
            return right - left;
        }

        public int height() {
            return bottom - top;
        }

        public long area() {
            return (long) width() * height();
        }

        public int centerX() {
            return left + width() / 2;
        }

        public int centerY() {
            return top + height() / 2;
        }

        public boolean contains(int x, int y) {
            return x >= left && x <= right && y >= top && y <= bottom;
        }

        public double iou(Box other) {
            if (other == null) {
                return 0.0;
            }
            int ix1 = Math.max(left, other.left);
            int iy1 = Math.max(top, other.top);
            int ix2 = Math.min(right, other.right);
            int iy2 = Math.min(bottom, other.bottom);
            if (ix2 <= ix1 || iy2 <= iy1) {
                return 0.0;
            }
            long inter = (long) (ix2 - ix1) * (iy2 - iy1);
            long union = area() + other.area() - inter;
            return union <= 0 ? 0.0 : (double) inter / union;
        }

        /** Match criterion (#51): IoU >= 0.5 AND center of candidate lies inside reference box. */
        public boolean matchesReference(Box ref) {
            return ref != null && iou(ref) >= MATCH_IOU_THRESHOLD && ref.contains(centerX(), centerY());
        }
    }

    public record Control(String id, String type, String label, Box bounds, double confidence, boolean sensitive) {
        public Control {
            id = id == null ? "" : id;
            type = type == null ? "" : type;
            label = label == null ? "" : label;
            Objects.requireNonNull(bounds, "bounds");
        }

        /** Redacts both explicitly sensitive controls and any high-risk OTP/password/secret patterns. */
        public Control redactedForTraining() {
            if (sensitive) {
                return new Control(id, type, "[redacted]", bounds, confidence, true);
            }
            String safe = redactHighRiskLabel(label);
            return safe.equals(label) ? this : new Control(id, type, safe, bounds, confidence, false);
        }
    }

    private static final java.util.regex.Pattern LABELED_SECRET = java.util.regex.Pattern.compile(
            "(?i)\\b(password|passwd|pwd|passcode|secret|cvv|cvc)(\\s*[:=]\\s*)([^\\s,;]+)");

    private static String redactHighRiskLabel(String label) {
        if (label == null || label.isEmpty()) {
            return "";
        }
        String out = LABELED_SECRET.matcher(label).replaceAll("$1$2[redacted]");
        List<HighRiskRedactor.Released> released = HighRiskRedactor.extractOtpCodes(out, "");
        if (!released.isEmpty()) {
            out = HighRiskRedactor.redact(out, released).text();
        }
        return out;
    }

    public record BoxDiff(DiffLabel label, String detectedId, String referenceId, double iou) { }

    public record FrameComparison(
            String recordId,
            String appPackage,
            ScreenClass screenClass,
            String screenSig,
            int matched,
            int totalDetected,
            int totalReference,
            double recall,
            double precision,
            double typeAccuracy,
            double labelMatchRate,
            boolean agreed,
            boolean pixelFirstActive,
            List<BoxDiff> diffs) { }

    public record TrainingRecord(
            String recordId,
            String appPackage,
            ScreenClass screenClass,
            String screenSig,
            List<Control> treeControls,
            List<Control> referenceControls,
            List<BoxDiff> diffs,
            Provenance provenance,
            boolean confirmed,
            long costMicros,
            long latencyMs) { }

    /** Thread-safe immutable snapshot of cumulative per-{@link ScreenClass} metrics. */
    public record ClassMetrics(
            int frames,
            int matched,
            int totalDetected,
            int totalReference,
            int typeMatches,
            int labelMatches) {
        public double recall() {
            return totalReference == 0 ? 1.0 : (double) matched / totalReference;
        }

        public double precision() {
            return totalDetected == 0 ? 1.0 : (double) matched / totalDetected;
        }

        public double typeAccuracy() {
            return matched == 0 ? 1.0 : (double) typeMatches / matched;
        }

        public double labelMatchRate() {
            return matched == 0 ? 1.0 : (double) labelMatches / matched;
        }
    }

    public record AdjudicationStats(
            int totalAdjudicated,
            int ourCorrect,
            int apiCorrect) {
        public double ourAccuracy() {
            return totalAdjudicated == 0 ? 0.0 : (double) ourCorrect / totalAdjudicated;
        }

        public double apiAccuracy() {
            return totalAdjudicated == 0 ? 0.0 : (double) apiCorrect / totalAdjudicated;
        }
    }

    private record ScreenKey(String appPackage, ScreenClass screenClass, String screenSig) {
        ScreenKey {
            appPackage = appPackage == null ? "" : appPackage;
            screenClass = Objects.requireNonNull(screenClass, "screenClass");
            screenSig = screenSig == null ? "" : screenSig;
        }
    }

    private static final class MutableClassMetrics {
        int frames;
        int matched;
        int totalDetected;
        int totalReference;
        int typeMatches;
        int labelMatches;

        ClassMetrics snapshot() {
            return new ClassMetrics(frames, matched, totalDetected, totalReference, typeMatches, labelMatches);
        }
    }

    private static final class ScreenState {
        double sampleRate = 1.0;
        double trustScore = 1.0;
        int consecutiveDistrust = 0;
        int consecutiveAgreements = 0;
        boolean pixelFirst = false;
        boolean forceNextSample = false;
        int framesSinceDisagreement = -1;
        int lastTimeToAdapt = -1;
    }

    private record CandidatePair(int detIdx, int refIdx, double iou) { }

    private record MatchResult(
            int matched,
            int typeMatches,
            int labelMatches,
            List<BoxDiff> diffs,
            double recall,
            double precision,
            double typeAcc,
            double labelAcc) { }

    private final long budgetCapMicros;
    private final DoubleSupplier rng;
    private final Consumer<Map<String, Object>> audit;
    private final Map<ScreenKey, ScreenState> screenStates = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<ScreenKey, ScreenState> eldest) {
            return size() > MAX_TRACKED_SCREENS;
        }
    };
    private final Map<ScreenClass, MutableClassMetrics> metricsByClass = new EnumMap<>(ScreenClass.class);
    /** Insertion-ordered bounded store: single source of truth for queue & id lookup. */
    private final Map<String, TrainingRecord> trainingRecords = new LinkedHashMap<>(32, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, TrainingRecord> eldest) {
            return size() > MAX_TRAINING_QUEUE;
        }
    };

    private long spentCostMicros;
    private long totalLatencyMs;
    private int sampledFrames;
    private int samplerDecisions;
    private int samplerApproved;
    private int recordSeq;
    private int adjudicatedTotal;
    private int adjudicatedOurCorrect;
    private int adjudicatedApiCorrect;

    public ControlListReferenceEvaluator(long budgetCapMicros, Consumer<Map<String, Object>> audit) {
        this(budgetCapMicros, Math::random, audit);
    }

    public ControlListReferenceEvaluator(
            long budgetCapMicros, DoubleSupplier rng, Consumer<Map<String, Object>> audit) {
        if (budgetCapMicros < 0) {
            throw new IllegalArgumentException("budgetCapMicros must be >= 0");
        }
        this.budgetCapMicros = budgetCapMicros;
        this.rng = Objects.requireNonNull(rng, "rng");
        this.audit = audit == null ? line -> { } : audit;
        for (ScreenClass c : ScreenClass.values()) {
            metricsByClass.put(c, new MutableClassMetrics());
        }
    }

    /**
     * Adaptive live-frame sampler decision (never blocks a tap; called asynchronously on a live
     * frame). Always skips {@code FLAG_SECURE} frames and enforces {@code budgetCapMicros}.
     */
    public synchronized boolean shouldSample(
            String appPackage,
            String screenSig,
            ScreenClass screenClass,
            double minConfidence,
            boolean tapFailed,
            boolean screenDiffSurprise,
            boolean flagSecure,
            long estimatedCostMicros) {
        Objects.requireNonNull(screenClass, "screenClass");
        samplerDecisions++;
        if (flagSecure) {
            return false;
        }
        if (estimatedCostMicros < 0 || estimatedCostMicros > budgetCapMicros - spentCostMicros) {
            return false;
        }
        ScreenKey key = new ScreenKey(appPackage, screenClass, screenSig);
        ScreenState st = screenStates.get(key);
        boolean unseen = st == null;
        if (unseen) {
            st = new ScreenState();
            screenStates.put(key, st);
        }
        boolean triggerHigh = unseen
                || st.forceNextSample
                || minConfidence < LOW_CONFIDENCE_THRESHOLD
                || tapFailed
                || screenDiffSurprise;
        boolean sample;
        if (triggerHigh) {
            st.sampleRate = 1.0;
            st.forceNextSample = false;
            sample = true;
        } else {
            sample = rng.getAsDouble() < st.sampleRate;
        }
        if (sample) {
            samplerApproved++;
        }
        return sample;
    }

    public synchronized double currentSampleRate(String appPackage, ScreenClass screenClass, String screenSig) {
        ScreenState st = screenStates.get(new ScreenKey(appPackage, screenClass, screenSig));
        return st == null ? 1.0 : st.sampleRate;
    }

    public synchronized boolean isPixelFirst(String appPackage, ScreenClass screenClass, String screenSig) {
        ScreenState st = screenStates.get(new ScreenKey(appPackage, screenClass, screenSig));
        return st != null && st.pixelFirst;
    }

    public synchronized int lastTimeToAdapt(String appPackage, ScreenClass screenClass, String screenSig) {
        ScreenState st = screenStates.get(new ScreenKey(appPackage, screenClass, screenSig));
        return st == null ? -1 : st.lastTimeToAdapt;
    }

    /**
     * Compares detected controls against a blind API reference list for one sampled frame,
     * updates per-class metrics, adjusts adaptive sampling and trust online, and queues a
     * redacted {@link TrainingRecord}. Returns null if {@code flagSecure} is true, cost is
     * negative, or cost exceeds remaining budget.
     */
    public FrameComparison evaluateSample(
            String appPackage,
            ScreenClass screenClass,
            String screenSig,
            List<Control> detected,
            List<Control> reference,
            boolean flagSecure,
            long costMicros,
            long latencyMs) {
        Objects.requireNonNull(screenClass, "screenClass");
        if (flagSecure || costMicros < 0) {
            return null;
        }
        List<Control> det = detected == null ? List.of() : List.copyOf(detected);
        List<Control> ref = reference == null ? List.of() : List.copyOf(reference);

        // Run O(n^2 log n) box matching and label redaction outside the monitor so concurrent
        // shouldSample calls on dense screens are never blocked.
        MatchResult m = matchControls(det, ref);
        List<Control> safeDet = new ArrayList<>(det.size());
        for (Control c : det) {
            safeDet.add(c.redactedForTraining());
        }
        List<Control> safeRef = new ArrayList<>(ref.size());
        for (Control c : ref) {
            safeRef.add(c.redactedForTraining());
        }

        boolean agreed = m.diffs.isEmpty()
                || (m.recall >= 0.90 && m.precision >= 0.90 && m.typeAcc >= 0.90 && m.labelAcc >= 0.90);
        long safeLatency = Math.max(0L, latencyMs);
        String pkg = appPackage == null ? "" : appPackage;
        String sig = screenSig == null ? "" : screenSig;

        FrameComparison comparison;
        Map<String, Object> ev;
        synchronized (this) {
            if (costMicros > budgetCapMicros - spentCostMicros) {
                return null;
            }
            spentCostMicros += costMicros;
            totalLatencyMs += safeLatency;
            sampledFrames++;

            MutableClassMetrics cm = metricsByClass.get(screenClass);
            cm.frames++;
            cm.matched += m.matched;
            cm.totalDetected += det.size();
            cm.totalReference += ref.size();
            cm.typeMatches += m.typeMatches;
            cm.labelMatches += m.labelMatches;

            ScreenKey key = new ScreenKey(pkg, screenClass, sig);
            ScreenState st = screenStates.computeIfAbsent(key, k -> new ScreenState());
            if (agreed) {
                st.consecutiveAgreements++;
                st.consecutiveDistrust = 0;
                st.trustScore = Math.min(1.0, st.trustScore + 0.25);
                st.sampleRate = Math.max(MIN_SAMPLE_RATE, st.sampleRate * AGREEMENT_DECAY);
                if (st.framesSinceDisagreement >= 0) {
                    st.framesSinceDisagreement++;
                    if (st.consecutiveAgreements >= RECOVERY_AGREE_STREAK) {
                        st.pixelFirst = false;
                        st.lastTimeToAdapt = st.framesSinceDisagreement;
                        st.framesSinceDisagreement = -1;
                    }
                }
            } else {
                st.consecutiveAgreements = 0;
                st.consecutiveDistrust++;
                st.trustScore = Math.max(0.0, st.trustScore - 0.35);
                st.sampleRate = 1.0;
                st.forceNextSample = true;
                st.framesSinceDisagreement = st.framesSinceDisagreement < 0 ? 0 : st.framesSinceDisagreement + 1;
                if (st.consecutiveDistrust >= DISTRUST_FLIP_STREAK) {
                    st.pixelFirst = true;
                }
            }

            String recId = "cl-" + (++recordSeq);
            TrainingRecord record = new TrainingRecord(
                    recId, pkg, screenClass, sig,
                    Collections.unmodifiableList(safeDet),
                    Collections.unmodifiableList(safeRef),
                    Collections.unmodifiableList(m.diffs),
                    Provenance.API_REFERENCE, false, costMicros, safeLatency);
            trainingRecords.put(recId, record);

            ev = new LinkedHashMap<>();
            ev.put("event", "ui.control_list.sample");
            ev.put("record_id", recId);
            ev.put("app", pkg);
            ev.put("screen_class", screenClass.name());
            ev.put("screen_sig", sig);
            ev.put("recall", m.recall);
            ev.put("precision", m.precision);
            ev.put("type_accuracy", m.typeAcc);
            ev.put("label_match_rate", m.labelAcc);
            ev.put("diffs", m.diffs.size());
            ev.put("agreed", agreed);
            ev.put("pixel_first", st.pixelFirst);
            ev.put("sample_rate", st.sampleRate);
            ev.put("cost_micros", costMicros);
            ev.put("latency_ms", safeLatency);

            comparison = new FrameComparison(
                    recId, pkg, screenClass, sig,
                    m.matched, det.size(), ref.size(), m.recall, m.precision, m.typeAcc, m.labelAcc,
                    agreed, st.pixelFirst, Collections.unmodifiableList(m.diffs));
        }
        audit.accept(ev);
        return comparison;
    }

    /**
     * Records an unexpected action outcome on a tree candidate (M3-DISTRUST-01 / #51 update):
     * lowers tree trust immediately, forces pixel path + reference sampling on the next frames,
     * and queues an {@link DiffLabel#ACTION_OUTCOME_MISMATCH} training record.
     */
    public TrainingRecord recordActionOutcomeMismatch(
            String appPackage, ScreenClass screenClass, String screenSig, Control actedControl) {
        Objects.requireNonNull(screenClass, "screenClass");
        String pkg = appPackage == null ? "" : appPackage;
        String sig = screenSig == null ? "" : screenSig;
        List<Control> tree = actedControl == null ? List.of() : List.of(actedControl.redactedForTraining());
        List<BoxDiff> diffs = List.of(new BoxDiff(
                DiffLabel.ACTION_OUTCOME_MISMATCH,
                actedControl == null ? null : actedControl.id,
                null,
                0.0));

        TrainingRecord record;
        Map<String, Object> ev;
        synchronized (this) {
            ScreenKey key = new ScreenKey(pkg, screenClass, sig);
            ScreenState st = screenStates.computeIfAbsent(key, k -> new ScreenState());
            st.consecutiveAgreements = 0;
            st.consecutiveDistrust++;
            st.trustScore = Math.max(0.0, st.trustScore - 0.5);
            st.sampleRate = 1.0;
            st.forceNextSample = true;
            st.framesSinceDisagreement = st.framesSinceDisagreement < 0 ? 0 : st.framesSinceDisagreement + 1;
            if (st.consecutiveDistrust >= DISTRUST_FLIP_STREAK) {
                st.pixelFirst = true;
            }

            String recId = "cl-" + (++recordSeq);
            record = new TrainingRecord(
                    recId, pkg, screenClass, sig,
                    tree, List.of(), diffs, Provenance.ACTION_OUTCOME, false, 0L, 0L);
            trainingRecords.put(recId, record);

            ev = new LinkedHashMap<>();
            ev.put("event", "ui.control_list.action_mismatch");
            ev.put("record_id", recId);
            ev.put("app", pkg);
            ev.put("screen_class", screenClass.name());
            ev.put("screen_sig", sig);
            ev.put("pixel_first", st.pixelFirst);
        }
        audit.accept(ev);
        return record;
    }

    /**
     * Opportunistic adjudication (2nd API pass or owner label): transitions the record from
     * {@code unconfirmed -> confirmed} and independently updates adjudicated accuracy for both
     * our control list and the API reference list.
     */
    public boolean adjudicate(
            String recordId, boolean ourListCorrect, boolean apiListCorrect, Provenance provenance) {
        Map<String, Object> ev;
        synchronized (this) {
            TrainingRecord existing = trainingRecords.get(recordId);
            if (existing == null || existing.confirmed) {
                return false;
            }
            Provenance prov = provenance == Provenance.OWNER_LABEL ? Provenance.OWNER_LABEL : Provenance.ADJUDICATED;
            TrainingRecord updated = new TrainingRecord(
                    existing.recordId, existing.appPackage, existing.screenClass, existing.screenSig,
                    existing.treeControls, existing.referenceControls, existing.diffs,
                    prov, true, existing.costMicros, existing.latencyMs);
            trainingRecords.put(recordId, updated);
            adjudicatedTotal++;
            if (ourListCorrect) {
                adjudicatedOurCorrect++;
            }
            if (apiListCorrect) {
                adjudicatedApiCorrect++;
            }
            ev = new LinkedHashMap<>();
            ev.put("event", "ui.control_list.adjudicated");
            ev.put("record_id", recordId);
            ev.put("provenance", prov.name());
            ev.put("our_correct", ourListCorrect);
            ev.put("api_correct", apiListCorrect);
        }
        audit.accept(ev);
        return true;
    }

    public synchronized ClassMetrics metrics(ScreenClass screenClass) {
        return metricsByClass.get(Objects.requireNonNull(screenClass, "screenClass")).snapshot();
    }

    public synchronized AdjudicationStats adjudicationStats() {
        return new AdjudicationStats(adjudicatedTotal, adjudicatedOurCorrect, adjudicatedApiCorrect);
    }

    public synchronized List<TrainingRecord> trainingQueue() {
        return List.copyOf(trainingRecords.values());
    }

    public synchronized long spentCostMicros() {
        return spentCostMicros;
    }

    public synchronized double avgCostMicrosPerSample() {
        return sampledFrames == 0 ? 0.0 : (double) spentCostMicros / sampledFrames;
    }

    public synchronized double avgLatencyMsPerSample() {
        return sampledFrames == 0 ? 0.0 : (double) totalLatencyMs / sampledFrames;
    }

    /** Fraction of {@link #shouldSample} calls that approved sampling (always in {@code [0, 1]}). */
    public synchronized double observedSamplingRatio() {
        return samplerDecisions == 0 ? 0.0 : (double) samplerApproved / samplerDecisions;
    }

    private static MatchResult matchControls(List<Control> det, List<Control> ref) {
        boolean[] detUsed = new boolean[det.size()];
        boolean[] refUsed = new boolean[ref.size()];
        List<CandidatePair> pairs = new ArrayList<>();
        for (int d = 0; d < det.size(); d++) {
            for (int r = 0; r < ref.size(); r++) {
                if (det.get(d).bounds.matchesReference(ref.get(r).bounds)) {
                    pairs.add(new CandidatePair(d, r, det.get(d).bounds.iou(ref.get(r).bounds)));
                }
            }
        }
        pairs.sort(Comparator.comparingDouble(CandidatePair::iou).reversed());

        List<BoxDiff> diffs = new ArrayList<>();
        int matched = 0;
        int typeMatches = 0;
        int labelMatches = 0;
        for (CandidatePair p : pairs) {
            if (detUsed[p.detIdx] || refUsed[p.refIdx]) {
                continue;
            }
            detUsed[p.detIdx] = true;
            refUsed[p.refIdx] = true;
            matched++;
            Control dc = det.get(p.detIdx);
            Control rc = ref.get(p.refIdx);
            if (norm(dc.type).equals(norm(rc.type))) {
                typeMatches++;
            } else {
                diffs.add(new BoxDiff(DiffLabel.TYPE_MISMATCH, dc.id, rc.id, p.iou));
            }
            if (norm(dc.label).equals(norm(rc.label))) {
                labelMatches++;
            } else {
                diffs.add(new BoxDiff(DiffLabel.LABEL_MISMATCH, dc.id, rc.id, p.iou));
            }
        }

        // Classify unmatched detections & references: an overlapping detection (IoU > 0, including
        // IoU >= 0.5 whose center fell outside the reference box) with the same non-empty label is
        // recorded as BAD_BOUNDS_FROM_TREE using the highest-IoU candidate.
        for (int r = 0; r < ref.size(); r++) {
            if (refUsed[r]) {
                continue;
            }
            Control rc = ref.get(r);
            String rLabel = norm(rc.label);
            int bestBadIdx = -1;
            double bestBadIou = 0.0;
            if (!rLabel.isEmpty()) {
                for (int d = 0; d < det.size(); d++) {
                    if (detUsed[d]) {
                        continue;
                    }
                    if (!rLabel.equals(norm(det.get(d).label))) {
                        continue;
                    }
                    double iou = det.get(d).bounds.iou(rc.bounds);
                    if (iou > bestBadIou) {
                        bestBadIou = iou;
                        bestBadIdx = d;
                    }
                }
            }
            if (bestBadIdx >= 0) {
                detUsed[bestBadIdx] = true;
                diffs.add(new BoxDiff(DiffLabel.BAD_BOUNDS_FROM_TREE, det.get(bestBadIdx).id, rc.id, bestBadIou));
            } else {
                diffs.add(new BoxDiff(DiffLabel.MISSED_CONTROL, null, rc.id, 0.0));
            }
        }
        for (int d = 0; d < det.size(); d++) {
            if (!detUsed[d]) {
                diffs.add(new BoxDiff(DiffLabel.FALSE_CONTROL, det.get(d).id, null, 0.0));
            }
        }

        double recall = ref.isEmpty() ? 1.0 : (double) matched / ref.size();
        double precision = det.isEmpty() ? 1.0 : (double) matched / det.size();
        double typeAcc = matched == 0 ? 1.0 : (double) typeMatches / matched;
        double labelAcc = matched == 0 ? 1.0 : (double) labelMatches / matched;
        return new MatchResult(matched, typeMatches, labelMatches, diffs, recall, precision, typeAcc, labelAcc);
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
