package com.vos.actuator.trust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.FastTools;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/**
 * Pure-JVM tests for {@link TypedYesEditorTracker} and its {@link TypedYesInputGuard} +
 * {@link TrustedPath#validateTypedYesProof} contract (§5.5 step 6b, M2-CHAT-02 #71).
 */
public class TypedYesEditorTrackerTest {
    private static final String SHA = CanonicalArgs.sha256Hex("catastrophic-announcement");
    private static final long SHOWN_AT_MS = 10_000L;
    private static final long SUBMIT_AT_MS = 12_000L;

    @Test
    public void cleanSingleCharCommitsAndTrailingBackspaceProduceValidProof() {
        TypedYesEditorTracker tracker = newTracker();

        tracker.onCommitText("y", 0, 0, 0);
        tracker.onCommitText("e", 1, 1, 1);
        tracker.onCommitText("s", 2, 2, 2);
        tracker.onCommitText("x", 3, 3, 3);
        tracker.onDeleteSurroundingText(1, 0, false, 4, 4, 4);

        assertFalse(tracker.isTainted());
        TrustedPath.TypedYesProof proof = tracker.submit("yes", false, SUBMIT_AT_MS);
        assertEquals(TrustedPath.TypedInputSource.IME_SINGLE_CHAR_COMMITS, proof.inputSource());
        assertEquals(3, proof.singleCharCommitCount());
        assertEquals("yes", proof.text());
        assertNull("clean single-char proof must validate", validateProof(proof));
    }

    @Test
    public void selectAllDeleteAfterYesRefusedAcrossAllDeletePaths() {
        // 1) deleteSurroundingText(1, 0) while all text is selected (0..3) -> tainted & refused.
        TypedYesEditorTracker t1 = newTracker();
        commitYes(t1);
        t1.onDeleteSurroundingText(1, 0, false, 0, 3, 3);
        assertTrue(t1.isTainted());
        TrustedPath.TypedYesProof p1 = t1.submit("", false, SUBMIT_AT_MS);
        assertRefused(p1);

        // 2) deleteSurroundingText(3, 0) (multi-char delete at end) -> tainted & refused.
        TypedYesEditorTracker t2 = newTracker();
        commitYes(t2);
        t2.onDeleteSurroundingText(3, 0, false, 3, 3, 3);
        assertTrue(t2.isTainted());
        TrustedPath.TypedYesProof p2 = t2.submit("", false, SUBMIT_AT_MS);
        assertRefused(p2);

        // 3) KEYCODE_DEL with selection (0..3) -> tainted & refused.
        TypedYesEditorTracker t3 = newTracker();
        commitYes(t3);
        t3.onKeyDelete(false, 0, 3, 3);
        assertTrue(t3.isTainted());
        TrustedPath.TypedYesProof p3 = t3.submit("", false, SUBMIT_AT_MS);
        assertRefused(p3);

        // 4) commitText("", 0..3) replacing selection -> tainted & refused.
        TypedYesEditorTracker t4 = newTracker();
        commitYes(t4);
        t4.onCommitText("", 0, 3, 3);
        assertTrue(t4.isTainted());
        TrustedPath.TypedYesProof p4 = t4.submit("", false, SUBMIT_AT_MS);
        assertRefused(p4);
    }

