package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Bounded public-history reads; no current ticker, database writes, strategy execution or importer. */
@Service
public class CandleOutlookService {
    private static final int WINDOW = 200, PAGE_SIZE = 100, MAX_PAGES = 3, CAPACITY = 128;
    private static final long SHANGHAI_OFFSET = 8 * 3_600_000L;
    private static final Map<String, Long> INTERVALS = Map.of("1m", 60_000L, "5m", 300_000L, "15m", 900_000L,
            "1H", 3_600_000L, "4H", 14_400_000L, "1D", 86_400_000L);
    private static final Map<String, String> LABELS = Map.of("1m", "1 分钟 K 线", "5m", "5 分钟 K 线", "15m", "15 分钟 K 线",
            "1H", "1 小时 K 线", "4H", "4 小时 K 线", "1D", "日 K 线");
    private static final DateTimeFormatter DISPLAY_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));
    private final OkxPublicClient client;
    private final Clock clock;
    private final Object[] locks = new Object[CAPACITY];
    private final LinkedHashMap<Key, Cached> cache = new LinkedHashMap<>(CAPACITY, .75f, true);

    @Autowired
    public CandleOutlookService(OkxPublicClient client) { this(client, Clock.systemUTC()); }
    CandleOutlookService(OkxPublicClient client, Clock clock) {
        this.client = client; this.clock = clock;
        for (int index = 0; index < locks.length; index++) locks[index] = new Object();
    }

    public CandleOutlook getOutlook(String rawInstId, String rawBar, String rawAsOf) {
        String instId = CryptoMarketDataService.validateInstId(rawInstId);
        String bar = rawBar == null ? "1D" : rawBar.trim();
        Long interval = INTERVALS.get(bar);
        if (interval == null) throw badRequest("分析周期仅支持 1m、5m、15m、1H、4H、1D。");
        Instant now = clock.instant(), asOf = cutoff(rawAsOf, now);
        boolean latest = rawAsOf == null;
        long phase = "1D".equals(bar) ? SHANGHAI_OFFSET : 0;
        long boundary = Math.floorDiv(asOf.toEpochMilli() + phase, interval) * interval - phase;
        Key key = new Key(instId, bar, latest ? Instant.ofEpochMilli(boundary) : asOf, latest);
        synchronized (locks[Math.floorMod(key.hashCode(), locks.length)]) {
            Cached existing;
            synchronized (cache) { existing = cache.get(key); }
            if (existing != null && existing.expiresAt().isAfter(clock.instant())) return latest ? atCutoff(existing.value(), asOf) : existing.value();
            CandleOutlook value = load(instId, bar, interval, asOf, now);
            Instant expiresAt = clock.instant().plusSeconds("READY".equals(value.status()) ? 300 : 20);
            if (latest && Instant.ofEpochMilli(boundary + interval).isBefore(expiresAt)) expiresAt = Instant.ofEpochMilli(boundary + interval);
            synchronized (cache) {
                cache.put(key, new Cached(value, expiresAt));
                while (cache.size() > CAPACITY) cache.remove(cache.keySet().iterator().next());
            }
            return value;
        }
    }

    private CandleOutlook load(String instId, String bar, long interval, Instant asOf, Instant now) {
        long cutoffMillis = asOf.toEpochMilli(), phase = "1D".equals(bar) ? SHANGHAI_OFFSET : 0;
        long boundary = Math.floorDiv(cutoffMillis + phase, interval) * interval - phase;
        long cursor = cutoffMillis;
        TreeMap<Long, Candle> merged = new TreeMap<>();
        String warning = null;
        for (int page = 0; page < MAX_PAGES && merged.size() < WINDOW; page++) {
            JsonNode rows;
            try {
                rows = client.get("/api/v5/market/history-candles", Map.of("instId", instId, "bar", bar,
                        "limit", Integer.toString(PAGE_SIZE), "after", Long.toString(cursor)));
            } catch (RuntimeException exception) {
                if (merged.isEmpty()) throw unavailable();
                warning = "部分历史 K 线暂不可用，分析仅使用已取得的已收盘数据。";
                break;
            }
            if (rows == null || !rows.isArray() || rows.size() > PAGE_SIZE) throw unavailable();
            if (rows.isEmpty()) break;
            TreeMap<Long, Candle> parsed = parse(rows);
            long next = Long.MAX_VALUE;
            for (Candle candle : parsed.values()) {
                long open = Instant.parse(candle.datetime()).toEpochMilli();
                next = Math.min(next, open);
                // A provider may return a current or future row even for a historical query.
                // Its price never enters the selected window, including at an exact close boundary.
                if (!Boolean.TRUE.equals(candle.confirmed()) || open >= cursor
                        || open + interval > cutoffMillis || open + interval > now.toEpochMilli()) continue;
                if (Math.floorMod(open + phase, interval) != 0) throw unavailable();
                Candle previous = merged.putIfAbsent(open, candle);
                if (previous != null && !same(previous, candle)) throw unavailable();
            }
            if (next >= cursor) throw unavailable();
            cursor = next;
            if (rows.size() < PAGE_SIZE) break;
        }
        List<Candle> candles = List.copyOf(merged.values());
        candles = List.copyOf(candles.subList(Math.max(0, candles.size() - WINDOW), candles.size()));
        boolean quality = !candles.isEmpty();
        if (quality) {
            long last = Instant.parse(candles.getLast().datetime()).toEpochMilli();
            quality = last == boundary - interval;
            for (int index = 0; index < candles.size() && quality; index++) {
                quality = Instant.parse(candles.get(index).datetime()).toEpochMilli()
                        == last - (candles.size() - 1L - index) * interval;
            }
        }
        TechnicalOutlook.Indicators indicators = quality ? TechnicalOutlookCalculator.indicators(candles)
                : new TechnicalOutlook.Indicators(null, null, null, null, null, null, null, null, null);
        Candle last = candles.isEmpty() ? null : candles.getLast();
        BigDecimal price = last == null ? null : last.close();
        String openTime = last == null ? null : last.datetime();
        String closeTime = last == null ? null : Instant.parse(openTime).plusMillis(interval).toString();
        var interpretation = TechnicalOutlookCalculator.interpret(indicators, price, candles.size(), quality);
        String summary = contextual(interpretation.summary(), bar), maSummary = contextual(interpretation.maSummary(), bar);
        if (candles.isEmpty()) {
            summary = "所选时点之前没有可用的已收盘 K 线，暂不输出方向判断。";
            maSummary = "所选时点之前的已收盘历史不足，暂无法比较均线位置。";
            warning = "未取得所选时点之前的有效已收盘 K 线。";
        } else if (!quality) {
            warning = "所选时点的最近已收盘 K 线缺失或窗口存在时间缺口，暂不输出方向判断。";
        } else if (candles.size() < 120) {
            warning = "仅取得 " + candles.size() + " 根已收盘 K 线，MA120 至少需要 120 根；暂不输出完整方向判断。";
        }
        if (!candles.isEmpty()) summary = prefix(asOf) + summary;
        return new CandleOutlook(instId, bar, interpretation.status(), interpretation.bias(), interpretation.label(),
                summary, maSummary, indicators, price, closeTime, closeTime, candles.size(), clock.instant().toString(),
                warning, "OKX_PUBLIC", asOf.toString(), candles.isEmpty() ? null : candles.getFirst().datetime(), openTime, candles);
    }

    private static Instant cutoff(String rawAsOf, Instant now) {
        if (rawAsOf == null) return now;
        try {
            Instant value = OffsetDateTime.parse(rawAsOf.trim()).toInstant();
            if (value.isAfter(now) || value.toEpochMilli() <= 0) throw new IllegalArgumentException();
            return value;
        } catch (RuntimeException exception) {
            throw badRequest("分析时间必须是带时区的 ISO 日期时间，且不能晚于当前时间。");
        }
    }
    private static TreeMap<Long, Candle> parse(JsonNode rows) {
        TreeMap<Long, Candle> result = new TreeMap<>();
        try {
            for (JsonNode row : rows) {
                TreeMap<String, Candle> parsed = new TreeMap<>();
                CryptoMarketDataService.addCandles(parsed, JsonNodeFactory.instance.arrayNode().add(row));
                Candle candle = parsed.firstEntry().getValue();
                long at = Instant.parse(candle.datetime()).toEpochMilli();
                Candle previous = result.putIfAbsent(at, candle);
                if (previous != null && (!same(previous, candle) || !previous.confirmed().equals(candle.confirmed()))) throw unavailable();
            }
            return result;
        } catch (RuntimeException exception) { throw unavailable(); }
    }
    private static String contextual(String text, String bar) {
        return text.replace("日线", LABELS.get(bar)).replace("最新价格", "所选时点的收盘价")
                .replace("当前技术面", "所选时点技术面").replace("等待行情恢复后自动分析", "请更换分析时间或稍后重试")
                .replace("尚未更新", "所选时点的最近收盘缺失").replace("过期", "有缺口");
    }
    private static CandleOutlook atCutoff(CandleOutlook value, Instant asOf) {
        String summary = value.summary();
        if (!value.candles().isEmpty()) summary = prefix(asOf) + summary.substring(prefix(Instant.parse(value.asOf())).length());
        return new CandleOutlook(value.instId(), value.timeframe(), value.status(), value.bias(), value.label(), summary,
                value.maSummary(), value.indicators(), value.price(), value.priceTime(), value.candleCloseTime(), value.barCount(),
                value.updatedAt(), value.warning(), value.source(), asOf.toString(), value.dataStartTime(), value.candleOpenTime(), value.candles());
    }
    private static String prefix(Instant asOf) { return "截至 " + DISPLAY_TIME.format(asOf) + " 北京时间，使用该时点前的已收盘数据。"; }
    private static boolean same(Candle left, Candle right) {
        return left.open().compareTo(right.open()) == 0 && left.high().compareTo(right.high()) == 0
                && left.low().compareTo(right.low()) == 0 && left.close().compareTo(right.close()) == 0
                && new BigDecimal(left.volume()).compareTo(new BigDecimal(right.volume())) == 0
                && new BigDecimal(left.quoteVolume()).compareTo(new BigDecimal(right.quoteVolume())) == 0;
    }
    private static ResponseStatusException badRequest(String detail) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail); }
    private static ResponseStatusException unavailable() { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "公开历史 K 线暂不可用，请稍后重试。"); }
    private record Key(String instId, String bar, Instant asOf, boolean latest) { }
    private record Cached(CandleOutlook value, Instant expiresAt) { }
}
