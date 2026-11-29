package com.vos.session;

import com.vos.session.privacy.CloudMinimizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Pre-upload sanitization of one {@code observeScreen} JSON object for the {@code ui_step} cloud
 * model (decision 33 / M3-PRIV-03 #98, decision 46 #276).
 *
 * <ol>
 *   <li><b>Window minimization:</b> when the observation carries a {@code windows} array, every
 *       window that is out of the task scope, or is a bubble / overlay / notification / IME /
 *       system / {@code FLAG_SECURE} window, is stripped via {@link CloudMinimizer}. Any
 *       {@code observation_text} line containing a stripped window's text is dropped, so 0
 *       out-of-scope window text reaches the prompt. Likewise for {@code elements} entries that
 *       carry an out-of-scope {@code package} annotation.</li>
 *   <li><b>High-risk redaction:</b> released high-risk strings ({@code released_high_risk}),
 *       OTP-like codes on code-labeled lines, Luhn-valid card numbers, and labeled
 *       password/secret values are replaced in {@code observation_text} and
 *       {@code memory_snippet} via {@link HighRiskRedactor}.</li>
 * </ol>
 *
 * <p>Only counts are reported back; stripped or redacted text is never surfaced.
 */
final class UiObservationSanitizer {
    static final String CARD_PLACEHOLDER = "[redacted card]";
    static final String SECRET_PLACEHOLDER = "[redacted]";

    private static final Pattern CODE_LABEL = Pattern.compile(
            "(?i)\\b(?:code|otp|pin|passcode|token|verification|verify|2fa|one[- ]time)\\b");
    private static final Pattern CARD_CANDIDATE = Pattern.compile("(?<![\\d])\\d(?:[ \\-]?\\d){12,18}(?![\\d])");
    private static final Pattern LABELED_SECRET = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|passcode|secret|cvv|cvc|security code)(\\s*[:=]\\s*)([^\\s,;]+)");

    /** Sanitized observation plus counts for the {@code ui.minimize} audit (never the stripped text). */
    record Sanitized(JSONObject obs, int keptWindows, int strippedWindows, int strippedTexts,
            int maskBoxes, int redactedCount) {
        boolean changed() {
            return strippedWindows > 0 || strippedTexts > 0 || redactedCount > 0;
        }
    }

    private final CloudMinimizer minimizer = new CloudMinimizer();

    /** Parses the task scope's allowed packages ({@code apps} or {@code allowed_packages}). */
    static Set<String> allowedPackages(String scopeJson) {
        Set<String> out = new LinkedHashSet<>();
        if (scopeJson == null || scopeJson.isBlank()) {
            return out;
        }
        try {
            JSONObject scope = new JSONObject(scopeJson);
            for (String key : new String[] {"apps", "allowed_packages", "packages"}) {
                JSONArray arr = scope.optJSONArray(key);
                if (arr == null) {
                    continue;
                }
                for (int i = 0; i < arr.length(); i++) {
                    String p = arr.optString(i, "").trim();
                    if (!p.isEmpty()) {
                        out.add(p);
                    }
                }
            }
        } catch (JSONException ignored) {
            // Malformed scope: fall back to the foreground package below.
        }
        return out;
    }

    /**
     * Foreground package of an observation: {@code foreground_package}, falling back to the
     * {@code foreground_pkg} key that {@code UiActionCodec.encodeObservation} emits. Blank values
     * and bracketed actuator sentinels ({@code [blocked]}, {@code [scope_empty]}) are treated as
     * absent before falling back.
     */
    static String foregroundPackage(JSONObject obs) {
        if (obs == null) {
            return "";
        }
        String primary = normalizePackage(obs.optString("foreground_package", ""));
        if (!primary.isEmpty()) {
            return primary;
        }
        return normalizePackage(obs.optString("foreground_pkg", ""));
    }

    private static String normalizePackage(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty() || (s.startsWith("[") && s.endsWith("]"))) {
            return "";
        }
        return s;
    }

    Sanitized sanitize(JSONObject rawObs, Set<String> scopePackages) throws JSONException {
        JSONObject obs = new JSONObject(rawObs.toString());
        Set<String> allowed = new LinkedHashSet<>(scopePackages == null ? Set.of() : scopePackages);
        if (allowed.isEmpty()) {
            String fg = foregroundPackage(obs);
            if (!fg.isEmpty()) {
                allowed.add(fg);
            }
        }

        List<String> strippedSnippets = new ArrayList<>();
        int kept = 0;
        int strippedWindows = 0;
        int strippedTexts = 0;
        int masks = 0;
        List<String> retainedWindowText = List.of();

        JSONArray windows = obs.optJSONArray("windows");
        if (windows != null && windows.length() > 0) {
            List<CloudMinimizer.WindowObservation> parsed = new ArrayList<>();
            for (int i = 0; i < windows.length(); i++) {
                JSONObject w = windows.optJSONObject(i);
                if (w != null) {
                    parsed.add(parseWindow(w, i));
                }
            }
            CloudMinimizer.MinimizedPayload p = minimizer.minimize(allowed, parsed, List.of());
            kept = parsed.size() - p.strippedWindowCount();
            strippedWindows = p.strippedWindowCount();
            strippedTexts += p.strippedTextCount();
            masks = p.maskBoxes().size();
            retainedWindowText = p.retainedTextElements();
            for (CloudMinimizer.WindowObservation w : parsed) {
                if (!isKeptByMinimizer(w, allowed)) {
                    strippedSnippets.addAll(w.textElements());
                }
            }
            obs.remove("windows");
        }

        JSONArray elements = obs.optJSONArray("elements");
        if (elements != null && elements.length() > 0) {
            JSONArray keptEls = new JSONArray();
            for (int i = 0; i < elements.length(); i++) {
                JSONObject el = elements.optJSONObject(i);
                if (el == null) {
                    continue;
                }
                String pkg = el.optString("package", el.optString("pkg", "")).trim();
                if (!pkg.isEmpty() && !allowed.contains(pkg)) {
                    strippedTexts++;
                    String t = el.optString("text", "");
                    if (!t.isBlank()) {
                        strippedSnippets.add(t);
                    }
                    String id = el.optString("id", "");
                    if (!id.isBlank()) {
                        strippedSnippets.add("[" + id + "]");
                    }
                } else {
                    keptEls.put(el);
                }
            }
            obs.put("elements", keptEls);
        }

        String text = obs.optString("observation_text", "");
        if (!strippedSnippets.isEmpty()) {
            text = dropLinesContaining(text, strippedSnippets);
        }
        if (text.isBlank() && !retainedWindowText.isEmpty()) {
            text = String.join("\n", retainedWindowText);
        }

        List<HighRiskRedactor.Released> released = releasedFrom(obs, text);
        int[] count = new int[1];
        obs.put("observation_text", redactAll(text, released, count));
        String mem = obs.optString("memory_snippet", "");
        if (!mem.isEmpty()) {
            obs.put("memory_snippet", redactAll(mem, released, count));
        }
        obs.remove("released_high_risk");
        // Element texts never reach the prompt today, but keep them scrubbed for any future serializer.
        JSONArray els = obs.optJSONArray("elements");
        if (els != null) {
            for (int i = 0; i < els.length(); i++) {
                JSONObject el = els.optJSONObject(i);
                if (el != null && el.has("text")) {
                    el.put("text", redactAll(el.optString("text", ""), released, count));
                }
            }
        }
        return new Sanitized(obs, kept, strippedWindows, strippedTexts, masks, count[0]);
    }

    /** Mirrors {@link CloudMinimizer#minimize}'s keep rule so stripped window text can be scrubbed from the flat text. */
    private static boolean isKeptByMinimizer(CloudMinimizer.WindowObservation w, Set<String> allowed) {
        return (w.kind() == CloudMinimizer.WindowKind.APPLICATION
                || w.kind() == CloudMinimizer.WindowKind.SPLIT_SCREEN)
                && !w.secure() && !w.packageName().isEmpty() && allowed.contains(w.packageName());
    }

    private static CloudMinimizer.WindowObservation parseWindow(JSONObject w, int index) {
        String pkg = w.optString("package", w.optString("pkg", ""));
        CloudMinimizer.WindowKind kind;
        String k = w.optString("kind", w.optString("type", "APPLICATION")).trim().toUpperCase(Locale.ROOT);
        try {
            kind = CloudMinimizer.WindowKind.valueOf(k.isEmpty() ? "APPLICATION" : k);
        } catch (IllegalArgumentException e) {
            kind = CloudMinimizer.WindowKind.OVERLAY; // unknown kinds fail closed (always stripped)
        }
        CloudMinimizer.Rect bounds = new CloudMinimizer.Rect(0, 0, 0, 0);
        JSONArray b = w.optJSONArray("bounds");
        if (b != null && b.length() == 4) {
            bounds = new CloudMinimizer.Rect(b.optInt(0), b.optInt(1), b.optInt(2), b.optInt(3));
        }
        List<String> texts = new ArrayList<>();
        for (String key : new String[] {"text", "texts", "text_elements"}) {
            JSONArray arr = w.optJSONArray(key);
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String t = arr.optString(i, "");
                    if (!t.isBlank()) {
                        texts.add(t);
                    }
                }
            } else if (w.opt(key) instanceof String s && !s.isBlank()) {
                texts.add(s);
            }
        }
        return new CloudMinimizer.WindowObservation(
                w.optInt("window_id", index), pkg, kind, w.optInt("layer", 0), bounds,
                w.optBoolean("secure", false), texts);
    }

    /** Drops every line containing any stripped snippet (fails closed on accidental overlaps). */
    private static String dropLinesContaining(String text, List<String> snippets) {
        if (text.isEmpty()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        for (String line : text.split("\\r?\\n", -1)) {
            boolean leak = false;
            for (String s : snippets) {
                String t = s == null ? "" : s.trim();
                if (!t.isEmpty() && line.contains(t)) {
                    leak = true;
                    break;
                }
            }
            if (!leak) {
                if (out.length() > 0) {
                    out.append('\n');
                }
                out.append(line);
            }
        }
        return out.toString();
    }

    private static List<HighRiskRedactor.Released> releasedFrom(JSONObject obs, String text) {
        List<HighRiskRedactor.Released> out = new ArrayList<>();
        JSONArray arr = obs.optJSONArray("released_high_risk");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                Object o = arr.opt(i);
                if (o instanceof JSONObject j) {
                    String t = j.optString("text", "");
                    if (!t.isBlank()) {
                        out.add(new HighRiskRedactor.Released(t, j.optString("source_app", "")));
                    }
                } else if (o instanceof String s && !s.isBlank()) {
                    out.add(new HighRiskRedactor.Released(s, ""));
                }
            }
        }
        String source = foregroundPackage(obs);
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\\r?\\n")) {
            lines.add(line);
        }
        String mem = obs.optString("memory_snippet", "");
        if (!mem.isEmpty()) {
            for (String line : mem.split("\\r?\\n")) {
                lines.add(line);
            }
        }
        for (String line : lines) {
            if (CODE_LABEL.matcher(line).find()) {
                for (com.vos.ipc.HighRiskRedactor.Released r
                        : com.vos.ipc.HighRiskRedactor.extractOtpCodes(line, source)) {
                    out.add(new HighRiskRedactor.Released(r.text(), r.sourceApp()));
                }
            }
        }
        return out;
    }

    private static String redactAll(String s, List<HighRiskRedactor.Released> released, int[] count) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        String out = s;
        // Cards and labeled secrets first so OTP placeholders never split a longer secret.
        StringBuilder sb = new StringBuilder();
        Matcher m = CARD_CANDIDATE.matcher(out);
        int last = 0;
        while (m.find()) {
            String digits = m.group().replaceAll("[ \\-]", "");
            if (luhn(digits)) {
                sb.append(out, last, m.start()).append(CARD_PLACEHOLDER);
                last = m.end();
                count[0]++;
            }
        }
        sb.append(out.substring(last));
        out = sb.toString();

        sb = new StringBuilder();
        m = LABELED_SECRET.matcher(out);
        last = 0;
        while (m.find()) {
            if (SECRET_PLACEHOLDER.equals(m.group(3)) || m.group(3).chars().allMatch(c -> c == '•' || c == '*')) {
                continue; // already masked
            }
            sb.append(out, last, m.start(3)).append(SECRET_PLACEHOLDER);
            last = m.end(3);
            count[0]++;
        }
        sb.append(out.substring(last));
        out = sb.toString();

        if (!released.isEmpty()) {
            HighRiskRedactor.Result r = HighRiskRedactor.redact(out, released);
            out = r.text();
            count[0] += r.count();
        }
        return out;
    }

    private static boolean luhn(String digits) {
        if (digits.length() < 13 || digits.length() > 19) {
            return false;
        }
        int sum = 0;
        boolean dbl = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (dbl) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            dbl = !dbl;
        }
        return sum % 10 == 0;
    }
}
