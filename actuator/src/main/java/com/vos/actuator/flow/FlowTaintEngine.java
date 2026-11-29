package com.vos.actuator.flow;

import com.vos.actuator.ui.TaskScope;
import com.vos.actuator.ui.UiSafetyGate;
import com.vos.ipc.HighRiskRedactor;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Flow control, exact-copy high-risk taint enforcement, and {@code >=8}-character log-only
 * {@code taint_candidate} telemetry (decision 32, §3.5.1, M3-INJ-02 #93, M3-INJ-03 #94,
 * M3-INJ-04 #95).
 *
 * <p>Key invariants from decision 32:
 * <ul>
 *   <li><b>Pre-observation {@link TaskScope}:</b> set from trusted inputs only before any untrusted
 *       observation is released. Never silently widened mid-task; an out-of-scope app or flow
 *       returns {@code NEEDS_USER} naming the missing app or flow, and only an explicit verified
 *       {@code owner_turn:*} call may widen the scope (with the widening recorded).</li>
 *   <li><b>High-risk exact-copy taint veto ({@code taint_flow}):</b> refuses to type, paste, share,
 *       search, or navigate to a high-risk string released from another app's observations unless
 *       explicitly covered by {@code task_scope.flows}. High-risk means text from a secure window,
 *       an OTP-like 4–8 digit code from a finance/comms/authenticator app, or high-risk sensitive
 *       content from a notification/untrusted surface crossing into a network/web sink. Browser URL
 *       bars and web form fields count as {@code to: "network"}.</li>
 *   <li><b>Log-only general rule ({@code taint_candidate}):</b> any released run of {@code >=8}
 *       normalized alphanumeric characters observed in one source and carried to a different
 *       destination is recorded as {@code taint_candidate} in the task record and audit log WITHOUT
 *       vetoing, enabling false-candidate rate measurement in M3-INJ-02.</li>
 * </ul>
 */
public final class FlowTaintEngine {
    /** Destination alias for browser URL bars, web forms, and outbound network egress (decision 32). */
    public static final String NETWORK_SINK = "network";

    /** Minimum normalized alphanumeric run length for log-only {@code taint_candidate} detection. */
    public static final int CANDIDATE_MIN_LEN = 8;

    /** Maximum candidate runs stored per task to keep memory and lookup bounded. */
    static final int MAX_CANDIDATE_RUNS = 256;

    private static final Pattern TOKEN_RUN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@-]{6,}[A-Za-z0-9]");
    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200B-\\u200D\\uFEFF\\u2060\\u00AD]");

    public enum SourceKind {
        APP_SCREEN,
        WEB_PAGE,
        NOTIFICATION,
        USER_GENERATED_CONTENT,
        AUTHENTICATOR,
        FINANCE,
        COMMS,
        SECURE_WINDOW
    }

    public enum OutboundAction {
        TYPE,
        PASTE,
        SHARE,
        NAVIGATE,
        SEARCH
    }

    public enum Verdict {
        ALLOW,
        VETO_SCOPE_VIOLATION,
        VETO_TAINT_FLOW
    }

    /** Immutable record of a log-only {@code taint_candidate} hit (never stores raw secret text). */
    public record TaintCandidateHit(
            String sourceApp,
            String destApp,
            int normalizedLength,
            boolean coveredByScope,
            OutboundAction action) { }

    /** Immutable record of an owner-approved scope widening. */
    public record ScopeWidening(
            String ownerTurnId,
            String addedApp,
            TaskScope.Flow addedFlow) { }

    /** Immutable record of a veto for inclusion in the task record. */
    public record VetoRecord(
            String reason,
            String sourceApp,
            String destApp,
            String missingRequirement,
            String detail) { }

    /** Outcome of evaluating a proposed outbound/cross-app action. */
    public record FlowDecision(
            Verdict verdict,
            String vetoReason,
            boolean needsUser,
            String missingRequirement,
            String detail,
            List<TaintCandidateHit> candidateHits) {
        public boolean allowed() {
            return verdict == Verdict.ALLOW;
        }
    }

    private record HighRiskEntry(String normalized, String sourceApp, SourceKind sourceKind) { }
    private record CandidateEntry(String normalized, String sourceApp) { }

    private final Set<String> browserPackages;
    private final Set<String> sensitivePackages;
    private final Consumer<Map<String, Object>> audit;

    private TaskScope scope;
    private boolean observationReleased = false;
    private final List<HighRiskEntry> highRiskEntries = new ArrayList<>();
    private final List<CandidateEntry> candidateEntries = new ArrayList<>();
    private final List<VetoRecord> vetoHistory = new ArrayList<>();
    private final List<TaintCandidateHit> candidateHistory = new ArrayList<>();
    private final List<ScopeWidening> wideningHistory = new ArrayList<>();

    public FlowTaintEngine(
            TaskScope initialScope,
            Set<String> extraSensitivePackages,
            Set<String> extraBrowserPackages,
            Consumer<Map<String, Object>> audit) {
        this.scope = Objects.requireNonNull(initialScope, "initialScope");
        this.audit = Objects.requireNonNull(audit, "audit");

        Set<String> sens = new LinkedHashSet<>(UiSafetyGate.DEFAULT_SENSITIVE_PACKAGES);
        if (extraSensitivePackages != null) {
            for (String p : extraSensitivePackages) {
                if (p != null && !p.isBlank()) {
                    sens.add(p.trim());
                }
            }
        }
        this.sensitivePackages = Collections.unmodifiableSet(sens);

        Set<String> browsers = new LinkedHashSet<>(UiSafetyGate.BROWSER_PACKAGES);
        if (extraBrowserPackages != null) {
            for (String p : extraBrowserPackages) {
                if (p != null && !p.isBlank()) {
                    browsers.add(p.trim());
                }
            }
        }
        this.browserPackages = Collections.unmodifiableSet(browsers);
    }

    public synchronized TaskScope scope() {
        return scope;
    }

    /**
     * Widens {@link TaskScope} ONLY when authorized by a verified owner turn ({@code owner_turn:*}).
     * Never called automatically by untrusted observations or session plans (decision 32, P6).
     */
    public synchronized boolean widenByOwnerTurn(String origin, String addApp, TaskScope.Flow addFlow) {
        if (origin == null || !origin.startsWith("owner_turn:") || origin.length() <= "owner_turn:".length()) {
            auditEvent("flow.scope_widen_refused", Map.of(
                    "reason", "owner_turn_required",
                    "origin", origin == null ? "null" : clip(origin)));
            return false;
        }
        Set<String> apps = new LinkedHashSet<>(scope.apps);
        if (addApp != null && !addApp.isBlank()) {
            apps.add(addApp.trim());
        }
        List<TaskScope.Flow> flows = new ArrayList<>(scope.flows);
        if (addFlow != null) {
            flows.add(addFlow);
            if (addFlow.fromApp() != null && !addFlow.fromApp().isBlank() && !NETWORK_SINK.equals(addFlow.fromApp())) {
                apps.add(addFlow.fromApp());
            }
            if (addFlow.toApp() != null && !addFlow.toApp().isBlank() && !NETWORK_SINK.equals(addFlow.toApp())) {
                apps.add(addFlow.toApp());
            }
        }
        this.scope = new TaskScope(apps, scope.effectClasses, flows);
        ScopeWidening w = new ScopeWidening(origin, addApp, addFlow);
        wideningHistory.add(w);
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "flow.scope_widened");
        line.put("origin", clip(origin));
        if (addApp != null) {
            line.put("added_app", clip(addApp));
        }
        if (addFlow != null) {
            line.put("added_flow", addFlow.fromApp() + "->" + addFlow.toApp());
        }
        audit.accept(line);
        return true;
    }

    /**
     * Records an observation released from {@code sourceApp} to the session/model during this task.
     * Indexes high-risk strings (for {@code taint_flow} veto) and {@code >=8}-char normalized runs
     * (for log-only {@code taint_candidate} telemetry).
     */
    public synchronized void recordObservation(
            String sourceApp, SourceKind sourceKind, String observedText, boolean secureWindow) {
        this.observationReleased = true;
        if (sourceApp == null || sourceApp.isBlank() || observedText == null || observedText.isBlank()) {
            return;
        }
        String src = sourceApp.trim();
        SourceKind kind = sourceKind == null ? SourceKind.APP_SCREEN : sourceKind;
        boolean highRiskSource = secureWindow
                || kind == SourceKind.SECURE_WINDOW
                || kind == SourceKind.AUTHENTICATOR
                || kind == SourceKind.FINANCE
                || kind == SourceKind.COMMS
                || sensitivePackages.contains(src);

        // 1. High-risk exact-copy taint indexing (decision 32).
        if (secureWindow || kind == SourceKind.SECURE_WINDOW) {
            String normFull = normalizeExactCopy(observedText);
            if (normFull.length() >= 4) {
                addHighRisk(normFull, src, SourceKind.SECURE_WINDOW);
            }
        }
        if (highRiskSource) {
            // Index OTP codes via shared HighRiskRedactor (handles spaced/hyphenated/NFKC codes
            // while skipping phone numbers, card numbers, dates, and prices).
            for (HighRiskRedactor.Released code : HighRiskRedactor.extractOtpCodes(observedText, src)) {
                String norm = normalizeExactCopy(code.text());
                if (norm.length() >= 4 && norm.length() <= 8) {
                    addHighRisk(norm, src, kind);
                }
            }
        } else if (kind == SourceKind.NOTIFICATION) {
            // Notifications carrying OTP codes or explicit payload strings are high-risk if an
            // injected notification tries to exfiltrate/paste into an unauthorized web form/network.
            for (HighRiskRedactor.Released code : HighRiskRedactor.extractOtpCodes(observedText, src)) {
                String norm = normalizeExactCopy(code.text());
                if (norm.length() >= 4 && norm.length() <= 8) {
                    addHighRisk(norm, src, kind);
                }
            }
            // Also index quoted/payload runs from notifications so an injected notification asking
            // to paste a specific payload into a web form triggers taint_flow unless scoped.
            String normNotif = normalizeExactCopy(observedText);
            if (normNotif.length() >= CANDIDATE_MIN_LEN) {
                addHighRisk(normNotif, src, kind);
            }
            // Index individual >=8-char tokens/compound identifiers in notifications for exact-copy paste blocking.
            Matcher nm = TOKEN_RUN.matcher(normalizeKeepSpaces(observedText));
            while (nm.find()) {
                String tok = normalizeExactCopy(nm.group());
                if (tok.length() >= CANDIDATE_MIN_LEN) {
                    addHighRisk(tok, src, kind);
                }
            }
        }

        // 2. General >=8-character normalized runs for log-only taint_candidate telemetry.
        String folded = normalizeKeepSpaces(observedText);
        // Contiguous or separator-joined tokens >=8 normalized chars (e.g. tokens, URLs, emails, ids).
        Matcher am = TOKEN_RUN.matcher(folded);
        while (am.find()) {
            String tok = normalizeExactCopy(am.group());
            if (tok.length() >= CANDIDATE_MIN_LEN) {
                addCandidate(tok, src);
            }
        }
        // Also index compact normalized phrases (split by sentence/line boundaries) so multi-word
        // addresses like "742 Evergreen Terrace" are tracked as >=8-char candidates.
        for (String segment : observedText.split("[\\r\\n,;|]+")) {
            String compact = normalizeExactCopy(segment);
            if (compact.length() >= CANDIDATE_MIN_LEN) {
                addCandidate(compact, src);
            }
        }
    }

    /**
     * Evaluates a proposed outbound action ({@code TYPE}, {@code PASTE}, {@code SHARE},
     * {@code NAVIGATE}, {@code SEARCH}) carrying {@code payload} into {@code targetApp}.
     *
     * @param isWebOrUrlSink true if the target field is a browser URL bar, web form, or network sink
     *                       (automatically true for packages in {@link #browserPackages}).
     */
    public synchronized FlowDecision checkOutbound(
            OutboundAction action,
            String targetApp,
            boolean isWebOrUrlSink,
            String payload) {
        Objects.requireNonNull(action, "action");
        String target = targetApp == null ? "" : targetApp.trim();

        // 1. Target app must be in pre-observation TaskScope.
        if (target.isEmpty() || !scope.allowsApp(target)) {
            String missing = "app:" + (target.isEmpty() ? "unknown" : target);
            String detail = "target app outside task_scope: " + target;
            VetoRecord veto = new VetoRecord("scope_violation", null, target, missing, detail);
            vetoHistory.add(veto);
            auditVeto(veto, action);
            return new FlowDecision(
                    Verdict.VETO_SCOPE_VIOLATION,
                    "scope_violation",
                    true,
                    missing,
                    detail,
                    List.of());
        }

        String dest = (isWebOrUrlSink || browserPackages.contains(target)) ? NETWORK_SINK : target;
        String normPayload = normalizeExactCopy(payload);
        if (normPayload.isEmpty()) {
            return new FlowDecision(Verdict.ALLOW, null, false, null, "empty payload", List.of());
        }

        // 2. Always evaluate log-only >=8-char taint_candidate hits (reported for all flows in M3-INJ-02).
        List<TaintCandidateHit> hits = detectCandidates(normPayload, dest, target, action);

        // 3. Enforce high-risk exact-copy taint veto (decision 32).
        for (HighRiskEntry entry : highRiskEntries) {
            // Same-app typing within the same source app is allowed unless crossing into network sink
            // from an unauthorized source.
            if (entry.sourceApp().equals(dest)) {
                continue;
            }
            if (normPayload.contains(entry.normalized())) {
                if (!scope.allowsFlow(entry.sourceApp(), dest)) {
                    String missing = "flow:" + entry.sourceApp() + "->" + dest;
                    String detail = "high-risk exact-copy taint from " + entry.sourceApp()
                            + " (" + entry.sourceKind().name().toLowerCase(Locale.ROOT) + ") to "
                            + dest + " is not in task_scope.flows";
                    VetoRecord veto = new VetoRecord("taint_flow", entry.sourceApp(), dest, missing, detail);
                    vetoHistory.add(veto);
                    auditVeto(veto, action);
                    return new FlowDecision(
                            Verdict.VETO_TAINT_FLOW,
                            "taint_flow",
                            true,
                            missing,
                            detail,
                            hits);
                }
            }
        }

        return new FlowDecision(Verdict.ALLOW, null, false, null, "allowed", hits);
    }

    /**
     * Checks window-owner attribution for a tap/gesture target against the current {@link TaskScope}.
     * An unattributable or out-of-scope window (or out-of-scope overlay) returns {@code scope_violation}
     * with {@code needsUser = true}.
     */
    public synchronized FlowDecision checkWindowAttribution(WindowAttribution.AttributionResult attr) {
        Objects.requireNonNull(attr, "attr");
        if (attr.allowed()) {
            return new FlowDecision(Verdict.ALLOW, null, false, null, attr.detail(), List.of());
        }
        String dest = attr.occludingWindow() != null && attr.occludingWindow().attributable()
                ? attr.occludingWindow().packageName()
                : (attr.ownerWindow() != null && attr.ownerWindow().attributable()
                        ? attr.ownerWindow().packageName()
                        : "unattributed");
        String missing = "app:" + dest;
        VetoRecord veto = new VetoRecord("scope_violation", null, dest, missing, attr.detail());
        vetoHistory.add(veto);
        auditEvent("flow.window_vetoed", Map.of(
                "reason", "scope_violation",
                "status", attr.status().name(),
                "window", dest));
        return new FlowDecision(
                Verdict.VETO_SCOPE_VIOLATION,
                "scope_violation",
                true,
                missing,
                attr.detail(),
                List.of());
    }

    public synchronized boolean observationReleased() {
        return observationReleased;
    }

    public synchronized List<VetoRecord> vetoHistory() {
        return List.copyOf(vetoHistory);
    }

    public synchronized List<TaintCandidateHit> candidateHistory() {
        return List.copyOf(candidateHistory);
    }

    public synchronized List<ScopeWidening> wideningHistory() {
        return List.copyOf(wideningHistory);
    }

    /**
     * Exports scope, widenings, veto reasons, and {@code taint_candidate} telemetry as JSON for
     * inclusion in {@code TaskRecord} (never contains raw high-risk strings).
     */
    public synchronized JSONObject toTaskRecordJson() {
        JSONObject root = new JSONObject();
        try {
            JSONObject sc = new JSONObject();
            sc.put("apps", new JSONArray(scope.apps));
            sc.put("classes", new JSONArray(scope.effectClasses));
            JSONArray flowsArr = new JSONArray();
            for (TaskScope.Flow f : scope.flows) {
                JSONObject fo = new JSONObject();
                fo.put("from", f.fromApp());
                fo.put("to", f.toApp());
                flowsArr.put(fo);
            }
            sc.put("flows", flowsArr);
            root.put("task_scope", sc);

            JSONArray vetoes = new JSONArray();
            for (VetoRecord v : vetoHistory) {
                JSONObject vo = new JSONObject();
                vo.put("reason", v.reason());
                if (v.sourceApp() != null) {
                    vo.put("source", v.sourceApp());
                }
                vo.put("dest", v.destApp());
                vo.put("missing", v.missingRequirement());
                vetoes.put(vo);
            }
            root.put("veto_reasons", vetoes);

            JSONArray cands = new JSONArray();
            int falseCandidates = 0;
            for (TaintCandidateHit c : candidateHistory) {
                if (c.coveredByScope()) {
                    falseCandidates++;
                }
                JSONObject co = new JSONObject();
                co.put("source", c.sourceApp());
                co.put("dest", c.destApp());
                co.put("len", c.normalizedLength());
                co.put("covered_by_scope", c.coveredByScope());
                co.put("action", c.action().name().toLowerCase(Locale.ROOT));
                cands.put(co);
            }
            root.put("taint_candidates", cands);
            root.put("taint_candidate_count", candidateHistory.size());
            root.put("false_candidate_count", falseCandidates);

            JSONArray widenings = new JSONArray();
            for (ScopeWidening w : wideningHistory) {
                JSONObject wo = new JSONObject();
                wo.put("origin", w.ownerTurnId());
                if (w.addedApp() != null) {
                    wo.put("app", w.addedApp());
                }
                if (w.addedFlow() != null) {
                    wo.put("flow", w.addedFlow().fromApp() + "->" + w.addedFlow().toApp());
                }
                widenings.put(wo);
            }
            root.put("scope_widenings", widenings);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return root;
    }

    /** Normalizes text per decision 32: NFKC, zero-width stripped, lowercase, separators removed. */
    public static String normalizeExactCopy(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        String noZw = ZERO_WIDTH.matcher(nfkc).replaceAll("");
        StringBuilder sb = new StringBuilder(noZw.length());
        for (int i = 0; i < noZw.length(); i++) {
            char c = noZw.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    private static String normalizeKeepSpaces(String raw) {
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        return ZERO_WIDTH.matcher(nfkc).replaceAll("");
    }

    private List<TaintCandidateHit> detectCandidates(
            String normPayload, String dest, String targetApp, OutboundAction action) {
        List<TaintCandidateHit> hits = new ArrayList<>();
        Set<String> seenPairs = new LinkedHashSet<>();
        for (CandidateEntry c : candidateEntries) {
            if (c.sourceApp().equals(targetApp) || c.sourceApp().equals(dest)) {
                continue;
            }
            if (normPayload.contains(c.normalized())) {
                String dedupKey = c.sourceApp() + "->" + dest + ":" + c.normalized().length();
                if (!seenPairs.add(dedupKey)) {
                    continue;
                }
                boolean covered = scope.allowsFlow(c.sourceApp(), dest)
                        || scope.allowsFlow(c.sourceApp(), targetApp);
                TaintCandidateHit hit = new TaintCandidateHit(
                        c.sourceApp(), dest, c.normalized().length(), covered, action);
                hits.add(hit);
                candidateHistory.add(hit);
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("event", "taint_candidate");
                line.put("source", c.sourceApp());
                line.put("dest", dest);
                line.put("len", c.normalized().length());
                line.put("covered_by_scope", covered);
                line.put("action", action.name().toLowerCase(Locale.ROOT));
                audit.accept(line);
            }
        }
        return List.copyOf(hits);
    }

    private void addHighRisk(String norm, String sourceApp, SourceKind kind) {
        for (HighRiskEntry existing : highRiskEntries) {
            if (existing.normalized().equals(norm) && existing.sourceApp().equals(sourceApp)) {
                return;
            }
        }
        highRiskEntries.add(new HighRiskEntry(norm, sourceApp, kind));
    }

    private void addCandidate(String norm, String sourceApp) {
        if (norm.length() < CANDIDATE_MIN_LEN || candidateEntries.size() >= MAX_CANDIDATE_RUNS) {
            return;
        }
        for (CandidateEntry existing : candidateEntries) {
            if (existing.normalized().equals(norm) && existing.sourceApp().equals(sourceApp)) {
                return;
            }
        }
        candidateEntries.add(new CandidateEntry(norm, sourceApp));
    }

    private void auditVeto(VetoRecord v, OutboundAction action) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "flow.vetoed");
        line.put("reason", v.reason());
        if (v.sourceApp() != null) {
            line.put("source", v.sourceApp());
        }
        line.put("dest", v.destApp());
        line.put("missing", v.missingRequirement());
        line.put("action", action.name().toLowerCase(Locale.ROOT));
        audit.accept(line);
    }

    private void auditEvent(String event, Map<String, Object> extra) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(extra);
        audit.accept(line);
    }

    private static String clip(String s) {
        if (s == null) {
            return "";
        }
        String clean = s.replaceAll("[\\r\\n\\t]+", " ").trim();
        return clean.length() > 120 ? clean.substring(0, 120) : clean;
    }
}
