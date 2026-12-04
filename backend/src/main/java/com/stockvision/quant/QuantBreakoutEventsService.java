package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.Candle;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class QuantBreakoutEventsService {
    private static final String INSTRUMENT = "BTC-USDT-SWAP";
    private static final long FOUR_HOURS = 14_400_000L;
    private static final long FIFTEEN_MINUTES = 900_000L;
    // 90 days of eligible levels, plus indicator and pivot warmup.
    private static final int WARMUP_BARS = 90 * 6 + 14 + 4;
    private final QuantTradingService history;
    private final QuantServiceClient quant;
    private final ObjectMapper mapper;
    private final Clock clock;
    private CachedEvents cache;

    @Autowired
    public QuantBreakoutEventsService(QuantTradingService history, QuantServiceClient quant, ObjectMapper mapper) {
        this(history, quant, mapper, Clock.systemUTC());
    }

    QuantBreakoutEventsService(QuantTradingService history, QuantServiceClient quant, ObjectMapper mapper, Clock clock) {
        this.history = history;
        this.quant = quant;
        this.mapper = mapper;
        this.clock = clock;
    }

    public synchronized JsonNode evaluate(int bars) {
        if (bars < 100 || bars > 1200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "事件扫描范围应为 100 至 1200 根 4 小时 K 线。");
        }
        // Allow the public feed a short interval to mark the most recent candle confirmed.
        long now = clock.millis() - 15_000;
        long end15m = Math.floorDiv(now, FIFTEEN_MINUTES) * FIFTEEN_MINUTES;
        if (cache != null && cache.end15m() == end15m && cache.bars() == bars) return cache.report();
        long end4h = Math.floorDiv(now, FOUR_HOURS) * FOUR_HOURS;
        long scanStart = end4h - bars * FOUR_HOURS;
        var payload = mapper.createObjectNode().put("scanStart", scanStart).put("end15m", end15m);
        appendCandles(payload.putArray("candles4h"), history.confirmedWindow(INSTRUMENT, "4H",
                scanStart - WARMUP_BARS * FOUR_HOURS, end4h));
        JsonNode windows = quant.breakoutEvents(payload).path("windows");
        if (!windows.isArray() || windows.size() > bars) throw invalidReport();
        ArrayNode candles15m = payload.putArray("candles15m");
        long previousEnd = scanStart;
        for (JsonNode window : windows) {
            long start = window.path("start").asLong(-1);
            long end = window.path("end").asLong(-1);
            if (start <= scanStart || start < previousEnd || start % FOUR_HOURS != 0
                    || end <= start || end > end15m || end % FIFTEEN_MINUTES != 0) throw invalidReport();
            appendCandles(candles15m, history.confirmedWindow(INSTRUMENT, "15m", start, end));
            previousEnd = end;
        }
        JsonNode raw = quant.breakoutEvents(payload);
        if (!(raw instanceof ObjectNode report) || !report.path("events").isArray()
                || !report.path("counts").isObject()) throw invalidReport();
        ObjectNode result = report.deepCopy().put("instId", INSTRUMENT)
                .put("latest4hClose", Instant.ofEpochMilli(end4h).toString())
                .put("latest15mClose", Instant.ofEpochMilli(end15m).toString())
                .put("scanStart", Instant.ofEpochMilli(scanStart).toString())
                .put("bars", bars);
        cache = new CachedEvents(end15m, bars, result);
        return result;
    }

    private static void appendCandles(ArrayNode destination, List<Candle> candles) {
        for (Candle candle : candles) {
            destination.addArray().add(Instant.parse(candle.datetime()).toEpochMilli())
                    .add(candle.open().doubleValue()).add(candle.high().doubleValue())
                    .add(candle.low().doubleValue()).add(candle.close().doubleValue());
        }
    }

    private static ResponseStatusException invalidReport() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回的 BTC 突破事件数据不完整。");
    }

    private record CachedEvents(long end15m, int bars, JsonNode report) { }
}
