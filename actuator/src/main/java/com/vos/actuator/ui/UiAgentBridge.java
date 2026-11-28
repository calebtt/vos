package com.vos.actuator.ui;

import com.vos.actuator.vault.OwnerVault;
import com.vos.actuator.vault.VaultEntry;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Actuator-side bridge backing {@code IVosActuator.observeScreen} and
 * {@code IVosActuator.executeUiAction}. Enforces open-turn authorization, Paused mode,
 * {@link UiSafetyGate}, {@link OwnerVault} blind injection, fail-closed auditing, and the acting
 * indicator. Pure JVM so every security and execution path is unit-tested without Android.
 */
public final class UiAgentBridge {
    /** Acting-indicator hook for state-changing UI calls. */
    public interface ActingHook {
        void started(String turnId);

        void ended(String turnId);
    }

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

    public UiAgentBridge(UiLoopController.Platform platform, ScreenSettler settler,
            UiSafetyGate safetyGate, OwnerVault vault, AppMemory appMemory,
            Predicate<String> turnAuthorized, BooleanSupplier pausedMode,
            BooleanSupplier ownerPresent, BooleanSupplier auditWritable,
            Consumer<Map<String, Object>> audit, ActingHook actingHook, LongSupplier clockUptimeMs) {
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
    }

