package com.stockvision.crypto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Public research metrics, independent of private account data and strategy execution. */
@Service
public class CryptoAnalyticsService {
    private static final Map<String, String> SYMBOLS = Map.of("BTC-USDT-SWAP", "BTC", "ETH-USDT-SWAP", "ETH");
    private static final int DEPTH = 20;
    private final OkxPublicClient client;
    private final CryptoTurnoverService turnoverService;
    private final Clock clock;
    private final Map<String, Cached<LongShortRatio>> ratios = new ConcurrentHashMap<>();
    private final Map<String, Cached<Basis>> bases = new ConcurrentHashMap<>();
    private final Map<String, Cached<OrderBookImbalance>> books = new ConcurrentHashMap<>();
    private final Map<String, Cached<Volume>> volumes = new ConcurrentHashMap<>();

    @Autowired
    public CryptoAnalyticsService(OkxPublicClient client, CryptoTurnoverService turnoverService) {
        this(client, turnoverService, Clock.systemUTC());
    }
    CryptoAnalyticsService(OkxPublicClient client, CryptoTurnoverService turnoverService, Clock clock) {
        this.client = client; this.turnoverService = turnoverService; this.clock = clock;
    }

    public LongShortRatio getLongShortRatio(String rawInstId) {
        String instId = instrument(rawInstId);
        return cached(ratios, instId, 60, 1200, () -> {
            JsonNode rows = get("/api/v5/rubik/stat/contracts/long-short-account-ratio",
                    Map.of("ccy", SYMBOLS.get(instId), "period", "5m"));
            if (rows == null || !rows.isArray() || rows.isEmpty()) throw unavailable("OKX 多空人数比数据暂不可用。");
            Instant latest = null; BigDecimal ratio = null;
            for (JsonNode row : rows) {
                if (!row.isArray() || row.size() != 2) throw unavailable("OKX 多空人数比响应无效。");
                Instant at = timestamp(row.get(0));
                BigDecimal value = amount(row.get(1), "多空人数比", false, true);
                if (latest == null || at.isAfter(latest)) { latest = at; ratio = value; }
                else if (at.equals(latest) && value.compareTo(ratio) != 0) throw unavailable("OKX 多空人数比响应冲突。");
            }
            requireFresh(latest, 1200);
            return new LongShortRatio(instId, SYMBOLS.get(instId), ratio, "5m", latest.toString(), "OKX");
        });
    }

    public Basis getBasis(String rawInstId) {
        String instId = instrument(rawInstId);
        return cached(bases, instId, 10, 120, () -> {
            String spotInstId = SYMBOLS.get(instId) + "-USDT";
            JsonNode spot = ticker(spotInstId, "SPOT");
            JsonNode swap = ticker(instId, "SWAP");
            Instant spotTime = timestamp(spot.path("ts")), swapTime = timestamp(swap.path("ts"));
            if (Duration.between(spotTime, swapTime).abs().compareTo(Duration.ofSeconds(30)) > 0) {
                throw unavailable("OKX 现货与永续价格时间差过大，请稍后重试。");
            }
            BigDecimal spotPrice = amount(spot.get("last"), "现货价格", true, true);
            BigDecimal swapPrice = amount(swap.get("last"), "永续价格", true, true);
            BigDecimal difference = swapPrice.subtract(spotPrice);
            BigDecimal percent = difference.multiply(BigDecimal.valueOf(100)).divide(spotPrice, 16, RoundingMode.HALF_UP);
            Instant at = spotTime.isBefore(swapTime) ? spotTime : swapTime;
            return new Basis(instId, spotInstId, spotPrice, swapPrice, difference, percent, at.toString(), "OKX");
        });
    }

