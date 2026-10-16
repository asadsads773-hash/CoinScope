package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Credential-free market OI, isolated from strategy execution and account positions. */
@Service
public class CryptoOpenInterestService {
    private static final Map<String, String> SYMBOLS = Map.of("BTC-USDT-SWAP", "BTC", "ETH-USDT-SWAP", "ETH");
    private static final String PATH = "/api/v5/public/open-interest";
    private final OkxPublicClient client;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    @Autowired
    public CryptoOpenInterestService(OkxPublicClient client) { this(client, Clock.systemUTC()); }
    CryptoOpenInterestService(OkxPublicClient client, Clock clock) { this.client = client; this.clock = clock; }

    public CryptoOpenInterest getOpenInterest(String rawInstId) {
        String instId = rawInstId == null ? "" : rawInstId.trim().toUpperCase(Locale.ROOT);
        if (!SYMBOLS.containsKey(instId)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "未平仓合约量仅支持 BTC-USDT-SWAP、ETH-USDT-SWAP 永续合约。");
        // compute serializes requests for the same instrument without blocking the other market.
        Cached current = cache.compute(instId, (key, existing) -> {
            Instant now = clock.instant();
            if (existing != null && now.isBefore(existing.expiresAt()) && fresh(existing.returnedAt(), now)) return existing;
            CryptoOpenInterest loaded = load(key);
            Instant returnedAt = Instant.parse(loaded.updatedAt());
            if (existing != null && returnedAt.isBefore(existing.returnedAt())) {
                throw unavailable("OKX 未平仓合约量返回时间倒退，请稍后重试。");
            }
            return new Cached(loaded, returnedAt, clock.instant().plusSeconds(10));
        });
        return current.value();
    }

    private CryptoOpenInterest load(String instId) {
        JsonNode data;
        try { data = client.get(PATH, Map.of("instType", "SWAP", "instId", instId)); }
        catch (ResponseStatusException exception) { throw unavailable("OKX 未平仓合约量暂不可用，请稍后重试。"); }
        if (data == null || !data.isArray() || data.size() != 1 || !data.get(0).isObject()) {
            throw unavailable("OKX 未平仓合约量响应无效，请稍后重试。");
        }
        JsonNode row = data.get(0);
        if (!"SWAP".equals(row.path("instType").asText()) || !instId.equals(row.path("instId").asText())) {
            throw unavailable("OKX 未平仓合约量品种与请求不一致。");
        }
        Instant returnedAt = timestamp(row.path("ts"));
        if (!fresh(returnedAt, clock.instant())) throw unavailable("OKX 未平仓合约量数据已过期或时间无效，请稍后重试。");
        return new CryptoOpenInterest(instId, amount(row, "oi"), amount(row, "oiCcy"), SYMBOLS.get(instId),
                amount(row, "oiUsd"), returnedAt.toString(), "OKX");
    }

    private static BigDecimal amount(JsonNode row, String field) {
        JsonNode node = row.get(field);
        if (node == null || node.isNull()) return null;
        if (!node.isNumber() && !node.isTextual()) throw unavailable("OKX 未平仓合约量的 " + field + " 数值无效。");
        String text = node.asText().trim();
        if (text.isEmpty()) return null;
        try {
            BigDecimal value = new BigDecimal(text);
            if (value.signum() < 0 || value.precision() > 80 || Math.abs((long) value.scale()) > 30) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException exception) {
            throw unavailable("OKX 未平仓合约量的 " + field + " 数值无效。");
        }
    }
    private static Instant timestamp(JsonNode node) {
        if (!node.isTextual() && !node.isIntegralNumber()) throw unavailable("OKX 未平仓合约量时间无效。");
        String value = node.asText();
        if (!value.matches("[0-9]{1,17}")) throw unavailable("OKX 未平仓合约量时间无效。");
        try {
            long millis = Long.parseLong(value);
            if (millis <= 0) throw new NumberFormatException();
            return Instant.ofEpochMilli(millis);
        } catch (RuntimeException exception) { throw unavailable("OKX 未平仓合约量时间无效。"); }
    }
    private static boolean fresh(Instant time, Instant now) { return !time.isBefore(now.minusSeconds(120)) && !time.isAfter(now.plusSeconds(5)); }
    private static ResponseStatusException unavailable(String detail) { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, detail); }
    private record Cached(CryptoOpenInterest value, Instant returnedAt, Instant expiresAt) { }
}
