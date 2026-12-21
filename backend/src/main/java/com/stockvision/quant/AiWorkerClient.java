package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

class AiWorkerClient {
    private final RestClient client;
    private final ObjectMapper mapper;
    private final String gatewayToken;
    private final int timeoutMs;

    AiWorkerClient(String baseUrl, String gatewayToken, int timeoutMs, ObjectMapper mapper) {
        this.mapper = mapper;
        this.gatewayToken = gatewayToken;
        this.timeoutMs = timeoutMs;
        var transport = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(2000, Math.max(500, timeoutMs / 4)))).build();
        var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(Duration.ofMillis(timeoutMs));
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    JsonNode settings() {
        return call(() -> request(HttpMethod.GET, "/llm", null));
    }

    JsonNode save(JsonNode payload) {
        return call(() -> request(HttpMethod.PUT, "/llm", payload));
    }

    JsonNode models(JsonNode payload) {
        return call(() -> request(HttpMethod.POST, "/llm/models", payload));
    }

    JsonNode reconcile(String requestId, String idempotencyKey) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("contractVersion", AiGatewayService.CONTRACT_VERSION);
        payload.put("requestId", requestId);
        payload.put("idempotencyKey", idempotencyKey);
        return call(() -> request(HttpMethod.POST, "/llm/reconcile", payload));
    }

    Completion complete(JsonNode payload) {
        byte[] body = bytes(payload);
        try {
            JsonNode response = client.post().uri("/llm/complete")
                    .headers(headers -> {
                        if (!gatewayToken.isBlank()) headers.set("X-CoinScope-Internal-Token", gatewayToken);
                    })
                    .contentType(MediaType.APPLICATION_JSON).contentLength(body.length).body(body)
                    .retrieve().body(JsonNode.class);
            if (response == null) {
                throw new AiWorkerFailure(HttpStatus.BAD_GATEWAY, "PROVIDER_RESPONSE_INVALID",
                        "AI 服务未返回有效内容。", true, true);
            }
            String text = response.path("text").isTextual() ? response.path("text").asText() : "";
            if (text.isBlank()) {
                throw new AiWorkerFailure(HttpStatus.BAD_GATEWAY, "PROVIDER_RESPONSE_INVALID",
                        "AI 服务未返回文本。", true, true);
            }
            AiCallLedger.UsageTokens usage = usage(response.path("usage"));
            String usageStatus = response.path("usageStatus").asText(
                    usage == null ? "MISSING" : "VALID");
            if (!java.util.Set.of("VALID", "MISSING", "INVALID").contains(usageStatus)) {
                throw new AiWorkerFailure(HttpStatus.BAD_GATEWAY, "PROVIDER_USAGE_INVALID",
                        "AI 服务返回了无法识别的用量状态。", true, true);
            }
            String providerRequestId = response.path("providerRequestId").isTextual()
                    ? trim(response.path("providerRequestId").asText(), 200) : null;
            return new Completion(response.path("model").asText(""), text, usage, usageStatus,
                    providerRequestId);
        } catch (AiWorkerFailure error) {
            throw error;
        } catch (RestClientException error) {
            throw failure(error);
        }
    }

    int providerTimeoutSeconds() {
        return Math.max(1, timeoutMs / 1000 - 1);
    }

    private JsonNode call(WorkerRequest request) {
        try {
            JsonNode result = request.execute();
            if (result == null) {
                throw new AiWorkerFailure(HttpStatus.BAD_GATEWAY, "AI_SERVICE_INVALID_RESPONSE",
                        "AI 服务返回为空。", false, false);
            }
            return result;
        } catch (AiWorkerFailure error) {
            throw error;
        } catch (RestClientException error) {
            throw failure(error);
        }
    }

    private JsonNode request(HttpMethod method, String path, JsonNode payload) {
        var request = client.method(method).uri(path)
                .headers(headers -> {
                    if (!gatewayToken.isBlank()) headers.set("X-CoinScope-Internal-Token", gatewayToken);
                });
        if (payload != null) {
            byte[] body = bytes(payload);
            request.contentType(MediaType.APPLICATION_JSON).contentLength(body.length).body(body);
        }
        return request.retrieve().body(JsonNode.class);
    }

    private AiWorkerFailure failure(RestClientException error) {
        if (error instanceof RestClientResponseException response) {
            JsonNode body = responseBody(response);
            String code = body.path("errorCode").asText(body.path("code").asText(""));
            String detail = body.path("detail").asText("AI 服务请求失败。");
            if (response.getStatusCode().value() == 400) {
                return new AiWorkerFailure(HttpStatus.BAD_REQUEST, "AI_REQUEST_INVALID",
                        detail, false, false);
            }
            return switch (code) {
                case "PROVIDER_QUOTA_EXHAUSTED" -> new AiWorkerFailure(HttpStatus.TOO_MANY_REQUESTS,
                        "AI_PROVIDER_LIMIT_EXCEEDED", "模型供应商报告日/月额度限制，后续付费调用已关闭。", false, false);
                case "AI_CONCURRENCY_LIMIT" -> new AiWorkerFailure(HttpStatus.TOO_MANY_REQUESTS,
                        code, "AI 请求正在处理，请稍后重试。", false, false);
                case "PROVIDER_TIMEOUT" -> new AiWorkerFailure(HttpStatus.GATEWAY_TIMEOUT,
                        "AI_TIMEOUT_OUTCOME_UNKNOWN", "AI 响应超时，结果与费用可能未知。", true, true);
                case "PROVIDER_AUTH" -> new AiWorkerFailure(HttpStatus.BAD_GATEWAY,
                        code, detail, false, false);
                case "PROVIDER_DISCONNECTED", "PROVIDER_UNAVAILABLE" -> new AiWorkerFailure(
                        HttpStatus.BAD_GATEWAY, code, "与模型供应商的连接中断，费用结果未知。", true, true);
                case "AI_GATEWAY_NOT_CONFIGURED" -> new AiWorkerFailure(HttpStatus.SERVICE_UNAVAILABLE,
                        code, "AI 预算网关凭据尚未配置。", false, false);
                case "AI_GATEWAY_TOKEN_INVALID" -> new AiWorkerFailure(HttpStatus.BAD_GATEWAY,
                        code, "AI 服务拒绝了内部网关凭据。", false, false);
                case "MODEL_LIST_UNSUPPORTED" -> new AiWorkerFailure(HttpStatus.BAD_GATEWAY,
                        code, "当前接口不提供模型列表，请检查 Base URL 或手填模型 ID。", false, false);
                case "AI_REQUEST_INVALID" -> new AiWorkerFailure(HttpStatus.BAD_REQUEST,
                        code, detail, false, false);
                case "AI_CONTRACT_MISMATCH", "AI_PROFILE_REVISION_MISMATCH", "AI_MODEL_MISMATCH" ->
                        new AiWorkerFailure(HttpStatus.CONFLICT, code,
                                "AI 调用契约或冻结配置不匹配，未调用模型供应商。", false, false);
                default -> {
                    boolean ambiguous = response.getStatusCode().is5xxServerError() || code.startsWith("PROVIDER_");
                    yield new AiWorkerFailure(HttpStatus.BAD_GATEWAY,
                            code.isBlank() ? "AI_WORKER_FAILED" : code,
                            ambiguous ? "AI 调用结果未知，请按请求标识核对。" : "AI 请求未完成。",
                            ambiguous, ambiguous);
                }
            };
        }
        if (error instanceof ResourceAccessException access) {
            Throwable root = rootCause(access);
            if (root instanceof HttpTimeoutException || root instanceof SocketTimeoutException
                    || containsTimeout(root.getMessage())) {
                return new AiWorkerFailure(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT_OUTCOME_UNKNOWN",
                        "AI 调用超时，结果与费用未知。", true, true);
            }
            if (root instanceof ConnectException || containsConnectionRefused(access)) {
                return new AiWorkerFailure(HttpStatus.SERVICE_UNAVAILABLE, "AI_SERVICE_UNAVAILABLE",
                        "AI 服务暂不可用，未发送模型请求。", false, true);
            }
            return new AiWorkerFailure(HttpStatus.GATEWAY_TIMEOUT, "AI_TRANSPORT_OUTCOME_UNKNOWN",
                    "AI 通信中断，结果与费用未知。", true, true);
        }
        return new AiWorkerFailure(HttpStatus.SERVICE_UNAVAILABLE, "AI_SERVICE_UNAVAILABLE",
                "AI 服务暂不可用。", false, false);
    }

    private JsonNode responseBody(RestClientResponseException error) {
        byte[] body = error.getResponseBodyAsByteArray();
        if (body == null || body.length == 0) return mapper.createObjectNode();
        try {
            return mapper.readTree(body);
        } catch (Exception ignored) {
            return mapper.createObjectNode();
        }
    }

    private byte[] bytes(JsonNode payload) {
        try {
            return mapper.writeValueAsBytes(payload);
        } catch (Exception error) {
            throw new IllegalArgumentException("AI 请求无法序列化。", error);
        }
    }

    private static AiCallLedger.UsageTokens usage(JsonNode usage) {
        if (!usage.isObject()) return null;
        Long input = nonNegativeLong(usage.get("inputTokens"));
        Long output = nonNegativeLong(usage.get("outputTokens"));
        Long total = nonNegativeLong(usage.get("totalTokens"));
        if (input == null && output == null && total == null) return null;
        return new AiCallLedger.UsageTokens(input, output, total);
    }

    private static Long nonNegativeLong(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong() || node.asLong() < 0) return null;
        return node.asLong();
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static boolean containsConnectionRefused(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ConnectException) return true;
            String message = current.getMessage();
            if (message != null && message.toLowerCase().contains("connection refused")) return true;
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return false;
    }

    private static boolean containsTimeout(String message) {
        if (message == null) return false;
        String lower = message.toLowerCase();
        return lower.contains("timed out") || lower.contains("timeout");
    }

    private static String trim(String value, int limit) {
        return value.length() <= limit ? value : value.substring(0, limit);
    }

    @FunctionalInterface
    private interface WorkerRequest {
        JsonNode execute();
    }

    record Completion(String model, String text, AiCallLedger.UsageTokens usage, String usageStatus,
                      String providerRequestId) {
    }
}
