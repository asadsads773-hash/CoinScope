package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Fixed parameters and explicit costs; an identifier conversion validates syntax only. */
record QuantRobustnessRequest(QuantBacktestRequest history, BigDecimal unitVolume, BigDecimal slippageBps) {
    private static final Set<String> FIELDS = Set.of("templateId", "instId", "bar", "bars", "capital", "rate",
            "slippageBps", "unitVolume", "parameters");

    static QuantRobustnessRequest parse(JsonNode input, ObjectMapper mapper) {
        return parse(input, mapper, new BigDecimal("10000"));
    }

    static QuantRobustnessRequest parse(JsonNode input, ObjectMapper mapper, BigDecimal minCapital) {
        if (input == null || !input.isObject()) throw bad("稳健性验证请求必须是 JSON 对象。");
        input.fieldNames().forEachRemaining(key -> {
            if (!FIELDS.contains(key)) throw bad("不支持的稳健性验证字段：" + key + "。");
        });
        if (!input.path("instId").isTextual() || !QuantInstruments.swap(input.path("instId").asText())) {
            throw bad("稳健性验证需要有效的 OKX USDT 永续合约。");
        }
        BigDecimal unit = decimal(input, "unitVolume", "1", "0.00000001", "100");
        if (unit.stripTrailingZeros().scale() > 8) throw bad("unitVolume 最多支持 8 位小数。");
        BigDecimal rate = decimal(input, "rate", "0.0005", "0.000001", "0.01");
        BigDecimal slippage = decimal(input, "slippageBps", "2", "0.01", "100");
        String swap = input.path("instId").asText();
        ObjectNode base = mapper.createObjectNode();
        for (String key : Set.of("templateId", "bar", "bars", "capital", "parameters")) {
            if (input.has(key)) base.set(key, input.get(key));
        }
        if (!base.has("bars")) base.put("bars", 3000);
        base.put("instId", swap.substring(0, swap.length() - 5)).put("rate", rate);
        QuantBacktestRequest validated = QuantBacktestRequest.parse(base, mapper, minCapital);
        if ("test-strategy".equals(validated.templateId())) {
            throw bad("委托测试模板用于流程演示，不参与收益稳健性验证。");
        }
        if (validated.bars() - QuantBacktestRequest.warmupBars(validated.templateId(), validated.bar()) < 300) {
            throw bad("分成三段后每段至少需要 100 根交易 K 线，请增加数据量或更换周期。");
        }
        // Restore the actual derivative before ANY history access. Never use spot OHLC.
        ObjectNode payload = validated.payload().deepCopy().put("instId", swap);
        QuantBacktestRequest history = new QuantBacktestRequest(validated.templateId(), swap,
                validated.bar(), validated.bars(), payload);
        return new QuantRobustnessRequest(history, unit, slippage);
    }

    private static BigDecimal decimal(JsonNode input, String key, String fallback, String min, String max) {
        JsonNode node = input.get(key);
        if (node != null && (!node.isNumber() || !Double.isFinite(node.doubleValue()))) {
            throw bad(key + " 必须是有限数值。");
        }
        BigDecimal value;
        try { value = node == null ? new BigDecimal(fallback) : node.decimalValue(); }
        catch (RuntimeException exception) { throw bad(key + " 必须是有限数值。"); }
        if (value.compareTo(new BigDecimal(min)) < 0 || value.compareTo(new BigDecimal(max)) > 0) {
            throw bad(key + " 必须在 " + min + " 至 " + max + " 之间。");
        }
        return value;
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
