package com.vos.actuator.comms.resend;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Immutable approved resend job record ({@code docs/design/failed-text-resend.md} §2, ADR-0004).
 *
 * <p>Stored strictly in actuator CE private storage ({@link ResendStore}). Never written to audit
 * logs or sent to {@code com.vos.session} — audit entries carry {@link #bodySha256()} and
 * {@link #recipientTail()} only.
 */
public record ResendRecord(
        String resendId,
        SourceKind sourceKind,
        long providerRowId,
        String originalSendId,
        String recipientAddress,
        String contactLabel,
        String body,
        String bodySha256,
        long originalDateMs,
        long approvedAtMs,
        long expiresAtMs,
        boolean multipart) {

    public enum SourceKind {
        VOS_SEND_RECORD,
        SMS_PROVIDER_ROW
    }

    /** Single standard GSM-7 SMS segment threshold; messages longer than this flag multipart. */
    public static final int SINGLE_SMS_MAX_CHARS = 160;

    public ResendRecord {
        Objects.requireNonNull(resendId, "resendId");
        Objects.requireNonNull(sourceKind, "sourceKind");
        Objects.requireNonNull(recipientAddress, "recipientAddress");
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(bodySha256, "bodySha256");
        if (resendId.isBlank()) {
            throw new IllegalArgumentException("resendId must not be blank");
        }
        if (recipientAddress.isBlank()) {
            throw new IllegalArgumentException("recipientAddress must not be blank");
        }
        if (body.isEmpty()) {
            throw new IllegalArgumentException("body must not be empty");
        }
        if (!sha256Hex(body).equals(bodySha256)) {
            throw new IllegalArgumentException("bodySha256 does not match body");
        }
        if (sourceKind == SourceKind.SMS_PROVIDER_ROW && providerRowId < 0) {
            throw new IllegalArgumentException("SMS_PROVIDER_ROW requires providerRowId >= 0");
        }
        if (sourceKind == SourceKind.VOS_SEND_RECORD && (originalSendId == null || originalSendId.isBlank())) {
            throw new IllegalArgumentException("VOS_SEND_RECORD requires originalSendId");
        }
        if (expiresAtMs <= approvedAtMs) {
            throw new IllegalArgumentException("expiresAtMs must be after approvedAtMs");
        }
        contactLabel = contactLabel == null ? "" : contactLabel.trim();
        originalSendId = originalSendId == null ? "" : originalSendId.trim();
    }

    public static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Returns up to the last 4 digits of the recipient address for safe display/auditing. */
    public static String tailDigits(String address) {
        if (address == null) {
            return "";
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < address.length(); i++) {
            char c = address.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        if (digits.length() <= 4) {
            return digits.toString();
        }
        return digits.substring(digits.length() - 4);
    }

    public static boolean isMultipartBody(String body) {
        if (body == null) {
            return false;
        }
        if (body.length() > SINGLE_SMS_MAX_CHARS) {
            return true;
        }
        // Non-ASCII characters trigger UCS-2 (70-char segments).
        for (int i = 0; i < body.length(); i++) {
            if (body.charAt(i) > 0x7F && body.length() > 70) {
                return true;
            }
        }
        return false;
    }

    public String recipientTail() {
        return tailDigits(recipientAddress);
    }

    public String displayRecipient() {
        String tail = recipientTail();
        if (!contactLabel.isEmpty() && !tail.isEmpty()) {
            return contactLabel + ", ending " + tail;
        }
        if (!contactLabel.isEmpty()) {
            return contactLabel;
        }
        return tail.isEmpty() ? recipientAddress : "number ending " + tail;
    }

    public JSONObject toJson() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("resend_id", resendId);
            obj.put("source_kind", sourceKind.name());
            obj.put("provider_row_id", providerRowId);
            obj.put("original_send_id", originalSendId);
            obj.put("recipient_address", recipientAddress);
            obj.put("contact_label", contactLabel);
            obj.put("body", body);
            obj.put("body_sha256", bodySha256);
            obj.put("original_date_ms", originalDateMs);
            obj.put("approved_at_ms", approvedAtMs);
            obj.put("expires_at_ms", expiresAtMs);
            obj.put("multipart", multipart);
            return obj;
        } catch (JSONException e) {
            throw new IllegalStateException("Failed to serialize ResendRecord", e);
        }
    }

    public static ResendRecord fromJson(JSONObject obj) throws JSONException {
        return new ResendRecord(
                obj.getString("resend_id"),
                SourceKind.valueOf(obj.getString("source_kind")),
                obj.optLong("provider_row_id", -1L),
                obj.optString("original_send_id", ""),
                obj.getString("recipient_address"),
                obj.optString("contact_label", ""),
                obj.getString("body"),
                obj.getString("body_sha256"),
                obj.getLong("original_date_ms"),
                obj.getLong("approved_at_ms"),
                obj.getLong("expires_at_ms"),
                obj.optBoolean("multipart", false));
    }
}
