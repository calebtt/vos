package com.vos.ipc;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared decision 46 (#276) high-risk string redactor used by both {@code com.vos.actuator}
 * (task records) and {@code com.vos.session} (conversation, summaries, UI task contexts).
 *
 * <p>A high-risk string released during a task (such as an OTP-like code from a finance, comms, or
 * authenticator app under decision 32) must not outlive its task in anything a model can read later.
 * Matching runs under decision 32's normalization — NFKC compatibility folded, case folded,
 * whitespace (all Unicode spaces), dashes, commas, format characters, and separators
 * {@code - . _ /} removed — with same-kind alphanumeric boundary checks so longer digit runs
 * ({@code "14829135"}) are not falsely matched while labeled codes ({@code "x482-913"}) are caught.
 *
 * <p>Zero external dependencies (pure JDK), safe in {@code :ipc}, {@code :actuator}, and {@code :session}.
 */
public final class HighRiskRedactor {
    /** Cap on the app label inside a placeholder, so a released string cannot bloat every line. */
    private static final int MAX_APP_LABEL = 32;

    /**
     * Matches tight digit-group runs ({@code 482-913}, {@code 482.913}, {@code 482913},
     * {@code 555-123-4567}, {@code 11/28}) or evenly chunked space-separated codes/phones
     * ({@code 482 913}, {@code 1234 5678}, {@code 555 123 4567}) without gluing an OTP code to a
     * nearby unrelated number like {@code "482913 10 min"} or a slash date like {@code "11/28 482913"}.
     */
    private static final Pattern DIGIT_RUN_PATTERN = Pattern.compile(
            "\\d{3}\\s\\d{3}\\s\\d{4}"
                    + "|\\d{3,4}\\s\\d{3,4}(?!\\s\\d)"
                    + "|\\d+(?:[\\-.\u2010-\u2015/]\\d+)*");
    private static final Pattern DATE_PATTERN =
            Pattern.compile("\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}|\\d{1,2}[-/.]\\d{1,2}[-/.]\\d{2,4}");
    private static final Pattern AREA_CODE_PREFIX =
            Pattern.compile(".*\\(\\d{3}\\)\\s*$");
    private static final Pattern DECIMAL_PRICE =
            Pattern.compile("\\d+\\.\\d{2}");

    /** One released string: its surface text and the app label it was released from (decision 32). */
    public record Released(String text, String sourceApp) {
        /**
         * What replaces every match of it: the source app, never the string. The label is sanitized
         * (control characters stripped, whitespace collapsed, length capped).
         */
        public String placeholder() {
            String app = sanitizeApp(sourceApp);
            return app.isEmpty() ? "a released high-risk string" : "a code from " + app;
        }
    }

    /** The new text and the number of spans replaced. */
    public record Result(String text, int count) { }

    /** The new turns, same size and order as the input, and the number of codes replaced. */
    public record TurnsResult(List<String> turns, int count) { }

    private static boolean isSeparator(char c) {
        return Character.isWhitespace(c)
                || Character.getType(c) == Character.SPACE_SEPARATOR
                || Character.getType(c) == Character.DASH_PUNCTUATION
                || Character.getType(c) == Character.FORMAT
                || c == '\u2212'
                || c == '-' || c == '.' || c == '_' || c == '/' || c == ',' || c == '\u060C';
    }

    private static String nfkcFold(char c) {
        if (c < '\u00A0' || Character.isSurrogate(c)) {
            return String.valueOf(c);
        }
        return Normalizer.normalize(String.valueOf(c), Normalizer.Form.NFKC);
    }

    private static void normalizeChar(char c, StringBuilder b) {
        if (isSeparator(c)) {
            return;
        }
        String folded = nfkcFold(c);
        for (int i = 0; i < folded.length(); i++) {
            char f = folded.charAt(i);
            if (!isSeparator(f)) {
                b.append(Character.toLowerCase(f));
            }
        }
    }

    /** Decision 32's normalization: NFKC folded, case folded, whitespace and separators removed. */
    public static String normalize(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            normalizeChar(s.charAt(i), b);
        }
        return b.toString();
    }

    /**
     * Extracts 4–8 digit OTP-like candidate codes from untrusted text released from a high-risk
     * source app (comms, finance, authenticator) for decision 32 tainting & decision 46 redaction.
     * Supports Google-style ({@code G-482913}), hyphen/space/dot-separated ({@code 482-913},
     * {@code 482.913}, {@code 482 913}), and bare 4–8 digit codes while skipping phone numbers
     * ({@code 555-123-4567}, {@code 555 123 4567}, {@code (555) 123-4567}), dates, and prices.
     */
    public static List<Released> extractOtpCodes(String text, String sourceApp) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Set<String> seenNorm = new LinkedHashSet<>();
        List<Released> out = new ArrayList<>();
        Matcher m = DIGIT_RUN_PATTERN.matcher(text);
        while (m.find()) {
            String raw = m.group();
            int start = m.start();
            if (start > 0) {
                char prev = text.charAt(start - 1);
                if (prev == '$' || prev == '€' || prev == '£') {
                    continue;
                }
                if (AREA_CODE_PREFIX.matcher(text.substring(Math.max(0, start - 8), start)).matches()) {
                    continue; // local part of "(555) 123-4567"
                }
            }
            if (raw.indexOf('/') >= 0 || DATE_PATTERN.matcher(raw).matches()) {
                continue;
            }
            if (DECIMAL_PRICE.matcher(raw).matches()) {
                continue;
            }
            String norm = normalize(raw);
            if (norm.length() >= 4 && norm.length() <= 8 && seenNorm.add(norm)) {
                out.add(new Released(raw, sourceApp));
            }
        }
        return out;
    }

    private static String sanitizeApp(String sourceApp) {
        if (sourceApp == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(sourceApp.length());
        boolean pendingSpace = false;
        for (int i = 0; i < sourceApp.length(); i++) {
            char c = sourceApp.charAt(i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) {
                continue;
            }
            if (Character.isWhitespace(c)) {
                pendingSpace = b.length() > 0;
                continue;
            }
            if (pendingSpace) {
                b.append(' ');
                pendingSpace = false;
            }
            b.append(c);
        }
        String app = b.toString();
        if (app.length() <= MAX_APP_LABEL) {
            return app;
        }
        int end = MAX_APP_LABEL;
        if (Character.isHighSurrogate(app.charAt(end - 1))) {
            end--;
        }
        return app.substring(0, end).stripTrailing();
    }

    private static List<Released> codesToApply(List<Released> released) {
        List<Released> codes = new ArrayList<>();
        if (released == null) {
            return codes;
        }
        for (Released r : released) {
            if (r != null && !normalize(r.text()).isEmpty()) {
                codes.add(r);
            }
        }
        codes.sort(Comparator.comparingInt((Released r) -> normalize(r.text()).length()).reversed());
        return codes;
    }

    /** Replaces every span of {@code text} matching any entry in {@code released} under decision 32 normalization. */
    public static Result redact(String text, List<Released> released) {
        String out = text == null ? "" : text;
        int count = 0;
        for (Released r : codesToApply(released)) {
            int[] made = new int[1];
            out = redactCode(out, normalize(r.text()), r.placeholder(), made);
            count += made[0];
        }
        return new Result(out, count);
    }

    /**
     * Redacts a list of turns/fields; also catches a code split across two adjacent turns ("482" at
     * the end of turn t, "913" at the start of turn t+1), replacing both sides and counting once.
     */
    public static TurnsResult redactTurns(List<String> turns, List<Released> released) {
        List<Released> codes = codesToApply(released);
        List<String> out = new ArrayList<>();
        int count = 0;
        if (turns != null) {
            for (String turn : turns) {
                String s = turn == null ? "" : turn;
                for (Released r : codes) {
                    int[] made = new int[1];
                    s = redactCode(s, normalize(r.text()), r.placeholder(), made);
                    count += made[0];
                }
                out.add(s);
            }
        }
        int passes = 0;
        while (passes++ < out.size() + 2) {
            int before = totalLength(out);
            for (int t = 0; t + 1 < out.size(); t++) {
                for (Released r : codes) {
                    int[] made = new int[1];
                    crossOneBoundary(out, t, normalize(r.text()), r.placeholder(), made);
                    count += made[0];
                }
            }
            if (totalLength(out) == before) {
                break;
            }
        }
        return new TurnsResult(List.copyOf(out), count);
    }

    private static int totalLength(List<String> turns) {
        int total = 0;
        for (String s : turns) {
            total += s.length();
        }
        return total;
    }

    private static String redactCode(String text, String code, String placeholder, int[] made) {
        Norm n = Norm.of(text);
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        for (int pos = 0, at; (at = n.text.indexOf(code, pos)) >= 0; ) {
            int end = at + code.length();
            if (bounded(text, n, at, end)) {
                out.append(text, copied, n.rawStart[at]).append(placeholder);
                copied = n.rawStart[end - 1] + 1;
                made[0]++;
                pos = end;
            } else {
                pos = at + 1;
            }
        }
        return copied == 0 ? text : out.append(text, copied, text.length()).toString();
    }

    private static void crossOneBoundary(List<String> turns, int t, String code, String placeholder, int[] made) {
        int join = 1;
        String a = turns.get(t);
        String b = turns.get(t + 1);
        String joined = a + " " + b;
        Norm n = Norm.of(joined);
        int split = Norm.of(a).text.length();
        for (int pos = 0, at; (at = n.text.indexOf(code, pos)) >= 0; pos = at + 1) {
            int end = at + code.length();
            if (at < split && end > split && bounded(joined, n, at, end)
                    && !overlapsPlaceholder(joined, n, at, end, placeholder)) {
                int lastB = n.rawStart[end - 1] - (a.length() + join);
                turns.set(t, a.substring(0, n.rawStart[at]) + placeholder);
                turns.set(t + 1, placeholder + b.substring(lastB + 1));
                made[0]++;
                return;
            }
        }
    }

    private static boolean overlapsPlaceholder(String joined, Norm n, int at, int end, String placeholder) {
        int first = n.rawStart[at];
        int last = n.rawStart[end - 1];
        for (int i = joined.indexOf(placeholder); i >= 0; i = joined.indexOf(placeholder, i + 1)) {
            if (i <= last && i + placeholder.length() > first) {
                return true;
            }
        }
        return false;
    }

    private static boolean bounded(String raw, Norm n, int at, int end) {
        int first = n.rawStart[at];
        int last = n.rawStart[end - 1];
        return !extendsRun(raw, first - 1, n.text.charAt(at))
                && !extendsRun(raw, last + 1, n.text.charAt(end - 1));
    }

    private static boolean extendsRun(String raw, int rawIndex, char codeChar) {
        if (rawIndex < 0 || rawIndex >= raw.length()) {
            return false;
        }
        char neighbor = raw.charAt(rawIndex);
        if (!Character.isLetterOrDigit(neighbor)) {
            return false;
        }
        return Character.isDigit(neighbor) == Character.isDigit(codeChar);
    }

    private static final class Norm {
        final String text;
        final int[] rawStart;

        private Norm(String text, int[] rawStart) {
            this.text = text;
            this.rawStart = rawStart;
        }

        static Norm of(String raw) {
            StringBuilder b = new StringBuilder(raw.length());
            int[] starts = new int[Math.max(16, raw.length())];
            for (int i = 0; i < raw.length(); i++) {
                int before = b.length();
                normalizeChar(raw.charAt(i), b);
                if (b.length() > starts.length) {
                    starts = Arrays.copyOf(starts, Math.max(b.length(), starts.length * 2));
                }
                for (int k = before; k < b.length(); k++) {
                    starts[k] = i;
                }
            }
            return new Norm(b.toString(), Arrays.copyOf(starts, b.length()));
        }
    }

    private HighRiskRedactor() { }
}
