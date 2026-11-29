package com.vos.actuator.vault;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

/** RFC 6238 / RFC 4226 TOTP verification. */
public class TotpTest {
    // RFC 6238 Appendix B SHA-1 test vector: Base32 of ASCII "12345678901234567890"
    private static final String RFC_VECTOR_BASE32 =
            String.join("", "GEZDGNBV", "GY3TQOJQ", "GEZDGNBV", "GY3TQOJQ");

    @Test
    public void rfc6238Sha1TestVectors() throws Exception {
        assertEquals("94287082", Totp.generate(RFC_VECTOR_BASE32, 59L, 30L, 8, "HmacSHA1"));
        assertEquals("07081804", Totp.generate(RFC_VECTOR_BASE32, 1111111109L, 30L, 8, "HmacSHA1"));
        assertEquals("89005924", Totp.generate(RFC_VECTOR_BASE32, 1234567890L, 30L, 8, "HmacSHA1"));
        assertEquals("69279037", Totp.generate(RFC_VECTOR_BASE32, 2000000000L, 30L, 8, "HmacSHA1"));
        // 6-digit default matches the last 6 digits of the 8-digit vector.
        assertEquals("287082", Totp.generate(RFC_VECTOR_BASE32, 59L));
    }

    @Test
    public void toleratesSpacesHyphensLowercaseAndPadding() throws Exception {
        String messy = "gezd-gnbv gy3t qojq gezd gnbv gy3t qojq====";
        assertEquals(Totp.generate(RFC_VECTOR_BASE32, 59L), Totp.generate(messy, 59L));
    }

    @Test
    public void rejectsBadInputs() {
        assertThrows(IllegalArgumentException.class, () -> Totp.generate("", 59L));
        assertThrows(IllegalArgumentException.class, () -> Totp.generate("NOT!BASE32", 59L));
        assertThrows(IllegalArgumentException.class, () -> Totp.generate(RFC_VECTOR_BASE32, 59L, 0L, 6, "HmacSHA1"));
        assertThrows(IllegalArgumentException.class, () -> Totp.generate(RFC_VECTOR_BASE32, 59L, 30L, 5, "HmacSHA1"));
    }
}
