package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

/** Transport to the isolated official vn.py backtesting runtime. */
@Component
public class QuantServiceClient {
    private final RestClient client;
    private final ObjectMapper mapper;
    private RestClient drift;
    private RestClient factor;
    private RestClient research;

    public QuantServiceClient(@Qualifier("quantRestClient") RestClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    @Autowired(required = false)
    void configureDrift(@Qualifier("quantDriftRestClient") RestClient drift) { this.drift = drift; }

    @Autowired(required = false)
    void configureFactor(@Qualifier("quantFactorRestClient") RestClient factor) { this.factor = factor; }

    @Autowired(required = false)
    void configureResearch(@Qualifier("quantResearchRestClient") RestClient research) {
        this.research = research;
    }

    public JsonNode templates() {
        var result = exchange("/templates", null);
        if (drift == null || !result.path("templates").isArray()) return result;
        for (JsonNode item : result.path("templates")) if (isDrift(item.path("id").asText())) return result;
        try {
            for (JsonNode item : exchange(drift, "/templates", null).path("templates")) {
                if (isDrift(item.path("id").asText())) {
                    var copy = (com.fasterxml.jackson.databind.node.ObjectNode) result.deepCopy();
                    copy.withArray("templates").add(item);
                    return copy;
                }
            }
        } catch (ResponseStatusException ignored) {
            // A separate demo runtime should not block the existing strategy catalog.
        }
        return result;
    }
    public JsonNode backtest(JsonNode request) { return strategyExchange("/backtests", request); }
    /** Item 23 uses an isolated optional compute runtime; default wiring falls back to the original quant URL. */
    public JsonNode researchBacktest(JsonNode request) {
        return exchange(research == null ? client : research, "/backtests", request);
    }
    public JsonNode research(JsonNode request) { return exchange("/research", request); }
    public JsonNode factorScan(JsonNode request) { return exchange(factor == null ? client : factor, "/factors/scan", request); }
    public JsonNode factorSearch(JsonNode request) { return exchange(factor == null ? client : factor, "/factors/search", request); }
    public JsonNode fusionExperiment(JsonNode request) { return exchange(client, "/factors/fusion", request); }
    public JsonNode robustness(JsonNode request) { return strategyExchange("/robustness", request); }
    public JsonNode outOfSample(JsonNode request) { return exchange("/robustness/oos", request); }
    public JsonNode candidates(JsonNode request) {
        for (JsonNode entry : request.path("cases")) {
            if (isDrift(entry.path("templateId").asText())) return exchange(driftClient(), "/candidates", request);
        }
        return exchange("/candidates", request);
    }
    public JsonNode competition(JsonNode request) { return exchange("/competition", request); }
    public JsonNode breakoutEvents(JsonNode request) { return exchange("/breakout-events", request); }
    public JsonNode liveState(String sessionId) {
        return exchange("/live/sessions/" + java.util.UUID.fromString(sessionId), null);
    }
    public JsonNode live(String action, JsonNode request) {
        if (!java.util.Set.of("start", "step", "ack", "stop").contains(action)) throw new IllegalArgumentException("Unknown live action");
        return exchange("/live/" + action, request);
    }

    JsonNode liveDrift(String action, JsonNode request) {
        return exchange(driftClient(), "/live/" + action, request);
    }

    JsonNode driftLiveState(String sessionId) {
        return exchange(driftClient(), "/live/sessions/" + java.util.UUID.fromString(sessionId), null);
    }

    private static boolean isDrift(String template) { return QuantBacktestRequest.BTC_DRIFT.equals(template); }

    private RestClient driftClient() {
        return drift == null ? client : drift;
    }

    private JsonNode strategyExchange(String path, JsonNode request) {
        return exchange(isDrift(request.path("templateId").asText()) ? driftClient() : client, path, request);
    }

    private JsonNode exchange(String path, JsonNode request) {
        return exchange(client, path, request);
    }

    private JsonNode exchange(RestClient transport, String path, JsonNode request) {
        try {
            byte[] body = request == null ? null : mapper.writeValueAsBytes(request);
            JsonNode response = request == null
                    ? transport.get().uri(path).retrieve().body(JsonNode.class)
                    : transport.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                            .contentLength(body.length).body(body).retrieve().body(JsonNode.class);
            if (response == null || !response.isObject()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回了无效结果，请稍后重试。");
            }
            return response;
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (RestClientResponseException exception) {
            int status = exception.getStatusCode().value();
            if (request == null && path.startsWith("/live/sessions/") && (status == 429 || status >= 500)) {
                throw new com.stockvision.common.TransientReadException("策略上下文暂时不可读，等待恢复核对。");
            }
            if (status == 400 || status == 422 || status == 429 || (path.startsWith("/live/") && status == 404)) {
                String detail = status == 429 ? "量化回测正在运行，请稍后重试。"
                        : "策略参数或回测数据不满足模板要求，请调整后重试。";
                try {
                    JsonNode payload = mapper.readTree(exception.getResponseBodyAsString());
                    if (payload.path("detail").isTextual() && !payload.path("detail").asText().isBlank()) {
                        detail = payload.path("detail").asText();
                    }
                } catch (Exception ignored) { /* Never expose an upstream HTML/error body. */ }
                throw new ResponseStatusException(exception.getStatusCode(), detail);
            }
            throw unavailable(exception);
        } catch (Exception exception) {
            if (request == null && path.startsWith("/live/sessions/")) {
                throw new com.stockvision.common.TransientReadException("策略上下文读取失败，等待恢复核对。");
            }
            throw unavailable(exception);
        }
    }

    private static ResponseStatusException unavailable(Exception cause) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "量化回测服务暂不可用，请确认 quant 服务已启动后重试。", cause);
    }
}
