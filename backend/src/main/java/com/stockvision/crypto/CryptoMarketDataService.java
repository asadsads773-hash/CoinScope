package com.stockvision.crypto;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import com.stockvision.storage.CandleHistoryReader;

@Service
public class CryptoMarketDataService {
    private static final Pattern VALID_INST_ID = Pattern.compile("[A-Z0-9]{2,16}-[A-Z0-9]{2,16}(-SWAP)?");
    private static final int RECENT_CANDLE_CAPACITY = 1440;
    private static final ZoneId HISTORY_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Set<String> REMOVED_ASSETS = Set.of("SOL", "XRP");
    private static final Map<String, String> ASSET_NAMES = Map.ofEntries(
            Map.entry("BTC", "Bitcoin"), Map.entry("ETH", "Ethereum"),
            Map.entry("QQQ", "纳指 ETF 合约"), Map.entry("XAUT", "黄金代币"), Map.entry("XAU", "黄金永续"),
            Map.entry("DOGE", "Dogecoin"), Map.entry("ADA", "Cardano"),
            Map.entry("LTC", "Litecoin"), Map.entry("DOT", "Polkadot"),
            Map.entry("LINK", "Chainlink"), Map.entry("AVAX", "Avalanche"));

    private final OkxPublicClient client;
    private final CandleHistoryReader candleHistoryRepository;
    private final CryptoCandleHistoryWriter candleHistoryWriter;
    private final CryptoTickerSnapshotWriter tickerSnapshotWriter;
    private final Clock clock;

    @Autowired
    public CryptoMarketDataService(OkxPublicClient okxRestClient, CandleHistoryReader candleHistoryRepository,
            CryptoCandleHistoryWriter candleHistoryWriter, CryptoTickerSnapshotWriter tickerSnapshotWriter) {
        this(okxRestClient, candleHistoryRepository, candleHistoryWriter, tickerSnapshotWriter, Clock.systemUTC());
    }

    CryptoMarketDataService(OkxPublicClient okxRestClient, CandleHistoryReader candleHistoryRepository,
            CryptoCandleHistoryWriter candleHistoryWriter, CryptoTickerSnapshotWriter tickerSnapshotWriter,
            Clock clock) {
        this.client = okxRestClient;
        this.candleHistoryRepository = candleHistoryRepository;
        this.candleHistoryWriter = candleHistoryWriter;
        this.tickerSnapshotWriter = tickerSnapshotWriter;
        this.clock = clock;
    }

    public List<CryptoTicker> getTickers(String instIds) {
        var requested = List.of(instIds.split(",")).stream()
                .map(String::trim)
                .filter(value -> !value.isBlank())
                .map(value -> value.toUpperCase(Locale.ROOT))
                .distinct()
                .toList();
        if (requested.isEmpty() || requested.size() > 32
                || requested.stream().anyMatch(value -> !isValidInstrument(value))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Provide one to 32 supported instruments, for example BTC-USDT or QQQ-USDT-SWAP.");
        }
        requested.forEach(CryptoMarketDataService::validateInstId);
        var byInstId = new HashMap<String, JsonNode>();
        for (String instrumentType : requested.stream().map(CryptoMarketDataService::instrumentType).distinct().toList()) {
            JsonNode data = requestData("/api/v5/market/tickers", Map.of("instType", instrumentType));
            if (data.isArray()) {
                data.forEach(ticker -> {
                    String instId = text(ticker, "instId", "");
                    if (requested.contains(instId)) byInstId.put(instId, ticker);
                });
            }
        }
        List<CryptoTicker> tickers = requested.stream().map(instId -> {
            JsonNode ticker = byInstId.get(instId);
            if (ticker == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No market ticker found for " + instId + ".");
            }
            return toTicker(ticker, instId);
        }).toList();
        tickerSnapshotWriter.upsert(tickers, "rest");
        return tickers;
    }

