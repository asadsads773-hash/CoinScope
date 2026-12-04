package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Read-only historical evaluation. Uses public specifications, never private account or order APIs. */
@Service
public class QuantRobustnessService {
    private final QuantTradingService history;
    private final OKXDemoGateway market;
    private final QuantServiceClient runtime;
    private final ObjectMapper mapper;
    private final Semaphore comparison = new Semaphore(1);

    public QuantRobustnessService(QuantTradingService history, OKXDemoGateway market,
            QuantServiceClient runtime, ObjectMapper mapper) {
        this.history = history;
        this.market = market;
        this.runtime = runtime;
        this.mapper = mapper;
    }

    public JsonNode evaluate(JsonNode input) {
        QuantRobustnessRequest request = QuantRobustnessRequest.parse(input, mapper);
        QuantBacktestRequest settings = request.history();
        JsonNode instrument = market.instrument(settings.instId());
        validateInstrument(settings.instId(), instrument, request.unitVolume());
        ObjectNode payload = history.prepareRobustnessHistory(settings);
        payload.put("unitVolume", request.unitVolume()).put("slippageBps", request.slippageBps())
                .put("priceTick", instrument.path("tickSz").decimalValue());
        payload.set("instrument", instrument.deepCopy());
        JsonNode raw = runtime.robustness(payload);
        if (raw == null || !raw.isObject()
                || !settings.templateId().equals(raw.path("templateId").asText())
                || !settings.instId().equals(raw.path("instId").asText())
                || !settings.bar().equals(raw.path("bar").asText())) {
            throw upstream("量化服务返回了不匹配的稳健性验证结果。");
        }
        ObjectNode result = raw.deepCopy();
        result.put("executionMode", "research");
        for (String key : new String[]{"dataSource", "actualBars", "dataRange", "dataWarning"}) {
            if (payload.has(key)) result.set(key, payload.get(key).deepCopy());
        }
        return result;
    }

