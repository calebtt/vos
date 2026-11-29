package com.vos.vtb;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * OS-enforced minimum effect class per tool (TARGET-PLAN §3.4 "The OS does not trust what
 * providers declare", M5-VTB-04 #210). A provider may declare a stricter class than the floor,
 * never a looser one: {@link #effectiveClass} returns {@code max(declared, floor)} and audits an
 * upgrade as {@link VtbAudit#EFFECT_FLOOR_UPGRADED}.
 *
 * <p>The floor is the strictest of: the category table (matched on whole dotted segments, so
 * {@code share} covers {@code share.external} but not {@code shared.read}) and a verb heuristic
 * over every segment of the tool name (send/pay/delete/post/transfer and friends).
 */
public final class VtbEffectFloor {
    private static final Map<String, VtbEffectClass> CATEGORY_FLOORS;
    private static final Map<String, VtbEffectClass> VERB_FLOORS;

    static {
        Map<String, VtbEffectClass> c = new LinkedHashMap<>();
        // Money, accounts, bulk destruction, factory reset.
        c.put("commerce", VtbEffectClass.CATASTROPHIC);
        c.put("bank", VtbEffectClass.CATASTROPHIC);
        c.put("payments", VtbEffectClass.CATASTROPHIC);
        c.put("wallet.pay", VtbEffectClass.CATASTROPHIC);
        c.put("account.delete", VtbEffectClass.CATASTROPHIC);
        c.put("data.delete.bulk", VtbEffectClass.CATASTROPHIC);
        c.put("system.reset", VtbEffectClass.CATASTROPHIC);
        // Plan §3.4 irreversible classes.
        c.put("messages.send", VtbEffectClass.IRREVERSIBLE);
        c.put("comms", VtbEffectClass.IRREVERSIBLE);
        c.put("mail.send", VtbEffectClass.IRREVERSIBLE);
        c.put("share", VtbEffectClass.IRREVERSIBLE);
        c.put("social.post", VtbEffectClass.IRREVERSIBLE);
        c.put("data.delete", VtbEffectClass.IRREVERSIBLE);
        c.put("account.change", VtbEffectClass.IRREVERSIBLE);
        c.put("app.install", VtbEffectClass.IRREVERSIBLE);
        c.put("app.uninstall", VtbEffectClass.IRREVERSIBLE);
        c.put("settings.security", VtbEffectClass.IRREVERSIBLE);
        // Owner-visible state that can be undone.
        c.put("notes.create", VtbEffectClass.REVERSIBLE);
        c.put("calendar.create", VtbEffectClass.REVERSIBLE);
        c.put("reminders.create", VtbEffectClass.REVERSIBLE);
        c.put("alarms.set", VtbEffectClass.REVERSIBLE);
        CATEGORY_FLOORS = Collections.unmodifiableMap(c);

        Map<String, VtbEffectClass> v = new LinkedHashMap<>();
        for (String verb : new String[] {"pay", "purchase", "buy", "transfer", "wipe"}) {
            v.put(verb, VtbEffectClass.CATASTROPHIC);
        }
        for (String verb : new String[] {"send", "reply", "post", "publish", "forward", "share",
                "call", "dial", "delete", "remove", "erase", "destroy", "uninstall", "install",
                "reset", "submit", "order", "book"}) {
            v.put(verb, VtbEffectClass.IRREVERSIBLE);
        }
        for (String verb : new String[] {"create", "add", "update", "edit", "set", "write",
                "move", "rename", "save", "insert", "toggle", "schedule"}) {
            v.put(verb, VtbEffectClass.REVERSIBLE);
        }
        VERB_FLOORS = Collections.unmodifiableMap(v);
    }

    private final VtbAudit audit;

    public VtbEffectFloor(VtbAudit audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** The OS floor for a tool name; {@link VtbEffectClass#READ} when nothing matches. */
    public static VtbEffectClass floorFor(String toolName) {
        if (toolName == null || toolName.isEmpty()) {
            return VtbEffectClass.IRREVERSIBLE; // Nameless calls fail closed.
        }
        String name = toolName.trim().toLowerCase(Locale.ROOT);
        VtbEffectClass floor = VtbEffectClass.READ;
        for (Map.Entry<String, VtbEffectClass> e : CATEGORY_FLOORS.entrySet()) {
            String prefix = e.getKey();
            if (name.equals(prefix) || name.startsWith(prefix + ".")) {
                floor = VtbEffectClass.max(floor, e.getValue());
            }
        }
        for (String token : name.split("[._\\-]")) {
            VtbEffectClass verb = VERB_FLOORS.get(token);
            if (verb != null) {
                floor = VtbEffectClass.max(floor, verb);
            }
        }
        return floor;
    }

    /**
     * {@code max(declared, floor)}. An upgrade is audited with the provider, tool and both
     * classes. A null declaration is treated as the floor (and audited as an upgrade if the floor
     * is above READ), never as READ by default.
     */
    public VtbEffectClass effectiveClass(String providerPackage, String toolName,
            VtbEffectClass declared) {
        VtbEffectClass floor = floorFor(toolName);
        VtbEffectClass effective = VtbEffectClass.max(declared, floor);
        if (declared == null || effective != declared) {
            audit.record(VtbAudit.EFFECT_FLOOR_UPGRADED, VtbAudit.fields(
                    "provider", providerPackage,
                    "tool", toolName,
                    "declared", declared == null ? "none" : declared.wireName(),
                    "effective", effective.wireName()));
        }
        return effective;
    }

    /** Same as {@link #effectiveClass(String, String, VtbEffectClass)} with no provider name. */
    public VtbEffectClass effectiveClass(String toolName, VtbEffectClass declared) {
        return effectiveClass("", toolName, declared);
    }
}
