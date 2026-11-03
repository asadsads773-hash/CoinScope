package com.stockvision.crypto;

import java.util.Map;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

/** Shared transport for public market endpoints; credentials are not required. */
@Component
public class OkxPublicClient {
    private final RestClient client;

    public OkxPublicClient(RestClient okxRestClient) {
        this.client = okxRestClient;
    }

    public JsonNode get(String path, Map<String, String> query) {
        try {
            JsonNode payload = client.get().uri(builder -> {
                var uri = builder.path(path);
                query.forEach(uri::queryParam);
                return uri.build();
            }).retrieve().body(JsonNode.class);
            if (payload == null) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Market data service returned an empty response.");
            String code = payload.path("code").asText();
            if (!"0".equals(code)) {
                if ("50011".equals(code)) throw new com.stockvision.common.TransientReadException("OKX 行情读取限频，等待自动重试。");
                throw new ResponseStatusException("51001".equals(code) ? HttpStatus.NOT_FOUND : HttpStatus.BAD_GATEWAY,
                        "Market data request failed (code " + code + "). Check the pair and service availability.");
            }
            JsonNode data = payload.path("data");
            if (!data.isArray()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Market data service returned an invalid data array.");
            }
            return data;
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (org.springframework.web.client.ResourceAccessException | org.springframework.web.client.HttpServerErrorException exception) {
            throw new com.stockvision.common.TransientReadException("OKX 行情网络读取暂时失败，等待自动重试。");
        } catch (org.springframework.web.client.HttpClientErrorException.TooManyRequests exception) {
            throw new com.stockvision.common.TransientReadException("OKX 行情读取限频，等待自动重试。");
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not reach the market data service. Check network access.");
        }
    }
}
