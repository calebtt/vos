package com.vos.actuator.memory;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Whether a fact looks like a high-risk string OwnerMemory must not keep (decision 32, decision 46):
 * a one-time code, a password or PIN, a card number, a key. Memory lines leave the phone inside cloud
 * prompts (§3.9, §3.11), so this errs toward refusing; the owner hears why and can rephrase.
 *
 * <p>The text is normalized the way decision 32 matches: NFKC folded, case folded, and digits joined
 * across whitespace, dashes, dots, commas, slashes and underscores ("482 913", "482-913" and
 * "４８２－９１３" are all "482913"). Then a fact is high-risk when it:
 * <ul>
 *   <li>names a secret (password, passcode, PIN, OTP, verification or security code, 2FA, CVV,
 *       SSN, seed or recovery phrase, API or private key, ...);</li>
 *   <li>holds a standalone 6–8 digit run (the OTP shape; shorter runs such as a street number or a
 *       ZIP code and 10-digit phone numbers pass);</li>
 *   <li>holds a 4–8 digit run next to the word "code" ("the gate code is 4821"; a ZIP, postal
 *       or area code does not count);</li>
 *   <li>holds a 12–19 digit run (a card or account number); or</li>
 *   <li>holds a token of 8 or more characters mixing letters and digits (a password or key shape).</li>
 * </ul>
 * Dates with a four-digit year ("6/14/2010", "2010-06-14") and currency amounts ("$1,250.00") are
 * blanked first, so they are not read as codes. A 7-digit local phone number ("555-0100") is refused
 * as an OTP shape: a false refusal the owner can work around, never a stored code.
 *
 * <p>Pure JVM, no dependencies; the session's {@code HighRiskRedactor} is a separate module.
 */
final class HighRiskCheck {
    private HighRiskCheck() {}

    private static final List<Pattern> SECRET_WORDS = List.of(
            Pattern.compile("\\bpass ?words?\\b"),
            Pattern.compile("\\bpasswd\\b"),
            Pattern.compile("\\bpass ?codes?\\b"),
            Pattern.compile("\\bpass ?phrases?\\b"),
            Pattern.compile("\\bpins?\\b"),
            Pattern.compile("\\bpin ?(number|code)s?\\b"),
            Pattern.compile("\\botps?\\b"),
            Pattern.compile("\\bone[ -]?time (pass)?codes?\\b"),
            Pattern.compile("\\b(verification|security|auth|authentication|login|sign[ -]?in|access|backup|recovery|reset|confirmation|2fa|mfa) codes?\\b"),
            Pattern.compile("\\b(2fa|mfa|totp)\\b"),
            Pattern.compile("\\b(cvv|cvc|cvv2|ssn)\\b"),
            Pattern.compile("\\bsocial security\\b"),
            Pattern.compile("\\b(seed|recovery|mnemonic) (phrase|words?)\\b"),
            Pattern.compile("\\b(api|private|secret|access|encryption) keys?\\b"),
            Pattern.compile("\\b(auth|access|bearer|refresh) tokens?\\b"));

    /** Dates with a four-digit year and currency amounts are not codes; they are blanked before digit runs are joined. */
    private static final Pattern NOT_A_CODE = Pattern.compile(
            "(?<!\\p{N})(\\p{N}{1,2}[/.-]\\p{N}{1,2}[/.-]\\p{N}{4}|\\p{N}{4}[/.-]\\p{N}{1,2}[/.-]\\p{N}{1,2})(?!\\p{N})"
                    + "|\\p{Sc}\\s?[\\p{N},.]+");
    private static final Pattern DIGIT_RUN = Pattern.compile("(?<![\\p{L}\\p{N}])\\p{N}+(?![\\p{L}\\p{N}])");
    private static final Pattern CODE_WORD = Pattern.compile("(?<!\\b(?:zip|postal|post|area|country|dress|bar|qr) )\\bcodes?\\b");
    private static final Pattern MIXED_TOKEN = Pattern.compile("[\\p{L}\\p{N}]{8,}");

    /** True when {@code fact} must not be stored. */
    static boolean isHighRisk(String fact) {
        String folded = Normalizer.normalize(fact, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        String spaced = folded.replaceAll("[\\s\\p{Pd}\\p{Cf}_]+", " ");
        for (Pattern p : SECRET_WORDS) {
            if (p.matcher(spaced).find()) {
                return true;
            }
        }
        String joined = joinDigits(NOT_A_CODE.matcher(folded).replaceAll(" "));
        boolean mentionsCode = CODE_WORD.matcher(spaced).find();
        java.util.regex.Matcher m = DIGIT_RUN.matcher(joined);
        while (m.find()) {
            int n = m.group().length();
            if ((n >= 6 && n <= 8) || n >= 12 || (mentionsCode && n >= 4 && n <= 8)) {
                return true;
            }
        }
        java.util.regex.Matcher t = MIXED_TOKEN.matcher(joined);
        while (t.find()) {
            String tok = t.group();
            if (tok.chars().anyMatch(Character::isLetter) && tok.chars().anyMatch(Character::isDigit)) {
                return true;
            }
        }
        return false;
    }

    /** Removes the separators between two digits, so a spaced or dashed code becomes one run. */
    static String joinDigits(String s) {
        StringBuilder b = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (isSeparator(c) && b.length() > 0 && Character.isDigit(b.charAt(b.length() - 1))) {
                int j = i;
                while (j < s.length() && isSeparator(s.charAt(j))) {
                    j++;
                }
                if (j < s.length() && Character.isDigit(s.charAt(j))) {
                    i = j; // drop the separators between digits
                    continue;
                }
            }
            b.append(c);
            i++;
        }
        return b.toString();
    }

    private static boolean isSeparator(char c) {
        int type = Character.getType(c);
        return Character.isWhitespace(c) || type == Character.SPACE_SEPARATOR || type == Character.DASH_PUNCTUATION
                || type == Character.FORMAT || c == '−'
                || c == '-' || c == '.' || c == '_' || c == '/' || c == ',' || c == '،';
    }
}
