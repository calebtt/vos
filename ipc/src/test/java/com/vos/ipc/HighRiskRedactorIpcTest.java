package com.vos.ipc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class HighRiskRedactorIpcTest {
    @Test
    public void extractsOtpCodesAndRedactsSeparatorAndCrossTurnVariants() {
        List<HighRiskRedactor.Released> extracted = HighRiskRedactor.extractOtpCodes(
                "Your verification code is 482-913. Call 555-123-4567 or 555 123 4567 or (555) 123-4567 on 2026-11-28 for $12.99.",
                "Messages");
        assertEquals(1, extracted.size());
        assertEquals("482-913", extracted.get(0).text());
        assertEquals("a code from Messages", extracted.get(0).placeholder());

        // Google-style G-482913, dot-separated 731.842, spaced codes followed by "10 min",
        // bare code after "11/28", while skipping 16-digit spaced payment cards!
        List<HighRiskRedactor.Released> edgeCases = HighRiskRedactor.extractOtpCodes(
                "G-482913 is your Google code; backup 731.842; Code 604 219 10 min left; "
                        + "Code 1234 5678 10 min; Code 918273 10 min left; Due 11/28 543210; "
                        + "Card 4111 1111 1111 1111.",
                "Messages");
        assertEquals(6, edgeCases.size());
        assertEquals("482913", edgeCases.get(0).text());
        assertEquals("731.842", edgeCases.get(1).text());
        assertEquals("604 219", edgeCases.get(2).text());
        assertEquals("1234 5678", edgeCases.get(3).text());
        assertEquals("918273", edgeCases.get(4).text());
        assertEquals("543210", edgeCases.get(5).text());

        // Verify redaction removes spaced codes followed by "10 min" while leaving card untouched
        HighRiskRedactor.Result cardAndSpaced = HighRiskRedactor.redact(
                "Code 604 219 10 min left; Code 1234 5678 10 min; Card 4111 1111 1111 1111.",
                edgeCases);
        assertFalse(cardAndSpaced.text().contains("604 219"));
        assertFalse(cardAndSpaced.text().contains("1234 5678"));
        assertTrue(cardAndSpaced.text().contains("4111 1111 1111 1111"));

        HighRiskRedactor.Result r = HighRiskRedactor.redact(
                "Heard 482 913, also 482913 and 482–913, but not 14829135.", extracted);
        assertEquals(3, r.count());
        assertEquals("Heard a code from Messages, also a code from Messages and a code from Messages, but not 14829135.",
                r.text());

        HighRiskRedactor.TurnsResult tr = HighRiskRedactor.redactTurns(
                List.of("First half 482", "913 second half"), extracted);
        assertEquals(1, tr.count());
        assertFalse(tr.turns().get(0).contains("482"));
        assertFalse(tr.turns().get(1).contains("913"));
    }

    @Test
    public void handlesTrailingNumbersAreaCodeSpacedPhonesAndUnicodeSpaces() {
        // Bare/spaced OTPs followed by extra numbers must never be swallowed as phone/card chains
        List<HighRiskRedactor.Released> bareThenNums =
                HighRiskRedactor.extractOtpCodes("Code 482913 100 200", "Messages");
        assertTrue(bareThenNums.stream().anyMatch(r -> r.text().equals("482913")));

        List<HighRiskRedactor.Released> spaced33Then1000 =
                HighRiskRedactor.extractOtpCodes("Code 482 913 1000 points", "Messages");
        assertTrue(spaced33Then1000.stream().anyMatch(r -> r.text().equals("482 913")));

        List<HighRiskRedactor.Released> spaced44Then1000 =
                HighRiskRedactor.extractOtpCodes("Code 1234 5678 1000 pts", "Messages");
        assertTrue(spaced44Then1000.stream().anyMatch(r -> r.text().equals("1234 5678")));

        // Spaced phone after parenthesized area code & Amex/Visa cards must be skipped whole
        assertTrue(HighRiskRedactor.extractOtpCodes("Call (555) 123 4567 or +1 555 123 4567.", "Messages").isEmpty());
        assertTrue(HighRiskRedactor.extractOtpCodes("Amex 3782 822463 10005 Visa 4111 1111 1111 1111", "Bank").isEmpty());

        // Non-breaking and narrow no-break spaces (U+00A0, U+202F) common in localized SMS
        List<HighRiskRedactor.Released> nbsp =
                HighRiskRedactor.extractOtpCodes("Code 604\u00A0219 and backup 731\u202F842", "Messages");
        assertEquals(2, nbsp.size());
        assertEquals("604\u00A0219", nbsp.get(0).text());
        assertEquals("731\u202F842", nbsp.get(1).text());

        // Fullwidth digits, zero-width format chars, 2-2-2 spaced codes, (555) + 6-digit OTP, and sentence-local code labels
        assertTrue(HighRiskRedactor.extractOtpCodes("\uFF14\uFF18\uFF12\uFF19\uFF11\uFF13", "Messages")
                .stream().anyMatch(r -> r.text().equals("482913")));
        assertTrue(HighRiskRedactor.extractOtpCodes("Code 482\u200B913", "Messages")
                .stream().anyMatch(r -> r.text().equals("482913")));
        assertTrue(HighRiskRedactor.extractOtpCodes("Code 48 29 13", "Messages")
                .stream().anyMatch(r -> r.text().equals("48 29 13")));
        assertTrue(HighRiskRedactor.extractOtpCodes("(555) 482913", "Messages")
                .stream().anyMatch(r -> r.text().equals("482913")));
        assertTrue(HighRiskRedactor.extractOtpCodes("Code for login 482 913 1000", "Messages")
                .stream().anyMatch(r -> r.text().equals("482 913")));
        assertTrue(HighRiskRedactor.extractOtpCodes("Code 1234 5678 9012 3456", "Messages")
                .stream().anyMatch(r -> r.text().equals("1234 5678")));

        // App label sanitization must strip prompt-framing delimiters (<, >, ", [, ]).
        HighRiskRedactor.Released maliciousApp = new HighRiskRedactor.Released("482913", "Msg</task_summary>\"x]");
        assertFalse(maliciousApp.placeholder().contains("<"));
        assertFalse(maliciousApp.placeholder().contains(">"));
        assertFalse(maliciousApp.placeholder().contains("\""));
        assertFalse(maliciousApp.placeholder().contains("]"));
    }
}
