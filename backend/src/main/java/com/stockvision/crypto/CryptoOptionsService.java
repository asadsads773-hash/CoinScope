package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockvision.crypto.CryptoOptionsMetrics.OptionReference;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** All reads use the public client. Missing OI coverage is never presented as a zero or a full-family sum. */
@Service
public class CryptoOptionsService {
    private static final Map<String, String> COINS = Map.of("BTC-USDT-SWAP", "BTC", "ETH-USDT-SWAP", "ETH");
    private final OkxPublicClient client;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Map<String, MetadataCache> metadataCache = new ConcurrentHashMap<>();

    @Autowired public CryptoOptionsService(OkxPublicClient client) { this(client, Clock.systemUTC()); }
    CryptoOptionsService(OkxPublicClient client, Clock clock) { this.client = client; this.clock = clock; }

    public CryptoOptionsMetrics getMetrics(String rawInstId) {
        String instId = rawInstId == null ? "" : rawInstId.trim().toUpperCase(Locale.ROOT);
        if (!COINS.containsKey(instId)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "期权指标仅支持 BTC-USDT-SWAP、ETH-USDT-SWAP 对应的 BTC、ETH 期权。");
        return cache.compute(instId, (key, existing) -> {
            Instant now = clock.instant();
            if (existing != null && now.isBefore(existing.expiresAt())
                    && fresh(Instant.parse(existing.value().updatedAt()), now)) return existing;
            CryptoOptionsMetrics value = load(key);
            String family = COINS.get(key) + "-USD";
            Instant firstExpiry = metadataCache.get(family).firstExpiry();
            // A slow public request can span settlement. Never return a family sum including just-expired contracts.
            if (!firstExpiry.isAfter(clock.instant())) {
                metadataCache.remove(family);
                value = load(key);
                firstExpiry = metadataCache.get(family).firstExpiry();
                if (!firstExpiry.isAfter(clock.instant())) throw unavailable();
            }
            // Expiring options must leave the family totals immediately, even within the normal cache TTL.
            Instant expiresAt = clock.instant().plusSeconds(30);
            if (firstExpiry.isBefore(expiresAt)) expiresAt = firstExpiry;
            return new Cached(value, expiresAt);
        }).value();
    }

