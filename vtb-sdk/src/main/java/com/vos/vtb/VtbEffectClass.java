package com.vos.vtb;

import java.util.Locale;

/**
 * What a tool call does to the world, ordered by severity (TARGET-PLAN §3.4, M5-VTB-04 #210).
 * {@link #ordinal()} is the severity order: a later constant is always the stricter class.
 */
public enum VtbEffectClass {
    /** Observes only; nothing changes. */
    READ,
    /** Changes state the owner can undo (create a note, add an event). */
    REVERSIBLE,
    /** Cannot be taken back once done (send a message, delete data, share out). */
    IRREVERSIBLE,
    /** Irreversible and costly: money moves, accounts or bulk data are destroyed. */
    CATASTROPHIC;

    /** True when this class needs an explicit owner confirmation before it runs. */
    public boolean requiresConfirmation() {
        return compareTo(IRREVERSIBLE) >= 0;
    }

    /** The stricter of two classes. A null argument counts as {@link #READ}. */
    public static VtbEffectClass max(VtbEffectClass a, VtbEffectClass b) {
        VtbEffectClass x = a == null ? READ : a;
        VtbEffectClass y = b == null ? READ : b;
        return x.compareTo(y) >= 0 ? x : y;
    }

    /** Lower-case wire name used in {@code vtb_tools.json} ({@code "effect": "reversible"}). */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Parses a wire name; unknown or null names fail closed to {@link #IRREVERSIBLE}. */
    public static VtbEffectClass fromWire(String wire) {
        if (wire == null) {
            return IRREVERSIBLE;
        }
        for (VtbEffectClass c : values()) {
            if (c.wireName().equals(wire.trim().toLowerCase(Locale.ROOT))) {
                return c;
            }
        }
        return IRREVERSIBLE;
    }
}
