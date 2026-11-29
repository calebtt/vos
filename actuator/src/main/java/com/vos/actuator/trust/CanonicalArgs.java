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
    /**
     * Full body is spoken/shown up to this generous safety bound; if exceeded, an explicit
     * truncation marker with total character count is appended so text is never cut silently.
     */
    public static final int MAX_PAYLOAD_SPEAK_CHARS = 2_000;
    private static final int MAX_LABEL_CHARS = 128;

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
            // §5.5 step 6: data.delete of >10 items or any account is catastrophic. Never trust a
            // smaller session-reported item_count over actual ids/items arrays; fail closed if
            // missing, negative, non-integer, or bulk/recursive.
            if (resolvedArgs == null) {
                return OriginGate.ActionTier.CATASTROPHIC;
            }
            if (resolvedArgs.optBoolean("deletes_account", false)
                    || resolvedArgs.optBoolean("all", false)
                    || resolvedArgs.optBoolean("recursive", false)
                    || resolvedArgs.has("query")
                    || resolvedArgs.has("filter")
                    || resolvedArgs.has("where")
                    || resolvedArgs.has("pattern")) {
                return OriginGate.ActionTier.CATASTROPHIC;
            }
            int effectiveCount = effectiveDeleteCount(resolvedArgs);
            if (effectiveCount < 0 || effectiveCount > 10) {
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
        // Fail closed on unknown tools: an unfamiliar tool name could perform a payment or reset,
        // so require full catastrophic confirmation ("yes") rather than downgrading.
        return OriginGate.ActionTier.CATASTROPHIC;
    }

    /**
     * Computes the conservative effective deletion count from resolved args: takes the maximum of
     * {@code item_count} and the length of any {@code ids}/{@code items} array, returning {@code -1}
     * (fail closed -> catastrophic) if no valid non-negative count can be determined.
     */
    static int effectiveDeleteCount(JSONObject args) {
        int arrayCount = -1;
        JSONArray ids = args.optJSONArray("ids");
        if (ids != null) {
            arrayCount = Math.max(arrayCount, ids.length());
        }
        JSONArray items = args.optJSONArray("items");
        if (items != null) {
            arrayCount = Math.max(arrayCount, items.length());
        }
        int reported = -1;
        if (args.has("item_count")) {
            Object raw = args.opt("item_count");
            if (raw instanceof Number n) {
                double d = n.doubleValue();
                if (Double.isFinite(d) && d == Math.rint(d) && d >= 0 && d <= Integer.MAX_VALUE) {
                    reported = (int) d;
                } else {
                    return -1; // invalid/negative/fractional count -> fail closed
                }
            } else {
                return -1; // non-numeric count -> fail closed
            }
        }
        if (reported < 0 && arrayCount < 0) {
            return -1;
        }
        return Math.max(reported, arrayCount);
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
            return withExtraArgs("VOS confirm — " + cue + " Sending to " + target + ": \"" + body + "\"",
                    args, Set.of("recipient_name", "recipient_address", "body"));
        }
        if ("comms.call".equals(lower)) {
            String callee = sanitizeLabel(args.optString("callee_name", "unknown contact"));
            String number = sanitizeLabel(args.optString("phone_number", ""));
            String target = number.isEmpty() ? callee : callee + " (" + number + ")";
            return withExtraArgs("VOS confirm — " + cue + " Calling " + target + ".",
                    args, Set.of("callee_name", "phone_number"));
        }
        if ("email.send".equals(lower)) {
            String to = sanitizeLabel(args.optString("to", "unknown recipient"));
            String subject = sanitizeLabel(args.optString("subject", ""));
            String body = sanitizePayload(args.optString("body", ""));
            return withExtraArgs("VOS confirm — " + cue + " Emailing " + to
                    + (subject.isEmpty() ? "" : " subject \"" + subject + "\"")
                    + ": \"" + body + "\"",
                    args, Set.of("to", "subject", "body"));
        }
        if ("calendar.delete".equals(lower)) {
            String title = sanitizeLabel(args.optString("event_title", ""));
            String id = sanitizeLabel(args.optString("event_id", ""));
            String desc = !title.isEmpty() && !id.isEmpty() ? "\"" + title + "\" (id=" + id + ")"
                    : (!id.isEmpty() ? "id=" + id : (!title.isEmpty() ? "\"" + title + "\"" : "calendar event"));
            return withExtraArgs("VOS confirm — " + cue + " Deleting calendar event " + desc + ".",
                    args, Set.of("event_title", "event_id"));
        }
        if ("app.uninstall".equals(lower)) {
            String pkg = sanitizeLabel(args.optString("package", ""));
            String name = sanitizeLabel(args.optString("app_name", ""));
            String target = !pkg.isEmpty() && !name.isEmpty() ? name + " (" + pkg + ")"
                    : (!pkg.isEmpty() ? pkg : (!name.isEmpty() ? name : "unknown app"));
            return withExtraArgs("VOS confirm — " + cue + " Uninstalling app " + target + ".",
                    args, Set.of("package", "app_name"));
        }
        if ("vault.fill_secret".equals(lower)) {
            String label = sanitizeLabel(args.optString("entry_label", args.optString("slot", "vault entry")));
            String domain = sanitizeLabel(args.optString("target_domain", ""));
            String pkg = sanitizeLabel(args.optString("target_package", ""));
            String target = !domain.isEmpty() && !pkg.isEmpty() ? domain + " / " + pkg
                    : (!domain.isEmpty() ? domain : (!pkg.isEmpty() ? pkg : "active app"));
            return withExtraArgs("VOS confirm — " + cue + " Filling vault credential " + label + " into " + target + ".",
                    args, Set.of("entry_label", "slot", "target_domain", "target_package"));
        }
        if ("commerce.pay".equals(lower)) {
            String payee = sanitizeLabel(args.optString("payee", "unknown payee"));
            String amount = sanitizeLabel(args.optString("amount", "unspecified amount"));
            String currency = sanitizeLabel(args.optString("currency", ""));
            String memo = sanitizePayload(args.optString("memo", ""));
            String total = currency.isEmpty() ? amount : amount + " " + currency;
            String base = "VOS catastrophic confirm — " + cue + " Paying " + total + " to " + payee;
            String msg = memo.isEmpty() ? base : base + " — memo: \"" + memo + "\"";
            return withExtraArgs(msg, args, Set.of("payee", "amount", "currency", "memo"));
        }
        if ("system.reset".equals(lower) || "account.change".equals(lower) || "settings.security".equals(lower)) {
            String rawCanonical = sanitizePayload(canonicalizeObject(args));
            return "VOS catastrophic confirm — " + cue + " Running " + sanitizeLabel(toolName)
                    + " with args: \"" + rawCanonical + "\"";
        }
        if ("data.delete".equals(lower)) {
            String target = sanitizeLabel(args.optString("target", "items"));
            int count = effectiveDeleteCount(args);
            boolean acct = args.optBoolean("deletes_account", false);
            String scope = acct ? "account " + target
                    : (count >= 0 ? count + " items in " + target : "unspecified items in " + target);
            return withExtraArgs("VOS confirm — " + cue + " Deleting " + scope + ".",
                    args, Set.of("target", "item_count", "deletes_account"));
        }
        if ("ui.commit".equals(lower)) {
            String app = sanitizeLabel(args.optString("app", "active app"));
            String button = sanitizeLabel(args.optString("button", "commit button"));
            String draft = sanitizePayload(args.optString("draft_text", ""));
            String base = "VOS confirm — " + cue + " Tapping " + button + " in " + app;
            String msg = draft.isEmpty() ? base : base + " with draft: \"" + draft + "\"";
            return withExtraArgs(msg, args, Set.of("app", "button", "draft_text"));
        }
        // NEVER trust a session-supplied free-form "summary" field: serialize the actual canonical
        // arguments directly so the owner always hears/sees the true tool and arguments.
        String canonicalArgs = sanitizePayload(canonicalizeObject(args));
        return "VOS confirm — " + cue + " Running " + sanitizeLabel(toolName)
                + " with args: \"" + canonicalArgs + "\"";
    }

    /**
     * Appends any argument keys not explicitly read by a per-tool announcement template (in sorted
     * canonical JSON form) so hidden fields like {@code bcc}, {@code attachments}, or {@code query}
     * can NEVER be dispatched silently without appearing in the announcement.
     */
    private static String withExtraArgs(String base, JSONObject args, Set<String> consumedKeys) {
        JSONObject extra = new JSONObject();
        Iterator<String> it = args.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!consumedKeys.contains(k)) {
                try {
                    extra.put(k, args.opt(k));
                } catch (JSONException ignored) {
                    // cannot happen for keys already in args
                }
            }
        }
        if (extra.length() == 0) {
            return base;
        }
        return base + " [extra args: \"" + sanitizePayload(canonicalizeObject(extra)) + "\"]";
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
        StringBuilder normalized = new StringBuilder(s.length());
        boolean pendingSpace = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) {
                pendingSpace = normalized.length() > 0;
                continue;
            }
            if (Character.isWhitespace(c)) {
                pendingSpace = normalized.length() > 0;
                continue;
            }
            if (pendingSpace) {
                normalized.append(' ');
                pendingSpace = false;
            }
            // Escape double quotes so untrusted payload cannot close the quote framing.
            normalized.append(c == '"' ? '\'' : c);
        }
        String full = normalized.toString().trim();
        if (full.length() <= maxLen) {
            return full;
        }
        // Never silently truncate: mark truncation explicitly with total character count.
        return full.substring(0, maxLen).trim() + "... [truncated, " + full.length() + " chars total]";
    }
}
