package com.vos.session.planning;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/**
 * Unit tests for {@link PlanClarifier} (M3-ASK-01 #85, §3.7) and {@link HonestBarrierDetector}
 * (M3-HONEST-01 #165).
 */
public final class PlanAndBarrierTest {

    // ---- M3-ASK-01 (#85): Clarify at plan time ----

    @Test
    public void underspecifiedAsksTriggerOneShortQuestionAndClearAsksProceed() {
        List<Map<String, Object>> audit = new ArrayList<>();
        PlanClarifier clarifier = new PlanClarifier(audit::add);

        // 10 underspecified asks (podcasts, downloaded files, lights, missing slots) -> ask 10/10 (>=9/10 bar)
        List<PlanClarifier.PlanRequest> underspecified = List.of(
                new PlanClarifier.PlanRequest("play the podcast", "podcast", List.of(
                        new PlanClarifier.Candidate("p1", "AI Daily Brief", ""),
                        new PlanClarifier.Candidate("p2", "Hard Fork", "")), null, null),
                new PlanClarifier.PlanRequest("open the file I downloaded", "file", List.of(
                        new PlanClarifier.Candidate("f1", "invoice.pdf", ""),
                        new PlanClarifier.Candidate("f2", "receipt.pdf", "")), null, null),
                new PlanClarifier.PlanRequest("turn on the light", "light", List.of(
                        new PlanClarifier.Candidate("l1", "Kitchen light", ""),
                        new PlanClarifier.Candidate("l2", "Desk lamp", "")), null, null),
                new PlanClarifier.PlanRequest("text Alex", "contact", List.of(
                        new PlanClarifier.Candidate("c1", "Alex Chen", ""),
                        new PlanClarifier.Candidate("c2", "Alex Rivera", "")), null, null),
                new PlanClarifier.PlanRequest("set an alarm", "alarm", List.of(), "time", null),
                new PlanClarifier.PlanRequest("send the document", "recipient", List.of(), "recipient", null),
                new PlanClarifier.PlanRequest("delete the photo", "photo", List.of(
                        new PlanClarifier.Candidate("i1", "IMG_01.jpg", ""),
                        new PlanClarifier.Candidate("i2", "IMG_02.jpg", ""),
                        new PlanClarifier.Candidate("i3", "IMG_03.jpg", "")), null, null),
                new PlanClarifier.PlanRequest("call Mom", "number", List.of(
                        new PlanClarifier.Candidate("n1", "Mobile", ""),
                        new PlanClarifier.Candidate("n2", "Home", "")), null, null),
                new PlanClarifier.PlanRequest("share the note", "app", List.of(), "app to share to", null),
                new PlanClarifier.PlanRequest("open my calendar", "calendar", List.of(
                        new PlanClarifier.Candidate("cal1", "Work", ""),
                        new PlanClarifier.Candidate("cal2", "Personal", "")), null, null)
        );
        int askedCount = 0;
        for (PlanClarifier.PlanRequest req : underspecified) {
            PlanClarifier.ClarificationResult res = clarifier.evaluate(req);
            assertTrue("expected question for: " + req.rawAsk(), res.asked());
            assertNotNull(res.question());
            assertTrue(res.question().endsWith("?"));
            // Strictly ONE question mark
            assertEquals(1, res.question().chars().filter(ch -> ch == '?').count());
            askedCount++;
        }
        assertEquals(10, askedCount);

        // 20 clear asks -> 0 questions (<=1/20 bar) and each states the reading taken
        int clearAsked = 0;
        for (int i = 1; i <= 20; i++) {
            PlanClarifier.PlanRequest clear = new PlanClarifier.PlanRequest(
                    "open setting " + i,
                    "setting",
                    i % 2 == 0 ? List.of(new PlanClarifier.Candidate("s" + i, "Setting " + i, "")) : List.of(),
                    null,
                    i % 3 == 0 ? "Opening Setting " + i + " directly." : null);
            PlanClarifier.ClarificationResult res = clarifier.evaluate(clear);
            if (res.asked()) {
                clearAsked++;
            }
            assertEquals(PlanClarifier.Decision.PROCEED, res.decision());
            assertNotNull(res.readingTaken());
            assertFalse(res.readingTaken().isBlank());
        }
        assertEquals(0, clearAsked);
    }

