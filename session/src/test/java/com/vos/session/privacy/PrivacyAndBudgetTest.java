package com.vos.session.privacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.vos.ipc.HighRiskRedactor;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Unit tests for {@link VendorRetentionCatalog} (M3-PRIV-02 #97), {@link CloudMinimizer}
 * (M3-PRIV-03 #98), and {@link StepBudgetTracker} (M3-IMG-02 #92).
 */
public final class PrivacyAndBudgetTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    // ---- M3-PRIV-02 (#97): Vendor retention record & ZDR audit ----

    @Test
    public void vendorRetentionCatalogListsDisclosuresAndAuditsZdrOnEveryStep() {
        VendorRetentionCatalog catalog = VendorRetentionCatalog.defaultCatalog();
        assertFalse(catalog.destinations().isEmpty());
        for (VendorRetentionCatalog.VendorRecord rec : catalog.destinations()) {
            assertFalse(rec.retentionPolicy().isBlank());
            assertFalse(rec.trainingUsePolicy().isBlank());
            assertNotNull(rec.zdrStatus());
            assertTrue(rec.sourceDate().matches("\\d{4}-\\d{2}-\\d{2}"));
        }

        // 10 cloud steps against xAI each emit an audit line carrying x-zero-data-retention
        for (int step = 1; step <= 10; step++) {
            Map<String, Object> auditLine = catalog.buildUploadAuditFields(
                    "api.x.ai",
                    Map.of("X-Zero-Data-Retention", "true"),
                    Map.of("x-zero-data-retention", "true"),
                    "task-xai",
                    step,
                    512,
                    32_000);
            assertEquals("xai", auditLine.get("vendor"));
            assertEquals("true", auditLine.get(VendorRetentionCatalog.ZDR_HEADER));
            assertEquals(512, auditLine.get("text_bytes"));
            assertEquals(32_000, auditLine.get("image_bytes"));
            assertEquals("2026-10-18", auditLine.get("retention_source_date"));
        }

        // Missing ZDR header is audited honestly as "absent"
        Map<String, Object> absentLine = catalog.buildUploadAuditFields(
                "api.x.ai", Map.of(), Map.of(), "task-xai", 11, 100, 0);
        assertEquals("absent", absentLine.get(VendorRetentionCatalog.ZDR_HEADER));
    }

    // ---- M3-PRIV-03 (#98): Cloud minimization ----

    @Test
    public void settingsWithSplitScreenChatAndBubbleUploadsZeroChatOrBubbleTextAndPixels() {
        CloudMinimizer minimizer = new CloudMinimizer();

        CloudMinimizer.WindowObservation settingsWin = new CloudMinimizer.WindowObservation(
                1, "com.android.settings", CloudMinimizer.WindowKind.SPLIT_SCREEN, 10,
                new CloudMinimizer.Rect(0, 0, 1080, 1200), false,
                List.of("Display", "Dark theme", "Code 482913"));
        CloudMinimizer.WindowObservation chatSplit = new CloudMinimizer.WindowObservation(
                2, "com.vos.fixture.chat", CloudMinimizer.WindowKind.SPLIT_SCREEN, 10,
                new CloudMinimizer.Rect(0, 1200, 1080, 2400), false,
                List.of("Private chat message from Sam", "Meet at 5pm"));
        CloudMinimizer.WindowObservation bubble = new CloudMinimizer.WindowObservation(
                3, "com.vos.fixture.chat", CloudMinimizer.WindowKind.BUBBLE, 25,
                new CloudMinimizer.Rect(700, 200, 1060, 560), false,
                List.of("Secret bubble text"));

        CloudMinimizer.MinimizedPayload out = minimizer.minimize(
                Set.of("com.android.settings"),
                List.of(settingsWin, chatSplit, bubble),
                List.of(new HighRiskRedactor.Released("482913", "Signal")));

        // 0 chat or bubble text uploaded
        assertEquals(List.of("com.android.settings"), out.allowedPackagesIncluded());
        for (String t : out.retainedTextElements()) {
            assertFalse(t.contains("Sam"));
            assertFalse(t.contains("bubble"));
            assertFalse(t.contains("482913"));
        }
        assertEquals(2, out.strippedWindowCount());
        assertEquals(3, out.strippedTextCount());
        assertEquals(1, out.redactionCount());

        // Crop strictly covers Settings (0..1200), excluding split-screen chat (1200..2400)
        assertEquals(new CloudMinimizer.Rect(0, 0, 1080, 1200), out.cropRect());
        // Overlapping bubble produces an explicit local MaskBox -> 0 bubble pixels uploaded
        assertEquals(1, out.maskBoxes().size());
        assertEquals("bubble", out.maskBoxes().get(0).reason());
        assertEquals(new CloudMinimizer.Rect(700, 200, 1060, 560), out.maskBoxes().get(0).localBounds());
    }

    @Test
    public void markorNoteTaskUploadsOnlyMarkorWindow() {
        CloudMinimizer minimizer = new CloudMinimizer();
        CloudMinimizer.WindowObservation markor = new CloudMinimizer.WindowObservation(
                10, "net.gsantner.markor", CloudMinimizer.WindowKind.APPLICATION, 10,
                new CloudMinimizer.Rect(0, 100, 1080, 2300), false,
                List.of("Groceries: oat milk, coffee"));
        CloudMinimizer.WindowObservation notif = new CloudMinimizer.WindowObservation(
                11, "org.thoughtcrime.securesms", CloudMinimizer.WindowKind.NOTIFICATION, 30,
                new CloudMinimizer.Rect(0, 0, 1080, 240), false,
                List.of("Bank alert: $500"));

        CloudMinimizer.MinimizedPayload out = minimizer.minimize(
                Set.of("net.gsantner.markor"), List.of(markor, notif), List.of());

        assertEquals(List.of("net.gsantner.markor"), out.allowedPackagesIncluded());
        assertEquals(List.of("Groceries: oat milk, coffee"), out.retainedTextElements());
        assertEquals(new CloudMinimizer.Rect(0, 100, 1080, 2300), out.cropRect());
        assertEquals(1, out.maskBoxes().size());
        assertEquals(new CloudMinimizer.Rect(0, 0, 1080, 140), out.maskBoxes().get(0).localBounds());
    }

    // ---- M3-PRIV-03 (#98) + M3-IMG-02 (#92): Step Budget Log ----

    @Test
    public void stepBudgetRefusesHonestlyWithNeedsBudgetAndPersistsLog() {
        File logFile = new File(new File(tmp.getRoot(), "budget"), "task_budget.json");
        List<Map<String, Object>> audit = new ArrayList<>();
        StepBudgetTracker.Budget tight = new StepBudgetTracker.Budget(10, 2, 100_000L, 10_000L);

        StepBudgetTracker tracker = new StepBudgetTracker("t-budget", tight, logFile, () -> 1_000L, audit::add);

        assertTrue(tracker.checkAndRecord(1, 400, 30_000, true, "api.x.ai", "true").allowed());
        assertTrue(tracker.checkAndRecord(2, 500, 35_000, true, "api.x.ai", "true").allowed());

        // 3rd image exceeds maxImages=2 -> honest NEEDS_BUDGET stop audited with text_bytes!
        StepBudgetTracker.CheckResult over = tracker.checkAndRecord(3, 600, 25_000, true, "api.x.ai", "true");
        assertFalse(over.allowed());
        assertEquals(StepBudgetTracker.DecisionStatus.NEEDS_BUDGET, over.status());
        assertEquals("NEEDS_BUDGET", over.stopCode());
        assertEquals("max_images_exceeded", over.reason());
        assertEquals(2, over.totalImages());
        assertEquals(900, over.totalTextBytes());

        Map<String, Object> refusalAudit = audit.get(audit.size() - 1);
        assertEquals("budget.needs_budget", refusalAudit.get("event"));
        assertEquals("NEEDS_BUDGET", refusalAudit.get("stop_code"));
        assertEquals(600, refusalAudit.get("text_bytes"));

        // Text-only step still fits within text/step budget
        assertTrue(tracker.checkAndRecord(3, 600, 0, false, "api.x.ai", "true").allowed());

        // Reload from disk preserves all 3 accepted steps
        StepBudgetTracker reloaded = new StepBudgetTracker("t-budget", tight, logFile, () -> 2_000L, m -> { });
        assertEquals(3, reloaded.totalSteps());
        assertEquals(2, reloaded.totalImages());
        assertEquals(1_500L, reloaded.totalTextBytes());
        assertEquals(65_000L, reloaded.totalImageBytes());
    }
}
