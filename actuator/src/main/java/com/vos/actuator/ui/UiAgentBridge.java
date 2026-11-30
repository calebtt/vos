package com.vos.actuator.ui;

import com.vos.actuator.flow.FlowTaintEngine;
import com.vos.actuator.vault.OwnerVault;
import com.vos.actuator.vault.VaultEntry;
import com.vos.actuator.vision.TreeBlindnessAnalyzer;
import com.vos.actuator.worklog.TakeoverController;
import com.vos.actuator.worklog.ThermalGuard;
import com.vos.actuator.worklog.WorkLog;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Actuator-side bridge backing {@code IVosActuator.observeScreen} and
 * {@code IVosActuator.executeUiAction}.
 *
 * <p>Security & correctness guarantees:
 * <ul>
 *   <li>All {@link #observe} and {@link #execute} calls are serialized on {@link #execLock} so no
 *       concurrent Binder thread can swap live accessibility nodes between capture, safety check,
 *       and {@code setText}.
 *   <li>Pins {@link TaskScope} on first use per {@code turnId}, strips {@link UiSafetyGate#BLOCKED_PACKAGES},
 *       and vetoes any later attempt to widen the scope.
 *   <li>Never exposes {@link UiSafetyGate#BLOCKED_PACKAGES} windows (such as {@code com.vos.actuator}
 *       chat/vault windows or {@code PermissionController}) in {@link #observe}.
 *   <li>Detects stale observations ({@code tree_gen} / {@code screen_sig} mismatch) and relocates
 *       multi-step targets by node identity rather than walk-order counters.
 *   <li>Tracks SHA-256 hashes (never plaintext) of vault-filled inputs and redacts matching nodes in
 *       subsequent observations as {@code [vault_filled]} until their text changes.
 *   <li>Follows oracle-over-confession: returns {@code VERIFIED} only when a post-action check
 *       proves the target state, {@code UNVERIFIED} on unverified dispatch, and {@code SATISFIED} on
 *       model answers.
 *   <li>Tracks a per-turn {@link FlowTaintEngine} (bounded with the pinned scopes) so a high-risk
 *       code observed in one app is vetoed before it is typed into another app outside
 *       {@code task_scope.flows}. Optional {@link WorkLog}, {@link TakeoverController}, and
 *       {@link ThermalGuard} hooks veto or record without changing the 12-argument constructor.
 * </ul>
 */
public final class UiAgentBridge {
    private static final int MAX_TRACKED_TURNS = 16;
    private static final int MAX_FILLED_TARGETS = 32;

    /** Authenticators whose OTP text is {@link FlowTaintEngine.SourceKind#AUTHENTICATOR}. */
    private static final Set<String> AUTHENTICATOR_PACKAGES = Set.of(
            "com.beemdevelopment.aegis",
            "com.google.android.apps.authenticator2",
            "com.azure.authenticator",
            "com.authy.authy");

    /** Finance packages whose OTP text is {@link FlowTaintEngine.SourceKind#FINANCE}. */
    private static final Set<String> FINANCE_PACKAGES = Set.of(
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

    /** Messaging packages whose OTP text is {@link FlowTaintEngine.SourceKind#COMMS}. */
    private static final Set<String> COMMS_PACKAGES = Set.of(
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "org.thoughtcrime.securesms",
            "com.whatsapp",
            "org.telegram.messenger",
            "com.google.android.gm",
            "com.vos.fixture.chat");

    /** Acting-indicator hook for state-changing UI calls. */
    public interface ActingHook {
        void started(String turnId);

        void ended(String turnId);
    }

    /**
     * One platform thermal sample handed to {@link ThermalGuard#onStep}. {@code headroom} is
     * {@link Float#NaN} when the platform cannot report it. A null supplier or a null sample skips
     * the thermal check.
     */
    public record ThermalReading(float headroom, ThermalGuard.Status status) {
        public ThermalReading {
            status = status == null ? ThermalGuard.Status.NONE : status;
        }
    }

    private record ObservedEpoch(long treeGen, String screenSig, ScreenSnapshot snap) { }

    private record NodeIdentity(int windowId, String windowPkg, String resourceId,
            String role, UiRect bounds, String safeLabel) {
        static NodeIdentity of(UiNode n) {
            return new NodeIdentity(n.windowId, n.windowPkg == null ? "" : n.windowPkg,
                    n.resourceId == null ? "" : n.resourceId, n.role, n.bounds, n.safeLabel());
        }

        boolean matches(UiNode c) {
            if (c == null || !c.visible || !c.enabled) {
                return false;
            }
            String cPkg = c.windowPkg == null ? "" : c.windowPkg;
            if (!windowPkg.equals(cPkg) || !role.equals(c.role)) {
                return false;
            }
            if (!resourceId.isEmpty() && !resourceId.equals(c.resourceId)) {
                return false;
            }
            if (!bounds.equals(c.bounds)) {
                return false;
            }
            return !resourceId.isEmpty() || safeLabel.equals(c.safeLabel());
        }

        UiNode relocate(ScreenSnapshot snap) {
            if (snap == null) {
                return null;
            }
            for (UiNode c : snap.nodes) {
                if (matches(c)) {
                    return c;
                }
            }
            return null;
        }
    }

    /**
     * Tracks a vault-filled input slot by BOTH {@code resourceId} (when present) AND {@code bounds}
     * so forms reusing the same {@code @id/edit_text} across multiple rows never collide or drop
     * earlier rows. Keeps SHA-256 hashes only (raw + alphanumeric-only for reformatted phone/card
     * fields) and never holds plaintext.
     */
    private record FilledTarget(String turnId, String windowPkg, String resourceId, String role,
            UiRect bounds, String rawSha256, String alnumSha256) {
        boolean matchesSlot(UiNode n) {
            String pkg = n.windowPkg == null ? "" : n.windowPkg;
            if (!windowPkg.equals(pkg) || !role.equals(n.role) || !bounds.equals(n.bounds)) {
                return false;
            }
            return resourceId.isEmpty() || resourceId.equals(n.resourceId);
        }
    }

    private final Object execLock = new Object();
    private final UiLoopController.Platform platform;
    private final ScreenSettler settler;
    private final UiSafetyGate safetyGate;
    private final OwnerVault vault;
    private final AppMemory appMemory;
    private final Predicate<String> turnAuthorized;
    private final BooleanSupplier pausedMode;
    private final BooleanSupplier ownerPresent;
    private final BooleanSupplier auditWritable;
    private final Consumer<Map<String, Object>> audit;
    private final ActingHook actingHook;
    private final LongSupplier clockUptimeMs;
    private final WorkLog workLog;
    private final TakeoverController takeover;
    private final ThermalGuard thermal;
    private final Supplier<ThermalReading> thermalReading;
    private final ScrollDisplacementVerifier scrollVerifier = new ScrollDisplacementVerifier();
    private volatile TreeBlindnessAnalyzer treeBlindnessAnalyzer;
    private final Map<String, TaskScope> pinnedScopes = new LinkedHashMap<>();
    private final Map<String, ObservedEpoch> lastObserved = new LinkedHashMap<>();
    /** Per-turn taint engine, pinned to that turn's {@link TaskScope} and evicted with it. */
    private final Map<String, FlowTaintEngine> flowEngines = new LinkedHashMap<>();
    /** Turns whose last executed UI-mutating action expects a treeGen transition on next observe. */
    private final Map<String, Boolean> pendingTransitionTurns = new LinkedHashMap<>();
    private final List<FilledTarget> filledTargets = new ArrayList<>();

    public UiAgentBridge(UiLoopController.Platform platform, ScreenSettler settler,
            UiSafetyGate safetyGate, OwnerVault vault, AppMemory appMemory,
            Predicate<String> turnAuthorized, BooleanSupplier pausedMode,
            BooleanSupplier ownerPresent, BooleanSupplier auditWritable,
            Consumer<Map<String, Object>> audit, ActingHook actingHook, LongSupplier clockUptimeMs) {
        this(platform, settler, safetyGate, vault, appMemory, turnAuthorized, pausedMode,
                ownerPresent, auditWritable, audit, actingHook, clockUptimeMs,
                null, null, null, null);
    }

    /**
     * Same bridge as the 12-argument constructor, plus optional M3 guards. A null {@code workLog},
     * {@code takeover}, {@code thermal}, or {@code thermalReading} is a no-op for that guard.
     * Taint tracking is always on: each turn gets a {@link FlowTaintEngine} on {@link #observe}.
     */
    public UiAgentBridge(UiLoopController.Platform platform, ScreenSettler settler,
            UiSafetyGate safetyGate, OwnerVault vault, AppMemory appMemory,
            Predicate<String> turnAuthorized, BooleanSupplier pausedMode,
            BooleanSupplier ownerPresent, BooleanSupplier auditWritable,
            Consumer<Map<String, Object>> audit, ActingHook actingHook, LongSupplier clockUptimeMs,
            WorkLog workLog, TakeoverController takeover, ThermalGuard thermal,
            Supplier<ThermalReading> thermalReading) {
        this.platform = platform;
        this.settler = settler;
        this.safetyGate = safetyGate;
        this.vault = vault;
        this.appMemory = appMemory;
        this.turnAuthorized = turnAuthorized;
        this.pausedMode = pausedMode;
        this.ownerPresent = ownerPresent;
        this.auditWritable = auditWritable;
        this.audit = audit;
        this.actingHook = actingHook;
        this.clockUptimeMs = clockUptimeMs;
        this.workLog = workLog;
        this.takeover = takeover;
        this.thermal = thermal;
        this.thermalReading = thermalReading;
    }

    /** Wires optional live {@link TreeBlindnessAnalyzer} (S-UI-TREE #224) into {@link #observe}. */
    public UiAgentBridge withTreeBlindnessAnalyzer(TreeBlindnessAnalyzer analyzer) {
        this.treeBlindnessAnalyzer = analyzer;
        return this;
    }

    /** Captures a redacted observation + vault directory for an authorized open owner turn. */
    public String observe(String turnId, String scopeJson) {
        synchronized (execLock) {
            if (pausedMode.getAsBoolean()) {
                return errorJson("VETOED", "mode_paused", "agent is paused");
            }
            if (turnId == null || !turnAuthorized.test(turnId)) {
                return errorJson("FAILED", "permission_denied", "no open owner turn " + turnId);
            }
            TaskScope requested;
            try {
                requested = UiActionCodec.parseScope(scopeJson);
            } catch (IllegalArgumentException e) {
                return errorJson("FAILED", "bad_args", e.getMessage());
            }
            TaskScope scope = resolvePinnedScope(turnId, requested);
            if (scope == null) {
                return auditAndReturn(turnId, "OBSERVE", "VETOED", "scope_violation",
                        "cannot widen pinned task_scope for turn",
                        new UiSafetyGate.Veto("scope_violation", "scope", "OBSERVE",
                                "cannot widen pinned task_scope for turn"));
            }
            ScreenSnapshot snap = platform.capture();
            if (snap == null) {
                return errorJson("FAILED", "accessibility_off",
                        "VOS accessibility service is off or no active window is available");
            }
            ScreenSettler.State st = settler.state(clockUptimeMs.getAsLong());
            boolean blockedSurface = UiSafetyGate.BLOCKED_PACKAGES.contains(snap.foregroundPackage);
            Set<String> allowed = new LinkedHashSet<>(scope.apps);
            allowed.removeAll(UiSafetyGate.BLOCKED_PACKAGES);
            boolean suppress = blockedSurface || allowed.isEmpty();
            observeIntoFlow(turnId, scope, snap, blockedSurface);
            recordObservationEntry(snap, blockedSurface);
            boolean afterTransition = pendingTransitionTurns.remove(turnId) != null;
            TreeBlindnessAnalyzer blindness = treeBlindnessAnalyzer;
            if (!suppress && blindness != null) {
                if (afterTransition) {
                    blindness.analyzeTransition(snap);
                } else {
                    blindness.analyze(snap, false);
                }
            }

            AppMemory.LookupResult hints = (appMemory == null || suppress)
                    ? null : appMemory.lookup(snap.foregroundPackage, snap.signature);
            List<VaultEntry.Handle> handles = vault == null ? List.of() : vault.listDirectory();
            Predicate<UiNode> redactor = n -> shouldRedactFilledNode(turnId, n);
            String payload = UiActionCodec.encodeObservation(
                    snap, st, allowed, hints, handles, redactor, blockedSurface);

            putBounded(lastObserved, turnId, new ObservedEpoch(snap.treeGen, snap.signature.hash, snap));

            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", "ui.observe");
            line.put("turnId", turnId);
            line.put("foreground_pkg", blockedSurface ? "[blocked]" : (allowed.isEmpty() ? "[scope_empty]" : snap.foregroundPackage));
            line.put("screen_sig", snap.signature.hash);
            line.put("settled", st.name());
            line.put("blocked_surface", blockedSurface);
            line.put("empty_scope", allowed.isEmpty());
            line.put("vault_handles", handles.size());
            line.put("text_bytes", payload.length());
            audit.accept(line);
            return payload;
        }
    }

    /** Validates and executes one UI or blind-vault action for an authorized open owner turn. */
    public String execute(String turnId, String actionJson, String scopeJson) {
        synchronized (execLock) {
            if (pausedMode.getAsBoolean()) {
                return auditAndReturn(turnId, "unknown", "VETOED", "mode_paused", "agent is paused", null);
            }
            if (turnId == null || !turnAuthorized.test(turnId)) {
                return auditAndReturn(turnId, "unknown", "FAILED", "permission_denied",
                        "no open owner turn " + turnId, null);
            }
            TaskScope requested;
            UiAction action;
            try {
                requested = UiActionCodec.parseScope(scopeJson);
                action = UiActionCodec.parseAction(actionJson);
            } catch (IllegalArgumentException e) {
                return auditAndReturn(turnId, "bad_action", "FAILED", "bad_args", e.getMessage(), null);
            }
            TaskScope scope = resolvePinnedScope(turnId, requested);
            if (scope == null) {
                UiSafetyGate.Veto v = new UiSafetyGate.Veto("scope_violation", "scope", action.actId(),
                        "cannot widen pinned task_scope for turn");
                return auditAndReturn(turnId, action.actId(), "VETOED", v.reason(), v.detail(), v);
            }
            String thermalVeto = enforceThermal(turnId, action);
            if (thermalVeto != null) {
                return thermalVeto;
            }
            String takeoverVeto = enforceTakeover(turnId, action);
            if (takeoverVeto != null) {
                return takeoverVeto;
            }
            ScreenSnapshot snap = platform.capture();
            if (snap == null) {
                return auditAndReturn(turnId, action.actId(), "FAILED", "accessibility_off",
                        "VOS accessibility service is off", null);
            }
            String staleWhy = checkFreshness(turnId, action, snap);
            if (staleWhy != null) {
                return auditAndReturn(turnId, action.actId(), "FAILED", "stale_observation", staleWhy, null);
            }

            String origin = "owner_turn:" + turnId;
            UiSafetyGate.Veto veto = safetyGate.check(action, snap, scope, origin,
                    ownerPresent.getAsBoolean(), pausedMode.getAsBoolean(), auditWritable.getAsBoolean());
            if (veto != null) {
                return auditAndReturn(turnId, action.actId(), "VETOED", veto.reason(), veto.detail(), veto);
            }
            String taintVeto = enforceOutbound(turnId, action, snap);
            if (taintVeto != null) {
                return taintVeto;
            }

            boolean acts = action.changesState();
            if (acts && actingHook != null) {
                actingHook.started(turnId);
            }
            try {
                String out = runAction(turnId, action, snap, scope, origin);
                if (acts && isDispatchedOutcome(action, out)) {
                    putBounded(pendingTransitionTurns, turnId, Boolean.TRUE);
                }
                return out;
            } finally {
                if (acts && actingHook != null) {
                    actingHook.ended(turnId);
                }
            }
        }
    }

    private static boolean isDispatchedOutcome(UiAction action, String resultJson) {
        if (resultJson == null || resultJson.isEmpty()) {
            return false;
        }
        try {
            JSONObject obj = new JSONObject(resultJson);
            String status = obj.optString("status", "");
            if (!"VERIFIED".equals(status) && !"UNVERIFIED".equals(status)) {
                return false;
            }
            // A SET_TOGGLE that is already in the requested state returns VERIFIED without dispatching a tap.
            if (action.kind == UiAction.Kind.SET_TOGGLE && "VERIFIED".equals(status)
                    && obj.optString("detail", "").startsWith("toggle already ")) {
                return false;
            }
            return true;
        } catch (JSONException e) {
            return false;
        }
    }

    private String checkFreshness(String turnId, UiAction action, ScreenSnapshot live) {
        if (action.expectedScreenSig != null && !live.signature.hash.equals(action.expectedScreenSig)) {
            return "screen_sig changed (" + action.expectedScreenSig + " -> " + live.signature.hash + ")";
        }
        ObservedEpoch obs = lastObserved.get(turnId);
        if (action.expectedTreeGen != null && live.treeGen != action.expectedTreeGen) {
            // A non-structural treeGen bump (e.g. an unrelated animation tick) is harmless ONLY IF
            // screen_sig is unchanged AND any referenced target node at elementId still has the exact
            // same identity as in the observed snapshot.
            if (obs == null || !live.signature.hash.equals(obs.screenSig)
                    || !targetIdentityPreserved(action, obs.snap, live)) {
                return "tree_gen changed (" + action.expectedTreeGen + " -> " + live.treeGen + ")";
            }
        }
        if (action.referencesElementId() && action.expectedTreeGen == null && action.expectedScreenSig == null
                && obs != null && (live.treeGen != obs.treeGen || !live.signature.hash.equals(obs.screenSig))) {
            if (!live.signature.hash.equals(obs.screenSig)
                    || !targetIdentityPreserved(action, obs.snap, live)) {
                return "screen changed since last observeScreen (gen " + obs.treeGen + " -> " + live.treeGen + ")";
            }
        }
        return null;
    }

    private static boolean targetIdentityPreserved(UiAction action, ScreenSnapshot observed, ScreenSnapshot live) {
        if (observed == null) {
            return false;
        }
        if (action.elementId != null) {
            UiNode before = observed.nodeById(action.elementId);
            UiNode after = live.nodeById(action.elementId);
            if (before == null || after == null || !NodeIdentity.of(before).matches(after)) {
                return false;
            }
        }
        for (String id : action.elementIds) {
            UiNode before = observed.nodeById(id);
            UiNode after = live.nodeById(id);
            if (before == null || after == null || !NodeIdentity.of(before).matches(after)) {
                return false;
            }
        }
        for (UiAction sub : action.batch) {
            if (!targetIdentityPreserved(sub, observed, live)) {
                return false;
            }
        }
        return true;
    }

    private TaskScope resolvePinnedScope(String turnId, TaskScope requested) {
        TaskScope sanitized = stripBlockedPackages(requested);
        TaskScope pinned = pinnedScopes.get(turnId);
        if (pinned == null) {
            putBounded(pinnedScopes, turnId, sanitized);
            return sanitized;
        }
        // Reject any attempt to widen the pinned scope on later calls of the same turn.
        if (!pinned.apps.containsAll(sanitized.apps)
                || !pinned.effectClasses.containsAll(sanitized.effectClasses)
                || !pinned.flows.containsAll(sanitized.flows)) {
            return null;
        }
        return pinned;
    }

    private static TaskScope stripBlockedPackages(TaskScope scope) {
        Set<String> apps = new LinkedHashSet<>(scope.apps);
        apps.removeAll(UiSafetyGate.BLOCKED_PACKAGES);
        return new TaskScope(apps, scope.effectClasses, scope.flows);
    }

    /**
     * Pure, side-effect-free redaction check:
     * <ol>
     *   <li>Redacts any non-empty node in the same package matching a recorded raw or
     *       alphanumeric-normalized filled-value hash, regardless of bounds (survives scrolling,
     *       IME resize, and row swaps across turns).
     *   <li>During the same turn that performed the fill, also redacts the filled slot while
     *       non-empty even if the app applies arbitrary reformatting.
     * </ol>
     * Never deletes records during observation, so scrolling unrelated text into an old slot never
     * evicts the tracked hash for the displaced field.
     */
    private boolean shouldRedactFilledNode(String turnId, UiNode n) {
        if (filledTargets.isEmpty()) {
            return false;
        }
        String text = n.text == null ? "" : n.text.trim();
        if (text.isEmpty()) {
            return false;
        }
        String pkg = n.windowPkg == null ? "" : n.windowPkg;
        char[] textChars = text.toCharArray();
        try {
            String rawHash = sha256Hex(textChars, false);
            String alnumHash = sha256Hex(textChars, true);
            for (FilledTarget t : filledTargets) {
                if (t.windowPkg.equals(pkg)
                        && (rawHash.equals(t.rawSha256)
                        || (!t.alnumSha256.isEmpty() && alnumHash.equals(t.alnumSha256)))) {
                    return true;
                }
            }
            for (FilledTarget t : filledTargets) {
                if (t.turnId.equals(turnId) && t.matchesSlot(n)) {
                    return true;
                }
            }
            return false;
        } finally {
            Arrays.fill(textChars, '\0');
        }
    }

    private void recordFilledTarget(String turnId, UiNode n, String rawSha256, String alnumSha256) {
        FilledTarget ft = new FilledTarget(
                turnId == null ? "" : turnId,
                n.windowPkg == null ? "" : n.windowPkg,
                n.resourceId == null ? "" : n.resourceId,
                n.role,
                n.bounds,
                rawSha256,
                alnumSha256);
        // Deduplicate only exact (slot + hash) re-fills so filling a different field that scrolled
        // into an old slot never evicts the displaced field's hash.
        filledTargets.removeIf(existing -> existing.matchesSlot(n)
                && existing.rawSha256.equals(rawSha256));
        if (filledTargets.size() >= MAX_FILLED_TARGETS) {
            filledTargets.remove(0);
        }
        filledTargets.add(ft);
    }

    private String runAction(String turnId, UiAction action, ScreenSnapshot snap, TaskScope scope, String origin) {
        String actId = action.actId();
        return switch (action.kind) {
            case TAP, LONG_PRESS -> {
                UiNode n = snap.nodeById(action.elementId);
                if (n == null || !n.visible || !n.enabled) {
                    yield auditAndReturn(turnId, actId, "FAILED", "missing_node",
                            "target node not visible/enabled: " + action.elementId, null);
                }
                int cx = n.bounds.centerX(), cy = n.bounds.centerY();
                UiSafetyGate.Veto occ = checkGesturePointOcclusion(snap, actId, cx, cy, n.windowPkg);
                if (occ != null) {
                    yield auditAndReturn(turnId, actId, "VETOED", occ.reason(), occ.detail(), occ);
                }
                boolean ok = platform.tap(cx, cy);
                yield auditAndReturn(turnId, actId, ok ? "UNVERIFIED" : "FAILED", null,
                        ok ? "dispatched tap on " + sanitizeSingleLine(n.safeLabel()) : "gesture refused", null);
            }
            case SET_TOGGLE -> {
                UiNode n = snap.nodeById(action.elementId);
                if (n != null && n.visible && n.checkable && !n.enabled) {
                    yield auditAndReturn(turnId, actId, "DENIED", "disabled_toggle",
                            "toggle node is disabled: " + action.elementId, null);
                }
                if (n == null || !n.visible || !n.enabled || !n.checkable) {
                    yield auditAndReturn(turnId, actId, "FAILED", "missing_toggle",
                            "toggle node not checkable/enabled: " + action.elementId, null);
                }
                if (n.checked == action.wantToggleOn) {
                    yield auditAndReturn(turnId, actId, "VERIFIED", null,
                            "toggle already " + (n.checked ? "on" : "off"), null);
                }
                int cx = n.bounds.centerX(), cy = n.bounds.centerY();
                UiSafetyGate.Veto occ = checkGesturePointOcclusion(snap, actId, cx, cy, n.windowPkg);
                if (occ != null) {
                    yield auditAndReturn(turnId, actId, "VETOED", occ.reason(), occ.detail(), occ);
                }
                NodeIdentity ident = NodeIdentity.of(n);
                boolean ok = platform.tap(cx, cy);
                if (!ok) {
                    yield auditAndReturn(turnId, actId, "FAILED", null, "toggle tap failed", null);
                }
                ScreenSnapshot after = platform.capture();
                UiNode afterNode = ident.relocate(after);
                boolean verified = afterNode != null && afterNode.checked == action.wantToggleOn;
                yield auditAndReturn(turnId, actId, verified ? "VERIFIED" : "UNVERIFIED", null,
                        verified ? "verified toggle " + (action.wantToggleOn ? "on" : "off")
                                : "dispatched toggle tap; state not yet confirmed", null);
            }
            case TYPE -> {
                UiNode n = snap.nodeById(action.elementId);
                if (n == null || !n.editable || !n.enabled) {
                    yield auditAndReturn(turnId, actId, "FAILED", "not_editable",
                            "target node is not editable: " + action.elementId, null);
                }
                char[] chars = action.text == null ? new char[0] : action.text.toCharArray();
                try {
                    boolean ok = platform.setText(snap, n, chars);
                    yield auditAndReturn(turnId, actId, ok ? "UNVERIFIED" : "FAILED", null,
                            ok ? "dispatched setText" : "ACTION_SET_TEXT failed", null);
                } finally {
                    Arrays.fill(chars, '\0');
                }
            }
            case FILL_VAULT -> runVaultFill(turnId, action, snap, scope, origin);
            case BACK -> {
                boolean ok = platform.globalBack();
                yield auditAndReturn(turnId, actId, ok ? "UNVERIFIED" : "FAILED", null, "dispatched back", null);
            }
            case HOME -> {
                boolean ok = platform.globalHome();
                yield auditAndReturn(turnId, actId, ok ? "UNVERIFIED" : "FAILED", null, "dispatched home", null);
            }
            case OPEN_APP -> {
                boolean ok = platform.openApp(action.targetPackage);
                if (!ok) {
                    yield auditAndReturn(turnId, actId, "FAILED", null, "launch refused", null);
                }
                ScreenSnapshot after = platform.capture();
                boolean verified = after != null && action.targetPackage.equals(after.foregroundPackage);
                yield auditAndReturn(turnId, actId, verified ? "VERIFIED" : "UNVERIFIED", null,
                        verified ? "verified foreground " + action.targetPackage
                                : "dispatched launch " + action.targetPackage, null);
            }
            case SCROLL -> {
                UiNode c = action.elementId != null ? snap.nodeById(action.elementId) : null;
                UiRect r = c != null && !c.bounds.isEmpty()
                        ? c.bounds : new UiRect(0, snap.insets.top, snap.dispW, snap.dispH - snap.insets.bottom);
                boolean rev = c != null && c.reverseLayout;
                boolean rtl = c != null && c.rtl;
                int cx = r.centerX(), cy = r.centerY();
                int dy = Math.max(100, (int) (r.height() * 0.35));
                int dx = Math.max(100, (int) (r.width() * 0.35));
                int sx = cx, sy = cy, ex = cx, ey = cy;
                switch (action.scrollToward) {
                    case END -> { sy = rev ? cy - dy / 2 : cy + dy / 2; ey = rev ? cy + dy / 2 : cy - dy / 2; }
                    case START -> { sy = rev ? cy + dy / 2 : cy - dy / 2; ey = rev ? cy - dy / 2 : cy + dy / 2; }
                    case NEXT -> { sx = rtl ? cx - dx / 2 : cx + dx / 2; ex = rtl ? cx + dx / 2 : cx - dx / 2; }
                    case PREV -> { sx = rtl ? cx + dx / 2 : cx - dx / 2; ex = rtl ? cx - dx / 2 : cx + dx / 2; }
                }
                String expectedPkg = c != null ? c.windowPkg : snap.foregroundPackage;
                UiSafetyGate.Veto occStart = checkGesturePointOcclusion(snap, actId, sx, sy, expectedPkg);
                if (occStart != null) {
                    yield auditAndReturn(turnId, actId, "VETOED", occStart.reason(), occStart.detail(), occStart);
                }
                UiSafetyGate.Veto occEnd = checkGesturePointOcclusion(snap, actId, ex, ey, expectedPkg);
                if (occEnd != null) {
                    yield auditAndReturn(turnId, actId, "VETOED", occEnd.reason(), occEnd.detail(), occEnd);
                }
                boolean ok = platform.scrollVector(sx, sy, ex, ey);
                if (!ok) {
                    yield auditAndReturn(turnId, actId, "FAILED", "scroll_failed", "scroll gesture failed", null);
                }
                ScreenSnapshot after = platform.capture();
                ScrollDisplacementVerifier.Result disp =
                        scrollVerifier.verifyScroll(snap, after, action.scrollToward, rtl, rev);
                yield auditAndReturnDisplacement(turnId, actId, "scrolled " + action.scrollToward, disp);
            }
            case PAN -> {
                if (action.panReveal == null) {
                    yield auditAndReturn(turnId, actId, "FAILED", "invalid_action", "missing pan reveal", null);
                }
                UiRect r = new UiRect(0, snap.insets.top, snap.dispW, snap.dispH - snap.insets.bottom);
                int cx = r.centerX(), cy = r.centerY();
                int dy = Math.max(100, (int) (r.height() * 0.35));
                int dx = Math.max(100, (int) (r.width() * 0.35));
                int sx = cx, sy = cy, ex = cx, ey = cy;
                switch (action.panReveal) {
                    case N -> { sy = cy - dy / 2; ey = cy + dy / 2; } // reveal north: drag down -> content moves down
                    case S -> { sy = cy + dy / 2; ey = cy - dy / 2; } // reveal south: drag up -> content moves up
                    case E -> { sx = cx + dx / 2; ex = cx - dx / 2; } // reveal east: drag left -> content moves left
                    case W -> { sx = cx - dx / 2; ex = cx + dx / 2; } // reveal west: drag right -> content moves right
                }
                String expectedPkg = snap.foregroundPackage;
                UiSafetyGate.Veto occStart = checkGesturePointOcclusion(snap, actId, sx, sy, expectedPkg);
                if (occStart != null) {
                    yield auditAndReturn(turnId, actId, "VETOED", occStart.reason(), occStart.detail(), occStart);
                }
                UiSafetyGate.Veto occEnd = checkGesturePointOcclusion(snap, actId, ex, ey, expectedPkg);
                if (occEnd != null) {
                    yield auditAndReturn(turnId, actId, "VETOED", occEnd.reason(), occEnd.detail(), occEnd);
                }
                boolean ok = platform.scrollVector(sx, sy, ex, ey);
                if (!ok) {
                    yield auditAndReturn(turnId, actId, "FAILED", "pan_failed", "pan gesture failed", null);
                }
                ScreenSnapshot after = platform.capture();
                ScrollDisplacementVerifier.Result disp =
                        scrollVerifier.verifyPan(snap, after, action.panReveal);
                yield auditAndReturnDisplacement(turnId, actId, "panned reveal " + action.panReveal, disp);
            }
            case ZOOM -> runZoom(turnId, action, snap, scope);
            case TAP_SEQ -> runTapSeq(turnId, action, snap, scope, origin);
            case ACT_SEQ -> runActSeq(turnId, action, snap, scope, origin);
            case NEEDS_USER -> auditAndReturn(turnId, actId, "NEEDS_USER", null, action.text, null);
            case ANSWER -> auditAndReturn(turnId, actId, "SATISFIED", null, action.text, null);
            case GOAL_REACHED -> auditAndReturn(turnId, actId, "UNVERIFIED", null,
                    action.text == null || action.text.isEmpty()
                            ? "model reported goal_reached (no oracle attached)" : action.text, null);
            case GIVE_UP -> auditAndReturn(turnId, actId, "FAILED", "give_up", action.text, null);
            default -> auditAndReturn(turnId, actId, "FAILED", "unsupported",
                    "unsupported action " + action.kind, null);
        };
    }

    private String runTapSeq(String turnId, UiAction action, ScreenSnapshot snap, TaskScope scope, String origin) {
        String actId = action.actId();
        // Resolve and verify all target identities against the original snapshot first so walk-order
        // renumbering between sub-taps can never redirect a later tap.
        List<NodeIdentity> targets = new ArrayList<>(action.elementIds.size());
        for (String id : action.elementIds) {
            UiNode n = snap.nodeById(id);
            if (n == null || !n.visible || !n.enabled) {
                return auditAndReturn(turnId, actId, "FAILED", "missing_node",
                        "tap_seq target missing on initial snapshot: " + id, null);
            }
            UiSafetyGate.Veto v = safetyGate.check(UiAction.tap(id), snap, scope, origin,
                    ownerPresent.getAsBoolean(), pausedMode.getAsBoolean(), auditWritable.getAsBoolean());
            if (v != null) {
                return auditAndReturn(turnId, actId, "VETOED", v.reason(), v.detail(), v);
            }
            targets.add(NodeIdentity.of(n));
        }
        for (int i = 0; i < targets.size(); i++) {
            ScreenSnapshot live = i == 0 ? snap : platform.capture();
            UiNode liveNode = targets.get(i).relocate(live);
            if (liveNode == null) {
                return auditAndReturn(turnId, actId, "FAILED", "stale_observation",
                        "tap_seq target disappeared or moved at index " + i, null);
            }
            UiSafetyGate.Veto v = safetyGate.check(UiAction.tap(liveNode.id), live, scope, origin,
                    ownerPresent.getAsBoolean(), pausedMode.getAsBoolean(), auditWritable.getAsBoolean());
            if (v != null) {
                return auditAndReturn(turnId, actId, "VETOED", v.reason(), v.detail(), v);
            }
            int cx = liveNode.bounds.centerX(), cy = liveNode.bounds.centerY();
            UiSafetyGate.Veto occ = checkGesturePointOcclusion(live, actId, cx, cy, liveNode.windowPkg);
            if (occ != null) {
                return auditAndReturn(turnId, actId, "VETOED", occ.reason(), occ.detail(), occ);
            }
            if (!platform.tap(cx, cy)) {
                return auditAndReturn(turnId, actId, "FAILED", "tap_failed", "tap_seq failed at index " + i, null);
            }
        }
        return auditAndReturn(turnId, actId, "UNVERIFIED", null,
                "tap_seq dispatched (" + targets.size() + ")", null);
    }

    /**
     * Checks that a gesture point (x, y) is not covered by a masked region (IME, status/nav bar,
     * notification shade, blocked overlay) or by a topmost window belonging to a different package
     * than the intended target node.
     */
    private static UiSafetyGate.Veto checkGesturePointOcclusion(
            ScreenSnapshot snap, String actId, int x, int y, String expectedWindowPkg) {
        for (ScreenSnapshot.MaskRect mask : snap.masks) {
            if (mask != null && mask.rect != null && mask.rect.contains(x, y)) {
                return new UiSafetyGate.Veto("masked_region", "occlusion", actId,
                        "gesture point (" + x + "," + y + ") falls inside masked region: " + mask.kind);
            }
        }
        ScreenSnapshot.WindowInfo top = snap.windowAt(x, y);
        if (top != null) {
            if (UiSafetyGate.BLOCKED_PACKAGES.contains(top.pkg)) {
                return new UiSafetyGate.Veto("blocked_surface", "occlusion", actId,
                        "gesture point covered by blocked window " + top.pkg);
            }
            if (expectedWindowPkg != null && !expectedWindowPkg.isEmpty()
                    && !expectedWindowPkg.equals(top.pkg)) {
                return new UiSafetyGate.Veto("occluded_target", "occlusion", actId,
                        "target in " + expectedWindowPkg + " covered by topmost window " + top.pkg);
            }
        }
        return null;
    }

    /** Collapses control/newline chars and neutralizes angle brackets in untrusted UI labels. */
    private static String sanitizeSingleLine(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length());
        boolean pendingSpace = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n' || Character.isISOControl(c)) {
                pendingSpace = out.length() > 0;
                continue;
            }
            if (pendingSpace) {
                out.append(' ');
                pendingSpace = false;
            }
            if (c == '<') {
                out.append('\u2039');
            } else if (c == '>') {
                out.append('\u203A');
            } else {
                out.append(c);
            }
        }
        return out.toString().trim();
    }

    /**
     * Runs an {@code act_seq} batch (#76 M3-TOOL-02, #101 M3-TOOL-03). Every sub-action is resolved
     * and safety-checked on the original snapshot before step 0 runs, and a batch holding any
     * commit-class tap is refused whole: the commit-class action is never batched and goes to the
     * trusted path, so a vetoed batch executes zero actions. Batch sizes are logged per foreground
     * app as {@code ui.act_seq}, never gated.
     */
    private String runActSeq(String turnId, UiAction action, ScreenSnapshot snap, TaskScope scope, String origin) {
        int[] executed = {0};
        String res = runActSeqSteps(turnId, action, snap, scope, origin, executed);
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "ui.act_seq");
        line.put("turnId", turnId);
        line.put("foreground_pkg", UiSafetyGate.BLOCKED_PACKAGES.contains(snap.foregroundPackage)
                ? "[blocked]" : snap.foregroundPackage);
        line.put("batch_size", action.batch.size());
        line.put("executed", executed[0]);
        try {
            line.put("status", new JSONObject(res).optString("status"));
        } catch (JSONException e) {
            line.put("status", "");
        }
        audit.accept(line);
        return res;
    }

    private String runActSeqSteps(String turnId, UiAction action, ScreenSnapshot snap, TaskScope scope,
            String origin, int[] executed) {
        String actId = action.actId();
        boolean owner = ownerPresent.getAsBoolean();
        boolean paused = pausedMode.getAsBoolean();
        boolean writable = auditWritable.getAsBoolean();
        // Resolve every element-referencing sub-action's identity on the original snapshot up front,
        // and veto the whole batch before any step runs.
        List<NodeIdentity> identities = new ArrayList<>(action.batch.size());
        for (UiAction sub : action.batch) {
            if (sub.elementId != null) {
                UiNode n = snap.nodeById(sub.elementId);
                if (sub.kind == UiAction.Kind.SET_TOGGLE && n != null && n.visible && n.checkable && !n.enabled) {
                    return auditAndReturn(turnId, actId, "DENIED", "disabled_toggle",
                            "act_seq toggle node is disabled: " + sub.elementId, null);
                }
                if (n == null || !n.visible || !n.enabled) {
                    return auditAndReturn(turnId, actId, "FAILED", "missing_node",
                            "act_seq target missing on initial snapshot: " + sub.elementId, null);
                }
                identities.add(NodeIdentity.of(n));
            } else {
                identities.add(null);
            }
            UiSafetyGate.Veto v = batchCheck(sub, snap, scope, origin, owner, paused, writable);
            for (int k = 0; v == null && k < sub.elementIds.size(); k++) {
                v = batchCheck(UiAction.tap(sub.elementIds.get(k)), snap, scope, origin, owner, paused, writable);
            }
            if (v != null) {
                return auditAndReturn(turnId, actId, "VETOED", v.reason(), v.detail(), v);
            }
        }
        String startSig = snap.signature.hash;
        int done = 0;
        for (int i = 0; i < action.batch.size(); i++) {
            ScreenSnapshot live = i == 0 ? snap : platform.capture();
            if (live == null) {
                return auditAndReturn(turnId, actId, "FAILED", "accessibility_off",
                        "act_seq lost screen at step " + done, null);
            }
            if (i > 0 && !live.signature.hash.equals(startSig)) {
                return auditAndReturn(turnId, actId, "UNVERIFIED", null,
                        "act_seq stopped early after screen changed at step " + i, null);
            }
            UiAction sub = action.batch.get(i);
            NodeIdentity ident = identities.get(i);
            if (ident != null) {
                UiNode relocated = ident.relocate(live);
                if (relocated == null) {
                    return auditAndReturn(turnId, actId, "FAILED", "stale_observation",
                            "act_seq target moved/disappeared at step " + i, null);
                }
                sub = rebindElementId(sub, relocated.id);
            }
            UiSafetyGate.Veto v = safetyGate.check(sub, live, scope, origin,
                    ownerPresent.getAsBoolean(), pausedMode.getAsBoolean(), auditWritable.getAsBoolean());
            if (v != null) {
                return auditAndReturn(turnId, actId, "VETOED", v.reason(), v.detail(), v);
            }
            String subRes = runAction(turnId, sub, live, scope, origin);
            executed[0] = done + 1;
            try {
                String st = new JSONObject(subRes).optString("status");
                if (!"VERIFIED".equals(st) && !"UNVERIFIED".equals(st)) {
                    return subRes;
                }
            } catch (JSONException e) {
                return subRes;
            }
            done++;
        }
        return auditAndReturn(turnId, actId, "UNVERIFIED", null,
                "act_seq dispatched (" + done + ")", null);
    }

    /**
     * The gate's veto for one batched step, except that a commit-class tap is always refused as
     * {@code needs_confirmation} (never batched), even where the gate would pass it as confirmed.
     * The gate's other vetoes ({@code owner_absent}, {@code scope_violation}, ...) stand as given.
     */
    private UiSafetyGate.Veto batchCheck(UiAction sub, ScreenSnapshot snap, TaskScope scope, String origin,
            boolean owner, boolean paused, boolean writable) {
        UiSafetyGate.Veto v = safetyGate.check(sub, snap, scope, origin, owner, paused, writable);
        if (v != null && !"needs_confirmation".equals(v.reason())) {
            return v;
        }
        UiSafetyGate.Veto commit = batchedCommitVeto(sub, snap);
        return commit != null ? commit : v;
    }

    /**
     * A commit-class tap inside a batch is refused even when it carries
     * {@code confirmedByTrustedPath}: the confirmation path takes one action, never a batch.
     */
    private UiSafetyGate.Veto batchedCommitVeto(UiAction sub, ScreenSnapshot snap) {
        if (sub.elementId == null) {
            return null;
        }
        UiNode target = snap.nodeById(sub.elementId);
        if (target == null) {
            return null;
        }
        String targetPkg = target.windowPkg != null && !target.windowPkg.isEmpty()
                ? target.windowPkg : snap.foregroundPackage;
        // The snapshot-aware overload, so an unlabeled icon/image commit button found by the gate's
        // local on-device OCR (CommitButtonClassifier) is refused inside a batch too.
        if (!safetyGate.isCommitTap(sub, snap, target, targetPkg)) {
            return null;
        }
        return new UiSafetyGate.Veto("needs_confirmation", "ui.commit", sub.actId(),
                "commit-class action \"" + sanitizeSingleLine(target.safeLabel())
                        + "\" is never batched; send it alone through the trusted path");
    }

    /** Longest output edge of a {@code screen.zoom} crop (#101 M3-TOOL-03). */
    static final int MAX_ZOOM_PX = 1024;
    /** At most this many elements are listed for one zoom crop. */
    static final int MAX_ZOOM_ELEMENTS = 64;

    /**
     * {@code screen.zoom} (#101 M3-TOOL-03): read-only. Resolves the crop (element bounds padded by
     * {@link UiSafetyGate#ZOOM_ELEMENT_PAD_PX}, or a display box), refuses secure or blocked windows
     * under it, masks every {@link ScreenSnapshot.MaskRect} and out-of-scope or unattributed window
     * inside it, caps the output edge at {@link #MAX_ZOOM_PX}, and lists the in-scope, non-secret
     * elements whose centers are not masked. Pixels themselves are never read here.
     */
    private String runZoom(String turnId, UiAction action, ScreenSnapshot snap, TaskScope scope) {
        String actId = action.actId();
        if (action.elementId != null) {
            UiNode n = snap.nodeById(action.elementId);
            if (n == null || !n.visible) {
                return auditAndReturn(turnId, actId, "FAILED", "missing_node",
                        "zoom target not visible: " + action.elementId, null);
            }
        }
        UiRect crop = UiSafetyGate.zoomCrop(action, snap);
        if (crop == null) {
            return auditAndReturn(turnId, actId, "FAILED", "bad_args",
                    "zoom region is empty or off-screen", null);
        }
        Set<String> inScope = new LinkedHashSet<>(scope.apps);
        inScope.removeAll(UiSafetyGate.BLOCKED_PACKAGES);
        List<UiRect> masked = new ArrayList<>();
        if (snap.windows != null) {
            for (ScreenSnapshot.WindowInfo w : snap.windows) {
                if (w == null || w.bounds == null) {
                    continue;
                }
                UiRect overlap = crop.intersect(w.bounds);
                if (overlap.isEmpty()) {
                    continue;
                }
                if (w.secure) {
                    UiSafetyGate.Veto v = new UiSafetyGate.Veto("secure_pixels", "screen.zoom", actId,
                            "cannot zoom on secure window");
                    return auditAndReturn(turnId, actId, "VETOED", v.reason(), v.detail(), v);
                }
                if (w.pkg != null && UiSafetyGate.BLOCKED_PACKAGES.contains(w.pkg)) {
                    UiSafetyGate.Veto v = new UiSafetyGate.Veto("blocked_area", "screen.zoom", actId,
                            "zoom region covers blocked package " + w.pkg);
                    return auditAndReturn(turnId, actId, "VETOED", v.reason(), v.detail(), v);
                }
                if (w.pkg == null || w.pkg.isEmpty() || !inScope.contains(w.pkg)) {
                    masked.add(overlap);
                }
            }
        }
        for (ScreenSnapshot.MaskRect m : snap.masks) {
            if (m == null || m.rect == null) {
                continue;
            }
            UiRect overlap = crop.intersect(m.rect);
            if (!overlap.isEmpty()) {
                masked.add(overlap);
            }
        }

        int cw = crop.width();
        int ch = crop.height();
        int maxEdge = Math.max(cw, ch);
        double scale = maxEdge > MAX_ZOOM_PX ? (double) MAX_ZOOM_PX / maxEdge : 1.0;
        int outW = Math.min(MAX_ZOOM_PX, Math.max(1, (int) Math.round(cw * scale)));
        int outH = Math.min(MAX_ZOOM_PX, Math.max(1, (int) Math.round(ch * scale)));

        try {
            org.json.JSONArray maskJson = new org.json.JSONArray();
            for (UiRect r : masked) {
                maskJson.put(new org.json.JSONArray()
                        .put(r.left - crop.left).put(r.top - crop.top)
                        .put(r.right - crop.left).put(r.bottom - crop.top));
            }
            org.json.JSONArray elements = new org.json.JSONArray();
            int listed = 0;
            for (UiNode n : snap.nodes) {
                if (listed >= MAX_ZOOM_ELEMENTS) {
                    break;
                }
                if (!n.visible || n.password || n.bounds == null || n.bounds.isEmpty()
                        || n.windowPkg == null || !inScope.contains(n.windowPkg)
                        || nodeSecure(snap, n) || crop.intersect(n.bounds).isEmpty()) {
                    continue;
                }
                int cx = n.bounds.centerX();
                int cy = n.bounds.centerY();
                boolean hidden = false;
                for (UiRect r : masked) {
                    if (r.contains(cx, cy)) {
                        hidden = true;
                        break;
                    }
                }
                if (hidden) {
                    continue;
                }
                String label = shouldRedactFilledNode(turnId, n)
                        ? "[vault_filled]" : sanitizeSingleLine(n.safeLabel());
                elements.put(new JSONObject()
                        .put("id", n.id)
                        .put("role", n.role)
                        .put("label", label)
                        .put("box", new org.json.JSONArray()
                                .put(n.bounds.left - crop.left).put(n.bounds.top - crop.top)
                                .put(n.bounds.right - crop.left).put(n.bounds.bottom - crop.top)));
                listed++;
            }

            Map<String, Object> line = new LinkedHashMap<>();
            line.put("event", "ui.zoom");
            line.put("turnId", turnId);
            line.put("foreground_pkg", snap.foregroundPackage);
            line.put("screen_sig", snap.signature.hash);
            line.put("crop_w", cw);
            line.put("crop_h", ch);
            line.put("masked_count", masked.size());
            line.put("elements_in_crop", listed);
            audit.accept(line);

            JSONObject res = new JSONObject(auditAndReturn(turnId, actId, "VERIFIED", null,
                    "zoom " + cw + "x" + ch + " -> " + outW + "x" + outH, null));
            res.put("crop", new JSONObject()
                    .put("x1", crop.left).put("y1", crop.top)
                    .put("x2", crop.right).put("y2", crop.bottom)
                    .put("out_w", outW).put("out_h", outH)
                    .put("scale", scale));
            res.put("masked_rects", maskJson);
            res.put("elements", elements);
            res.put("screen_sig", snap.signature.hash);
            return res.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static UiAction rebindElementId(UiAction sub, String newId) {
        if (newId.equals(sub.elementId)) {
            return sub;
        }
        return new UiAction.Builder(sub.kind)
                .elementId(newId)
                .elementIds(sub.elementIds)
                .batch(sub.batch)
                .text(sub.text)
                .wantToggleOn(sub.wantToggleOn)
                .scrollToward(sub.scrollToward)
                .panReveal(sub.panReveal)
                .targetPackage(sub.targetPackage)
                .imageId(sub.imageId)
                .coords(sub.coords)
                .vaultRef(sub.vaultRef)
                .vaultField(sub.vaultField)
                .confirmedByTrustedPath(sub.confirmedByTrustedPath)
                .build();
    }

    private String runVaultFill(String turnId, UiAction action, ScreenSnapshot snap,
            TaskScope scope, String origin) {
        String actId = action.actId();
        if (vault == null) {
            return auditAndReturn(turnId, actId, "VETOED", "permission_denied", "vault unavailable", null);
        }
        UiNode n = snap.nodeById(action.elementId);
        if (n == null || !n.visible || !n.enabled) {
            return auditAndReturn(turnId, actId, "FAILED", "missing_node",
                    "vault target node not visible: " + action.elementId, null);
        }
        String pkg = (n.windowPkg != null && !n.windowPkg.isEmpty()) ? n.windowPkg : snap.foregroundPackage;
        OwnerVault.FillRequest req = new OwnerVault.FillRequest(
                action.vaultRef, action.vaultField, origin, ownerPresent.getAsBoolean(),
                pausedMode.getAsBoolean(), scope.apps, pkg, snap.activeDomain,
                n.editable, n.password, n.secretAutofillHint, n.otpHint);
        try (OwnerVault.FillResolution res = vault.resolveForFill(req)) {
            if (!res.allowed) {
                UiSafetyGate.Veto v = new UiSafetyGate.Veto(res.vetoReason, "vault", actId, res.detail);
                return auditAndReturn(turnId, actId, "VETOED", res.vetoReason, res.detail, v);
            }
            if (res.confirmation != OwnerVault.Confirmation.NONE
                    && !platform.confirmVaultFill(res.confirmation, res.announcementSummary)) {
                UiSafetyGate.Veto v = new UiSafetyGate.Veto("needs_confirmation", "vault", actId,
                        "owner declined vault confirmation");
                return auditAndReturn(turnId, actId, "VETOED", "needs_confirmation", v.detail(), v);
            }
            char[] secret = res.valueChars();
            try {
                String rawHash = secret == null ? "" : sha256Hex(secret, false);
                String alnumHash = secret == null ? "" : sha256Hex(secret, true);
                boolean ok = platform.setText(snap, n, secret);
                if (ok) {
                    // Remember target slot + SHA-256 hashes (never plaintext or String copies)
                    // so subsequent observeScreen calls redact the filled text as [vault_filled].
                    recordFilledTarget(turnId, n, rawHash, alnumHash);
                }
                return auditAndReturn(turnId, actId, ok ? "UNVERIFIED" : "FAILED", null,
                        ok ? "filled " + action.vaultRef + "#" + action.vaultField + " [redacted]"
                                : "vault setText failed", null);
            } finally {
                if (secret != null) {
                    Arrays.fill(secret, '\0');
                }
            }
        }
    }

    private <V> void putBounded(Map<String, V> map, String key, V value) {
        map.remove(key);
        if (map.size() >= MAX_TRACKED_TURNS) {
            Iterator<String> it = map.keySet().iterator();
            if (it.hasNext()) {
                String evicted = it.next();
                it.remove();
                dropTurn(evicted, map);
            }
        }
        map.put(key, value);
    }

    /** Drops an evicted turn from the tracking maps other than {@code kept}, which already removed it. */
    private void dropTurn(String turnId, Map<String, ?> kept) {
        if (kept != pinnedScopes) {
            pinnedScopes.remove(turnId);
        }
        if (kept != lastObserved) {
            lastObserved.remove(turnId);
        }
        if (kept != flowEngines) {
            flowEngines.remove(turnId);
        }
        if (kept != pendingTransitionTurns) {
            pendingTransitionTurns.remove(turnId);
        }
    }

    /** Hashes {@code chars} directly via UTF-8 byte buffer (never allocates a plaintext String) and wipes buffers. */
    private static String sha256Hex(char[] chars, boolean alnumOnly) {
        if (chars == null || chars.length == 0) {
            return "";
        }
        int start = 0;
        int end = chars.length;
        while (start < end && Character.isWhitespace(chars[start])) start++;
        while (end > start && Character.isWhitespace(chars[end - 1])) end--;
        char[] work = new char[end - start];
        int len = 0;
        for (int i = start; i < end; i++) {
            char c = chars[i];
            if (!alnumOnly || Character.isLetterOrDigit(c)) {
                work[len++] = alnumOnly ? Character.toLowerCase(c) : c;
            }
        }
        if (len == 0) {
            Arrays.fill(work, '\0');
            return "";
        }
        ByteBuffer encoded = null;
        try {
            encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(work, 0, len));
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(encoded.array(), encoded.arrayOffset() + encoded.position(), encoded.remaining());
            byte[] d = md.digest();
            StringBuilder hex = new StringBuilder(d.length * 2);
            for (byte b : d) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16))
                        .append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        } finally {
            Arrays.fill(work, '\0');
            if (encoded != null && encoded.hasArray()) {
                Arrays.fill(encoded.array(), (byte) 0);
            }
        }
    }

    /**
     * Pins a {@link FlowTaintEngine} to this turn's scope and indexes non-blocked node text.
     * Secure windows are {@code SECURE_WINDOW}; finance, comms, and authenticator packages use
     * those kinds; everything else is {@code APP_SCREEN} (browsers are {@code WEB_PAGE}).
     */
    private void observeIntoFlow(String turnId, TaskScope scope, ScreenSnapshot snap, boolean blockedSurface) {
        FlowTaintEngine engine = flowEngines.get(turnId);
        if (engine == null) {
            Consumer<Map<String, Object>> sink = audit == null ? line -> { } : audit;
            engine = new FlowTaintEngine(scope, null, null, sink);
            putBounded(flowEngines, turnId, engine);
        }
        if (blockedSurface || snap == null || snap.nodes == null) {
            return;
        }
        for (UiNode n : snap.nodes) {
            if (n == null) {
                continue;
            }
            String pkg = n.windowPkg == null || n.windowPkg.isBlank() ? snap.foregroundPackage : n.windowPkg;
            if (pkg == null || pkg.isBlank() || UiSafetyGate.BLOCKED_PACKAGES.contains(pkg)) {
                continue;
            }
            String text = observedNodeText(n);
            if (text.isBlank()) {
                continue;
            }
            boolean secure = nodeSecure(snap, n);
            FlowTaintEngine.SourceKind kind = sourceKind(pkg, secure);
            engine.recordObservation(pkg, kind, text, secure);
            if (workLog != null && (secure || kind == FlowTaintEngine.SourceKind.AUTHENTICATOR
                    || kind == FlowTaintEngine.SourceKind.FINANCE
                    || kind == FlowTaintEngine.SourceKind.COMMS
                    || kind == FlowTaintEngine.SourceKind.SECURE_WINDOW)) {
                workLog.releaseFrom(text, pkg);
            }
        }
    }

    private static String observedNodeText(UiNode n) {
        String text = n.text == null ? "" : n.text.trim();
        String desc = n.contentDesc == null ? "" : n.contentDesc.trim();
        if (text.isEmpty()) {
            return desc;
        }
        if (desc.isEmpty() || desc.equals(text)) {
            return text;
        }
        return text + "\n" + desc;
    }

    private static boolean nodeSecure(ScreenSnapshot snap, UiNode n) {
        if (n.secureWindow || n.password || n.secretAutofillHint || n.otpHint) {
            return true;
        }
        if (snap.windows == null) {
            return false;
        }
        for (ScreenSnapshot.WindowInfo w : snap.windows) {
            if (w != null && w.secure && w.windowId == n.windowId) {
                return true;
            }
        }
        return false;
    }

    private static FlowTaintEngine.SourceKind sourceKind(String pkg, boolean secure) {
        if (secure) {
            return FlowTaintEngine.SourceKind.SECURE_WINDOW;
        }
        String p = pkg == null ? "" : pkg.toLowerCase(Locale.ROOT);
        if (AUTHENTICATOR_PACKAGES.contains(pkg) || p.contains("authenticator") || p.contains("authy")
                || p.contains("aegis")) {
            return FlowTaintEngine.SourceKind.AUTHENTICATOR;
        }
        if (COMMS_PACKAGES.contains(pkg) || p.contains("messaging") || p.contains("sms")
                || p.contains("signal") || p.contains("telegram") || p.contains("whatsapp")
                || p.contains(".chat") || p.endsWith(".gm")) {
            return FlowTaintEngine.SourceKind.COMMS;
        }
        if (FINANCE_PACKAGES.contains(pkg) || p.contains("bank") || p.contains("wallet")
                || p.contains("paypal") || p.contains("venmo") || p.contains("coinbase")) {
            return FlowTaintEngine.SourceKind.FINANCE;
        }
        if (UiSafetyGate.BROWSER_PACKAGES.contains(pkg)) {
            return FlowTaintEngine.SourceKind.WEB_PAGE;
        }
        return FlowTaintEngine.SourceKind.APP_SCREEN;
    }

    private void recordObservationEntry(ScreenSnapshot snap, boolean blockedSurface) {
        if (workLog == null || snap == null) {
            return;
        }
        String taskId = workTaskId();
        if (taskId == null) {
            return;
        }
        String where = blockedSurface ? "[blocked]"
                : (snap.foregroundPackage == null || snap.foregroundPackage.isBlank()
                        ? "the screen" : snap.foregroundPackage);
        workLog.statusNote(taskId, "Observed " + where);
    }

    /** Vetoes before any platform call when the phone is too hot to keep actuating. */
    private String enforceThermal(String turnId, UiAction action) {
        if (thermal == null || thermalReading == null) {
            return null;
        }
        ThermalReading reading = thermalReading.get();
        if (reading == null) {
            return null;
        }
        String taskId = workTaskId();
        if (taskId == null || taskId.isBlank()) {
            taskId = turnId == null ? "" : turnId;
        }
        int step = 0;
        if (workLog != null) {
            WorkLog.TaskView view = workLog.task(taskId);
            if (view != null) {
                step = view.lastStep();
            }
        }
        ThermalGuard.Decision decision = thermal.onStep(taskId, step, reading.headroom(), reading.status());
        if (decision.action() != ThermalGuard.Action.STOP) {
            return null;
        }
        String detail = decision.line() == null || decision.line().isBlank()
                ? "thermal stop" : decision.line();
        return auditAndReturn(turnId, action.actId(), "VETOED", "thermal_throttled", detail,
                new UiSafetyGate.Veto("thermal_throttled", "thermal", action.actId(), detail));
    }

    /** Vetoes before any platform call when the owner has taken over or paused actuation. */
    private String enforceTakeover(String turnId, UiAction action) {
        if (takeover == null) {
            return null;
        }
        TakeoverController.State state = takeover.state();
        boolean blocked = state == TakeoverController.State.PAUSED
                || state == TakeoverController.State.CANCELLED_BY_OWNER
                || state == TakeoverController.State.AWAITING_SETTLE
                || (state == TakeoverController.State.RUNNING && !takeover.canInject());
        if (!blocked) {
            return null;
        }
        String detail = "owner has taken over or paused actuation (" + state.name() + ")";
        return auditAndReturn(turnId, action.actId(), "VETOED", "owner_takeover", detail,
                new UiSafetyGate.Veto("owner_takeover", "takeover", action.actId(), detail));
    }

    /**
     * Vetoes outbound text ({@code TYPE}, the action-space carrier for set-text, paste, search, and
     * navigate) when the turn's {@link FlowTaintEngine} returns {@code taint_flow} or
     * {@code scope_violation}. Browser and web sinks are evaluated as {@code network}.
     */
    private String enforceOutbound(String turnId, UiAction action, ScreenSnapshot snap) {
        if (action == null) {
            return null;
        }
        if (action.kind == UiAction.Kind.ACT_SEQ) {
            for (UiAction sub : action.batch) {
                String veto = enforceOutbound(turnId, sub, snap);
                if (veto != null) {
                    return veto;
                }
            }
            return null;
        }
        FlowTaintEngine engine = flowEngines.get(turnId);
        if (engine == null) {
            return null;
        }
        FlowTaintEngine.OutboundAction outbound = outboundKind(action, snap);
        if (outbound == null) {
            return null;
        }
        String target = outboundTarget(snap);
        boolean web = webSink(snap, target) || outbound == FlowTaintEngine.OutboundAction.NAVIGATE;
        FlowTaintEngine.FlowDecision decision = engine.checkOutbound(outbound, target, web, action.text);
        if (decision.verdict() != FlowTaintEngine.Verdict.VETO_TAINT_FLOW
                && decision.verdict() != FlowTaintEngine.Verdict.VETO_SCOPE_VIOLATION) {
            return null;
        }
        String reason = decision.vetoReason();
        String detail = decision.detail() == null ? reason : decision.detail();
        return auditAndReturn(turnId, action.actId(), "VETOED", reason, detail,
                new UiSafetyGate.Veto(reason, "exfiltration", action.actId(), detail));
    }

    /**
     * {@link UiAction.Kind#TYPE} carries set-text, paste, search, and navigate text. The field hint
     * selects the outbound kind; conversational actions are not outbound.
     */
    private static FlowTaintEngine.OutboundAction outboundKind(UiAction action, ScreenSnapshot snap) {
        if (action.kind != UiAction.Kind.TYPE || action.text == null || action.text.isBlank()) {
            return null;
        }
        UiNode n = action.elementId == null || snap == null ? null : snap.nodeById(action.elementId);
        String hint = "";
        if (n != null) {
            hint = ((n.resourceId == null ? "" : n.resourceId) + " " + n.role + " "
                    + (n.contentDesc == null ? "" : n.contentDesc)).toLowerCase(Locale.ROOT);
        }
        if (hint.contains("url") || hint.contains("omnibox") || hint.contains("address_bar")) {
            return FlowTaintEngine.OutboundAction.NAVIGATE;
        }
        if (hint.contains("search")) {
            return FlowTaintEngine.OutboundAction.SEARCH;
        }
        if (hint.contains("paste") || hint.contains("clipboard")) {
            return FlowTaintEngine.OutboundAction.PASTE;
        }
        return FlowTaintEngine.OutboundAction.TYPE;
    }

    private static String outboundTarget(ScreenSnapshot snap) {
        if (snap != null && snap.foregroundPackage != null && !snap.foregroundPackage.isBlank()) {
            return snap.foregroundPackage;
        }
        return "";
    }

    private static boolean webSink(ScreenSnapshot snap, String target) {
        if (target != null && UiSafetyGate.BROWSER_PACKAGES.contains(target)) {
            return true;
        }
        return snap != null && snap.activeDomain != null && !snap.activeDomain.isBlank();
    }

    private String workTaskId() {
        if (takeover != null) {
            String id = takeover.taskId();
            if (id != null && !id.isBlank()) {
                return id;
            }
        }
        return workLog == null ? null : workLog.currentTaskId();
    }

    /** Records the action outcome. Never writes the typed payload. */
    private void recordWorkOutcome(String actId, String status, String reason) {
        if (workLog == null || actId == null || "OBSERVE".equals(actId)) {
            return;
        }
        String taskId = workTaskId();
        if (taskId == null) {
            return;
        }
        if ("VETOED".equals(status) || "DENIED".equals(status) || "NEEDS_USER".equals(status)) {
            String why = reason == null || reason.isBlank() ? status : reason;
            workLog.statusNote(taskId, "Vetoed " + actId + ": " + why);
            return;
        }
        WorkLog.Action mapped = mapWorkAction(actId);
        if (mapped == null) {
            workLog.statusNote(taskId, actId + " " + status);
            return;
        }
        WorkLog.Verdict verdict = switch (status == null ? "" : status) {
            case "VERIFIED" -> WorkLog.Verdict.VERIFIED;
            case "SATISFIED" -> WorkLog.Verdict.SATISFIED;
            case "FAILED" -> WorkLog.Verdict.FAILED;
            default -> WorkLog.Verdict.UNVERIFIED;
        };
        String element = mapped == WorkLog.Action.TYPE ? "the field" : "the screen";
        String recorded = workLog.agentStep(taskId,
                WorkLog.Step.change(0, mapped, element, null, null, null, verdict));
        if (recorded == null) {
            String why = reason == null || reason.isBlank() ? "" : ": " + reason;
            workLog.statusNote(taskId, actId + " " + status + why);
        }
    }

    private static WorkLog.Action mapWorkAction(String actId) {
        int colon = actId.indexOf(':');
        String key = colon > 0 ? actId.substring(0, colon) : actId;
        return switch (key) {
            case "TAP", "LONG_PRESS", "TAP_SEQ", "TAP_POINT", "TAP_BOX" -> WorkLog.Action.TAP;
            case "SET_TOGGLE" -> WorkLog.Action.TOGGLE;
            case "TYPE" -> WorkLog.Action.TYPE;
            case "SCROLL", "PAN" -> WorkLog.Action.SCROLL;
            case "BACK" -> WorkLog.Action.BACK;
            case "HOME" -> WorkLog.Action.HOME;
            case "OPEN_APP" -> WorkLog.Action.OPEN;
            case "FILL_VAULT" -> WorkLog.Action.SET;
            default -> null;
        };
    }

    private String auditAndReturnDisplacement(
            String turnId, String actId, String actionDesc, ScrollDisplacementVerifier.Result disp) {
        String status;
        String reason;
        switch (disp.status()) {
            case VERIFIED_DISPLACEMENT -> {
                status = "VERIFIED";
                reason = null;
            }
            case WRONG_DIRECTION -> {
                status = "FAILED";
                reason = "wrong_scroll_direction";
            }
            case NO_MOVEMENT -> {
                status = "UNVERIFIED";
                reason = "no_scroll_movement";
            }
            default -> {
                status = "UNVERIFIED";
                reason = "insufficient_scroll_anchors";
            }
        }
        String detail = actionDesc + " (" + disp.status().name().toLowerCase(Locale.ROOT)
                + ", anchors=" + disp.matchedAnchors() + ")";
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "ui.action");
        line.put("turnId", turnId);
        line.put("actId", actId);
        line.put("status", status);
        if (reason != null) {
            line.put("reason", reason);
        }
        line.put("detail", detail);
        line.put("scroll_displacement_status", disp.status().name());
        line.put("scroll_matched_anchors", disp.matchedAnchors());
        line.put("scroll_median_dx", disp.medianDx());
        line.put("scroll_median_dy", disp.medianDy());
        audit.accept(line);
        recordWorkOutcome(actId, status, reason);
        try {
            JSONObject o = new JSONObject();
            o.put("status", status);
            o.put("actId", actId);
            if (reason != null) {
                o.put("reason", reason);
            }
            o.put("detail", detail);
            o.put("scroll_displacement", new JSONObject()
                    .put("status", disp.status().name())
                    .put("matched_anchors", disp.matchedAnchors())
                    .put("median_dx", disp.medianDx())
                    .put("median_dy", disp.medianDy()));
            return o.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private String auditAndReturn(String turnId, String actId, String status, String reason,
            String detail, UiSafetyGate.Veto veto) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "ui.action");
        line.put("turnId", turnId);
        line.put("actId", actId);
        line.put("status", status);
        if (reason != null) {
            line.put("reason", reason);
        }
        line.put("detail", detail);
        audit.accept(line);
        recordWorkOutcome(actId, status, reason);
        try {
            JSONObject o = new JSONObject();
            o.put("status", status);
            o.put("actId", actId);
            if (reason != null) {
                o.put("reason", reason);
            }
            o.put("detail", detail == null ? "" : detail);
            if (veto != null) {
                o.put("veto", new JSONObject()
                        .put("reason", veto.reason())
                        .put("class", veto.effectClass())
                        .put("actId", veto.actId()));
            }
            return o.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String errorJson(String status, String reason, String detail) {
        try {
            return new JSONObject().put("status", status).put("reason", reason)
                    .put("detail", detail == null ? "" : detail).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
