package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/quant/btc-monthly-review")
public class BtcMonthlyReviewController {
    private final RestClient client;

    public BtcMonthlyReviewController(@Value("${BTC_MONTHLY_REVIEW_URL:http://btc-monthly-review:8093}") String base) {
        var transport = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(Duration.ofSeconds(5));
        client = RestClient.builder().baseUrl(base).requestFactory(factory).build();
    }

    @GetMapping
    public JsonNode latest() {
        try {
            JsonNode payload = client.get().uri("/report").retrieve().body(JsonNode.class);
            if (payload != null && payload.path("state").isObject()) return payload;
        } catch (RestClientException ignored) {
            // The research worker is isolated from the trading runtime.
        }
        throw unavailable();
    }

    @GetMapping("/settings")
    public JsonNode settings() {
        try {
            return client.get().uri("/settings").retrieve().body(JsonNode.class);
        } catch (RestClientException error) {
            throw unavailable();
        }
    }

    @PutMapping(value = "/settings", consumes = MediaType.APPLICATION_JSON_VALUE)
    public JsonNode saveSettings(@RequestBody JsonNode settings) {
        byte[] body = settings.toString().getBytes(StandardCharsets.UTF_8);
        if (body.length > 4096) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "设置内容过长。");
        try {
            return client.put().uri("/settings").contentType(MediaType.APPLICATION_JSON)
                    .contentLength(body.length).body(body).retrieve().body(JsonNode.class);
        } catch (HttpClientErrorException.BadRequest error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请检查模型 ID 和 API 密钥。");
        } catch (RestClientException error) {
            throw unavailable();
        }
    }

    @PostMapping("/run")
    public ResponseEntity<JsonNode> run() {
        try {
            JsonNode payload = client.post().uri("/run").retrieve().body(JsonNode.class);
            return ResponseEntity.accepted().body(payload);
        } catch (HttpClientErrorException.Conflict error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已有复验正在运行。");
        } catch (RestClientException error) {
            throw unavailable();
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "月度复验服务暂不可用。");
    }
}