    @Test
    public void cutUndoRedoReplaceTextAndEditorMutationsRefused() {
        for (TypedYesEditorTracker.EditorMenuAction action : TypedYesEditorTracker.EditorMenuAction.values()) {
            TypedYesEditorTracker tracker = newTracker();
            commitYes(tracker);
            tracker.onContextMenuAction(action);
            assertTrue("action must taint: " + action, tracker.isTainted());
            String fieldAfter = action == TypedYesEditorTracker.EditorMenuAction.CUT ? "" : "yes";
            assertRefused(tracker.submit(fieldAfter, false, SUBMIT_AT_MS));
        }

        TypedYesEditorTracker replace = newTracker();
        commitYes(replace);
        replace.onReplaceText();
        assertTrue(replace.isTainted());
        assertRefused(replace.submit("yes", false, SUBMIT_AT_MS));

        TypedYesEditorTracker correction = newTracker();
        commitYes(correction);
        correction.onCommitCorrection();
        assertTrue(correction.isTainted());
        assertRefused(correction.submit("yes", false, SUBMIT_AT_MS));

        TypedYesEditorTracker completion = newTracker();
        commitYes(completion);
        completion.onCommitCompletion();
        assertTrue(completion.isTainted());
        assertRefused(completion.submit("yes", false, SUBMIT_AT_MS));

        TypedYesEditorTracker content = newTracker();
        commitYes(content);
        content.onCommitContent();
        assertTrue(content.isTainted());
        assertRefused(content.submit("yes", false, SUBMIT_AT_MS));

        TypedYesEditorTracker gesture = newTracker();
        commitYes(gesture);
        gesture.onHandwritingGesture();
        assertTrue(gesture.isTainted());
        TrustedPath.TypedYesProof gProof = gesture.submit("yes", false, SUBMIT_AT_MS);
        assertEquals(TrustedPath.TypedInputSource.GESTURE_OR_INJECT, gProof.inputSource());
        assertRefused(gProof);
    }

    @Test
    public void backspaceWithCursorNotAtEndOrModifiersTaints() {
        // Cursor in the middle of "yes" (index 1 of 3) on deleteSurroundingText -> taint.
        TypedYesEditorTracker midIme = newTracker();
        commitYes(midIme);
        midIme.onDeleteSurroundingText(1, 0, false, 1, 1, 3);
        assertTrue(midIme.isTainted());
        assertRefused(midIme.submit("es", false, SUBMIT_AT_MS));

        // Cursor in the middle of "yes" (index 2 of 3) on KEYCODE_DEL -> taint.
        TypedYesEditorTracker midKey = newTracker();
        commitYes(midKey);
        midKey.onKeyDelete(false, 2, 2, 3);
        assertTrue(midKey.isTainted());
        assertRefused(midKey.submit("ys", false, SUBMIT_AT_MS));

        // Ctrl+Backspace (hasModifiers == true) even at end -> taint.
        TypedYesEditorTracker modKey = newTracker();
        commitYes(modKey);
        modKey.onKeyDelete(true, 3, 3, 3);
        assertTrue(modKey.isTainted());
        assertRefused(modKey.submit("", false, SUBMIT_AT_MS));

        // Forward delete -> taint.
        TypedYesEditorTracker fwd = newTracker();
        commitYes(fwd);
        fwd.onKeyForwardDelete();
        assertTrue(fwd.isTainted());
        assertRefused(fwd.submit("yes", false, SUBMIT_AT_MS));

        // commitText with cursor not at end -> taint.
        TypedYesEditorTracker midCommit = newTracker();
        midCommit.onCommitText("y", 0, 0, 0);
        midCommit.onCommitText("s", 1, 1, 1);
        midCommit.onCommitText("e", 1, 1, 2); // inserting between 'y' and 's'
        assertTrue(midCommit.isTainted());
        assertRefused(midCommit.submit("yes", false, SUBMIT_AT_MS));
    }

