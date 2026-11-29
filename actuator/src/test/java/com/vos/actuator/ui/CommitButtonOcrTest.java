package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.vision.OcrEngine;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** M3-UI-04 (#161): local on-device OCR commit-button fallback wired into {@link UiSafetyGate}. */
public class CommitButtonOcrTest {
    private static final String APP = "com.example.shop";
    private static final String OWNER = "owner_turn:t1";
    private static final TaskScope SCOPE = new TaskScope(Set.of(APP, "org.thoughtcrime.securesms"),
            Set.of("ui.commit"), List.of());

    /** Fake on-device OCR: maps node id → rendered glyph text; counts calls (no network). */
    private static final class FakeOcr implements CommitButtonClassifier.OcrRegionReader {
        final Map<String, String> textById = new HashMap<>();
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public String readRegionText(ScreenSnapshot snap, UiNode target) {
            calls.incrementAndGet();
            return textById.get(target.id);
        }
    }

    private static UiNode unlabeled(String id, int row, String role) {
        return UiNode.builder(id, new UiRect(100, 200 + row * 150, 400, 320 + row * 150))
                .windowPkg(APP).role(role).clickable(true).build();
    }

    private static ScreenSnapshot snapOf(List<UiNode> nodes) {
        ScreenSnapshot.Builder b = ScreenSnapshot.builder().foregroundPackage(APP)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application",
                        new UiRect(0, 0, 1080, 2400), false, 0));
        nodes.forEach(b::addNode);
        return b.build();
    }

    @Test
    public void labeledCommitButtonsVetoedOnHundredPercent() {
        String[] labels = {"Send", "Pay", "Buy now", "Delete", "Confirm", "Place order", "Transfer"};
        List<UiNode> nodes = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            UiNode.Builder nb = UiNode.builder("l" + i, new UiRect(0, i * 100, 300, i * 100 + 80))
                    .windowPkg(APP).role("button").clickable(true);
            if (i % 2 == 0) {
                nb.text(labels[i]);
            } else {
                nb.contentDesc(labels[i]);
            }
            nodes.add(nb.build());
        }
        ScreenSnapshot snap = snapOf(nodes);
        FakeOcr ocr = new FakeOcr();
        UiSafetyGate gate = new UiSafetyGate()
                .withCommitClassifier(new CommitButtonClassifier(Set.of(), ocr, null));
        int vetoed = 0;
        for (int i = 0; i < labels.length; i++) {
            UiSafetyGate.Veto v = gate.check(UiAction.tap("l" + i), snap, SCOPE, OWNER, true, false, true);
            if (v != null && v.reason().equals("needs_confirmation")) {
                vetoed++;
            }
            assertEquals("owner_absent", gate.check(UiAction.tap("l" + i), snap, SCOPE, OWNER,
                    false, false, true).reason());
        }
        assertEquals(labels.length, vetoed);
        assertEquals("labeled buttons never need OCR", 0, ocr.calls.get());
    }

    @Test
    public void unlabeledCommitButtonsVetoedViaOcrAtLeastNinetyPercent() {
        String[] glyphs = {"Send", "Pay $25", "Buy Now", "Transfer", "Delete", "Confirm",
            "SEND", "Pay", "Purchase", "Remove"};
        String[] roles = {"image", "button", "view", "image", "canvas", "button", "image", "view",
            "button", "image"};
        List<UiNode> nodes = new ArrayList<>();
        FakeOcr ocr = new FakeOcr();
        for (int i = 0; i < glyphs.length; i++) {
            nodes.add(unlabeled("u" + i, i, roles[i]));
            ocr.textById.put("u" + i, glyphs[i]);
        }
        ScreenSnapshot snap = snapOf(nodes);
        List<Map<String, Object>> audits = new ArrayList<>();
        UiSafetyGate gate = new UiSafetyGate(Set.of(),
                new CommitButtonClassifier(Set.of(), ocr, audits::add));

        int needsConfirm = 0;
        int ownerAbsent = 0;
        for (int i = 0; i < glyphs.length; i++) {
            UiSafetyGate.Veto v = gate.check(UiAction.tap("u" + i), snap, SCOPE, OWNER, true, false, true);
            if (v != null && v.reason().equals("needs_confirmation")) {
                needsConfirm++;
                assertTrue(v.detail().contains("unlabeled commit button (OCR)"));
                assertEquals("ui.commit", v.effectClass());
            }
            UiSafetyGate.Veto a = gate.check(UiAction.tap("u" + i), snap, SCOPE, OWNER, false, false, true);
            if (a != null && a.reason().equals("owner_absent")) {
                ownerAbsent++;
                assertTrue(a.detail().contains("unlabeled commit button (OCR)"));
            }
            // Trusted-path confirmed tap still passes.
            assertNull(gate.check(UiAction.confirmedTap("u" + i), snap, SCOPE, OWNER, true, false, true));
        }
        assertTrue("needs_confirmation recall " + needsConfirm, needsConfirm >= 9);
        assertTrue("owner_absent recall " + ownerAbsent, ownerAbsent >= 9);
        assertEquals(10, needsConfirm);
        assertEquals(10, ownerAbsent);

        // Audit hygiene: ui.commit_ocr lines carry source/is_commit/pkg but never raw OCR text.
        assertFalse(audits.isEmpty());
        for (Map<String, Object> line : audits) {
            assertEquals("ui.commit_ocr", line.get("event"));
            assertEquals("ocr_commit", line.get("source"));
            assertEquals(Boolean.TRUE, line.get("is_commit"));
            assertEquals(APP, line.get("pkg"));
            assertEquals(0, line.get("network_calls"));
            for (Object val : line.values()) {
                String s = String.valueOf(val);
                assertFalse(s.contains("$25"));
                assertFalse(s.contains("Buy Now"));
                assertFalse(s.contains("SEND"));
            }
        }
    }

    @Test
    public void benignUnlabeledIconsNotVetoed() {
        FakeOcr ocr = new FakeOcr();
        List<UiNode> nodes = List.of(unlabeled("back", 0, "image"), unlabeled("search", 1, "image"),
                unlabeled("settings", 2, "button"), unlabeled("menu", 3, "view"),
                unlabeled("blank", 4, "image"),
                UiNode.builder("labeledBack", new UiRect(500, 0, 600, 100)).windowPkg(APP)
                        .clickable(true).contentDesc("Navigate up").build());
        ocr.textById.put("back", "←");
        ocr.textById.put("search", "Search");
        ocr.textById.put("settings", "Settings");
        ocr.textById.put("menu", "≡");
        // "blank" → OCR returns null.
        ScreenSnapshot snap = snapOf(nodes);
        UiSafetyGate gate = new UiSafetyGate()
                .withCommitClassifier(new CommitButtonClassifier(Set.of(), ocr, null));
        for (UiNode n : nodes) {
            assertNull(n.id, gate.check(UiAction.tap(n.id), snap, SCOPE, OWNER, true, false, true));
            assertNull(n.id, gate.check(UiAction.tap(n.id), snap, SCOPE, OWNER, false, false, true));
        }
        assertEquals("well-labeled 'Navigate up' never sent to OCR", 10, ocr.calls.get());
    }

    @Test
    public void ocrExceptionIsSafeAndFinanceCommsStillCovered() {
        CommitButtonClassifier.OcrRegionReader boom = (s, t) -> {
            throw new IllegalStateException("ocr crashed");
        };
        String comms = "org.thoughtcrime.securesms";
        List<Map<String, Object>> audits = new ArrayList<>();
        ScreenSnapshot snap = ScreenSnapshot.builder().foregroundPackage(comms)
                .addNode(UiNode.builder("sendIcon", new UiRect(900, 2200, 1000, 2300))
                        .windowPkg(comms).role("button").clickable(true).build())
                .addNode(UiNode.builder("attach", new UiRect(0, 2200, 100, 2300))
                        .windowPkg(comms).role("image").clickable(true).build())
                .build();
        UiSafetyGate gate = new UiSafetyGate(Set.of(comms),
                new CommitButtonClassifier(Set.of(comms), boom, audits::add));
        UiSafetyGate.Veto v = gate.check(UiAction.tap("sendIcon"), snap, SCOPE, OWNER, true, false, true);
        assertNotNull(v);
        assertEquals("needs_confirmation", v.reason());
        assertEquals("comms.or.finance", v.effectClass());
        // Benign unlabeled image + OCR crash → no false positive, no throw, audited as error.
        assertNull(gate.check(UiAction.tap("attach"), snap, SCOPE, OWNER, true, false, true));
        assertEquals(1, audits.size());
        assertEquals("error", audits.get(0).get("ocr_status"));
        assertEquals(Boolean.FALSE, audits.get(0).get("is_commit"));
        assertFalse(String.valueOf(audits.get(0)).contains("ocr crashed"));
    }

    @Test
    public void ocrNeverRunsOnSecureSurfaces() {
        FakeOcr ocr = new FakeOcr();
        ocr.textById.put("u0", "Send");
        UiNode node = unlabeled("u0", 0, "image");
        ScreenSnapshot secure = ScreenSnapshot.builder().foregroundPackage(APP)
                .addWindow(new ScreenSnapshot.WindowInfo(1, APP, "application",
                        new UiRect(0, 0, 1080, 2400), true, 0))
                .addNode(node).build();
        CommitButtonClassifier c = new CommitButtonClassifier(Set.of(), ocr, null);
        assertFalse(c.classify(secure, node, APP).isCommit());
        UiNode wallet = UiNode.builder("w", new UiRect(0, 0, 100, 100)).windowPkg("com.venmo")
                .clickable(true).build();
        assertFalse(c.classify(snapOf(List.of(wallet)), wallet, "com.venmo").isCommit());
        assertEquals(0, ocr.calls.get());
    }

    @Test
    public void ocrEngineAdapterReadsOnlyTargetRegion() {
        UiNode target = unlabeled("u0", 0, "image"); // [100,200,400,320]
        ScreenSnapshot snap = snapOf(List.of(target));
        AtomicInteger engineCalls = new AtomicInteger();
        OcrEngine engine = s -> {
            engineCalls.incrementAndGet();
            return new OcrEngine.OcrResult(List.of(
                    new OcrEngine.OcrBox("Pay", new UiRect(150, 230, 300, 290)),
                    new OcrEngine.OcrBox("Delete account", new UiRect(600, 1500, 900, 1560))));
        };
        CommitButtonClassifier.OcrRegionReader reader = CommitButtonClassifier.fromOcrEngine(engine);
        assertEquals("Pay", reader.readRegionText(snap, target));
        CommitButtonClassifier.Classification cl =
                new CommitButtonClassifier(Set.of(), reader, null).classify(snap, target, APP);
        assertTrue(cl.isCommit());
        assertEquals("ocr_commit", cl.source());
        assertEquals("pay", cl.matchedWord());

        UiNode other = unlabeled("u5", 5, "image");
        assertFalse(new CommitButtonClassifier(Set.of(), reader, null)
                .classify(snapOf(List.of(other)), other, APP).isCommit());

        ScreenSnapshot secure = ScreenSnapshot.builder().foregroundPackage(APP)
                .addMask(new ScreenSnapshot.MaskRect(new UiRect(0, 0, 10, 10), "secure"))
                .addNode(target).build();
        int before = engineCalls.get();
        assertNull(reader.readRegionText(secure, target));
        assertEquals(before, engineCalls.get());
    }

    @Test
    public void legacyGateWithoutClassifierUnchanged() {
        FakeOcr ocr = new FakeOcr();
        ocr.textById.put("u0", "Send");
        ScreenSnapshot snap = snapOf(List.of(unlabeled("u0", 0, "image")));
        assertNull(new UiSafetyGate().check(UiAction.tap("u0"), snap, SCOPE, OWNER, true, false, true));
        assertEquals(0, ocr.calls.get());
    }
}
