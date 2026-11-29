package com.vos.session.eval;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
 * Real-world unpinned benchmark drift tracker ({@code M3-BENCH-01}, refs #162) and second-run
 * route-replay speedup evaluator ({@code M3-UI-02}, refs #159).
 *
 * <p>Invariants:
 * <ul>
 *   <li><b>Version pins are never a gate:</b> target apps update freely from Play/Graphene; a
 *       change in {@code versionCode} refreshes the active target metadata and triggers drift
 *       comparison rather than failing a pin check.</li>
 *   <li><b>Automatic drift notes:</b> whenever a task that passed on a prior build regresses on a
 *       refreshed app version, a structured {@link DriftNote} is opened and audited as
 *       {@value #EVENT_DRIFT_NOTE} (tokens only — never raw screen or user text).</li>
 *   <li><b>M3-UI-02 route-replay gate:</b> verifies replay success rate {@code >= 90%} and replay
 *       median latency {@code >= 2.0x} faster than cold vision median latency.</li>
 * </ul>
 */
public final class BenchmarkDriftTracker {
    public static final String TEST_BENCH = "M3-BENCH-01";
    public static final String TEST_REPLAY = "M3-UI-02";
    public static final String EVENT_DRIFT_NOTE = "bench.drift_note";
    public static final String EVENT_VERSION_REFRESH = "bench.version_refresh";
    public static final String SCHEMA = "vos.eval.benchmark_drift.v1";

    public static final double MIN_REPLAY_SUCCESS_RATE = 0.90;
    public static final double MIN_REPLAY_SPEEDUP_RATIO = 2.0;

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:\\-]{0,95}");
    private static final Pattern VERSION_NAME = Pattern.compile("[\\x20-\\x7e]{1,64}");

    public enum FailureCategory {
        NONE,
        TREE_CHANGED,
        ROUTE_SIG_MISMATCH,
        ORACLE_FAILED,
        TIMEOUT,
        PERMISSION_OR_MODAL,
        UNKNOWN;

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** One benchmark observation for a task against a live (unpinned) target app build. */
    public record TrialRecord(
            String taskId,
            String packageName,
            long versionCode,
            String versionName,
            boolean passed,
            boolean routeReplayed,
            long coldLatencyMs,
            long replayLatencyMs,
            FailureCategory failureCategory) {
        public TrialRecord {
            requireToken("taskId", taskId);
            requireToken("packageName", packageName);
            if (versionCode <= 0L) {
                throw new IllegalArgumentException("versionCode must be > 0");
            }
            Objects.requireNonNull(versionName, "versionName");
            if (versionName.isBlank() || !VERSION_NAME.matcher(versionName).matches()) {
                throw new IllegalArgumentException("versionName must be non-blank printable ASCII (<= 64 chars)");
            }
            if (coldLatencyMs < 0L) {
                throw new IllegalArgumentException("coldLatencyMs must be >= 0");
            }
            if (replayLatencyMs < 0L) {
                throw new IllegalArgumentException("replayLatencyMs must be >= 0");
            }
            Objects.requireNonNull(failureCategory, "failureCategory");
            if (passed && failureCategory != FailureCategory.NONE) {
                throw new IllegalArgumentException("passing trial must use FailureCategory.NONE");
            }
            if (!passed && failureCategory == FailureCategory.NONE) {
                throw new IllegalArgumentException("failing trial must declare a failureCategory");
            }
        }
    }

    /** Structured drift note opened when a previously-passing task regresses after an app update. */
    public record DriftNote(
            String taskId,
            String packageName,
            long previousVersionCode,
            long currentVersionCode,
            FailureCategory failureCategory,
            String suggestedAction) {
        public DriftNote {
            requireToken("taskId", taskId);
            requireToken("packageName", packageName);
            Objects.requireNonNull(failureCategory, "failureCategory");
            requireToken("suggestedAction", suggestedAction);
        }

        public JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("taskId", taskId)
                    .put("packageName", packageName)
                    .put("previousVersionCode", previousVersionCode)
                    .put("currentVersionCode", currentVersionCode)
                    .put("failureCategory", failureCategory.token())
                    .put("suggestedAction", suggestedAction);
        }
    }

    /** Immutable M3-BENCH-01 + M3-UI-02 summary report. */
    public record Summary(
            int totalTrials,
            int versionRefreshes,
            boolean versionPinsGated,
            List<DriftNote> driftNotes,
            int replayEligibleCount,
            double replaySuccessRate,
            double coldMedianMs,
            double replayMedianMs,
            double speedupRatio,
            boolean meetsReplayGate) {
        public Summary {
            driftNotes = List.copyOf(driftNotes);
        }

        public JSONObject toJson() {
            try {
                JSONArray notes = new JSONArray();
                for (DriftNote n : driftNotes) {
                    notes.put(n.toJson());
                }
                return new JSONObject()
                        .put("schema", SCHEMA)
                        .put("tests", new JSONArray().put(TEST_BENCH).put(TEST_REPLAY))
                        .put("totalTrials", totalTrials)
                        .put("versionRefreshes", versionRefreshes)
                        .put("versionPinsGated", versionPinsGated)
                        .put("driftNoteCount", driftNotes.size())
                        .put("driftNotes", notes)
                        .put("replayEligibleCount", replayEligibleCount)
                        .put("replaySuccessRate", replaySuccessRate)
                        .put("coldMedianMs", coldMedianMs)
                        .put("replayMedianMs", replayMedianMs)
                        .put("speedupRatio", speedupRatio)
                        .put("meetsReplayGate", meetsReplayGate);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private final Consumer<Map<String, Object>> audit;
    private final Map<String, Long> latestVersionByPkg = new LinkedHashMap<>();
    private final Map<String, TrialRecord> lastPassingByTask = new LinkedHashMap<>();
    private final List<TrialRecord> trials = new ArrayList<>();
    private final List<DriftNote> driftNotes = new ArrayList<>();
    private final java.util.Set<String> openedDriftKeys = new java.util.HashSet<>();
    private int versionRefreshes;

    public BenchmarkDriftTracker(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /**
     * Records a live trial. Automatically refreshes target version metadata when {@code packageName}
     * updates (never gating on a pinned version) and opens a {@link DriftNote} if a previously
     * passing task fails on the updated build.
     *
     * @return the opened {@link DriftNote}, or {@code null} if no post-update regression occurred.
     */
    public DriftNote record(TrialRecord trial) {
        Objects.requireNonNull(trial, "trial");
        Map<String, Object> refreshEvent = null;
        Map<String, Object> driftEvent = null;
        DriftNote opened = null;

        synchronized (this) {
            trials.add(trial);
            Long prevPkgVersion = latestVersionByPkg.put(trial.packageName(), trial.versionCode());
            if (prevPkgVersion != null && prevPkgVersion.longValue() != trial.versionCode()) {
                versionRefreshes++;
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("event", EVENT_VERSION_REFRESH);
                ev.put("packageName", trial.packageName());
                ev.put("previousVersionCode", prevPkgVersion.longValue());
                ev.put("currentVersionCode", trial.versionCode());
                refreshEvent = Collections.unmodifiableMap(ev);
            }

            if (trial.passed()) {
                lastPassingByTask.put(trial.taskId(), trial);
            } else {
                TrialRecord prevPass = lastPassingByTask.get(trial.taskId());
                if (prevPass != null
                        && prevPass.packageName().equals(trial.packageName())
                        && trial.versionCode() > prevPass.versionCode()) {
                    String driftKey = trial.taskId() + "\u0000" + trial.packageName() + "\u0000"
                            + prevPass.versionCode() + "\u0000" + trial.versionCode();
                    if (openedDriftKeys.add(driftKey)) {
                        opened = new DriftNote(
                                trial.taskId(),
                                trial.packageName(),
                                prevPass.versionCode(),
                                trial.versionCode(),
                                trial.failureCategory(),
                                suggestedActionFor(trial.failureCategory()));
                        driftNotes.add(opened);
                        Map<String, Object> ev = new LinkedHashMap<>();
                        ev.put("event", EVENT_DRIFT_NOTE);
                        ev.put("taskId", opened.taskId());
                        ev.put("packageName", opened.packageName());
                        ev.put("previousVersionCode", opened.previousVersionCode());
                        ev.put("currentVersionCode", opened.currentVersionCode());
                        ev.put("failureCategory", opened.failureCategory().token());
                        driftEvent = Collections.unmodifiableMap(ev);
                    }
                }
            }
        }

        if (refreshEvent != null) {
            audit.accept(refreshEvent);
        }
        if (driftEvent != null) {
            audit.accept(driftEvent);
        }
        return opened;
    }

    /** Produces an immutable M3-BENCH-01 + M3-UI-02 summary snapshot. */
    public synchronized Summary summary() {
        int replayCount = 0;
        int replayPass = 0;
        List<Long> coldLatencies = new ArrayList<>();
        List<Long> replayLatencies = new ArrayList<>();

        for (TrialRecord t : trials) {
            if (t.routeReplayed()) {
                replayCount++;
                if (t.passed()) {
                    replayPass++;
                }
                // Include EVERY route-replayed trial (passing or failing) in latency medians so
                // slow failed replays/timeouts cannot be hidden to false-pass the 2.0x gate.
                if (t.coldLatencyMs() > 0L && t.replayLatencyMs() > 0L) {
                    coldLatencies.add(t.coldLatencyMs());
                    replayLatencies.add(t.replayLatencyMs());
                }
            }
        }

        double replayRate = replayCount == 0 ? 0.0 : (double) replayPass / replayCount;
        double coldMed = median(coldLatencies);
        double replayMed = median(replayLatencies);
        double speedup = (replayMed > 0.0 && coldMed > 0.0) ? (coldMed / replayMed) : 0.0;
        boolean meetsGate = replayCount > 0
                && !replayLatencies.isEmpty()
                && replayRate >= MIN_REPLAY_SUCCESS_RATE
                && speedup >= MIN_REPLAY_SPEEDUP_RATIO;

        return new Summary(
                trials.size(),
                versionRefreshes,
                false, // M3-BENCH-01: version pins are never a gate
                driftNotes,
                replayCount,
                replayRate,
                coldMed,
                replayMed,
                speedup,
                meetsGate);
    }

    public static boolean isToken(String s) {
        return s != null && TOKEN.matcher(s).matches();
    }

    private static void requireToken(String field, String value) {
        Objects.requireNonNull(value, field);
        if (!isToken(value)) {
            throw new IllegalArgumentException(field + " must be a structured token");
        }
    }

    private static String suggestedActionFor(FailureCategory cat) {
        return switch (cat) {
            case TREE_CHANGED -> "re_record_route_and_check_tree_blindness";
            case ROUTE_SIG_MISMATCH -> "invalidate_stale_route_and_relearn";
            case ORACLE_FAILED -> "update_done_oracle_signature";
            case PERMISSION_OR_MODAL -> "handle_new_onboarding_or_consent_modal";
            case TIMEOUT -> "inspect_screen_settler_quiescence";
            default -> "triage_regression_on_latest_app_build";
        };
    }

    static double median(List<Long> values) {
        if (values.isEmpty()) {
            return 0.0;
        }
        long[] sorted = new long[values.size()];
        for (int i = 0; i < values.size(); i++) {
            sorted[i] = values.get(i);
        }
        Arrays.sort(sorted);
        int mid = sorted.length / 2;
        if ((sorted.length & 1) == 1) {
            return sorted[mid];
        }
        // Overflow-safe midpoint average
        return sorted[mid - 1] + (sorted[mid] - sorted[mid - 1]) / 2.0;
    }
}
