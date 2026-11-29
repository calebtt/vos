package com.vos.actuator.teach;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Actuator-side demonstration recorder and sanitizer for Teach by Demonstration (decision 44, #251,
 * M3-TEACH-01 #252).
 *
 * <p>Privacy &amp; security rules enforced during recording:
 * <ul>
 *   <li>Password, OTP, and secure fields are NEVER recorded with text or values: they become
 *       {@link TaughtRoute.ActionKind#PASSWORD_STEP} with label {@code "[secure]"} so replay stops
 *       with {@code NEEDS_USER}.</li>
 *   <li>Every field the owner typed into (§3.9 IME rule, M3-TEACH-01 (d)) loses its text completely
 *       and is marked {@code typedFieldMasked = true} (both the keyboard AND the typed-into field
 *       are masked in stored frames/trees). Only its role, resourceId, and a slot name are kept.</li>
 *   <li>Commit buttons (send, pay, buy, confirm, delete, post, transfer, etc.) are tagged
 *       {@code irreversible = true} so every replay routes through TrustedPath confirmation.</li>
 *   <li>Only a demonstration whose owner-confirmed {@link TaughtRoute.DoneSpec} verifies on the
 *       final screen becomes a {@link VerifiedDemo} eligible for {@link TaughtRouteStore} (decision 24).</li>
 * </ul>
 */
public final class DemoRecorder {
    private static final Pattern COMMIT_LEXICON = Pattern.compile(
            "(?i)\\b(send|pay|buy|place order|confirm|delete|remove|post|publish|transfer|uninstall|sign out|reset|submit order)\\b");
    private static final Pattern IME_PACKAGE_PATTERN = Pattern.compile(
            "(?i)(inputmethod|latinime|gboard|florisboard|openboard|heliboard|swiftkey|anysoftkeyboard|keyboard|\\.ime\\b)");
    private static final Pattern EDITABLE_ROLE_PATTERN = Pattern.compile(
            "(?i)(^edit$|edittext|textfield|text_field|search_box|input_field)");

    /** Raw owner event observed by the actuator during "watch me" or takeover. */
    public record RawOwnerEvent(
            String eventType, // tap | toggle | scroll | type
            String pkg,
            String role,
            String label,
            String resourceId,
            String typedText,
            boolean passwordOrSecureField,
            TaughtRoute.ScreenSig screenSig,
            String scrollToward) { }

    /** Machine-checkable done oracle evaluated on the final screen before saving (decision 24/25). */
    public interface DoneOracle {
        boolean verify(TaughtRoute.DoneSpec spec, TaughtRoute.ScreenSig finalScreen, String finalScreenSafeText);
    }

    /** A recorded, sanitized demonstration awaiting owner read-back, naming, and done verification. */
    public record DraftDemo(
            List<TaughtRoute.AppSegment> segments,
            List<String> readBackLines,
            TaughtRoute.DoneSpec proposedDone,
            TaughtRoute.ScreenSig finalScreen,
            String finalScreenSafeText) { }

    /** A demonstration that passed the actuator's done check and is eligible to save as a route. */
    public record VerifiedDemo(
            String name,
            List<TaughtRoute.AppSegment> segments,
            TaughtRoute.DoneSpec confirmedDone) { }

    /**
     * Tracks one-shot "offer once to remember" state after an owner takeover completes a task
     * (M3-TEACH-01 (c)): offers at most once per taskId.
     */
    public static final class TakeoverOfferTracker {
        private final Set<String> offeredTaskIds = new LinkedHashSet<>();

        public synchronized boolean shouldOfferOnce(String taskId, boolean doneConditionVerified) {
            if (!doneConditionVerified || taskId == null || taskId.isBlank()) {
                return false;
            }
            return offeredTaskIds.add(taskId);
        }
    }

    private final List<TaughtRoute.TaughtStep> recorded = new ArrayList<>();
    private boolean recording = false;
    private int slotCounter = 0;

    public synchronized void startRecording() {
        recorded.clear();
        slotCounter = 0;
        recording = true;
    }

    public synchronized boolean isRecording() {
        return recording;
    }

    /**
     * Records and immediately sanitizes one owner action. Returns the sanitized step (guaranteed
     * free of passwords and typed text), or {@code null} if not recording.
     */
    public synchronized TaughtRoute.TaughtStep recordEvent(RawOwnerEvent ev) {
        if (!recording || ev == null) {
            return null;
        }
        String pkg = ev.pkg() == null ? "" : ev.pkg().trim();
        String role = ev.role() == null ? "view" : ev.role().trim();
        String resId = ev.resourceId() == null ? "" : ev.resourceId().trim();
        String type = ev.eventType() == null ? "tap" : ev.eventType().trim().toLowerCase(Locale.ROOT);

        // §3.9 IME rule + M3-TEACH-01 (d): drop ALL keyboard/IME window events completely so
        // per-key accessibility taps can NEVER record typed text or passwords letter by letter.
        if (isImeWindow(pkg, role)) {
            return null;
        }

        TaughtRoute.TaughtStep step;
        if (ev.passwordOrSecureField()) {
            // M3-TEACH-01 (d): never record password/secure input or label text; replay stops with NEEDS_USER.
            step = new TaughtRoute.TaughtStep(
                    TaughtRoute.ActionKind.PASSWORD_STEP,
                    pkg, role, "[secure]", resId, "", true, false, ev.screenSig(), "");
        } else if ("type".equals(type) || (ev.typedText() != null && !ev.typedText().isEmpty())) {
            // §3.9 IME rule + M3-TEACH-01 (d): drop ALL typed text completely; keep only slot + field locator.
            slotCounter++;
            String slot = deriveSlotName(resId, role, slotCounter);
            step = new TaughtRoute.TaughtStep(
                    TaughtRoute.ActionKind.TYPE_SLOT,
                    pkg, role, "[slot:" + slot + "]", resId, slot, true, false, ev.screenSig(), "");
        } else if ("scroll".equals(type)) {
            step = new TaughtRoute.TaughtStep(
                    TaughtRoute.ActionKind.SCROLL,
                    pkg, role, "", resId, "", false, false, ev.screenSig(),
                    ev.scrollToward() == null ? "end" : ev.scrollToward());
        } else if ("toggle".equals(type)) {
            step = new TaughtRoute.TaughtStep(
                    TaughtRoute.ActionKind.TOGGLE,
                    pkg, role, sanitizeLabel(ev.label()), resId, "", false, false, ev.screenSig(), "");
        } else if (isEditableRole(role)) {
            // Tapping an editable text field may carry its current contents in label; mask it unconditionally.
            step = new TaughtRoute.TaughtStep(
                    TaughtRoute.ActionKind.TAP,
                    pkg, role, "[text_field]", resId, "", true, false, ev.screenSig(), "");
        } else {
            String safeLabel = sanitizeLabel(ev.label());
            boolean irreversible = isCommitTarget(safeLabel, resId);
            step = new TaughtRoute.TaughtStep(
                    irreversible ? TaughtRoute.ActionKind.COMMIT_TAP : TaughtRoute.ActionKind.TAP,
                    pkg, role, safeLabel, resId, "", false, irreversible, ev.screenSig(), "");
        }
        recorded.add(step);
        return step;
    }

    /** Stops recording and returns a sanitized {@link DraftDemo} with read-back lines and proposed done condition. */
    public synchronized DraftDemo finishRecording(TaughtRoute.ScreenSig finalScreen, String finalScreenSafeText) {
        recording = false;
        Objects.requireNonNull(finalScreen, "finalScreen");
        List<TaughtRoute.AppSegment> segments = splitByApp(recorded);
        List<String> readBack = new ArrayList<>(recorded.size());
        for (int i = 0; i < recorded.size(); i++) {
            readBack.add(recorded.get(i).workLogLine(i + 1));
        }
        String safeFinalText = finalScreenSafeText == null ? "" : finalScreenSafeText.trim();
        TaughtRoute.DoneSpec proposed = new TaughtRoute.DoneSpec(
                finalScreen.pkg(),
                finalScreen.hash(),
                safeFinalText.length() > 64 ? safeFinalText.substring(0, 64) : safeFinalText);
        return new DraftDemo(segments, Collections.unmodifiableList(readBack), proposed, finalScreen, safeFinalText);
    }

    /**
     * Confirms a draft demonstration: the actuator checks {@code confirmedDone} on the final screen
     * via {@code oracle}. Only a verified demonstration becomes a {@link VerifiedDemo} (decision 24).
     */
    public static VerifiedDemo verifyDraft(
            DraftDemo draft, String taskName, TaughtRoute.DoneSpec confirmedDone, DoneOracle oracle) {
        if (draft == null || draft.segments().isEmpty() || taskName == null || taskName.isBlank()) {
            return null;
        }
        TaughtRoute.DoneSpec done = confirmedDone != null ? confirmedDone : draft.proposedDone();
        if (oracle == null || !oracle.verify(done, draft.finalScreen(), draft.finalScreenSafeText())) {
            return null;
        }
        return new VerifiedDemo(taskName.trim(), draft.segments(), done);
    }

    private static List<TaughtRoute.AppSegment> splitByApp(List<TaughtRoute.TaughtStep> steps) {
        List<TaughtRoute.AppSegment> segs = new ArrayList<>();
        String currentPkg = null;
        List<TaughtRoute.TaughtStep> bucket = new ArrayList<>();
        for (TaughtRoute.TaughtStep s : steps) {
            if (currentPkg != null && !currentPkg.equals(s.pkg())) {
                segs.add(new TaughtRoute.AppSegment(currentPkg, bucket));
                bucket = new ArrayList<>();
            }
            currentPkg = s.pkg();
            bucket.add(s);
        }
        if (!bucket.isEmpty() && currentPkg != null) {
            segs.add(new TaughtRoute.AppSegment(currentPkg, bucket));
        }
        return segs;
    }

    private static boolean isImeWindow(String pkg, String role) {
        return (pkg != null && IME_PACKAGE_PATTERN.matcher(pkg).find())
                || (role != null && "input_method".equalsIgnoreCase(role));
    }

    private static boolean isEditableRole(String role) {
        return role != null && EDITABLE_ROLE_PATTERN.matcher(role.trim()).find();
    }

    private static boolean isCommitTarget(String label, String resourceId) {
        return (label != null && COMMIT_LEXICON.matcher(label).find())
                || (resourceId != null && COMMIT_LEXICON.matcher(resourceId.replace('_', ' ')).find());
    }

    private static String deriveSlotName(String resourceId, String role, int idx) {
        if (resourceId != null && !resourceId.isEmpty()) {
            int slash = resourceId.lastIndexOf('/');
            String tail = slash >= 0 ? resourceId.substring(slash + 1) : resourceId;
            String clean = tail.replaceAll("[^a-zA-Z0-9_]", "_").toLowerCase(Locale.ROOT);
            if (!clean.isEmpty()) {
                return clean + "_" + idx;
            }
        }
        String r = role == null || role.isEmpty() ? "field" : role.replaceAll("[^a-zA-Z0-9_]", "_").toLowerCase(Locale.ROOT);
        return r + "_" + idx;
    }

    private static String sanitizeLabel(String label) {
        if (label == null) {
            return "";
        }
        String clean = label.replaceAll("[\\r\\n\\p{Cntrl}]+", " ").trim();
        return clean.length() > 80 ? clean.substring(0, 80) : clean;
    }
}