    @Test
    public void composingSingleCharStepsThenPerCharCommitsStayClean() {
        // Case 1: IME composes "y", "ye", clears composing, then commits "y", "e", "s" per char.
        TypedYesEditorTracker t1 = newTracker();
        t1.onSetComposingText("y", 0, 0, 0);
        assertFalse(t1.isTainted());
        t1.onSetComposingText("ye", 1, 1, 1);
        assertFalse(t1.isTainted());
        t1.onSetComposingText("", 2, 2, 2);
        assertFalse(t1.isTainted());
        assertEquals("", t1.guard().bufferedText());

        commitYes(t1);
        assertFalse(t1.isTainted());
        TrustedPath.TypedYesProof p1 = t1.submit("yes", false, SUBMIT_AT_MS);
        assertNull(validateProof(p1));

        // Case 2: IME composes each character then commits that single character.
        TypedYesEditorTracker t2 = newTracker();
        t2.onSetComposingText("y", 0, 0, 0);
        t2.onCommitText("y", 1, 1, 1);
        t2.onSetComposingText("e", 1, 1, 1);
        t2.onCommitText("e", 2, 2, 2);
        t2.onSetComposingText("s", 2, 2, 2);
        t2.onCommitText("s", 3, 3, 3);
        assertFalse(t2.isTainted());
        TrustedPath.TypedYesProof p2 = t2.submit("yes", false, SUBMIT_AT_MS);
        assertNull(validateProof(p2));

        // Case 3: Normal composing IME builds "y", "ye", "yes" (still NOT tainted!) then commits
        // whole word "yes" -> refused ONLY by existing multi-code-point commit rule (PASTE).
        TypedYesEditorTracker t3 = newTracker();
        t3.onSetComposingText("y", 0, 0, 0);
        t3.onSetComposingText("ye", 1, 1, 1);
        t3.onSetComposingText("yes", 2, 2, 2);
        assertFalse("1-cp composing steps must not taint", t3.isTainted());
        assertEquals("", t3.guard().bufferedText());
        t3.onCommitText("yes", 3, 3, 3);
        assertTrue("multi-cp commitText must taint", t3.isTainted());
        TrustedPath.TypedYesProof p3 = t3.submit("yes", false, SUBMIT_AT_MS);
        assertEquals(TrustedPath.TypedInputSource.PASTE, p3.inputSource());
        assertEquals(0, p3.singleCharCommitCount());
        assertRefused(p3);
    }

    @Test
    public void setComposingTextJumpingByTwoOrMoreCodePointsTaints() {
        // Jump from "" to "ye" (growth = 2) -> taint.
        TypedYesEditorTracker t1 = newTracker();
        t1.onSetComposingText("ye", 0, 0, 0);
        assertTrue(t1.isTainted());
        TrustedPath.TypedYesProof p1 = t1.submit("ye", false, SUBMIT_AT_MS);
        assertEquals(TrustedPath.TypedInputSource.PASTE, p1.inputSource());
        assertRefused(p1);

        // Jump from "y" to "yes" (growth = 2) -> taint.
        TypedYesEditorTracker t2 = newTracker();
        t2.onSetComposingText("y", 0, 0, 0);
        assertFalse(t2.isTainted());
        t2.onSetComposingText("yes", 1, 1, 1);
        assertTrue(t2.isTainted());
        TrustedPath.TypedYesProof p2 = t2.submit("yes", false, SUBMIT_AT_MS);
        assertEquals(TrustedPath.TypedInputSource.PASTE, p2.inputSource());
        assertRefused(p2);
    }

    @Test
    public void finishComposingTextTaintsWhenActiveAndIsBenignWhenEmpty() {
        // Empty composing -> finishComposingText is benign.
        TypedYesEditorTracker clean = newTracker();
        clean.onFinishComposingText();
        commitYes(clean);
        clean.onFinishComposingText();
        assertFalse(clean.isTainted());
        assertNull(validateProof(clean.submit("yes", false, SUBMIT_AT_MS)));

        // Non-empty composing -> finishComposingText commits text never sent via commitText -> taint.
        TypedYesEditorTracker dirty = newTracker();
        dirty.onSetComposingText("y", 0, 0, 0);
        dirty.onSetComposingText("ye", 1, 1, 1);
        dirty.onSetComposingText("yes", 2, 2, 2);
        assertFalse(dirty.isTainted());
        dirty.onFinishComposingText();
        assertTrue(dirty.isTainted());
        assertRefused(dirty.submit("yes", false, SUBMIT_AT_MS));

        // setComposingRegion on committed text -> taint.
        TypedYesEditorTracker region = newTracker();
        commitYes(region);
        region.onSetComposingRegion(0, 3);
        assertTrue(region.isTainted());
        assertRefused(region.submit("yes", false, SUBMIT_AT_MS));
    }

