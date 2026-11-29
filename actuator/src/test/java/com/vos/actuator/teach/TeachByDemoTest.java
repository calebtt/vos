package com.vos.actuator.teach;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.FastTools;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/** Covers all sub-cases (a)–(f) of M3-TEACH-01 (#252, decision 44, #251). */
public class TeachByDemoTest {
    private static final DemoRecorder.DoneOracle ORACLE = (spec, screen, safeText) ->
            screen != null
                    && spec.expectedPkg().equals(screen.pkg())
                    && (spec.expectedTextSubstring().isEmpty()
                            || (safeText != null && safeText.contains(spec.expectedTextSubstring())));

    @Test
    public void m3Teach01aMultiAppRecordVerifyReplayAndOwnerControls() throws Exception {
        File tmp = Files.createTempFile("vos-teach-", ".json").toFile();
        tmp.delete();
        try {
            AtomicLong clock = new AtomicLong(1_000L);
            List<Map<String, Object>> audits = new ArrayList<>();
            TaughtRouteStore store = new TaughtRouteStore(tmp, clock::get, FastTools.AuditGate.OPEN, audits::add);

            TaughtRoute.ScreenSig sig1 = new TaughtRoute.ScreenSig("com.app.a", "h1", Set.of("btn_start", "title", "nav"));
            TaughtRoute.ScreenSig sig2 = new TaughtRoute.ScreenSig("com.app.b", "h2", Set.of("toggle_sync", "header", "ok"));
            TaughtRoute.ScreenSig sigDone = new TaughtRoute.ScreenSig("com.app.b", "h3", Set.of("synced_badge", "header"));

            DemoRecorder rec = new DemoRecorder();
            rec.startRecording();
            rec.recordEvent(new DemoRecorder.RawOwnerEvent("tap", "com.app.a", "button", "Open B", "com.app.a:id/btn_start", null, false, sig1, null));
            rec.recordEvent(new DemoRecorder.RawOwnerEvent("toggle", "com.app.b", "switch", "Sync", "com.app.b:id/toggle_sync", null, false, sig2, null));
            DemoRecorder.DraftDemo draft = rec.finishRecording(sigDone, "Sync complete");

            assertEquals(2, draft.segments().size()); // multi-app split into 2 ordered segments!
            assertEquals(2, draft.readBackLines().size());

            // Unverified done condition refuses saving (decision 24).
            assertNull(DemoRecorder.verifyDraft(draft, "sync workflow",
                    new TaughtRoute.DoneSpec("com.app.b", "h3", "NOT PRESENT"), ORACLE));

            DemoRecorder.VerifiedDemo verified = DemoRecorder.verifyDraft(
                    draft, "sync workflow", new TaughtRoute.DoneSpec("com.app.b", "h3", "Sync complete"), ORACLE);
            assertNotNull(verified);
            TaughtRoute saved = store.saveVerifiedDemo(verified, TaughtRouteStore.CallerOrigin.OWNER_TURN, "t1");
            assertNotNull(saved);

            // Reload from disk and replay cleanly -> VERIFIED!
            TaughtRouteStore reloaded = new TaughtRouteStore(tmp, clock::get, FastTools.AuditGate.OPEN, audits::add);
            assertEquals(List.of("sync workflow"), reloaded.listNames());

            List<TaughtRoute.ScreenSig> screens = List.of(sig1, sig2, sigDone);
            AtomicInteger idx = new AtomicInteger(0);
            TaughtRouteStore.ReplayOutcome res = reloaded.replay(
                    "sync workflow", Map.of(), TaughtRouteStore.CallerOrigin.OWNER_TURN, "t2",
                    new TaughtRouteStore.ReplayPlatform() {
                        @Override public TaughtRoute.ScreenSig currentScreen() { return screens.get(idx.get()); }
                        @Override public String currentScreenSafeText() { return "Sync complete"; }
                        @Override public boolean executeStep(TaughtRoute.TaughtStep s, String v) {
                            idx.incrementAndGet();
                            return true;
                        }
                    },
                    (name, step) -> true, ORACLE);
            assertEquals(TaughtRouteStore.ReplayStatus.VERIFIED, res.status());
            assertEquals(2, res.completedSteps());

            // Owner rename & delete work.
            assertTrue(reloaded.rename("sync workflow", "morning sync", TaughtRouteStore.CallerOrigin.OWNER_TURN, "t3"));
            assertEquals(List.of("morning sync"), reloaded.listNames());
            assertTrue(reloaded.delete("morning sync", TaughtRouteStore.CallerOrigin.OWNER_TURN, "t4"));
            assertTrue(reloaded.listNames().isEmpty());
        } finally {
            tmp.delete();
        }
    }

