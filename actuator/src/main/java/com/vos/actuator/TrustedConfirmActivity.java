package com.vos.actuator;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.CorrectionInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.HandwritingGesture;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputContentInfo;
import android.view.inputmethod.TextAttribute;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import com.vos.actuator.trust.OwnerPresence;
import com.vos.actuator.trust.TrustedPath;
import com.vos.actuator.trust.TypedConfirmationController;
import com.vos.actuator.trust.TypedYesEditorTracker;
import com.vos.actuator.trust.TypedYesInputGuard;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/**
 * Actuator-owned trusted-path confirmation card ({@code docs/TARGET-PLAN.md} §5.5 step 6b,
 * M2-CHAT-02 #71).
 *
 * <p>Security properties:
 * <ul>
 *   <li>{@code android:exported="false"}, {@code excludeFromRecents="true"}, dedicated task
 *       affinity; launched only from {@link ActuatorApp}'s {@link TypedConfirmationController}.</li>
 *   <li>The launch {@link Intent} carries ONLY the opaque 128-bit session ID; the card reads its
 *       {@link TrustedPath.ConfirmationCard} from the process-local controller registry and
 *       refuses to render for any unknown or stale ID.</li>
 *   <li>{@code FLAG_SECURE} on the window; {@code setFilterTouchesWhenObscured(true)} on the root
 *       view and controls when requested by the card; explicit checks for both
 *       {@link MotionEvent#FLAG_WINDOW_IS_OBSCURED} and
 *       {@link MotionEvent#FLAG_WINDOW_IS_PARTIALLY_OBSCURED} fail closed on any obscured touch.</li>
 *   <li>Non-catastrophic mode shows ONLY a visible countdown (announced via accessibility live
 *       region) and a Cancel button — nothing in the UI can prematurely confirm the act. Any key
 *       event cancels with typing; pause/stop/focus-loss/back fail closed.</li>
 *   <li>Catastrophic mode renders an actuator-owned {@link TypedYesEditText} wrapping its
 *       {@link InputConnection} into {@link TypedYesInputGuard} so only clean single-character IME
 *       commits can satisfy {@link TrustedPath#validateTypedYesProof}.</li>
 * </ul>
 */
public final class TrustedConfirmActivity extends Activity {
    private static final String TAG = "VOSConfirm";
    private static final long COUNTDOWN_POLL_MS = 200L;

    /** Intent extra carrying ONLY the opaque controller session ID (never card text or args). */
    public static final String EXTRA_SESSION_ID = "com.vos.actuator.extra.CONFIRM_SESSION_ID";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final OnBackInvokedCallback backCallback = () -> failClosedAndFinish("back");

    private TypedConfirmationController controller;
    private OwnerPresence ownerPresence;
    private String sessionId;
    private TrustedPath.ConfirmationCard card;
    private TextView statusView;
    private TypedYesEditText yesInput;
    private Button submitButton;
    private TypedYesInputGuard typedYesGuard;
    private TypedYesEditorTracker typedYesTracker;
    private Runnable countdownTicker;

    private boolean resumed;
    private boolean windowFocused;
    private boolean shownReported;
    private boolean verdictDelivered;
    private boolean windowObscured;
    private boolean backCallbackRegistered;
    private long lastDisplayedSeconds = -1L;

