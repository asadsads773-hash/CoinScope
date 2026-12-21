package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

record QuantLiveRequest(QuantBacktestRequest history, BigDecimal unitVolume, BigDecimal priceTick, BigDecimal unitNotionalUsdt,
                        BigDecimal leverage, String lifecycleVersionId) {
    static final BigDecimal MAX_LEVERAGE = BigDecimal.valueOf(20);
    private static final Set<String> FIELDS = Set.of("templateId", "instId", "bar", "parameters",
            "unitVolume", "unitNotionalUsdt", "priceTick", "leverage", "lifecycleVersionId");

    static boolean allowsLeverage(BigDecimal leverage) {
        return leverage != null && leverage.compareTo(BigDecimal.ONE) >= 0 && leverage.compareTo(MAX_LEVERAGE) <= 0;
    }

    static QuantLiveRequest parse(JsonNode input, ObjectMapper mapper) {
        if (input == null || !input.isObject()) throw invalid("策略启动请求必须是 JSON 对象。");
        input.fieldNames().forEachRemaining(key -> {
            if (!FIELDS.contains(key)) throw invalid("不支持的实时策略字段：" + key + "。");
        });
        if (input.has("unitVolume") && input.has("unitNotionalUsdt")) throw invalid("不能同时指定 USDT 金额和合约张数。");
        BigDecimal notional = input.has("unitNotionalUsdt") ? decimal(input, "unitNotionalUsdt", "100000000") : null;
        BigDecimal unit = notional != null ? null : input.has("unitVolume") ? decimal(input, "unitVolume", "100") : BigDecimal.ONE;
        BigDecimal tick = decimal(input, "priceTick", "10000");
        BigDecimal leverage = input.has("leverage") ? decimal(input, "leverage", "逐仓杠杆", "1", MAX_LEVERAGE.toPlainString()) : null;
        String lifecycleVersionId = input.has("lifecycleVersionId")
                ? uuidText(input.get("lifecycleVersionId"), "lifecycleVersionId") : null;
        ObjectNode base = mapper.createObjectNode();
        for (String key : Set.of("templateId", "instId", "bar", "parameters", "priceTick")) {
            if (input.has(key)) base.set(key, input.get(key));
        }
        if (!input.path("instId").isTextual() || !QuantInstruments.swap(input.path("instId").asText())) {
            throw invalid("OKX 策略需要有效的 USDT 永续合约，启动前须通过实际合约规格和账户检查。");
        }
        String swap = input.path("instId").asText();
        base.put("instId", swap.substring(0, swap.length() - 5));
        // Validate parameters and allowed periods before any account writes or history fetch.
        base.put("bars", 3000);
        QuantBacktestRequest validated = QuantBacktestRequest.parse(base, mapper);
        base.put("bars", QuantBacktestRequest.minimumBars(validated.templateId(), validated.bar()));
        QuantBacktestRequest parsed = QuantBacktestRequest.parse(base, mapper);
        ObjectNode payload = parsed.payload().deepCopy().put("instId", swap);
        return new QuantLiveRequest(new QuantBacktestRequest(parsed.templateId(), swap, parsed.bar(),
                parsed.bars(), payload), unit, tick, notional, leverage, lifecycleVersionId);
    }
    private static String uuidText(JsonNode node, String field) {
        if (node == null || !node.isTextual()) throw invalid(field + " 必须是 UUID。");
        try {
            return java.util.UUID.fromString(node.asText()).toString();
        } catch (IllegalArgumentException exception) {
            throw invalid(field + " 必须是 UUID。");
        }
    }
    private static BigDecimal decimal(JsonNode input, String key, String max) {
        return decimal(input, key, key, "0.00000001", max);
    }

    private static BigDecimal decimal(JsonNode input, String key, String label, String min, String max) {
        JsonNode node = input.get(key);
        if (node == null || !node.isNumber()) throw invalid(label + " 必须是数字。");
        BigDecimal value;
        try { value = node.decimalValue(); } catch (RuntimeException exception) { throw invalid(label + " 必须是有限数字。"); }
        if (value.compareTo(new BigDecimal(min)) < 0 || value.compareTo(new BigDecimal(max)) > 0
                || value.stripTrailingZeros().scale() > 8) {
            throw invalid(label + " 必须在 " + min + " 至 " + max + " 之间，最多 8 位小数。");
        }
        return value;
    }
    private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
}