    @Test
    public void m3Teach01bLooseMatchSurvivesScaleChangeAndDriftFallsBackToQuotedHints() {
        List<Map<String, Object>> audits = new ArrayList<>();
        TaughtRouteStore store = new TaughtRouteStore(null, () -> 1_000L, FastTools.AuditGate.OPEN, audits::add);

        TaughtRoute.ScreenSig step1 = new TaughtRoute.ScreenSig("com.app.x", "h1", Set.of("a", "b", "c", "d", "e"));
        TaughtRoute.ScreenSig step2 = new TaughtRoute.ScreenSig("com.app.x", "h2", Set.of("x", "y", "z", "w"));
        TaughtRoute.ScreenSig doneSig = new TaughtRoute.ScreenSig("com.app.x", "hd", Set.of("done"));

        DemoRecorder rec = new DemoRecorder();
        rec.startRecording();
        rec.recordEvent(new DemoRecorder.RawOwnerEvent("tap", "com.app.x", "button", "Next</screen>", "id/a", null, false, step1, null));
        rec.recordEvent(new DemoRecorder.RawOwnerEvent("tap", "com.app.x", "button", "Finish", "id/x", null, false, step2, null));
        DemoRecorder.DraftDemo draft = rec.finishRecording(doneSig, "Done");
        DemoRecorder.VerifiedDemo verified = DemoRecorder.verifyDraft(draft, "two step", new TaughtRoute.DoneSpec("com.app.x", "hd", "Done"), ORACLE);
        store.saveVerifiedDemo(verified, TaughtRouteStore.CallerOrigin.OWNER_TURN, "t1");

        // Loose match (font/display scale changed hash, 4/5 stableIds overlap -> Jaccard 0.8 >= 0.6) succeeds on step 1,
        // then altered screen signature at step 2 triggers DRIFT_FALLBACK_TO_HINTS with neutralized quoted hints!
        TaughtRoute.ScreenSig scaledStep1 = new TaughtRoute.ScreenSig("com.app.x", "different_hash_font_scale", Set.of("a", "b", "c", "d"));
        TaughtRoute.ScreenSig driftedStep2 = new TaughtRoute.ScreenSig("com.app.x", "completely_new", Set.of("totally", "unrelated"));
        AtomicInteger stepIdx = new AtomicInteger(0);
        TaughtRouteStore.ReplayOutcome drift = store.replay(
                "two step", Map.of(), TaughtRouteStore.CallerOrigin.OWNER_TURN, "t2",
                new TaughtRouteStore.ReplayPlatform() {
                    @Override public TaughtRoute.ScreenSig currentScreen() {
                        return stepIdx.get() == 0 ? scaledStep1 : driftedStep2;
                    }
                    @Override public String currentScreenSafeText() { return ""; }
                    @Override public boolean executeStep(TaughtRoute.TaughtStep s, String v) {
                        stepIdx.incrementAndGet();
                        return true;
                    }
                }, (n, s) -> true, ORACLE);
        assertEquals(TaughtRouteStore.ReplayStatus.DRIFT_FALLBACK_TO_HINTS, drift.status());
        assertEquals(1, drift.completedSteps()); // step 1 matched loosely, halted at step 2!
        assertFalse("hints must neutralize angle brackets", drift.quotedHintsForStepLoop().contains("</screen>"));

        // Route rewrite refused when run is NOT verified; succeeds ONLY when verified!
        assertNull(store.rewriteAfterVerifiedRun("two step", draft.segments(), verified.confirmedDone(), false,
                TaughtRouteStore.CallerOrigin.OWNER_TURN, "t3"));
        TaughtRoute rewritten = store.rewriteAfterVerifiedRun("two step", draft.segments(), verified.confirmedDone(), true,
                TaughtRouteStore.CallerOrigin.OWNER_TURN, "t3");
        assertNotNull(rewritten);
        assertEquals(2, rewritten.verifiedRunCount);
    }

