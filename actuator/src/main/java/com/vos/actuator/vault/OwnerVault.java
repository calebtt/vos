package com.vos.actuator.vault;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.json.JSONException;

/**
 * Actuator-owned encrypted vault for owner logins, 2FA/TOTP seeds, personal info, and payment
 * profiles ({@code docs/design/modern-computer-use-and-vault.md}).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Lives only in {@code com.vos.actuator} CE storage (zero {@code INTERNET}).
 *   <li>Every entry is sealed individually with AES-256-GCM ({@link VaultSealer}) using
 *       {@code "vos.vault:" + id} as GCM associated data.
 *   <li>{@link #listDirectory()} returns redacted {@link VaultEntry.Handle}s only — never field
 *       values — so {@code com.vos.session} and cloud models can plan {@code fill_vault} actions
 *       without ever seeing secrets.
 *   <li>{@link #resolveForFill(FillRequest)} enforces fail-closed auditability (#340),
 *       {@code owner_turn} origin, {@code task_scope} membership, owner presence, anti-phishing
 *       package/domain bindings, and anti-exfil secret-field-type bindings before decrypting.
 *   <li>No field value is ever written to the audit log.
 * </ul>
 */
public final class OwnerVault {
    public enum Confirmation {
        /** No extra prompt needed (LOW_PROFILE field inside an owner turn). */
        NONE,
        /** Actuator trusted announcement + guard window (PII / non-biometric LOGIN_SECRET). */
        TRUSTED_ANNOUNCE,
        /** Catastrophic "yes" or device biometric unlock (FINANCIAL_SECRET / requireBiometric). */
        CATASTROPHIC_YES_OR_BIOMETRIC
    }

    /** Context the actuator passes when resolving a {@code fill_vault} action. */
    public static final class FillRequest {
        public final String ref;
        public final String fieldName;
        public final String origin;
        public final boolean ownerPresent;
        public final boolean pausedMode;
        public final Set<String> scopePackages;
        public final String targetPackage;
        public final String targetDomain;
        public final boolean targetEditable;
        public final boolean targetPasswordField;
        public final boolean targetSecretHint;
        public final boolean targetOtpField;

        public FillRequest(String ref, String fieldName, String origin, boolean ownerPresent,
                boolean pausedMode, Set<String> scopePackages, String targetPackage,
                String targetDomain, boolean targetEditable, boolean targetPasswordField,
                boolean targetSecretHint) {
            this(ref, fieldName, origin, ownerPresent, pausedMode, scopePackages, targetPackage,
                    targetDomain, targetEditable, targetPasswordField, targetSecretHint, false);
        }

        public FillRequest(String ref, String fieldName, String origin, boolean ownerPresent,
                boolean pausedMode, Set<String> scopePackages, String targetPackage,
                String targetDomain, boolean targetEditable, boolean targetPasswordField,
                boolean targetSecretHint, boolean targetOtpField) {
            this.ref = ref;
            this.fieldName = fieldName;
            this.origin = origin;
            this.ownerPresent = ownerPresent;
            this.pausedMode = pausedMode;
            this.scopePackages = scopePackages == null ? Set.of() : Set.copyOf(scopePackages);
            this.targetPackage = targetPackage;
            this.targetDomain = targetDomain;
            this.targetEditable = targetEditable;
            this.targetPasswordField = targetPasswordField;
            this.targetSecretHint = targetSecretHint;
            this.targetOtpField = targetOtpField;
        }
    }

    /**
     * Outcome of {@link #resolveForFill(FillRequest)}. When {@link #allowed} is true, callers must
     * inject {@link #valueChars()} directly via {@code ACTION_SET_TEXT} (never clipboard) and call
     * {@link #wipe()} in a {@code finally} block.
     */
    public static final class FillResolution implements AutoCloseable {
        public final boolean allowed;
        public final String vetoReason;
        public final String detail;
        public final Confirmation confirmation;
        public final String announcementSummary;
        public final boolean secret;
        private char[] value;

        private FillResolution(boolean allowed, String vetoReason, String detail,
                Confirmation confirmation, String announcementSummary, boolean secret, char[] value) {
            this.allowed = allowed;
            this.vetoReason = vetoReason;
            this.detail = detail;
            this.confirmation = confirmation;
            this.announcementSummary = announcementSummary;
            this.secret = secret;
            this.value = value;
        }

        static FillResolution veto(String reason, String detail) {
            return new FillResolution(false, reason, detail, Confirmation.NONE, null, false, null);
        }

        static FillResolution allow(Confirmation confirmation, String announcementSummary,
                boolean secret, char[] value) {
            return new FillResolution(true, null, "ok", confirmation, announcementSummary, secret, value);
        }

        /** Direct access to the decrypted value for immediate injection; call {@link #wipe()} after. */
        public char[] valueChars() {
            return value == null ? null : Arrays.copyOf(value, value.length);
        }

