package com.stockvision.crypto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Public, bounded-window taker flow. CVD has no continuity outside the returned window. */
@Service
public class CryptoOrderFlowService {
    private static final Map<String, String> COINS = Map.of(
            "BTC-USDT", "BTC", "ETH-USDT", "ETH",
            "BTC-USDT-SWAP", "BTC", "ETH-USDT-SWAP", "ETH");
    private static final long BUCKET_SECONDS = 300;
    private static final long MAX_AGE_SECONDS = 600;
    private static final int MAX_POINTS = 100;
    private static final int MAX_GAP_REQUESTS = 3;
    private static final String WARNING = "OKX 5 分钟统计可能延迟或修订；CVD 从当前窗口起点按买入量减卖出量累计，窗口滑动会重置。";
    private final OkxPublicClient client;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    @Autowired
    public CryptoOrderFlowService(OkxPublicClient client) { this(client, Clock.systemUTC()); }
    CryptoOrderFlowService(OkxPublicClient client, Clock clock) { this.client = client; this.clock = clock; }

    public OrderFlow getOrderFlow(String rawInstId) {
        String instId = instrument(rawInstId);
        Cached result = cache.compute(instId, (key, existing) -> {
            Instant now = clock.instant();
            if (existing != null && now.isBefore(existing.expiresAt())) {
                if (existing.failure() != null || fresh(existing.at(), now)) return existing;
            }
            try {
                OrderFlow flow = load(key);
                Instant at = Instant.parse(flow.updatedAt());
                if (existing != null && existing.at() != null && at.isBefore(existing.at())) {
                    throw unavailable("OKX 主动成交量返回时间倒退，请稍后重试。");
                }
                return new Cached(flow, at, clock.instant().plusSeconds(flow.complete() ? 60 : 20), null);
            } catch (ResponseStatusException exception) {
                // Keep a short failure cooldown as well, so refreshes during an outage cannot hammer OKX.
                return new Cached(null, existing == null ? null : existing.at(), clock.instant().plusSeconds(30), exception.getReason());
            }
        });
        if (result.failure() != null) throw unavailable(result.failure());
        return result.value();
    }