    public CryptoTicker getTicker(String rawInstId) {
        String instId = validateInstId(rawInstId);
        JsonNode data = requestData("/api/v5/market/ticker", instId, null, null, null);
        // Reject a mismatched or ambiguous provider response before it can update another instrument's snapshot.
        if (data == null || !data.isArray() || data.size() != 1 || !data.get(0).isObject()
                || !data.get(0).path("instId").isTextual() || !instId.equals(data.get(0).path("instId").asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Market data service returned an invalid ticker for the requested instrument.");
        }
        CryptoTicker ticker = toTicker(data.get(0), instId);
        tickerSnapshotWriter.upsert(List.of(ticker), "rest");
        return ticker;
    }

    public void validateStreamBatch(StreamBatch batch) {
        if (batch == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Stream batch is required.");
        List<JsonNode> rawTickers = batch.tickers() == null ? List.of() : batch.tickers();
        List<StreamCandle> rawCandles = batch.candles() == null ? List.of() : batch.candles();
        if (rawTickers.size() > 32 || rawCandles.size() > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Stream batch exceeds 32 tickers or 128 candles.");
        }
        if (rawTickers.isEmpty() && rawCandles.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Stream batch must contain at least one market record.");
        }
        for (JsonNode raw : rawTickers) {
            if (raw == null || !raw.isObject()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid ticker stream record.");
            String instId = validateInstId(text(raw, "instId", ""));
            if (instId.length() > 32 || text(raw, "baseCcy", instId.split("-")[0]).length() > 16
                    || text(raw, "quoteCcy", instId.split("-")[1]).length() > 16) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ticker identifiers exceed the supported length.");
            }
            validateStreamTimestamp(raw.path("ts").asText());
            validateMarketDecimal(raw.path("last"), true);
            validateMarketDecimal(raw.path("open24h"), false);
            validateMarketDecimal(raw.path("high24h"), false);
            validateMarketDecimal(raw.path("low24h"), false);
            validateMarketDecimal(raw.path("vol24h"), false);
            if (raw.hasNonNull("volCcy24h")) validateMarketDecimal(raw.path("volCcy24h"), false);
        }
        for (StreamCandle raw : rawCandles) {
            if (raw == null || raw.bar() == null || !Set.of("15m", "1H", "4H", "1W").contains(raw.bar())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid candle stream period.");
            }
            validateInstId(raw.instId());
            HistorySelection selection = historySelection(null, raw.bar());
            String bar = selection.bar();
            JsonNode row = raw.data();
            if (row == null || !row.isArray() || row.size() < 9
                    || !Set.of("0", "1").contains(row.path(8).asText())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid candle stream record.");
            }
            Instant candleTime = validateStreamTimestamp(row.path(0).asText());
            if (!CandleTimeframes.aligned(candleTime, bar, selection.intervalMillis())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Candle timestamp does not match its period.");
            }
            BigDecimal open = validateMarketDecimal(row.path(1), true);
            BigDecimal high = validateMarketDecimal(row.path(2), true);
            BigDecimal low = validateMarketDecimal(row.path(3), true);
            BigDecimal close = validateMarketDecimal(row.path(4), true);
            validateMarketDecimal(row.path(5), false);
            validateMarketDecimal(row.path(7), false);
            if (high.compareTo(open.max(close)) < 0 || low.compareTo(open.min(close)) > 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Candle OHLC values are inconsistent.");
            }
        }
    }

    private static Instant validateStreamTimestamp(String raw) {
        try {
            long timestamp = Long.parseLong(raw);
            if (timestamp <= 0 || timestamp > Instant.now().plusSeconds(300).toEpochMilli()) throw new IllegalArgumentException();
            return Instant.ofEpochMilli(timestamp);
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid market timestamp.");
        }
    }

    private static BigDecimal validateMarketDecimal(JsonNode raw, boolean positive) {
        BigDecimal value = decimal(raw);
        if (value == null || value.precision() > 36 || value.scale() > 18 || (long) value.precision() - value.scale() > 18
                || value.signum() < 0 || positive && value.signum() == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid market decimal.");
        }
        return value;
    }

    private static CryptoTicker toTicker(JsonNode ticker, String fallbackInstId) {
        String volume24h = text(ticker, "vol24h", null);
        String volumeCcy24h = text(ticker, "volCcy24h", null);
        String instId = text(ticker, "instId", fallbackInstId).toUpperCase(Locale.ROOT);
        BigDecimal last = decimal(ticker, "last");
        BigDecimal open24h = decimal(ticker, "open24h");
        BigDecimal change = last == null || open24h == null ? null : last.subtract(open24h);
        BigDecimal percent = change == null || open24h.signum() == 0
                ? null
                : change.multiply(BigDecimal.valueOf(100)).divide(open24h, 2, RoundingMode.HALF_UP);
        String[] currencies = instId.split("-");
        String baseCcy = text(ticker, "baseCcy", currencies[0]);
        String quoteCcy = text(ticker, "quoteCcy", currencies[1]);

        return new CryptoTicker(
                instId,
                ASSET_NAMES.getOrDefault(baseCcy, baseCcy),
                baseCcy,
                quoteCcy,
                instrumentType(instId),
                instantText(text(ticker, "ts", null)),
                last,
                open24h,
                change,
                percent,
                decimal(ticker, "high24h"),
                decimal(ticker, "low24h"),
                volume24h,
                volumeCcy24h,
                instId.endsWith("-SWAP") ? null : volumeCcy24h);
    }

    public List<Candle> getHistory(String rawInstId, String rawRange) {
        return getHistory(rawInstId, rawRange, null);
    }

    public List<Candle> getHistory(String rawInstId, String rawRange, String rawBar) {
        return getHistoryPage(rawInstId, rawRange, rawBar, null, null, "auto").candles();
    }

    public CandleHistoryPage getHistoryPage(String rawInstId, String rawRange, String rawBar,
            Long before, Integer rawLimit, String source) {
        return getHistoryPage(rawInstId, rawRange, rawBar, before, rawLimit, source, false);
    }

    public CandleHistoryPage getQuantHistoryPage(String instId, String bar, Long before, int limit, String source) {
        return getHistoryPage(instId, "1M", bar, before, limit, source, true);
    }

    /** Metadata-only count of confirmed closed candles in [startMs, endMs). */
    public long coverageWindow(String instId, String bar, long startMs, long endMs) {
        return candleHistoryRepository.coverage(instId, bar, startMs, endMs);
    }

    private CandleHistoryPage getHistoryPage(String rawInstId, String rawRange, String rawBar,
            Long before, Integer rawLimit, String source, boolean serverOnly) {
        String instId = validateInstId(rawInstId);
        HistorySelection selection = historySelection(rawRange, rawBar);
        if (before != null && before <= 0 || rawLimit != null && (rawLimit < 1 || rawLimit > 300)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Before must be a positive timestamp; limit must be between 1 and 300.");
        }
        if (!Set.of("auto", "database").contains(source)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Source must be auto or database.");
        }
        Instant now = clock.instant();
        // A lookback range describes a time window. Count-only reads can otherwise
        // fill missing recent data with candles from months or years earlier.
        RangeWindow window = before == null && (rawBar == null || rawBar.isBlank())
                ? rangeWindow(rawRange, selection.intervalMillis(), now) : null;
        int limit = rawLimit == null ? (window == null ? selection.limit() : window.capacity()) : rawLimit;
        Instant recentBoundary = now.minusMillis(RECENT_CANDLE_CAPACITY * selection.intervalMillis());
        boolean databaseOnly = "database".equals(source);
        var byTime = new TreeMap<String, Candle>();
        readCachedCandles(instId, selection.bar(), before, limit, serverOnly)
                .forEach(candle -> byTime.put(candle.datetime(), candle));
        var apiByTime = new TreeMap<String, Candle>();
        var apiChosen = new HashSet<String>();
        String warning = null;
        boolean upstreamHasMore = false;

        if (!databaseOnly) {
            try {
                String after = before == null ? null : before.toString();
                boolean historical = before != null && before <= recentBoundary.toEpochMilli();
                while (apiByTime.size() < limit) {
                    if (after != null && Long.parseLong(after) <= recentBoundary.toEpochMilli()) historical = true;
                    int pageSize = Math.min(limit - apiByTime.size(), historical ? 100 : 300);
                    String path = historical ? "/api/v5/market/history-candles" : "/api/v5/market/candles";
                    JsonNode values = requestData(path, instId, selection.bar(), pageSize, after);
                    int previousSize = apiByTime.size();
                    var fetchedPage = new TreeMap<String, Candle>();
                    addCandles(fetchedPage, values);
                    validateAlignedCandles(selection.bar(), fetchedPage.values());
                    if (fetchedPage.isEmpty()) {
                        if (!historical) {
                            // The recent endpoint only exposes 1440 candles. Its
                            // empty page is a boundary, not the beginning of history.
                            historical = true;
                            continue;
                        }
                        upstreamHasMore = false;
                        break;
                    }
                    long nextAfter = Instant.parse(fetchedPage.firstKey()).toEpochMilli();
                    if (after != null) {
                        long pageBefore = Long.parseLong(after);
                        if (fetchedPage.values().stream()
                                .anyMatch(candle -> Instant.parse(candle.datetime()).toEpochMilli() >= pageBefore)) {
                            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                                    "Market data service returned a non-advancing history page.");
                        }
                    }
                    apiByTime.putAll(fetchedPage);
                    if (apiByTime.size() == previousSize) {
                        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                                "Market data service returned a non-advancing history page.");
                    }
                    after = Long.toString(nextAfter);
                    upstreamHasMore = true;
                    if (values.size() < pageSize) {
                        if (historical) {
                            upstreamHasMore = false;
                            break;
                        }
                        historical = true;
                    }
                }
            } catch (ResponseStatusException exception) {
                // A failed older-page read must remain retryable, even when the
                // saved page happens to be the last one in the local database.
                if (exception instanceof CandleConflictException || before != null) throw exception;
                if (byTime.isEmpty() && apiByTime.isEmpty()) throw exception;
                warning = "实时行情暂不可用，显示已保存的 K 线。";
                upstreamHasMore = true;
            }
            List<Candle> fetched = apiByTime.values().stream()
                    .filter(candle -> before == null || Instant.parse(candle.datetime()).toEpochMilli() < before)
                    .toList();
            for (Candle candle : fetched) {
                Candle selected = mergeSnapshot(byTime.get(candle.datetime()), candle, now, selection.intervalMillis());
                byTime.put(candle.datetime(), selected);
                if (selected == candle) apiChosen.add(candle.datetime());
            }
            candleHistoryWriter.upsert(instId, selection.bar(),
                    fetched.stream().map(candle -> byTime.get(candle.datetime())).toList());
        }

        List<Candle> available = byTime.values().stream()
                .filter(candle -> window == null || Instant.parse(candle.datetime()).toEpochMilli() >= window.start())
                .toList();
        List<Candle> candles = List.copyOf(available.subList(Math.max(0, available.size() - limit), available.size()));
        int apiCount = (int) candles.stream().filter(candle -> apiChosen.contains(candle.datetime())).count();
        int databaseCount = candles.size() - apiCount;
        String actualSource = apiCount == 0 ? "database" : databaseCount == 0 ? "api" : "mixed";
        Long nextBefore = candles.isEmpty() ? null : Instant.parse(candles.get(0).datetime()).toEpochMilli();
        boolean hasMore = nextBefore != null && (!databaseOnly && upstreamHasMore
                || (serverOnly ? !candleHistoryRepository.readServerDescending(instId, selection.bar(), nextBefore, 1).isEmpty()
                        : candleHistoryRepository.existsBefore(instId, selection.bar(), nextBefore)));
        return new CandleHistoryPage(candles, instId, selection.bar(), actualSource, apiCount, databaseCount,
                nextBefore, hasMore, warning);
    }

