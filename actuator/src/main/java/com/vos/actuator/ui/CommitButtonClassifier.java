package com.vos.actuator.ui;

import com.vos.actuator.vision.OcrEngine;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;

/**
 * Commit-button classifier for the trusted-path commit veto (§5.5 step 1, M3-UI-04 #161).
 *
 * <p>Order of evidence:
 * <ol>
 *   <li>Accessibility label ({@code text}, {@code contentDesc}, {@code resourceId}) matched against
 *       {@link UiSafetyGate#COMMIT_LEXICON} → {@code a11y_label}.
 *   <li>Finance/comms announce-every-commit buttons → {@code finance_or_comms_submit}.
 *   <li>Unlabeled / weakly labeled interactive nodes (icon, image, canvas buttons): local on-device
 *       OCR over the node's region through an optional {@link OcrRegionReader} → {@code ocr_commit}.
 * </ol>
 *
 * <p>OCR is strictly local (never a network call), never runs on secure / sensitive / blocked
 * surfaces, never throws, and its raw screen text is never written to the {@code ui.commit_ocr}
 * audit line.
 */
public final class CommitButtonClassifier {
    public static final String SOURCE_A11Y = "a11y_label";
    public static final String SOURCE_FINANCE_COMMS = "finance_or_comms_submit";
    public static final String SOURCE_OCR = "ocr_commit";

    /** Generic accessibility labels that carry no meaning (treated as unlabeled). */
    private static final Set<String> WEAK_LABELS = Set.of(
            "icon", "image", "img", "button", "btn", "imageview", "imagebutton", "view", "null",
            "unlabeled", "unlabelled", "graphic", "canvas");

    /** Result of classifying one tap target. */
    public record Classification(boolean isCommit, String source, String matchedWord) {
        public static final Classification NONE = new Classification(false, "none", "");
    }

    /**
     * Reads the text rendered inside {@code target}'s on-screen region using local on-device OCR.
     * Returns null or blank when nothing was recognized. Must never use a network service.
     */
    @FunctionalInterface
    public interface OcrRegionReader {
        String readRegionText(ScreenSnapshot snap, UiNode target);
    }

    private final Set<String> financeAndCommsPackages;
    private final OcrRegionReader ocrReader;
    private final Consumer<Map<String, Object>> audit;

    public CommitButtonClassifier(Set<String> financeAndCommsPackages) {
        this(financeAndCommsPackages, null, null);
    }

    public CommitButtonClassifier(Set<String> financeAndCommsPackages, OcrRegionReader ocrReader,
            Consumer<Map<String, Object>> audit) {
        this.financeAndCommsPackages = financeAndCommsPackages == null
                ? Set.of() : Collections.unmodifiableSet(financeAndCommsPackages);
        this.ocrReader = ocrReader;
        this.audit = audit;
    }

    /**
     * Adapts the full-screen {@link OcrEngine} to an {@link OcrRegionReader}: runs on-device OCR and
     * keeps only boxes whose center falls inside the target's bounds. Never invokes the engine when
     * the snapshot carries any secure window, secure mask, or the target is on a secure window.
     */
    public static OcrRegionReader fromOcrEngine(OcrEngine engine) {
        if (engine == null) {
            return null;
        }
        return (snap, target) -> {
            if (snap == null || target == null || target.bounds == null || target.bounds.isEmpty()
                    || hasSecureSurface(snap) || target.secureWindow) {
                return null;
            }
            OcrEngine.OcrResult result = engine.recognize(snap);
            if (result == null) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (OcrEngine.OcrBox box : result.boxes()) {
                if (box != null && target.bounds.contains(box.bounds().centerX(), box.bounds().centerY())) {
                    if (sb.length() > 0) {
                        sb.append(' ');
                    }
                    sb.append(box.text());
                }
            }
            return sb.toString();
        };
    }

    public boolean hasOcr() {
        return ocrReader != null;
    }

