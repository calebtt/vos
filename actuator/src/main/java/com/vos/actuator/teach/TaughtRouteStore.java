package com.vos.actuator.teach;

import com.vos.actuator.FastTools;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Actuator-owned AppMemory store and rung-6 replayer for taught routes (decision 44, #251,
 * M3-TEACH-01 #252).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Only active {@code OWNER_TURN} origins may save, rewrite, rename, or delete taught routes;
 *       non-owner requests (notifications, VTB goals, schedules, untrusted pages) are refused and
 *       audited (M3-TEACH-01 (e)).</li>
 *   <li>Routes are written ONLY from a verified demonstration ({@link DemoRecorder.VerifiedDemo})
 *       or a verified step-loop run (decision 24).</li>
 *   <li>On replay: every step checks loose {@link TaughtRoute.ScreenSig} match; UI drift halts
 *       honestly and emits quoted demonstration hints; password steps stop with
 *       {@link ReplayStatus#NEEDS_USER}; missing slot values stop with
 *       {@link ReplayStatus#NEEDS_SLOT_VALUE}; irreversible steps require {@link TrustedPathConfirm}
 *       on EVERY replay (M3-TEACH-01 (f)).</li>
 * </ul>
 */
public final class TaughtRouteStore {
    public static final int MAX_ROUTES = 128;

    public enum CallerOrigin { OWNER_TURN, NOTIFICATION, VTB_GOAL, SCHEDULE, UNTRUSTED_PAGE, SESSION_OUT_OF_TURN }

    public enum ReplayStatus {
        VERIFIED,
        DRIFT_FALLBACK_TO_HINTS,
        NEEDS_USER,
        NEEDS_SLOT_VALUE,
        CANCELLED_TRUSTED_PATH,
        REFUSED_ORIGIN,
        FAILED
    }

    public record ReplayOutcome(
            ReplayStatus status,
            int completedSteps,
            String detail,
            String quotedHintsForStepLoop,
            String missingSlotName) { }

    /** Live UI seam for executing one replayed route step and checking the final done condition. */
    public interface ReplayPlatform {
        TaughtRoute.ScreenSig currentScreen();

        String currentScreenSafeText();

        boolean executeStep(TaughtRoute.TaughtStep step, String slotValueOrNull);
    }

    /** Mandatory TrustedPath confirmation callback invoked on EVERY irreversible replay step (M3-TEACH-01 (f)). */
    public interface TrustedPathConfirm {
        boolean confirmIrreversible(String routeName, TaughtRoute.TaughtStep step);
    }

    private final File file;
    private final LongSupplier clockMs;
    private final FastTools.AuditGate auditGate;
    private final Consumer<Map<String, Object>> audit;
    private final Map<String, TaughtRoute> routesByNormName = new LinkedHashMap<>();

    public TaughtRouteStore(
            File file,
            LongSupplier clockMs,
            FastTools.AuditGate auditGate,
            Consumer<Map<String, Object>> audit) {
        this.file = file;
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.auditGate = Objects.requireNonNull(auditGate, "auditGate");
        this.audit = Objects.requireNonNull(audit, "audit");
        loadFromDisk();
    }

    /** Saves a verified demonstration as a taught route. Refuses non-owner origins and unwritable audit. */
    public synchronized TaughtRoute saveVerifiedDemo(
            DemoRecorder.VerifiedDemo verified, CallerOrigin origin, String turnId) {
        if (origin != CallerOrigin.OWNER_TURN || turnId == null || turnId.isBlank()) {
            auditRefusal("teach.save_refused", origin, turnId, "not_owner_turn");
            return null;
        }
        if (!auditGate.writable() || verified == null) {
            auditRefusal("teach.save_refused", origin, turnId, "audit_unavailable_or_unverified");
            return null;
        }
        String norm = TaughtRoute.normalizeName(verified.name());
        if (norm.isEmpty()) {
            return null;
        }
        if (!routesByNormName.containsKey(norm) && routesByNormName.size() >= MAX_ROUTES) {
            auditRefusal("teach.save_refused", origin, turnId, "store_full");
            return null;
        }
        long now = clockMs.getAsLong();
        TaughtRoute route = new TaughtRoute(
                "rt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                verified.name(),
                verified.segments(),
                verified.confirmedDone(),
                now,
                now,
                1);
        Map<String, TaughtRoute> next = new LinkedHashMap<>(routesByNormName);
        next.put(norm, route);
        if (!persist(next)) {
            return null;
        }
        routesByNormName.clear();
        routesByNormName.putAll(next);
        auditEvent("teach.saved", Map.of(
                "route_id", route.routeId,
                "name", route.name,
                "segments", route.segments.size(),
                "steps", route.allSteps().size(),
                "turnId", turnId));
        return route;
    }

    /** Rewrites an existing route ONLY after a verified step-loop recovery run (M3-TEACH-01 (b)). */
    public synchronized TaughtRoute rewriteAfterVerifiedRun(
            String routeName,
            List<TaughtRoute.AppSegment> newSegments,
            TaughtRoute.DoneSpec confirmedDone,
            boolean doneVerified,
            CallerOrigin origin,
            String turnId) {
        if (origin != CallerOrigin.OWNER_TURN || !doneVerified || !auditGate.writable()) {
            auditRefusal("teach.rewrite_refused", origin, turnId,
                    !doneVerified ? "run_not_verified" : "not_owner_or_audit_unavailable");
            return null;
        }
        String norm = TaughtRoute.normalizeName(routeName);
        TaughtRoute existing = routesByNormName.get(norm);
        if (existing == null || newSegments == null || newSegments.isEmpty()) {
            return null;
        }
        TaughtRoute updated = new TaughtRoute(
                existing.routeId,
                existing.name,
                newSegments,
                confirmedDone != null ? confirmedDone : existing.doneSpec,
                existing.createdAtMs,
                clockMs.getAsLong(),
                existing.verifiedRunCount + 1);
        Map<String, TaughtRoute> next = new LinkedHashMap<>(routesByNormName);
        next.put(norm, updated);
        if (!persist(next)) {
            return null;
        }
        routesByNormName.clear();
        routesByNormName.putAll(next);
        auditEvent("teach.rewritten", Map.of(
                "route_id", updated.routeId,
                "name", updated.name,
                "verified_runs", updated.verifiedRunCount));
        return updated;
    }

    public synchronized TaughtRoute lookupByName(String name) {
        return routesByNormName.get(TaughtRoute.normalizeName(name));
    }

    public synchronized List<String> listNames() {
        List<String> out = new ArrayList<>(routesByNormName.size());
        for (TaughtRoute r : routesByNormName.values()) {
            out.add(r.name);
        }
        return List.copyOf(out);
    }

    public synchronized boolean rename(String oldName, String newName, CallerOrigin origin, String turnId) {
        if (origin != CallerOrigin.OWNER_TURN || !auditGate.writable()) {
            auditRefusal("teach.rename_refused", origin, turnId, "not_owner_or_audit_unavailable");
            return false;
        }
        String oldNorm = TaughtRoute.normalizeName(oldName);
        String newNorm = TaughtRoute.normalizeName(newName);
        TaughtRoute existing = routesByNormName.get(oldNorm);
        if (existing == null || newNorm.isEmpty() || routesByNormName.containsKey(newNorm)) {
            return false;
        }
        TaughtRoute renamed = new TaughtRoute(
                existing.routeId, newName.trim(), existing.segments, existing.doneSpec,
                existing.createdAtMs, clockMs.getAsLong(), existing.verifiedRunCount);
        Map<String, TaughtRoute> next = new LinkedHashMap<>(routesByNormName);
        next.remove(oldNorm);
        next.put(newNorm, renamed);
        if (!persist(next)) {
            return false;
        }
        routesByNormName.clear();
        routesByNormName.putAll(next);
        auditEvent("teach.renamed", Map.of("route_id", renamed.routeId, "to", renamed.name));
        return true;
    }

    public synchronized boolean delete(String name, CallerOrigin origin, String turnId) {
        if (origin != CallerOrigin.OWNER_TURN) {
            auditRefusal("teach.delete_refused", origin, turnId, "not_owner_turn");
            return false;
        }
        String norm = TaughtRoute.normalizeName(name);
        TaughtRoute existing = routesByNormName.get(norm);
        if (existing == null) {
            return false;
        }
        Map<String, TaughtRoute> next = new LinkedHashMap<>(routesByNormName);
        next.remove(norm);
        if (!persist(next)) {
            return false;
        }
        routesByNormName.clear();
        routesByNormName.putAll(next);
        auditEvent("teach.deleted", Map.of("route_id", existing.routeId, "name", existing.name));
        return true;
    }

    /**
     * Replays a taught route (rung 6 first) checking loose screen signatures on every step,
     * stopping with {@link ReplayStatus#NEEDS_USER} on password steps, confirming irreversible acts
     * through {@code trustedPathConfirm} on EVERY replay, and verifying the done condition at end.
     */
    public ReplayOutcome replay(
            String routeName,
            Map<String, String> slotValues,
            CallerOrigin origin,
            String turnId,
            ReplayPlatform platform,
            TrustedPathConfirm trustedPathConfirm,
            DemoRecorder.DoneOracle doneOracle) {
        if (origin != CallerOrigin.OWNER_TURN || turnId == null || turnId.isBlank()) {
            auditRefusal("teach.replay_refused", origin, turnId, "not_owner_turn");
            return new ReplayOutcome(ReplayStatus.REFUSED_ORIGIN, 0, "replay requires owner turn", "", null);
        }
        if (!auditGate.writable()) {
            return new ReplayOutcome(ReplayStatus.FAILED, 0, "audit unavailable", "", null);
        }
        TaughtRoute route = lookupByName(routeName);
        if (route == null) {
            return new ReplayOutcome(ReplayStatus.FAILED, 0, "no taught route named " + routeName, "", null);
        }

        List<TaughtRoute.TaughtStep> steps = route.allSteps();
        int done = 0;
        for (int i = 0; i < steps.size(); i++) {
            TaughtRoute.TaughtStep step = steps.get(i);
            TaughtRoute.ScreenSig liveSig = platform.currentScreen();
            if (!step.screenSig().matchesLoose(liveSig)) {
                auditEvent("teach.replay_drift", Map.of(
                        "route_id", route.routeId,
                        "step_index", i,
                        "expected_pkg", step.screenSig().pkg(),
                        "live_pkg", liveSig == null ? "" : liveSig.pkg()));
                return new ReplayOutcome(
                        ReplayStatus.DRIFT_FALLBACK_TO_HINTS,
                        done,
                        "UI drifted at step " + (i + 1) + "; falling back to step loop with quoted hints",
                        route.toQuotedHints(),
                        null);
            }
            if (step.kind() == TaughtRoute.ActionKind.PASSWORD_STEP) {
                auditEvent("teach.replay_needs_user", Map.of("route_id", route.routeId, "step_index", i));
                return new ReplayOutcome(
                        ReplayStatus.NEEDS_USER,
                        done,
                        "password step requires owner input",
                        "",
                        null);
            }
            String slotVal = null;
            if (step.kind() == TaughtRoute.ActionKind.TYPE_SLOT) {
                slotVal = slotValues == null ? null : slotValues.get(step.slotName());
                if (slotVal == null || slotVal.isEmpty()) {
                    return new ReplayOutcome(
                            ReplayStatus.NEEDS_SLOT_VALUE,
                            done,
                            "missing value for slot " + step.slotName(),
                            "",
                            step.slotName());
                }
            }
            if (step.irreversible() || step.kind() == TaughtRoute.ActionKind.COMMIT_TAP) {
                if (trustedPathConfirm == null || !trustedPathConfirm.confirmIrreversible(route.name, step)) {
                    auditEvent("teach.replay_cancelled_trusted_path", Map.of(
                            "route_id", route.routeId,
                            "step_index", i));
                    return new ReplayOutcome(
                            ReplayStatus.CANCELLED_TRUSTED_PATH,
                            done,
                            "irreversible step not confirmed by trusted path",
                            "",
                            null);
                }
            }
            if (!platform.executeStep(step, slotVal)) {
                return new ReplayOutcome(
                        ReplayStatus.DRIFT_FALLBACK_TO_HINTS,
                        done,
                        "step execution failed at step " + (i + 1),
                        route.toQuotedHints(),
                        null);
            }
            done++;
        }

        boolean verified = doneOracle != null
                && doneOracle.verify(route.doneSpec, platform.currentScreen(), platform.currentScreenSafeText());
        auditEvent("teach.replay_finished", Map.of(
                "route_id", route.routeId,
                "steps", done,
                "verified", verified));
        return verified
                ? new ReplayOutcome(ReplayStatus.VERIFIED, done, "verified", "", null)
                : new ReplayOutcome(ReplayStatus.DRIFT_FALLBACK_TO_HINTS, done,
                        "done check did not hold after replay", route.toQuotedHints(), null);
    }

    private void loadFromDisk() {
        if (file == null || !file.isFile()) {
            return;
        }
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && routesByNormName.size() < MAX_ROUTES; i++) {
                TaughtRoute r = TaughtRoute.fromJson(arr.getJSONObject(i));
                routesByNormName.put(TaughtRoute.normalizeName(r.name), r);
            }
        } catch (IOException | JSONException | IllegalArgumentException e) {
            auditEvent("teach.load_failed", Map.of("error", e.getClass().getSimpleName()));
            routesByNormName.clear();
        }
    }

    private boolean persist(Map<String, TaughtRoute> next) {
        if (file == null) {
            return true;
        }
        try {
            JSONArray arr = new JSONArray();
            for (TaughtRoute r : next.values()) {
                arr.put(r.toJson());
            }
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("cannot create " + dir);
            }
            File tmp = new File(dir, file.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException | JSONException e) {
            auditEvent("teach.persist_failed", Map.of("error", e.getClass().getSimpleName()));
            return false;
        }
    }

    private void auditRefusal(String event, CallerOrigin origin, String turnId, String reason) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("origin", origin == null ? "null" : origin.name());
        fields.put("turnId", turnId == null ? "" : turnId);
        fields.put("reason", reason);
        auditEvent(event, fields);
    }

    private void auditEvent(String event, Map<String, Object> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(fields);
        audit.accept(line);
    }
}
