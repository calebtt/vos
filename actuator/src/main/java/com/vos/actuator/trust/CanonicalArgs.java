package com.vos.actuator.trust;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Canonical argument serialization, action-tier classification, and safe announcement builder for
 * the actuator's trusted path ({@code docs/TARGET-PLAN.md} §5.5).
 *
 * <p>Key invariants:
 * <ul>
 *   <li>Resolved args are canonicalized into a version-prefixed, recursively sorted-key JSON form
 *       ({@value #CANONICAL_PREFIX}) and hashed with SHA-256. The dispatcher executes strictly from
 *       the frozen {@link FrozenAct#canonicalArgsJson()}, preventing any desync between what was
 *       announced/audited and what is dispatched.</li>
 *   <li>Announcements place the actuator's OS framing and resolved target FIRST, and sanitized
 *       untrusted payload text (e.g. message body) LAST so payload content cannot spoof OS framing.</li>
 *   <li>Unknown tools and ambiguous {@code data.delete} counts fail closed.</li>
 * </ul>
 */
public final class CanonicalArgs {
    public static final String CANONICAL_PREFIX = "vos.tp.args/1\n";
    private static final int MAX_PAYLOAD_SPEAK_CHARS = 180;
    private static final int MAX_LABEL_CHARS = 64;

    private static final Set<String> ALWAYS_CATASTROPHIC = Set.of(
            "commerce.pay",
            "system.reset",
            "account.change",
            "settings.security");

    private static final Set<String> IRREVERSIBLE_TOOLS = Set.of(
            "comms.send",
            "comms.reply",
            "comms.call",
            "email.send",
            "calendar.delete",
            "app.uninstall",
            "ui.commit",
            "vault.fill_secret");

    private static final Set<String> REVERSIBLE_TOOLS = Set.of(
            "volume_set",
            "volume_step",
            "media_control",
            "shell_nav",
            "app_open",
            "screen.brightness",
            "screen.power",
            "dnd.set",
            "timer.set",
            "alarm.set");

    private static final Set<String> READ_TOOLS = Set.of(
            "time_get",
            "timer_get",
            "alarm_get",
            "battery_get",
            "notifications.read",
            "contacts.lookup",
            "calendar.list",
            "stop");

    /** Immutable, hash-bound representation of an act approved for announcement and dispatch. */
    public record FrozenAct(
            String toolName,
            OriginGate.ActionTier tier,
            String canonicalArgsJson,
            String argsSha256,
            String announcementText,
            String announcementSha256,
            boolean isUiTap,
            boolean containsSecret) { }

    private CanonicalArgs() { }

    /**
     * Classifies {@code toolName} and its resolved args into an {@link OriginGate.ActionTier}
     * (§3.4, §5.5). {@code vtbIrreversibleOverride} or {@code commitButtonDetected} can only
     * escalate toward irreversible/catastrophic, never downgrade.
     */
    public static OriginGate.ActionTier classify(
            String toolName,
            JSONObject resolvedArgs,
            boolean vtbIrreversibleOverride,
            boolean commitButtonDetected) {
        String tool = toolName == null ? "" : toolName.trim().toLowerCase(Locale.ROOT);
        if (ALWAYS_CATASTROPHIC.contains(tool)) {
            return OriginGate.ActionTier.CATASTROPHIC;
        }
        if ("data.delete".equals(tool)) {
            // §5.5 step 6: data.delete of >10 items or any account is catastrophic. Fail closed if
            // item_count is missing or invalid!
            if (resolvedArgs == null) {
                return OriginGate.ActionTier.CATASTROPHIC;
            }
            if (resolvedArgs.optBoolean("deletes_account", false)) {
                return OriginGate.ActionTier.CATASTROPHIC;
            }
            if (!resolvedArgs.has("item_count")) {
                return OriginGate.ActionTier.CATASTROPHIC;
            }
            int count = resolvedArgs.optInt("item_count", -1);
            if (count < 0 || count > 10) {
                return OriginGate.ActionTier.CATASTROPHIC;
            }
            return OriginGate.ActionTier.IRREVERSIBLE;
        }
        if (vtbIrreversibleOverride || commitButtonDetected || IRREVERSIBLE_TOOLS.contains(tool)) {
            return OriginGate.ActionTier.IRREVERSIBLE;
        }
        if (READ_TOOLS.contains(tool)) {
            return OriginGate.ActionTier.READ;
        }
        if (REVERSIBLE_TOOLS.contains(tool)) {
            return OriginGate.ActionTier.REVERSIBLE;
        }
        // Fail closed on unknown tools: never downgrade to READ or REVERSIBLE.
        return OriginGate.ActionTier.IRREVERSIBLE;
    }

    /**
     * Freezes a validated, resolved argument object into a canonical string, builds the OS-framed
     * announcement, and computes SHA-256 hashes of both.
     */
    public static FrozenAct freeze(
            String toolName,
            JSONObject resolvedArgs,
            boolean vtbIrreversibleOverride,
            boolean commitButtonDetected,
            boolean isUiTap,
            boolean containsSecret,
            boolean typedMode) {
        if (toolName == null || toolName.isBlank()) {
            throw new IllegalArgumentException("toolName required");
        }
        JSONObject safeArgs = resolvedArgs == null ? new JSONObject() : resolvedArgs;
        OriginGate.ActionTier tier = classify(toolName, safeArgs, vtbIrreversibleOverride, commitButtonDetected);
        String canonicalJson = canonicalizeObject(safeArgs);
        String trimmedTool = toolName.trim();
        String tierName = tier.name();
        String argsSha256 = sha256Hex(CANONICAL_PREFIX
                + trimmedTool.length() + ":" + trimmedTool + "\n"
                + tierName.length() + ":" + tierName + "\n"
                + canonicalJson.length() + ":" + canonicalJson);
        String announcement = buildAnnouncement(trimmedTool, safeArgs, tier, typedMode);
        String announcementSha256 = sha256Hex(announcement);
        return new FrozenAct(
                trimmedTool,
                tier,
                canonicalJson,
                argsSha256,
                announcement,
                announcementSha256,
                isUiTap,
                containsSecret);
    }

    /**
     * Builds the OS-framed announcement from resolved args (§5.5 step 2). Places OS framing and
     * resolved target FIRST, and sanitized untrusted body text LAST.
     */
    static String buildAnnouncement(
            String toolName, JSONObject args, OriginGate.ActionTier tier, boolean typedMode) {
        String cue;
        if (tier == OriginGate.ActionTier.CATASTROPHIC) {
            cue = typedMode
                    ? "Type yes to confirm, or cancel to abort."
                    : "Say yes to confirm, or stay silent to cancel.";
        } else {
            cue = typedMode
                    ? "Cancel or type anything to abort."
                    : "Say stop to cancel.";
        }

        String lower = toolName.toLowerCase(Locale.ROOT);
        if ("comms.send".equals(lower) || "comms.reply".equals(lower)) {
            String recipient = sanitizeLabel(args.optString("recipient_name", "unknown recipient"));
            String dest = sanitizeLabel(args.optString("recipient_address", ""));
            String body = sanitizePayload(args.optString("body", ""));
            String target = dest.isEmpty() ? recipient : recipient + " (" + dest + ")";
            return "VOS confirm — " + cue + " Sending to " + target + ": \"" + body + "\"";
        }
        if ("commerce.pay".equals(lower)) {
            String payee = sanitizeLabel(args.optString("payee", "unknown payee"));
            String amount = sanitizeLabel(args.optString("amount", "unspecified amount"));
            String currency = sanitizeLabel(args.optString("currency", ""));
            String memo = sanitizePayload(args.optString("memo", ""));
            String total = currency.isEmpty() ? amount : amount + " " + currency;
            String base = "VOS catastrophic confirm — " + cue + " Paying " + total + " to " + payee;
            return memo.isEmpty() ? base : base + " — memo: \"" + memo + "\"";
        }
        if ("data.delete".equals(lower)) {
            String target = sanitizeLabel(args.optString("target", "items"));
            int count = args.optInt("item_count", -1);
            boolean acct = args.optBoolean("deletes_account", false);
            String scope = acct ? "account " + target : (count >= 0 ? count + " items in " + target : target);
            return "VOS confirm — " + cue + " Deleting " + scope + ".";
        }
        if ("ui.commit".equals(lower)) {
            String app = sanitizeLabel(args.optString("app", "active app"));
            String button = sanitizeLabel(args.optString("button", "commit button"));
            String draft = sanitizePayload(args.optString("draft_text", ""));
            String base = "VOS confirm — " + cue + " Tapping " + button + " in " + app;
            return draft.isEmpty() ? base : base + " with draft: \"" + draft + "\"";
        }
        String summary = sanitizePayload(args.optString("summary", ""));
        String base = "VOS confirm — " + cue + " Running " + sanitizeLabel(toolName);
        return summary.isEmpty() ? base + "." : base + ": \"" + summary + "\"";
    }

    /** Produces deterministic sorted-key JSON with no extraneous whitespace. */
    public static String canonicalizeObject(JSONObject obj) {
        List<String> keys = new ArrayList<>();
        Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            keys.add(it.next());
        }
        Collections.sort(keys);
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String k = keys.get(i);
            sb.append(JSONObject.quote(k)).append(':');
            Object v = obj.opt(k);
            appendCanonicalValue(sb, v);
        }
        sb.append('}');
        return sb.toString();
    }

    private static void appendCanonicalValue(StringBuilder sb, Object v) {
        if (v == null || v == JSONObject.NULL) {
            sb.append("null");
        } else if (v instanceof JSONObject child) {
            sb.append(canonicalizeObject(child));
        } else if (v instanceof JSONArray arr) {
            sb.append('[');
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                appendCanonicalValue(sb, arr.opt(i));
            }
            sb.append(']');
        } else if (v instanceof String s) {
            sb.append(JSONObject.quote(s));
        } else if (v instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (v instanceof Number n) {
            if (n instanceof Double d && (d.isNaN() || d.isInfinite())) {
                throw new IllegalArgumentException("non-finite double in canonical args");
            }
            if (n instanceof Float f && (f.isNaN() || f.isInfinite())) {
                throw new IllegalArgumentException("non-finite float in canonical args");
            }
            try {
                sb.append(JSONObject.numberToString(n));
            } catch (JSONException e) {
                throw new IllegalArgumentException("invalid number in canonical args", e);
            }
        } else {
            sb.append(JSONObject.quote(v.toString()));
        }
    }

    public static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sanitizeLabel(String s) {
        return sanitize(s, MAX_LABEL_CHARS);
    }

    private static String sanitizePayload(String s) {
        return sanitize(s, MAX_PAYLOAD_SPEAK_CHARS);
    }

    private static String sanitize(String s, int maxLen) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(s.length(), maxLen));
        boolean pendingSpace = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) {
                pendingSpace = out.length() > 0;
                continue;
            }
            if (Character.isWhitespace(c)) {
                pendingSpace = out.length() > 0;
                continue;
            }
            if (pendingSpace) {
                if (out.length() >= maxLen) {
                    break;
                }
                out.append(' ');
                pendingSpace = false;
            }
            if (out.length() >= maxLen) {
                break;
            }
            // Escape double quotes so untrusted payload cannot close the quote framing.
            out.append(c == '"' ? '\'' : c);
        }
        return out.toString().trim();
    }
}
