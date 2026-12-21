package com.stockvision.quant;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class AiInputRedactor {
    static final int RULE_VERSION = 1;
    private static final String MARKER = "[已脱敏]";
    private static final int PREVIEW_LIMIT = 1200;
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "apikey", "accesstoken", "refreshtoken", "token", "secret", "clientsecret",
            "password", "passwd", "passphrase", "authorization", "cookie", "session",
            "sessionid", "accountid", "uid", "email", "phone", "mobile", "privatekey",
            "credential", "credentials", "signature");
    private static final Pattern SECRET_TEXT = Pattern.compile(
            "(?i)(?:(?:sk|pk|rk)-(?:proj-)?[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{12,}"
                    + "|AKIA[0-9A-Z]{16}|Bearer\\s+[A-Za-z0-9._~-]{8,}"
                    + "|(?:api[_-]?key|access[_-]?token|refresh[_-]?token|account[_-]?id|uid|"
                    + "secret|password|passphrase)"
                    + "\\s*[:=]\\s*[^\\s,;]+)");
    private static final Pattern EMAIL = Pattern.compile(
            "(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(?:\\+?86[- ]?)?1[3-9]\\d{9}(?!\\d)");

    private final ObjectMapper mapper;

    AiInputRedactor(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    Result redact(JsonNode input) {
        State state = new State();
        JsonNode sanitized = sanitize(input, state);
        String serialized = write(sanitized);
        String preview = serialized.length() > PREVIEW_LIMIT
                ? serialized.substring(0, PREVIEW_LIMIT) + "…"
                : serialized;
        return new Result(sanitized, preview, sha256(serialized),
                serialized.getBytes(StandardCharsets.UTF_8).length,
                state.redactions, serialized.length() > PREVIEW_LIMIT);
    }

    String sanitizeText(String value) {
        return value == null ? "" : redactText(value, new State());
    }

    private JsonNode sanitize(JsonNode node, State state) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return mapper.nullNode();
        }
        if (node.isTextual()) {
            return TextNode.valueOf(redactText(node.asText(), state));
        }
        if (node.isObject()) {
            ObjectNode output = mapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (sensitiveKey(field.getKey())) {
                    output.put(field.getKey(), MARKER);
                    state.redactions++;
                } else {
                    output.set(field.getKey(), sanitize(field.getValue(), state));
                }
            }
            return output;
        }
        if (node.isArray()) {
            ArrayNode output = mapper.createArrayNode();
            for (JsonNode item : node) {
                output.add(sanitize(item, state));
            }
            return output;
        }
        return node.deepCopy();
    }

    private static boolean sensitiveKey(String key) {
        String normalized = key == null ? "" : key.replace("-", "").replace("_", "")
                .toLowerCase(Locale.ROOT);
        return SENSITIVE_KEYS.stream().anyMatch(sensitive ->
                normalized.equals(sensitive) || normalized.endsWith(sensitive));
    }

    private static String redactText(String value, State state) {
        String result = value;
        result = replace(result, SECRET_TEXT, state);
        result = replace(result, EMAIL, state);
        result = replace(result, PHONE, state);
        return result;
    }

    private static String replace(String value, Pattern pattern, State state) {
        var matcher = pattern.matcher(value);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(output, MARKER);
            state.redactions++;
        }
        matcher.appendTail(output);
        return output.toString();
    }

    private String write(JsonNode value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("AI input cannot be serialized.", error);
        }
    }

    static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable.", error);
        }
    }

    record Result(JsonNode sanitized, String preview, String digest, int bytes,
                  int redactions, boolean truncated) {
    }

    private static final class State {
        private int redactions;
    }
}
