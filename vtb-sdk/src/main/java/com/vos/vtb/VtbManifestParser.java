package com.vos.vtb;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-Java, zero-dependency parser and serializer for provider {@code vtb_tools.json} manifests
 * (TARGET-PLAN §3.4 Discovery, M5-VTB-07 #213).
 *
 * <p>The OS supplies {@code packageName}, {@code signerCertSha256}, and {@code declaredPermission}
 * from {@code PackageManager} rather than trusting the JSON payload, so a provider cannot spoof
 * its own package identity or certificate pin in {@code vtb_tools.json}.
 */
public final class VtbManifestParser {
    /** Hard cap on manifest payload size to prevent resource exhaustion during package scan. */
    public static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final int MAX_DEPTH = 16;

    private VtbManifestParser() {
    }

    /** Result of parsing a {@code vtb_tools.json} document. */
    public static final class ParseResult {
        private final VtbProviderManifest manifest;
        private final String error;

        private ParseResult(VtbProviderManifest manifest, String error) {
            this.manifest = manifest;
            this.error = error;
        }

        public static ParseResult ok(VtbProviderManifest manifest) {
            return new ParseResult(Objects.requireNonNull(manifest, "manifest"), null);
        }

        public static ParseResult fail(String error) {
            return new ParseResult(null, Objects.requireNonNull(error, "error"));
        }

        public boolean ok() {
            return manifest != null && error == null;
        }

        public VtbProviderManifest manifest() {
            return manifest;
        }

        /** Machine-readable error code, or null on success. */
        public String error() {
            return error;
        }
    }

    /**
     * Parses a provider's {@code vtb_tools.json} and pairs it with OS-verified package metadata.
     *
     * <p>Expected JSON schema:
     * <pre>{@code
     * {
     *   "schema_version": 1,
     *   "tools": [
     *     {
     *       "tool_id": "notes.create",
     *       "description": "Create a note with title and body",
     *       "effect_class": "reversible",
     *       "preferred_model_class": "fast_text",
     *       "oracle_required": true
     *     }
     *   ]
     * }
     * }</pre>
     */
    public static ParseResult parse(
            String packageName,
            String signerCertSha256,
            String declaredPermission,
            String json) {
        if (json == null) {
            return ParseResult.fail("empty_manifest");
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_MANIFEST_BYTES) {
            return ParseResult.fail("manifest_too_large");
        }
        if (json.isBlank()) {
            return ParseResult.fail("empty_manifest");
        }
        Object parsed;
        try {
            parsed = new JsonReader(json).parseRoot();
        } catch (IllegalArgumentException e) {
            return ParseResult.fail("malformed_json");
        }
        if (!(parsed instanceof Map<?, ?>)) {
            return ParseResult.fail("root_not_object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> root = (Map<String, Object>) parsed;
        Object versionObj = root.get("schema_version");
        if (versionObj != null) {
            if (!(versionObj instanceof Number) || ((Number) versionObj).intValue() != 1) {
                return ParseResult.fail("unsupported_schema_version");
            }
        }
        Object toolsObj = root.get("tools");
        if (!(toolsObj instanceof List<?>)) {
            return ParseResult.fail("missing_tools_array");
        }
        List<?> rawTools = (List<?>) toolsObj;
        if (rawTools.isEmpty()) {
            return ParseResult.fail("no_tools");
        }
        if (rawTools.size() > VtbProviderManifest.MAX_TOOLS) {
            return ParseResult.fail("too_many_tools");
        }

        List<VtbToolSpec> specs = new ArrayList<>(rawTools.size());
        for (Object item : rawTools) {
            if (!(item instanceof Map<?, ?>)) {
                return ParseResult.fail("tool_entry_not_object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> obj = (Map<String, Object>) item;
            String toolId = asString(obj.get("tool_id"));
            String description = asString(obj.get("description"));
            String effectWire = asString(obj.get("effect_class"));
            if (toolId == null || description == null || effectWire == null) {
                return ParseResult.fail("missing_tool_field");
            }
            VtbEffectClass effectClass = parseEffectClass(effectWire);
            if (effectClass == null) {
                return ParseResult.fail("invalid_effect_class:" + effectWire);
            }
            Object hintObj = obj.get("preferred_model_class");
            if (hintObj != null && !(hintObj instanceof String)) {
                return ParseResult.fail("invalid_preferred_model_class");
            }
            String preferredModelClass = hintObj == null ? null : ((String) hintObj).trim();
            if (preferredModelClass != null && preferredModelClass.isEmpty()) {
                preferredModelClass = null;
            }
            Object oracleObj = obj.get("oracle_required");
            boolean oracleRequired;
            if (oracleObj == null) {
                oracleRequired = true;
            } else if (oracleObj instanceof Boolean) {
                oracleRequired = (Boolean) oracleObj;
            } else {
                return ParseResult.fail("invalid_oracle_required");
            }
            try {
                specs.add(new VtbToolSpec(
                        toolId, description, effectClass, preferredModelClass, oracleRequired));
            } catch (IllegalArgumentException e) {
                return ParseResult.fail("invalid_tool_spec:" + e.getMessage());
            }
        }

        VtbProviderManifest manifest = new VtbProviderManifest(
                packageName,
                VtbProviderManifest.normalizeCert(signerCertSha256),
                declaredPermission,
                specs);
        String problem = manifest.validate();
        if (problem != null) {
            return ParseResult.fail(problem);
        }
        return ParseResult.ok(manifest);
    }

    /** Deterministic JSON serialization of a manifest's tool declarations. */
    public static String toJson(VtbProviderManifest manifest) {
        Objects.requireNonNull(manifest, "manifest");
        StringBuilder sb = new StringBuilder();
        sb.append("{\"schema_version\":1,\"tools\":[");
        List<VtbToolSpec> tools = manifest.tools();
        for (int i = 0; i < tools.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            VtbToolSpec t = tools.get(i);
            sb.append("{\"tool_id\":");
            appendJsonString(sb, t.toolId());
            sb.append(",\"description\":");
            appendJsonString(sb, t.description());
            sb.append(",\"effect_class\":");
            appendJsonString(sb, t.declaredEffectClass().wireName());
            if (t.preferredModelClass() != null) {
                sb.append(",\"preferred_model_class\":");
                appendJsonString(sb, t.preferredModelClass());
            }
            sb.append(",\"oracle_required\":").append(t.oracleRequired()).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String asString(Object v) {
        return v instanceof String ? (String) v : null;
    }

    private static VtbEffectClass parseEffectClass(String wire) {
        String norm = wire.trim().toLowerCase(Locale.ROOT);
        for (VtbEffectClass c : VtbEffectClass.values()) {
            if (c.wireName().equals(norm)) {
                return c;
            }
        }
        return null;
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
    }

    /** Minimal strict RFC 8259 JSON parser (zero external dependencies). */
    private static final class JsonReader {
        private final String s;
        private int pos;

        JsonReader(String s) {
            this.s = s;
        }

        Object parseRoot() {
            skipWs();
            Object v = parseValue(0);
            skipWs();
            if (pos != s.length()) {
                throw new IllegalArgumentException("trailing content");
            }
            return v;
        }

        private Object parseValue(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("nesting too deep");
            }
            skipWs();
            if (pos >= s.length()) {
                throw new IllegalArgumentException("unexpected end");
            }
            char c = s.charAt(pos);
            switch (c) {
                case '{':
                    return parseObject(depth + 1);
                case '[':
                    return parseArray(depth + 1);
                case '"':
                    return parseString();
                case 't':
                    expect("true");
                    return Boolean.TRUE;
                case 'f':
                    expect("false");
                    return Boolean.FALSE;
                case 'n':
                    expect("null");
                    return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        return parseNumber();
                    }
                    throw new IllegalArgumentException("unexpected char");
            }
        }

        private Map<String, Object> parseObject(int depth) {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != '"') {
                    throw new IllegalArgumentException("expected key");
                }
                String key = parseString();
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') {
                    throw new IllegalArgumentException("expected ':'");
                }
                pos++;
                Object val = parseValue(depth);
                map.put(key, val);
                skipWs();
                if (pos >= s.length()) {
                    throw new IllegalArgumentException("unterminated object");
                }
                char next = s.charAt(pos++);
                if (next == '}') {
                    return map;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("expected ',' or '}'");
                }
            }
        }

        private List<Object> parseArray(int depth) {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue(depth));
                skipWs();
                if (pos >= s.length()) {
                    throw new IllegalArgumentException("unterminated array");
                }
                char next = s.charAt(pos++);
                if (next == ']') {
                    return list;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("expected ',' or ']'");
                }
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder out = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c < 0x20) {
                    throw new IllegalArgumentException("unescaped control char");
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new IllegalArgumentException("truncated escape");
                    }
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"':
                        case '\\':
                        case '/':
                            out.append(e);
                            break;
                        case 'b':
                            out.append('\b');
                            break;
                        case 'f':
                            out.append('\f');
                            break;
                        case 'n':
                            out.append('\n');
                            break;
                        case 'r':
                            out.append('\r');
                            break;
                        case 't':
                            out.append('\t');
                            break;
                        case 'u':
                            if (pos + 4 > s.length()) {
                                throw new IllegalArgumentException("short unicode escape");
                            }
                            String hex = s.substring(pos, pos + 4);
                            out.append((char) Integer.parseInt(hex, 16));
                            pos += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("bad escape");
                    }
                } else {
                    out.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private Number parseNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') {
                pos++;
            }
            if (pos >= s.length() || !Character.isDigit(s.charAt(pos))) {
                throw new IllegalArgumentException("bad number");
            }
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                pos++;
            }
            boolean isFloat = false;
            if (pos < s.length() && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                if (pos >= s.length() || !Character.isDigit(s.charAt(pos))) {
                    throw new IllegalArgumentException("bad fraction");
                }
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                    pos++;
                }
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                if (pos >= s.length() || !Character.isDigit(s.charAt(pos))) {
                    throw new IllegalArgumentException("bad exponent");
                }
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                    pos++;
                }
            }
            String token = s.substring(start, pos);
            return isFloat ? Double.valueOf(token) : Long.valueOf(token);
        }

        private void expect(String literal) {
            if (!s.startsWith(literal, pos)) {
                throw new IllegalArgumentException("expected " + literal);
            }
            pos += literal.length();
        }

        private void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }
}