    /** Classifies {@code target} (in {@code targetPkg}) as a commit button or not. Never throws. */
    public Classification classify(ScreenSnapshot snap, UiNode target, String targetPkg) {
        if (target == null) {
            return Classification.NONE;
        }
        Classification labeled = classifyLabel(target, targetPkg, financeAndCommsPackages);
        if (labeled.isCommit()) {
            return labeled;
        }
        if (ocrReader == null || snap == null || !isWeaklyLabeled(target)
                || !ocrAllowed(snap, target, targetPkg)) {
            return Classification.NONE;
        }
        String status;
        Classification out = Classification.NONE;
        try {
            String ocrText = ocrReader.readRegionText(snap, target);
            if (ocrText == null || ocrText.isBlank()) {
                status = "empty";
            } else {
                status = "ok";
                String ocrWord = matchLexicon(ocrText);
                if (ocrWord != null) {
                    out = new Classification(true, SOURCE_OCR, ocrWord);
                }
            }
        } catch (RuntimeException e) {
            status = "error";
        }
        emitAudit(out, status, targetPkg, target);
        return out;
    }

    /**
     * Label-only rule (no OCR): commit lexicon over {@code text}/{@code contentDesc}/{@code resourceId},
     * then finance/comms announce-every-commit buttons.
     */
    static Classification classifyLabel(UiNode target, String targetPkg, Set<String> financeAndComms) {
        String word = matchLexicon(target.text + " " + target.contentDesc + " " + target.resourceId);
        if (word != null) {
            return new Classification(true, SOURCE_A11Y, word);
        }
        if (targetPkg != null && financeAndComms.contains(targetPkg)
                && ("button".equalsIgnoreCase(target.role)
                || target.resourceId.toLowerCase(Locale.ROOT).contains("submit"))) {
            return new Classification(true, SOURCE_FINANCE_COMMS, "");
        }
        return Classification.NONE;
    }

    /** No label, or only a generic placeholder label ("icon", "image", single glyph). */
    static boolean isWeaklyLabeled(UiNode n) {
        if (!n.isInteractive()) {
            return false;
        }
        String label = n.label().toLowerCase(Locale.ROOT).trim();
        if (label.isEmpty() || label.codePointCount(0, label.length()) <= 1) {
            return true;
        }
        return WEAK_LABELS.contains(label);
    }

    private static boolean ocrAllowed(ScreenSnapshot snap, UiNode target, String targetPkg) {
        if (target.secureWindow || target.password || target.secretAutofillHint || target.otpHint) {
            return false;
        }
        if (targetPkg == null || targetPkg.isBlank()
                || UiSafetyGate.BLOCKED_PACKAGES.contains(targetPkg)
                || UiSafetyGate.DEFAULT_SENSITIVE_PACKAGES.contains(targetPkg)) {
            return false;
        }
        return !hasSecureSurface(snap);
    }

    /** OcrEngine contract: never invoked on screens that show any secure window. */
    private static boolean hasSecureSurface(ScreenSnapshot snap) {
        for (ScreenSnapshot.WindowInfo w : snap.windows) {
            if (w != null && (w.secure || (w.pkg != null
                    && (UiSafetyGate.DEFAULT_SENSITIVE_PACKAGES.contains(w.pkg)
                    || UiSafetyGate.BLOCKED_PACKAGES.contains(w.pkg))))) {
                return true;
            }
        }
        for (ScreenSnapshot.MaskRect m : snap.masks) {
            if (m != null && "secure".equals(m.kind)) {
                return true;
            }
        }
        return false;
    }

    private static String matchLexicon(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        Matcher m = UiSafetyGate.COMMIT_LEXICON.matcher(s);
        return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : null;
    }

    private void emitAudit(Classification c, String status, String pkg, UiNode target) {
        if (audit == null) {
            return;
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "ui.commit_ocr");
        line.put("source", c.isCommit() ? c.source() : "ocr_none");
        line.put("is_commit", c.isCommit());
        line.put("pkg", pkg == null ? "" : pkg);
        line.put("role", target.role);
        line.put("ocr_status", status);
        line.put("matched_word", c.matchedWord()); // closed lexicon word only, never raw OCR text
        line.put("network_calls", 0);
        try {
            audit.accept(Collections.unmodifiableMap(line));
        } catch (RuntimeException ignored) {
            // Auditing must never turn a commit veto into an allow; the gate's own audit-writable
            // check owns fail-closed behavior.
        }
    }
}