    public OrderBookImbalance getOrderBookImbalance(String rawInstId) {
        String instId = instrument(rawInstId);
        return cached(books, instId, 10, 120, () -> {
            JsonNode row = single(get("/api/v5/market/books", Map.of("instId", instId, "sz", Integer.toString(DEPTH))));
            // The official REST book has no instId field; a supplied field must still match.
            if (row.has("instId") && !instId.equals(row.path("instId").asText())) throw unavailable("OKX 订单簿品种与请求不一致。");
            Instant at = timestamp(row.path("ts")); requireFresh(at, 120);
            BigDecimal bidSize = bookSize(row.get("bids"), true), askSize = bookSize(row.get("asks"), false);
            BigDecimal total = bidSize.add(askSize);
            BigDecimal imbalance = total.signum() == 0 ? null : bidSize.subtract(askSize).divide(total, 16, RoundingMode.HALF_UP);
            return new OrderBookImbalance(instId, DEPTH, bidSize, askSize, imbalance, at.toString(), "OKX");
        });
    }

    public Volume getVolume(String rawInstId) {
        String instId = instrument(rawInstId);
        return cached(volumes, instId, 10, 120, () -> {
            JsonNode row = ticker(instId, "SWAP");
            Instant at = timestamp(row.path("ts"));
            BigDecimal contracts = amount(row.get("vol24h"), "合约成交量", false, false);
            BigDecimal coin = amount(row.get("volCcy24h"), "币数量成交量", false, false);
            BigDecimal turnover = null; boolean complete = false, stale = true;
            String warning = "分钟成交额暂不可用，请稍后重试。", windowStart = null, windowEnd = null;
            try {
                CryptoTurnoverService.Turnover value = turnoverService.getTurnover(instId);
                if (value == null || !instId.equals(value.instId()) || !"USDT".equals(value.quoteCcy())) throw new IllegalArgumentException();
                // The existing service sums 1,440 actual one-minute quote-volume buckets,
                // including the current bucket, which may still be accumulating trades.
                // Preserve its completeness/stale metadata instead of estimating with last price.
                if (value.turnover24h() != null && value.turnover24h().signum() < 0) throw new IllegalArgumentException();
                complete = value.complete() && value.turnover24h() != null;
                turnover = complete ? value.turnover24h() : null;
                windowStart = value.windowStart(); windowEnd = value.windowEnd();
                stale = value.stale() || windowEnd == null || !fresh(Instant.parse(windowEnd), clock.instant(), 120);
                warning = value.warning();
                if (!complete && (warning == null || warning.isBlank())) warning = "分钟成交额数据尚未完整，等待补齐后显示。";
                else if (stale && (warning == null || warning.isBlank())) warning = "分钟成交额数据已过期，等待刷新。";
            } catch (RuntimeException exception) {
                turnover = null; complete = false; stale = true; windowStart = null; windowEnd = null;
                warning = "分钟成交额暂不可用，请稍后重试。";
            }
            return new Volume(instId, SYMBOLS.get(instId), contracts, coin, turnover, "USDT", complete, stale,
                    warning, windowStart, windowEnd, at.toString(), "OKX");
        });
    }

