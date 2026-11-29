package com.vos.actuator.trust;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Actuator-owned owner presence tracker ({@code docs/TARGET-PLAN.md} §5.7).
 *
 * <p>Presence holds when either leg is valid:
 * <ul>
 *   <li><b>Leg (a) — Headset:</b> an allowlisted bonded headset has maintained an unbroken ACL
 *       link continuously since the last <i>human</i> unlock (credential or biometric — never a
 *       {@code TrustAgentService.grantTrust} auto-unlock!), and the current turn was summoned from
 *       that headset or from the unlocked phone.</li>
 *   <li><b>Leg (b) — Hands:</b> the phone is unlocked and interactive, and the physical touch panel
 *       (boot-pinned device ID + descriptor) recorded a real human touch within the last 60 s.
 *       Injected or virtual devices ({@code vos-inject}, {@code uinput}, or any spoofed device ID)
 *       never count and are audited under {@code audit_class: "inject_spoof"}.</li>
 * </ul>
 *
 * <p>Presence gates irreversible acts, private reads on a locked phone, and Extend Unlock.
 * It NEVER unlocks a locked phone. All methods are synchronized and fail closed on missing
 * configuration or monotonic clock regressions.
 */
public final class OwnerPresence {
    /** §5.7 presence (b) physical-panel touch freshness window: 60 seconds. */
    public static final long HANDS_WINDOW_MS = 60_000L;

    public enum Leg { NONE, HEADSET, HANDS }

    public enum SummonSource {
        HEADSET,
        PHONE_UNLOCKED,
        PHONE_LOCKED,
        BACKGROUND
    }

    /** Immutable snapshot of a presence evaluation. */
    public record CheckResult(boolean present, Leg leg, String reason) {
        public static CheckResult present(Leg leg, String reason) {
            return new CheckResult(true, leg, reason);
        }

        public static CheckResult absent(String reason) {
            return new CheckResult(false, Leg.NONE, reason);
        }
    }

    private final LongSupplier uptimeMs;
    private final Consumer<Map<String, Object>> audit;

    private boolean locked = true;
    private boolean interactive = false;

    // Boot-pinned physical touchscreen identity (panel-only rule, §5.7).
    private boolean panelPinned = false;
    private int pinnedPanelDeviceId = -1;
    private String pinnedPanelDescriptor = "";
    private long lastPhysicalTouchMs = -1L;

    // Leg (a): bonded allowlisted headsets and observed unbroken ACL links since last human unlock.
    private final Set<String> allowlistedHeadsets = new HashSet<>();
    private final Map<String, Long> aclConnectedSinceMs = new HashMap<>();
    private final Set<String> unbrokenSinceHumanUnlock = new HashSet<>();
    private long lastHumanUnlockMs = -1L;

