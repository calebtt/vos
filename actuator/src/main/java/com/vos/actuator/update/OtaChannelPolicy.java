package com.vos.actuator.update;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * VOS OTA update channel policy (decision 41): the 72-hour upstream miss rule (M4-IMG-03 #181)
 * and the last-3 signed builds no-wipe rollback policy (M4-IMG-04 #182).
 *
 * <ul>
 *   <li>Retains up to {@link #MAX_RETAINED_RELEASES} signed releases, newest first. Releases must
 *       carry a verified signature from the pinned signer key and a strictly increasing
 *       versionCode; unsigned, foreign-key, or non-monotonic manifests are refused.</li>
 *   <li>Miss rule: a VOS build should follow each upstream GrapheneOS release within
 *       {@link #TARGET_LAG_MS}. Lag over the target yields a plain owner notice and an audit
 *       event.</li>
 *   <li>Rollback: permitted only to an older build still in the retained window, signed with the
 *       pinned key. Rollbacks that would need a data wipe are refused unless the owner explicitly
 *       accepts the wipe. Every check is audited.</li>
 * </ul>
 *
 * <p>Pure Java; signature verification itself happens upstream of this class (the caller passes
 * the result), so this policy is fully JVM-testable.
 */
public final class OtaChannelPolicy {
    public static final int MAX_RETAINED_RELEASES = 3;
    public static final long TARGET_LAG_MS = 72L * 3600 * 1000;

    public enum AcceptOutcome {
        ACCEPTED,
        REFUSED_UNSIGNED,
        REFUSED_FOREIGN_KEY,
        REFUSED_NON_MONOTONIC
    }

    public enum ChannelHealth {
        /** VOS build shipped within 72h of upstream, or upstream is under 72h old and pending. */
        ON_TIME,
        /** VOS build shipped, but more than 72h after upstream. */
        DELAYED_OVER_72H,
        /** No VOS build for the latest upstream release and more than 72h have passed. */
        MISSED_UPSTREAM
    }

    public enum RollbackOutcome {
        PERMITTED_NO_WIPE,
        PERMITTED_WITH_WIPE,
        REFUSED_NOT_OLDER,
        REFUSED_UNKNOWN_CURRENT,
        REFUSED_OUTSIDE_WINDOW,
        REFUSED_FOREIGN_KEY,
        REFUSED_REQUIRES_WIPE
    }

    public record AcceptResult(AcceptOutcome outcome, String reason) {
        public boolean accepted() {
            return outcome == AcceptOutcome.ACCEPTED;
        }
    }

    /**
     * @param lagMs observed lag (build lag if shipped, else time since upstream)
     * @param ownerNotice plain-language notice for the owner, or {@code null} when on time
     */
    public record HealthReport(ChannelHealth health, long lagMs, String ownerNotice) {
        public boolean overTarget() {
            return health != ChannelHealth.ON_TIME;
        }
    }

    public record RollbackDecision(RollbackOutcome outcome, boolean wipeRequired, String reason) {
        public boolean permitted() {
            return outcome == RollbackOutcome.PERMITTED_NO_WIPE
                    || outcome == RollbackOutcome.PERMITTED_WITH_WIPE;
        }
    }

    private final String pinnedSignerKeyId;
    private final Consumer<Map<String, Object>> audit;
    private final LongSupplier clock;
    private final List<OtaReleaseManifest> retained = new ArrayList<>(); // newest first
    private long highestVersionCode;

    public OtaChannelPolicy(String pinnedSignerKeyId, Consumer<Map<String, Object>> audit, LongSupplier clock) {
        if (pinnedSignerKeyId == null || pinnedSignerKeyId.isBlank()) {
            throw new IllegalArgumentException("pinnedSignerKeyId must not be blank");
        }
        this.pinnedSignerKeyId = pinnedSignerKeyId.trim();
        this.audit = Objects.requireNonNull(audit, "audit");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Offers a release to the channel.
     *
     * @param signatureVerified result of verifying the OTA signature against {@code signerKeyId}
     */
    public synchronized AcceptResult accept(OtaReleaseManifest manifest, boolean signatureVerified) {
        Objects.requireNonNull(manifest, "manifest");
        AcceptResult result;
        if (!signatureVerified) {
            result = new AcceptResult(AcceptOutcome.REFUSED_UNSIGNED, "signature not verified");
        } else if (!pinnedSignerKeyId.equals(manifest.signerKeyId())) {
            result = new AcceptResult(AcceptOutcome.REFUSED_FOREIGN_KEY, "signer key is not the pinned VOS release key");
        } else if (manifest.versionCode() <= highestVersionCode) {
            result = new AcceptResult(AcceptOutcome.REFUSED_NON_MONOTONIC,
                    "versionCode " + manifest.versionCode() + " is not above " + highestVersionCode);
        } else {
            retained.add(0, manifest);
            while (retained.size() > MAX_RETAINED_RELEASES) {
                retained.remove(retained.size() - 1);
            }
            highestVersionCode = manifest.versionCode();
            result = new AcceptResult(AcceptOutcome.ACCEPTED, "retained");
        }
        Map<String, Object> e = event("ota.release_offer");
        e.put("version_code", manifest.versionCode());
        e.put("signer_key_id", manifest.signerKeyId());
        e.put("signature_verified", signatureVerified);
        e.put("outcome", result.outcome().name());
        e.put("reason", result.reason());
        audit.accept(e);
        return result;
    }

    /** Retained signed releases, newest first (at most {@link #MAX_RETAINED_RELEASES}). */
    public synchronized List<OtaReleaseManifest> retainedReleases() {
        return Collections.unmodifiableList(new ArrayList<>(retained));
    }

    /**
     * Evaluates the 72-hour miss rule against the latest upstream GrapheneOS release.
     *
     * <p>If a retained VOS build covers that upstream release (its {@code upstreamPublishedAtMs}
     * is at or after it), lag is {@code vosBuiltAtMs - latestUpstreamPublishedAtMs}; otherwise lag
     * is {@code now - latestUpstreamPublishedAtMs}.
     */
    public synchronized HealthReport evaluateMissRule(long latestUpstreamPublishedAtMs) {
        if (latestUpstreamPublishedAtMs <= 0) {
            throw new IllegalArgumentException("latestUpstreamPublishedAtMs must be positive");
        }
        OtaReleaseManifest covering = null;
        for (OtaReleaseManifest m : retained) { // newest first; take the earliest covering build
            if (m.upstreamPublishedAtMs() >= latestUpstreamPublishedAtMs) {
                covering = m;
            }
        }
        ChannelHealth health;
        long lag;
        String notice = null;
        if (covering != null) {
            lag = Math.max(0, covering.vosBuiltAtMs() - latestUpstreamPublishedAtMs);
            health = lag > TARGET_LAG_MS ? ChannelHealth.DELAYED_OVER_72H : ChannelHealth.ON_TIME;
            if (health == ChannelHealth.DELAYED_OVER_72H) {
                notice = "VOS " + covering.vosVersion() + " shipped " + hours(lag)
                        + " hours after the GrapheneOS security update it is based on, longer than "
                        + "the 72-hour target.";
            }
        } else {
            lag = Math.max(0, clock.getAsLong() - latestUpstreamPublishedAtMs);
            health = lag > TARGET_LAG_MS ? ChannelHealth.MISSED_UPSTREAM : ChannelHealth.ON_TIME;
            if (health == ChannelHealth.MISSED_UPSTREAM) {
                notice = "A GrapheneOS security update came out " + hours(lag)
                        + " hours ago and VOS has not shipped a matching update yet. The 72-hour "
                        + "target was missed. Your phone stays on its current build until VOS catches up.";
            }
        }
        if (health != ChannelHealth.ON_TIME) {
            Map<String, Object> e = event("ota.miss_rule");
            e.put("health", health.name());
            e.put("lag_ms", lag);
            e.put("target_lag_ms", TARGET_LAG_MS);
            e.put("upstream_published_at_ms", latestUpstreamPublishedAtMs);
            if (covering != null) {
                e.put("version_code", covering.versionCode());
            }
            audit.accept(e);
        }
        return new HealthReport(health, lag, notice);
    }

    /** Rollback check with no explicit wipe acceptance. */
    public RollbackDecision evaluateRollback(
            long currentVersionCode, long targetVersionCode, boolean sameSecurityPatchOrCompatibleData) {
        return evaluateRollback(currentVersionCode, targetVersionCode, sameSecurityPatchOrCompatibleData, false);
    }

    /**
     * No-wipe rollback drill check (M4-IMG-04 #182).
     *
     * @param sameSecurityPatchOrCompatibleData caller-verified that the target shares the security
     *     patch level or that user data is compatible with it
     * @param ownerAcceptsWipe owner explicitly accepted a data wipe for an incompatible rollback
     */
    public synchronized RollbackDecision evaluateRollback(
            long currentVersionCode,
            long targetVersionCode,
            boolean sameSecurityPatchOrCompatibleData,
            boolean ownerAcceptsWipe) {
        OtaReleaseManifest current = find(currentVersionCode);
        OtaReleaseManifest target = find(targetVersionCode);
        RollbackDecision d;
        if (targetVersionCode >= currentVersionCode) {
            d = new RollbackDecision(RollbackOutcome.REFUSED_NOT_OLDER, false, "target is not older than current");
        } else if (current == null) {
            d = new RollbackDecision(RollbackOutcome.REFUSED_UNKNOWN_CURRENT, false,
                    "current build is not a retained signed VOS release");
        } else if (target == null) {
            d = new RollbackDecision(RollbackOutcome.REFUSED_OUTSIDE_WINDOW, false,
                    "target is outside the last " + MAX_RETAINED_RELEASES + " signed VOS builds");
        } else if (!pinnedSignerKeyId.equals(target.signerKeyId())) {
            d = new RollbackDecision(RollbackOutcome.REFUSED_FOREIGN_KEY, false,
                    "target is not signed with the pinned VOS release key");
        } else {
            boolean wipe = !sameSecurityPatchOrCompatibleData
                    || targetVersionCode < current.minNoWipeRollbackFromVersionCode();
            if (!wipe) {
                d = new RollbackDecision(RollbackOutcome.PERMITTED_NO_WIPE, false, "compatible signed build in window");
            } else if (ownerAcceptsWipe) {
                d = new RollbackDecision(RollbackOutcome.PERMITTED_WITH_WIPE, true,
                        "incompatible data; owner explicitly accepted wipe");
            } else {
                d = new RollbackDecision(RollbackOutcome.REFUSED_REQUIRES_WIPE, true,
                        "rollback would require a data wipe (security patch or data format incompatible)");
            }
        }
        Map<String, Object> e = event("ota.rollback_check");
        e.put("current_version_code", currentVersionCode);
        e.put("target_version_code", targetVersionCode);
        e.put("compatible_data", sameSecurityPatchOrCompatibleData);
        e.put("owner_accepts_wipe", ownerAcceptsWipe);
        e.put("outcome", d.outcome().name());
        e.put("wipe_required", d.wipeRequired());
        e.put("reason", d.reason());
        audit.accept(e);
        return d;
    }

    private OtaReleaseManifest find(long versionCode) {
        for (OtaReleaseManifest m : retained) {
            if (m.versionCode() == versionCode) {
                return m;
            }
        }
        return null;
    }

    private Map<String, Object> event(String name) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("event", name);
        e.put("at_ms", clock.getAsLong());
        return e;
    }

    private static long hours(long ms) {
        return ms / (3600L * 1000);
    }
}
