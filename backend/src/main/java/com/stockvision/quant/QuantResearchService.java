package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.CryptoFundingService;
import com.stockvision.crypto.CryptoOrderFlowService;
import com.stockvision.crypto.FundingRate;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Read-only research adapter. No account, execution gateway, live runtime, or importer is used. */
@Service
public class QuantResearchService {
    private static final int BARS = 300;
    private final QuantTradingService history;
    private final CryptoOrderFlowService orderFlow;
    private final CryptoFundingService funding;
    private final QuantServiceClient runtime;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    @Autowired
    public QuantResearchService(QuantTradingService history, CryptoOrderFlowService orderFlow,
            CryptoFundingService funding, QuantServiceClient runtime, ObjectMapper mapper) {
        this(history, orderFlow, funding, runtime, mapper, Clock.systemUTC());
    }

    QuantResearchService(QuantTradingService history, CryptoOrderFlowService orderFlow,
            CryptoFundingService funding, QuantServiceClient runtime, ObjectMapper mapper, Clock clock) {
        this.history = history; this.orderFlow = orderFlow; this.funding = funding;
        this.runtime = runtime; this.mapper = mapper; this.clock = clock;
    }

    public JsonNode research(String rawInstId, String rawBar) {
        Selection selection = selection(rawInstId, rawBar);
        String instId = selection.instId();
        String bar = selection.bar();
        long interval = selection.interval();
        if (cache.size() >= 128) {
            cache.entrySet().removeIf(entry -> !clock.instant().isBefore(entry.getValue().expiresAt()));
            if (cache.size() >= 128) cache.keySet().stream().findFirst().ifPresent(cache::remove);
        }
        Cached result = cache.compute(instId + "|" + bar, (key, previous) -> {
            Instant now = clock.instant();
            if (previous != null && now.isBefore(previous.expiresAt())
                    && previous.closedBarMillis() == latestClosed(interval, now)) return previous;
            Loaded loaded = load(instId, bar, interval);
            ObjectNode value = loaded.value();
            long closedBar = Instant.parse(value.path("dataRange").path("end").asText()).toEpochMilli();
            Instant expiresAt = clock.instant().plusSeconds(25);
            Instant boundary = Instant.ofEpochMilli(closedBar + 2 * interval);
            if (boundary.isBefore(expiresAt)) expiresAt = boundary;
            if (loaded.sourceExpiresAt() != null && loaded.sourceExpiresAt().isBefore(expiresAt)) expiresAt = loaded.sourceExpiresAt();
            return new Cached(value, closedBar, expiresAt);
        });
        // Do not allow callers to mutate the cached JSON object.
        return result.value().deepCopy();
    }

    /**
     * Freezes the same validated public-market input used by the read-only research adapter,
     * without invoking the legacy quant runtime. The returned tree contains no account data.
     */
    public ObjectNode frozenInput(String rawInstId, String rawBar) {
        Selection selection = selection(rawInstId, rawBar);
        Input input = collect(selection.instId(), selection.bar(), selection.interval());
        ObjectNode frozen = input.payload().deepCopy();
        frozen.put("dataSource", input.selected().path("dataSource").asText("unknown"))
                .put("dataScope", "OKX 当前永续合约；配对研究仅使用 BTC / ETH，同步的已收盘行情。")
                .put("actualBars", input.candles().size())
                .put("pairedInstId", input.pairedInstId());
        frozen.putObject("dataRange").put("start", input.candles().get(0).path("datetime").asText())
                .put("end", input.candles().get(input.candles().size() - 1).path("datetime").asText());
        if (input.pairedSource() == null) frozen.putNull("pairedDataSource");
        else frozen.put("pairedDataSource", input.pairedSource());
        if (input.selected().hasNonNull("dataWarning")) frozen.set("dataWarning", input.selected().get("dataWarning"));
        return frozen;
    }

