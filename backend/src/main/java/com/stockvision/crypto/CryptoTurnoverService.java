package com.stockvision.crypto;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import com.stockvision.storage.CandleHistoryReader;

/** Quote-currency turnover over 96 closed quarter-hours, never contracts * last price. */
@Service
public class CryptoTurnoverService {
    private static final int WINDOW_SIZE = 96;
    private static final long INTERVAL = 900_000L;
    private static final String BAR = "15m";
    private final OkxPublicClient client;
    private final CandleHistoryReader repository;
    private final CryptoCandleHistoryWriter writer;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    @Autowired public CryptoTurnoverService(OkxPublicClient client, CandleHistoryReader repository, CryptoCandleHistoryWriter writer) {
        this(client, repository, writer, Clock.systemUTC());
    }

    CryptoTurnoverService(OkxPublicClient client, CandleHistoryReader repository, CryptoCandleHistoryWriter writer, Clock clock) {
        this.client = client;
        this.repository = repository;
        this.writer = writer;
        this.clock = clock;
    }

    public Turnover getTurnover(String rawInstId) {
        String instId = CryptoMarketDataService.validateInstId(rawInstId);
        return cache.compute(instId, (key, previous) -> {
            Instant now = clock.instant();
            long end = Math.floorDiv(now.toEpochMilli(), INTERVAL) * INTERVAL;
            long start = end - WINDOW_SIZE * INTERVAL;
            if (previous != null && previous.windowEnd() == end && previous.fetchedAt().plusSeconds(60).isAfter(now)) return previous;
            var window = new TreeMap<Long, BigDecimal>();
            boolean unavailable = false;
            try {
                for (Candle candle : repository.readDescending(key, BAR, end, WINDOW_SIZE)) {
                    accumulate(window, candle, start, end);
                }
                if (window.size() < WINDOW_SIZE) {
                    JsonNode rows = client.get("/api/v5/market/candles",
                            Map.of("instId", key, "bar", BAR, "limit", Integer.toString(WINDOW_SIZE + 1)));
                    var page = new TreeMap<String, Candle>();
                    CryptoMarketDataService.addCandles(page, rows);
                    var closed = new ArrayList<Candle>();
                    for (Candle candle : page.values()) if (accumulate(window, candle, start, end)) closed.add(candle);
                    if (!closed.isEmpty()) writer.upsert(key, BAR, closed);
                }
            } catch (ResponseStatusException exception) {
                unavailable = true;
            }
            if (window.size() == WINDOW_SIZE) {
                BigDecimal amount = window.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
                Turnover turnover = new Turnover(key, amount, key.split("-")[1], iso(start), iso(end), WINDOW_SIZE, true, false, null);
                return new Cached(turnover, now, end);
            }
            String warning = unavailable ? "成交额行情暂不可用。" : "最近24小时的已收盘15分钟成交额数据尚未完整。";
            Turnover previousValue = previous == null ? null : previous.turnover();
            Turnover turnover = previousValue != null && previousValue.complete()
                    ? new Turnover(key, previousValue.turnover24h(), previousValue.quoteCcy(), previousValue.windowStart(),
                            previousValue.windowEnd(), WINDOW_SIZE, true, true, warning + "显示上次完整统计。")
                    : new Turnover(key, null, key.split("-")[1], iso(start), iso(end), window.size(), false, true, warning);
            return new Cached(turnover, now, end);
        }).turnover();
    }

    private static String iso(long timestamp) { return Instant.ofEpochMilli(timestamp).toString(); }

    private static boolean accumulate(Map<Long, BigDecimal> window, Candle candle, long start, long end) {
        if (!Boolean.TRUE.equals(candle.confirmed()) || candle.quoteVolume() == null) return false;
        long time = Instant.parse(candle.datetime()).toEpochMilli();
        if (time < start || time >= end || Math.floorMod(time, INTERVAL) != 0) return false;
        try {
            BigDecimal volume = new BigDecimal(candle.quoteVolume());
            if (volume.signum() < 0) return false;
            window.put(time, volume);
            return true;
        } catch (NumberFormatException exception) {
            return false;
        }
    }

    public record Turnover(String instId, BigDecimal turnover24h, String quoteCcy, String windowStart,
            String windowEnd, int candleCount, boolean complete, boolean stale, String warning) { }
    private record Cached(Turnover turnover, Instant fetchedAt, long windowEnd) { }
}
