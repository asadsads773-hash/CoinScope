package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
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
}