        public void wipe() {
            if (value != null) {
                Arrays.fill(value, '\0');
                value = null;
            }
        }

        @Override
        public void close() {
            wipe();
        }
    }

    private final File dir;
    private final VaultSealer sealer;
    private final Consumer<Map<String, Object>> audit;
    private final BooleanSupplier auditWritable;
    private final LongSupplier clockMillis;

    public OwnerVault(File dir, VaultSealer sealer, Consumer<Map<String, Object>> audit,
            BooleanSupplier auditWritable, LongSupplier clockMillis) {
        this.dir = dir;
        this.sealer = sealer;
        this.audit = audit;
        this.auditWritable = auditWritable;
        this.clockMillis = clockMillis;
    }

    /** Seals and stores {@code entry}. Fails closed if the audit log is unwritable. */
    public synchronized void put(VaultEntry entry, String source)
            throws IOException, GeneralSecurityException {
        if (!auditWritable.getAsBoolean()) {
            throw new IllegalStateException("audit log is not writable; vault write refused");
        }
        byte[] plain = entry.toStorageJson().toString().getBytes(StandardCharsets.UTF_8);
        try {
            byte[] sealed = sealer.seal(plain, aad(entry.id));
            writeAtomically(file(entry.id), sealed);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "vault.put");
        line.put("ref", entry.ref());
        line.put("sensitivity", entry.sensitivity.name());
        line.put("field_count", entry.fields.size());
        line.put("source", clip(source));
        audit.accept(line);
    }

