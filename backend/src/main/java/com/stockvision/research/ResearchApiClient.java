package com.stockvision.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Transport to the isolated 20B research job API. This client never falls back to the legacy
 * quant:8091 service and never retries a submission on its own.
 */
@Component
public class ResearchApiClient {
    static final String TOKEN_HEADER = "X-Research-Token";
    static final String SERVICE_HEADER = "X-Research-Service";

    private final RestClient client;
    private final ObjectMapper mapper;
    private final ResearchProperties properties;

    public ResearchApiClient(@Qualifier("researchRestClient") RestClient client,
            ObjectMapper mapper, ResearchProperties properties) {
        this.client = client;
        this.mapper = mapper;
        this.properties = properties;
    }

    public boolean configured() { return properties.configured(); }

    public JsonNode submit(JsonNode request) {
        return exchange(HttpMethod.POST, "/internal/v1/jobs", Map.of(), request);
    }

    public JsonNode list(String principal, String idempotencyKey, int limit) {
        return list(principal, idempotencyKey, limit, null, null, null, null);
    }

    public JsonNode list(String subject, String idempotencyKey, int limit,
            String market, String timeframe, String from, String to) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("subject", subject);
        query.put("limit", Integer.toString(limit));
        if (idempotencyKey != null && !idempotencyKey.isBlank()) query.put("idempotencyKey", idempotencyKey);
        if (market != null && !market.isBlank()) query.put("market", market);
        if (timeframe != null && !timeframe.isBlank()) query.put("timeframe", timeframe);
        if (from != null && !from.isBlank()) query.put("from", from);
        if (to != null && !to.isBlank()) query.put("to", to);
        return exchange(HttpMethod.GET, "/internal/v1/jobs", query, null);
    }

    public JsonNode job(String jobId, String principal) {
        return exchange(HttpMethod.GET, "/internal/v1/jobs/" + encode(jobId), Map.of("principal", principal), null);
    }

    public JsonNode events(String jobId, String principal, long after, int limit) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("principal", principal);
        query.put("after", Long.toString(Math.max(0, after)));
        query.put("limit", Integer.toString(limit));
        return exchange(HttpMethod.GET, "/internal/v1/jobs/" + encode(jobId) + "/events", query, null);
    }

    public JsonNode result(String jobId, String principal) {
        return exchange(HttpMethod.GET, "/internal/v1/jobs/" + encode(jobId) + "/result", Map.of(), null);
    }

    public JsonNode cancel(String jobId, JsonNode request) {
        return exchange(HttpMethod.POST, "/internal/v1/jobs/" + encode(jobId) + "/cancel", Map.of(), request);
    }

    public JsonNode status() {
        return exchange(HttpMethod.GET, "/internal/v1/status", Map.of(), null);
    }

    private JsonNode exchange(HttpMethod method, String path, Map<String, String> query, JsonNode body) {
        if (!properties.configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "研究任务服务地址未配置。");
        String uri;
        try {
            UriComponentsBuilder builder = UriComponentsBuilder.fromPath(path);
            query.forEach(builder::queryParam);
            uri = builder.build().encode().toUriString();
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "研究任务标识或查询参数无效。");
        }
        try {
            var spec = client.method(method).uri(uri)
                    .headers(headers -> {
                        if (!properties.getApiToken().isBlank()) headers.set(TOKEN_HEADER, properties.getApiToken());
                        headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
                    });
            if (body != null) {
                byte[] bytes = mapper.writeValueAsBytes(body);
                if (bytes.length > properties.getMaxSubmitBytes()) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "冻结输入超过研究服务提交大小上限。");
                }
                spec = spec.contentType(MediaType.APPLICATION_JSON).contentLength(bytes.length).body(bytes);
            }
            return spec.exchange((request, response) -> {
                int status = response.getStatusCode().value();
                byte[] bytes;
                try {
                    bytes = response.getBody().readNBytes(properties.getMaxResponseBytes() + 1);
                } catch (IOException exception) {
                    throw new ResearchApiUnavailableException("研究服务响应读取失败。", exception);
                }
                if (bytes.length > properties.getMaxResponseBytes()) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "研究服务响应超过大小上限。");
                }
                JsonNode payload = null;
                if (bytes.length > 0) {
                    try {
                        payload = mapper.readTree(bytes);
                    } catch (IOException exception) {
                        if (status >= 200 && status < 300) {
                            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "研究服务返回了无效结果。");
                        }
                    }
                }
                if (status >= 200 && status < 300) {
                    String identity = response.getHeaders().getFirst(SERVICE_HEADER);
                    if (!properties.getServiceName().equals(identity)) {
                        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "研究服务身份校验失败。");
                    }
                    if (payload == null || !payload.isObject()) {
                        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "研究服务返回了无效结果。");
                    }
                    return payload;
                }
                throw upstream(status, payload);
            });
        } catch (ResponseStatusException | ResearchApiTimeoutException | ResearchApiUnavailableException exception) {
            throw exception;
        } catch (ResourceAccessException exception) {
            if (timeout(exception)) throw new ResearchApiTimeoutException("研究服务响应超时。", exception);
            throw new ResearchApiUnavailableException("研究服务暂不可用。", exception);
        } catch (IOException exception) {
            throw new ResearchApiUnavailableException("研究服务请求序列化失败。", exception);
        } catch (RuntimeException exception) {
            throw new ResearchApiUnavailableException("研究服务暂不可用。", exception);
        }
    }

    private static RuntimeException upstream(int status, JsonNode payload) {
        String detail = detail(payload);
        if (status == 401) return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "研究服务身份校验失败。");
        if (status == 403) return new ResponseStatusException(HttpStatus.FORBIDDEN, detail == null ? "无权访问该研究任务。" : detail);
        if (status == 404) return new ResponseStatusException(HttpStatus.NOT_FOUND, detail == null ? "研究任务不存在。" : detail);
        if (status == 409) return new ResponseStatusException(HttpStatus.CONFLICT, detail == null ? "研究任务状态冲突。" : detail);
        if (status == 400 || status == 422) {
            return new ResponseStatusException(HttpStatus.valueOf(status), detail == null ? "研究任务输入无效。" : detail);
        }
        return new ResearchApiUnavailableException("研究服务返回 " + status + "。");
    }

    private static String detail(JsonNode payload) {
        if (payload == null || !payload.path("detail").isTextual()) return null;
        String value = payload.path("detail").asText("").replaceAll("[\\r\\n\\t]+", " ").trim();
        if (value.isEmpty() || value.length() > 300) return null;
        return value;
    }

    private static boolean timeout(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof SocketTimeoutException) return true;
        }
        return false;
    }

    private static String encode(String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "研究任务编号无效。");
        }
        return jobId;
    }
}
