package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockvision.storage.CandleHistoryReader;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Small automatic public-data analysis, isolated from training, trading, and the paused bulk importer. */
@Service
public class TechnicalOutlookService {
    static final long DAY_MILLIS = 86_400_000L;
    private static final long SHANGHAI_OFFSET = 8 * 3_600_000L;
    private static final int CAPACITY = 128;
    private final OkxPublicClient client;
    private final CandleHistoryReader reader;
    private final CryptoCandleHistoryWriter writer;
    private final CryptoMarketDataService market;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    // Fixed lock stripes remain bounded even if clients query many different symbols.
    private final Object[] locks = new Object[CAPACITY];
    private final LinkedHashMap<String, Cached> cache = new LinkedHashMap<>(CAPACITY, .75f, true);

    @Autowired
    public TechnicalOutlookService(OkxPublicClient client, CandleHistoryReader reader,
            CryptoCandleHistoryWriter writer, CryptoMarketDataService market, JdbcTemplate jdbc) {
        this(client, reader, writer, market, jdbc, Clock.systemUTC());
    }
    TechnicalOutlookService(OkxPublicClient client, CandleHistoryReader reader,
            CryptoCandleHistoryWriter writer, CryptoMarketDataService market, JdbcTemplate jdbc, Clock clock) {
        this.client = client; this.reader = reader; this.writer = writer; this.market = market;
        this.jdbc = jdbc; this.clock = clock;
        for (int i = 0; i < locks.length; i++) locks[i] = new Object();
    }

    public TechnicalOutlook getOutlook(String rawInstId) {
        String instId = CryptoMarketDataService.validateInstId(rawInstId);
        synchronized (locks[Math.floorMod(instId.hashCode(), locks.length)]) {
            Instant now = clock.instant();
            Cached current;
            synchronized (cache) { current = cache.get(instId); }
            Daily daily = current == null ? null : current.daily();
            if (daily == null || !daily.expiresAt().isAfter(now)) daily = loadDaily(instId, now);
            now = clock.instant();
            Quote quote = quote(instId, current == null ? null : current.quote(), now);
            now = clock.instant();
            synchronized (cache) {
                cache.put(instId, new Cached(daily, quote));
                while (cache.size() > CAPACITY) cache.remove(cache.keySet().iterator().next());
            }
            boolean validPrice = fresh(quote, now);
            BigDecimal price = validPrice ? quote.price() : null;
            var indicators = daily.indicators();
            boolean currentDaily = daily.quality() && Instant.ofEpochMilli(currentOpen(now)).toString().equals(daily.closeTime());
            var interpretation = TechnicalOutlookCalculator.interpret(indicators, price, daily.count(), currentDaily);
            String warning = !validPrice ? "最新公开行情暂不可用，恢复后将自动更新。" : !currentDaily ? "日线尚未更新或存在缺口，暂不输出方向判断。" : daily.warning();
            return new TechnicalOutlook(instId, "1D", interpretation.status(), interpretation.bias(), interpretation.label(),
                    interpretation.summary(), interpretation.maSummary(), indicators, price,
                    validPrice ? quote.time().toString() : null, daily.closeTime(), daily.count(), now.toString(),
                    warning, "OKX_PUBLIC");
        }
    }

