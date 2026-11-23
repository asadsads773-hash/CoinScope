package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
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

    public QuantServiceClient(@Qualifier("quantRestClient") RestClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public JsonNode templates() { return exchange("/templates", null); }
    public JsonNode backtest(JsonNode request) { return exchange("/backtests", request); }
    public JsonNode research(JsonNode request) { return exchange("/research", request); }
    public JsonNode robustness(JsonNode request) { return exchange("/robustness", request); }
    public JsonNode liveState(String sessionId) {
        return exchange("/live/sessions/" + java.util.UUID.fromString(sessionId), null);
    }
    public JsonNode live(String action, JsonNode request) {
        if (!java.util.Set.of("start", "step", "ack", "stop").contains(action)) throw new IllegalArgumentException("Unknown live action");
        return exchange("/live/" + action, request);
    }

    private JsonNode exchange(String path, JsonNode request) {
        try {
            byte[] body = request == null ? null : mapper.writeValueAsBytes(request);
            JsonNode response = request == null
                    ? client.get().uri(path).retrieve().body(JsonNode.class)
                    : client.post().uri(path).contentType(MediaType.APPLICATION_JSON)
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
