package com.vos.actuator.trust;

import java.util.Objects;

/**
 * Pure-JVM input-provenance state machine for the actuator's catastrophic typed-"yes" confirm
 * field ({@code docs/TARGET-PLAN.md} §5.5 step 6b, M2-CHAT-02 #71).
 *
 * <p>On Android, the actuator's confirm {@code EditText} wraps its {@code InputConnection} (with
 * {@code TYPE_TEXT_FLAG_NO_SUGGESTIONS} / {@code TYPE_TEXT_VARIATION_VISIBLE_PASSWORD} so keyboards
 * commit character-by-character) and forwards every input hook here:
 * <ul>
 *   <li>Single-character {@code InputConnection.commitText} advances the clean IME buffer.</li>
 *   <li>Composing updates ({@code setComposingText}) do not advance the clean buffer; keyboards
 *       that ignore {@code TYPE_TEXT_FLAG_NO_SUGGESTIONS} / {@code TYPE_TEXT_VARIATION_VISIBLE_PASSWORD}
 *       and compose then commit a whole word (e.g. {@code commitText("yes", 1)} or
 *       {@code finishComposingText()}) cannot confirm and fail closed as intended by §5.5 step 6b.</li>
 *   <li>Multi-character commits (clipboard paste, glide/word suggestion, bulk injection),
 *       {@code KeyEvent}s (including {@code adb shell input text}), {@code ACTION_SET_TEXT},
 *       accessibility writes, gestures/F7 {@code vos-inject}, direct replies, bubbles, and
 *       session text immediately taint the attempt with their exact {@link TrustedPath.TypedInputSource}.</li>
 * </ul>
 */
public final class TypedYesInputGuard {
    private static final int MAX_BUFFER_LEN = 16;

    private final String boundAnnouncementSha256;
    private final long cardShownUptimeMs;

    private final StringBuilder buffer = new StringBuilder();
    private int singleCharCommitCount = 0;
    private TrustedPath.TypedInputSource taintSource = null;
    private boolean cancelledByKeyEvent = false;

    public TypedYesInputGuard(String boundAnnouncementSha256, long cardShownUptimeMs) {
        if (boundAnnouncementSha256 == null || boundAnnouncementSha256.isBlank()) {
            throw new IllegalArgumentException("boundAnnouncementSha256 required");
        }
        this.boundAnnouncementSha256 = boundAnnouncementSha256;
        this.cardShownUptimeMs = cardShownUptimeMs;
    }

    /** Records an {@code InputConnection.commitText(text, newCursorPosition)} call (1 code point only). */
    public synchronized void onImeCommitText(CharSequence text) {
        if (text == null || text.length() == 0) {
            return;
        }
        if (Character.codePointCount(text, 0, text.length()) != 1) {
            // Reject multi-code-point commits (paste, autocomplete/glide bulk commit, scripted commit).
            markTainted(TrustedPath.TypedInputSource.PASTE, text);
            return;
        }
        if (buffer.length() + text.length() <= MAX_BUFFER_LEN) {
            buffer.append(text);
            singleCharCommitCount++;
        }
    }

    /** Records a single-code-point IME backspace at the end of the text. */
    public synchronized void onImeBackspace() {
        if (buffer.length() > 0) {
            int lastCp = Character.codePointBefore(buffer, buffer.length());
            buffer.delete(buffer.length() - Character.charCount(lastCp), buffer.length());
            if (singleCharCommitCount > 0) {
                singleCharCommitCount--;
            }
        }
    }

    /** Records a raw {@code KeyEvent} (how {@code adb shell input text} and hardware injection arrive). */
    public synchronized void onKeyEventText(CharSequence text) {
        cancelledByKeyEvent = true;
        markTainted(TrustedPath.TypedInputSource.ADB_KEY_EVENT, text);
    }

    /** True once a printable {@code KeyEvent} has arrived (caller should cancel the confirm card immediately). */
    public synchronized boolean isCancelledByKeyEvent() {
        return cancelledByKeyEvent || taintSource == TrustedPath.TypedInputSource.ADB_KEY_EVENT;
    }

    /** Returns the current buffered text tracked by this guard. */
    public synchronized String bufferedText() {
        return buffer.toString();
    }

    /** True once any disallowed source or edit has tainted this guard session. */
    public synchronized boolean isTainted() {
        return taintSource != null;
    }

    /** Records clipboard paste ({@code onTextContextMenuItem(android.R.id.paste)}). */
    public synchronized void onPaste(CharSequence text) {
        markTainted(TrustedPath.TypedInputSource.PASTE, text);
    }

    /** Records {@code AccessibilityNodeInfo.ACTION_SET_TEXT} or direct {@code setText()}. */
    public synchronized void onActionSetText(CharSequence text) {
        markTainted(TrustedPath.TypedInputSource.ACTION_SET_TEXT, text);
    }

    /** Records any other disallowed input channel (accessibility, gesture/vos-inject, direct reply, bubble, session). */
    public synchronized void onDisallowedSource(TrustedPath.TypedInputSource source, CharSequence text) {
        Objects.requireNonNull(source, "source");
        if (source == TrustedPath.TypedInputSource.IME_SINGLE_CHAR_COMMITS) {
            throw new IllegalArgumentException("use onImeCommitText for IME commits");
        }
        markTainted(source, text);
    }

    /** Clears the input buffer and any prior taint when the owner resets the field. */
    public synchronized void clear() {
        buffer.setLength(0);
        singleCharCommitCount = 0;
        taintSource = null;
        cancelledByKeyEvent = false;
    }

    /**
     * Produces a one-shot {@link TrustedPath.TypedYesProof} for submission and immediately resets
     * the guard so a proof cannot be replayed.
     */
    public synchronized TrustedPath.TypedYesProof submit(boolean windowObscured, long nowUptimeMs) {
        String submitted = buffer.toString();
        TrustedPath.TypedInputSource source = taintSource != null
                ? taintSource
                : (singleCharCommitCount > 0
                        ? TrustedPath.TypedInputSource.IME_SINGLE_CHAR_COMMITS
                        : TrustedPath.TypedInputSource.UNKNOWN);
        int commits = taintSource != null ? 0 : singleCharCommitCount;
        long elapsed = nowUptimeMs - cardShownUptimeMs;
        clear();
        return new TrustedPath.TypedYesProof(
                submitted,
                boundAnnouncementSha256,
                source,
                commits,
                elapsed,
                windowObscured);
    }

    private void markTainted(TrustedPath.TypedInputSource source, CharSequence text) {
        if (taintSource == null) {
            taintSource = source;
        }
        if (text != null && buffer.length() < MAX_BUFFER_LEN) {
            int remaining = MAX_BUFFER_LEN - buffer.length();
            buffer.append(text, 0, Math.min(text.length(), remaining));
        }
    }
}
