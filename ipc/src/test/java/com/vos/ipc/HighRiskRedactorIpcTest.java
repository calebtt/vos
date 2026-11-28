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

        // Google-style G-482913, dot-separated 731.842, spaced 604 219, code before "10 min", and code after "11/28"
        List<HighRiskRedactor.Released> edgeCases = HighRiskRedactor.extractOtpCodes(
                "G-482913 is your Google code; backup 731.842; code 604 219; Code 918273 10 min left; Due 11/28 543210.",
                "Messages");
        assertEquals(5, edgeCases.size());
        assertEquals("482913", edgeCases.get(0).text());
        assertEquals("731.842", edgeCases.get(1).text());
        assertEquals("604 219", edgeCases.get(2).text());
        assertEquals("918273", edgeCases.get(3).text());
        assertEquals("543210", edgeCases.get(4).text());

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
}