    /**
     * Builds the real Android {@link TypedConfirmationController.CardLauncher} from app context.
     *
     * <p>Fails closed fast with {@code "background_start_not_allowed"} when
     * {@code hasResumedForegroundActivity} is false so background callers do not wait for
     * {@code show_timeout} after Android silently drops {@code startActivity}.
     */
    public static TypedConfirmationController.CardLauncher launcher(
            Context context, BooleanSupplier hasResumedForegroundActivity) {
        Context appContext = context.getApplicationContext();
        return new TypedConfirmationController.CardLauncher() {
            @Override
            public boolean launch(String sid) {
                return launchDetailed(sid).launched();
            }

            @Override
            public TypedConfirmationController.LaunchResult launchDetailed(String sid) {
                if (sid == null || sid.isBlank()) {
                    return TypedConfirmationController.LaunchResult.failed("launch_failed");
                }
                boolean foreground;
                try {
                    foreground = hasResumedForegroundActivity != null
                            && hasResumedForegroundActivity.getAsBoolean();
                } catch (RuntimeException e) {
                    foreground = false;
                }
                if (!foreground) {
                    Log.w(TAG, "confirm card launch refused: background_start_not_allowed");
                    return TypedConfirmationController.LaunchResult.failed("background_start_not_allowed");
                }
                try {
                    Intent intent = new Intent(appContext, TrustedConfirmActivity.class);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
                    intent.putExtra(EXTRA_SESSION_ID, sid);
                    appContext.startActivity(intent);
                    return TypedConfirmationController.LaunchResult.OK;
                } catch (RuntimeException e) {
                    Log.w(TAG, "confirm card launch failed: " + e.getClass().getSimpleName());
                    return TypedConfirmationController.LaunchResult.failed("launch_failed");
                }
            }
        };
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

        if (!(getApplication() instanceof ActuatorApp app)) {
            finish();
            return;
        }
        controller = app.typedConfirmationController();
        ownerPresence = app.ownerPresence();
        Intent intent = getIntent();
        sessionId = intent == null ? null : intent.getStringExtra(EXTRA_SESSION_ID);
        if (controller == null || sessionId == null || sessionId.isBlank()) {
            finish();
            return;
        }

        card = controller.bindSession(sessionId, this::dismissFromController);
        if (card == null) {
            // Unknown or stale session id: refuse to render anything.
            finish();
            return;
        }

        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        backCallbackRegistered = true;

        buildUi(card);
    }

