package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Lists only exact market identifiers confirmed by the public exchange catalog. */
@Service
public class CryptoInstrumentAvailabilityService {
    private static final String PATH = "/api/v5/public/instruments";
    private static final Duration CATALOG_TTL = Duration.ofMinutes(1);
    private static final Duration FAILURE_TTL = Duration.ofSeconds(5);

    private enum MarketType { SPOT, SWAP }

    private final OkxPublicClient client;
    private final Clock clock;
    private final Map<MarketType, Catalog> catalogs = new EnumMap<>(MarketType.class);

    @Autowired
    public CryptoInstrumentAvailabilityService(OkxPublicClient client) {
        this(client, Clock.systemUTC());
    }

    CryptoInstrumentAvailabilityService(OkxPublicClient client, Clock clock) {
        this.client = client;
        this.clock = clock;
        for (MarketType type : MarketType.values()) catalogs.put(type, new Catalog());
    }

    public Map<String, String> getAvailability(String rawInstIds) {
        if (rawInstIds == null || rawInstIds.length() > 32 * 40) throw invalidRequest();
        List<String> ids = List.of(rawInstIds.split(",", -1));
        if (ids.size() > 32) throw invalidRequest();
        Map<String, String> result = new LinkedHashMap<>();
        List<String> requested = ids.stream().map(CryptoMarketDataService::validateInstId).distinct().toList();
        for (String id : requested) {
            MarketType type = id.endsWith("-SWAP") ? MarketType.SWAP : MarketType.SPOT;
            Map<String, String> states = catalogs.get(type).read(type);
            result.put(id, states == null ? "unavailable" : states.getOrDefault(id, "missing"));
        }
        return result;
    }

    private static ResponseStatusException invalidRequest() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide one to 32 instrument identifiers.");
    }

    private Map<String, String> load(MarketType type) {
        JsonNode rows = client.get(PATH, Map.of("instType", type.name()));
        // An OKX catalog for a complete market must contain valid rows; a
        // malformed or empty upstream payload does not prove a pair is absent.
        if (rows == null || !rows.isArray() || rows.isEmpty()) return null;
        Map<String, String> states = new HashMap<>();
        for (JsonNode row : rows) {
            String id = row.path("instId").asText("");
            String state = row.path("state").asText("");
            if (!row.path("instId").isTextual() || id.isBlank() || !row.path("state").isTextual()
                    || !type.name().equals(row.path("instType").asText()) || state.isBlank()
                    || states.putIfAbsent(id, "live".equals(state) ? "available" : "inactive") != null) return null;
        }
        return Map.copyOf(states);
    }

    private final class Catalog {
        private Instant expiresAt = Instant.MIN;
        private Map<String, String> states;

        private synchronized Map<String, String> read(MarketType type) {
            if (clock.instant().isBefore(expiresAt)) return states;
            try {
                states = load(type);
            } catch (ResponseStatusException failure) {
                // A transport error or API error for a whole market catalog
                // is not proof that any requested instrument was delisted.
                states = null;
            }
            expiresAt = clock.instant().plus(states == null ? FAILURE_TTL : CATALOG_TTL);
            return states;
        }
    }
}
