package com.vos.vtb;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validation for a tool's {@code preferredModelClass} hint (TARGET-PLAN §3.2.1 "VTB hook",
 * M5-VTB-08 #214). A hint names a ModelRouter task class from a fixed allowlist, optionally with
 * a size suffix ({@code vision_step:large}). It can never name a vendor, model id, URL or host:
 * anything outside the grammar is refused, and nothing is trimmed or case-folded first. Owner policy always wins over a hint.
 */
public final class VtbModelClass {
    /** Task classes a provider may hint. */
    public static final Set<String> KNOWN_CLASSES;
    /** Optional size suffixes, cheapest first. */
    public static final Set<String> KNOWN_SIZES;

    private static final Pattern GRAMMAR = Pattern.compile("[a-z][a-z_]{0,31}(:[a-z]{1,8})?");

    static {
        Set<String> c = new LinkedHashSet<>();
        Collections.addAll(c, "fast_tool", "fast_text", "chat_text", "reasoning", "plan_long",
                "vision_step", "ui_step", "ui_verify", "summarize", "embed_search", "llm_text");
        KNOWN_CLASSES = Collections.unmodifiableSet(c);
        Set<String> s = new LinkedHashSet<>();
        Collections.addAll(s, "small", "medium", "large");
        KNOWN_SIZES = Collections.unmodifiableSet(s);
    }

    private VtbModelClass() {
    }

    /** True when {@code hint} is null (no hint) or a well-formed allowlisted class. */
    public static boolean isValid(String hint) {
        if (hint == null) {
            return true;
        }
        if (!GRAMMAR.matcher(hint).matches()) {
            return false;
        }
        int colon = hint.indexOf(':');
        String base = colon < 0 ? hint : hint.substring(0, colon);
        if (!KNOWN_CLASSES.contains(base)) {
            return false;
        }
        return colon < 0 || KNOWN_SIZES.contains(hint.substring(colon + 1));
    }

    /** Cost tier of a valid hint: small = 1, unsized or medium = 2, large = 3. */
    public static int costTier(String hint) {
        if (!isValid(hint) || hint == null) {
            throw new IllegalArgumentException("not a valid model class hint");
        }
        if (hint.endsWith(":small")) {
            return 1;
        }
        if (hint.endsWith(":large")) {
            return 3;
        }
        return 2;
    }

    /**
     * Applies the owner's cost cap. Returns the hint when it fits, or null when the router must
     * ignore it and use owner policy; a dropped hint is audited ({@link VtbAudit#MODEL_HINT}).
     */
    public static String applyOwnerCap(String providerPackage, String toolId, String hint,
            int ownerMaxTier, VtbAudit audit) {
        Objects.requireNonNull(audit, "audit");
        if (hint == null) {
            return null;
        }
        String reason = null;
        if (!isValid(hint)) {
            reason = "invalid";
        } else if (costTier(hint) > ownerMaxTier) {
            reason = "owner_cap";
        }
        if (reason == null) {
            return hint;
        }
        audit.record(VtbAudit.MODEL_HINT, VtbAudit.fields(
                "provider", providerPackage, "tool", toolId,
                "hint", isValid(hint) ? hint : "<invalid>",
                "decision", "ignored", "reason", reason,
                "ownerMaxTier", Integer.toString(ownerMaxTier)));
        return null;
    }
}