    public JsonNode compare(JsonNode input) {
        if (input == null || !input.isObject()) throw bad("复测请求必须为 JSON 对象。");
        var common = mapper.createObjectNode();
        var commonFields = Set.of("instId", "bar", "bars", "capital", "rate", "slippageBps", "unitVolume");
        input.fields().forEachRemaining(entry -> {
            if (commonFields.contains(entry.getKey())) common.set(entry.getKey(), entry.getValue());
            else if (!Set.of("cases", "includeFunding", "breakoutWindow").contains(entry.getKey()))
                throw bad("不支持的复测字段：" + entry.getKey());
        });
        JsonNode cases = input.path("cases");
        if (!cases.isArray() || cases.isEmpty() || cases.size() > 15)
            throw bad("请选择 1 至 15 套策略。");
        if (!input.path("includeFunding").isBoolean()) throw bad("请选择资金费口径。");
        boolean includeFunding = input.path("includeFunding").booleanValue();
        var selected = mapper.createArrayNode();
        var ids = new HashSet<String>();
        QuantRobustnessRequest first = null;
        int warmup = 0;
        for (JsonNode item : cases) {
            if (!item.isObject() || !item.path("templateId").isTextual() || item.size() > 2
                    || item.size() == 2 && !item.has("parameters"))
                throw bad("复测策略需要提供模板和对应参数。");
            ObjectNode request = common.deepCopy().put("templateId", item.path("templateId").textValue());
            if (item.has("parameters")) request.set("parameters", item.get("parameters"));
            QuantRobustnessRequest parsed = QuantRobustnessRequest.parse(request, mapper);
            QuantBacktestRequest settings = parsed.history();
            QuantStrategyAvailability.requireSelectable(settings);
            if (!ids.add(settings.templateId())) throw bad("复测策略不能重复。");
            if (first == null) first = parsed;
            warmup = Math.max(warmup, QuantBacktestRequest.warmupBars(settings.templateId(), settings.bar()));
            selected.addObject().put("templateId", settings.templateId()).set("parameters", settings.payload().get("parameters"));
        }
        JsonNode breakout = input.get("breakoutWindow");
        if (breakout != null && (!breakout.isIntegralNumber() || !breakout.canConvertToInt()
                || breakout.intValue() < 2 || breakout.intValue() > 99 || !ids.contains("double-ma")))
            throw bad("突破因子需选择双均线策略，突破周期应为 2 至 99 根。");
        QuantBacktestRequest settings = first.history();
        if (includeFunding && (settings.bars() - warmup) * settings.intervalMillis() > Duration.ofDays(88).toMillis())
            throw bad("含历史资金费的交易区间最多 88 天，请减少 K 线数量。");
        if (!comparison.tryAcquire())
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "已有候选策略复测正在运行。");
        try {
            JsonNode instrument = market.instrument(settings.instId());
            validateInstrument(settings.instId(), instrument, first.unitVolume());
            ObjectNode payload = history.prepareRobustnessHistory(settings);
            payload.put("unitVolume", first.unitVolume()).put("slippageBps", first.slippageBps());
            payload.set("instrument", instrument);
            payload.set("cases", selected);
            if (breakout != null) payload.set("breakoutWindow", breakout);
            if (includeFunding) {
                JsonNode candles = payload.get("candles");
                long start = Instant.parse(candles.get(warmup).path("datetime").asText()).toEpochMilli();
                long end = Instant.parse(candles.get(candles.size() - 1).path("datetime").asText()).toEpochMilli()
                        + settings.intervalMillis();
                payload.set("funding", market.fundingHistory(settings.instId(), start, end));
            }
            JsonNode raw = runtime.candidates(payload);
            if (raw == null || !raw.isObject() || !settings.instId().equals(raw.path("instId").asText())
                    || !settings.bar().equals(raw.path("bar").asText()) || !raw.path("cases").isArray()
                    || raw.path("cases").size() != ids.size() + (breakout == null ? 0 : 1)) {
                throw upstream("量化服务返回的候选策略结果不完整或不匹配。");
            }
            ObjectNode result = raw.deepCopy();
            result.put("includesFunding", includeFunding)
                    .put("dataSource", payload.path("dataSource").asText())
                    .put("unitVolume", first.unitVolume())
                    .put("costBps", settings.payload().path("rate").decimalValue().movePointRight(4).add(first.slippageBps()));
            if (payload.has("dataWarning")) result.set("dataWarning", payload.get("dataWarning"));
            return result;
        } finally {
            comparison.release();
        }
    }

    private static void validateInstrument(String instId, JsonNode spec, BigDecimal unit) {
        if (spec == null || !spec.isObject() || !instId.equals(spec.path("instId").asText())
                || !"linear".equals(spec.path("ctType").asText())
                || !"USDT".equals(spec.path("settleCcy").asText())
                || !instId.substring(0, instId.indexOf('-')).equals(spec.path("ctValCcy").asText())) {
            throw upstream("公开合约规格与所选 USDT 线性合约不匹配。");
        }
        if (!"live".equals(spec.path("state").asText())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "所选 OKX 合约当前不可交易，暂不能验证。");
        }
        for (String key : new String[]{"ctVal", "tickSz", "lotSz", "minSz"}) {
            JsonNode value = spec.path(key);
            BigDecimal maximum = new BigDecimal("tickSz".equals(key) ? "10000" : "ctVal".equals(key) ? "1000000000000" : "100");
            if (!value.isNumber() || !Double.isFinite(value.doubleValue())
                    || value.decimalValue().compareTo(new BigDecimal("0.00000001")) < 0
                    || value.decimalValue().compareTo(maximum) > 0) {
                throw upstream("公开合约规格缺少有效的面值、精度或最小张数。");
            }
        }
        if (unit.compareTo(spec.path("minSz").decimalValue()) < 0
                || unit.remainder(spec.path("lotSz").decimalValue()).signum() != 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每策略单位张数必须满足所选合约的最小张数和数量步长。");
        }
    }

    private static ResponseStatusException upstream(String message) {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, message);
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
