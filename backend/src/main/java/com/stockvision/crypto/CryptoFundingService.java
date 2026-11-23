package com.stockvision.crypto;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import com.fasterxml.jackson.databind.JsonNode;
import com.stockvision.storage.MarketHistoryLifecycle;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class CryptoFundingService {
    private final OkxPublicClient client;
    private final CryptoFundingObservationRepository repository;
    private final Clock clock;
    private final MarketHistoryLifecycle lifecycle;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    @Autowired
    public CryptoFundingService(OkxPublicClient client, CryptoFundingObservationRepository repository, MarketHistoryLifecycle lifecycle) {
        this(client, repository, lifecycle, Clock.systemUTC());
    }

    CryptoFundingService(OkxPublicClient client, CryptoFundingObservationRepository repository, MarketHistoryLifecycle lifecycle, Clock clock) {
        this.client = client;
        this.repository = repository;
        this.clock = clock;
        this.lifecycle = lifecycle;
    }

    public FundingRate getRate(String rawInstId) {
        String instId = CryptoMarketDataService.validateInstId(rawInstId);
        if (!instId.endsWith("-SWAP")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Funding rates apply to perpetual contracts only.");
        return cache.compute(instId, (key, cached) -> {
            long generation = lifecycle.generation(key);
            Cached previous = cached != null && cached.generation() == generation ? cached : null;
            Instant now = clock.instant();
            if (previous != null && previous.fetchedAt().plusSeconds(30).isAfter(now)
                    && (previous.rate().stale() || !Instant.parse(previous.rate().datetime()).isBefore(now.minusSeconds(120)))) return previous;
            try {
                JsonNode data = client.get("/api/v5/public/funding-rate", Map.of("instId", key));
                if (data != null && data.isArray() && data.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Funding rate is unavailable for this contract.");
                if (data == null || !data.isArray() || data.size() != 1 || !data.get(0).isObject()) throw unavailable();
                JsonNode row = data.get(0);
                if (!key.equals(row.path("instId").asText()) || !"SWAP".equals(row.path("instType").asText())) throw unavailable();
                BigDecimal rate = decimal(row, "fundingRate");
                if (rate == null) throw unavailable();
                String datetime = timestamp(row, "ts");
                if (datetime == null) throw unavailable();
                Instant observedAt = Instant.parse(datetime);
                if (observedAt.isAfter(clock.instant().plusSeconds(5))
                        || previous != null && observedAt.isBefore(Instant.parse(previous.rate().datetime()))) throw unavailable();
                BigDecimal minimum = decimal(row, "minFundingRate"), maximum = decimal(row, "maxFundingRate");
                if (minimum != null && maximum != null && minimum.compareTo(maximum) > 0
                        || minimum != null && rate.compareTo(minimum) < 0 || maximum != null && rate.compareTo(maximum) > 0) throw unavailable();
                String fundingTime = timestamp(row, "fundingTime"), nextFundingTime = timestamp(row, "nextFundingTime");
                if (fundingTime != null && nextFundingTime != null
                        && !Instant.parse(nextFundingTime).isAfter(Instant.parse(fundingTime))) throw unavailable();
                String state = optionalText(row, "settState");
                if (state != null && !"processing".equals(state) && !"settled".equals(state)) throw unavailable();
                boolean stale = observedAt.isBefore(clock.instant().minusSeconds(120));
                FundingRate result = new FundingRate(key, rate, decimal(row, "settFundingRate"), state,
                        fundingTime, nextFundingTime, datetime, stale,
                        stale ? "资金费率时间较旧，请等待刷新。" : null);
                lifecycle.whenActive(key, () -> {
                    if (lifecycle.generation(key) == generation) repository.save(new CryptoFundingObservation(result));
                });
                return new Cached(result, clock.instant(), generation);
            } catch (ResponseStatusException exception) {
                // Saved observations remain explicitly stale when the provider is unavailable.
                if (lifecycle.phase(key) != MarketHistoryLifecycle.Phase.ACTIVE)
                    throw exception.getStatusCode().value() == 404 ? exception : unavailable();
                FundingRate saved = repository.findFirstByInstIdOrderByObservedAtDesc(key)
                        .map(value -> value.toRate(true, "资金费率暂不可用，显示已保存费率。"))
                        .orElseThrow(() -> exception.getStatusCode().value() == 404 ? exception : unavailable());
                return new Cached(saved, clock.instant(), generation);
            }
        }).rate();
    }

    private static BigDecimal decimal(JsonNode row, String field) {
        JsonNode node = row.get(field);
        if (node == null || node.isNull() || node.isTextual() && node.asText().isBlank()) return null;
        if (!node.isTextual() && !node.isNumber()) throw unavailable();
        try {
            BigDecimal value = new BigDecimal(node.asText().trim());
            // Funding is a signed ratio. Bound numeric representations to protect storage and serialization.
            if (value.precision() > 36 || Math.abs((long) value.scale()) > 30 || value.abs().compareTo(BigDecimal.ONE) > 0) throw unavailable();
            return value;
        } catch (NumberFormatException exception) { throw unavailable(); }
    }

    private static String timestamp(JsonNode row, String field) {
        try {
            JsonNode node = row.get(field);
            if (node == null || node.isNull() || node.isTextual() && node.asText().isBlank()) return null;
            if ((!node.isTextual() && !node.isIntegralNumber()) || !node.asText().matches("[0-9]{1,17}")) throw unavailable();
            long value = Long.parseLong(node.asText());
            if (value <= 0) throw unavailable();
            return Instant.ofEpochMilli(value).toString();
        } catch (RuntimeException exception) { throw unavailable(); }
    }

    private static String optionalText(JsonNode row, String field) {
        JsonNode node = row.get(field);
        if (node == null || node.isNull() || node.isTextual() && node.asText().isBlank()) return null;
        if (!node.isTextual()) throw unavailable();
        return node.asText().trim();
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OKX 资金费率数据暂不可用，请稍后重试。");
    }

    private record Cached(FundingRate rate, Instant fetchedAt, long generation) { }
}
