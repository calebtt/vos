package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.text.InputType;
import org.junit.Test;

public class AndroidScreenPlatformTest {
    @Test
    public void extractsNormalizedHttpsHostFromBrowserUrlBarAndRejectsHttpAndAmbiguousInputs() {
        assertEquals("accounts.spotify.com",
                AndroidScreenPlatform.extractHostFromUrlBar("https://accounts.spotify.com/en/login?foo=1"));
        assertEquals("github.com",
                AndroidScreenPlatform.extractHostFromUrlBar("github.com/settings/security"));
        assertEquals("sub.example.co.uk",
                AndroidScreenPlatform.extractHostFromUrlBar("HTTPS://Sub.Example.Co.UK:8443/path"));

        // Plaintext HTTP must fail closed (never bind vault logins to http://)
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar("http://accounts.spotify.com/login"));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar("HTTP://bank.example.com"));
        // Userinfo phishing, non-https schemes, search queries, and invalid hosts must fail closed
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar("https://bank.com@evil.org/login"));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar("javascript:alert(1)"));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar("search query with spaces"));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar("localhost"));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar(""));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar(null));
    }

    @Test
    public void otpFieldDetectorUsesWordBoundariesAndRejectsFalsePositives() {
        // True positives
        assertTrue(AndroidScreenPlatform.isOtpField(true, InputType.TYPE_CLASS_TEXT, -1,
                "Enter 2FA code", null, null));
        assertTrue(AndroidScreenPlatform.isOtpField(true, InputType.TYPE_CLASS_TEXT, -1,
                null, "Verification code", "com.app:id/input_field"));
        assertTrue(AndroidScreenPlatform.isOtpField(true, InputType.TYPE_CLASS_TEXT, -1,
                null, null, "com.app:id/smsOtpInput"));
        assertTrue(AndroidScreenPlatform.isOtpField(true, InputType.TYPE_CLASS_NUMBER, 6,
                "Code", null, "com.app:id/code_box"));

        // False positives that MUST be rejected
        assertFalse("footprint contains 'otp' substring, not token",
                AndroidScreenPlatform.isOtpField(true, InputType.TYPE_CLASS_TEXT, -1,
                        null, null, "com.app:id/footprint_name"));
        assertFalse("photo_options must not match",
                AndroidScreenPlatform.isOtpField(true, InputType.TYPE_CLASS_TEXT, -1,
                        null, null, "com.app:id/photo_options"));
        assertFalse("5-digit ZIP code numeric field must not match OTP",
                AndroidScreenPlatform.isOtpField(true, InputType.TYPE_CLASS_NUMBER, 5,
                        "ZIP code", null, "com.app:id/postal_zip"));
        assertFalse("4-digit birth year must not match OTP",
                AndroidScreenPlatform.isOtpField(true, InputType.TYPE_CLASS_NUMBER, 4,
                        "Birth year", null, "com.app:id/year"));
        assertFalse("non-editable node must not match",
                AndroidScreenPlatform.isOtpField(false, InputType.TYPE_CLASS_NUMBER, 6,
                        "OTP", null, "com.app:id/otp"));
    }
}
