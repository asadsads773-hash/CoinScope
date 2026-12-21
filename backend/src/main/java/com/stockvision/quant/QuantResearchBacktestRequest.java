package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

record QuantResearchBacktestRequest(
        String templateId,
        String instId,
        String bar,
        int bars,
        String requestedStrategyVersion,
        long seed,
        boolean includeFunding,
        boolean explicitPriceTick,
        boolean explicitMinSize,
        boolean explicitLotSize,
        boolean explicitSize,
        String marketType,
        String executionMode,
        BigDecimal leverage,
        BigDecimal maxVolumeParticipationRate,
        String startAt,
        String endAt,
        ObjectNode payload) {
    static final String MATCHING_RULE = "next-bar-open-ohlc-no-intrabar-ordering-v1";
    static final String DEFAULT_STRATEGY_VERSION = "1.0.0";
    static final String EXECUTION_RESEARCH = "research";
    static final String EXECUTION_EXECUTABLE = "executable";
    static final String LIQUIDITY_NONE = "none";
    static final String LIQUIDITY_BAR_VOLUME_PARTICIPATION = "bar_volume_participation";
    static final BigDecimal MAX_BUDGET = new BigDecimal("100000000");
    private static final BigDecimal DEFAULT_LEVERAGE = BigDecimal.ONE;
    private static final BigDecimal DEFAULT_PARTICIPATION_RATE = new BigDecimal("0.01");
    private static final Set<String> RESEARCH_SWAPS = Set.of("BTC-USDT-SWAP", "ETH-USDT-SWAP");
    private static final Set<String> FIELDS = Set.of(
            "templateId", "instId", "bar", "bars", "capital", "rate", "slippage", "size",
            "priceTick", "parameters", "strategyVersion", "seed", "startAt", "endAt",
            "minSize", "lotSize", "includeFunding", "matchingRule", "executionMode", "leverage",
            "maxVolumeParticipationRate");
    private static final Set<String> LEGACY_FIELDS = Set.of(
            "templateId", "instId", "bar", "bars", "rate", "slippage", "size", "priceTick", "parameters");

    static QuantResearchBacktestRequest parse(JsonNode input, ObjectMapper mapper) {
        if (input == null || !input.isObject()) throw invalid("回测输入必须是 JSON 对象。");
        input.fieldNames().forEachRemaining(field -> {
            if (!FIELDS.contains(field)) throw invalid("不支持的回测字段：" + field + "。");
        });
        String requestedInstId = text(input.get("instId"), null);
        boolean swap = QuantInstruments.swap(requestedInstId);
        if (swap && !RESEARCH_SWAPS.contains(requestedInstId)) {
            throw invalid("研究回测的永续品种目前仅支持 BTC-USDT-SWAP、ETH-USDT-SWAP。");
        }
        if (!swap && !QuantInstruments.spot(requestedInstId)) {
            throw invalid("回测需要有效的 OKX USDT 现货或受支持永续品种。");
        }
        ObjectNode core = mapper.createObjectNode();
        input.fields().forEachRemaining(entry -> {
            if (LEGACY_FIELDS.contains(entry.getKey())) core.set(entry.getKey(), entry.getValue().deepCopy());
        });
        if (swap) core.put("instId", requestedInstId.substring(0, requestedInstId.length() - 5));

        String startAt = null;
        String endAt = null;
        Integer rangeBars = null;
        if (input.has("startAt") || input.has("endAt")) {
            if (!input.has("startAt") || !input.has("endAt")) {
                throw invalid("startAt 与 endAt 必须同时提供。");
            }
            Instant start = instant(input.get("startAt"), "startAt");
            Instant end = instant(input.get("endAt"), "endAt");
            Long interval = QuantBacktestRequest.intervalMillis(text(input.get("bar"), null));
            if (interval == null) throw invalid("周期仅支持 15m、1H、4H。");
            long startMs = exactEpochMillis(start, "startAt");
            long endMs = exactEpochMillis(end, "endAt");
            long span = endMs - startMs;
            if (span < 0 || span % interval != 0 || startMs % interval != 0 || endMs % interval != 0) {
                throw invalid("数据区间必须按周期对齐，且 endAt 不早于 startAt。");
            }
            long count = span / interval + 1;
            if (count > Integer.MAX_VALUE) throw invalid("数据区间过大。");
            rangeBars = (int) count;
            JsonNode requestedBars = input.get("bars");
            if (requestedBars != null && (!requestedBars.isIntegralNumber()
                    || !requestedBars.canConvertToInt() || requestedBars.intValue() != rangeBars)) {
                throw invalid("bars 与 startAt/endAt 所覆盖的 K 线数量不一致。");
            }
            core.put("bars", rangeBars);
            startAt = start.toString();
            endAt = end.toString();
        }

        QuantBacktestRequest base = QuantBacktestRequest.parse(core, mapper);
        int bars = rangeBars == null ? base.bars() : rangeBars;

        BigDecimal capital = decimal(input, "capital", "100000", "10", MAX_BUDGET.toPlainString());
        long seed = integer(input, "seed", 0L, 0L, Integer.MAX_VALUE);
        boolean includeFunding = bool(input, "includeFunding", false);
        String executionMode = executionMode(input);
        BigDecimal leverage = executionLeverage(input, executionMode);
        BigDecimal participationRate = participationRate(input, executionMode);
        String liquidityPolicy = EXECUTION_EXECUTABLE.equals(executionMode)
                ? LIQUIDITY_BAR_VOLUME_PARTICIPATION : LIQUIDITY_NONE;
        if (input.has("matchingRule")) {
            String matchingRule = text(input.get("matchingRule"), null);
            if (!MATCHING_RULE.equals(matchingRule)) {
                throw invalid("撮合规则仅支持 " + MATCHING_RULE + "。");
            }
        }
        String requestedVersion = input.has("strategyVersion")
                ? text(input.get("strategyVersion"), null) : null;
        if (requestedVersion != null && requestedVersion.length() > 128) {
            throw invalid("strategyVersion 长度不能超过 128。");
        }

        ObjectNode payload = base.payload().deepCopy();
        payload.put("templateId", base.templateId()).put("instId", requestedInstId).put("bar", base.bar())
                .put("bars", bars).put("capital", capital).put("seed", seed)
                .put("includeFunding", includeFunding).put("matchingRule", MATCHING_RULE)
                .put("executionMode", executionMode).put("leverage", leverage)
                .put("liquidityPolicy", liquidityPolicy)
                .put("maxVolumeParticipationRate", participationRate);
        if (requestedVersion != null) payload.put("strategyVersion", requestedVersion);
        if (startAt != null) payload.put("startAt", startAt).put("endAt", endAt);

        boolean explicitPriceTick = input.has("priceTick");
        boolean explicitMinSize = input.has("minSize");
        boolean explicitLotSize = input.has("lotSize");
        boolean explicitSize = input.has("size");
        if (explicitMinSize) payload.put("minSize",
                decimal(input, "minSize", null, "0.00000001", "100000000"));
        if (explicitLotSize) payload.put("lotSize",
                decimal(input, "lotSize", null, "0.00000001", "100000000"));
        if (!explicitPriceTick) payload.remove("priceTick");
        return new QuantResearchBacktestRequest(base.templateId(), requestedInstId, base.bar(), bars,
                requestedVersion, seed, includeFunding, explicitPriceTick, explicitMinSize, explicitLotSize,
                explicitSize, swap ? "SWAP" : "SPOT", executionMode, leverage, participationRate,
                startAt, endAt, payload);
    }

    static String defaultAlgorithmVersion(String templateId) {
        return "coinscope-backtest-v1:" + templateId;
    }

    long intervalMillis() {
        Long interval = QuantBacktestRequest.intervalMillis(bar);
        if (interval == null) throw invalid("周期仅支持 15m、1H、4H。");
        return interval;
    }

    private static Instant instant(JsonNode node, String field) {
        String value = text(node, null);
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException exception) {
            throw invalid(field + " 必须是带时区的 UTC ISO-8601 时间。");
        }
    }

    private static long exactEpochMillis(Instant instant, String field) {
        if (instant.getNano() % 1_000_000 != 0) {
            throw invalid(field + " 不得包含亚毫秒精度，回测时点不能被截断。");
        }
        return instant.toEpochMilli();
    }

    private static String executionMode(JsonNode input) {
        if (!input.has("executionMode")) return EXECUTION_RESEARCH;
        String mode = text(input.get("executionMode"), null);
        if (!EXECUTION_RESEARCH.equals(mode) && !EXECUTION_EXECUTABLE.equals(mode)) {
            throw invalid("executionMode 仅支持 research 或 executable。");
        }
        return mode;
    }

    private static BigDecimal executionLeverage(JsonNode input, String executionMode) {
        BigDecimal leverage = input.has("leverage")
                ? decimal(input, "leverage", null, "0.00000001", "100000000") : DEFAULT_LEVERAGE;
        return EXECUTION_RESEARCH.equals(executionMode) ? DEFAULT_LEVERAGE : leverage;
    }

    private static BigDecimal participationRate(JsonNode input, String executionMode) {
        BigDecimal rate = input.has("maxVolumeParticipationRate")
                ? decimal(input, "maxVolumeParticipationRate", null, "0", "1")
                : EXECUTION_EXECUTABLE.equals(executionMode) ? DEFAULT_PARTICIPATION_RATE : BigDecimal.ZERO;
        if (EXECUTION_RESEARCH.equals(executionMode)) return BigDecimal.ZERO;
        if (rate.signum() <= 0) {
            throw invalid("可执行验证的 maxVolumeParticipationRate 必须大于 0。");
        }
        return rate;
    }

    private static boolean bool(JsonNode input, String field, boolean fallback) {
        JsonNode node = input.get(field);
        if (node == null) return fallback;
        if (!node.isBoolean()) throw invalid(field + " 必须是布尔值。");
        return node.booleanValue();
    }

    private static long integer(JsonNode input, String field, long fallback, long minimum, long maximum) {
        JsonNode node = input.get(field);
        if (node == null) return fallback;
        if (!node.isIntegralNumber() || !node.canConvertToLong()
                || node.longValue() < minimum || node.longValue() > maximum) {
            throw invalid(field + " 必须是 " + minimum + " 至 " + maximum + " 的整数。");
        }
        return node.longValue();
    }

    private static BigDecimal decimal(JsonNode input, String field, String fallback, String min, String max) {
        JsonNode node = input.get(field);
        if (node == null && fallback == null) throw invalid("缺少 " + field + "。");
        if (node != null && (!node.isNumber() || !Double.isFinite(node.doubleValue()))) {
            throw invalid(field + " 必须是有限数值。");
        }
        BigDecimal value;
        try {
            value = node == null ? new BigDecimal(fallback) : node.decimalValue();
        } catch (RuntimeException exception) {
            throw invalid(field + " 必须是有限数值。");
        }
        if (value.compareTo(new BigDecimal(min)) < 0 || value.compareTo(new BigDecimal(max)) > 0) {
            throw invalid(field + " 必须在 " + min + " 至 " + max + " 之间。");
        }
        return value;
    }

    private static String text(JsonNode node, String fallback) {
        if (node == null && fallback != null) return fallback;
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw invalid("请输入有效的文本值。");
        }
        return node.asText();
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