    private static RangeWindow rangeWindow(String rawRange, long intervalMillis, Instant now) {
        String range = rawRange == null ? "1M" : rawRange.toUpperCase(Locale.ROOT);
        Instant cutoff = switch (range) {
            case "1W" -> now.minusSeconds(7 * 86_400);
            case "1M" -> now.atZone(HISTORY_ZONE).minusMonths(1).toInstant();
            case "3M" -> now.atZone(HISTORY_ZONE).minusMonths(3).toInstant();
            case "1Y" -> now.atZone(HISTORY_ZONE).minusYears(1).toInstant();
            default -> throw new IllegalArgumentException("Unsupported history range: " + range);
        };
        // OKX 1D candles open at midnight UTC+8. Keep the complete candle bucket
        // containing the cutoff, including when the cutoff falls inside a bucket.
        long offsetMillis = HISTORY_ZONE.getRules().getOffset(cutoff).getTotalSeconds() * 1000L;
        long start = Math.floorDiv(cutoff.toEpochMilli() + offsetMillis, intervalMillis) * intervalMillis - offsetMillis;
        int capacity = Math.toIntExact(Math.floorDiv(now.toEpochMilli() - start, intervalMillis) + 1);
        return new RangeWindow(start, capacity);
    }

    private static HistorySelection historySelection(String rawRange, String rawBar) {
        if (rawBar != null && !rawBar.isBlank()) {
            return switch (rawBar.trim()) {
                case "15m" -> new HistorySelection("15m", 300, 900_000L);
                case "1H" -> new HistorySelection("1H", 300, 3_600_000L);
                case "4H" -> new HistorySelection("4H", 300, 14_400_000L);
                case "1D" -> new HistorySelection("1D", 300, 86_400_000L);
                case "1W" -> new HistorySelection("1W", 300, 604_800_000L);
                default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Bar must be one of 15m, 1H, 4H, 1D or 1W.");
            };
        } else {
            String range = rawRange == null ? "1M" : rawRange.toUpperCase(Locale.ROOT);
            return switch (range) {
                case "1W" -> new HistorySelection("1H", 168, 3_600_000L);
                case "1M" -> new HistorySelection("4H", 180, 14_400_000L);
                case "3M" -> new HistorySelection("1D", 90, 86_400_000L);
                case "1Y" -> new HistorySelection("1D", 365, 86_400_000L);
                default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Range must be one of 1W, 1M, 3M or 1Y.");
            };
        }
    }