    private OrderFlow load(String instId) {
        boolean swap = instId.endsWith("-SWAP");
        String coin = COINS.get(instId);
        JsonNode rows;
        try {
            // Official contract unit=0 is crypto, rather than the default contract count (unit=1).
            rows = swap
                    ? client.get("/api/v5/rubik/stat/taker-volume-contract", Map.of(
                            "instId", instId, "period", "5m", "unit", "0", "limit", Integer.toString(MAX_POINTS)))
                    : client.get("/api/v5/rubik/stat/taker-volume", Map.of("ccy", coin, "instType", "SPOT", "period", "5m"));
        } catch (RuntimeException exception) { throw unavailable("OKX 主动成交量暂不可用，请稍后重试。"); }
        Instant now = clock.instant();
        TreeMap<Instant, Bucket> sorted = parse(rows, swap, now, swap ? MAX_POINTS : 600);
        // A current bucket is not a complete five-minute observation. Never fill it with zeros.
        List<Bucket> completed = sorted.values().stream()
                .filter(bucket -> !bucket.at().plusSeconds(BUCKET_SECONDS).isAfter(now)).toList();
        if (completed.isEmpty()) throw unavailable("OKX 尚无完整的 5 分钟主动成交量数据。");
        Instant last = completed.getLast().at();
        Instant originalStart = completed.getFirst().at().isAfter(last.minusSeconds((MAX_POINTS - 1L) * BUCKET_SECONDS))
                ? completed.getFirst().at() : last.minusSeconds((MAX_POINTS - 1L) * BUCKET_SECONDS);
        TreeMap<Instant, Bucket> selected = new TreeMap<>();
        for (Bucket bucket : completed) if (!bucket.at().isBefore(originalStart)) selected.put(bucket.at(), bucket);
        int expected = Math.toIntExact((last.getEpochSecond() - originalStart.getEpochSecond()) / BUCKET_SECONDS + 1);
        int initialMissing = expected - selected.size();
        if (swap && initialMissing > 0) repairGaps(instId, selected, originalStart, last);
        int missing = expected - selected.size();
        // A gap earlier in the public response must not hide a usable, fresh suffix.
        // Drop all earlier buckets instead of joining separated intervals into one CVD.
        Instant start = last;
        while (start.isAfter(originalStart) && selected.containsKey(start.minusSeconds(BUCKET_SECONDS))) start = start.minusSeconds(BUCKET_SECONDS);
        List<Bucket> window = List.copyOf(selected.tailMap(start, true).values());
        Instant end = last.plusSeconds(BUCKET_SECONDS);
        if (!fresh(end, clock.instant())) throw unavailable("OKX 主动成交量数据已过期，请稍后重试。");
        BigDecimal totalBuy = BigDecimal.ZERO, totalSell = BigDecimal.ZERO, cvd = BigDecimal.ZERO;
        List<Point> points = new ArrayList<>(window.size());
        for (Bucket bucket : window) {
            BigDecimal delta = bucket.buy().subtract(bucket.sell());
            cvd = cvd.add(delta); totalBuy = totalBuy.add(bucket.buy()); totalSell = totalSell.add(bucket.sell());
            points.add(new Point(bucket.at().toString(), bucket.buy(), bucket.sell(), delta, cvd));
        }
        String scope = swap ? "OKX 当前永续合约" : "OKX " + coin + " 币种全部现货交易对汇总";
        String warning = WARNING;
        if (missing > 0) warning = "原始窗口仍缺少 " + missing + " 个成交桶，仅展示最近连续的 " + window.size() + " / "
                + expected + " 个实际成交桶；缺口之前的数据不计入 CVD，不补零。 " + warning;
        else if (initialMissing > 0) warning = "原始窗口的缺失成交桶已从同一合约公开统计接口补齐。 " + warning;
        return new OrderFlow(instId, coin, swap ? "CONTRACTS" : "SPOT", "5m", coin, "OKX", scope,
                end.toString(), start.toString(), end.toString(), totalBuy, totalSell,
                totalBuy.subtract(totalSell), cvd, List.copyOf(points), warning,
                expected, window.size(), missing == 0, missing);
    }

    private static TreeMap<Instant, Bucket> parse(JsonNode rows, boolean swap, Instant now, int maximum) {
        if (rows == null || !rows.isArray() || rows.isEmpty() || rows.size() > maximum) {
            throw unavailable("OKX 主动成交量响应无效。");
        }
        TreeMap<Instant, Bucket> sorted = new TreeMap<>();
        for (JsonNode row : rows) {
            if (!row.isArray() || row.size() != 3) throw unavailable("OKX 主动成交量数据缺失。");
            Instant sourceTime = timestamp(row.get(0));
            if (sourceTime.isAfter(now.plusSeconds(5))) throw unavailable("OKX 主动成交量时间无效。");
            // Coin-wide Rubik ts is the data generation boundary, while the contract endpoint
            // uses bar opening timestamps. Normalize both to five-minute bucket openings.
            Instant start = swap ? sourceTime : sourceTime.minusSeconds(BUCKET_SECONDS);
            BigDecimal sell = amount(row.get(1)), buy = amount(row.get(2));
            Bucket bucket = new Bucket(start, buy, sell);
            Bucket prior = sorted.putIfAbsent(start, bucket);
            if (prior != null && (buy.compareTo(prior.buy()) != 0 || sell.compareTo(prior.sell()) != 0)) {
                throw unavailable("OKX 主动成交量重复时间的数据冲突。");
            }
        }
        return sorted;
    }

