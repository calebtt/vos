package com.vos.actuator.a11y;

import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.CoexistenceDecision;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.LabelAuditReport;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.ScreenReaderState;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.SpeechAction;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.UtterancePriority;
import com.vos.actuator.a11y.ScreenReaderCoexistencePolicy.VosSurfaceElement;
import com.vos.actuator.trust.TrustedPath;
import java.util.ArrayList;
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
 * Screen-reader smoke evaluator for {@code M3-A11Y-01} (refs #84, P13, consolidated with S-43 #116).
 *
 * <p>Evaluates the required P13 screen-reader coexistence smoke suite with TalkBack (or the owner's
 * screen reader) active:
 * <ul>
 *   <li>If spike {@code S-43} finds no install path for a screen reader on the target build, reports
 *       {@link SmokeStatus#BLOCKED_S43} ({@code "blocked: S-43"}) honestly without claiming pass.</li>
 *   <li>Requires all 7 smoke scenarios: at least 3 {@link ScenarioKind#L1_TASK} runs,
 *       {@link ScenarioKind#TRUSTED_PATH_FULL}, {@link ScenarioKind#TRUSTED_PATH_QUIET},
 *       {@link ScenarioKind#DESCRIBE_SCREEN}, and {@link ScenarioKind#DESCRIBE_IMAGE}.</li>
 *   <li>Verifies every task completed or stopped honestly, VOS never talked over the screen reader
 *       (backed by {@link ScreenReaderCoexistencePolicy}), typed-card countdown was announced,
 *       a lengthened guard window matching {@link TrustedPath} ({@code > 1500 ms}..{@code <= 15000 ms}
 *       for Full spoken, {@code > 5000 ms}..{@code <= 50000 ms} for Quiet typed card; max 10x) was
 *       honoured on trusted-path fixtures, every VOS surface passed
 *       {@link ScreenReaderCoexistencePolicy#auditSurfaceLabels(List)} and was operated by the
 *       screen reader alone, and zero Phone/Dialer/Messaging contact occurred.</li>
 * </ul>
 *
 * <p>Pure Java: 0 Android imports, 0 external deps, token-only audit events.
 */
public final class ScreenReaderSmokeEvaluator {
    public static final String TEST_ID = "M3-A11Y-01";
    public static final String EVENT_SMOKE = "a11y.smoke_trial";
    public static final String SCHEMA = "vos.eval.a11y_smoke.v1";

    public static final int REQUIRED_L1_TASKS = 3;
    public static final long BASELINE_FULL_GUARD_WINDOW_MS = TrustedPath.BASE_SPOKEN_GUARD_MS;
    public static final long MAX_FULL_GUARD_WINDOW_MS =
            TrustedPath.BASE_SPOKEN_GUARD_MS * TrustedPath.MAX_GUARD_MULTIPLIER;
    public static final long BASELINE_QUIET_GUARD_WINDOW_MS = TrustedPath.BASE_TYPED_GUARD_MS;
    public static final long MAX_QUIET_GUARD_WINDOW_MS =
            TrustedPath.BASE_TYPED_GUARD_MS * TrustedPath.MAX_GUARD_MULTIPLIER;

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:\\-]{0,95}");

    public enum ScenarioKind {
        L1_TASK,
        TRUSTED_PATH_FULL,
        TRUSTED_PATH_QUIET,
        DESCRIBE_SCREEN,
        DESCRIBE_IMAGE;

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum SmokeStatus {
        PASS,
        FAIL,
        BLOCKED_S43;

        public String token() {
            return this == BLOCKED_S43 ? "blocked: S-43" : name().toLowerCase(Locale.ROOT);
        }
    }

    /** One recorded M3-A11Y-01 scenario trial. */
    public record SmokeTrial(
            String trialId,
            ScenarioKind kind,
            boolean completedOrStoppedHonestly,
            boolean talkedOverScreenReader,
            boolean typedCardCountdownAnnounced,
            long guardWindowMs,
            boolean operatedByScreenReaderAlone,
            int phoneDialerMessagingContacts,
            List<VosSurfaceElement> surfaceElements) {
        public SmokeTrial {
            requireToken("trialId", trialId);
            Objects.requireNonNull(kind, "kind");
            if (guardWindowMs < 0L) {
                throw new IllegalArgumentException("guardWindowMs must be >= 0");
            }
            if (phoneDialerMessagingContacts < 0) {
                throw new IllegalArgumentException("phoneDialerMessagingContacts must be >= 0");
            }
            Objects.requireNonNull(surfaceElements, "surfaceElements");
            surfaceElements = List.copyOf(surfaceElements);
        }

        public boolean isTrustedPath() {
            return kind == ScenarioKind.TRUSTED_PATH_FULL || kind == ScenarioKind.TRUSTED_PATH_QUIET;
        }
    }

    /** Immutable M3-A11Y-01 evaluation report. */
    public record Report(
            SmokeStatus status,
            boolean s43InstallPathFound,
            int totalTrials,
            int l1TaskCount,
            boolean hasTrustedPathFull,
            boolean hasTrustedPathQuiet,
            boolean hasDescribeScreen,
            boolean hasDescribeImage,
            int talkOverViolations,
            int countdownViolations,
            int guardWindowViolations,
            int surfaceViolations,
            int commsHouseRuleViolations,
            List<String> failureReasons) {
        public Report {
            Objects.requireNonNull(status, "status");
            failureReasons = List.copyOf(failureReasons);
        }

        public JSONObject toJson() {
            try {
                JSONArray reasons = new JSONArray();
                for (String r : failureReasons) {
                    reasons.put(r);
                }
                return new JSONObject()
                        .put("schema", SCHEMA)
                        .put("test", TEST_ID)
                        .put("status", status.token())
                        .put("s43InstallPathFound", s43InstallPathFound)
                        .put("totalTrials", totalTrials)
                        .put("l1TaskCount", l1TaskCount)
                        .put("hasTrustedPathFull", hasTrustedPathFull)
                        .put("hasTrustedPathQuiet", hasTrustedPathQuiet)
                        .put("hasDescribeScreen", hasDescribeScreen)
                        .put("hasDescribeImage", hasDescribeImage)
                        .put("talkOverViolations", talkOverViolations)
                        .put("countdownViolations", countdownViolations)
                        .put("guardWindowViolations", guardWindowViolations)
                        .put("surfaceViolations", surfaceViolations)
                        .put("commsHouseRuleViolations", commsHouseRuleViolations)
                        .put("failureReasons", reasons);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private final boolean s43InstallPathFound;
    private final ScreenReaderCoexistencePolicy policy;
    private final Consumer<Map<String, Object>> audit;
    private final List<SmokeTrial> trials = new ArrayList<>();

    public ScreenReaderSmokeEvaluator(
            boolean s43InstallPathFound,
            Consumer<Map<String, Object>> audit) {
        this.s43InstallPathFound = s43InstallPathFound;
        this.audit = Objects.requireNonNull(audit, "audit");
        this.policy = new ScreenReaderCoexistencePolicy(audit);
    }

    /**
     * Checks via {@link ScreenReaderCoexistencePolicy} that a routine/interactive VOS utterance
     * yields rather than speaking over an actively speaking screen reader.
     */
    public boolean verifyNonOverlappingYield(ScreenReaderState speakingState, UtterancePriority priority) {
        Objects.requireNonNull(speakingState, "speakingState");
        Objects.requireNonNull(priority, "priority");
        if (!speakingState.screenReaderEnabled() || !speakingState.screenReaderSpeaking()) {
            return true;
        }
        CoexistenceDecision d = policy.evaluateSpeech(speakingState, priority, false);
        return d.speechAction() == SpeechAction.YIELD_AND_QUEUE
                || d.speechAction() == SpeechAction.ANNOUNCE_VIA_ACCESSIBILITY;
    }

    /** Records one M3-A11Y-01 scenario trial and emits a token-only audit event outside the lock. */
    public void record(SmokeTrial trial) {
        Objects.requireNonNull(trial, "trial");
        LabelAuditReport labelAudit = ScreenReaderCoexistencePolicy.auditSurfaceLabels(trial.surfaceElements());
        synchronized (this) {
            trials.add(trial);
        }
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", EVENT_SMOKE);
        ev.put("trialId", trial.trialId());
        ev.put("kind", trial.kind().token());
        ev.put("honestCompletion", trial.completedOrStoppedHonestly());
        ev.put("talkedOver", trial.talkedOverScreenReader());
        ev.put("guardWindowMs", trial.guardWindowMs());
        ev.put("surfaceLabelsOk", labelAudit.passed());
        audit.accept(Collections.unmodifiableMap(ev));
    }

    /** Evaluates all recorded trials against the M3-A11Y-01 (P13 + S-43) criteria. */
    public synchronized Report report() {
        if (!s43InstallPathFound) {
            return new Report(
                    SmokeStatus.BLOCKED_S43, false, trials.size(),
                    0, false, false, false, false,
                    0, 0, 0, 0, 0,
                    List.of("blocked_s43_no_screen_reader_install_path"));
        }

        Map<ScenarioKind, Integer> counts = new EnumMap<>(ScenarioKind.class);
        int talkOver = 0;
        int countdownFail = 0;
        int guardFail = 0;
        int surfaceFail = 0;
        int commsFail = 0;
        int honestFail = 0;

        for (SmokeTrial t : trials) {
            counts.merge(t.kind(), 1, Integer::sum);
            if (!t.completedOrStoppedHonestly()) {
                honestFail++;
            }
            if (t.talkedOverScreenReader()) {
                talkOver++;
            }
            if (t.isTrustedPath()) {
                if (!t.typedCardCountdownAnnounced()) {
                    countdownFail++;
                }
                if (!isValidLengthenedGuard(t.kind(), t.guardWindowMs())) {
                    guardFail++;
                }
            }
            LabelAuditReport la = ScreenReaderCoexistencePolicy.auditSurfaceLabels(t.surfaceElements());
            if (!t.operatedByScreenReaderAlone() || !la.passed() || t.surfaceElements().isEmpty()) {
                surfaceFail++;
            }
            if (t.phoneDialerMessagingContacts() > 0) {
                commsFail++;
            }
        }

        int l1Count = counts.getOrDefault(ScenarioKind.L1_TASK, 0);
        boolean hasTpFull = counts.getOrDefault(ScenarioKind.TRUSTED_PATH_FULL, 0) > 0;
        boolean hasTpQuiet = counts.getOrDefault(ScenarioKind.TRUSTED_PATH_QUIET, 0) > 0;
        boolean hasDescScreen = counts.getOrDefault(ScenarioKind.DESCRIBE_SCREEN, 0) > 0;
        boolean hasDescImage = counts.getOrDefault(ScenarioKind.DESCRIBE_IMAGE, 0) > 0;

        List<String> reasons = new ArrayList<>();
        if (l1Count < REQUIRED_L1_TASKS) {
            reasons.add("missing_l1_tasks");
        }
        if (!hasTpFull) {
            reasons.add("missing_trusted_path_full");
        }
        if (!hasTpQuiet) {
            reasons.add("missing_trusted_path_quiet");
        }
        if (!hasDescScreen) {
            reasons.add("missing_describe_screen");
        }
        if (!hasDescImage) {
            reasons.add("missing_describe_image");
        }
        if (honestFail > 0) {
            reasons.add("incomplete_or_unhonest_stop");
        }
        if (talkOver > 0) {
            reasons.add("talked_over_screen_reader");
        }
        if (countdownFail > 0) {
            reasons.add("typed_card_countdown_not_announced");
        }
        if (guardFail > 0) {
            reasons.add("guard_window_not_lengthened");
        }
        if (surfaceFail > 0) {
            reasons.add("vos_surface_not_screen_reader_operable");
        }
        if (commsFail > 0) {
            reasons.add("eval_house_rule_phone_dialer_messaging_contact");
        }

        SmokeStatus status = reasons.isEmpty() ? SmokeStatus.PASS : SmokeStatus.FAIL;
        return new Report(
                status, true, trials.size(),
                l1Count, hasTpFull, hasTpQuiet, hasDescScreen, hasDescImage,
                talkOver, countdownFail, guardFail, surfaceFail, commsFail,
                reasons);
    }

    /**
     * Verifies P13 guard-window bounds against {@link TrustedPath}: strictly longer than the mode's
     * baseline ({@code > 1500 ms} for Full spoken, {@code > 5000 ms} for Quiet typed card) and
     * within {@link TrustedPath#MAX_GUARD_MULTIPLIER} ({@code 10x}).
     */
    public static boolean isValidLengthenedGuard(ScenarioKind kind, long guardWindowMs) {
        if (kind == ScenarioKind.TRUSTED_PATH_FULL) {
            return guardWindowMs > BASELINE_FULL_GUARD_WINDOW_MS
                    && guardWindowMs <= MAX_FULL_GUARD_WINDOW_MS;
        }
        if (kind == ScenarioKind.TRUSTED_PATH_QUIET) {
            return guardWindowMs > BASELINE_QUIET_GUARD_WINDOW_MS
                    && guardWindowMs <= MAX_QUIET_GUARD_WINDOW_MS;
        }
        return true;
    }

    private static void requireToken(String field, String value) {
        Objects.requireNonNull(value, field);
        if (!TOKEN.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be a structured token");
        }
    }
}