    public HistoryImportPage importHistoryPage(String rawInstId, String bar, String after, int limit) {
        String instId = validateInstId(rawInstId);
        HistoryImportPage page = fetchImportPage(instId, bar, after, limit);
        candleHistoryWriter.upsert(instId, bar, page.candles());
        return page;
    }

    HistoryImportPage fetchImportPage(String instId, String bar, String after, int limit) {
        JsonNode values = requestData("/api/v5/market/history-candles", instId, bar, limit, after);
        var byTime = new TreeMap<String, Candle>();
        addCandles(byTime, values);
        List<Candle> candles = new ArrayList<>(byTime.values());
        validateAlignedCandles(bar, candles);

        String nextAfter = values.isArray() && !values.isEmpty()
                ? values.get(values.size() - 1).path(0).asText(null)
                : null;
        return new HistoryImportPage(candles, nextAfter, values.isArray() && values.size() >= limit);
    }

    private List<Candle> readCachedCandles(String instId, String bar, Long before, int limit, boolean serverOnly) {
        List<Candle> cached = serverOnly ? candleHistoryRepository.readServerDescending(instId, bar, before, limit)
                : candleHistoryRepository.readDescending(instId, bar, before, limit);
        List<Candle> candles = cached.stream()
                .sorted(java.util.Comparator.comparing(Candle::datetime))
                .toList();
        validateAlignedCandles(bar, candles);
        return candles;
    }