    private void buildUi(TrustedPath.ConfirmationCard c) {
        float density = getResources().getDisplayMetrics().density;
        int pad = Math.round(16 * density);
        int gap = Math.round(10 * density);

        SecurityLinearLayout root = new SecurityLinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setFitsSystemWindows(true);
        if (c.filterTouchesWhenObscured()) {
            root.setFilterTouchesWhenObscured(true);
        }

        TextView header = new TextView(this);
        header.setText(R.string.confirm_header);
        header.setTextSize(19);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(header);

        TextView subtitle = new TextView(this);
        subtitle.setText(c.catastrophicRequiresTypedYes()
                ? R.string.confirm_catastrophic_subtitle
                : R.string.confirm_countdown_subtitle);
        subtitle.setTextColor(Color.GRAY);
        subtitle.setPadding(0, gap / 2, 0, gap);
        root.addView(subtitle);

        ScrollView announcementScroll = new ScrollView(this);
        TextView announcement = new TextView(this);
        announcement.setText(c.announcementText());
        announcement.setTextSize(16);
        announcement.setPadding(0, gap / 2, 0, gap);
        announcementScroll.addView(announcement, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(announcementScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        statusView = new TextView(this);
        statusView.setTextSize(15);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        statusView.setPadding(0, gap, 0, gap);
        statusView.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        if (c.catastrophicRequiresTypedYes()) {
            long timeoutMs = controller.sessionTimeoutMs(sessionId);
            if (timeoutMs > 0L) {
                long timeoutSeconds = Math.max(1L, (timeoutMs + 999L) / 1_000L);
                statusView.setText(getString(R.string.confirm_catastrophic_instruction, timeoutSeconds));
            } else {
                statusView.setText(R.string.confirm_catastrophic_instruction_no_seconds);
            }
        } else {
            long initialSeconds = Math.max(1L, (c.guardCountdownMs() + 999L) / 1_000L);
            statusView.setText(getString(R.string.confirm_countdown_seconds, initialSeconds));
        }
        root.addView(statusView);

        if (c.catastrophicRequiresTypedYes()) {
            yesInput = new TypedYesEditText(this);
            yesInput.setHint(R.string.confirm_type_yes_hint);
            yesInput.setEnabled(false); // enabled once onResume + onWindowFocusChanged(true)
            if (c.filterTouchesWhenObscured()) {
                yesInput.setFilterTouchesWhenObscured(true);
            }
            root.addView(yesInput, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, gap, 0, 0);

        Button cancelButton = new Button(this);
        cancelButton.setText(R.string.confirm_cancel);
        if (c.filterTouchesWhenObscured()) {
            cancelButton.setFilterTouchesWhenObscured(true);
        }
        cancelButton.setOnClickListener(v -> cancelByTap());
        actions.addView(cancelButton, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (c.catastrophicRequiresTypedYes()) {
            submitButton = new Button(this);
            submitButton.setText(R.string.confirm_submit);
            submitButton.setEnabled(false); // enabled once shown
            if (c.filterTouchesWhenObscured()) {
                submitButton.setFilterTouchesWhenObscured(true);
            }
            submitButton.setOnClickListener(v -> submitTypedYes());
            actions.addView(submitButton, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        root.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        maybeReportShown();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        windowFocused = hasFocus;
        if (hasFocus) {
            maybeReportShown();
        } else if (shownReported && !verdictDelivered && card != null && !card.catastrophicRequiresTypedYes()) {
            failClosedAndFinish("focus_lost");
        }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        failClosedAndFinish("user_leave");
    }

    @Override
    protected void onPause() {
        resumed = false;
        stopCountdownTicker();
        failClosedAndFinish("paused");
        super.onPause();
    }

    @Override
    protected void onStop() {
        resumed = false;
        stopCountdownTicker();
        failClosedAndFinish("stopped");
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        stopCountdownTicker();
        if (backCallbackRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallbackRegistered = false;
        }
        failClosedAndFinish("destroyed");
        super.onDestroy();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev != null && isObscuredMotionEvent(ev)) {
            onObscuredTouchDetected();
            return false;
        }
        if (ev != null && ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            forwardTouchToOwnerPresence(ev);
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event == null || card == null) {
            return super.dispatchKeyEvent(event);
        }
        if (!card.catastrophicRequiresTypedYes()) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    failClosedAndFinish("back");
                }
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                cancelByTyping();
                return true;
            }
            return true;
        }
        // Catastrophic mode: printable KeyEvents (hardware keyboard / adb input text) immediately
        // cancel the session instead of leaving the card open with injected letters.
        String printable = printableTextFromKeyEvent(event);
        if (printable != null) {
            if (typedYesTracker != null) {
                typedYesTracker.onKeyEventText(printable);
                if (typedYesTracker.isCancelledByKeyEvent()) {
                    cancelByKeyEvent();
                    return true;
                }
            } else {
                cancelByKeyEvent();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void maybeReportShown() {
        if (shownReported || verdictDelivered || !resumed || !windowFocused
                || controller == null || card == null || sessionId == null) {
            return;
        }
        shownReported = true;
        if (!controller.onCardShown(sessionId)) {
            verdictDelivered = true;
            finishIfAlive();
            return;
        }
        long shownAt = controller.sessionShownAtMs(sessionId);
        if (shownAt < 0L) {
            shownAt = SystemClock.uptimeMillis();
        }
        if (card.catastrophicRequiresTypedYes()) {
            typedYesGuard = new TypedYesInputGuard(card.announcementSha256(), shownAt);
            typedYesTracker = new TypedYesEditorTracker(typedYesGuard);
            if (yesInput != null) {
                yesInput.setTracker(typedYesTracker, this::cancelByKeyEvent);
                yesInput.setEnabled(true);
                yesInput.requestFocus();
            }
            if (submitButton != null) {
                submitButton.setEnabled(true);
            }
        } else {
            startCountdownTicker(shownAt, card.guardCountdownMs());
        }
    }

    private void startCountdownTicker(long shownAtMs, long countdownMs) {
        stopCountdownTicker();
        countdownTicker = new Runnable() {
            @Override
            public void run() {
                if (verdictDelivered || isFinishing() || isDestroyed()) {
                    return;
                }
                long elapsed = Math.max(0L, SystemClock.uptimeMillis() - shownAtMs);
                long remaining = Math.max(0L, countdownMs - elapsed);
                long displaySeconds = remaining == 0L ? 0L : (remaining + 999L) / 1_000L;
                if (displaySeconds != lastDisplayedSeconds && statusView != null) {
                    lastDisplayedSeconds = displaySeconds;
                    if (displaySeconds > 0L) {
                        statusView.setText(getString(R.string.confirm_countdown_seconds, displaySeconds));
                    } else {
                        statusView.setText(R.string.confirm_countdown_completing);
                    }
                }
                if (remaining > 0L) {
                    mainHandler.postDelayed(this, Math.min(COUNTDOWN_POLL_MS, remaining));
                }
            }
        };
        countdownTicker.run();
    }

    private void stopCountdownTicker() {
        if (countdownTicker != null) {
            mainHandler.removeCallbacks(countdownTicker);
            countdownTicker = null;
        }
    }

    private void cancelByTap() {
        if (verdictDelivered || controller == null || sessionId == null) {
            return;
        }
        verdictDelivered = true;
        stopCountdownTicker();
        controller.onCancelTap(sessionId);
        finishIfAlive();
    }

    private void cancelByTyping() {
        if (verdictDelivered || controller == null || sessionId == null) {
            return;
        }
        verdictDelivered = true;
        stopCountdownTicker();
        controller.onTypingInput(sessionId);
        finishIfAlive();
    }

    private void cancelByKeyEvent() {
        failClosedAndFinish("key_event_cancelled");
    }

    private void submitTypedYes() {
        if (verdictDelivered || controller == null || sessionId == null || typedYesTracker == null) {
            return;
        }
        if (typedYesTracker.isCancelledByKeyEvent()) {
            cancelByKeyEvent();
            return;
        }
        verdictDelivered = true;
        CharSequence fieldText = yesInput == null ? null : yesInput.getText();
        TrustedPath.TypedYesProof proof =
                typedYesTracker.submit(fieldText, windowObscured, SystemClock.uptimeMillis());
        controller.submitTypedYes(sessionId, proof);
        finishIfAlive();
    }

    private void onObscuredTouchDetected() {
        windowObscured = true;
        if (verdictDelivered || controller == null || sessionId == null || card == null) {
            return;
        }
        verdictDelivered = true;
        stopCountdownTicker();
        if (card.catastrophicRequiresTypedYes()) {
            CharSequence fieldText = yesInput == null ? null : yesInput.getText();
            TrustedPath.TypedYesProof proof = typedYesTracker != null
                    ? typedYesTracker.submit(fieldText, true, SystemClock.uptimeMillis())
                    : new TrustedPath.TypedYesProof(
                            "",
                            card.announcementSha256(),
                            TrustedPath.TypedInputSource.UNKNOWN,
                            0,
                            0L,
                            true);
            controller.submitTypedYes(sessionId, proof);
        } else {
            controller.onObscuredTouch(sessionId);
        }
        finishIfAlive();
    }

    private void failClosedAndFinish(String reason) {
        if (verdictDelivered || controller == null || sessionId == null) {
            return;
        }
        verdictDelivered = true;
        stopCountdownTicker();
        controller.onCardClosedOrError(sessionId, reason);
        finishIfAlive();
    }

    private void dismissFromController() {
        mainHandler.post(() -> {
            verdictDelivered = true;
            stopCountdownTicker();
            finishIfAlive();
        });
    }

    private void finishIfAlive() {
        if (!isFinishing() && !isDestroyed()) {
            finish();
        }
    }

    private void forwardTouchToOwnerPresence(MotionEvent ev) {
        if (ownerPresence == null) {
            return;
        }
        if ((ev.getSource() & InputDevice.SOURCE_TOUCHSCREEN) != InputDevice.SOURCE_TOUCHSCREEN) {
            return;
        }
        int deviceId = ev.getDeviceId();
        try {
            InputDevice dev = InputDevice.getDevice(deviceId);
            String desc = dev == null ? "" : dev.getDescriptor();
            boolean virtual = dev != null && dev.isVirtual();
            ownerPresence.onTouchEvent(deviceId, desc, virtual, "confirm_card");
        } catch (RuntimeException ignored) {
            // Presence fails closed if device lookup is unavailable.
        }
    }

    private static boolean isObscuredMotionEvent(MotionEvent event) {
        if (event == null) {
            return false;
        }
        int flags = event.getFlags();
        return (flags & MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0
                || (flags & MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0;
    }

    private static String printableTextFromKeyEvent(KeyEvent event) {
        if (event == null || event.getAction() != KeyEvent.ACTION_DOWN) {
            return null;
        }
        int unicode = event.getUnicodeChar();
        if (unicode == 0 || Character.isISOControl(unicode)) {
            return null;
        }
        return new String(Character.toChars(unicode));
    }

    /** Root container enforcing obscured-window security filtering on both full and partial overlays. */
    private final class SecurityLinearLayout extends LinearLayout {
        SecurityLinearLayout(Context context) {
            super(context);
        }

        @Override
        public boolean onFilterTouchEventForSecurity(MotionEvent event) {
            if (isObscuredMotionEvent(event) || !super.onFilterTouchEventForSecurity(event)) {
                onObscuredTouchDetected();
                return false;
            }
            return true;
        }
    }

    /**
     * Actuator-owned catastrophic confirmation input (§5.5 step 6b). Wraps its
     * {@link InputConnection} and input hooks into {@link TypedYesEditorTracker} and
     * {@link TypedYesInputGuard} so only clean single-character IME commits at the end of the text
     * can produce an acceptable {@link TrustedPath.TypedYesProof}.
     */
    static final class TypedYesEditText extends EditText {
        private TypedYesEditorTracker tracker;
        private Runnable onKeyEventCancelled;
        private boolean initialized;

        TypedYesEditText(Context context) {
            super(context);
            setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            setSingleLine(true);
            setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            initialized = true;
        }

        void setTracker(TypedYesEditorTracker tracker, Runnable onKeyEventCancelled) {
            this.tracker = tracker;
            this.onKeyEventCancelled = onKeyEventCancelled;
        }

        private int currentTextLength() {
            CharSequence t = getText();
            return t == null ? 0 : t.length();
        }

        private boolean handleContextMenuAction(int id) {
            TypedYesEditorTracker t = tracker;
            if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                if (t != null) {
                    t.onContextMenuAction(TypedYesEditorTracker.EditorMenuAction.PASTE);
                }
                return true;
            }
            if (id == android.R.id.autofill) {
                if (t != null) {
                    t.onContextMenuAction(TypedYesEditorTracker.EditorMenuAction.AUTOFILL);
                }
                return true;
            }
            if (id == android.R.id.cut) {
                if (t != null) {
                    t.onContextMenuAction(TypedYesEditorTracker.EditorMenuAction.CUT);
                }
                return false;
            }
            if (id == android.R.id.undo) {
                if (t != null) {
                    t.onContextMenuAction(TypedYesEditorTracker.EditorMenuAction.UNDO);
                }
                return false;
            }
            if (id == android.R.id.redo) {
                if (t != null) {
                    t.onContextMenuAction(TypedYesEditorTracker.EditorMenuAction.REDO);
                }
                return false;
            }
            return false;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            InputConnection base = super.onCreateInputConnection(outAttrs);
            if (base == null) {
                return null;
            }
            return new InputConnectionWrapper(base, false) {
                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onCommitText(text, getSelectionStart(), getSelectionEnd(), currentTextLength());
                    }
                    return super.commitText(text, newCursorPosition);
                }

                @Override
                public boolean commitText(CharSequence text, int newCursorPosition, TextAttribute textAttribute) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onCommitText(text, getSelectionStart(), getSelectionEnd(), currentTextLength());
                    }
                    return super.commitText(text, newCursorPosition, textAttribute);
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onDeleteSurroundingText(
                                beforeLength, afterLength, false,
                                getSelectionStart(), getSelectionEnd(), currentTextLength());
                    }
                    return super.deleteSurroundingText(beforeLength, afterLength);
                }

                @Override
                public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onDeleteSurroundingText(
                                beforeLength, afterLength, true,
                                getSelectionStart(), getSelectionEnd(), currentTextLength());
                    }
                    return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength);
                }

                @Override
                public boolean setComposingText(CharSequence text, int newCursorPosition) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onSetComposingText(text, getSelectionStart(), getSelectionEnd(), currentTextLength());
                    }
                    return super.setComposingText(text, newCursorPosition);
                }

                @Override
                public boolean setComposingText(
                        CharSequence text, int newCursorPosition, TextAttribute textAttribute) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onSetComposingText(text, getSelectionStart(), getSelectionEnd(), currentTextLength());
                    }
                    return super.setComposingText(text, newCursorPosition, textAttribute);
                }

                @Override
                public boolean setComposingRegion(int start, int end) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onSetComposingRegion(start, end);
                    }
                    return super.setComposingRegion(start, end);
                }

                @Override
                public boolean setComposingRegion(int start, int end, TextAttribute textAttribute) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onSetComposingRegion(start, end);
                    }
                    return super.setComposingRegion(start, end, textAttribute);
                }

                @Override
                public boolean finishComposingText() {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onFinishComposingText();
                    }
                    return super.finishComposingText();
                }

                @Override
                public boolean replaceText(
                        int start, int end, CharSequence text, int newCursorPosition, TextAttribute textAttribute) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onReplaceText();
                    }
                    return super.replaceText(start, end, text, newCursorPosition, textAttribute);
                }

                @Override
                public boolean commitCorrection(CorrectionInfo correctionInfo) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onCommitCorrection();
                    }
                    return super.commitCorrection(correctionInfo);
                }

                @Override
                public boolean commitCompletion(CompletionInfo text) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onCommitCompletion();
                    }
                    return super.commitCompletion(text);
                }

                @Override
                public boolean commitContent(InputContentInfo inputContentInfo, int flags, Bundle opts) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onCommitContent();
                    }
                    return super.commitContent(inputContentInfo, flags, opts);
                }

                @Override
                public void performHandwritingGesture(
                        HandwritingGesture gesture, Executor executor, IntConsumer consumer) {
                    TypedYesEditorTracker t = tracker;
                    if (t != null) {
                        t.onHandwritingGesture();
                    }
                    super.performHandwritingGesture(gesture, executor, consumer);
                }

                @Override
                public boolean performContextMenuAction(int id) {
                    if (handleContextMenuAction(id)) {
                        return true;
                    }
                    return super.performContextMenuAction(id);
                }
            };
        }

        @Override
        public boolean onTextContextMenuItem(int id) {
            if (handleContextMenuAction(id)) {
                return true;
            }
            return super.onTextContextMenuItem(id);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            TypedYesEditorTracker t = tracker;
            if (t != null && event != null && event.getAction() == KeyEvent.ACTION_DOWN) {
                String printable = printableTextFromKeyEvent(event);
                if (printable != null) {
                    t.onKeyEventText(printable);
                    if (t.isCancelledByKeyEvent()) {
                        Runnable cancel = onKeyEventCancelled;
                        if (cancel != null) {
                            cancel.run();
                        }
                        return true;
                    }
                } else if (event.getKeyCode() == KeyEvent.KEYCODE_DEL) {
                    t.onKeyDelete(!event.hasNoModifiers(), getSelectionStart(), getSelectionEnd(), currentTextLength());
                } else if (event.getKeyCode() == KeyEvent.KEYCODE_FORWARD_DEL) {
                    t.onKeyForwardDelete();
                } else if (event.isCtrlPressed() || event.isMetaPressed()) {
                    int code = event.getKeyCode();
                    if (code == KeyEvent.KEYCODE_V) {
                        t.onContextMenuAction(TypedYesEditorTracker.EditorMenuAction.PASTE);
                        return true;
                    } else if (code == KeyEvent.KEYCODE_X) {
                        t.onContextMenuAction(TypedYesEditorTracker.EditorMenuAction.CUT);
                    } else if (code == KeyEvent.KEYCODE_Z) {
                        t.onContextMenuAction(TypedYesEditorTracker.EditorMenuAction.UNDO);
                    } else if (code == KeyEvent.KEYCODE_Y) {
                        t.onContextMenuAction(TypedYesEditorTracker.EditorMenuAction.REDO);
                    }
                }
            }
            return super.dispatchKeyEvent(event);
        }

        @Override
        public boolean performAccessibilityAction(int action, Bundle arguments) {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                CharSequence text = arguments == null
                        ? ""
                        : arguments.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE);
                TypedYesEditorTracker t = tracker;
                if (t != null) {
                    t.onActionSetText(text == null ? "" : text);
                }
                return false;
            }
            return super.performAccessibilityAction(action, arguments);
        }

        @Override
        public void setText(CharSequence text, BufferType type) {
            if (initialized) {
                TypedYesEditorTracker t = tracker;
                if (t != null) {
                    t.onActionSetText(text == null ? "" : text);
                }
            }
            super.setText(text, type);
        }
    }
}
