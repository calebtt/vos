package com.vos.actuator.trust;

import java.util.Objects;

/**
 * Pure-JVM input/editor decision tracker sitting between an Android {@code EditText} /
 * {@code InputConnection} and {@link TypedYesInputGuard} ({@code docs/TARGET-PLAN.md} §5.5
 * step 6b, M2-CHAT-02 #71).
 *
 * <p>Tracks committed text (delegated to {@link TypedYesInputGuard}), active composing text,
 * and cursor/selection invariants so the guard buffer cannot silently diverge from the field:
 * <ul>
 *   <li><b>Composing text:</b> {@link #onSetComposingText} never advances the clean buffer.
 *       It stays clean when the cursor is collapsed at the end of the text and the composing
 *       region grows by at most one code point relative to the previous composing text. A
 *       single call jumping by 2+ code points taints with {@link TrustedPath.TypedInputSource#PASTE}.
 *       {@link #onFinishComposingText} taints fail-closed with
 *       {@link TrustedPath.TypedInputSource#UNKNOWN} whenever a non-empty composing region
 *       would be committed without single-code-point {@code commitText} calls (an empty
 *       composing region is a benign no-op). IMEs that compose {@code "y"}, {@code "ye"},
 *       {@code "yes"} and then commit the whole word via one {@code commitText("yes", 1)} are
 *       refused only by {@link TypedYesInputGuard}'s multi-code-point commit rule; IMEs that
 *       commit whole words instead of single characters cannot confirm (intended §5.5 step 6b
 *       fail-closed behaviour).</li>
 *   <li><b>Strict cursor/selection edits:</b> every edit or deletion that occurs with a
 *       non-collapsed selection ({@code selStart != selEnd}) or a cursor not at the end of
 *       the field ({@code selStart != textLength}), every multi-character or forward delete,
 *       and every Cut / Undo / Redo / Paste / Autofill / {@code replaceText} /
 *       {@code setComposingRegion} / correction / completion / handwriting gesture taints
 *       fail-closed.</li>
 *   <li><b>Submit backstop:</b> {@link #submit(CharSequence, boolean, long)} checks that no
 *       composing text remains and that {@link TypedYesInputGuard#bufferedText()} exactly
 *       equals the {@code EditText}'s current text; any mismatch taints the proof as
 *       {@link TrustedPath.TypedInputSource#UNKNOWN} so {@link TrustedPath} refuses and
 *       audits it (never delivering a clean proof).</li>
 * </ul>
 */
public final class TypedYesEditorTracker {
    /** Disallowed editor context-menu actions forwarded from {@code EditText} / {@code InputConnection}. */
    public enum EditorMenuAction {
        PASTE,
        CUT,
        UNDO,
        REDO,
        AUTOFILL,
        OTHER_DISALLOWED
    }

    private final TypedYesInputGuard guard;
    private String composingText = "";

    public TypedYesEditorTracker(TypedYesInputGuard guard) {
        this.guard = Objects.requireNonNull(guard, "guard");
    }

    /** Underlying provenance guard. */
    public TypedYesInputGuard guard() {
        return guard;
    }

    /** Current active composing text tracked from {@code setComposingText}. */
    public synchronized String composingText() {
        return composingText;
    }

    /** True once any disallowed source or edit has tainted the underlying guard. */
    public synchronized boolean isTainted() {
        return guard.isTainted();
    }

    /** True once a printable {@code KeyEvent} has arrived (caller should end the session immediately). */
    public synchronized boolean isCancelledByKeyEvent() {
        return guard.isCancelledByKeyEvent();
    }

    /**
     * Handles {@code InputConnection.commitText(text, newCursorPosition)} BEFORE {@code super}
     * mutates the {@code EditText}.
     */
    public synchronized void onCommitText(CharSequence text, int selStart, int selEnd, int textLength) {
        if (!isCursorAtEndWithNoSelection(selStart, selEnd, textLength)) {
            composingText = "";
            guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
            return;
        }
        composingText = "";
        if (text == null || text.length() == 0) {
            return;
        }
        guard.onImeCommitText(text);
    }

    /**
     * Handles {@code InputConnection.setComposingText(text, newCursorPosition)} BEFORE {@code super}
     * mutates the {@code EditText}.
     *
     * <p>Does not advance the clean buffer. Taints only if the cursor is not collapsed at the end
     * of the text or if this single call grows the composing text by more than one Unicode code
     * point relative to the previous composing text.
     */
    public synchronized void onSetComposingText(CharSequence text, int selStart, int selEnd, int textLength) {
        String next = text == null ? "" : text.toString();
        if (!isCursorAtEndWithNoSelection(selStart, selEnd, textLength)) {
            composingText = next;
            guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
            return;
        }
        int prevCp = composingText.codePointCount(0, composingText.length());
        int nextCp = next.codePointCount(0, next.length());
        composingText = next;
        if (nextCp - prevCp > 1) {
            guard.onPaste("");
        }
    }

    /**
     * Handles {@code InputConnection.setComposingRegion(start, end)}. Any non-empty region (which
     * marks committed text as replaceable) or active composing text (which would be implicitly
     * committed without single-char {@code commitText}) taints fail-closed.
     */
    public synchronized void onSetComposingRegion(int start, int end) {
        if (start != end || !composingText.isEmpty()) {
            composingText = "";
            guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
        }
    }

    /**
     * Handles {@code InputConnection.finishComposingText()}. If a non-empty composing region is
     * active, finishing it would commit text that was never delivered via single-code-point
     * {@code commitText}, so this taints fail-closed. An empty composing region is a benign no-op.
     */
    public synchronized void onFinishComposingText() {
        if (!composingText.isEmpty()) {
            composingText = "";
            guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
        }
    }

