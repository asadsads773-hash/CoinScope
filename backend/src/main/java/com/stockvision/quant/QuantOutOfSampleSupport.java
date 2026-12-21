package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

final class QuantOutOfSampleSupport {
    static final String ALGORITHM_VERSION = "oos-walk-forward-2";
    static final String EVIDENCE_VERSION = "oos-evidence-v2";
    static final String DATASET = "coinscope-market-candles";
    static final String HISTORICAL_BLIND = "HISTORICAL_BLIND";
    static final String PREREGISTERED_FORWARD = "PREREGISTERED_FORWARD";

    private QuantOutOfSampleSupport() { }

    static String digest(JsonNode node, ObjectMapper mapper) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical(node, mapper).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException("无法计算样本外摘要。", exception);
        }
    }

    static String parameterDigest(JsonNode parameters, ObjectMapper mapper) {
        return digest(normalized(parameters), mapper);
    }

    static String instrumentDigest(JsonNode instrument, ObjectMapper mapper) {
        ObjectNode selected = mapper.createObjectNode();
        for (String key : List.of("instId", "ctType", "settleCcy", "ctValCcy", "state",
                "ctVal", "lotSz", "minSz", "tickSz")) {
            selected.set(key, normalized(instrument.get(key)));
        }
        return digest(selected, mapper);
    }

    static String candlesDigest(List<Candle> candles, ObjectMapper mapper) {
        ArrayNode rows = mapper.createArrayNode();
        for (Candle candle : candles) {
            ObjectNode row = rows.addObject();
            row.put("confirmed", true).put("datetime", candle.datetime())
                    .put("open", decimal(candle.open())).put("high", decimal(candle.high()))
                    .put("low", decimal(candle.low())).put("close", decimal(candle.close()))
                    .put("volume", decimal(new BigDecimal(candle.volume())));
        }
        return digest(rows, mapper);
    }

    static String inputDigest(String mode, String planDigest, String parameterDigest,
            String dataDigest, String contractDigest, ObjectMapper mapper) {
        ObjectNode basis = mapper.createObjectNode().put("algorithmVersion", ALGORITHM_VERSION)
                .put("mode", mode).put("planDigest", planDigest)
                .put("parameterDigest", parameterDigest).put("dataDigest", dataDigest)
                .put("instrumentDigest", contractDigest);
        return digest(basis, mapper);
    }

    static String scopeDigest(String dataset, String instId, String bar, long intervalMs,
            ObjectMapper mapper) {
        ObjectNode basis = mapper.createObjectNode().put("dataset", dataset)
                .put("instId", instId).put("bar", bar).put("intervalMs", intervalMs);
        return digest(basis, mapper);
    }

    static ObjectNode candlesNode(List<Candle> candles, ObjectMapper mapper) {
        ObjectNode result = mapper.createObjectNode();
        ArrayNode rows = result.putArray("candles");
        for (Candle candle : candles) {
            rows.addObject().put("datetime", candle.datetime()).put("open", candle.open())
                    .put("high", candle.high()).put("low", candle.low()).put("close", candle.close())
                    .put("volume", new BigDecimal(candle.volume())).put("confirmed", true);
        }
        return result;
    }

    static String canonical(JsonNode node, ObjectMapper mapper) {
        if (node == null || node.isNull()) return "null";
        if (node.isObject()) {
            List<Map.Entry<String, JsonNode>> fields = new ArrayList<>();
            node.fields().forEachRemaining(fields::add);
            fields.sort(Comparator.comparing(Map.Entry::getKey));
            StringBuilder result = new StringBuilder("{");
            boolean first = true;
            for (var field : fields) {
                if (!first) result.append(',');
                first = false;
                result.append(quote(field.getKey(), mapper)).append(':').append(canonical(field.getValue(), mapper));
            }
            return result.append('}').toString();
        }
        if (node.isArray()) {
            StringBuilder result = new StringBuilder("[");
            for (int index = 0; index < node.size(); index++) {
                if (index > 0) result.append(',');
                result.append(canonical(node.get(index), mapper));
            }
            return result.append(']').toString();
        }
        if (node.isBoolean()) return Boolean.toString(node.booleanValue());
        if (node.isNumber()) return decimal(node.decimalValue());
        return quote(node.textValue(), mapper);
    }

    static JsonNode normalized(JsonNode node) {
        if (node == null || node.isNull()) return node;
        if (node.isNumber()) return new ObjectMapper().getNodeFactory().textNode(decimal(node.decimalValue()));
        if (node.isArray()) {
            ArrayNode result = new ObjectMapper().createArrayNode();
            node.forEach(item -> result.add(normalized(item)));
            return result;
        }
        if (node.isObject()) {
            ObjectNode result = new ObjectMapper().createObjectNode();
            node.fields().forEachRemaining(entry -> result.set(entry.getKey(), normalized(entry.getValue())));
            return result;
        }
        return node.deepCopy();
    }

    static String decimal(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.signum() == 0 ? "0" : stripped.toPlainString();
    }

    private static String quote(String value, ObjectMapper mapper) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
