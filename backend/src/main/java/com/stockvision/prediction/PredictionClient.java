package com.stockvision.prediction;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import java.time.Duration;
import java.util.Set;

/** Internal ML transport; user input cannot select URLs, files or Python code. */
@Component
class PredictionClient {
    private final RestClient fast;
    private final RestClient jobs;
    private volatile long healthChecked;
    private volatile boolean healthy;

    @Autowired PredictionClient(RestClient.Builder builder,
            @Value("${prediction.service-url:${PREDICTION_SERVICE_URL:http://ml-service:8000}}") String base) {
        this(rest(builder, base, 5), rest(builder, base, 180));
    }
    PredictionClient(RestClient fast, RestClient jobs) { this.fast = fast; this.jobs = jobs; }
    private static RestClient rest(RestClient.Builder builder, String base, int seconds) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2)); factory.setReadTimeout(Duration.ofSeconds(seconds));
        return builder.clone().baseUrl(base).requestFactory(factory).build();
    }
    boolean available() {
        long now = System.currentTimeMillis();
        if (now - healthChecked < 10_000) return healthy;
        synchronized (this) {
            if (now - healthChecked < 10_000) return healthy;
            try { JsonNode response = fast.get().uri("/health").retrieve().body(JsonNode.class);
                healthy = response != null && "ok".equals(response.path("status").asText());
            } catch (RuntimeException e) { healthy = false; }
            healthChecked = now; return healthy;
        }
    }
    JsonNode validate(JsonNode config) { return post("validate", config); }
    JsonNode train(JsonNode payload) { return post("train", payload); }
    JsonNode predict(JsonNode payload) { return post("predict", payload); }
    JsonNode backtest(JsonNode payload) { return post("backtest", payload); }
    private JsonNode post(String action, JsonNode payload) {
        if (!Set.of("validate","train","predict","backtest").contains(action)) throw new IllegalArgumentException();
        try {
            JsonNode response = (Set.of("train","backtest").contains(action) ? jobs : fast).post().uri("/" + action)
                    .contentType(MediaType.APPLICATION_JSON).body(payload).retrieve().body(JsonNode.class);
            if (response == null || !response.isObject()) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "预测服务返回了无效结果，请稍后重试。");
            return response;
        } catch (RestClientResponseException e) {
            int code = e.getStatusCode().value();
            if (code == 400 || code == 422) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "参数、模型版本或 K 线数据不符合预测要求，请检查配置与数据完整性。", e);
            if (code == 404) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "模型文件暂不可用，请重新训练当前策略版本。", e);
            if (code == 409) throw new ResponseStatusException(HttpStatus.CONFLICT, "模型参数与当前策略版本不匹配，请使用原版本或重新训练。", e);
            if (code == 429) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "预测服务正在处理任务，请稍后重试。", e);
            if (code == 503) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "预测服务忙或暂不可用，请稍后重试。", e);
            throw unavailable(e);
        } catch (ResponseStatusException e) { throw e; }
        catch (RuntimeException e) { throw unavailable(e); }
    }
    private static ResponseStatusException unavailable(Exception cause) { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "预测服务暂不可用，请稍后重试。", cause); }
}