    private Daily loadDaily(String instId, Instant now) {
        var merged = new TreeMap<String, Candle>();
        for (Candle value : reader.readDescending(instId, "1D", null, 201)) merged.put(value.datetime(), value);
        String warning = null;
        try {
            String after = null;
            var fetched = new TreeMap<String, Candle>();
            for (int page = 0; page < 2; page++) {
                var query = new LinkedHashMap<String, String>();
                query.put("instId", instId); query.put("bar", "1D"); query.put("limit", page == 0 ? "201" : "100");
                if (after != null) query.put("after", after);
                JsonNode rows = client.get("/api/v5/market/candles", query);
                var parsed = new TreeMap<String, Candle>();
                CryptoMarketDataService.addCandles(parsed, rows);
                for (Candle value : parsed.values()) {
                    long at = Instant.parse(value.datetime()).toEpochMilli();
                    if (Math.floorMod(at + SHANGHAI_OFFSET, DAY_MILLIS) != 0 || at > currentOpen(now)) {
                        throw new IllegalArgumentException("Invalid daily timestamp");
                    }
                }
                fetched.putAll(parsed);
                long confirmed = fetched.values().stream().filter(value -> closed(value, now)).count();
                if (confirmed >= 200 || rows.size() < (page == 0 ? 201 : 100) || rows.isEmpty()) break;
                String next = rows.get(rows.size() - 1).path(0).asText();
                if (next.equals(after)) break;
                after = next;
            }
            // Persist only a validated bounded public response, without touching import checkpoints.
            writer.upsert(instId, "1D", new ArrayList<>(fetched.values()));
            merged.putAll(fetched);
        } catch (ResponseStatusException | IllegalArgumentException exception) {
            warning = "公开日线暂不可用，使用已保存的已收盘日线；数据不完整时暂停方向判断。";
        }
        List<Candle> values = merged.values().stream().filter(value -> closed(value, now)).toList();
        values = List.copyOf(values.subList(Math.max(0, values.size() - 200), values.size()));
        boolean quality = contiguous(values, now);
        if (!quality) warning = "日线尚未更新或存在缺口，暂不输出方向判断。";
        else if (values.size() < 120) warning = "该品种仅有 " + values.size() + " 根可用已收盘日线，MA120 暂不可用。";
        String closeTime = values.isEmpty() ? null : Instant.parse(values.get(values.size() - 1).datetime()).plusMillis(DAY_MILLIS).toString();
        Instant expires = now.plusSeconds(quality ? 600 : 60);
        Instant nextBoundary = Instant.ofEpochMilli(currentOpen(now) + DAY_MILLIS);
        if (expires.isAfter(nextBoundary)) expires = nextBoundary;
        var indicators = quality ? TechnicalOutlookCalculator.indicators(values)
                : new TechnicalOutlook.Indicators(null, null, null, null, null, null, null, null, null);
        return new Daily(indicators, values.size(), quality, closeTime, warning, expires);
    }

    private Quote quote(String instId, Quote previous, Instant now) {
        List<Quote> values = jdbc.query("SELECT `last`,ticker_time FROM crypto_ticker_latest WHERE inst_id=? AND source='rest'",
                (RowMapper<Quote>) (rs, row) -> new Quote(rs.getBigDecimal("last"), rs.getTimestamp("ticker_time").toInstant()), instId);
        if (!values.isEmpty() && fresh(values.get(0), now)) return values.get(0);
        if (fresh(previous, now)) return previous;
        try {
            CryptoTicker value = market.getTicker(instId);
            Quote result = new Quote(value.last(), Instant.parse(value.datetime()));
            return fresh(result, clock.instant()) ? result : null;
        } catch (ResponseStatusException | IllegalArgumentException exception) { return null; }
    }

    static boolean contiguous(List<Candle> values, Instant now) {
        if (values.isEmpty()) return false;
        long latest = Instant.parse(values.get(values.size() - 1).datetime()).toEpochMilli();
        if (latest != currentOpen(now) - DAY_MILLIS) return false;
        for (int i = 0; i < values.size(); i++) {
            Candle value = values.get(i);
            long at = Instant.parse(value.datetime()).toEpochMilli();
            if (at != latest - (values.size() - 1L - i) * DAY_MILLIS || !closed(value, now)) return false;
        }
        return true;
    }
    private static boolean closed(Candle value, Instant now) {
        if (!Boolean.TRUE.equals(value.confirmed()) || value.close() == null || value.close().signum() <= 0
                || value.open() == null || value.high() == null || value.low() == null
                || value.open().signum() <= 0 || value.low().signum() <= 0
                || value.high().compareTo(value.open().max(value.close())) < 0
                || value.low().compareTo(value.open().min(value.close())) > 0) return false;
        long at = Instant.parse(value.datetime()).toEpochMilli();
        return Math.floorMod(at + SHANGHAI_OFFSET, DAY_MILLIS) == 0 && at + DAY_MILLIS <= now.toEpochMilli();
    }
    private static long currentOpen(Instant now) {
        return Math.floorDiv(now.toEpochMilli() + SHANGHAI_OFFSET, DAY_MILLIS) * DAY_MILLIS - SHANGHAI_OFFSET;
    }
    private static boolean fresh(Quote value, Instant now) {
        return value != null && value.price() != null && value.price().signum() > 0 && value.time() != null
                && !value.time().isAfter(now.plusSeconds(5)) && !value.time().isBefore(now.minusSeconds(30));
    }
    record Quote(BigDecimal price, Instant time) { }
    private record Cached(Daily daily, Quote quote) { }
    private record Daily(TechnicalOutlook.Indicators indicators, int count, boolean quality,
            String closeTime, String warning, Instant expiresAt) { }
}
