package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpMethod;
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
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/system/llm")
public class AiConnectionsController {
    private final RestClient worker;

    public AiConnectionsController(@Value("${BTC_MONTHLY_REVIEW_URL:http://btc-monthly-review:8093}") String baseUrl) {
        var transport = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(Duration.ofSeconds(28));
        worker = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @GetMapping
    public ResponseEntity<JsonNode> settings() {
        return forward(HttpMethod.GET, "/llm", null);
    }

    @PutMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> save(@RequestBody JsonNode payload) {
        return forward(HttpMethod.PUT, "/llm", body(payload, 4096));
    }

    @PostMapping(value = "/test", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> testConnection(@RequestBody JsonNode payload) {
        return forward(HttpMethod.POST, "/llm/test", body(payload, 16000));
    }

    @PostMapping(value = "/analyze", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> analyze(@RequestBody JsonNode payload) {
        return forward(HttpMethod.POST, "/llm/analyze", body(payload, 48000));
    }

    @PostMapping(value = "/models", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> listModels(@RequestBody JsonNode payload) {
        return forward(HttpMethod.POST, "/llm/models", body(payload, 4096));
    }

    private static byte[] body(JsonNode payload, int limit) {
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > limit) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求内容过长。");
        return bytes;
    }

    private ResponseEntity<JsonNode> forward(HttpMethod method, String path, byte[] body) {
        try {
            var request = worker.method(method).uri(path);
            if (body != null) request.contentType(MediaType.APPLICATION_JSON).contentLength(body.length).body(body);
            JsonNode payload = request.retrieve().body(JsonNode.class);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(payload);
        } catch (RestClientResponseException error) {
            int status = error.getStatusCode().value();
            if (status == 400 || status == 429 || status == 502) {
                JsonNode response = error.getResponseBodyAs(JsonNode.class);
                if (response != null && response.path("detail").isTextual()) {
                    throw new ResponseStatusException(error.getStatusCode(), response.path("detail").asText());
                }
            }
            throw unavailable();
        } catch (RestClientException error) {
            throw unavailable();
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "AI 服务暂不可用，请稍后重试。");
    }
}