    private void repairGaps(String instId, TreeMap<Instant, Bucket> selected, Instant start, Instant last) {
        int requests = 0;
        for (Instant at = start; !at.isAfter(last) && requests < MAX_GAP_REQUESTS; at = at.plusSeconds(BUCKET_SECONDS)) {
            if (selected.containsKey(at)) continue;
            Instant firstMissing = at, lastMissing = at;
            while (lastMissing.isBefore(last) && !selected.containsKey(lastMissing.plusSeconds(BUCKET_SECONDS))) {
                lastMissing = lastMissing.plusSeconds(BUCKET_SECONDS);
            }
            requests++;
            try {
                // begin/end are exclusive public timestamp filters. Only authoritative crypto-unit buckets
                // for this exact missing range are merged; no ticker/candle-derived or zero-filled volume.
                JsonNode rows = client.get("/api/v5/rubik/stat/taker-volume-contract", Map.of(
                        "instId", instId, "period", "5m", "unit", "0", "limit", Integer.toString(MAX_POINTS),
                        "begin", Long.toString(firstMissing.toEpochMilli() - 1), "end", Long.toString(lastMissing.toEpochMilli() + 1)));
                for (Bucket bucket : parse(rows, true, clock.instant(), MAX_POINTS).values()) {
                    if (!bucket.at().isBefore(firstMissing) && !bucket.at().isAfter(lastMissing)) selected.putIfAbsent(bucket.at(), bucket);
                }
            } catch (RuntimeException ignored) { /* Keep the actual contiguous suffix if the missing public buckets remain unavailable. */ }
            at = lastMissing;
        }
    }

    private static BigDecimal amount(JsonNode node) {
        if (node == null || node.isNull() || (!node.isNumber() && !node.isTextual()) || node.asText().isBlank()) {
            throw unavailable("OKX 主动成交量数值缺失或无效。");
        }
        try {
            BigDecimal value = new BigDecimal(node.asText().trim());
            if (value.signum() < 0 || value.precision() > 80 || Math.abs((long) value.scale()) > 30) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException exception) { throw unavailable("OKX 主动成交量数值无效。"); }
    }

    private static Instant timestamp(JsonNode node) {
        if (node == null || (!node.isTextual() && !node.isIntegralNumber()) || !node.asText().matches("[0-9]{1,17}")) {
            throw unavailable("OKX 主动成交量时间无效。");
        }
        try {
            long millis = Long.parseLong(node.asText());
            if (millis <= BUCKET_SECONDS * 1000 || millis % (BUCKET_SECONDS * 1000) != 0) throw new NumberFormatException();
            return Instant.ofEpochMilli(millis);
        } catch (RuntimeException exception) { throw unavailable("OKX 主动成交量时间无效。"); }
    }

    private static boolean fresh(Instant end, Instant now) {
        return end != null && !end.isBefore(now.minusSeconds(MAX_AGE_SECONDS)) && !end.isAfter(now.plusSeconds(5));
    }

    private static String instrument(String rawInstId) {
        String value = rawInstId == null ? "" : rawInstId.trim().toUpperCase(Locale.ROOT);
        if (!COINS.containsKey(value)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "主动成交量与 CVD 仅支持 BTC、ETH 的 USDT 现货及永续合约。");
        return value;
    }
    private static ResponseStatusException unavailable(String detail) { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, detail); }
    private record Bucket(Instant at, BigDecimal buy, BigDecimal sell) { }
    private record Cached(OrderFlow value, Instant at, Instant expiresAt, String failure) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Point(String timestamp, BigDecimal buyVolume, BigDecimal sellVolume, BigDecimal delta, BigDecimal cvd) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OrderFlow(String instId, String coinSymbol, String marketType, String period, String unit, String source,
                            String scope, String updatedAt, String windowStart, String windowEnd,
                            BigDecimal buyVolume, BigDecimal sellVolume, BigDecimal delta, BigDecimal cvd,
                            List<Point> points, String warning, int expectedBuckets, int availableBuckets,
                            boolean complete, int missingBuckets) {
        /** Compatibility for internal fixtures/callers that already supplied a complete contiguous window. */
        public OrderFlow(String instId, String coinSymbol, String marketType, String period, String unit, String source,
                         String scope, String updatedAt, String windowStart, String windowEnd,
                         BigDecimal buyVolume, BigDecimal sellVolume, BigDecimal delta, BigDecimal cvd,
                         List<Point> points, String warning) {
            this(instId, coinSymbol, marketType, period, unit, source, scope, updatedAt, windowStart, windowEnd,
                    buyVolume, sellVolume, delta, cvd, points, warning, points == null ? 0 : points.size(),
                    points == null ? 0 : points.size(), true, 0);
        }
    }
}