    private static void validateAlignedCandles(String bar, java.util.Collection<Candle> candles) {
        if (!Set.of("1D", "1W").contains(bar)) return;
        long interval = "1D".equals(bar) ? 86_400_000L : 604_800_000L;
        for (Candle candle : candles) {
            if (!CandleTimeframes.aligned(Instant.parse(candle.datetime()), bar, interval)) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "1D candles must open at 00:00 and 1W candles at Monday 00:00 in Asia/Shanghai.");
            }
        }
    }

    private static Candle mergeSnapshot(Candle existing, Candle incoming, Instant now, long intervalMillis) {
        if (existing == null) return incoming;
        boolean existingConfirmed = Boolean.TRUE.equals(existing.confirmed());
        boolean incomingConfirmed = Boolean.TRUE.equals(incoming.confirmed());
        if (existingConfirmed && incomingConfirmed) {
            if (!sameCandleValues(existing, incoming)) throw new CandleConflictException();
            return incoming;
        }
        if (existingConfirmed) return existing;
        if (incomingConfirmed) return incoming;
        if (sameCandleValues(existing, incoming)) return incoming;
        if (evolved(incoming, existing) && !closedBucket(incoming, now, intervalMillis)) return incoming;
        return existing;
    }

    private static boolean evolved(Candle incoming, Candle existing) {
        return incoming.open().compareTo(existing.open()) == 0
                && decimalAtLeast(incoming.volume(), existing.volume())
                && decimalAtLeast(incoming.quoteVolume(), existing.quoteVolume())
                && incoming.high().compareTo(existing.high()) >= 0
                && incoming.low().compareTo(existing.low()) <= 0;
    }

    private static boolean closedBucket(Candle candle, Instant now, long intervalMillis) {
        return Instant.parse(candle.datetime()).toEpochMilli() + intervalMillis <= now.toEpochMilli();
    }

    private JsonNode requestData(String path, String instId, String bar, Integer limit, String after) {
        if ("1m".equals(bar) || "5m".equals(bar)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bar.substring(0, 1) + "分钟 K 线已停用。");
        }
        var query = new LinkedHashMap<String, String>();
        if (instId != null) query.put("instId", instId);
        if (bar != null) query.put("bar", bar);
        if (limit != null) query.put("limit", limit.toString());
        if (after != null) query.put("after", after);
        return requestData(path, query);
    }

    private JsonNode requestData(String path, Map<String, String> query) {
        return client.get(path, query);
    }

    static void addCandles(Map<String, Candle> destination, JsonNode values) {
        if (values == null || !values.isArray()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Market data service returned an invalid candle array.");
        }
        // Validate the whole page before publishing any rows. Malformed nonempty
        // responses must never look like the empty page that ends a history import.
        var parsed = new TreeMap<String, Candle>();
        values.forEach(row -> {
            if (!row.isArray() || row.size() < 9 || !Set.of("0", "1").contains(row.path(8).asText())) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Market data service returned an invalid candle row.");
            }
            try {
                Instant time = validateStreamTimestamp(row.path(0).asText());
                BigDecimal open = validateMarketDecimal(row.path(1), true);
                BigDecimal high = validateMarketDecimal(row.path(2), true);
                BigDecimal low = validateMarketDecimal(row.path(3), true);
                BigDecimal close = validateMarketDecimal(row.path(4), true);
                BigDecimal volume = validateMarketDecimal(row.path(5), false);
                validateMarketDecimal(row.path(6), false);
                BigDecimal quoteVolume = validateMarketDecimal(row.path(7), false);
                if (high.compareTo(open.max(close)) < 0 || low.compareTo(open.min(close)) > 0) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Candle OHLC values are inconsistent.");
                }
                Candle candle = new Candle(time.toString(), open, high, low, close,
                        volume.toPlainString(), quoteVolume.toPlainString(), "1".equals(row.path(8).asText()));
                Candle previous = parsed.get(time.toString());
                if (previous == null) {
                    parsed.put(time.toString(), candle);
                } else if (!sameCandleValues(previous, candle)) {
                    throw new CandleConflictException();
                } else if (!Boolean.TRUE.equals(previous.confirmed()) && Boolean.TRUE.equals(candle.confirmed())) {
                    parsed.put(time.toString(), candle);
                }
            } catch (CandleConflictException conflict) {
                throw conflict;
            } catch (ResponseStatusException exception) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Market data service returned invalid candle values.", exception);
            }
        });
        for (Candle candle : parsed.values()) {
            Candle previous = destination.get(candle.datetime());
            if (previous == null) {
                destination.put(candle.datetime(), candle);
            } else if (!sameCandleValues(previous, candle)) {
                throw new CandleConflictException();
            } else if (!Boolean.TRUE.equals(previous.confirmed()) && Boolean.TRUE.equals(candle.confirmed())) {
                destination.put(candle.datetime(), candle);
            }
        }
    }

    private static final class CandleConflictException extends ResponseStatusException {
        private CandleConflictException() {
            super(HttpStatus.BAD_GATEWAY, "Market data service returned conflicting duplicate candles.");
        }
    }

    private static boolean sameCandleValues(Candle left, Candle right) {
        return Objects.equals(left.datetime(), right.datetime())
                && left.open().compareTo(right.open()) == 0 && left.high().compareTo(right.high()) == 0
                && left.low().compareTo(right.low()) == 0 && left.close().compareTo(right.close()) == 0
                && decimalText(left.volume(), right.volume()) && decimalText(left.quoteVolume(), right.quoteVolume());
    }

    private static boolean decimalText(String left, String right) {
        try {
            return new BigDecimal(left).compareTo(new BigDecimal(right)) == 0;
        } catch (RuntimeException exception) {
            return left != null && left.equals(right);
        }
    }

    private static boolean decimalAtLeast(String left, String right) {
        try {
            return new BigDecimal(left).compareTo(new BigDecimal(right)) >= 0;
        } catch (RuntimeException exception) {
            return left != null && left.equals(right);
        }
    }

    static String validateInstId(String rawInstId) {
        String instId = rawInstId == null ? "" : rawInstId.trim().toUpperCase(Locale.ROOT);
        if (!isValidInstrument(instId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Invalid instrument. Use BTC-USDT or BTC-USDT-SWAP.");
        }
        String[] currencies = instId.split("-");
        if (REMOVED_ASSETS.contains(currencies[0]) || REMOVED_ASSETS.contains(currencies[1])) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "该交易品种已停用：" + instId + "。");
        }
        return instId;
    }

    private static boolean isValidInstrument(String instId) {
        return VALID_INST_ID.matcher(instId).matches();
    }

    private static String instrumentType(String instId) {
        return instId.endsWith("-SWAP") ? "SWAP" : "SPOT";
    }

    private static String text(JsonNode node, String field, String fallback) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() || value.asText().isBlank() ? fallback : value.asText();
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        return decimal(node.path(field));
    }

    private static BigDecimal decimal(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || node.asText().isBlank()) return null;
        try {
            return new BigDecimal(node.asText());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String instantText(String epochMillis) {
        if (epochMillis == null || epochMillis.isBlank()) return null;
        try {
            return DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(Long.parseLong(epochMillis)));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private record HistorySelection(String bar, int limit, long intervalMillis) { }
    private record RangeWindow(long start, int capacity) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CandleHistoryPage(List<Candle> candles, String instId, String bar, String source,
            int apiCandles, int databaseCandles, Long nextBefore, boolean hasMore, String warning) { }

    public record StreamBatch(List<JsonNode> tickers, List<StreamCandle> candles) { }
    public record StreamCandle(String instId, String bar, JsonNode data) { }

    public record HistoryImportPage(List<Candle> candles, String nextAfter, boolean hasMore) { }
}
