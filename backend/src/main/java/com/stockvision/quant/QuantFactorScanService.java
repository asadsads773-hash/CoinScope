package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class QuantFactorScanService {
    private static final Set<String> FIELDS = Set.of("instIds", "bar", "bars", "horizon");
    private final QuantTradingService history;
    private final QuantServiceClient quant;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Semaphore slots = new Semaphore(2);

    @Autowired
    public QuantFactorScanService(QuantTradingService history, QuantServiceClient quant, ObjectMapper mapper) {
        this(history, quant, mapper, Clock.systemUTC());
    }

    QuantFactorScanService(QuantTradingService history, QuantServiceClient quant, ObjectMapper mapper, Clock clock) {
        this.history = history;
        this.quant = quant;
        this.mapper = mapper;
        this.clock = clock;
    }

    public JsonNode scan(JsonNode input) {
        Validated validated = validate(input);
        if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "因子扫描繁忙，请稍后重试。");
        try {
            return scan(prepareSnapshot(validated.instruments(), validated.bar(), validated.interval(),
                    validated.bars(), validated.horizon(), null));
        } finally {
            slots.release();
        }
    }

    PreparedSnapshot prepareSnapshot(JsonNode input, Long fixedClosedThrough) {
        Validated validated = validate(input);
        return prepareSnapshot(validated.instruments(), validated.bar(), validated.interval(), validated.bars(),
                validated.horizon(), fixedClosedThrough);
    }

    private Validated validate(JsonNode input) {
        if (input == null || !input.isObject() || input.size() != FIELDS.size() || !FIELDS.stream().allMatch(input::has)) {
            throw invalid("请提供合约、周期、K 线根数和观察期。");
        }
        JsonNode ids = input.path("instIds");
        if (!ids.isArray() || ids.isEmpty() || ids.size() > 4) throw invalid("请选择 1 至 4 个永续合约。");
        var instruments = new LinkedHashSet<String>();
        for (JsonNode id : ids) {
            if (!QuantInstruments.swap(id.textValue()) || !instruments.add(id.textValue())) {
                throw invalid("请选择不同的有效 OKX USDT 永续合约。");
            }
        }
        String bar = input.path("bar").asText();
        Long interval = QuantBacktestRequest.intervalMillis(bar);
        if (interval == null) throw invalid("因子扫描周期仅支持 15m、1H、4H。");
        int bars = integer(input.path("bars"));
        int horizon = integer(input.path("horizon"));
        if (bars < 300 || bars > 600) throw invalid("K 线根数应为 300 至 600。");
        if (!Set.of(1, 3, 6).contains(horizon)) throw invalid("观察期应为 1、3 或 6 根 K 线。");
        return new Validated(Collections.unmodifiableSet(instruments), bar, interval, bars, horizon);
    }

    private PreparedSnapshot prepareSnapshot(Set<String> instruments, String bar, long interval, int bars, int horizon,
                                             Long fixedClosedThrough) {
        var prepared = snapshot(instruments, bar, interval, bars, horizon, fixedClosedThrough);
        return new PreparedSnapshot(prepared.snapshot(), prepared.unavailable(), null);
    }

    private ObjectNode scan(PreparedSnapshot prepared) {
        JsonNode raw = quant.factorScan(prepared.snapshot());
        if (!(raw instanceof ObjectNode report) || !report.path("results").isArray()
                || report.path("results").size() != prepared.snapshot().path("series").size()
                || !report.path("inputSha256").isTextual()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回的因子报告不完整。");
        }
        var response = report.deepCopy();
        response.set("snapshot", prepared.snapshot());
        response.set("unavailable", prepared.unavailable());
        return response;
    }

    private SnapshotBuild snapshot(Set<String> instruments, String bar, long interval, int bars, int horizon,
                                   Long fixedClosedThrough) {
        // Use one closed-bar boundary across the batch, with the same confirmation grace as the BTC event scan.
        long end = fixedClosedThrough == null
                ? Math.floorDiv(clock.millis() - 15_000, interval) * interval
                : fixedClosedThrough;
        if (end <= 0 || end % interval != 0) throw invalid("冻结收盘时间与扫描周期不对齐。");
        var snapshot = mapper.createObjectNode().put("bar", bar).put("bars", bars).put("horizon", horizon)
                .put("closedThrough", end);
        var series = snapshot.putArray("series");
        var unavailable = mapper.createArrayNode();
        for (String instId : instruments) {
            try {
                var candles = history.confirmedWindow(instId, bar, end - bars * interval, end);
                var closes = mapper.createArrayNode();
                for (var candle : candles) {
                    double close = candle.close().doubleValue();
                    if (!Double.isFinite(close) || close <= 0) {
                        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "收盘价无效。");
                    }
                    closes.add(close);
                }
                series.addObject().put("instId", instId).set("closes", closes);
            } catch (ResponseStatusException exception) {
                unavailable.addObject().put("instId", instId)
                        .put("detail", "无法取得所选区间的连续已收盘 K 线。");
            }
        }
        return new SnapshotBuild(snapshot, unavailable);
    }

    record PreparedSnapshot(ObjectNode snapshot, JsonNode unavailable, JsonNode report) { }
    private record SnapshotBuild(ObjectNode snapshot, JsonNode unavailable) { }
    private record Validated(Set<String> instruments, String bar, long interval, int bars, int horizon) { }

    private static int integer(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : -1;
    }

    private static ResponseStatusException invalid(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }
}