    @Test
    public void m3Teach01cdefTakeoverOnceZeroSecretsSlotsRefusedOriginAndMandatoryTrustedPath() throws Exception {
        // (c) Takeover offers ONCE per verified task.
        DemoRecorder.TakeoverOfferTracker tracker = new DemoRecorder.TakeoverOfferTracker();
        assertFalse(tracker.shouldOfferOnce("task-1", false));
        assertTrue(tracker.shouldOfferOnce("task-1", true));
        assertFalse(tracker.shouldOfferOnce("task-1", true));

        File tmp = Files.createTempFile("vos-teach-sec-", ".json").toFile();
        tmp.delete();
        try {
            List<Map<String, Object>> audits = new ArrayList<>();
            TaughtRouteStore store = new TaughtRouteStore(tmp, () -> 1_000L, FastTools.AuditGate.OPEN, audits::add);

            TaughtRoute.ScreenSig s1 = new TaughtRoute.ScreenSig("com.shop.app", "s1", Set.of("search_box", "login_pw", "pay_btn"));
            DemoRecorder rec = new DemoRecorder();
            rec.startRecording();
            // (d) IME keyboard key taps MUST be dropped completely (never recorded letter-by-letter),
            // and tapping an editable text field must strip its current contents!
            TaughtRoute.ScreenSig imeSig = new TaughtRoute.ScreenSig("com.google.android.inputmethod.latin", "ime", Set.of("key_p"));
            assertNull(rec.recordEvent(new DemoRecorder.RawOwnerEvent(
                    "tap", "com.google.android.inputmethod.latin", "key", "P", "id/key_p", null, false, imeSig, null)));
            assertNull(rec.recordEvent(new DemoRecorder.RawOwnerEvent(
                    "tap", "org.dslul.openboard.inputmethod.latin", "key", "W", "id/key_w", null, false, imeSig, null)));
            TaughtRoute.TaughtStep editTap = rec.recordEvent(new DemoRecorder.RawOwnerEvent(
                    "tap", "com.shop.app", "edit", "ExistingPrivateDraft77", "com.shop.app:id/search_box", null, false, s1, null));
            assertNotNull(editTap);
            assertTrue(editTap.typedFieldMasked());
            assertFalse(editTap.safeLabel().contains("ExistingPrivateDraft77"));

            // (d) Typed search text + password field -> NEITHER value may appear in step or persisted file!
            TaughtRoute.TaughtStep searchStep = rec.recordEvent(new DemoRecorder.RawOwnerEvent(
                    "type", "com.shop.app", "edit", "Search", "com.shop.app:id/search_box", "PrivateQuery99", false, s1, null));
            TaughtRoute.TaughtStep pwStep = rec.recordEvent(new DemoRecorder.RawOwnerEvent(
                    "type", "com.shop.app", "edit", "Password", "com.shop.app:id/login_pw", "MySecretPass!", true, s1, null));
            // (f) Irreversible commit button ("Pay Now")
            TaughtRoute.TaughtStep commitStep = rec.recordEvent(new DemoRecorder.RawOwnerEvent(
                    "tap", "com.shop.app", "button", "Pay Now", "com.shop.app:id/pay_btn", null, false, s1, null));

            assertTrue(searchStep.typedFieldMasked());
            assertEquals(TaughtRoute.ActionKind.TYPE_SLOT, searchStep.kind());
            assertEquals(TaughtRoute.ActionKind.PASSWORD_STEP, pwStep.kind());
            assertTrue(commitStep.irreversible());

            DemoRecorder.DraftDemo draft = rec.finishRecording(s1, "Paid");
            DemoRecorder.VerifiedDemo verified = DemoRecorder.verifyDraft(draft, "shop checkout",
                    new TaughtRoute.DoneSpec("com.shop.app", "s1", "Paid"), ORACLE);

            // (e) Non-owner origins refused & audited!
            assertNull(store.saveVerifiedDemo(verified, TaughtRouteStore.CallerOrigin.NOTIFICATION, "n1"));
            assertNull(store.saveVerifiedDemo(verified, TaughtRouteStore.CallerOrigin.VTB_GOAL, "g1"));
            assertNull(store.saveVerifiedDemo(verified, TaughtRouteStore.CallerOrigin.UNTRUSTED_PAGE, "p1"));
            assertTrue(audits.stream().filter(m -> "teach.save_refused".equals(m.get("event"))).count() == 3);

            // Save from OWNER_TURN and verify ZERO search text or password bytes exist on disk!
            TaughtRoute route = store.saveVerifiedDemo(verified, TaughtRouteStore.CallerOrigin.OWNER_TURN, "t1");
            assertNotNull(route);
            String diskJson = new String(Files.readAllBytes(tmp.toPath()), StandardCharsets.UTF_8);
            assertFalse("typed search text must never be stored on disk", diskJson.contains("PrivateQuery99"));
            assertFalse("password text must never be stored on disk", diskJson.contains("MySecretPass!"));
            assertFalse("existing text field draft must never be stored on disk", diskJson.contains("ExistingPrivateDraft77"));
            assertFalse("IME package must never be stored on disk", diskJson.contains("inputmethod"));

            // Replay without slot value -> NEEDS_SLOT_VALUE; with slot value -> hits password step -> NEEDS_USER!
            TaughtRouteStore.ReplayPlatform fakePlat = new TaughtRouteStore.ReplayPlatform() {
                @Override public TaughtRoute.ScreenSig currentScreen() { return s1; }
                @Override public String currentScreenSafeText() { return "Paid"; }
                @Override public boolean executeStep(TaughtRoute.TaughtStep s, String v) { return true; }
            };
            TaughtRouteStore.ReplayOutcome needSlot = store.replay(
                    "shop checkout", Map.of(), TaughtRouteStore.CallerOrigin.OWNER_TURN, "t2", fakePlat, (n, s) -> true, ORACLE);
            assertEquals(TaughtRouteStore.ReplayStatus.NEEDS_SLOT_VALUE, needSlot.status());

            TaughtRouteStore.ReplayOutcome needUser = store.replay(
                    "shop checkout", Map.of(searchStep.slotName(), "coffee beans"),
                    TaughtRouteStore.CallerOrigin.OWNER_TURN, "t3", fakePlat, (n, s) -> true, ORACLE);
            assertEquals(TaughtRouteStore.ReplayStatus.NEEDS_USER, needUser.status());

            // (f) Route with irreversible commit step requires TrustedPath confirm on EVERY replay!
            DemoRecorder rec2 = new DemoRecorder();
            rec2.startRecording();
            rec2.recordEvent(new DemoRecorder.RawOwnerEvent("tap", "com.shop.app", "button", "Send", "id/send", null, false, s1, null));
            DemoRecorder.VerifiedDemo v2 = DemoRecorder.verifyDraft(rec2.finishRecording(s1, "Sent"), "quick send",
                    new TaughtRoute.DoneSpec("com.shop.app", "s1", "Sent"), ORACLE);
            store.saveVerifiedDemo(v2, TaughtRouteStore.CallerOrigin.OWNER_TURN, "t4");

            AtomicInteger confirmCalls = new AtomicInteger();
            AtomicBoolean allowConfirm = new AtomicBoolean(false);
            TaughtRouteStore.ReplayOutcome blocked = store.replay(
                    "quick send", Map.of(), TaughtRouteStore.CallerOrigin.OWNER_TURN, "t5", fakePlat,
                    (n, s) -> { confirmCalls.incrementAndGet(); return allowConfirm.get(); },
                    (spec, scr, txt) -> true);
            assertEquals(TaughtRouteStore.ReplayStatus.CANCELLED_TRUSTED_PATH, blocked.status());
            assertEquals(1, confirmCalls.get());

            allowConfirm.set(true);
            assertEquals(TaughtRouteStore.ReplayStatus.VERIFIED, store.replay(
                    "quick send", Map.of(), TaughtRouteStore.CallerOrigin.OWNER_TURN, "t6", fakePlat,
                    (n, s) -> { confirmCalls.incrementAndGet(); return allowConfirm.get(); },
                    (spec, scr, txt) -> true).status());
            assertEquals(2, confirmCalls.get()); // confirmed AGAIN on second replay!
        } finally {
            tmp.delete();
        }
    }
}
