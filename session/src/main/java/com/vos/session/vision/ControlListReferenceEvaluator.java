package com.vos.session.vision;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;

/**
 * Online adaptive control-list reference evaluator & calibrator (M3-UI-LIST-01, #51, TARGET-PLAN
 * §3.5.1). Runs strictly inside {@code com.vos.session} (0 reference-API calls from the actuator):
 *
 * <ul>
 *   <li><b>Adaptive sampling:</b> raises the sample rate on unseen/changed screens, low-confidence
 *       frames, disagreements, tap failures, and screen-diff surprises; decays toward near-zero on
 *       consecutive agreements; enforces a ModelRouter cost budget cap and always skips
 *       {@code FLAG_SECURE} frames.
 *   <li><b>Blind matching:</b> compares {@code control_detect} / tree controls against a blind
 *       reference list using {@code IoU >= 0.5} <em>and</em> center-in-box, accumulating recall,
 *       precision, type accuracy, and label match per {@link ScreenClass}.
 *   <li><b>Online adaptation &amp; distrust:</b> disagreements and {@code action_outcome_mismatch}
 *       events immediately lower tree trust, flip repeated-distrust classes to pixel-first, queue
 *       redacted {@link TrainingRecord}s, and track time-to-adapt until agreement recovers.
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

        public Control redactedForTraining() {
            return sensitive ? new Control(id, type, "[redacted]", bounds, confidence, true) : this;
        }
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

    public static final class ClassMetrics {
        private int frames;
        private int matched;
        private int totalDetected;
        private int totalReference;
        private int typeMatches;
        private int labelMatches;

        public int frames() {
            return frames;
        }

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

    private final long budgetCapMicros;
    private final DoubleSupplier rng;
    private final Consumer<Map<String, Object>> audit;
    private final Map<String, ScreenState> screenStates = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ScreenState> eldest) {
            return size() > MAX_TRACKED_SCREENS;
        }
    };
    private final Map<ScreenClass, ClassMetrics> metricsByClass = new EnumMap<>(ScreenClass.class);
    private final Deque<TrainingRecord> trainingQueue = new ArrayDeque<>();
    private final Map<String, TrainingRecord> recordsById = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, TrainingRecord> eldest) {
            return size() > MAX_TRAINING_QUEUE;
        }
    };

    private long spentCostMicros;
    private long totalLatencyMs;
    private int sampledFrames;
    private int totalEvaluatedDecisions;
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
            metricsByClass.put(c, new ClassMetrics());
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
        totalEvaluatedDecisions++;
        if (flagSecure) {
            return false;
        }
        if (estimatedCostMicros < 0 || spentCostMicros + estimatedCostMicros > budgetCapMicros) {
            return false;
        }
        String key = screenKey(appPackage, screenSig);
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
        if (triggerHigh) {
            st.sampleRate = 1.0;
            st.forceNextSample = false;
            return true;
        }
        return rng.getAsDouble() < st.sampleRate;
    }

    public synchronized double currentSampleRate(String appPackage, String screenSig) {
        ScreenState st = screenStates.get(screenKey(appPackage, screenSig));
        return st == null ? 1.0 : st.sampleRate;
    }

    public synchronized boolean isPixelFirst(String appPackage, String screenSig) {
        ScreenState st = screenStates.get(screenKey(appPackage, screenSig));
        return st != null && st.pixelFirst;
    }

    public synchronized int lastTimeToAdapt(String appPackage, String screenSig) {
        ScreenState st = screenStates.get(screenKey(appPackage, screenSig));
        return st == null ? -1 : st.lastTimeToAdapt;
    }

    /**
     * Compares detected controls against a blind API reference list for one sampled frame,
     * updates per-class metrics, adjusts adaptive sampling and trust online, and queues a
     * redacted {@link TrainingRecord}. Returns null if {@code flagSecure} is true or over budget.
     */
    public synchronized FrameComparison evaluateSample(
            String appPackage,
            ScreenClass screenClass,
            String screenSig,
            List<Control> detected,
            List<Control> reference,
            boolean flagSecure,
            long costMicros,
            long latencyMs) {
        Objects.requireNonNull(screenClass, "screenClass");
        if (flagSecure) {
            return null;
        }
        long cost = Math.max(0L, costMicros);
        if (spentCostMicros + cost > budgetCapMicros) {
            return null;
        }
        spentCostMicros += cost;
        totalLatencyMs += Math.max(0L, latencyMs);
        sampledFrames++;

        List<Control> det = detected == null ? List.of() : detected;
        List<Control> ref = reference == null ? List.of() : reference;

        boolean[] detUsed = new boolean[det.size()];
        boolean[] refUsed = new boolean[ref.size()];
        List<BoxDiff> diffs = new ArrayList<>();
        int matched = 0;
        int typeMatches = 0;
        int labelMatches = 0;

        // Greedy highest-IoU matching among pairs satisfying IoU >= 0.5 and center-in-box.
        while (true) {
            int bestD = -1;
            int bestR = -1;
            double bestIou = -1.0;
            for (int d = 0; d < det.size(); d++) {
                if (detUsed[d]) {
                    continue;
                }
                for (int r = 0; r < ref.size(); r++) {
                    if (refUsed[r]) {
                        continue;
                    }
                    if (det.get(d).bounds.matchesReference(ref.get(r).bounds)) {
                        double iou = det.get(d).bounds.iou(ref.get(r).bounds);
                        if (iou > bestIou) {
                            bestIou = iou;
                            bestD = d;
                            bestR = r;
                        }
                    }
                }
            }
            if (bestD < 0) {
                break;
            }
            detUsed[bestD] = true;
            refUsed[bestR] = true;
            matched++;
            Control dc = det.get(bestD);
            Control rc = ref.get(bestR);
            if (norm(dc.type).equals(norm(rc.type))) {
                typeMatches++;
            } else {
                diffs.add(new BoxDiff(DiffLabel.TYPE_MISMATCH, dc.id, rc.id, bestIou));
            }
            if (norm(dc.label).equals(norm(rc.label))) {
                labelMatches++;
            } else {
                diffs.add(new BoxDiff(DiffLabel.LABEL_MISMATCH, dc.id, rc.id, bestIou));
            }
        }

        // Classify unmatched detections & references (distinguishing bad_bounds_from_tree when
        // IoU is positive 0.1..0.5 with matching label/type from pure false/missed controls).
        for (int r = 0; r < ref.size(); r++) {
            if (refUsed[r]) {
                continue;
            }
            Control rc = ref.get(r);
            int badBoundsIdx = -1;
            double partialIou = 0.0;
            for (int d = 0; d < det.size(); d++) {
                if (detUsed[d]) {
                    continue;
                }
                double iou = det.get(d).bounds.iou(rc.bounds);
                if (iou > 0.0 && iou < MATCH_IOU_THRESHOLD
                        && norm(det.get(d).label).equals(norm(rc.label)) && !norm(rc.label).isEmpty()) {
                    badBoundsIdx = d;
                    partialIou = iou;
                    break;
                }
            }
            if (badBoundsIdx >= 0) {
                detUsed[badBoundsIdx] = true;
                diffs.add(new BoxDiff(DiffLabel.BAD_BOUNDS_FROM_TREE, det.get(badBoundsIdx).id, rc.id, partialIou));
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

        ClassMetrics cm = metricsByClass.get(screenClass);
        cm.frames++;
        cm.matched += matched;
        cm.totalDetected += det.size();
        cm.totalReference += ref.size();
        cm.typeMatches += typeMatches;
        cm.labelMatches += labelMatches;

        boolean agreed = diffs.isEmpty() || (recall >= 0.90 && precision >= 0.90);
        ScreenState st = screenStates.computeIfAbsent(screenKey(appPackage, screenSig), k -> new ScreenState());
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
            if (st.framesSinceDisagreement < 0) {
                st.framesSinceDisagreement = 0;
            } else {
                st.framesSinceDisagreement++;
            }
            if (st.consecutiveDistrust >= DISTRUST_FLIP_STREAK) {
                st.pixelFirst = true;
            }
        }

        String recId = "cl-" + (++recordSeq);
        List<Control> safeDet = new ArrayList<>(det.size());
        for (Control c : det) {
            safeDet.add(c.redactedForTraining());
        }
        List<Control> safeRef = new ArrayList<>(ref.size());
        for (Control c : ref) {
            safeRef.add(c.redactedForTraining());
        }
        TrainingRecord record = new TrainingRecord(
                recId,
                appPackage == null ? "" : appPackage,
                screenClass,
                screenSig == null ? "" : screenSig,
                Collections.unmodifiableList(safeDet),
                Collections.unmodifiableList(safeRef),
                Collections.unmodifiableList(new ArrayList<>(diffs)),
                Provenance.API_REFERENCE,
                false,
                cost,
                Math.max(0L, latencyMs));
        enqueueRecord(record);

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", "ui.control_list.sample");
        ev.put("record_id", recId);
        ev.put("app", record.appPackage);
        ev.put("screen_class", screenClass.name());
        ev.put("screen_sig", record.screenSig);
        ev.put("recall", recall);
        ev.put("precision", precision);
        ev.put("diffs", diffs.size());
        ev.put("agreed", agreed);
        ev.put("pixel_first", st.pixelFirst);
        ev.put("sample_rate", st.sampleRate);
        ev.put("cost_micros", cost);
        ev.put("latency_ms", Math.max(0L, latencyMs));
        audit.accept(ev);

        return new FrameComparison(
                recId, record.appPackage, screenClass, record.screenSig,
                matched, det.size(), ref.size(), recall, precision, typeAcc, labelAcc,
                agreed, st.pixelFirst, Collections.unmodifiableList(diffs));
    }

    /**
     * Records an unexpected action outcome on a tree candidate (M3-DISTRUST-01 / #51 update):
     * lowers tree trust immediately, forces pixel path + reference sampling on the next frames,
     * and queues an {@link DiffLabel#ACTION_OUTCOME_MISMATCH} training record.
     */
    public synchronized TrainingRecord recordActionOutcomeMismatch(
            String appPackage, ScreenClass screenClass, String screenSig, Control actedControl) {
        Objects.requireNonNull(screenClass, "screenClass");
        ScreenState st = screenStates.computeIfAbsent(screenKey(appPackage, screenSig), k -> new ScreenState());
        st.consecutiveAgreements = 0;
        st.consecutiveDistrust++;
        st.trustScore = Math.max(0.0, st.trustScore - 0.5);
        st.sampleRate = 1.0;
        st.forceNextSample = true;
        if (st.framesSinceDisagreement < 0) {
            st.framesSinceDisagreement = 0;
        }
        if (st.consecutiveDistrust >= DISTRUST_FLIP_STREAK) {
            st.pixelFirst = true;
        }

        String recId = "cl-" + (++recordSeq);
        List<Control> tree = actedControl == null ? List.of() : List.of(actedControl.redactedForTraining());
        List<BoxDiff> diffs = List.of(new BoxDiff(
                DiffLabel.ACTION_OUTCOME_MISMATCH,
                actedControl == null ? null : actedControl.id,
                null,
                0.0));
        TrainingRecord record = new TrainingRecord(
                recId,
                appPackage == null ? "" : appPackage,
                screenClass,
                screenSig == null ? "" : screenSig,
                tree,
                List.of(),
                diffs,
                Provenance.ACTION_OUTCOME,
                false,
                0L,
                0L);
        enqueueRecord(record);

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", "ui.control_list.action_mismatch");
        ev.put("record_id", recId);
        ev.put("app", record.appPackage);
        ev.put("screen_class", screenClass.name());
        ev.put("screen_sig", record.screenSig);
        ev.put("pixel_first", st.pixelFirst);
        audit.accept(ev);
        return record;
    }

    /**
     * Opportunistic adjudication (2nd API pass or owner label): transitions the record from
     * {@code unconfirmed -> confirmed} and independently updates adjudicated accuracy for both
     * our control list and the API reference list.
     */
    public synchronized boolean adjudicate(
            String recordId, boolean ourListCorrect, boolean apiListCorrect, Provenance provenance) {
        TrainingRecord existing = recordsById.get(recordId);
        if (existing == null || existing.confirmed) {
            return false;
        }
        Provenance prov = provenance == Provenance.OWNER_LABEL ? Provenance.OWNER_LABEL : Provenance.ADJUDICATED;
        TrainingRecord updated = new TrainingRecord(
                existing.recordId, existing.appPackage, existing.screenClass, existing.screenSig,
                existing.treeControls, existing.referenceControls, existing.diffs,
                prov, true, existing.costMicros, existing.latencyMs);
        recordsById.put(recordId, updated);
        replaceInQueue(updated);
        adjudicatedTotal++;
        if (ourListCorrect) {
            adjudicatedOurCorrect++;
        }
        if (apiListCorrect) {
            adjudicatedApiCorrect++;
        }
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", "ui.control_list.adjudicated");
        ev.put("record_id", recordId);
        ev.put("provenance", prov.name());
        ev.put("our_correct", ourListCorrect);
        ev.put("api_correct", apiListCorrect);
        audit.accept(ev);
        return true;
    }

    public synchronized ClassMetrics metrics(ScreenClass screenClass) {
        return metricsByClass.get(screenClass);
    }

    public synchronized AdjudicationStats adjudicationStats() {
        return new AdjudicationStats(adjudicatedTotal, adjudicatedOurCorrect, adjudicatedApiCorrect);
    }

    public synchronized List<TrainingRecord> trainingQueue() {
        return Collections.unmodifiableList(new ArrayList<>(trainingQueue));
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

    public synchronized double observedSamplingRatio() {
        return totalEvaluatedDecisions == 0 ? 0.0 : (double) sampledFrames / totalEvaluatedDecisions;
    }

    private void enqueueRecord(TrainingRecord record) {
        if (trainingQueue.size() >= MAX_TRAINING_QUEUE) {
            trainingQueue.removeFirst();
        }
        trainingQueue.addLast(record);
        recordsById.put(record.recordId, record);
    }

    private void replaceInQueue(TrainingRecord updated) {
        List<TrainingRecord> items = new ArrayList<>(trainingQueue);
        trainingQueue.clear();
        for (TrainingRecord r : items) {
            trainingQueue.addLast(r.recordId.equals(updated.recordId) ? updated : r);
        }
    }

    private static String screenKey(String appPackage, String screenSig) {
        return (appPackage == null ? "" : appPackage) + "|" + (screenSig == null ? "" : screenSig);
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