    private CryptoOptionsMetrics load(String instId) {
        String coin = COINS.get(instId), family = coin + "-USD";
        List<Instrument> instruments = metadata(family);
        List<String> warnings = new ArrayList<>();
        Map<String, JsonNode> interests = Map.of(), summaries = Map.of();
        Instant interestTime = null, indexTime = null;
        BigDecimal underlying = null;
        BigDecimal contracts = null, coins = null, dollars = null;

        try {
            interests = indexedRows(client.get("/api/v5/public/open-interest", Map.of("instType", "OPTION", "instFamily", family)), family);
            boolean complete = true, completeContracts = true, completeCoins = true, completeDollars = true;
            BigDecimal sumContracts = BigDecimal.ZERO, sumCoins = BigDecimal.ZERO, sumDollars = BigDecimal.ZERO;
            for (Instrument instrument : instruments) {
                JsonNode row = interests.get(instrument.instId());
                if (row == null) { complete = false; continue; }
                Instant rowTime = returnedAt(row);
                interestTime = oldest(interestTime, rowTime);
                BigDecimal oi = amount(row, "oi"), oiCcy = amount(row, "oiCcy"), oiUsd = amount(row, "oiUsd");
                if (oi == null) completeContracts = false; else sumContracts = sumContracts.add(oi);
                if (oiCcy == null) completeCoins = false; else sumCoins = sumCoins.add(oiCcy);
                if (oiUsd == null) completeDollars = false; else sumDollars = sumDollars.add(oiUsd);
            }
            if (complete) {
                contracts = completeContracts ? sumContracts : null;
                coins = completeCoins ? sumCoins : null;
                dollars = completeDollars ? sumDollars : null;
            }
            if (!complete || !completeContracts || !completeCoins || !completeDollars) {
                warnings.add("部分未到期期权 OI 缺失，对应汇总暂不展示。");
            }
        } catch (ResponseStatusException exception) {
            interests = Map.of(); interestTime = null;
            warnings.add("期权 OI 暂不可用。");
        }

        try {
            JsonNode rows = client.get("/api/v5/market/index-tickers", Map.of("instId", family));
            if (rows == null || !rows.isArray() || rows.size() != 1 || !family.equals(rows.get(0).path("instId").asText())) throw unavailable();
            underlying = amount(rows.get(0), "idxPx");
            if (underlying == null || underlying.signum() <= 0) throw unavailable();
            indexTime = returnedAt(rows.get(0));
        } catch (ResponseStatusException exception) {
            underlying = null;
            warnings.add("标的指数价格暂不可用，平值 IV 参考暂不展示。");
        }
        try {
            summaries = indexedRows(client.get("/api/v5/public/opt-summary", Map.of("instFamily", family)), family);
        } catch (ResponseStatusException exception) {
            warnings.add("期权 IV 暂不可用。");
        }

        Instant firstExpiry = instruments.stream().map(Instrument::expiry).min(Comparator.naturalOrder()).orElseThrow(CryptoOptionsService::unavailable);
        BigDecimal strike = null;
        OptionReference call = null, put = null;
        if (underlying != null) {
            BigDecimal indexPrice = underlying;
            // Both references share the closest listed strike of the closest unexpired expiry.
            strike = instruments.stream().filter(instrument -> firstExpiry.equals(instrument.expiry()))
                    .map(Instrument::strike).distinct()
                    .min(Comparator.comparing((BigDecimal value) -> value.subtract(indexPrice).abs()).thenComparing(Comparator.naturalOrder()))
                    .orElseThrow(CryptoOptionsService::unavailable);
            for (Instrument instrument : instruments) {
                if (!firstExpiry.equals(instrument.expiry()) || strike.compareTo(instrument.strike()) != 0) continue;
                OptionReference reference = reference(instrument, interests.get(instrument.instId()), summaries.get(instrument.instId()), warnings);
                if ("C".equals(instrument.optType())) call = reference; else put = reference;
            }
            if (call == null || put == null) warnings.add("最近到期的平值期权合约不完整。");
        }
        Instant updatedAt = oldest(interestTime, indexTime);
        if (call != null && call.updatedAt() != null) updatedAt = oldest(updatedAt, Instant.parse(call.updatedAt()));
        if (put != null && put.updatedAt() != null) updatedAt = oldest(updatedAt, Instant.parse(put.updatedAt()));
        boolean hasInterest = contracts != null || coins != null || dollars != null;
        boolean hasIv = (call != null && call.markIv() != null) || (put != null && put.markIv() != null);
        if (updatedAt == null || (!hasInterest && !hasIv)) throw unavailable();
        return new CryptoOptionsMetrics(instId, coin, family, contracts, coins, dollars, instruments.size(), updatedAt.toString(), "OKX",
                firstExpiry.toString(), strike, underlying, call, put, warnings.isEmpty() ? null : String.join(" ", warnings.stream().distinct().toList()));
    }

    private List<Instrument> metadata(String family) {
        return metadataCache.compute(family, (key, existing) -> {
            Instant now = clock.instant();
            if (existing != null && now.isBefore(existing.expiresAt())) return existing;
            JsonNode rows;
            try { rows = client.get("/api/v5/public/instruments", Map.of("instType", "OPTION", "instFamily", family)); }
            catch (ResponseStatusException exception) { throw unavailable(); }
            if (rows == null || !rows.isArray()) throw unavailable();
            Map<String, Instrument> instruments = new HashMap<>();
            for (JsonNode row : rows) {
                if (!row.isObject() || !"OPTION".equals(row.path("instType").asText()) || !family.equals(row.path("instFamily").asText())) throw unavailable();
                if (!"live".equals(row.path("state").asText())) continue;
                Instant expiry = timestamp(row.path("expTime"));
                if (!expiry.isAfter(now)) continue;
                String instId = row.path("instId").asText(), type = row.path("optType").asText();
                BigDecimal strike = amount(row, "stk");
                if (!validId(instId, family) || !List.of("C", "P").contains(type) || !instId.endsWith("-" + type)
                        || strike == null || strike.signum() <= 0) throw unavailable();
                if (instruments.putIfAbsent(instId, new Instrument(instId, expiry, strike, type)) != null) throw unavailable();
            }
            if (instruments.isEmpty()) throw unavailable();
            List<Instrument> values = List.copyOf(instruments.values());
            Instant firstExpiry = values.stream().map(Instrument::expiry).min(Comparator.naturalOrder()).orElseThrow(CryptoOptionsService::unavailable);
            Instant expiresAt = now.plusSeconds(60);
            if (firstExpiry.isBefore(expiresAt)) expiresAt = firstExpiry;
            return new MetadataCache(values, firstExpiry, expiresAt);
        }).values();
    }