    public OwnerPresence(LongSupplier uptimeMs, Consumer<Map<String, Object>> audit) {
        this.uptimeMs = Objects.requireNonNull(uptimeMs, "uptimeMs");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** Replaces the owner's allowlisted bonded headset identifiers (e.g. normalized BT addresses). */
    public synchronized void setAllowlistedHeadsets(Set<String> headsetIds) {
        allowlistedHeadsets.clear();
        if (headsetIds != null) {
            for (String id : headsetIds) {
                String norm = normalizeId(id);
                if (!norm.isEmpty()) {
                    allowlistedHeadsets.add(norm);
                }
            }
        }
        // Drop any previously trusted headsets that were removed from the allowlist.
        unbrokenSinceHumanUnlock.retainAll(allowlistedHeadsets);
    }

    public synchronized Set<String> allowlistedHeadsets() {
        return Collections.unmodifiableSet(new HashSet<>(allowlistedHeadsets));
    }

    /**
     * Pins the built-in physical touchscreen's device ID and descriptor at boot (§5.7 panel-only
     * rule). Must be called before Leg (b) can ever report present; virtual/injected descriptors
     * are refused.
     */
    public synchronized boolean pinPhysicalPanel(int deviceId, String descriptor) {
        String normDesc = descriptor == null ? "" : descriptor.trim();
        if (deviceId < 0 || normDesc.isEmpty() || isSuspiciousVirtualDescriptor(normDesc)) {
            auditEvent("presence.panel_pin_refused", Map.of(
                    "device_id", deviceId,
                    "reason", "invalid_or_virtual_panel"));
            return false;
        }
        this.panelPinned = true;
        this.pinnedPanelDeviceId = deviceId;
        this.pinnedPanelDescriptor = normDesc;
        return true;
    }

    /**
     * Records a real human credential or biometric unlock. NEVER call this on a
     * {@code TrustAgentService.grantTrust} unlock (call {@link #onTrustAgentUnlock()} instead)
     * so presence (a) cannot self-renew indefinitely.
     */
    public synchronized void onHumanUnlock() {
        long now = uptimeMs.getAsLong();
        this.locked = false;
        this.interactive = true;
        this.lastHumanUnlockMs = now;
        // Promote only allowlisted headsets whose ACL link the actuator ALREADY observed connected
        // continuously prior to (or at) this human unlock.
        unbrokenSinceHumanUnlock.clear();
        for (String id : aclConnectedSinceMs.keySet()) {
            if (allowlistedHeadsets.contains(id)) {
                unbrokenSinceHumanUnlock.add(id);
            }
        }
    }

    /**
     * Records an Extend Unlock / TrustAgent {@code USER_PRESENT} broadcast. Does NOT create or
     * renew Leg (a) headset anchors and does NOT count as a human touch.
     */
    public synchronized void onTrustAgentUnlock() {
        this.locked = false;
        // Intentionally does NOT update lastHumanUnlockMs or promote any headset into
        // unbrokenSinceHumanUnlock.
    }

    /**
     * Records device lock (keyguard engaged). Clears unlocked state and touch freshness, while
     * preserving unbroken headset ACL anchors (which break only on {@link #onAclDisconnected}) so
     * §5.7 private reads on a locked phone can check {@link #checkLockedPrivateRead(String)}.
     * Irreversible acts still fail closed when locked via {@link #check}.
     */
    public synchronized void onDeviceLocked() {
        this.locked = true;
        this.interactive = false;
        this.lastPhysicalTouchMs = -1L;
    }

    /** Updates screen interactive state (screen on vs off/dozing). */
    public synchronized void onInteractiveChanged(boolean interactive) {
        this.interactive = interactive;
        if (!interactive) {
            this.lastPhysicalTouchMs = -1L;
        }
    }

    /**
     * Records {@code BluetoothDevice.ACTION_ACL_CONNECTED}. A headset connecting AFTER unlock
     * does NOT gain Leg (a) until the next human unlock (it lacked an unbroken link since unlock).
     */
    public synchronized void onAclConnected(String headsetId) {
        String norm = normalizeId(headsetId);
        if (norm.isEmpty()) {
            return;
        }
        aclConnectedSinceMs.putIfAbsent(norm, uptimeMs.getAsLong());
    }

    /**
     * Records {@code BluetoothDevice.ACTION_ACL_DISCONNECTED}. Immediately breaks Leg (a) for that
     * headset until the next human unlock, even if it later reconnects.
     */
    public synchronized void onAclDisconnected(String headsetId) {
        String norm = normalizeId(headsetId);
        if (norm.isEmpty()) {
            return;
        }
        aclConnectedSinceMs.remove(norm);
        unbrokenSinceHumanUnlock.remove(norm);
    }

    /**
     * Records an observed touchscreen motion event (§5.7 panel-only rule).
     *
     * @param deviceId            Android {@code InputDevice.getId()}
     * @param descriptor          Android {@code InputDevice.getDescriptor()}
     * @param virtualOrInjected   true if {@code InputDevice.isVirtual()} or flagged injected
     * @param sourceTag           diagnostic tag (e.g. "a11y", "uinput", "vos-inject")
     * @return true only if accepted as a genuine physical-panel human touch
     */
    public synchronized boolean onTouchEvent(
            int deviceId, String descriptor, boolean virtualOrInjected, String sourceTag) {
        String normDesc = descriptor == null ? "" : descriptor.trim();
        String normSource = sourceTag == null ? "" : sourceTag.trim();

        boolean suspicious = virtualOrInjected
                || isSuspiciousVirtualDescriptor(normDesc)
                || isSuspiciousVirtualDescriptor(normSource);
        boolean claimsPinnedId = panelPinned && deviceId == pinnedPanelDeviceId;
        boolean matchesPanel = panelPinned
                && deviceId == pinnedPanelDeviceId
                && pinnedPanelDescriptor.equals(normDesc);

        if (suspicious || (claimsPinnedId && !matchesPanel)) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("audit_class", "inject_spoof");
            fields.put("device_id", deviceId);
            fields.put("virtual_or_injected", virtualOrInjected);
            fields.put("claims_pinned_id", claimsPinnedId);
            fields.put("source", clip(normSource));
            auditEvent("presence.inject_spoof", fields);
            return false;
        }
        if (!panelPinned || !matchesPanel) {
            return false;
        }
        if (locked || !interactive) {
            return false;
        }
        this.lastPhysicalTouchMs = uptimeMs.getAsLong();
        return true;
    }

