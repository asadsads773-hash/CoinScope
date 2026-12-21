package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/quant/real")
public class QuantRealExecutionController {
    private record Preset(String template, String symbol, String bar, Map<String, Number> parameters) {}
    private static final Map<String, Preset> PRESETS = Map.of(
            "btc-4h-sma", new Preset("double-ma", "BTC-USDT-SWAP", "4H", Map.of("fast_window", 20, "slow_window", 99)),
            "xau-15m-dual-thrust", new Preset("dual-thrust", "XAU-USDT-SWAP", "15m",
                    Map.of("k1", new BigDecimal("0.4"), "k2", new BigDecimal("0.6"), "fixed_size", 1)));
    private static final Set<String> START_FIELDS = Set.of("presetId", "unitNotionalUsdt", "leverage", "confirmReal");
    private final QuantLiveService execution;
    private final ObjectMapper mapper;

    public QuantRealExecutionController(@Qualifier("quantRealLiveService") QuantLiveService execution, ObjectMapper mapper) {
        this.execution = execution;
        this.mapper = mapper;
    }

    @GetMapping(value = "/state", params = "view=summary")
    public java.util.List<QuantLiveModels.SessionSummary> summaries(@RequestHeader("X-Paper-Account") String accountId) {
        return execution.summaries(accountId);
    }

    @GetMapping("/state")
    public QuantLiveModels.State state(@RequestHeader("X-Paper-Account") String accountId) {
        return execution.state(accountId);
    }

    @PostMapping("/sessions")
    public QuantLiveModels.SessionData start(@RequestHeader("X-Paper-Account") String accountId, @RequestBody JsonNode input) {
        if (input == null || !input.isObject() || !input.path("confirmReal").isBoolean() || !input.path("confirmReal").asBoolean()) {
            throw bad("请确认启动 OKX 真钱策略。");
        }
        if (!input.path("unitNotionalUsdt").isNumber() || !input.path("leverage").isNumber()) {
            throw bad("请填写每策略单位名义金额与逐仓杠杆。");
        }
        if (!input.has("presetId")) {
            ObjectNode payload = input.deepCopy();
            payload.remove("confirmReal");
            return execution.start(accountId, payload);
        }
        input.fieldNames().forEachRemaining(key -> {
            if (!START_FIELDS.contains(key)) throw bad("实盘预设请求只接受预设标识、名义金额、逐仓杠杆和确认字段。");
        });
        Preset preset = PRESETS.get(input.path("presetId").asText());
        if (preset == null) throw bad("请选择已发布的实盘策略预设。");
        var payload = mapper.createObjectNode().put("templateId", preset.template()).put("instId", preset.symbol()).put("bar", preset.bar());
        payload.set("parameters", mapper.valueToTree(preset.parameters()));
        payload.set("unitNotionalUsdt", input.get("unitNotionalUsdt"));
        payload.set("leverage", input.get("leverage"));
        payload.set("priceTick", execution.instrument(preset.symbol()).path("tickSz"));
        return execution.start(accountId, payload);
    }

    @PostMapping("/sessions/{sessionId}/stop")
    public QuantLiveModels.SessionData stop(@RequestHeader("X-Paper-Account") String accountId, @PathVariable String sessionId) {
        return execution.stop(accountId, sessionId);
    }

    @PostMapping("/sessions/close-batch")
    public JsonNode closeBatch(@RequestHeader("X-Paper-Account") String accountId, @RequestBody JsonNode input) {
        return execution.closeBatch(accountId, input);
    }

    @PostMapping("/sessions/{sessionId}/stop-and-close")
    public JsonNode stopAndClose(@RequestHeader("X-Paper-Account") String accountId,
            @PathVariable String sessionId, @RequestBody JsonNode input) {
        return execution.stopAndClose(accountId, sessionId, input);
    }

    @PostMapping("/reconciliation/{instId}/confirm-flat")
    public QuantLiveModels.ReconciliationData confirmFlat(@RequestHeader("X-Paper-Account") String accountId, @PathVariable String instId) {
        return execution.confirmFlat(accountId, instId);
    }

    private static ResponseStatusException bad(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }
}