    /** Captures a redacted observation + vault directory for an authorized open owner turn. */
    public String observe(String turnId, String scopeJson) {
        if (pausedMode.getAsBoolean()) {
            return errorJson("VETOED", "mode_paused", "agent is paused");
        }
        if (turnId == null || !turnAuthorized.test(turnId)) {
            return errorJson("FAILED", "permission_denied", "no open owner turn " + turnId);
        }
        TaskScope scope;
        try {
            scope = UiActionCodec.parseScope(scopeJson);
        } catch (IllegalArgumentException e) {
            return errorJson("FAILED", "bad_args", e.getMessage());
        }
        ScreenSnapshot snap = platform.capture();
        if (snap == null) {
            return errorJson("FAILED", "accessibility_off",
                    "VOS accessibility service is off or no active window is available");
        }
        ScreenSettler.State st = settler.state(clockUptimeMs.getAsLong());
        Set<String> allowed = scope.apps.isEmpty() && !snap.foregroundPackage.isEmpty()
                ? Set.of(snap.foregroundPackage) : scope.apps;
        AppMemory.LookupResult hints = appMemory == null ? null : appMemory.lookup(snap.foregroundPackage, snap.signature);
        List<VaultEntry.Handle> handles = vault == null ? List.of() : vault.listDirectory();
        String payload = UiActionCodec.encodeObservation(snap, st, allowed, hints, handles);

        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "ui.observe");
        line.put("turnId", turnId);
        line.put("foreground_pkg", snap.foregroundPackage);
        line.put("screen_sig", snap.signature.hash);
        line.put("settled", st.name());
        line.put("vault_handles", handles.size());
        line.put("text_bytes", payload.length());
        audit.accept(line);
        return payload;
    }

    /** Validates and executes one UI or blind-vault action for an authorized open owner turn. */
    public String execute(String turnId, String actionJson, String scopeJson) {
        if (pausedMode.getAsBoolean()) {
            return auditAndReturn(turnId, "unknown", "VETOED", "mode_paused", "agent is paused", null);
        }
        if (turnId == null || !turnAuthorized.test(turnId)) {
            return auditAndReturn(turnId, "unknown", "FAILED", "permission_denied",
                    "no open owner turn " + turnId, null);
        }
        TaskScope scope;
        UiAction action;
        try {
            scope = UiActionCodec.parseScope(scopeJson);
            action = UiActionCodec.parseAction(actionJson);
        } catch (IllegalArgumentException e) {
            return auditAndReturn(turnId, "bad_action", "FAILED", "bad_args", e.getMessage(), null);
        }
        ScreenSnapshot snap = platform.capture();
        if (snap == null) {
            return auditAndReturn(turnId, action.actId(), "FAILED", "accessibility_off",
                    "VOS accessibility service is off", null);
        }
        String origin = "owner_turn:" + turnId;
        UiSafetyGate.Veto veto = safetyGate.check(action, snap, scope, origin,
                ownerPresent.getAsBoolean(), pausedMode.getAsBoolean(), auditWritable.getAsBoolean());
        if (veto != null) {
            return auditAndReturn(turnId, action.actId(), "VETOED", veto.reason(), veto.detail(), veto);
        }

        boolean acts = action.changesState();
        if (acts && actingHook != null) {
            actingHook.started(turnId);
        }
        try {
            return runAction(turnId, action, snap, scope, origin);
        } finally {
            if (acts && actingHook != null) {
                actingHook.ended(turnId);
            }
        }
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
                boolean ok = platform.tap(n.bounds.centerX(), n.bounds.centerY());
                yield auditAndReturn(turnId, actId, ok ? "VERIFIED" : "FAILED", null,
                        ok ? "tapped " + n.safeLabel() : "gesture refused", null);
            }
            case SET_TOGGLE -> {
                UiNode n = snap.nodeById(action.elementId);
                if (n == null || !n.visible || !n.enabled || !n.checkable) {
                    yield auditAndReturn(turnId, actId, "FAILED", "missing_toggle",
                            "toggle node not checkable/enabled: " + action.elementId, null);
                }
                if (n.checked == action.wantToggleOn) {
                    yield auditAndReturn(turnId, actId, "VERIFIED", null,
                            "toggle already " + (n.checked ? "on" : "off"), null);
                }
                boolean ok = platform.tap(n.bounds.centerX(), n.bounds.centerY());
                yield auditAndReturn(turnId, actId, ok ? "VERIFIED" : "FAILED", null,
                        ok ? "toggled to " + (action.wantToggleOn ? "on" : "off") : "toggle tap failed", null);
            }
            case TYPE -> {
                UiNode n = snap.nodeById(action.elementId);
                if (n == null || !n.editable || !n.enabled) {
                    yield auditAndReturn(turnId, actId, "FAILED", "not_editable",
                            "target node is not editable: " + action.elementId, null);
                }
                char[] chars = action.text == null ? new char[0] : action.text.toCharArray();
                try {
                    boolean ok = platform.setText(n.id, chars);
                    yield auditAndReturn(turnId, actId, ok ? "VERIFIED" : "FAILED", null,
                            ok ? "text set" : "ACTION_SET_TEXT failed", null);
                } finally {
                    Arrays.fill(chars, '\0');
                }
            }
            case FILL_VAULT -> runVaultFill(turnId, action, snap, scope, origin);
            case BACK -> {
                boolean ok = platform.globalBack();
                yield auditAndReturn(turnId, actId, ok ? "VERIFIED" : "FAILED", null, "back", null);
            }
            case HOME -> {
                boolean ok = platform.globalHome();
                yield auditAndReturn(turnId, actId, ok ? "VERIFIED" : "FAILED", null, "home", null);
            }
            case OPEN_APP -> {
                boolean ok = platform.openApp(action.targetPackage);
                yield auditAndReturn(turnId, actId, ok ? "VERIFIED" : "FAILED", null,
                        ok ? "launched " + action.targetPackage : "launch refused", null);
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
                boolean ok = platform.scrollVector(sx, sy, ex, ey);
                yield auditAndReturn(turnId, actId, ok ? "VERIFIED" : "FAILED", null,
                        ok ? "scrolled " + action.scrollToward : "scroll gesture failed", null);
            }
            case TAP_SEQ -> {
                for (String id : action.elementIds) {
                    ScreenSnapshot live = platform.capture();
                    UiNode n = live == null ? null : live.nodeById(id);
                    if (n == null || !n.visible || !n.enabled) {
                        yield auditAndReturn(turnId, actId, "FAILED", "missing_node",
                                "tap_seq stopped at missing " + id, null);
                    }
                    UiSafetyGate.Veto v = safetyGate.check(UiAction.tap(id), live, scope, origin,
                            ownerPresent.getAsBoolean(), pausedMode.getAsBoolean(), auditWritable.getAsBoolean());
                    if (v != null) {
                        yield auditAndReturn(turnId, actId, "VETOED", v.reason(), v.detail(), v);
                    }
                    if (!platform.tap(n.bounds.centerX(), n.bounds.centerY())) {
                        yield auditAndReturn(turnId, actId, "FAILED", "tap_failed", "tap_seq failed at " + id, null);
                    }
                }
                yield auditAndReturn(turnId, actId, "VERIFIED", null,
                        "tap_seq completed (" + action.elementIds.size() + ")", null);
            }
            case ACT_SEQ -> {
                int done = 0;
                for (UiAction sub : action.batch) {
                    ScreenSnapshot live = platform.capture();
                    if (live == null) {
                        yield auditAndReturn(turnId, actId, "FAILED", "accessibility_off",
                                "act_seq lost screen at step " + done, null);
                    }
                    UiSafetyGate.Veto v = safetyGate.check(sub, live, scope, origin,
                            ownerPresent.getAsBoolean(), pausedMode.getAsBoolean(), auditWritable.getAsBoolean());
                    if (v != null) {
                        yield auditAndReturn(turnId, actId, "VETOED", v.reason(), v.detail(), v);
                    }
                    String subRes = runAction(turnId, sub, live, scope, origin);
                    try {
                        JSONObject sr = new JSONObject(subRes);
                        if (!"VERIFIED".equals(sr.optString("status"))) {
                            yield subRes;
                        }
                    } catch (JSONException e) {
                        yield subRes;
                    }
                    done++;
                }
                yield auditAndReturn(turnId, actId, "VERIFIED", null,
                        "act_seq completed (" + done + ")", null);
            }
            case NEEDS_USER -> auditAndReturn(turnId, actId, "NEEDS_USER", null, action.text, null);
            case ANSWER, GOAL_REACHED -> auditAndReturn(turnId, actId, "VERIFIED", null, action.text, null);
            case GIVE_UP -> auditAndReturn(turnId, actId, "FAILED", "give_up", action.text, null);
            default -> auditAndReturn(turnId, actId, "FAILED", "unsupported",
                    "unsupported action " + action.kind, null);
        };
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
                n.editable, n.password, n.secretAutofillHint);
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
                boolean ok = platform.setText(n.id, secret);
                return auditAndReturn(turnId, actId, ok ? "VERIFIED" : "FAILED", null,
                        ok ? "filled " + action.vaultRef + "#" + action.vaultField + " [redacted]"
                                : "vault setText failed", null);
            } finally {
                if (secret != null) {
                    Arrays.fill(secret, '\0');
                }
            }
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
