package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Canonical input digest matching quant/runner.py (_canonical_input and _input_digest). */
final class QuantResearchDigest {
    private static final DateTimeFormatter SECOND = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss");

    private QuantResearchDigest() { }

    static String inputDigest(ObjectNode frozen, String strategyCodeDigest,
                              Map<String, String> parameterTypes) {
        return digest(frozen, strategyCodeDigest, parameterTypes, true);
    }

    static String requestDigest(ObjectNode frozen, String strategyCodeDigest,
                                Map<String, String> parameterTypes) {
        return digest(frozen, strategyCodeDigest, parameterTypes, false);
    }

    private static String digest(ObjectNode frozen, String strategyCodeDigest,
                                 Map<String, String> parameterTypes, boolean includeCandles) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        JsonNode candles = frozen.path("candles");
        JsonNode first = candles.path(0);
        JsonNode last = candles.path(candles.size() - 1);
        canonical.put("schema", "coinscope-backtest-v2");
        canonical.put("templateId", frozen.path("templateId").asText());
        canonical.put("strategyVersion", frozen.path("strategyVersion").asText());
        canonical.put("strategyCodeDigest", strategyCodeDigest);
        String instId = frozen.path("instId").asText();
        canonical.put("instId", instId);
        canonical.put("bar", frozen.path("bar").asText());
        canonical.put("bars", (long) candles.size());
        canonical.put("startAt", pythonTimestamp(first.path("datetime").asText()));
        canonical.put("endAt", pythonTimestamp(last.path("datetime").asText()));
        canonical.put("capital", new PythonFloat(pythonFloat(frozen.path("capital"))));
        canonical.put("rate", new PythonFloat(pythonFloat(frozen.path("rate"))));
        canonical.put("slippage", new PythonFloat(pythonFloat(frozen.path("slippage"))));
        canonical.put("size", new PythonFloat(pythonFloat(frozen.path("size"))));
        canonical.put("priceTick", new PythonFloat(pythonFloat(frozen.path("priceTick"))));
        canonical.put("minSize", new PythonFloat(pythonFloat(frozen.path("minSize"))));
        canonical.put("lotSize", new PythonFloat(pythonFloat(frozen.path("lotSize"))));
        canonical.put("seed", frozen.path("seed").asLong());
        canonical.put("matchingRule", frozen.path("matchingRule").asText());
        canonical.put("includeFunding", frozen.path("includeFunding").asBoolean());
        canonical.put("fundingEvents", fundingEvents(frozen.path("fundingEvents")));
        canonical.put("parameters", parameters(frozen.path("parameters"), parameterTypes));
        String executionMode = frozen.has("executionMode")
                ? frozen.path("executionMode").asText() : "research";
        String liquidityPolicy = frozen.has("liquidityPolicy")
                ? frozen.path("liquidityPolicy").asText() : "none";
        if (!java.util.Set.of("research", "executable").contains(executionMode)
                || !java.util.Set.of("none", "bar_volume_participation").contains(liquidityPolicy)
                || frozen.has("leverage") && !frozen.path("leverage").isNumber()
                || frozen.has("maxVolumeParticipationRate")
                && !frozen.path("maxVolumeParticipationRate").isNumber()) {
            throw new IllegalArgumentException("执行模式、流动性规则或资金约束字段无效。");
        }
        canonical.put("executionMode", executionMode);
        boolean floatingLeverage = "executable".equals(executionMode) && instId.endsWith("-SWAP");
        canonical.put("leverage", new PythonFloat(floatingLeverage
                ? (frozen.has("leverage") ? pythonFloat(frozen.path("leverage")) : pythonFloat(1.0))
                : "1"));
        canonical.put("liquidityPolicy", liquidityPolicy);
        canonical.put("maxVolumeParticipationRate", new PythonFloat(frozen.has("maxVolumeParticipationRate")
                ? pythonFloat(frozen.path("maxVolumeParticipationRate")) : pythonFloat(0.0)));
        if (includeCandles) canonical.put("candles", candles(candles));
        return sha256(writeValue(canonical));
    }

    static String sha256(String canonicalJson) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalJson.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte value : digest) result.append(String.format("%02x", value));
            return result.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用。", exception);
        }
    }

    /** Matches json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False). */
    static String canonical(JsonNode node) {
        StringBuilder out = new StringBuilder();
        write(node, out);
        return out.toString();
    }

    private static void write(JsonNode node, StringBuilder out) {
        if (node == null || node.isNull()) {
            out.append("null");
            return;
        }
        if (node.isObject()) {
            out.append('{');
            List<Map.Entry<String, JsonNode>> entries = new ArrayList<>();
            node.fields().forEachRemaining(entries::add);
            entries.sort(Map.Entry.comparingByKey());
            boolean first = true;
            for (Map.Entry<String, JsonNode> entry : entries) {
                if (!first) out.append(',');
                first = false;
                writeString(entry.getKey(), out);
                out.append(':');
                write(entry.getValue(), out);
            }
            out.append('}');
            return;
        }
        if (node.isArray()) {
            out.append('[');
            boolean first = true;
            for (JsonNode item : node) {
                if (!first) out.append(',');
                first = false;
                write(item, out);
            }
            out.append(']');
            return;
        }
        if (node.isBoolean()) {
            out.append(node.booleanValue() ? "true" : "false");
            return;
        }
        if (node.isIntegralNumber()) {
            out.append(node.bigIntegerValue().toString());
            return;
        }
        if (node.isNumber()) {
            out.append(pythonFloat(node));
            return;
        }
        writeString(node.asText(), out);
    }

    private static String writeValue(Object value) {
        StringBuilder out = new StringBuilder();
        writeValue(value, out);
        return out.toString();
    }

    private static void writeValue(Object value, StringBuilder out) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof PythonFloat number) {
            out.append(number.value());
        } else if (value instanceof Boolean bool) {
            out.append(bool ? "true" : "false");
        } else if (value instanceof Number number) {
            out.append(number.longValue());
        } else if (value instanceof String text) {
            writeString(text, out);
        } else if (value instanceof List<?> list) {
            out.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) out.append(',');
                first = false;
                writeValue(item, out);
            }
            out.append(']');
        } else if (value instanceof Map<?, ?> map) {
            List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
            entries.sort((left, right) -> left.getKey().toString().compareTo(right.getKey().toString()));
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : entries) {
                if (!first) out.append(',');
                first = false;
                writeString(entry.getKey().toString(), out);
                out.append(':');
                writeValue(entry.getValue(), out);
            }
            out.append('}');
        } else {
            throw new IllegalArgumentException("Unsupported canonical value: " + value.getClass());
        }
    }

    private static void writeString(String value, StringBuilder out) {
        out.append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (character < 0x20) out.append(String.format("\\u%04x", (int) character));
                    else out.append(character);
                }
            }
        }
        out.append('"');
    }

    /** Python repr(float) for finite doubles: shortest round-trip digits, fixed vs exponent at 1e-4/1e16. */
    static String pythonFloat(JsonNode node) {
        return pythonFloat(node.isNumber() ? node.doubleValue() : Double.parseDouble(node.asText()));
    }

    static String pythonFloat(double value) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("摘要不接受非有限数值。");
        if (value == 0.0) return Double.doubleToRawLongBits(value) < 0 ? "-0.0" : "0.0";
        boolean negative = value < 0;
        double magnitude = Math.abs(value);
        String java = Double.toString(magnitude);
        int exponentMarker = java.indexOf('E');
        String mantissa = exponentMarker < 0 ? java : java.substring(0, exponentMarker);
        int exponent = exponentMarker < 0 ? 0 : Integer.parseInt(java.substring(exponentMarker + 1));
        int dot = mantissa.indexOf('.');
        int digitsEnd = dot < 0 ? mantissa.length() : dot;
        String digits = (dot < 0 ? mantissa : mantissa.substring(0, dot) + mantissa.substring(dot + 1));
        int leadingZeros = 0;
        while (leadingZeros < digits.length() - 1 && digits.charAt(leadingZeros) == '0') leadingZeros++;
        digits = digits.substring(leadingZeros);
        int decimalExponent = exponent + digitsEnd - leadingZeros - 1;
        while (digits.length() > 1 && digits.endsWith("0")) digits = digits.substring(0, digits.length() - 1);

        StringBuilder out = new StringBuilder();
        if (negative) out.append('-');
        if (decimalExponent < -4 || decimalExponent >= 16) {
            out.append(digits.charAt(0));
            if (digits.length() > 1) out.append('.').append(digits, 1, digits.length());
            out.append('e');
            out.append(decimalExponent < 0 ? '-' : '+');
            int absolute = Math.abs(decimalExponent);
            if (absolute < 10) out.append('0');
            out.append(absolute);
        } else if (decimalExponent < 0) {
            out.append("0.");
            for (int index = 0; index < -decimalExponent - 1; index++) out.append('0');
            out.append(digits);
        } else if (decimalExponent + 1 >= digits.length()) {
            out.append(digits);
            for (int index = digits.length(); index <= decimalExponent; index++) out.append('0');
            out.append(".0");
        } else {
            out.append(digits, 0, decimalExponent + 1).append('.')
                    .append(digits, decimalExponent + 1, digits.length());
        }
        return out.toString();
    }

    static String pythonTimestamp(String value) {
        Instant instant = Instant.parse(value);
        ZonedDateTime utc = instant.atZone(ZoneOffset.UTC);
        if (utc.getNano() % 1_000 != 0) {
            throw new IllegalArgumentException("时间不得包含超出微秒的精度，不能静默截断。");
        }
        String seconds = SECOND.format(utc);
        int micros = utc.getNano() / 1_000;
        String fraction = micros == 0 ? "" : String.format(".%06d", micros);
        return seconds + fraction + "+00:00";
    }

    private static Map<String, Object> parameters(JsonNode node, Map<String, String> types) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (node == null || !node.isObject()) return result;
        node.fields().forEachRemaining(entry -> {
            String kind = types.getOrDefault(entry.getKey(), "number");
            if ("integer".equals(kind)) result.put(entry.getKey(), entry.getValue().asLong());
            else result.put(entry.getKey(), new PythonFloat(pythonFloat(entry.getValue())));
        });
        return result;
    }

    private static List<Map<String, Object>> fundingEvents(JsonNode node) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (node == null || !node.isArray()) return result;
        Map<String, Object> byTime = new java.util.TreeMap<>();
        for (JsonNode event : node) {
            String datetime = pythonTimestamp(event.path("datetime").asText());
            PythonFloat rate = new PythonFloat(pythonFloat(event.path("rate")));
            Object previous = byTime.putIfAbsent(datetime, rate);
            if (previous != null && !previous.equals(rate)) {
                throw new IllegalArgumentException("同一资金费结算时间存在冲突费率。");
            }
        }
        for (Map.Entry<String, Object> entry : byTime.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("datetime", entry.getKey());
            item.put("rate", entry.getValue());
            result.add(item);
        }
        return result;
    }

    private static List<Map<String, Object>> candles(JsonNode node) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (node == null || !node.isArray()) return result;
        for (JsonNode candle : node) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("datetime", pythonTimestamp(candle.path("datetime").asText()));
            for (String key : new String[]{"open", "high", "low", "close", "volume"}) {
                item.put(key, new PythonFloat(pythonFloat(candle.path(key))));
            }
            result.add(item);
        }
        return result;
    }

    private record PythonFloat(String value) { }
}
