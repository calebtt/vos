package com.vos.vtb;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One tool from a provider's {@code vtb_tools.json} (TARGET-PLAN §3.4). Immutable; the
 * constructor validates every field and throws {@link IllegalArgumentException} on bad input.
 * The declared effect class is the provider's claim; the registry stores the effective class
 * after {@link VtbEffectFloor}.
 */
public final class VtbToolSpec {
    /** Dotted lower-case id, at least two segments: {@code notes.create}. */
    public static final Pattern TOOL_ID = Pattern.compile(
            "[a-z][a-z0-9_]{0,31}(\\.[a-z][a-z0-9_]{0,31}){1,5}");
    /** Upper bound on description length. */
    public static final int MAX_DESCRIPTION = 512;

    private final String toolId;
    private final String description;
    private final VtbEffectClass declaredEffectClass;
    private final String preferredModelClass;
    private final boolean oracleRequired;

    public VtbToolSpec(String toolId, String description, VtbEffectClass declaredEffectClass,
            String preferredModelClass, boolean oracleRequired) {
        if (toolId == null || !TOOL_ID.matcher(toolId).matches()) {
            throw new IllegalArgumentException("invalid tool id");
        }
        if (description == null || description.isEmpty()
                || description.length() > MAX_DESCRIPTION) {
            throw new IllegalArgumentException("description must be 1.." + MAX_DESCRIPTION
                    + " chars");
        }
        String hint = preferredModelClass;
        if (!VtbModelClass.isValid(hint)) {
            throw new IllegalArgumentException("preferredModelClass not in the allowlist");
        }
        this.toolId = toolId;
        this.description = description;
        this.declaredEffectClass = Objects.requireNonNull(declaredEffectClass,
                "declaredEffectClass");
        this.preferredModelClass = hint;
        this.oracleRequired = oracleRequired;
    }

    /** A tool with no model hint whose results the OS must verify. */
    public VtbToolSpec(String toolId, String description, VtbEffectClass declaredEffectClass) {
        this(toolId, description, declaredEffectClass, null, true);
    }

    public String toolId() {
        return toolId;
    }

    public String description() {
        return description;
    }

    public VtbEffectClass declaredEffectClass() {
        return declaredEffectClass;
    }

    /** Allowlisted hint, or null. */
    public String preferredModelClass() {
        return preferredModelClass;
    }

    /**
     * Whether calls must pass the OS's independent oracle to count as verified. The registry
     * forces this on for any tool whose effective class is above READ.
     */
    public boolean oracleRequired() {
        return oracleRequired;
    }
}
