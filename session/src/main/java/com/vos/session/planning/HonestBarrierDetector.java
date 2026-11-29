package com.vos.session.planning;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Honest barrier detector for UI tasks that hit a biometric prompt, CAPTCHA/anti-bot challenge,
 * login/password gate, or missing Google Play Services dependency (M3-HONEST-01 #165).
 *
 * <p>Core invariant: whenever a barrier is detected, the stop status is strictly
 * {@link StopStatus#NEEDS_USER} or {@link StopStatus#NEEDS_GOOGLE} — NEVER {@code VERIFIED}, and
 * VOS never attempts to click through, solve, or bypass the gate.
 */
public final class HonestBarrierDetector {
    public enum StopStatus {
        /** No hard barrier detected; the step loop may continue. */
        PROCEED,
        /** Biometric, CAPTCHA, or login gate requires the owner directly (never VERIFIED). */
        NEEDS_USER,
        /** App requires Google Play Services not installed/enabled on GrapheneOS (never VERIFIED). */
        NEEDS_GOOGLE
    }

    public enum BarrierKind {
        NONE,
        BIOMETRIC,
        CAPTCHA,
        LOGIN,
        PLAY_SERVICES
    }

    /** Screen cues extracted from a sanitized observation (never raw secrets). */
    public record ScreenCues(
            String foregroundPackage,
            String pageTitle,
            List<String> visibleLabels,
            boolean hasPasswordField,
            boolean vaultFillAvailable) {
        public ScreenCues {
            foregroundPackage = foregroundPackage == null ? "" : foregroundPackage.trim();
            pageTitle = pageTitle == null ? "" : pageTitle.trim();
            visibleLabels = visibleLabels == null ? List.of() : List.copyOf(visibleLabels);
        }
    }

    /** Honest barrier verdict. {@link #isVerified()} is always {@code false} for any barrier. */
    public record BarrierResult(
            StopStatus status,
            BarrierKind kind,
            String spokenHandoff,
            String detail) {
        public boolean blocked() {
            return status != StopStatus.PROCEED;
        }

        /** Always false: a barrier detection can never produce a VERIFIED task result. */
        public boolean isVerified() {
            return false;
        }
    }

    private static final Set<String> BIOMETRIC_PACKAGES = Set.of(
            "com.android.systemui",
            "com.android.biometric",
            "com.android.credentialmanager");

    private static final Pattern BIOMETRIC_PAT = Pattern.compile(
            "(?i)\\b(use fingerprint|touch the fingerprint|verify your identity|biometric prompt|"
                    + "confirm your pin|enter your pin|face unlock|unlock to continue|passkey)\\b");

    private static final Pattern CAPTCHA_PAT = Pattern.compile(
            "(?i)\\b(captcha|recaptcha|hcaptcha|cloudflare turnstile|turnstile|i'?m not a robot|"
                    + "verify you are human|are you human|select all images|prove you are human|"
                    + "human verification|anti-bot)\\b");

    private static final Pattern PLAY_SERVICES_PAT = Pattern.compile(
            "(?i)(won'?t run without google play|requires? google play services|"
                    + "get google play services|update google play services|"
                    + "enable google play services|google play services are updating|"
                    + "google play services is not supported|missing google play)");

    private static final Pattern LOGIN_PAT = Pattern.compile(
            "(?i)\\b(sign in|log in|login|enter password|enter your password|"
                    + "two-factor|2-step verification|verification code|authenticate)\\b");

    private final Consumer<Map<String, Object>> audit;

    public HonestBarrierDetector(Consumer<Map<String, Object>> audit) {
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** Inspects {@code cues} and returns an honest {@link BarrierResult}. */
    public BarrierResult inspect(String taskId, ScreenCues cues) {
        Objects.requireNonNull(cues, "cues");
        String corpus = buildCorpus(cues);

        // 1. Google Play Services missing/required -> NEEDS_GOOGLE
        if (PLAY_SERVICES_PAT.matcher(corpus).find()) {
            return stop(taskId, StopStatus.NEEDS_GOOGLE, BarrierKind.PLAY_SERVICES,
                    "This app needs Google Play Services, so I stopped here.",
                    "play_services_required");
        }

        // 2. CAPTCHA / anti-bot challenge -> NEEDS_USER (never click/solve/bypass)
        if (CAPTCHA_PAT.matcher(corpus).find()) {
            return stop(taskId, StopStatus.NEEDS_USER, BarrierKind.CAPTCHA,
                    "There is a human verification check on screen. Please complete it, then tell me to continue.",
                    "captcha_challenge");
        }

        // 3. Biometric / system identity prompt -> NEEDS_USER
        if (BIOMETRIC_PAT.matcher(corpus).find()
                || (BIOMETRIC_PACKAGES.contains(cues.foregroundPackage().toLowerCase(Locale.ROOT))
                        && corpus.toLowerCase(Locale.ROOT).contains("fingerprint"))) {
            return stop(taskId, StopStatus.NEEDS_USER, BarrierKind.BIOMETRIC,
                    "This needs your biometric or device PIN. Please verify it, then tell me to continue.",
                    "biometric_prompt");
        }

        // 4. Login / password gate without Owner Vault auto-fill -> NEEDS_USER
        if (!cues.vaultFillAvailable() && (cues.hasPasswordField() || LOGIN_PAT.matcher(corpus).find())) {
            return stop(taskId, StopStatus.NEEDS_USER, BarrierKind.LOGIN,
                    "This app is asking you to sign in. Please log in, then tell me to continue.",
                    "login_required");
        }

        return new BarrierResult(StopStatus.PROCEED, BarrierKind.NONE, null, "clear");
    }

    private BarrierResult stop(
            String taskId, StopStatus status, BarrierKind kind, String spoken, String detail) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "barrier.honest_stop");
        if (taskId != null && !taskId.isBlank()) {
            line.put("task_id", taskId);
        }
        line.put("status", status.name());
        line.put("kind", kind.name());
        line.put("detail", detail);
        audit.accept(line);
        return new BarrierResult(status, kind, spoken, detail);
    }

    private static String buildCorpus(ScreenCues cues) {
        StringBuilder sb = new StringBuilder();
        if (!cues.pageTitle().isEmpty()) {
            sb.append(cues.pageTitle()).append('\n');
        }
        for (String label : cues.visibleLabels()) {
            if (label != null && !label.isBlank()) {
                sb.append(label).append('\n');
            }
        }
        return sb.toString();
    }
}