    /**
     * Freezes a historical 4H window using only candles already closed at the original cutoff.
     * Live order flow and funding are deliberately excluded because they cannot be reconstructed
     * for a missed close without introducing later information.
     */
    public ObjectNode frozenInput(String rawInstId, String rawBar, Instant closedAt) {
        Selection selection = selection(rawInstId, rawBar);
        if (closedAt == null || Math.floorMod(closedAt.toEpochMilli(), selection.interval()) != 0) {
            throw invalid("原收盘时间未对齐研究周期，无法冻结历史输入。");
        }
        String instId = selection.instId();
        long interval = selection.interval();
        QuantBacktestRequest request = new QuantBacktestRequest("adx-regime", instId, selection.bar(), BARS,
                mapper.createObjectNode().put("templateId", "adx-regime").put("instId", instId)
                        .put("bar", selection.bar()).put("bars", BARS));
        ObjectNode selected = history.prepareClosedHistory(request, closedAt);
        ArrayNode candles = candleArray(selected);
        requireCutoff(candles, closedAt, interval);

        String pairedInstId = "BTC-USDT-SWAP".equals(instId) ? "ETH-USDT-SWAP"
                : "ETH-USDT-SWAP".equals(instId) ? "BTC-USDT-SWAP" : null;
        ArrayNode checks = mapper.createArrayNode();
        check(checks, "candles", "ready", "按原收盘时间冻结 300 根连续已收盘 K 线，不包含截止时间后的数据。");
        ArrayNode pairedCandles = mapper.createArrayNode();
        String pairedSource = null;
        if (pairedInstId == null) {
            check(checks, "pairedCandles", "unsupported", "配对模型仅研究 BTC / ETH；当前合约仍可计算 P0 / P1 行情信号。");
        } else try {
            QuantBacktestRequest pairedRequest = new QuantBacktestRequest("adx-regime", pairedInstId,
                    selection.bar(), BARS, mapper.createObjectNode().put("templateId", "adx-regime")
                            .put("instId", pairedInstId).put("bar", selection.bar()).put("bars", BARS));
            ObjectNode paired = history.prepareClosedHistory(pairedRequest, closedAt);
            pairedCandles = candleArray(paired);
            requireCutoff(pairedCandles, closedAt, interval);
            for (int index = 0; index < candles.size(); index++) {
                if (!candles.get(index).path("datetime").asText()
                        .equals(pairedCandles.get(index).path("datetime").asText())) {
                    throw new IllegalArgumentException();
                }
            }
            pairedSource = paired.path("dataSource").asText("unknown");
            check(checks, "pairedCandles", "ready", "BTC / ETH 使用同一原截止时间的已收盘窗口。");
        } catch (RuntimeException exception) {
            pairedCandles = mapper.createArrayNode();
            check(checks, "pairedCandles", stale(exception) ? "stale" : "unavailable",
                    "配对品种在原截止时间的历史行情不足或窗口未对齐。");
        }
        check(checks, "orderFlow", "unavailable", "历史补查不引用原截止时间之后的实时订单流。");
        check(checks, "funding", "unavailable", "历史补查不引用原截止时间之后的实时资金费率。");

        ObjectNode payload = mapper.createObjectNode().put("instId", instId).put("bar", selection.bar())
                .put("pairedInstId", pairedInstId).put("observedAt", closedAt.toString());
        payload.set("candles", candles);
        payload.set("pairedCandles", pairedCandles);
        payload.putNull("orderFlow");
        payload.putNull("funding");
        payload.set("dataChecks", checks);
        ObjectNode frozen = payload.deepCopy();
        frozen.put("dataSource", selected.path("dataSource").asText("unknown"))
                .put("dataScope", "按原 4H 收盘时间冻结的历史研究输入；不引用截止时间后的主动成交或资金费率。")
                .put("actualBars", candles.size())
                .put("pairedInstId", pairedInstId);
        frozen.putObject("dataRange")
                .put("start", candles.get(0).path("datetime").asText())
                .put("end", candles.get(candles.size() - 1).path("datetime").asText());
        if (pairedSource == null) frozen.putNull("pairedDataSource"); else frozen.put("pairedDataSource", pairedSource);
        return frozen;
    }

