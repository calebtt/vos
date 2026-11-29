package com.vos.actuator.vault;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One record inside {@link OwnerVault}: a login, personal profile, payment instrument, identity
 * document, or private note. Lives only in {@code com.vos.actuator} CE storage.
 *
 * <p>The session never receives a {@link VaultEntry}; it receives only {@link Handle}, which carries
 * the opaque {@code vault://<category>/<id>} reference, human label, bindings, and field names —
 * never any field value.
 */
public final class VaultEntry {
    public enum Category {
        LOGIN("login"),
        PROFILE("profile"),
        PAYMENT("payment"),
        IDENTITY("identity"),
        NOTE("note");

        public final String wire;

        Category(String wire) {
            this.wire = wire;
        }
    }

    public enum Sensitivity {
        /** Low-risk profile fields (first name, city, loyalty id). */
        LOW_PROFILE,
        /** Personal info (street address, phone, email, DOB). */
        PII,
        /** App/web login credentials and TOTP seeds. */
        LOGIN_SECRET,
        /** Payment cards, bank details, SSN/government IDs. */
        FINANCIAL_SECRET
    }

    /** Field names treated as secret regardless of caller flag (defense in depth). */
    public static final Set<String> ALWAYS_SECRET_FIELDS = Set.of(
            "password", "passcode", "pin", "totp_secret", "totp", "cvv", "cvc",
            "card_number", "ssn", "routing_number", "account_number", "recovery_code", "secret");

    private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9_-]{0,47}");
    private static final Pattern FIELD_PATTERN = Pattern.compile("[a-z0-9_]{1,32}");
    private static final Pattern PKG_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+");

    public static final class Field {
        public final String name;
        public final String value;
        public final boolean secret;

        public Field(String name, String value, boolean secret) {
            if (name == null || !FIELD_PATTERN.matcher(name).matches()) {
                throw new IllegalArgumentException("bad vault field name");
            }
            if (value == null || value.isEmpty() || value.length() > 4096) {
                throw new IllegalArgumentException("bad vault field value for " + name);
            }
            this.name = name;
            this.value = value;
            this.secret = secret || ALWAYS_SECRET_FIELDS.contains(name);
        }
    }

    /**
     * Redacted metadata view safe to send over Binder to {@code com.vos.session}. Contains zero
     * field values.
     */
    public static final class Handle {
        public final String ref;
        public final String id;
        public final Category category;
        public final String label;
        public final Sensitivity sensitivity;
        public final Set<String> boundPackages;
        public final Set<String> boundDomains;
        public final List<String> fieldNames;
        public final boolean requireBiometric;

        Handle(String ref, String id, Category category, String label, Sensitivity sensitivity,
                Set<String> boundPackages, Set<String> boundDomains, List<String> fieldNames,
                boolean requireBiometric) {
            this.ref = ref;
            this.id = id;
            this.category = category;
            this.label = label;
            this.sensitivity = sensitivity;
            this.boundPackages = Collections.unmodifiableSet(new LinkedHashSet<>(boundPackages));
            this.boundDomains = Collections.unmodifiableSet(new LinkedHashSet<>(boundDomains));
            this.fieldNames = Collections.unmodifiableList(new ArrayList<>(fieldNames));
            this.requireBiometric = requireBiometric;
        }

        public JSONObject toJson() {
            try {
                JSONObject o = new JSONObject();
                o.put("ref", ref);
                o.put("category", category.name());
                o.put("label", label);
                o.put("sensitivity", sensitivity.name());
                o.put("bound_packages", new JSONArray(boundPackages));
                o.put("bound_domains", new JSONArray(boundDomains));
                o.put("fields", new JSONArray(fieldNames));
                o.put("require_biometric", requireBiometric);
                return o;
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public final String id;
    public final Category category;
    public final String label;
    public final Sensitivity sensitivity;
    public final Set<String> boundPackages;
    public final Set<String> boundDomains;
    public final Map<String, Field> fields;
    public final boolean requireBiometric;
    public final long updatedAtMs;

    private VaultEntry(Builder b) {
        if (b.id == null || !ID_PATTERN.matcher(b.id).matches()) {
            throw new IllegalArgumentException("bad vault entry id");
        }
        if (b.category == null || b.sensitivity == null) {
            throw new IllegalArgumentException("category and sensitivity are required");
        }
        if (b.label == null || b.label.isBlank() || b.label.length() > 80) {
            throw new IllegalArgumentException("label must be 1..80 chars");
        }
        if (b.fields.isEmpty()) {
            throw new IllegalArgumentException("vault entry must have at least one field");
        }
        if (b.category == Category.LOGIN && b.boundPackages.isEmpty() && b.boundDomains.isEmpty()) {
            throw new IllegalArgumentException("LOGIN entry must bind at least one package or domain");
        }
        this.id = b.id;
        this.category = b.category;
        this.label = b.label.trim();
        this.sensitivity = b.sensitivity;
        this.boundPackages = Collections.unmodifiableSet(new LinkedHashSet<>(b.boundPackages));
        this.boundDomains = Collections.unmodifiableSet(new LinkedHashSet<>(b.boundDomains));
        this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(b.fields));
        this.requireBiometric = b.requireBiometric || b.sensitivity == Sensitivity.FINANCIAL_SECRET;
        this.updatedAtMs = b.updatedAtMs;
    }

    public static boolean validId(String id) {
        return id != null && ID_PATTERN.matcher(id).matches();
    }

    public String ref() {
        return "vault://" + category.wire + "/" + id;
    }

    /** Returns the redacted metadata handle safe to expose to {@code com.vos.session}. */
    public Handle redactedHandle() {
        List<String> names = new ArrayList<>();
        for (String name : fields.keySet()) {
            if ("totp_secret".equals(name)) {
                names.add("totp"); // session asks for "totp", never sees the seed name or value
            } else {
                names.add(name);
            }
        }
        return new Handle(ref(), id, category, label, sensitivity, boundPackages, boundDomains,
                names, requireBiometric);
    }

    public boolean hasBinding() {
        return !boundPackages.isEmpty() || !boundDomains.isEmpty();
    }

    /**
     * Checks whether {@code targetPackage} or {@code targetDomain} satisfies this entry's
     * anti-phishing bindings. Unbound non-LOGIN entries (such as a home address profile) match any
     * in-scope app; bound entries require an exact package match or strict domain/subdomain match.
     */
    public boolean matchesTarget(String targetPackage, String targetDomain) {
        if (!hasBinding()) {
            return category != Category.LOGIN;
        }
        if (targetPackage != null && boundPackages.contains(targetPackage)) {
            return true;
        }
        if (targetDomain != null && !targetDomain.isBlank()) {
            String norm = normalizeDomain(targetDomain);
            if (norm != null) {
                for (String bound : boundDomains) {
                    if (norm.equals(bound) || norm.endsWith("." + bound)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Normalizes a bare hostname (no scheme, path, port, or userinfo). Returns null if invalid. */
    public static String normalizeDomain(String host) {
        if (host == null) {
            return null;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.isEmpty() || h.length() > 253 || !h.contains(".")
                || h.contains("/") || h.contains(":") || h.contains("@") || h.contains("..")) {
            return null;
        }
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-';
            if (!ok) {
                return null;
            }
        }
        return h;
    }

    JSONObject toStorageJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("v", 1);
            o.put("id", id);
            o.put("category", category.name());
            o.put("label", label);
            o.put("sensitivity", sensitivity.name());
            o.put("bound_packages", new JSONArray(boundPackages));
            o.put("bound_domains", new JSONArray(boundDomains));
            o.put("require_biometric", requireBiometric);
            o.put("updated_at_ms", updatedAtMs);
            JSONArray fa = new JSONArray();
            for (Field f : fields.values()) {
                fa.put(new JSONObject()
                        .put("name", f.name)
                        .put("value", f.value)
                        .put("secret", f.secret));
            }
            o.put("fields", fa);
            return o;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    static VaultEntry fromStorageJson(String json) throws JSONException {
        JSONObject o = new JSONObject(json);
        if (o.optInt("v", -1) != 1) {
            throw new JSONException("unsupported vault entry version");
        }
        Builder b = new Builder(
                o.getString("id"),
                Category.valueOf(o.getString("category")),
                o.getString("label"),
                Sensitivity.valueOf(o.getString("sensitivity")));
        b.requireBiometric(o.optBoolean("require_biometric", false));
        b.updatedAtMs(o.optLong("updated_at_ms", 0L));
        JSONArray pkgs = o.optJSONArray("bound_packages");
        if (pkgs != null) {
            for (int i = 0; i < pkgs.length(); i++) {
                b.bindPackage(pkgs.getString(i));
            }
        }
        JSONArray doms = o.optJSONArray("bound_domains");
        if (doms != null) {
            for (int i = 0; i < doms.length(); i++) {
                b.bindDomain(doms.getString(i));
            }
        }
        JSONArray fa = o.getJSONArray("fields");
        for (int i = 0; i < fa.length(); i++) {
            JSONObject f = fa.getJSONObject(i);
            b.field(f.getString("name"), f.getString("value"), f.optBoolean("secret", false));
        }
        return b.build();
    }

    public static Builder builder(String id, Category category, String label, Sensitivity sensitivity) {
        return new Builder(id, category, label, sensitivity);
    }

    public static final class Builder {
        private final String id;
        private final Category category;
        private final String label;
        private final Sensitivity sensitivity;
        private final Set<String> boundPackages = new LinkedHashSet<>();
        private final Set<String> boundDomains = new LinkedHashSet<>();
        private final Map<String, Field> fields = new LinkedHashMap<>();
        private boolean requireBiometric;
        private long updatedAtMs;

        Builder(String id, Category category, String label, Sensitivity sensitivity) {
            this.id = id;
            this.category = category;
            this.label = label;
            this.sensitivity = sensitivity;
        }

        public Builder bindPackage(String pkg) {
            if (pkg == null || !PKG_PATTERN.matcher(pkg).matches()) {
                throw new IllegalArgumentException("bad package name: " + pkg);
            }
            boundPackages.add(pkg);
            return this;
        }

        public Builder bindDomain(String domain) {
            String norm = normalizeDomain(domain);
            if (norm == null) {
                throw new IllegalArgumentException("bad domain: " + domain);
            }
            boundDomains.add(norm);
            return this;
        }

        public Builder field(String name, String value, boolean secret) {
            fields.put(name, new Field(name, value, secret));
            return this;
        }

        public Builder publicField(String name, String value) {
            return field(name, value, false);
        }

        public Builder secretField(String name, String value) {
            return field(name, value, true);
        }

        public Builder requireBiometric(boolean required) {
            this.requireBiometric = required;
            return this;
        }

        public Builder updatedAtMs(long ts) {
            this.updatedAtMs = ts;
            return this;
        }

        public VaultEntry build() {
            return new VaultEntry(this);
        }
    }
}
