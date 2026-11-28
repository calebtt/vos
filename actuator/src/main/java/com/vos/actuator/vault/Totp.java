package com.vos.actuator.vault;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-JVM RFC 6238 / RFC 4226 TOTP generator for vault-managed 2FA codes. Computed inside
 * {@code com.vos.actuator} and injected directly into a verified target field so neither the TOTP
 * seed nor the live code crosses Binder to {@code com.vos.session}.
 */
public final class Totp {
    public static final int DEFAULT_DIGITS = 6;
    public static final long DEFAULT_STEP_SECONDS = 30L;
    public static final String DEFAULT_ALGO = "HmacSHA1";

    private static final int[] MODULUS = {
            1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000
    };

    private Totp() {
    }

    /** Generates a 6-digit SHA-1 TOTP code for {@code base32Secret} at {@code epochSeconds}. */
    public static String generate(String base32Secret, long epochSeconds) throws GeneralSecurityException {
        return generate(base32Secret, epochSeconds, DEFAULT_STEP_SECONDS, DEFAULT_DIGITS, DEFAULT_ALGO);
    }

    /** Generates an RFC 6238 TOTP code using the given step, digits (6..8), and HMAC algorithm. */
    public static String generate(String base32Secret, long epochSeconds, long stepSeconds,
            int digits, String hmacAlgo) throws GeneralSecurityException {
        if (stepSeconds <= 0) {
            throw new IllegalArgumentException("stepSeconds must be positive");
        }
        if (digits < 6 || digits > 8) {
            throw new IllegalArgumentException("digits must be 6..8");
        }
        byte[] key = decodeBase32(base32Secret);
        try {
            long counter = Math.floorDiv(epochSeconds, stepSeconds);
            return hotp(key, counter, digits, hmacAlgo);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    static String hotp(byte[] key, long counter, int digits, String hmacAlgo) throws GeneralSecurityException {
        byte[] msg = ByteBuffer.allocate(8).putLong(counter).array();
        Mac mac = Mac.getInstance(hmacAlgo);
        mac.init(new SecretKeySpec(key, hmacAlgo));
        byte[] hash = mac.doFinal(msg);
        int offset = hash[hash.length - 1] & 0x0f;
        int binary = ((hash[offset] & 0x7f) << 24)
                | ((hash[offset + 1] & 0xff) << 16)
                | ((hash[offset + 2] & 0xff) << 8)
                | (hash[offset + 3] & 0xff);
        int otp = binary % MODULUS[digits];
        String s = Integer.toString(otp);
        return s.length() >= digits ? s : "0".repeat(digits - s.length()) + s;
    }

    /** Decodes RFC 4648 Base32 (case-insensitive, spaces/hyphens/padding ignored). */
    public static byte[] decodeBase32(String input) {
        if (input == null) {
            throw new IllegalArgumentException("empty base32 secret");
        }
        String clean = input.replaceAll("[\\s=-]+", "").toUpperCase(Locale.ROOT);
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("empty base32 secret");
        }
        byte[] out = new byte[(clean.length() * 5) / 8];
        int buffer = 0;
        int bitsLeft = 0;
        int outPos = 0;
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            int val;
            if (c >= 'A' && c <= 'Z') {
                val = c - 'A';
            } else if (c >= '2' && c <= '7') {
                val = 26 + (c - '2');
            } else {
                throw new IllegalArgumentException("invalid base32 character");
            }
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                bitsLeft -= 8;
                out[outPos++] = (byte) ((buffer >> bitsLeft) & 0xff);
            }
        }
        return outPos == out.length ? out : Arrays.copyOf(out, outPos);
    }
}