    public synchronized boolean isLocked() {
        return locked;
    }

    /** True once {@link #pinPhysicalPanel} accepted a physical touchscreen (Leg (b) is wired). */
    public synchronized boolean isPanelPinned() {
        return panelPinned;
    }

    public synchronized boolean isUnlockedAndInteractive() {
        return !locked && interactive;
    }

    /** True iff Leg (b) holds right now (unlocked, interactive, physical touch within 60 s). */
    public synchronized boolean hasRecentPhysicalTouch() {
        if (locked || !interactive || !panelPinned || lastPhysicalTouchMs < 0L) {
            return false;
        }
        long now = uptimeMs.getAsLong();
        long age = now - lastPhysicalTouchMs;
        return age >= 0L && age <= HANDS_WINDOW_MS;
    }

    /** True iff {@code headsetId} currently satisfies Leg (a)'s unbroken-ACL requirement. */
    public synchronized boolean hasUnbrokenHeadsetAcl(String headsetId) {
        String norm = normalizeId(headsetId);
        return !norm.isEmpty()
                && allowlistedHeadsets.contains(norm)
                && aclConnectedSinceMs.containsKey(norm)
                && unbrokenSinceHumanUnlock.contains(norm)
                && lastHumanUnlockMs >= 0L;
    }

    /** True iff any allowlisted headset currently has an unbroken ACL link since the last human unlock. */
    public synchronized boolean hasAnyUnbrokenHeadsetAcl() {
        for (String id : unbrokenSinceHumanUnlock) {
            if (hasUnbrokenHeadsetAcl(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Evaluates §5.7 presence specifically for private reads on a locked phone (requires an
     * allowlisted headset with an unbroken ACL link since the last human unlock). Never unlocks
     * the phone and never authorizes irreversible acts.
     */
    public synchronized CheckResult checkLockedPrivateRead(String summonHeadsetId) {
        if (hasUnbrokenHeadsetAcl(summonHeadsetId)) {
            return CheckResult.present(Leg.HEADSET, "locked_private_read_unbroken_headset_acl");
        }
        return CheckResult.absent("no_unbroken_headset_acl_for_locked_private_read");
    }

    /**
     * Evaluates §5.7 presence for a turn with the given summon source and optional headset ID.
     * Presence NEVER unlocks a locked phone: {@link SummonSource#PHONE_LOCKED} always fails closed
     * for acts requiring presence when locked, and {@link SummonSource#BACKGROUND} never has
     * headset presence.
     */
    public synchronized CheckResult check(SummonSource summonSource, String summonHeadsetId) {
        if (summonSource == null || summonSource == SummonSource.BACKGROUND) {
            return CheckResult.absent("background_or_unknown_summon");
        }
        if (hasRecentPhysicalTouch() && summonSource != SummonSource.PHONE_LOCKED) {
            return CheckResult.present(Leg.HANDS, "physical_panel_touch_within_60s");
        }
        if (locked) {
            return CheckResult.absent("device_locked");
        }
        if (summonSource == SummonSource.HEADSET) {
            if (hasUnbrokenHeadsetAcl(summonHeadsetId)) {
                return CheckResult.present(Leg.HEADSET, "headset_unbroken_acl_since_human_unlock");
            }
            return CheckResult.absent("headset_not_allowlisted_or_acl_broken");
        }
        if (summonSource == SummonSource.PHONE_UNLOCKED) {
            // §5.7 (a): unbroken allowlisted headset ACL + turn summoned from unlocked phone.
            for (String id : unbrokenSinceHumanUnlock) {
                if (hasUnbrokenHeadsetAcl(id)) {
                    return CheckResult.present(Leg.HEADSET, "unlocked_phone_with_unbroken_headset_acl");
                }
            }
            return CheckResult.absent("no_recent_panel_touch_and_no_unbroken_headset");
        }
        return CheckResult.absent("device_locked");
    }

    private void auditEvent(String event, Map<String, Object> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", event);
        line.putAll(fields);
        audit.accept(line);
    }

    private static boolean isSuspiciousVirtualDescriptor(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        return lower.contains("vos-inject")
                || lower.contains("uinput")
                || lower.contains("virtual")
                || lower.contains("instrumentation")
                || lower.contains("adb");
    }

    private static String normalizeId(String id) {
        return id == null ? "" : id.trim().toUpperCase(Locale.ROOT);
    }

    private static String clip(String s) {
        return s.length() > 48 ? s.substring(0, 48) : s;
    }
}