    private JsonNode ticker(String instId, String instType) {
        JsonNode row = single(get("/api/v5/market/ticker", Map.of("instId", instId)));
        if (!instId.equals(row.path("instId").asText()) || !instType.equals(row.path("instType").asText())) {
            throw unavailable("OKX 行情品种与请求不一致。");
        }
        requireFresh(timestamp(row.path("ts")), 120);
        return row;
    }
    private JsonNode get(String path, Map<String, String> query) {
        try { return client.get(path, query); }
        catch (RuntimeException exception) { throw unavailable("OKX 公开行情暂不可用，请稍后重试。"); }
    }
    private static JsonNode single(JsonNode data) {
        if (data == null || !data.isArray() || data.size() != 1 || !data.get(0).isObject()) throw unavailable("OKX 公开行情响应无效。");
        return data.get(0);
    }
    private static BigDecimal bookSize(JsonNode levels, boolean bids) {
        if (levels == null || !levels.isArray()) throw unavailable("OKX 订单簿档位无效。");
        BigDecimal total = BigDecimal.ZERO, previous = null;
        for (int i = 0; i < Math.min(DEPTH, levels.size()); i++) {
            JsonNode level = levels.get(i);
            if (!level.isArray() || level.size() < 2) throw unavailable("OKX 订单簿档位无效。");
            BigDecimal price = amount(level.get(0), "订单簿价格", true, true);
            BigDecimal size = amount(level.get(1), "订单簿数量", false, true);
            if (previous != null && (bids ? price.compareTo(previous) >= 0 : price.compareTo(previous) <= 0)) {
                throw unavailable("OKX 订单簿档位顺序无效。");
            }
            previous = price; total = total.add(size);
        }
        return total;
    }
    private static BigDecimal amount(JsonNode node, String label, boolean positive, boolean required) {
        if (node == null || node.isNull() || (node.isTextual() && node.asText().trim().isEmpty())) {
            if (required) throw unavailable("OKX " + label + "数值缺失。");
            return null;
        }
        if (!node.isNumber() && !node.isTextual()) throw unavailable("OKX " + label + "数值无效。");
        try {
            BigDecimal value = new BigDecimal(node.asText().trim());
            if (value.signum() < 0 || (positive && value.signum() == 0) || value.precision() > 80 || Math.abs((long) value.scale()) > 30) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException exception) { throw unavailable("OKX " + label + "数值无效。"); }
    }
    private static Instant timestamp(JsonNode node) {
        if (node == null || (!node.isTextual() && !node.isIntegralNumber()) || !node.asText().matches("[0-9]{1,17}")) throw unavailable("OKX 公开行情时间无效。");
        try {
            long millis = Long.parseLong(node.asText());
            if (millis <= 0) throw new NumberFormatException();
            return Instant.ofEpochMilli(millis);
        } catch (RuntimeException exception) { throw unavailable("OKX 公开行情时间无效。"); }
    }
    private void requireFresh(Instant time, long maxAgeSeconds) {
        if (!fresh(time, clock.instant(), maxAgeSeconds)) throw unavailable("OKX 公开行情数据已过期或时间无效，请稍后重试。");
    }
    private static boolean fresh(Instant time, Instant now, long maxAgeSeconds) {
        return !time.isBefore(now.minusSeconds(maxAgeSeconds)) && !time.isAfter(now.plusSeconds(5));
    }
    private <T extends Snapshot> T cached(Map<String, Cached<T>> cache, String instId, long ttlSeconds, long maxAgeSeconds, Supplier<T> load) {
        return cache.compute(instId, (key, existing) -> {
            Instant now = clock.instant();
            if (existing != null && now.isBefore(existing.expiresAt()) && fresh(existing.at(), now, maxAgeSeconds)) return existing;
            T value = load.get(); Instant at = Instant.parse(value.updatedAt()); requireFresh(at, maxAgeSeconds);
            if (existing != null && at.isBefore(existing.at())) throw unavailable("OKX 公开行情返回时间倒退，请稍后重试。");
            return new Cached<>(value, at, clock.instant().plusSeconds(ttlSeconds));
        }).value();
    }
    private static String instrument(String rawInstId) {
        String instId = rawInstId == null ? "" : rawInstId.trim().toUpperCase(Locale.ROOT);
        if (!SYMBOLS.containsKey(instId)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "公开量化指标仅支持 BTC-USDT-SWAP、ETH-USDT-SWAP 永续合约。");
        return instId;
    }
    private static ResponseStatusException unavailable(String detail) { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, detail); }
    private interface Snapshot { String updatedAt(); }
    private record Cached<T>(T value, Instant at, Instant expiresAt) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record LongShortRatio(String instId, String coinSymbol, BigDecimal ratio, String period, String updatedAt, String source) implements Snapshot { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Basis(String instId, String spotInstId, BigDecimal spotPrice, BigDecimal swapPrice, BigDecimal basis, BigDecimal basisPercent,
                        String updatedAt, String source) implements Snapshot { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OrderBookImbalance(String instId, int depth, BigDecimal bidSize, BigDecimal askSize, BigDecimal imbalance,
                                     String updatedAt, String source) implements Snapshot { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Volume(String instId, String coinSymbol, BigDecimal contracts24h, BigDecimal coinVolume24h, BigDecimal turnover24h,
                         String quoteCcy, boolean turnoverComplete, boolean turnoverStale, String warning, String turnoverWindowStart,
                         String turnoverWindowEnd, String updatedAt, String source) implements Snapshot { }
}
