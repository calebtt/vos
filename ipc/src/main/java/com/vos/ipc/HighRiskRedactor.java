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

    /** Matches tight digit-separator tokens (no spaces); spaces are grouped explicitly in {@link #extractOtpCodes}. */
    private static final Pattern TIGHT_DIGIT_TOKEN =
            Pattern.compile("\\d+(?:[\\-.\u2010-\u2015/]\\d+)*");
    private static final Pattern PURE_DIGITS = Pattern.compile("\\d+");
    private static final Pattern DATE_PATTERN =
            Pattern.compile("\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}|\\d{1,2}[-/.]\\d{1,2}[-/.]\\d{2,4}");
    private static final Pattern AREA_CODE_PREFIX =
            Pattern.compile(".*\\(\\d{3}\\)[\\s\\p{Zs}]*$");
    private static final Pattern SUBSCRIBER_HYPHEN_OR_DOT =
            Pattern.compile("\\d{3}[\\-.\u2010-\u2015]\\d{4}");
    private static final Pattern CODE_LABEL_WORD =
            Pattern.compile("(?i)\\b(?:code|otp|pin|passcode|token)\\b");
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

    private record TokenSpan(String raw, int start, int end, boolean pureDigits) { }

    /**
     * Extracts 4–8 digit OTP-like candidate codes from untrusted text released from a high-risk
     * source app (comms, finance, authenticator) for decision 32 tainting & decision 46 redaction.
     * Supports Google-style ({@code G-482913}), hyphen/space/dot-separated ({@code 482-913},
     * {@code 482.913}, {@code 604 219}, {@code 1234 5678}), and bare 4–8 digit codes (including
     * when followed by another number such as {@code "604 219 10 min left"}) while skipping phone
     * numbers ({@code 555-123-4567}, {@code 555 123 4567}, {@code (555) 123-4567}), spaced card
     * numbers ({@code 4111 1111 1111 1111}), dates, and prices.
     */
    public static List<Released> extractOtpCodes(String text, String sourceApp) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String scan = preprocessForExtraction(text);
        if (scan.isBlank()) {
            return List.of();
        }
        List<TokenSpan> tokens = new ArrayList<>();
        Matcher m = TIGHT_DIGIT_TOKEN.matcher(scan);
        while (m.find()) {
            String raw = m.group();
            tokens.add(new TokenSpan(raw, m.start(), m.end(), PURE_DIGITS.matcher(raw).matches()));
        }
        Set<String> seenNorm = new LinkedHashSet<>();
        List<Released> out = new ArrayList<>();

        int i = 0;
        while (i < tokens.size()) {
            // Collect one contiguous run of tokens separated only by horizontal spaces.
            int runEnd = i + 1;
            while (runEnd < tokens.size() && onlySpacesBetween(scan, tokens.get(runEnd - 1).end(), tokens.get(runEnd).start())) {
                runEnd++;
            }
            extractFromSpaceRun(scan, tokens.subList(i, runEnd), sourceApp, seenNorm, out);
            i = runEnd;
        }
        return out;
    }

    /**
     * Strips Unicode format characters (such as U+200B zero-width space) and NFKC-folds fullwidth
     * digits/punctuation while preserving horizontal space separators for run grouping.
     */
    private static String preprocessForExtraction(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.getType(c) == Character.FORMAT) {
                continue;
            }
            if (c >= '\u00A0' && !Character.isSurrogate(c) && Character.getType(c) != Character.SPACE_SEPARATOR) {
                sb.append(Normalizer.normalize(String.valueOf(c), Normalizer.Form.NFKC));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean onlySpacesBetween(String text, int from, int to) {
        if (from >= to) {
            return false;
        }
        for (int k = from; k < to; k++) {
            char c = text.charAt(k);
            if (c != ' ' && c != '\t' && Character.getType(c) != Character.SPACE_SEPARATOR) {
                return false;
            }
        }
        return true;
    }

    private static void extractFromSpaceRun(String fullText, List<TokenSpan> run, String sourceApp,
            Set<String> seenNorm, List<Released> out) {
        int idx = 0;
        while (idx < run.size()) {
            // Skip "(555) ..." ONLY when followed by an actual 7-digit phone subscriber ("123 4567",
            // "123-4567", or "1234567"), never dropping a 6-digit OTP like "(555) 482913".
            if (hasAreaCodePrefix(fullText, run.get(idx).start())) {
                if (idx + 1 < run.size() && hasPureLength(run.get(idx), 3) && hasPureLength(run.get(idx + 1), 4)) {
                    idx += 2;
                    continue;
                }
                TokenSpan sub = run.get(idx);
                if (hasPureLength(sub, 7) || SUBSCRIBER_HYPHEN_OR_DOT.matcher(sub.raw()).matches()) {
                    idx++;
                    continue;
                }
            }

            // Skip exact spaced payment-card (4-4-4-4, 4-4-4-4-3, 4-6-5, 4-6-4) and NANP phone (3-3-4) shapes
            // unless preceded in the same sentence by an OTP/code label.
            int skipSpan = phoneOrCardSpan(fullText, run, idx);
            if (skipSpan > 0) {
                idx += skipSpan;
                continue;
            }

            // Recognize evenly-chunked 2-digit grouped OTPs: 2+2+2+2 (8 digits) or 2+2+2 (6 digits).
            if (idx + 2 < run.size() && hasPureLength(run.get(idx), 2)
                    && hasPureLength(run.get(idx + 1), 2) && hasPureLength(run.get(idx + 2), 2)
                    && !hasCurrencyPrefix(fullText, run.get(idx).start())) {
                int endIdx = (idx + 3 < run.size() && hasPureLength(run.get(idx + 3), 2)) ? idx + 3 : idx + 2;
                String groupRaw = fullText.substring(run.get(idx).start(), run.get(endIdx).end());
                String norm = normalize(groupRaw);
                if (seenNorm.add(norm)) {
                    out.add(new Released(groupRaw, sourceApp));
                }
                idx = endIdx + 1;
                continue;
            }

            // Recognize evenly-chunked 2-group spaced OTPs (3+3 or 4+4), even if followed by "10 min".
            if (idx + 1 < run.size()) {
                TokenSpan a = run.get(idx);
                TokenSpan b = run.get(idx + 1);
                boolean spacedPair = (hasPureLength(a, 3) && hasPureLength(b, 3))
                        || (hasPureLength(a, 4) && hasPureLength(b, 4));
                if (spacedPair && !hasCurrencyPrefix(fullText, a.start())) {
                    String pairRaw = fullText.substring(a.start(), b.end());
                    String norm = a.raw() + b.raw();
                    if (seenNorm.add(norm)) {
                        out.add(new Released(pairRaw, sourceApp));
                    }
                    idx += 2;
                    continue;
                }
            }

            TokenSpan t = run.get(idx++);
            String raw = t.raw();
            if (hasCurrencyPrefix(fullText, t.start())) {
                continue;
            }
            if (raw.indexOf('/') >= 0 || DATE_PATTERN.matcher(raw).matches() || DECIMAL_PRICE.matcher(raw).matches()) {
                continue;
            }
            String norm = normalize(raw);
            if (norm.length() >= 4 && norm.length() <= 8 && seenNorm.add(norm)) {
                out.add(new Released(raw, sourceApp));
            }
        }
    }

    private static boolean hasPureLength(TokenSpan t, int len) {
        return t.pureDigits() && t.raw().length() == len;
    }

    private static int phoneOrCardSpan(String fullText, List<TokenSpan> run, int idx) {
        int rem = run.size() - idx;
        boolean labeledCode = hasCodeLabelPrefix(fullText, run.get(idx).start());
        if (rem >= 5 && hasPureLength(run.get(idx), 4) && hasPureLength(run.get(idx + 1), 4)
                && hasPureLength(run.get(idx + 2), 4) && hasPureLength(run.get(idx + 3), 4)
                && hasPureLength(run.get(idx + 4), 3) && !labeledCode) {
            return 5;
        }
        if (rem >= 4 && hasPureLength(run.get(idx), 4) && hasPureLength(run.get(idx + 1), 4)
                && hasPureLength(run.get(idx + 2), 4) && hasPureLength(run.get(idx + 3), 4)
                && !labeledCode) {
            return 4;
        }
        if (rem >= 3 && hasPureLength(run.get(idx), 4) && hasPureLength(run.get(idx + 1), 6)
                && (hasPureLength(run.get(idx + 2), 5) || hasPureLength(run.get(idx + 2), 4))
                && !labeledCode) {
            return 3;
        }
        if (rem >= 3 && hasPureLength(run.get(idx), 3) && hasPureLength(run.get(idx + 1), 3)
                && hasPureLength(run.get(idx + 2), 4) && !labeledCode) {
            return 3;
        }
        return 0;
    }

    private static boolean hasCurrencyPrefix(String text, int start) {
        if (start <= 0) {
            return false;
        }
        char prev = text.charAt(start - 1);
        return prev == '$' || prev == '€' || prev == '£';
    }

    private static boolean hasAreaCodePrefix(String text, int start) {
        if (start <= 0) {
            return false;
        }
        return AREA_CODE_PREFIX.matcher(text.substring(Math.max(0, start - 10), start)).matches();
    }

    private static boolean hasCodeLabelPrefix(String text, int start) {
        if (start <= 0) {
            return false;
        }
        int lookbackStart = Math.max(0, start - 64);
        // Stay within the same sentence/line so an earlier sentence's "code" does not spill over.
        for (int k = start - 1; k >= lookbackStart; k--) {
            char c = text.charAt(k);
            if (c == '.' || c == '!' || c == '?' || c == '\n' || c == '\r' || c == ';') {
                lookbackStart = k + 1;
                break;
            }
        }
        return CODE_LABEL_WORD.matcher(text.substring(lookbackStart, start)).find();
    }

    private static String sanitizeApp(String sourceApp) {
        if (sourceApp == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(sourceApp.length());
        boolean pendingSpace = false;
        for (int i = 0; i < sourceApp.length(); i++) {
            char c = sourceApp.charAt(i);
            // Strip control, format, and prompt-framing delimiters (<, >, ", [, ]) so placeholders
            // written after neutralization can never escape <task_summary>, quoted_data="", or [source=].
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                    || c == '<' || c == '>' || c == '"' || c == '[' || c == ']') {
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