    private Loaded load(String instId, String bar, long interval) {
        Input input = collect(instId, bar, interval);
        ObjectNode payload = input.payload();
        ArrayNode candles = input.candles();
        JsonNode flow = input.flow();
        JsonNode rate = input.rate();
        JsonNode result = runtime.research(payload);
        if (result == null || !result.isObject() || !instId.equals(result.path("instId").asText())
                || !bar.equals(result.path("bar").asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回了无效策略研究结果。");
        }
        ObjectNode response = result.deepCopy();
        response.put("dataSource", input.selected().path("dataSource").asText("unknown"))
                .put("dataScope", "OKX 当前永续合约；配对研究仅使用 BTC / ETH，同步的已收盘行情。")
                .put("actualBars", candles.size()).put("executionMode", "research");
        response.putObject("dataRange").put("start", candles.get(0).path("datetime").asText())
                .put("end", candles.get(candles.size() - 1).path("datetime").asText());
        response.put("pairedInstId", input.pairedInstId());
        if (input.pairedSource() == null) response.putNull("pairedDataSource"); else response.put("pairedDataSource", input.pairedSource());
        if (input.selected().hasNonNull("dataWarning")) response.set("dataWarning", input.selected().get("dataWarning"));
        Instant sourceExpiresAt = null;
        if (flow != null) sourceExpiresAt = Instant.parse(flow.path("updatedAt").asText()).plusSeconds(600);
        if (rate != null && !rate.path("stale").asBoolean()) {
            Instant fundingExpiresAt = Instant.parse(rate.path("datetime").asText()).plusSeconds(120);
            if (sourceExpiresAt == null || fundingExpiresAt.isBefore(sourceExpiresAt)) sourceExpiresAt = fundingExpiresAt;
        }
        return new Loaded(response, sourceExpiresAt);
    }

    private Input collect(String instId, String bar, long interval) {
        ObjectNode selected = history(instId, bar);
        ArrayNode candles = candleArray(selected);
        requireCurrent(candles, interval);
        String pairedInstId = "BTC-USDT-SWAP".equals(instId) ? "ETH-USDT-SWAP"
                : "ETH-USDT-SWAP".equals(instId) ? "BTC-USDT-SWAP" : null;
        ArrayNode checks = mapper.createArrayNode();
        check(checks, "candles", "ready", "当前品种 300 根连续已收盘 K 线，含最新已收盘时间桶。");
        ArrayNode pairedCandles = mapper.createArrayNode();
        String pairedSource = null;
        if (pairedInstId == null) {
            check(checks, "pairedCandles", "unsupported", "配对模型仅研究 BTC / ETH；当前合约仍可计算 P0 / P1 行情信号。");
        } else try {
            ObjectNode paired = history(pairedInstId, bar);
            ArrayNode rows = candleArray(paired);
            requireCurrent(rows, interval);
            if (rows.size() != candles.size()) throw new IllegalArgumentException();
            for (int index = 0; index < rows.size(); index++) {
                if (!rows.get(index).path("datetime").asText().equals(candles.get(index).path("datetime").asText())) {
                    throw new IllegalArgumentException();
                }
            }
            pairedCandles = rows;
            pairedSource = paired.path("dataSource").asText("unknown");
            check(checks, "pairedCandles", "ready", "BTC / ETH 使用相同周期和时间窗口的已收盘 K 线。");
        } catch (RuntimeException exception) {
            check(checks, "pairedCandles", stale(exception) ? "stale" : "unavailable", "配对品种行情不足、延迟或时间窗口未对齐，统计套利信号暂不生成。");
        }

        JsonNode flow = null;
        try {
            CryptoOrderFlowService.OrderFlow value = orderFlow.getOrderFlow(instId);
            if (value == null || !instId.equals(value.instId()) || !"CONTRACTS".equals(value.marketType())
                    || !"OKX".equals(value.source()) || value.points() == null || value.points().isEmpty()) throw new IllegalArgumentException();
            if (!recent(value.updatedAt(), 600)) {
                check(checks, "orderFlow", "stale", "主动成交统计已延迟，订单流研究暂不可用。");
            } else {
                flow = mapper.valueToTree(value);
                check(checks, "orderFlow", "ready", "当前永续合约的 5 分钟主动成交统计；CVD 仅覆盖返回窗口。");
            }
        } catch (RuntimeException exception) {
            check(checks, "orderFlow", unsupported(exception) ? "unsupported" : "unavailable",
                    "当前合约的主动成交统计暂不可用，不使用价格或总成交量推算买卖方向。");
        }

        JsonNode rate = null;
        try {
            FundingRate value = funding.getRate(instId);
            if (value == null || !instId.equals(value.instId()) || value.fundingRate() == null) throw new IllegalArgumentException();
            boolean stale = value.stale() || !recent(value.datetime(), 120);
            rate = mapper.valueToTree(value);
            if (stale) ((ObjectNode) rate).put("stale", true);
            check(checks, "funding", stale ? "stale" : "ready", stale
                    ? "资金费率为已保存或延迟数据，仅供查阅，不生成资金费率信号。"
                    : "公开预估资金费率；最终费率以结算为准。");
        } catch (RuntimeException exception) {
            check(checks, "funding", unsupported(exception) ? "unsupported" : "unavailable", "当前合约的资金费率暂不可用，资金费率研究暂不生成。");
        }

        // The independent public requests can span a bar boundary; never research an earlier closed window as current.
        requireCurrent(candles, interval);
        ObjectNode payload = mapper.createObjectNode().put("instId", instId).put("bar", bar)
                .put("pairedInstId", pairedInstId).put("observedAt", clock.instant().toString());
        payload.set("candles", candles); payload.set("pairedCandles", pairedCandles);
        payload.set("orderFlow", flow == null ? mapper.nullNode() : flow);
        payload.set("funding", rate == null ? mapper.nullNode() : rate);
        payload.set("dataChecks", checks);
        return new Input(payload, selected, candles, pairedInstId, pairedSource, flow, rate);
    }

    private static Selection selection(String rawInstId, String rawBar) {
        String instId = rawInstId == null ? "" : rawInstId.trim().toUpperCase(Locale.ROOT);
        if (!QuantInstruments.swap(instId)) throw invalid("策略研究需要有效的 OKX USDT 永续合约。");
        String bar = rawBar == null ? "" : rawBar.trim();
        Long interval = QuantBacktestRequest.intervalMillis(bar);
        if (interval == null) throw invalid("策略研究周期仅支持 15m、1H、4H。");
        return new Selection(instId, bar, interval);
    }

    private ObjectNode history(String instId, String bar) {
        ObjectNode payload = mapper.createObjectNode().put("instId", instId).put("bar", bar).put("bars", BARS);
        // This is an internal read request, already validated above. The existing history adapter validates
        // prices, volumes, confirmation, contiguity, pagination and the latest closed bar before returning.
        return history.prepareLiveHistory(new QuantBacktestRequest("adx-regime", instId, bar, BARS, payload));
    }

    private static ArrayNode candleArray(ObjectNode payload) {
        if (payload == null || !payload.path("candles").isArray() || payload.path("candles").size() != BARS) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "策略研究需要 300 根连续已收盘 K 线。");
        }
        return (ArrayNode) payload.path("candles");
    }

    private void requireCurrent(ArrayNode candles, long interval) {
        try {
            long returned = Instant.parse(candles.get(candles.size() - 1).path("datetime").asText()).toEpochMilli();
            if (returned == latestClosed(interval, clock.instant())) return;
        } catch (RuntimeException ignored) { /* Report an explicit data error instead of passing malformed history. */ }
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "最近已收盘 K 线尚未同步，策略研究暂不可用，请稍后重试。");
    }

    private static void requireCutoff(ArrayNode candles, Instant closedAt, long interval) {
        try {
            Instant expected = closedAt.minusMillis(interval);
            Instant returned = Instant.parse(candles.get(candles.size() - 1).path("datetime").asText());
            if (returned.equals(expected)) return;
        } catch (RuntimeException ignored) {
            // Fall through to an explicit input error.
        }
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "原收盘时间之前的已收盘 K 线尚未同步，稍后按原截止时间重试。");
    }

    private boolean recent(String value, long ageSeconds) {
        try {
            Instant at = Instant.parse(value), now = clock.instant();
            return !at.isBefore(now.minusSeconds(ageSeconds)) && !at.isAfter(now.plusSeconds(5));
        } catch (RuntimeException exception) { return false; }
    }

    private static boolean stale(RuntimeException exception) {
        return exception instanceof ResponseStatusException status && status.getReason() != null
                && (status.getReason().contains("尚未同步") || status.getReason().contains("已过期"));
    }

    private static boolean unsupported(RuntimeException exception) {
        return exception instanceof ResponseStatusException status
                && Set.of(400, 404).contains(status.getStatusCode().value());
    }

    private static long latestClosed(long interval, Instant at) { return Math.floorDiv(at.toEpochMilli(), interval) * interval - interval; }
    private static void check(ArrayNode checks, String key, String status, String detail) {
        checks.addObject().put("key", key).put("status", status).put("detail", detail);
    }
    private static ResponseStatusException invalid(String detail) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail); }
    private record Cached(ObjectNode value, long closedBarMillis, Instant expiresAt) { }
    private record Loaded(ObjectNode value, Instant sourceExpiresAt) { }
    private record Selection(String instId, String bar, long interval) { }
    private record Input(ObjectNode payload, ObjectNode selected, ArrayNode candles, String pairedInstId,
            String pairedSource, JsonNode flow, JsonNode rate) { }
}
