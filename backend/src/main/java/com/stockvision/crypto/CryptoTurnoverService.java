package com.stockvision.crypto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import com.stockvision.storage.CandleHistoryReader;

/** Actual quote-currency turnover across 1,440 minute buckets, never contracts * last price. */
@Service
public class CryptoTurnoverService {
    private static final int WINDOW_SIZE = 1440;
    private final OkxPublicClient client;
    private final CandleHistoryReader repository;
    private final CryptoCandleHistoryWriter writer;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public CryptoTurnoverService(OkxPublicClient client, CandleHistoryReader repository, CryptoCandleHistoryWriter writer) {
        this.client = client;
        this.repository = repository;
        this.writer = writer;
    }

    public Turnover getTurnover(String rawInstId) {
        String instId = CryptoMarketDataService.validateInstId(rawInstId);
        return cache.compute(instId, (key, previous) -> {
            if (previous != null && previous.fetchedAt().plusSeconds(60).isAfter(Instant.now())) return previous;
            String warning = null;
            try {
                List<Candle> cached = read(key);
                // Normally only the newest two minutes need refreshing. Initial gaps need five pages.
                long missing = cached.isEmpty() ? WINDOW_SIZE : Math.max(0,
                        (Instant.now().toEpochMilli() - Instant.parse(cached.get(0).datetime()).toEpochMilli()) / 60_000L);
                int target = complete(cached) ? (int) Math.min(WINDOW_SIZE, missing + 2) : WINDOW_SIZE;
                var fetched = new TreeMap<String, Candle>();
                String after = null;
                while (fetched.size() < target) {
                    int limit = Math.min(300, target - fetched.size());
                    var query = new LinkedHashMap<String, String>();
                    query.put("instId", key); query.put("bar", "1m"); query.put("limit", Integer.toString(limit));
                    if (after != null) query.put("after", after);
                    JsonNode rows = client.get("/api/v5/market/candles", query);
                    int oldSize = fetched.size();
                    var page = new TreeMap<String, Candle>();
                    CryptoMarketDataService.addCandles(page, rows);
                    writer.upsert(key, "1m", new ArrayList<>(page.values()));
                    fetched.putAll(page);
                    if (!rows.isArray() || rows.size() < limit || fetched.size() == oldSize) break;
                    String next = rows.get(rows.size() - 1).path(0).asText();
                    if (next.equals(after)) break;
                    after = next;
                }
            } catch (ResponseStatusException exception) {
                warning = "成交额行情暂不可用，显示数据库分钟汇总。";
            }
            List<Candle> candles = read(key);
            boolean full = complete(candles);
            BigDecimal amount = full ? candles.stream().map(candle -> new BigDecimal(candle.quoteVolume())).reduce(BigDecimal.ZERO, BigDecimal::add) : null;
            String start = candles.isEmpty() ? null : candles.get(candles.size() - 1).datetime();
            String end = candles.isEmpty() ? null : candles.get(0).datetime();
            boolean stale = end == null || Instant.parse(end).isBefore(Instant.now().minusSeconds(120)) || warning != null;
            if (!full) warning = "分钟成交额数据尚未完整，等待补齐后显示。";
            return new Cached(new Turnover(key, amount, key.split("-")[1], start, end, candles.size(), full, stale, warning), Instant.now());
        }).turnover();
    }

    private List<Candle> read(String instId) {
        return repository.readDescending(instId, "1m", null, WINDOW_SIZE);
    }

    private static boolean complete(List<Candle> values) {
        if (values.size() != WINDOW_SIZE) return false;
        long latest = Instant.parse(values.get(0).datetime()).toEpochMilli();
        for (int i = 0; i < values.size(); i++) {
            Candle candle = values.get(i);
            if (candle.quoteVolume() == null || Instant.parse(candle.datetime()).toEpochMilli() != latest - i * 60_000L) return false;
        }
        return true;
    }

    public record Turnover(String instId, BigDecimal turnover24h, String quoteCcy, String windowStart,
            String windowEnd, int candleCount, boolean complete, boolean stale, String warning) { }
    private record Cached(Turnover turnover, Instant fetchedAt) { }
}
