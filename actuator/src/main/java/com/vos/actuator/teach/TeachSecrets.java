package com.vos.actuator.teach;

import com.vos.ipc.HighRiskRedactor;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Secret-shape detection for Teach by Demonstration (decision 44 with decision 32/46 shapes). Errs
 * toward stripping: a false positive costs the owner one runtime prompt; a false negative would store
 * a secret in a replayable skill file.
 *
 * <p>Text is a secret when it: holds an OTP-like code ({@link HighRiskRedactor#extractOtpCodes}, the
 * shared decision 46 extractor); holds a 12–19 digit run once separators are removed (card/account);
 * holds a token of 8+ characters mixing letters and digits (password/key shape); or names a secret
 * (password, PIN, OTP, CVV, API key, ...).
 */
final class TeachSecrets {
    private TeachSecrets() {}

    private static final List<Pattern> SECRET_WORDS = List.of(
            Pattern.compile("\\bpass ?(words?|codes?|phrases?)\\b"),
            Pattern.compile("\\bpasswd\\b"),
            Pattern.compile("\\bpins?\\b"),
            Pattern.compile("\\botps?\\b"),
            Pattern.compile("\\b(2fa|mfa|totp|cvv|cvc|cvv2|ssn)\\b"),
            Pattern.compile("\\b(verification|security|auth|login|access|backup|recovery) codes?\\b"),
            Pattern.compile("\\b(seed|recovery|mnemonic) (phrase|words?)\\b"),
            Pattern.compile("\\b(api|private|secret|access) keys?\\b"),
            Pattern.compile("\\b(auth|access|bearer|refresh) tokens?\\b"));
    private static final Pattern DIGITS_WITH_SEPARATORS = Pattern.compile("\\d[\\d \\-./]{10,}\\d");
    private static final Pattern MIXED_TOKEN = Pattern.compile("[\\p{L}\\p{N}]{8,}");
    private static final Pattern HAS_LETTER = Pattern.compile("\\p{L}");
    private static final Pattern HAS_DIGIT = Pattern.compile("\\p{N}");

    /** Full check for typed text: OTP, card, password/key shapes, and secret words. */
    static boolean looksSecret(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String norm = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        for (Pattern p : SECRET_WORDS) {
            if (p.matcher(norm).find()) {
                return true;
            }
        }
        if (looksLikeCodeOrCard(norm)) {
            return true;
        }
        Matcher m = MIXED_TOKEN.matcher(norm);
        while (m.find()) {
            String tok = m.group();
            if (HAS_LETTER.matcher(tok).find() && HAS_DIGIT.matcher(tok).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Narrower check for on-screen labels (targets, markers): OTP-like codes and card numbers only,
     * so ordinary resource ids like {@code btn_send2} are not treated as secrets.
     */
    static boolean looksLikeCodeOrCard(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String norm = Normalizer.normalize(text, Normalizer.Form.NFKC);
        if (!HighRiskRedactor.extractOtpCodes(norm, "").isEmpty()) {
            return true;
        }
        Matcher m = DIGITS_WITH_SEPARATORS.matcher(norm);
        while (m.find()) {
            int digits = m.group().replaceAll("\\D", "").length();
            if (digits >= 12 && digits <= 19) {
                return true;
            }
        }
        return false;
    }
}
