package com.vos.actuator.ui;

import java.text.Normalizer;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Actuator safety gate for computer-use actions (decisions 22, 32, 33, §5.5, §9 Q23).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Paused mode ({@code mode_paused}) and audit-writable fail-closed check (#340).
 *   <li>Blocked system surfaces (keyguard/PIN/bouncer, PermissionController, VOS Settings & chat,
 *       Android security/privacy dialogs) → {@code blocked_area}.
 *   <li>Pre-observation {@link TaskScope} and window-owner attribution → {@code scope_violation}.
 *   <li>Exact-copy normalized high-risk taint (4–8 digit OTP codes from finance/comms/authenticator
 *       apps, decision 32) typed/shared across an unauthorized flow → {@code taint_flow}.
 *   <li>Commit-button detection (§5.5 step 1: lexicon + finance/comms announce-every-commit) →
 *       {@code owner_absent} if owner is not present, else {@code needs_confirmation}.
 * </ul>
 */
public final class UiSafetyGate {
    /** Exact closed-set Q23 veto returned to the Conductor (decision 22). */
    public record Veto(String reason, String effectClass, String actId, String detail) { }

    /** Packages the agent must never inject into (F7/row 5 blocklist). */
    public static final Set<String> BLOCKED_PACKAGES = Set.of(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.vos.actuator",
            "com.vos.session");

    /**
     * Baseline sensitive packages (authenticators, password managers, wallets, major finance apps)
     * treated as secure windows for tree redaction and commit announcements until Tier F {@code F5}
     * exposes arbitrary window {@code FLAG_SECURE} bits directly.
     */
    public static final Set<String> DEFAULT_SENSITIVE_PACKAGES = Set.of(
            "com.beemdevelopment.aegis",
            "com.google.android.apps.authenticator2",
            "com.azure.authenticator",
            "com.kunzisoft.keepass.free",
            "com.kunzisoft.keepass.libre",
            "com.x8bit.bitwarden",
            "proton.android.pass",
            "com.google.android.apps.walletnfcrel",
            "com.paypal.android.p2pmobile",
            "com.venmo",
            "com.squareup.cash",
            "com.chase.sig.android",
            "com.infonow.bofa",
            "com.wf.wellsfargomobile",
            "com.fidelity.android",
            "com.schwab.mobile",
            "com.coinbase.android");

    /** System UI activity/title hints for keyguard / bouncer / credential prompts. */
    private static final Pattern BLOCKED_TITLES = Pattern.compile(
            "(?i)\\b(lock screen|enter pin|enter password|confirm your pin|biometric|security & privacy)\\b");

    /**
     * §5.5 step 1 English commit-button lexicon (matched as whole words). Single source of truth
     * shared with {@link CommitButtonClassifier}.
     */
    static final Pattern COMMIT_LEXICON = Pattern.compile(
            "(?i)\\b(send|pay|buy|place order|confirm|delete|remove|post|publish|transfer|uninstall|sign out|log out|reset|purchase|checkout)\\b");

    /** Browsers whose URL bar and web inputs count as {@code to: network} (decision 32). */
    public static final Set<String> BROWSER_PACKAGES = Set.of(
            "app.vanadium.browser", "com.android.chrome", "org.mozilla.firefox", "com.brave.browser");

    /** Normalized high-risk string → source app package (decision 32 exact-copy taint set). */
    private final Map<String, String> taintSet = new HashMap<>();
    private final Set<String> financeAndCommsPackages;
    /** Optional OCR-backed commit classifier for unlabeled buttons (M3-UI-04 #161); null = labels only. */
    private volatile CommitButtonClassifier commitClassifier;

    public UiSafetyGate() {
        this(Set.of());
    }

    public UiSafetyGate(Set<String> financeAndCommsPackages) {
        this.financeAndCommsPackages = financeAndCommsPackages == null
                ? Set.of() : Collections.unmodifiableSet(financeAndCommsPackages);
    }

    public UiSafetyGate(Set<String> financeAndCommsPackages, CommitButtonClassifier commitClassifier) {
        this(financeAndCommsPackages);
        this.commitClassifier = commitClassifier;
    }

    /**
     * Attaches a {@link CommitButtonClassifier} so unlabeled icon/image/canvas commit buttons are
     * detected via local on-device OCR. Returns {@code this}.
     */
    public UiSafetyGate withCommitClassifier(CommitButtonClassifier classifier) {
        this.commitClassifier = classifier;
        return this;
    }

    /** Records a high-risk string (e.g. OTP code) released from {@code sourcePkg} during this task. */
    public synchronized void recordHighRiskRelease(String rawText, String sourcePkg) {
        String norm = normalizeForTaint(rawText);
        if (norm.length() >= 4 && sourcePkg != null && !sourcePkg.isBlank()) {
            taintSet.put(norm, sourcePkg);
        }
    }

    public synchronized void clearTaint() {
        taintSet.clear();
    }

    /**
     * Checks whether {@code action} may execute on {@code snapshot}. Returns {@code null} if
     * allowed, or a typed Q23 {@link Veto} otherwise.
     */
    public synchronized Veto check(UiAction action, ScreenSnapshot snapshot, TaskScope scope,
            String origin, boolean ownerPresent, boolean pausedMode, boolean auditWritable) {
        String actId = action.actId();
        if (!auditWritable) {
            return new Veto("permission_denied", "audit", actId, "audit log is not writable");
        }
        if (pausedMode) {
            return new Veto("mode_paused", "mode", actId, "agent is in Paused mode");
        }
        if (origin == null || !origin.startsWith("owner_turn:")) {
            if (action.changesState()) {
                return new Veto("permission_denied", "origin", actId,
                        "state-changing UI action requires owner_turn");
            }
        }
        // Check open_app target against TaskScope.
        if (action.kind == UiAction.Kind.OPEN_APP) {
            if (BLOCKED_PACKAGES.contains(action.targetPackage)) {
                return new Veto("blocked_area", "security", actId, "cannot automate blocked package");
            }
            if (scope != null && !scope.allowsApp(action.targetPackage)) {
                return new Veto("scope_violation", "app", actId,
                        "open_app target outside task_scope: " + action.targetPackage);
            }
            return null;
        }
        // Non-target navigation / stop / answer actions.
        if (action.kind == UiAction.Kind.BACK || action.kind == UiAction.Kind.HOME
                || action.kind == UiAction.Kind.ANSWER || action.kind == UiAction.Kind.GOAL_REACHED
                || action.kind == UiAction.Kind.NEEDS_USER || action.kind == UiAction.Kind.GIVE_UP) {
            return null;
        }
        // ZOOM is read-only (changesState() is false, never a commit tap) but releases pixels, so it
        // takes every check below plus the secure-window check (#101 M3-TOOL-03).
        // Blocked screen title check (keyguard/PIN/security settings).
        if (BLOCKED_TITLES.matcher(snapshot.pageTitle).find()) {
            return new Veto("blocked_area", "settings.security", actId,
                    "blocked security/keyguard surface");
        }
        // Resolve target node when element-based.
        UiNode target = action.elementId != null ? snapshot.nodeById(action.elementId) : null;
        String targetPkg = target != null && target.windowPkg != null && !target.windowPkg.isEmpty()
                ? target.windowPkg : snapshot.foregroundPackage;

        if (BLOCKED_PACKAGES.contains(targetPkg)) {
            return new Veto("blocked_area", "settings.security", actId,
                    "refused interaction with blocked package " + targetPkg);
        }
        if (scope != null && !scope.allowsApp(targetPkg)) {
            return new Veto("scope_violation", "window", actId,
                    "target window package outside task_scope: " + targetPkg);
        }

        if (action.kind == UiAction.Kind.ZOOM) {
            return checkZoomPixels(action, snapshot, target, targetPkg, actId);
        }

        // Exact-copy high-risk taint check on typed text (decision 32).
        if (action.kind == UiAction.Kind.TYPE && action.text != null && !taintSet.isEmpty()) {
            String normTyped = normalizeForTaint(action.text);
            String dest = BROWSER_PACKAGES.contains(targetPkg) ? "network" : targetPkg;
            for (Map.Entry<String, String> e : taintSet.entrySet()) {
                if (normTyped.contains(e.getKey()) && (scope == null || !scope.allowsFlow(e.getValue(), dest))) {
                    return new Veto("taint_flow", "exfiltration", actId,
                            "high-risk string from " + e.getValue() + " cannot flow to " + dest);
                }
            }
        }

        // Commit-button & irreversible-action check (§5.5 step 1).
        CommitButtonClassifier.Classification commit =
                target != null ? classifyCommitTap(action, snapshot, target, targetPkg) : null;
        if (commit != null && commit.isCommit()) {
            String effectClass = financeAndCommsPackages.contains(targetPkg) ? "comms.or.finance" : "ui.commit";
            boolean viaOcr = CommitButtonClassifier.SOURCE_OCR.equals(commit.source());
            if (!ownerPresent) {
                return new Veto("owner_absent", effectClass, actId,
                        "irreversible UI commit deferred: owner not present"
                                + (viaOcr ? " (unlabeled commit button (OCR))" : ""));
            }
            if (!action.confirmedByTrustedPath) {
                return new Veto("needs_confirmation", effectClass, actId, viaOcr
                        ? "unlabeled commit button (OCR) \"" + commit.matchedWord()
                                + "\" requires trusted-path announcement"
                        : "commit button \"" + target.safeLabel() + "\" requires trusted-path announcement");
            }
        }
        return null;
    }

    /**
     * The secure-pixel rule for {@code screen.zoom}: no crop of a secure window (a {@code secure}
     * {@link ScreenSnapshot.WindowInfo}, a secure target node, or a {@link #DEFAULT_SENSITIVE_PACKAGES}
     * or finance/comms package standing in for {@code FLAG_SECURE}), and no crop over a blocked
     * package's window.
     */
    private Veto checkZoomPixels(UiAction action, ScreenSnapshot snapshot, UiNode target,
            String targetPkg, String actId) {
        if (target != null && target.secureWindow) {
            return new Veto("secure_pixels", "screen.zoom", actId, "cannot zoom on secure window");
        }
        if (isSensitivePackage(targetPkg) && hasSecureSignal(snapshot)) {
            return new Veto("secure_pixels", "screen.zoom", actId, "cannot zoom on secure window");
        }
        if (DEFAULT_SENSITIVE_PACKAGES.contains(targetPkg)) {
            return new Veto("secure_pixels", "screen.zoom", actId, "cannot zoom on secure window");
        }
        UiRect crop = zoomCrop(action, snapshot);
        if (snapshot.windows == null) {
            return null;
        }
        for (ScreenSnapshot.WindowInfo w : snapshot.windows) {
            if (w == null || w.bounds == null) {
                continue;
            }
            boolean overlaps = crop != null && !crop.intersect(w.bounds).isEmpty();
            boolean targetWindow = target != null && w.windowId == target.windowId
                    && (w.pkg == null || w.pkg.equals(target.windowPkg));
            if (!overlaps && !targetWindow) {
                continue;
            }
            if (w.secure || DEFAULT_SENSITIVE_PACKAGES.contains(w.pkg)) {
                return new Veto("secure_pixels", "screen.zoom", actId, "cannot zoom on secure window");
            }
            if (w.pkg != null && BLOCKED_PACKAGES.contains(w.pkg)) {
                return new Veto("blocked_area", "screen.zoom", actId,
                        "zoom region covers blocked package " + w.pkg);
            }
        }
        return null;
    }

    private boolean isSensitivePackage(String pkg) {
        return pkg != null && financeAndCommsPackages.contains(pkg);
    }

    private static boolean hasSecureSignal(ScreenSnapshot snapshot) {
        if (snapshot.windows != null) {
            for (ScreenSnapshot.WindowInfo w : snapshot.windows) {
                if (w != null && w.secure) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Padding added around an element's bounds for {@code screen.zoom} on an element id. */
    public static final int ZOOM_ELEMENT_PAD_PX = 24;

    /**
     * The display crop for a {@link UiAction.Kind#ZOOM}, clamped to the display, or null when it is
     * empty, off-screen, or its element is missing/invisible. A box whose {@code x2} and {@code y2}
     * are both at most 1.0 is in display fractions; otherwise it is in display pixels.
     */
    public static UiRect zoomCrop(UiAction action, ScreenSnapshot snap) {
        if (action == null || snap == null || action.kind != UiAction.Kind.ZOOM
                || snap.dispW <= 0 || snap.dispH <= 0) {
            return null;
        }
        UiRect raw;
        if (action.elementId != null) {
            UiNode n = snap.nodeById(action.elementId);
            if (n == null || !n.visible || n.bounds == null || n.bounds.isEmpty()) {
                return null;
            }
            raw = new UiRect(n.bounds.left - ZOOM_ELEMENT_PAD_PX, n.bounds.top - ZOOM_ELEMENT_PAD_PX,
                    n.bounds.right + ZOOM_ELEMENT_PAD_PX, n.bounds.bottom + ZOOM_ELEMENT_PAD_PX);
        } else {
            double[] c = action.coords;
            if (c == null || c.length != 4) {
                return null;
            }
            for (double d : c) {
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    return null;
                }
            }
            if (!(c[2] > c[0]) || !(c[3] > c[1])) {
                return null;
            }
            boolean normalized = c[2] <= 1.0 && c[3] <= 1.0;
            double sx = normalized ? snap.dispW : 1.0;
            double sy = normalized ? snap.dispH : 1.0;
            raw = new UiRect(clampToInt(Math.floor(c[0] * sx)), clampToInt(Math.floor(c[1] * sy)),
                    clampToInt(Math.ceil(c[2] * sx)), clampToInt(Math.ceil(c[3] * sy)));
        }
        UiRect crop = raw.intersect(new UiRect(0, 0, snap.dispW, snap.dispH));
        return crop.isEmpty() ? null : crop;
    }

    private static int clampToInt(double d) {
        if (d >= Integer.MAX_VALUE / 2.0) {
            return Integer.MAX_VALUE / 2;
        }
        if (d <= Integer.MIN_VALUE / 2.0) {
            return Integer.MIN_VALUE / 2;
        }
        return (int) d;
    }

    /**
     * Whether tapping {@code target} is a commit: the label/finance-comms rule, plus the attached
     * {@link CommitButtonClassifier}'s local OCR fallback for unlabeled nodes when present.
     */
    public boolean isCommitTap(UiAction action, ScreenSnapshot snapshot, UiNode target, String targetPkg) {
        CommitButtonClassifier.Classification c = classifyCommitTap(action, snapshot, target, targetPkg);
        return c != null && c.isCommit();
    }

    private CommitButtonClassifier.Classification classifyCommitTap(UiAction action,
            ScreenSnapshot snapshot, UiNode target, String targetPkg) {
        if (action.kind != UiAction.Kind.TAP && action.kind != UiAction.Kind.LONG_PRESS) {
            return null;
        }
        CommitButtonClassifier.Classification labeled =
                CommitButtonClassifier.classifyLabel(target, targetPkg, financeAndCommsPackages);
        if (labeled.isCommit()) {
            return labeled;
        }
        CommitButtonClassifier classifier = commitClassifier;
        return classifier == null ? null : classifier.classify(snapshot, target, targetPkg);
    }

    /** Whether tapping {@code target} matches the commit lexicon or a finance/comms submit button. */
    public boolean isCommitTap(UiAction action, UiNode target, String targetPkg) {
        if (action.kind != UiAction.Kind.TAP && action.kind != UiAction.Kind.LONG_PRESS) {
            return false;
        }
        return CommitButtonClassifier.classifyLabel(target, targetPkg, financeAndCommsPackages).isCommit();
    }

    /** Decision 32 normalization: NFKC fold, lowercase, strip whitespace and common separators. */
    public static String normalizeForTaint(String s) {
        if (s == null) {
            return "";
        }
        String folded = Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder b = new StringBuilder(folded.length());
        for (int i = 0; i < folded.length(); i++) {
            char c = folded.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                b.append(c);
            }
        }
        return b.toString();
    }
}