    /**
     * Handles {@code deleteSurroundingText} ({@code inCodePoints == false}) and
     * {@code deleteSurroundingTextInCodePoints} ({@code inCodePoints == true}) BEFORE {@code super}
     * mutates the {@code EditText}.
     *
     * <p>Only a single-code-point deletion immediately before a collapsed cursor at the end of the
     * field is accepted cleanly; all other deletions taint fail-closed.
     */
    public synchronized void onDeleteSurroundingText(
            int beforeLength,
            int afterLength,
            boolean inCodePoints,
            int selStart,
            int selEnd,
            int textLength) {
        if (beforeLength == 0 && afterLength == 0) {
            return;
        }
        if (!isCursorAtEndWithNoSelection(selStart, selEnd, textLength)
                || beforeLength != 1
                || afterLength != 0) {
            composingText = "";
            guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
            return;
        }
        if (!composingText.isEmpty()) {
            int lastCp = Character.codePointBefore(composingText, composingText.length());
            int charCount = Character.charCount(lastCp);
            if (!inCodePoints && charCount != 1) {
                composingText = "";
                guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
                return;
            }
            composingText = composingText.substring(0, composingText.length() - charCount);
            return;
        }
        if (textLength == 0) {
            return;
        }
        String buffered = guard.bufferedText();
        if (buffered.isEmpty()) {
            // Field reports text while guard buffer is empty: diverged, fail closed.
            guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
            return;
        }
        if (!inCodePoints) {
            int lastCp = Character.codePointBefore(buffered, buffered.length());
            if (Character.charCount(lastCp) != 1) {
                // Deleting 1 UTF-16 char from a surrogate pair would corrupt/diverge from the buffer.
                guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
                return;
            }
        }
        guard.onImeBackspace();
    }

    /**
     * Handles {@code KeyEvent.KEYCODE_DEL} ({@code ACTION_DOWN}) BEFORE {@code super} mutates
     * the {@code EditText}. Taints if any modifier is pressed, if there is a selection, or if
     * the cursor is not at the end of the text.
     */
    public synchronized void onKeyDelete(boolean hasModifiers, int selStart, int selEnd, int textLength) {
        if (hasModifiers || !isCursorAtEndWithNoSelection(selStart, selEnd, textLength)) {
            composingText = "";
            guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
            return;
        }
        onDeleteSurroundingText(1, 0, true, selStart, selEnd, textLength);
    }

    /** Handles {@code KeyEvent.KEYCODE_FORWARD_DEL} (never a single trailing backspace; always taints). */
    public synchronized void onKeyForwardDelete() {
        composingText = "";
        guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
    }

    /** Handles {@code InputConnection.replaceText} (arbitrary range replacement; always taints). */
    public synchronized void onReplaceText() {
        composingText = "";
        guard.onPaste("");
    }

    /** Handles {@code InputConnection.commitCorrection} (always taints). */
    public synchronized void onCommitCorrection() {
        composingText = "";
        guard.onPaste("");
    }

    /** Handles {@code InputConnection.commitCompletion} (always taints). */
    public synchronized void onCommitCompletion() {
        composingText = "";
        guard.onPaste("");
    }

    /** Handles {@code InputConnection.commitContent} (always taints). */
    public synchronized void onCommitContent() {
        composingText = "";
        guard.onPaste("");
    }

    /** Handles {@code InputConnection.performHandwritingGesture} (always taints). */
    public synchronized void onHandwritingGesture() {
        composingText = "";
        guard.onDisallowedSource(TrustedPath.TypedInputSource.GESTURE_OR_INJECT, "");
    }

    /** Handles Cut / Undo / Redo / Paste / Autofill context menu actions (always taints). */
    public synchronized void onContextMenuAction(EditorMenuAction action) {
        composingText = "";
        if (action == EditorMenuAction.PASTE) {
            guard.onPaste("");
        } else {
            guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
        }
    }

    /** Handles a printable raw {@code KeyEvent} (taints with {@code ADB_KEY_EVENT}). */
    public synchronized void onKeyEventText(CharSequence printable) {
        composingText = "";
        guard.onKeyEventText(printable);
    }

    /** Handles {@code ACTION_SET_TEXT} or programmatic {@code EditText.setText}. */
    public synchronized void onActionSetText(CharSequence text) {
        composingText = "";
        guard.onActionSetText(text == null ? "" : text);
    }

    /**
     * Produces the one-shot {@link TrustedPath.TypedYesProof} with a fail-closed backstop:
     * if active composing text remains OR the guard's buffered text does not exactly equal
     * {@code currentFieldText}, the guard is tainted with
     * {@link TrustedPath.TypedInputSource#UNKNOWN} before submission so {@link TrustedPath}
     * refuses and audits it (never delivering a clean proof).
     */
    public synchronized TrustedPath.TypedYesProof submit(
            CharSequence currentFieldText, boolean windowObscured, long nowUptimeMs) {
        String actual = currentFieldText == null ? "" : currentFieldText.toString();
        String expected = guard.bufferedText();
        if (!composingText.isEmpty() || !expected.equals(actual)) {
            guard.onDisallowedSource(TrustedPath.TypedInputSource.UNKNOWN, "");
        }
        composingText = "";
        return guard.submit(windowObscured, nowUptimeMs);
    }

    private static boolean isCursorAtEndWithNoSelection(int selStart, int selEnd, int textLength) {
        return textLength >= 0 && selStart == selEnd && selStart == textLength;
    }
}
