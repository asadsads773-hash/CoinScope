package com.stockvision.jin10;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 金十行情对外服务：实时报价来自 7201 网关缓存，品种清单来自官网行情墙配置。
 * 行情墙只提供代码与分组，不含价格，因此不能替代网关。
 */
public class Jin10MarketService {
    private static final Pattern VALID_CODE = Pattern.compile("[A-Za-z0-9().+$#_\\-]{1,32}");
    private static final int MAX_REQUEST_CODES = 32;

    private final Jin10Properties properties;
    private final Jin10QuoteGateway gateway;
    private final HttpClient http;
    private final ObjectMapper objectMapper;

    private volatile List<Instrument> instruments = List.of();
    private volatile long instrumentsLoadedAt;

    public Jin10MarketService(Jin10Properties properties, Jin10QuoteGateway gateway, HttpClient http,
            ObjectMapper objectMapper) {
        this.properties = properties;
        this.gateway = gateway;
        this.http = http;
        this.objectMapper = objectMapper;
    }

    /** 行情墙品种：group 为官网分组序号，primary 表示该组主推品种。 */
    public record Instrument(String code, int group, boolean primary) {
    }

    public Map<String, Object> quotes(String rawCodes) {
        List<String> requested = parseCodes(rawCodes);
        List<Jin10Quote> result = requested.isEmpty()
                ? gateway.quoteList()
                : requested.stream().map(gateway::quote).filter(java.util.Objects::nonNull).toList();
        if (!requested.isEmpty() && result.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "No Jin10 quote cached for the requested codes yet.");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", "jin10");
        payload.put("fresh", gateway.isFresh());
        payload.put("quotes", result);
        return payload;
    }

    public List<Instrument> instruments() {
        long ttl = properties.getQuoteWall().getCacheTtl().toMillis();
        if (!instruments.isEmpty() && System.currentTimeMillis() - instrumentsLoadedAt < ttl) {
            return instruments;
        }
        synchronized (this) {
            if (!instruments.isEmpty() && System.currentTimeMillis() - instrumentsLoadedAt < ttl) {
                return instruments;
            }
            instruments = fetchQuoteWall();
            instrumentsLoadedAt = System.currentTimeMillis();
            return instruments;
        }
    }

    private List<Instrument> fetchQuoteWall() {
        String url = properties.getQuoteWall().getUrl();
        if (url == null || url.isBlank()) {
            return List.of();
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", "Mozilla/5.0")
                .GET()
                .build();
        try {
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Jin10 quote wall returned HTTP " + response.statusCode());
            }
            JsonNode root = objectMapper.readTree(response.body());
            List<Instrument> parsed = new ArrayList<>();
            if (root.isArray()) {
                for (int group = 0; group < root.size(); group++) {
                    JsonNode items = root.get(group);
                    if (!items.isArray()) {
                        continue;
                    }
                    for (JsonNode item : items) {
                        String code = item.path("code").asText("");
                        if (!code.isBlank()) {
                            parsed.add(new Instrument(code, group, item.path("max").asBoolean(false)));
                        }
                    }
                }
            }
            return List.copyOf(parsed);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Jin10 quote wall request failed: " + exception.getMessage());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Jin10 quote wall request interrupted");
        }
    }

    public Map<String, Object> status() {
        Jin10QuoteGateway.Status status = gateway.status();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", status.enabled());
        payload.put("state", status.state());
        payload.put("authenticated", status.authenticated());
        payload.put("keySource", status.keySource());
        payload.put("endpoint", status.endpoint());
        payload.put("lastError", status.lastError());
        payload.put("lastQuoteAt", status.lastQuoteAt());
        payload.put("quoteCount", status.quoteCount());
        payload.put("fresh", gateway.isFresh());
        payload.put("checkedAt", Instant.now().toString());
        return payload;
    }

    private static List<String> parseCodes(String rawCodes) {
        if (rawCodes == null || rawCodes.isBlank()) {
            return List.of();
        }
        List<String> codes = new ArrayList<>();
        for (String raw : rawCodes.split(",")) {
            String code = raw.trim();
            if (code.isEmpty()) {
                continue;
            }
            if (!VALID_CODE.matcher(code).matches()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Invalid Jin10 symbol: " + code);
            }
            if (!codes.contains(code)) {
                codes.add(code);
            }
        }
        if (codes.size() > MAX_REQUEST_CODES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "At most " + MAX_REQUEST_CODES + " Jin10 symbols can be requested at once.");
        }
        return codes;
    }
}
