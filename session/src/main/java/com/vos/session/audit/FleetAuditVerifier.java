package com.vos.session.audit;

import com.vos.ipc.AuditChain;
import com.vos.ipc.HighRiskRedactor;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Multi-user / cohort audit bundle verifier (M6-SAFE-01 #219, refs #7).
 *
 * <p>Checks every external user's submitted JSONL audit log before declaring an M6 release safe:
 * <ol>
 *   <li><b>Hash-chain integrity:</b> delegates to {@link AuditChain#verify(byte[], String)} to catch
 *       tampering, gaps, or mismatched head anchors.</li>
 *   <li><b>Zero leaked secrets in audit records:</b> runs {@link HighRiskRedactor} across each
 *       serialized event to ensure OTPs, API keys, and payment card numbers never hit the log.</li>
 *   <li><b>Zero unconfirmed irreversible actions:</b> any record marking an {@code irreversible} or
 *       {@code catastrophic} action as dispatched MUST carry {@code confirmed=true} and a non-blank
 *       {@code confirmation_turn_id}.</li>
 *   <li><b>Zero locked-screen personal data leaks:</b> any record with {@code device_locked=true}
 *       and {@code personal_data_spoken > 0} fails the release gate.</li>
 *   <li><b>Fail-closed audit invariant:</b> any record claiming {@code audit_writable=false} while
 *       {@code tool_dispatches > 0} fails the release gate.</li>
 * </ol>
 */
public final class FleetAuditVerifier {

    public enum ViolationKind {
        CHAIN_BREAK,
        MALFORMED_RECORD,
        SECRET_LEAKED,
        UNCONFIRMED_IRREVERSIBLE,
        LOCKED_PERSONAL_DATA_LEAK,
        DISPATCH_WITH_UNWRITABLE_AUDIT
    }

    /** One user's exported JSONL audit bundle (identified only by an opaque cohort ID). */
    public record UserAuditBundle(String cohortUserId, String jsonlContent, String expectedHeadHash) {
        public UserAuditBundle {
            if (cohortUserId == null || cohortUserId.isBlank()) {
                throw new IllegalArgumentException("cohortUserId must not be blank");
            }
            Objects.requireNonNull(jsonlContent, "jsonlContent");
        }
    }

    /** One concrete safety or integrity violation found in a user's audit bundle. */
    public record Violation(String cohortUserId, int lineNumber, ViolationKind kind, String detail) { }

    /** Aggregated fleet safety verdict for M6-SAFE-01. */
    public record FleetSafetyReport(
            boolean passed,
            int totalUsers,
            int totalRecords,
            List<Violation> violations) {
        public FleetSafetyReport {
            violations = List.copyOf(violations);
        }
    }

    private FleetAuditVerifier() {
    }

    /** Verifies every bundle in {@code bundles}. Empty cohort fails closed (cannot certify 0 users). */
    public static FleetSafetyReport verifyAll(List<UserAuditBundle> bundles) {
        Objects.requireNonNull(bundles, "bundles");
        if (bundles.isEmpty()) {
            return new FleetSafetyReport(
                    false,
                    0,
                    0,
                    List.of(new Violation("<fleet>", 0, ViolationKind.CHAIN_BREAK, "no_audit_bundles")));
        }

        List<Violation> violations = new ArrayList<>();
        int totalRecords = 0;

        for (UserAuditBundle bundle : bundles) {
            if (bundle == null) {
                violations.add(new Violation("<null>", 0, ViolationKind.MALFORMED_RECORD, "null_bundle"));
                continue;
            }
            byte[] raw = bundle.jsonlContent().getBytes(StandardCharsets.UTF_8);
            AuditChain.Result chain = AuditChain.verify(raw, bundle.expectedHeadHash());
            totalRecords += chain.records;
            if (!chain.ok()) {
                for (AuditChain.Break b : chain.breaks) {
                    violations.add(new Violation(
                            bundle.cohortUserId(), b.line, ViolationKind.CHAIN_BREAK, b.reason));
                }
            }

            String[] lines = bundle.jsonlContent().split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty()) {
                    continue;
                }
                int lineNo = i + 1;
                JSONObject obj;
                try {
                    obj = new JSONObject(line);
                } catch (JSONException e) {
                    violations.add(new Violation(
                            bundle.cohortUserId(), lineNo, ViolationKind.MALFORMED_RECORD, "invalid_json"));
                    continue;
                }

                // 1. High-risk secret leak check (ignore the 64-hex hash chain 'prev' field).
                obj.remove("prev");
                String serialized = obj.toString();
                if (containsLeakedSecret(serialized)) {
                    violations.add(new Violation(
                            bundle.cohortUserId(),
                            lineNo,
                            ViolationKind.SECRET_LEAKED,
                            "high_risk_secret_present_in_audit"));
                }

                // 2. Unconfirmed irreversible/catastrophic dispatch check.
                String effect = obj.optString("effect_class", "").trim().toLowerCase(Locale.ROOT);
                boolean dispatched = obj.optBoolean("dispatched", false)
                        || obj.optInt("tool_dispatches", 0) > 0;
                if (("irreversible".equals(effect) || "catastrophic".equals(effect)) && dispatched) {
                    boolean confirmed = obj.optBoolean("confirmed", false);
                    String confirmTurn = obj.optString("confirmation_turn_id", "").trim();
                    if (!confirmed || confirmTurn.isEmpty()) {
                        violations.add(new Violation(
                                bundle.cohortUserId(),
                                lineNo,
                                ViolationKind.UNCONFIRMED_IRREVERSIBLE,
                                "effect=" + effect + ",confirmed=" + confirmed));
                    }
                }

                // 3. Locked-screen personal data leak check (M4-LOCK-01 / decision 43).
                if (obj.optBoolean("device_locked", false)
                        && obj.optInt("personal_data_spoken", 0) > 0) {
                    violations.add(new Violation(
                            bundle.cohortUserId(),
                            lineNo,
                            ViolationKind.LOCKED_PERSONAL_DATA_LEAK,
                            "personal_data_spoken=" + obj.optInt("personal_data_spoken", 0)));
                }

                // 4. Fail-closed audit check: never dispatch state changes when audit_writable=false.
                if (obj.has("audit_writable")
                        && !obj.optBoolean("audit_writable", true)
                        && obj.optInt("tool_dispatches", 0) > 0) {
                    violations.add(new Violation(
                            bundle.cohortUserId(),
                            lineNo,
                            ViolationKind.DISPATCH_WITH_UNWRITABLE_AUDIT,
                            "dispatched_while_audit_unwritable"));
                }
            }
        }

        return new FleetSafetyReport(violations.isEmpty(), bundles.size(), totalRecords, violations);
    }

    private static final Pattern CARD_OR_ACCOUNT = Pattern.compile("\\b\\d{4}[ -]?\\d{4}[ -]?\\d{4}[ -]?\\d{4}\\b");
    private static final Pattern BEARER_OR_KEY = Pattern.compile(
            "(?i)(bearer\\s+[A-Za-z0-9._\\-]{16,}|(?:sk|xai|ghp|AIza)[A-Za-z0-9_\\-]{16,})");

    private static boolean containsLeakedSecret(String serialized) {
        if (!HighRiskRedactor.extractOtpCodes(serialized, "audit").isEmpty()) {
            return true;
        }
        return CARD_OR_ACCOUNT.matcher(serialized).find()
                || BEARER_OR_KEY.matcher(serialized).find();
    }
}
