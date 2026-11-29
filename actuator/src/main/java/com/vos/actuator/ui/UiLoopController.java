package com.vos.actuator.ui;

import com.vos.actuator.vault.OwnerVault;
import com.vos.actuator.vault.VaultEntry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Modern Android computer-use step loop (TARGET-PLAN §3.13, decisions 24–39, plus blind
 * {@link OwnerVault} injection).
 *
 * <p>Per step:
 * <ol>
 *   <li>Check owner takeover & Paused mode.
 *   <li>Capture fresh {@link ScreenSnapshot} after settle.
 *   <li>Evaluate {@code success_when} ({@link DoneOracle}) <b>before</b> any model call.
 *   <li>Try matching {@link AppMemory.Route} step with zero model calls (rung 6).
 *   <li>Build pruned observation + redacted {@link OwnerVault} handles + {@link AppMemory} hints.
 *   <li>Call {@link StepModel} (escalating at most {@link StuckDetector#MAX_ESCALATIONS_PER_TASK}
 *       times on stuck signals).
 *   <li>Enforce {@link UiSafetyGate}, {@link CoordTransform}, and {@link OwnerVault#resolveForFill}.
 *   <li>Execute idempotent {@code set_toggle}, validated {@code tap_seq}/{@code act_seq}, blind
 *       {@code fill_vault} (zeroing buffers immediately), or content-intent {@code scroll}.
 *   <li>Record work-log lines, stuck signals, and verified route write-back on pass.
 * </ol>
 */
public final class UiLoopController {
    public static final int DEFAULT_STEP_CAP = 30;
    public static final int MAX_ACT_SEQ = 5;

    public enum Outcome {
        VERIFIED,
        SATISFIED,
        CANCELLED_BY_OWNER,
        VETOED,
        NEEDS_USER,
        STUCK_STOP,
        STEP_CAP_REACHED,
        FAILED
    }

    /** Hardware/accessibility execution seam (Android AccessibilityService in production, fake in tests). */
    public interface Platform {
        ScreenSnapshot capture();

        boolean ownerTookOver();

        boolean tap(int x, int y);

        boolean setText(String elementId, char[] text);

        /**
         * Epoch-verified variant: implementations with live Android node caches override this to
         * verify the checked {@link ScreenSnapshot#captureEpoch} and node identity before writing.
         */
        default boolean setText(ScreenSnapshot snap, UiNode node, char[] text) {
            return setText(node.id, text);
        }

        boolean scrollVector(int startX, int startY, int endX, int endY);

        boolean globalBack();

        boolean globalHome();

        boolean openApp(String pkg);

        /**
         * Requests owner confirmation (trusted path announcement / biometric) when a vault fill
         * requires {@link OwnerVault.Confirmation#TRUSTED_ANNOUNCE} or
         * {@link OwnerVault.Confirmation#CATASTROPHIC_YES_OR_BIOMETRIC}.
         */
        boolean confirmVaultFill(OwnerVault.Confirmation level, String announcementSummary);
    }

    /** Cloud (or post-1.0 on-device) step model seam: receives ONLY redacted text and vault handles. */
    public interface StepModel {
        UiAction nextAction(StepInput input);
    }

    public record StepInput(
            String goal,
            int step,
            boolean escalated,
            StuckDetector.Signal stuckSignal,
            ScreenSnapshot.PrunedObservation observation,
            AppMemory.LookupResult memoryHints,
            List<VaultEntry.Handle> vaultHandles,
            List<String> recentWorkLog) { }

    public record RunResult(
            Outcome outcome,
            String detail,
            String answer,
            int stepsRun,
            int modelCalls,
            int escalations,
            boolean usedRouteReplay,
            List<String> workLog,
            UiSafetyGate.Veto lastVeto) { }

    private final Platform platform;
    private final UiSafetyGate safetyGate;
    private final OwnerVault vault;
    private final AppMemory appMemory;
    private final BooleanSupplier auditWritable;
    private final LongSupplier clockUptimeMs;

    public UiLoopController(Platform platform, UiSafetyGate safetyGate, OwnerVault vault,
            AppMemory appMemory, BooleanSupplier auditWritable, LongSupplier clockUptimeMs) {
        this.platform = platform;
        this.safetyGate = safetyGate;
        this.vault = vault;
        this.appMemory = appMemory;
        this.auditWritable = auditWritable;
        this.clockUptimeMs = clockUptimeMs;
    }

    public RunResult run(String goal, String taskName, TaskScope scope, DoneOracle.Predicate successWhen,
            StepModel model, String origin, boolean ownerPresent, boolean pausedMode, int stepCap) {
        int cap = stepCap > 0 ? stepCap : DEFAULT_STEP_CAP;
        List<String> workLog = new ArrayList<>();
        StuckDetector stuck = new StuckDetector();
        int modelCalls = 0;
        int escalations = 0;
        StuckDetector.Signal pendingStuck = StuckDetector.Signal.NONE;
        boolean usedRouteReplay = false;
        AppMemory.Route activeRoute = null;
        int routeStepIdx = 0;

        for (int step = 1; step <= cap; step++) {
            if (platform.ownerTookOver()) {
                workLog.add("Stopped: you took over at step " + step);
                return new RunResult(Outcome.CANCELLED_BY_OWNER, "owner took over", null,
                        step - 1, modelCalls, escalations, usedRouteReplay, workLog, null);
            }
            ScreenSnapshot snap = platform.capture();

            // Stage 3: deterministic done check BEFORE any model call (decision 25).
            if (successWhen != null) {
                DoneOracle.Evaluation eval = successWhen.evaluate(snap);
                if (eval.isDone()) {
                    Outcome out = eval.status() == DoneOracle.Status.VERIFIED
                            ? Outcome.VERIFIED : Outcome.SATISFIED;
                    if (activeRoute != null && appMemory != null) {
                        appMemory.recordRouteOutcome(activeRoute.pkg, activeRoute.routeId, true, false);
                    }
                    workLog.add("Done (" + out.name() + "): " + eval.detail());
                    return new RunResult(out, eval.detail(), null,
                            step - 1, modelCalls, escalations, usedRouteReplay, workLog, null);
                }
            }

            // Stage 4: guarded route replay (rung 6, zero LLM calls).
            UiAction action = null;
            boolean fromRoute = false;
            if (step == 1 && appMemory != null && taskName != null && !taskName.isEmpty()) {
                activeRoute = appMemory.matchRoute(snap.foregroundPackage, taskName, snap);
            }
            if (activeRoute != null && routeStepIdx < activeRoute.steps.size()) {
                AppMemory.RouteStep rs = activeRoute.steps.get(routeStepIdx);
                if (rs.matchesScreen(snap)) {
                    UiAction replayed = buildActionFromRouteStep(rs, snap);
                    if (replayed != null) {
                        action = replayed;
                        fromRoute = true;
                        usedRouteReplay = true;
                        routeStepIdx++;
                    }
                }
                if (!fromRoute) {
                    appMemory.recordRouteOutcome(activeRoute.pkg, activeRoute.routeId, true, true);
                    activeRoute = null; // fall back to step model cleanly
                }
            }

            // Stage 5–6: call step model if no route step applied.
            if (action == null) {
                boolean escalateNow = pendingStuck != StuckDetector.Signal.NONE;
                if (escalateNow) {
                    if (escalations >= StuckDetector.MAX_ESCALATIONS_PER_TASK) {
                        workLog.add("Stopped: stuck after " + escalations + " escalations (" + pendingStuck + ")");
                        return new RunResult(Outcome.STUCK_STOP, "stuck: " + pendingStuck, null,
                                step - 1, modelCalls, escalations, usedRouteReplay, workLog, null);
                    }
                    escalations++;
                }
                AppMemory.LookupResult hints = appMemory == null
                        ? new AppMemory.LookupResult(List.of(), List.of(), ScreenSnapshot.TreeTrust.TREE_PARTIAL)
                        : appMemory.lookup(snap.foregroundPackage, snap.signature);
                List<VaultEntry.Handle> handles = vault == null ? List.of() : vault.listDirectory();
                ScreenSnapshot.PrunedObservation obs = snap.pruneForModel(scope == null ? Set.of() : scope.apps);
                List<String> tail = workLog.size() <= 3 ? List.copyOf(workLog)
                        : List.copyOf(workLog.subList(workLog.size() - 3, workLog.size()));
                modelCalls++;
                action = model.nextAction(new StepInput(goal, step, escalateNow, pendingStuck,
                        obs, hints, handles, tail));
                pendingStuck = StuckDetector.Signal.NONE;
                if (action == null) {
                    return new RunResult(Outcome.FAILED, "model returned null action", null,
                            step, modelCalls, escalations, usedRouteReplay, workLog, null);
                }
            }

            // Handle terminal model actions.
            if (action.kind == UiAction.Kind.ANSWER) {
                workLog.add("Answered: " + action.text);
                return new RunResult(Outcome.SATISFIED, "answer returned", action.text,
                        step, modelCalls, escalations, usedRouteReplay, workLog, null);
            }
            if (action.kind == UiAction.Kind.NEEDS_USER) {
                workLog.add("Needs user: " + action.text);
                return new RunResult(Outcome.NEEDS_USER, action.text, null,
                        step, modelCalls, escalations, usedRouteReplay, workLog, null);
            }
            if (action.kind == UiAction.Kind.GIVE_UP) {
                workLog.add("Stopped: " + action.text);
                return new RunResult(Outcome.FAILED, action.text, null,
                        step, modelCalls, escalations, usedRouteReplay, workLog, null);
            }

            // Stage 7: Actuator safety veto (decision 22).
            UiSafetyGate.Veto veto = safetyGate.check(action, snap, scope, origin,
                    ownerPresent, pausedMode, auditWritable.getAsBoolean());
            if (veto != null) {
                workLog.add("Vetoed (" + veto.reason() + "): " + veto.detail());
                return new RunResult(Outcome.VETOED, veto.detail(), null,
                        step, modelCalls, escalations, usedRouteReplay, workLog, veto);
            }

            // Stage 8: Execute action (including blind vault fill, idempotent toggle, batches).
            ExecOutcome exec = executeOne(action, snap, scope, origin, ownerPresent, pausedMode, workLog);
            if (exec.veto != null) {
                workLog.add("Vetoed (" + exec.veto.reason() + "): " + exec.veto.detail());
                return new RunResult(Outcome.VETOED, exec.veto.detail(), null,
                        step, modelCalls, escalations, usedRouteReplay, workLog, exec.veto);
            }
            if (!exec.ok) {
                workLog.add("Action failed: " + exec.detail);
            }

            // Stage 9: Post-step settle check & stuck signal update.
            ScreenSnapshot after = platform.capture();
            pendingStuck = stuck.recordStep(action.actId(), after.signature.hash);
        }

        // Final done check at step cap.
        if (successWhen != null) {
            DoneOracle.Evaluation eval = successWhen.evaluate(platform.capture());
            if (eval.isDone()) {
                Outcome out = eval.status() == DoneOracle.Status.VERIFIED ? Outcome.VERIFIED : Outcome.SATISFIED;
                return new RunResult(out, eval.detail(), null, cap, modelCalls, escalations,
                        usedRouteReplay, workLog, null);
            }
        }
        return new RunResult(Outcome.STEP_CAP_REACHED, "reached step cap " + cap, null,
                cap, modelCalls, escalations, usedRouteReplay, workLog, null);
    }

    private record ExecOutcome(boolean ok, String detail, UiSafetyGate.Veto veto) { }

    private ExecOutcome executeOne(UiAction action, ScreenSnapshot snap, TaskScope scope,
            String origin, boolean ownerPresent, boolean pausedMode, List<String> workLog) {
        return switch (action.kind) {
            case TAP, LONG_PRESS -> {
                UiNode n = snap.nodeById(action.elementId);
                if (n == null || !n.visible || !n.enabled) {
                    yield new ExecOutcome(false, "target node missing or disabled: " + action.elementId, null);
                }
                boolean ok = platform.tap(n.bounds.centerX(), n.bounds.centerY());
                workLog.add("Tapped \"" + n.safeLabel() + "\"");
                yield new ExecOutcome(ok, ok ? "tapped" : "tap failed", null);
            }
            case SET_TOGGLE -> {
                UiNode n = snap.nodeById(action.elementId);
                if (n == null || !n.visible || !n.enabled || !n.checkable) {
                    yield new ExecOutcome(false, "toggle missing or disabled: " + action.elementId, null);
                }
                if (n.checked == action.wantToggleOn) {
                    workLog.add("Toggle \"" + n.safeLabel() + "\" already " + (n.checked ? "on" : "off"));
                    yield new ExecOutcome(true, "already in desired state", null);
                }
                boolean ok = platform.tap(n.bounds.centerX(), n.bounds.centerY());
                workLog.add("Toggled \"" + n.safeLabel() + "\" -> " + (action.wantToggleOn ? "on" : "off"));
                yield new ExecOutcome(ok, ok ? "toggled" : "toggle tap failed", null);
            }
            case TAP_SEQ -> {
                for (String id : action.elementIds) {
                    ScreenSnapshot live = platform.capture();
                    UiNode n = live.nodeById(id);
                    if (n == null || !n.visible || !n.enabled) {
                        yield new ExecOutcome(false, "tap_seq stopped at missing element " + id, null);
                    }
                    UiAction single = UiAction.tap(id);
                    UiSafetyGate.Veto v = safetyGate.check(single, live, scope, origin,
                            ownerPresent, pausedMode, auditWritable.getAsBoolean());
                    if (v != null) {
                        yield new ExecOutcome(false, v.detail(), v);
                    }
                    if (!platform.tap(n.bounds.centerX(), n.bounds.centerY())) {
                        yield new ExecOutcome(false, "tap_seq tap failed on " + id, null);
                    }
                }
                workLog.add("Tapped sequence (" + action.elementIds.size() + " elements)");
                yield new ExecOutcome(true, "tap_seq complete", null);
            }
            case ACT_SEQ -> {
                int limit = Math.min(MAX_ACT_SEQ, action.batch.size());
                String startSig = snap.signature.hash;
                for (int i = 0; i < limit; i++) {
                    ScreenSnapshot live = i == 0 ? snap : platform.capture();
                    if (i > 0 && !live.signature.hash.equals(startSig)) {
                        workLog.add("act_seq stopped early after screen changed at index " + i);
                        yield new ExecOutcome(true, "stopped on screen change", null);
                    }
                    UiAction sub = action.batch.get(i);
                    UiSafetyGate.Veto v = safetyGate.check(sub, live, scope, origin,
                            ownerPresent, pausedMode, auditWritable.getAsBoolean());
                    if (v != null) {
                        yield new ExecOutcome(false, v.detail(), v);
                    }
                    ExecOutcome subRes = executeOne(sub, live, scope, origin, ownerPresent, pausedMode, workLog);
                    if (!subRes.ok || subRes.veto != null) {
                        yield subRes;
                    }
                }
                yield new ExecOutcome(true, "act_seq complete", null);
            }
            case TYPE -> {
                UiNode n = snap.nodeById(action.elementId);
                if (n == null || !n.editable || !n.enabled) {
                    yield new ExecOutcome(false, "editable field missing: " + action.elementId, null);
                }
                char[] chars = action.text == null ? new char[0] : action.text.toCharArray();
                try {
                    boolean ok = platform.setText(snap, n, chars);
                    workLog.add("Typed into \"" + n.safeLabel() + "\"");
                    yield new ExecOutcome(ok, ok ? "typed" : "setText failed", null);
                } finally {
                    Arrays.fill(chars, '\0');
                }
            }
            case FILL_VAULT -> executeVaultFill(action, snap, scope, origin, ownerPresent, pausedMode, workLog);
            case SCROLL -> executeScroll(action, snap, workLog);
            case BACK -> {
                boolean ok = platform.globalBack();
                workLog.add("Pressed Back");
                yield new ExecOutcome(ok, ok ? "back" : "back failed", null);
            }
            case HOME -> {
                boolean ok = platform.globalHome();
                workLog.add("Pressed Home");
                yield new ExecOutcome(ok, ok ? "home" : "home failed", null);
            }
            case OPEN_APP -> {
                boolean ok = platform.openApp(action.targetPackage);
                workLog.add("Opened " + action.targetPackage);
                yield new ExecOutcome(ok, ok ? "opened" : "open failed", null);
            }
            case TAP_POINT -> {
                Map<String, CoordTransform.Record> map = new LinkedHashMap<>();
                CoordTransform.Record rec = CoordTransform.Record.builder(action.imageId)
                        .capturedUptimeMs(snap.capturedUptimeMs)
                        .treeGen(snap.treeGen)
                        .screenSig(snap.signature.hash)
                        .displaySize(snap.dispW, snap.dispH)
                        .naturalSize(snap.natW, snap.natH)
                        .rotation(snap.rotation)
                        .densityDpi(snap.densityDpi)
                        .crop(new UiRect(0, 0, snap.dispW, snap.dispH))
                        .insets(snap.insets)
                        .build();
                map.put(action.imageId, rec);
                CoordTransform.Resolution res = CoordTransform.resolvePoint(map, action.imageId,
                        action.imageId, action.coords[0], action.coords[1], snap,
                        clockUptimeMs.getAsLong(), scope == null ? Set.of() : scope.apps,
                        ScreenSnapshot.TreeTrust.TREE_PARTIAL);
                if (!res.ok) {
                    yield new ExecOutcome(false, "coord rejected: " + res.reject.wire, null);
                }
                boolean ok = platform.tap(res.displayPoint.x(), res.displayPoint.y());
                workLog.add("Tapped point (" + res.displayPoint.x() + "," + res.displayPoint.y() + ")");
                yield new ExecOutcome(ok, ok ? "tapped point" : "tap failed", null);
            }
            default -> new ExecOutcome(false, "unsupported action kind " + action.kind, null);
        };
    }

    /** Blindly resolves and injects a {@link OwnerVault} field directly into a verified field. */
    private ExecOutcome executeVaultFill(UiAction action, ScreenSnapshot snap, TaskScope scope,
            String origin, boolean ownerPresent, boolean pausedMode, List<String> workLog) {
        if (vault == null) {
            return new ExecOutcome(false, "vault unavailable",
                    new UiSafetyGate.Veto("permission_denied", "vault", action.actId(), "vault not configured"));
        }
        UiNode n = snap.nodeById(action.elementId);
        if (n == null || !n.visible || !n.enabled) {
            return new ExecOutcome(false, "target field not visible: " + action.elementId, null);
        }
        String pkg = (n.windowPkg != null && !n.windowPkg.isEmpty()) ? n.windowPkg : snap.foregroundPackage;
        OwnerVault.FillRequest req = new OwnerVault.FillRequest(
                action.vaultRef, action.vaultField, origin, ownerPresent, pausedMode,
                scope == null ? Set.of() : scope.apps, pkg, snap.activeDomain,
                n.editable, n.password, n.secretAutofillHint, n.otpHint);
        try (OwnerVault.FillResolution res = vault.resolveForFill(req)) {
            if (!res.allowed) {
                return new ExecOutcome(false, res.detail,
                        new UiSafetyGate.Veto(res.vetoReason, "vault", action.actId(), res.detail));
            }
            if (res.confirmation != OwnerVault.Confirmation.NONE
                    && !platform.confirmVaultFill(res.confirmation, res.announcementSummary)) {
                return new ExecOutcome(false, "owner did not confirm vault fill",
                        new UiSafetyGate.Veto("needs_confirmation", "vault", action.actId(),
                                "vault fill confirmation declined"));
            }
            char[] secretChars = res.valueChars();
            try {
                boolean ok = platform.setText(snap, n, secretChars);
                workLog.add("Vault filled " + action.vaultRef + "#" + action.vaultField + " [redacted]");
                return new ExecOutcome(ok, ok ? "vault filled [redacted]" : "vault setText failed", null);
            } finally {
                if (secretChars != null) {
                    Arrays.fill(secretChars, '\0');
                }
            }
        }
    }

    /** Maps content-intent scroll directions to physical swipe vectors (RTL & reverseLayout aware). */
    private ExecOutcome executeScroll(UiAction action, ScreenSnapshot snap, List<String> workLog) {
        UiNode container = action.elementId != null ? snap.nodeById(action.elementId) : null;
        UiRect r = container != null && !container.bounds.isEmpty()
                ? container.bounds : new UiRect(0, snap.insets.top, snap.dispW, snap.dispH - snap.insets.bottom);
        boolean rev = container != null && container.reverseLayout;
        boolean rtl = container != null && container.rtl;
        int cx = r.centerX();
        int cy = r.centerY();
        int dy = Math.max(100, (int) (r.height() * 0.35));
        int dx = Math.max(100, (int) (r.width() * 0.35));
        int sx = cx, sy = cy, ex = cx, ey = cy;
        switch (action.scrollToward) {
            case END -> {
                // Reveal content below: finger swipes upward (or downward if reverseLayout).
                sy = rev ? cy - dy / 2 : cy + dy / 2;
                ey = rev ? cy + dy / 2 : cy - dy / 2;
            }
            case START -> {
                sy = rev ? cy + dy / 2 : cy - dy / 2;
                ey = rev ? cy - dy / 2 : cy + dy / 2;
            }
            case NEXT -> {
                // Reveal next item horizontally: finger swipes left in LTR, right in RTL.
                sx = rtl ? cx - dx / 2 : cx + dx / 2;
                ex = rtl ? cx + dx / 2 : cx - dx / 2;
            }
            case PREV -> {
                sx = rtl ? cx + dx / 2 : cx - dx / 2;
                ex = rtl ? cx - dx / 2 : cx + dx / 2;
            }
        }
        boolean ok = platform.scrollVector(sx, sy, ex, ey);
        workLog.add("Scrolled toward " + action.scrollToward);
        return new ExecOutcome(ok, ok ? "scrolled" : "scroll failed", null);
    }

    private static UiAction buildActionFromRouteStep(AppMemory.RouteStep rs, ScreenSnapshot snap) {
        UiNode target = rs.locator == null ? null : rs.locator.resolve(snap);
        return switch (rs.actionKind) {
            case TAP -> target == null ? null : UiAction.tap(target.id);
            case SET_TOGGLE -> target == null ? null : UiAction.setToggle(target.id, "on".equalsIgnoreCase(rs.arg));
            case SCROLL -> UiAction.scroll(target == null ? null : target.id,
                    UiAction.ScrollToward.valueOf(rs.arg));
            case BACK -> new UiAction.Builder(UiAction.Kind.BACK).build();
            case HOME -> new UiAction.Builder(UiAction.Kind.HOME).build();
            default -> null;
        };
    }
}
