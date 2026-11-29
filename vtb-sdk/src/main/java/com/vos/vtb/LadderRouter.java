package com.vos.vtb;

import java.util.Objects;

/**
 * Picks the capability-ladder rung for a typed tool intent (TARGET-PLAN §3.5, P9, M5-LAD-01
 * #216). When a registered (signer-pinned) provider offers the tool, the intent goes to the VTB
 * rung; otherwise it falls back to the UI loop, so "Make a note: milk" works with or without a
 * notes provider installed. Rung numbering follows the M5-LAD-01 test row ("rung 2 vs rung 8").
 */
public final class LadderRouter {
    /** Rungs this router chooses between. */
    public enum Rung {
        /** Typed VTB provider call (§3.5 rung 2). */
        RUNG_2_VTB,
        /** Screenshot + accessibility UI loop fallback. */
        RUNG_8_UI_LOOP
    }

    /** A routing decision. */
    public static final class Decision {
        private final Rung rung;
        private final String toolId;
        private final String providerPackage;
        private final VtbEffectClass effectiveClass;

        Decision(Rung rung, String toolId, String providerPackage,
                VtbEffectClass effectiveClass) {
            this.rung = rung;
            this.toolId = toolId;
            this.providerPackage = providerPackage;
            this.effectiveClass = effectiveClass;
        }

        public Rung rung() {
            return rung;
        }

        public String toolId() {
            return toolId;
        }

        /** Null on the UI-loop fallback. */
        public String providerPackage() {
            return providerPackage;
        }

        /** Effect class the rest of the task must honour, VTB or UI loop alike. */
        public VtbEffectClass effectiveClass() {
            return effectiveClass;
        }
    }

    private final VtbRegistry registry;
    private final VtbAudit audit;

    public LadderRouter(VtbRegistry registry, VtbAudit audit) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public Decision route(String toolIntent) {
        VtbRegistry.RegisteredTool tool = registry.lookupTool(toolIntent);
        Decision d;
        if (tool != null && registry.isRegistered(tool.providerPackage())) {
            d = new Decision(Rung.RUNG_2_VTB, toolIntent, tool.providerPackage(),
                    tool.effectiveClass());
        } else {
            // The OS floor still applies on the UI path: no provider means no declaration.
            d = new Decision(Rung.RUNG_8_UI_LOOP, toolIntent, null,
                    VtbEffectFloor.floorFor(toolIntent));
        }
        audit.record(VtbAudit.LADDER, VtbAudit.fields(
                "tool", toolIntent, "rung", d.rung().name(),
                "provider", d.providerPackage() == null ? "" : d.providerPackage()));
        return d;
    }
}
