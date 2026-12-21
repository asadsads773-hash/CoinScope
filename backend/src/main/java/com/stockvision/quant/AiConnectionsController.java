package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/system/llm")
public class AiConnectionsController {
    private final AiGatewayService gateway;

    public AiConnectionsController(AiGatewayService gateway) {
        this.gateway = gateway;
    }

    @GetMapping
    public ResponseEntity<JsonNode> settings() {
        return ok(gateway.settings());
    }

    @PutMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> save(@RequestBody JsonNode payload) {
        ensureSize(payload, 4096, "连接设置内容过长。");
        return ok(gateway.save(payload));
    }

    @PostMapping(value = "/models", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> models(@RequestBody JsonNode payload) {
        ensureSize(payload, 4096, "模型查询内容过长。");
        return ok(gateway.models(payload));
    }

    @PostMapping(value = "/redact-preview", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> preview(@RequestBody JsonNode payload) {
        ensureSize(payload, 48000, "脱敏预览内容过长。");
        return ok(gateway.preview(payload));
    }

    @PostMapping(value = "/test", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> test(
            @RequestBody JsonNode payload, Authentication authentication,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        ensureSize(payload, 16000, "测试内容过长。");
        return ok(gateway.test(payload, actor(authentication), idempotencyKey));
    }

    @PostMapping(value = "/analyze", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> analyze(
            @RequestBody JsonNode payload, Authentication authentication,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        ensureSize(payload, 48000, "分析内容过长。");
        return ok(gateway.analyze(payload, actor(authentication), idempotencyKey));
    }

    @GetMapping("/requests")
    public ResponseEntity<JsonNode> requests(
            @RequestParam(required = false) String requestId,
            @RequestParam(defaultValue = "50") int limit) {
        return ok(gateway.requests(requestId, limit));
    }

    @GetMapping("/requests/{requestId}")
    public ResponseEntity<JsonNode> request(@PathVariable String requestId) {
        JsonNode result = gateway.requests(requestId, 1);
        if (result.path("requests").isEmpty()) {
            throw new AiGatewayException(HttpStatus.NOT_FOUND, "AI_REQUEST_NOT_FOUND",
                    "未找到对应的 AI 调用记录。", requestId, null, false);
        }
        return ok(result);
    }

    @PostMapping("/requests/{requestId}/reconcile")
    public ResponseEntity<JsonNode> reconcile(@PathVariable String requestId) {
        return ok(gateway.reconcile(requestId));
    }

    @PostMapping(value = "/internal/complete", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> internalComplete(
            @RequestBody JsonNode payload,
            @RequestHeader(value = "X-CoinScope-Internal-Token", required = false) String token) {
        ensureSize(payload, 64000, "内部 AI 请求内容过长。");
        return ok(gateway.completeInternal(payload, token));
    }

    @ExceptionHandler(AiGatewayException.class)
    public ResponseEntity<ProblemDetail> gatewayFailure(AiGatewayException error) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(error.status(), error.getMessage());
        problem.setTitle(error.status().toString());
        problem.setProperty("code", error.code());
        problem.setProperty("requestId", error.requestId());
        if (error.callStatus() != null) problem.setProperty("callStatus", error.callStatus());
        problem.setProperty("retryable", error.retryable());
        problem.setProperty("timestamp", Instant.now());
        return ResponseEntity.status(error.status())
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private static ResponseEntity<JsonNode> ok(JsonNode payload) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(payload);
    }

    private static String actor(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) return "unknown";
        return authentication.getName();
    }

    private static void ensureSize(JsonNode payload, int maximum, String message) {
        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        if (body.length > maximum) {
            throw new AiGatewayException(HttpStatus.BAD_REQUEST, "AI_REQUEST_TOO_LARGE",
                    message, null, null, false);
        }
    }
}