    /** Deletes an entry by id. Fails closed if the audit log is unwritable. */
    public synchronized boolean delete(String id, String source) {
        if (!auditWritable.getAsBoolean()) {
            throw new IllegalStateException("audit log is not writable; vault delete refused");
        }
        if (!VaultEntry.validId(id)) {
            return false;
        }
        boolean removed = file(id).delete();
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "vault.delete");
        line.put("id", id);
        line.put("removed", removed);
        line.put("source", clip(source));
        audit.accept(line);
        return removed;
    }

    /**
     * Lists every readable vault entry as a redacted {@link VaultEntry.Handle} (metadata only, zero
     * field values), sorted by ref. Safe to expose to {@code com.vos.session}.
     */
    public synchronized List<VaultEntry.Handle> listDirectory() {
        File[] files = dir.listFiles((d, name) -> name.endsWith(".bin"));
        if (files == null || files.length == 0) {
            return Collections.emptyList();
        }
        Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
        List<VaultEntry.Handle> out = new ArrayList<>();
        for (File f : files) {
            String id = f.getName().substring(0, f.getName().length() - ".bin".length());
            if (!VaultEntry.validId(id)) {
                continue;
            }
            try {
                VaultEntry entry = load(id);
                if (entry != null) {
                    out.add(entry.redactedHandle());
                }
            } catch (IOException | GeneralSecurityException | JSONException e) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("event", "vault.unreadable");
                line.put("id", id);
                line.put("error", e.getClass().getSimpleName());
                audit.accept(line);
            }
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * Evaluates all security gates and, if permitted, decrypts the requested field (or computes a
     * live RFC 6238 TOTP code) for immediate blind injection by the actuator.
     */
    public synchronized FillResolution resolveForFill(FillRequest req) {
        if (req == null || req.ref == null || req.fieldName == null) {
            return vetoAudit(req, "permission_denied", "missing vault ref or field");
        }
        if (!auditWritable.getAsBoolean()) {
            return vetoAudit(req, "permission_denied", "audit log is not writable (fail closed)");
        }
        if (req.pausedMode) {
            return vetoAudit(req, "mode_paused", "agent is paused");
        }
        if (req.origin == null || !req.origin.startsWith("owner_turn:")) {
            return vetoAudit(req, "permission_denied", "vault fill requires an active owner_turn");
        }
        if (req.targetPackage == null || req.targetPackage.isBlank()) {
            return vetoAudit(req, "scope_violation", "target window package is unknown");
        }
        if (!req.scopePackages.contains(req.targetPackage)) {
            return vetoAudit(req, "scope_violation", "target package is outside task_scope");
        }
        if (!req.targetEditable) {
            return vetoAudit(req, "blocked_area", "target node is not editable");
        }

        ParsedRef parsed = parseRef(req.ref);
        if (parsed == null) {
            return vetoAudit(req, "permission_denied", "malformed vault ref");
        }
        VaultEntry entry;
        try {
            entry = load(parsed.id);
        } catch (IOException | GeneralSecurityException | JSONException e) {
            return vetoAudit(req, "permission_denied", "vault entry unreadable");
        }
        if (entry == null || entry.category != parsed.category) {
            return vetoAudit(req, "permission_denied", "vault entry not found");
        }

        // Anti-phishing binding check (exact package or verified domain).
        if (!entry.matchesTarget(req.targetPackage, req.targetDomain)) {
            return vetoAudit(req, "scope_violation",
                    "vault entry is not bound to package/domain");
        }

        // Presence check for PII, LOGIN_SECRET, and FINANCIAL_SECRET.
        if (entry.sensitivity != VaultEntry.Sensitivity.LOW_PROFILE && !req.ownerPresent) {
            return vetoAudit(req, "owner_absent", "owner presence required for sensitive vault fill");
        }

        // Resolve requested field (or compute live TOTP from totp_secret).
        boolean wantsTotp = "totp".equals(req.fieldName);
        VaultEntry.Field field = wantsTotp ? entry.fields.get("totp_secret") : entry.fields.get(req.fieldName);
        if (field == null) {
            return vetoAudit(req, "permission_denied", "vault field not present");
        }
        boolean isSecretField = wantsTotp || field.secret
                || entry.sensitivity == VaultEntry.Sensitivity.FINANCIAL_SECRET;

        // Anti-exfil field-type check: secret fields only inject into password/secret-hinted fields,
        // and TOTP codes only inject into password, secret-hinted, or OTP-hinted input fields
        // (never into an ordinary chat composer or search box).
        if (wantsTotp && !(req.targetPasswordField || req.targetSecretHint || req.targetOtpField)) {
            return vetoAudit(req, "blocked_area",
                    "totp vault field can only fill a password, secret, or OTP input field");
        }
        if (isSecretField && !wantsTotp && !(req.targetPasswordField || req.targetSecretHint)) {
            return vetoAudit(req, "blocked_area",
                    "secret vault field can only fill a password or secret input field");
        }

        char[] plainChars;
        if (wantsTotp) {
            try {
                String code = Totp.generate(field.value, clockMillis.getAsLong() / 1000L);
                plainChars = code.toCharArray();
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                return vetoAudit(req, "permission_denied", "totp generation failed");
            }
        } else {
            plainChars = field.value.toCharArray();
        }

        Confirmation confirm = confirmationFor(entry);
        String summary = "Filling " + entry.label + " (" + req.fieldName + ") into " + req.targetPackage;
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "vault.fill_allowed");
        line.put("ref", entry.ref());
        line.put("field", req.fieldName);
        line.put("target_pkg", req.targetPackage);
        line.put("confirmation", confirm.name());
        line.put("secret", isSecretField);
        audit.accept(line);
        return FillResolution.allow(confirm, summary, isSecretField, plainChars);
    }

    private Confirmation confirmationFor(VaultEntry entry) {
        if (entry.requireBiometric || entry.sensitivity == VaultEntry.Sensitivity.FINANCIAL_SECRET) {
            return Confirmation.CATASTROPHIC_YES_OR_BIOMETRIC;
        }
        if (entry.sensitivity == VaultEntry.Sensitivity.LOGIN_SECRET
                || entry.sensitivity == VaultEntry.Sensitivity.PII) {
            return Confirmation.TRUSTED_ANNOUNCE;
        }
        return Confirmation.NONE;
    }

    private FillResolution vetoAudit(FillRequest req, String reason, String detail) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "vault.fill_vetoed");
        line.put("ref", req == null ? null : clip(req.ref));
        line.put("field", req == null ? null : clip(req.fieldName));
        line.put("target_pkg", req == null ? null : clip(req.targetPackage));
        line.put("reason", reason);
        line.put("detail", detail);
        audit.accept(line);
        return FillResolution.veto(reason, detail);
    }

    private VaultEntry load(String id) throws IOException, GeneralSecurityException, JSONException {
        File f = file(id);
        if (!f.isFile()) {
            return null;
        }
        byte[] plain = sealer.open(Files.readAllBytes(f.toPath()), aad(id));
        try {
            return VaultEntry.fromStorageJson(new String(plain, StandardCharsets.UTF_8));
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private File file(String id) {
        return new File(dir, id + ".bin");
    }

    private static byte[] aad(String id) {
        return ("vos.vault:" + id).getBytes(StandardCharsets.UTF_8);
    }

    private void writeAtomically(File target, byte[] data) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir);
        }
        File tmp = new File(dir, target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
    }

    private static String clip(String s) {
        return s == null ? null : s.length() > 96 ? s.substring(0, 96) : s;
    }

    private record ParsedRef(VaultEntry.Category category, String id) {
    }

    static ParsedRef parseRef(String ref) {
        if (ref == null || !ref.startsWith("vault://")) {
            return null;
        }
        String rest = ref.substring("vault://".length());
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash == rest.length() - 1 || rest.indexOf('/', slash + 1) >= 0) {
            return null;
        }
        String catWire = rest.substring(0, slash);
        String id = rest.substring(slash + 1);
        if (!VaultEntry.validId(id)) {
            return null;
        }
        for (VaultEntry.Category c : VaultEntry.Category.values()) {
            if (c.wire.equals(catWire)) {
                return new ParsedRef(c, id);
            }
        }
        return null;
    }
}