    @Test
    public void fieldGuardMismatchAtSubmitBackstopRefuses() {
        // Guard has clean "yes", but EditText was emptied -> backstop taints and refuses.
        TypedYesEditorTracker emptied = newTracker();
        commitYes(emptied);
        assertFalse(emptied.isTainted());
        TrustedPath.TypedYesProof emptiedProof = emptied.submit("", false, SUBMIT_AT_MS);
        assertEquals(TrustedPath.TypedInputSource.UNKNOWN, emptiedProof.inputSource());
        assertEquals(0, emptiedProof.singleCharCommitCount());
        assertRefused(emptiedProof);

        // Guard has clean "yes", but EditText has different text -> backstop taints and refuses.
        TypedYesEditorTracker altered = newTracker();
        commitYes(altered);
        TrustedPath.TypedYesProof alteredProof = altered.submit("yes ", false, SUBMIT_AT_MS);
        assertEquals(TrustedPath.TypedInputSource.UNKNOWN, alteredProof.inputSource());
        assertEquals(0, alteredProof.singleCharCommitCount());
        assertRefused(alteredProof);

        // Guard has clean "ye" + uncommitted composing "s", field shows "yes" -> backstop refuses.
        TypedYesEditorTracker composingLeft = newTracker();
        composingLeft.onCommitText("y", 0, 0, 0);
        composingLeft.onCommitText("e", 1, 1, 1);
        composingLeft.onSetComposingText("s", 2, 2, 2);
        assertFalse(composingLeft.isTainted());
        TrustedPath.TypedYesProof composingProof = composingLeft.submit("yes", false, SUBMIT_AT_MS);
        assertEquals(TrustedPath.TypedInputSource.UNKNOWN, composingProof.inputSource());
        assertEquals(0, composingProof.singleCharCommitCount());
        assertRefused(composingProof);
    }

    @Test
    public void printableKeyEventMarksCancelledEvenAfterEarlierTaint() {
        TypedYesEditorTracker tracker = newTracker();
        tracker.onContextMenuAction(TypedYesEditorTracker.EditorMenuAction.PASTE);
        assertFalse(tracker.isCancelledByKeyEvent());
        tracker.onKeyEventText("y");
        assertTrue(tracker.isCancelledByKeyEvent());
    }

    private static TypedYesEditorTracker newTracker() {
        return new TypedYesEditorTracker(new TypedYesInputGuard(SHA, SHOWN_AT_MS));
    }

    private static void commitYes(TypedYesEditorTracker tracker) {
        tracker.onCommitText("y", 0, 0, 0);
        tracker.onCommitText("e", 1, 1, 1);
        tracker.onCommitText("s", 2, 2, 2);
    }

    private static void assertRefused(TrustedPath.TypedYesProof proof) {
        assertNotNull(proof);
        assertNotNull("proof must be refused by TrustedPath", validateProof(proof));
    }

    private static String validateProof(TrustedPath.TypedYesProof proof) {
        AtomicLong clock = new AtomicLong(SUBMIT_AT_MS);
        List<Map<String, Object>> audits = new ArrayList<>();
        OwnerPresence presence = new OwnerPresence(clock::get, audits::add);
        presence.pinPhysicalPanel(5, "fts_panel");
        presence.onHumanUnlock();
        presence.onTouchEvent(5, "fts_panel", false, "confirm_card");
        TrustedPath tp = new TrustedPath(
                new OriginGate(audits::add),
                presence,
                new DeferQueue(clock::get, audits::add),
                FastTools.AuditGate.OPEN,
                audits::add,
                null,
                null,
                null,
                null,
                act -> FastTools.Status.VERIFIED,
                TrustedPath.VerifiedEarcon.NOOP);
        TrustedPath.ConfirmationCard card = new TrustedPath.ConfirmationCard(
                "VOS confirm — Pay $50 to Acme",
                SHA,
                CanonicalArgs.sha256Hex("args"),
                OriginGate.ActionTier.CATASTROPHIC,
                TrustedPath.BASE_TYPED_GUARD_MS,
                true,
                true,
                false);
        return tp.validateTypedYesProof(card, proof);
    }
}