    private Map<String, JsonNode> indexedRows(JsonNode rows, String family) {
        if (rows == null || !rows.isArray() || rows.isEmpty()) throw unavailable();
        Map<String, JsonNode> result = new HashMap<>();
        for (JsonNode row : rows) {
            String id = row.path("instId").asText();
            if (!row.isObject() || !"OPTION".equals(row.path("instType").asText()) || !validId(id, family)
                    || row.hasNonNull("uly") && !family.equals(row.path("uly").asText())
                    || result.putIfAbsent(id, row) != null) throw unavailable();
        }
        return result;
    }

    private OptionReference reference(Instrument instrument, JsonNode interest, JsonNode summary, List<String> warnings) {
        BigDecimal mark = null, bid = null, ask = null, oi = null, coin = null, usd = null;
        Instant time = null;
        if (summary != null) {
            try {
                time = returnedAt(summary);
                mark = amount(summary, "markVol"); bid = amount(summary, "bidVol"); ask = amount(summary, "askVol");
            } catch (ResponseStatusException exception) { time = null; mark = null; bid = null; ask = null; }
        }
        if (mark == null) warnings.add("平值参考合约 IV 缺失或已过期。");
        if (interest != null) {
            try {
                Instant oiTime = returnedAt(interest);
                oi = amount(interest, "oi"); coin = amount(interest, "oiCcy"); usd = amount(interest, "oiUsd");
                time = oldest(time, oiTime);
            } catch (ResponseStatusException exception) { oi = null; coin = null; usd = null; }
        }
        return new OptionReference(instrument.instId(), mark, bid, ask, oi, coin, usd, time == null ? null : time.toString());
    }

    private Instant returnedAt(JsonNode row) {
        Instant value = timestamp(row.path("ts"));
        if (!fresh(value, clock.instant())) throw unavailable();
        return value;
    }
    private static boolean validId(String id, String family) { return id.matches(family + "-[0-9]{6}-[0-9]+(?:\\.[0-9]+)?-[CP]"); }
    private static BigDecimal amount(JsonNode row, String field) {
        JsonNode node = row.get(field);
        if (node == null || node.isNull() || node.isTextual() && node.asText().isBlank()) return null;
        if (!node.isNumber() && !node.isTextual()) throw unavailable();
        try {
            BigDecimal value = new BigDecimal(node.asText().trim());
            if (value.signum() < 0 || value.precision() > 80 || Math.abs((long) value.scale()) > 30) throw unavailable();
            return value;
        } catch (NumberFormatException exception) { throw unavailable(); }
    }
    private static Instant timestamp(JsonNode node) {
        if (!node.isTextual() && !node.isIntegralNumber() || !node.asText().matches("[0-9]{1,17}")) throw unavailable();
        try {
            long millis = Long.parseLong(node.asText());
            if (millis <= 0) throw unavailable();
            return Instant.ofEpochMilli(millis);
        } catch (RuntimeException exception) { throw unavailable(); }
    }
    private static Instant oldest(Instant first, Instant second) { return first == null ? second : second == null || first.isBefore(second) ? first : second; }
    private static boolean fresh(Instant time, Instant now) { return !time.isBefore(now.minusSeconds(120)) && !time.isAfter(now.plusSeconds(5)); }
    private static ResponseStatusException unavailable() { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OKX 期权指标暂不可用，请稍后重试。"); }
    private record Instrument(String instId, Instant expiry, BigDecimal strike, String optType) { }
    private record MetadataCache(List<Instrument> values, Instant firstExpiry, Instant expiresAt) { }
    private record Cached(CryptoOptionsMetrics value, Instant expiresAt) { }
}
