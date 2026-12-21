package com.stockvision.research;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Deterministic SHA-256 over a key-sorted JSON tree, so equal inputs always freeze to one digest. */
public final class ResearchInputDigest {
    private ResearchInputDigest() { }

    public static String sha256(JsonNode input, ObjectMapper mapper) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical(input, mapper).getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }

    static String canonical(JsonNode node, ObjectMapper mapper) {
        StringBuilder out = new StringBuilder(4096);
        append(node, out, mapper);
        return out.toString();
    }

    private static void append(JsonNode node, StringBuilder out, ObjectMapper mapper) {
        if (node == null || node.isNull()) {
            out.append("null");
            return;
        }
        if (node.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            node.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), entry.getValue()));
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonNode> entry : sorted.entrySet()) {
                if (!first) out.append(',');
                first = false;
                out.append(quote(entry.getKey(), mapper)).append(':');
                append(entry.getValue(), out, mapper);
            }
            out.append('}');
            return;
        }
        if (node.isArray()) {
            out.append('[');
            for (int index = 0; index < node.size(); index++) {
                if (index > 0) out.append(',');
                append(node.get(index), out, mapper);
            }
            out.append(']');
            return;
        }
        try {
            out.append(mapper.writeValueAsString(node));
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("Frozen research input is not serializable.", exception);
        }
    }

    private static String quote(String value, ObjectMapper mapper) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("Frozen research input key is not serializable.", exception);
        }
    }
}
