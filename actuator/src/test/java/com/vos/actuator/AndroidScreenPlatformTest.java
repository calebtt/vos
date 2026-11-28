package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class AndroidScreenPlatformTest {
    @Test
    public void extractsNormalizedHostFromBrowserUrlBarAndRejectsAmbiguousInputs() {
        assertEquals("accounts.spotify.com",
                AndroidScreenPlatform.extractHostFromUrlBar("https://accounts.spotify.com/en/login?foo=1"));
        assertEquals("github.com",
                AndroidScreenPlatform.extractHostFromUrlBar("github.com/settings/security"));
        assertEquals("sub.example.co.uk",
                AndroidScreenPlatform.extractHostFromUrlBar("HTTP://Sub.Example.Co.UK:8443/path"));

        // Must fail closed (null) on userinfo phishing, non-http schemes, search queries, or invalid hosts
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar("https://bank.com@evil.org/login"));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar("javascript:alert(1)"));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar("search query with spaces"));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar("localhost"));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar(""));
        assertNull(AndroidScreenPlatform.extractHostFromUrlBar(null));
    }
}