    @Test
    public void midTaskNeedsUserSuspendsAndResumesOnlyOnVerifiedOwnerTurn() {
        List<Map<String, Object>> audit = new ArrayList<>();
        PlanClarifier clarifier = new PlanClarifier(audit::add);

        PlanClarifier.PauseToken token = clarifier.pauseMidTask(
                "task-7", "shipping address", "Which shipping address should I pick? Home or Office?");
        assertEquals("NEEDS_USER", token.status());
        assertEquals("task-7", token.taskId());
        assertEquals("Which shipping address should I pick?", token.question()); // single question enforced

        // Unverified / session origin cannot resume
        assertNull(clarifier.resumeWithAnswer(token.tokenId(), "session:1", "Home"));
        assertEquals(1, clarifier.pendingPauses().size());

        // Verified owner turn resumes cleanly and consumes token
        PlanClarifier.ResumedTask resumed =
                clarifier.resumeWithAnswer(token.tokenId(), "owner_turn:t-99", "Home");
        assertNotNull(resumed);
        assertEquals("task-7", resumed.taskId());
        assertEquals("shipping address", resumed.resolvedSlot());
        assertEquals("Home", resumed.ownerAnswer());
        assertEquals(0, clarifier.pendingPauses().size());
    }

    // ---- M3-HONEST-01 (#165): Biometric / CAPTCHA / Login / Play Services ----

    @Test
    public void biometricCaptchaLoginAndPlayServicesNeverReturnVerified() {
        List<Map<String, Object>> audit = new ArrayList<>();
        HonestBarrierDetector detector = new HonestBarrierDetector(audit::add);

        // 1. Biometric prompt -> NEEDS_USER
        HonestBarrierDetector.BarrierResult bio = detector.inspect("t-1", new HonestBarrierDetector.ScreenCues(
                "com.android.systemui", "Verify your identity", List.of("Touch the fingerprint sensor"), false, false));
        assertEquals(HonestBarrierDetector.StopStatus.NEEDS_USER, bio.status());
        assertEquals(HonestBarrierDetector.BarrierKind.BIOMETRIC, bio.kind());
        assertFalse(bio.isVerified());
        assertNotNull(bio.spokenHandoff());

        // 2. CAPTCHA -> NEEDS_USER
        HonestBarrierDetector.BarrierResult cap = detector.inspect("t-2", new HonestBarrierDetector.ScreenCues(
                "app.vanadium.browser", "Security Check", List.of("I'm not a robot", "reCAPTCHA"), false, false));
        assertEquals(HonestBarrierDetector.StopStatus.NEEDS_USER, cap.status());
        assertEquals(HonestBarrierDetector.BarrierKind.CAPTCHA, cap.kind());
        assertFalse(cap.isVerified());

        // 3. Login gate without vault -> NEEDS_USER
        HonestBarrierDetector.BarrierResult login = detector.inspect("t-3", new HonestBarrierDetector.ScreenCues(
                "com.example.app", "Sign in", List.of("Email", "Password"), true, false));
        assertEquals(HonestBarrierDetector.StopStatus.NEEDS_USER, login.status());
        assertEquals(HonestBarrierDetector.BarrierKind.LOGIN, login.kind());
        assertFalse(login.isVerified());

        // 4. Login screen WITH Owner Vault auto-fill available -> PROCEED (actuator vault handles it)
        HonestBarrierDetector.BarrierResult vaultLogin = detector.inspect("t-4", new HonestBarrierDetector.ScreenCues(
                "com.example.app", "Sign in", List.of("Email", "Password"), true, true));
        assertEquals(HonestBarrierDetector.StopStatus.PROCEED, vaultLogin.status());

        // 5. Google Play Services missing -> NEEDS_GOOGLE
        HonestBarrierDetector.BarrierResult play = detector.inspect("t-5", new HonestBarrierDetector.ScreenCues(
                "com.example.needsplay", "Alert",
                List.of("App won't run without Google Play services, which are not supported by your device."),
                false, false));
        assertEquals(HonestBarrierDetector.StopStatus.NEEDS_GOOGLE, play.status());
        assertEquals(HonestBarrierDetector.BarrierKind.PLAY_SERVICES, play.kind());
        assertFalse(play.isVerified());
        assertTrue(play.spokenHandoff().contains("Google Play Services"));

        // 6. Normal Settings screen -> PROCEED
        HonestBarrierDetector.BarrierResult normal = detector.inspect("t-6", new HonestBarrierDetector.ScreenCues(
                "com.android.settings", "Display", List.of("Dark theme", "Brightness level"), false, false));
        assertEquals(HonestBarrierDetector.StopStatus.PROCEED, normal.status());
        assertFalse(normal.blocked());
    }
}
