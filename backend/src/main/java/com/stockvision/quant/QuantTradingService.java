package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.Candle;
import com.stockvision.crypto.CryptoMarketDataService;
import com.stockvision.crypto.CryptoMarketDataService.CandleHistoryPage;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Read-only historical data adapter; never resumes the bulk importer or touches paper accounts. */
@Service
public class QuantTradingService {
    private final CryptoMarketDataService market;
    private final QuantServiceClient client;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Autowired
    public QuantTradingService(CryptoMarketDataService market, QuantServiceClient client, ObjectMapper mapper) {
        this(market, client, mapper, Clock.systemUTC());
    }

    QuantTradingService(CryptoMarketDataService market, QuantServiceClient client, ObjectMapper mapper, Clock clock) {
        this.market = market;
        this.client = client;
        this.mapper = mapper;
        this.clock = clock;
    }

    public JsonNode templates() { return QuantStrategyAvailability.annotateCatalog(client.templates()); }

    public JsonNode backtest(JsonNode input) {
        QuantBacktestRequest request = QuantBacktestRequest.parse(input, mapper);
        History history = loadHistory(request);
        ObjectNode payload = historyPayload(request, history);
        JsonNode raw = client.backtest(payload);
        if (raw == null || !raw.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回了无效回测结果。");
        }
        ObjectNode response = raw.deepCopy();
        response.put("dataSource", history.source()).put("actualBars", history.candles().size()).put("bar", request.bar());
        response.putObject("dataRange").put("start", history.candles().getFirst().datetime())
                .put("end", history.candles().getLast().datetime());
        if (!history.warnings().isEmpty()) response.put("dataWarning", String.join("；", history.warnings()));
        return response;
    }

    ObjectNode prepareResearchBacktest(QuantResearchBacktestRequest research) {
        QuantBacktestRequest request = new QuantBacktestRequest(research.templateId(), research.instId(),
                research.bar(), research.bars(), research.payload());
        History history = loadHistory(request);
        ObjectNode payload = historyPayload(request, history);
        payload.putObject("dataRange").put("start", history.candles().getFirst().datetime())
                .put("end", history.candles().getLast().datetime());
        if (!history.warnings().isEmpty()) payload.put("dataWarning", String.join("；", history.warnings()));
        return payload;
    }

    JsonNode executeFrozenBacktest(ObjectNode frozen) {
        String template = frozen.path("templateId").asText();
        String instId = frozen.path("instId").asText();
        String bar = frozen.path("bar").asText();
        JsonNode raw = client.researchBacktest(frozen);
        if (raw == null || !raw.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回了无效回测结果。");
        }
        if (!template.equals(raw.path("templateId").asText())
                || raw.has("instId") && !instId.equals(raw.path("instId").asText())
                || raw.has("bar") && !bar.equals(raw.path("bar").asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回的回测身份与冻结输入不一致。");
        }
        ObjectNode response = raw.deepCopy();
        response.put("dataSource", frozen.path("dataSource").asText("provided"))
                .put("actualBars", frozen.path("actualBars").asInt(frozen.path("candles").size()))
                .put("bar", bar);
        if (response.path("dataRange").isMissingNode() || !response.path("dataRange").isObject()) {
            response.set("dataRange", frozen.path("dataRange").deepCopy());
        }
        if (frozen.has("dataWarning") && !response.has("dataWarning")) {
            response.set("dataWarning", frozen.get("dataWarning").deepCopy());
        }
        return response;
    }

    ObjectNode prepareLiveHistory(QuantBacktestRequest request) {
        History history = loadHistory(request);
        long expected = Math.floorDiv(clock.millis(), request.intervalMillis()) * request.intervalMillis() - request.intervalMillis();
        if (timestamp(history.candles().getLast()).toEpochMilli() != expected) {
            throw dataError("最近已收盘 K 线尚未同步，策略暂不能启动，请稍后重试。");
        }
        return historyPayload(request, history);
    }

    ObjectNode prepareClosedHistory(QuantBacktestRequest request, Instant closedAt) {
        long interval = request.intervalMillis();
        if (closedAt == null || Math.floorMod(closedAt.toEpochMilli(), interval) != 0) {
            throw dataError("原收盘时间未对齐所选周期，无法冻结历史输入。");
        }
        Instant last = closedAt.minusMillis(interval);
        long latestClosedStart = Math.floorDiv(clock.millis(), interval) * interval - interval;
        if (last.toEpochMilli() > latestClosedStart) {
            throw dataError("原收盘周期尚未结束，无法冻结历史输入。");
        }
        Instant first = last.minusMillis((long) (request.bars() - 1) * interval);
        ObjectNode payload = request.payload().deepCopy();
        payload.put("startAt", first.toString()).put("endAt", last.toString());
        QuantBacktestRequest bounded = new QuantBacktestRequest(request.templateId(), request.instId(),
                request.bar(), request.bars(), payload);
        History history = loadHistory(bounded);
        if (!timestamp(history.candles().getLast()).equals(last)) {
            throw dataError("原收盘时间之前的 " + request.bar() + " K 线尚未同步，稍后按原截止时间重试。");
        }
        return historyPayload(bounded, history);
    }

    ObjectNode prepareRobustnessHistory(QuantBacktestRequest request) {
        History history = loadHistory(request);
        ObjectNode payload = historyPayload(request, history);
        payload.putObject("dataRange").put("start", history.candles().getFirst().datetime())
                .put("end", history.candles().getLast().datetime());
        if (!history.warnings().isEmpty()) payload.put("dataWarning", String.join("；", history.warnings()));
        return payload;
    }

    List<Candle> confirmedWindow(String instId, String bar, long start, long end) {
        long interval = QuantBacktestRequest.intervalMillis(bar);
        if (start >= end || start % interval != 0 || end % interval != 0) {
            throw new IllegalArgumentException("Expected an aligned candle window");
        }
        var candles = new ArrayDeque<Candle>();
        for (long before = end; before > start; ) {
            int needed = (int) Math.min(300, (before - start) / interval);
            long pageStart = before - needed * interval;
            List<Candle> page = windowPage(instId, bar, pageStart, before, needed, "database");
            if (!matchesWindow(page, needed, pageStart, interval)) {
                page = windowPage(instId, bar, pageStart, before, needed, "auto");
            }
            if (!matchesWindow(page, needed, pageStart, interval)) {
                throw dataError(bar + " 行情缺少已收盘 K 线，暂无法生成完整事件，请稍后刷新。");
            }
            for (Candle candle : page.reversed()) candles.addFirst(candle);
            before = pageStart;
        }
        return List.copyOf(candles);
    }

    /** Metadata-only readiness probe; never returns or computes holdout OHLCV. */
    DatasetCoverage coverage(String instId, String bar, long start, long end, String dataset) {
        if (!QuantOutOfSampleSupport.DATASET.equals(dataset)) {
            throw dataError("保留期数据集不受支持：" + dataset + "。");
        }
        long interval = QuantBacktestRequest.intervalMillis(bar);
        if (start >= end || start % interval != 0 || end % interval != 0) {
            throw new IllegalArgumentException("Expected an aligned candle window");
        }
        long required = (end - start) / interval;
        long available = market.coverageWindow(instId, bar, start, end);
        boolean complete = available == required;
        return new DatasetCoverage(complete, required, available, complete ? "" :
                "保留期数据未备齐：需要 " + required + " 根，已确认 " + available
                        + " 根；没有打开或计算任何留出数据。");
    }

    DatasetWindow confirmedDatasetWindow(String instId, String bar, long start, long end,
            String dataset) {
        if (!QuantOutOfSampleSupport.DATASET.equals(dataset)) {
            throw dataError("保留期数据集不受支持：" + dataset + "。");
        }
        long interval = QuantBacktestRequest.intervalMillis(bar);
        if (start >= end || start % interval != 0 || end % interval != 0) {
            throw new IllegalArgumentException("Expected an aligned candle window");
        }
        var candles = new ArrayDeque<Candle>();
        for (long before = end; before > start; ) {
            int needed = (int) Math.min(300, (before - start) / interval);
            long pageStart = before - needed * interval;
            List<Candle> page = windowPage(instId, bar, pageStart, before, needed, "database");
            if (!matchesWindow(page, needed, pageStart, interval)) {
                throw dataError(bar + " 保留期行情缺少已收盘 K 线，无法完成独立验证。");
            }
            for (Candle candle : page.reversed()) candles.addFirst(candle);
            before = pageStart;
        }
        return new DatasetWindow(List.copyOf(candles), dataset);
    }

    private List<Candle> windowPage(String instId, String bar, long start, long end, int count, String source) {
        return usable(readPage(instId, bar, end, count, source).candles(), end, end).stream()
                .filter(candle -> timestamp(candle).toEpochMilli() >= start).toList();
    }

    private static boolean matchesWindow(List<Candle> page, int count, long start, long interval) {
        return page.size() == count && timestamp(page.getFirst()).toEpochMilli() == start
                && continuous(page, interval);
    }

    private ObjectNode historyPayload(QuantBacktestRequest request, History history) {
        ObjectNode payload = request.payload().deepCopy();
        var candles = payload.putArray("candles");
        for (Candle candle : history.candles()) {
            candles.addObject().put("datetime", candle.datetime()).put("open", candle.open())
                    .put("high", candle.high()).put("low", candle.low()).put("close", candle.close())
                    .put("volume", volume(candle)).put("confirmed", true);
        }
        payload.put("dataSource", history.source()).put("actualBars", history.candles().size());
        return payload;
    }

    com.fasterxml.jackson.databind.node.ArrayNode liveCandles(String instId, String bar, Instant after) {
        Long interval = QuantBacktestRequest.intervalMillis(bar);
        if (interval == null) throw dataError("策略周期无效。");
        long boundary = Math.floorDiv(clock.millis(), interval) * interval;
        var result = mapper.createArrayNode();
        if (after.toEpochMilli() >= boundary - interval) return result;
        if ((boundary - interval - after.toEpochMilli()) / interval > 300) {
            throw dataError("实时策略中断超过 300 根 K 线，已停止；请重新启动以预热指标。");
        }
        List<Candle> candles = usable(market.getQuantHistoryPage(instId, bar, null, 300, "auto").candles(), null, boundary)
                .stream().filter(candle -> timestamp(candle).isAfter(after)).toList();
        if (candles.isEmpty() || timestamp(candles.getLast()).toEpochMilli() != boundary - interval) {
            // The public feed may publish the just-closed bar a few seconds later.
            return result;
        }
        if (timestamp(candles.getFirst()).toEpochMilli() != after.toEpochMilli() + interval || !continuous(candles, interval)) {
            throw dataError("实时 K 线存在时间缺口，已停止策略；请重新启动。");
        }
        for (Candle candle : candles) result.addObject().put("datetime", candle.datetime()).put("open", candle.open())
                .put("high", candle.high()).put("low", candle.low()).put("close", candle.close())
                .put("volume", volume(candle)).put("confirmed", true);
        return result;
    }

    private History loadHistory(QuantBacktestRequest request) {
        var byTime = new TreeMap<Instant, Candle>();
        var sources = new HashSet<String>();
        var warnings = new ArrayList<String>();
        long interval = request.intervalMillis();
        long closedBoundary = Math.floorDiv(clock.millis(), interval) * interval;
        long latestClosedStart = closedBoundary - interval;
        Instant explicitStart = optionalInstant(request.payload().get("startAt"));
        Instant explicitEnd = optionalInstant(request.payload().get("endAt"));
        if (explicitEnd != null && explicitEnd.toEpochMilli() > latestClosedStart) {
            throw dataError("回测区间包含尚未收盘的 K 线，请把 endAt 调整到最近已收盘 K 线。");
        }
        Long before = explicitEnd == null ? null : explicitEnd.toEpochMilli() + interval;
        for (int pageIndex = 0; pageIndex < 12 && byTime.size() < request.bars(); pageIndex++) {
            int needed = Math.min(300, request.bars() - byTime.size());
            CandleHistoryPage page = readPage(request, before, "database");
            List<Candle> usable = usable(page.candles(), before, closedBoundary);
            long expectedLatest = before == null ? latestClosedStart : before - interval;
            boolean fresh = !usable.isEmpty()
                    && timestamp(usable.getLast()).toEpochMilli() >= expectedLatest;
            if (usable.size() < needed || !fresh || !continuous(usable, interval)) {
                page = readPage(request, before, "auto");
                usable = usable(page.candles(), before, closedBoundary);
            }
            if (page.warning() != null && !page.warning().isBlank() && !warnings.contains(page.warning())) {
                warnings.add(page.warning());
            }
            if (usable.isEmpty()) break;
            addSources(sources, page.source());
            for (Candle candle : usable) byTime.put(timestamp(candle), candle);
            long nextBefore = timestamp(usable.getFirst()).toEpochMilli();
            if (before != null && nextBefore >= before) {
                throw dataError("历史行情分页未向前推进，请稍后重试。");
            }
            before = nextBefore;
            if (!page.hasMore() && byTime.size() < request.bars()) break;
        }
        if (byTime.size() < request.bars()) {
            throw dataError("已收盘历史 K 线不足：需要 " + request.bars() + " 根，实际可用 " + byTime.size()
                    + " 根。请减少数量或更换品种和周期。");
        }
        List<Candle> all = new ArrayList<>(byTime.values());
        List<Candle> selected = List.copyOf(all.subList(all.size() - request.bars(), all.size()));
        if (!continuous(selected, interval)) {
            throw dataError("历史 K 线存在时间缺口，无法执行连续回测。请更换周期或稍后重试。");
        }
        if (explicitStart != null && (timestamp(selected.getFirst()).toEpochMilli() != explicitStart.toEpochMilli()
                || timestamp(selected.getLast()).toEpochMilli() != explicitEnd.toEpochMilli())) {
            throw dataError("已收盘行情未完整覆盖所选起止时间，无法固定本次回测输入。");
        }
        if (explicitStart == null && timestamp(selected.getLast()).toEpochMilli() < latestClosedStart) {
            warnings.add("最近已收盘 K 线尚未同步，回测范围截至 " + selected.getLast().datetime());
        }
        String source = sources.size() > 1 ? "mixed" : sources.contains("api") ? "api" : "database";
        return new History(selected, source, List.copyOf(warnings));
    }

    private static Instant optionalInstant(JsonNode node) {
        if (node == null || node.isNull()) return null;
        try {
            return Instant.parse(node.asText());
        } catch (RuntimeException exception) {
            throw dataError("回测区间时间格式无效，无法回测。");
        }
    }

    private CandleHistoryPage readPage(QuantBacktestRequest request, Long before, String source) {
        return readPage(request.instId(), request.bar(), before, 300, source);
    }

    private CandleHistoryPage readPage(String instId, String bar, Long before, int limit, String source) {
        try {
            return market.getQuantHistoryPage(instId, bar, before, limit, source);
        } catch (ResponseStatusException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "历史行情暂不可用，回测尚未运行。请稍后重试。", exception);
        }
    }

    private static List<Candle> usable(List<Candle> candles, Long before, long closedBoundary) {
        var ordered = new TreeMap<Instant, Candle>();
        for (Candle candle : candles) {
            if (!Boolean.TRUE.equals(candle.confirmed())) continue;
            Instant time = timestamp(candle);
            if (time.toEpochMilli() >= closedBoundary || before != null && time.toEpochMilli() >= before) continue;
            if (candle.open() == null || candle.high() == null || candle.low() == null || candle.close() == null
                    || candle.low().signum() <= 0 || candle.high().compareTo(candle.open().max(candle.close())) < 0
                    || candle.low().compareTo(candle.open().min(candle.close())) > 0) {
                throw dataError("历史 K 线价格无效，无法回测。");
            }
            volume(candle);
            ordered.put(time, candle);
        }
        return List.copyOf(ordered.values());
    }

    private static boolean continuous(List<Candle> candles, long interval) {
        for (int i = 1; i < candles.size(); i++) {
            if (timestamp(candles.get(i)).toEpochMilli() - timestamp(candles.get(i - 1)).toEpochMilli() != interval) return false;
        }
        return true;
    }

    private static Instant timestamp(Candle candle) {
        try { return Instant.parse(candle.datetime()); }
        catch (RuntimeException exception) { throw dataError("历史 K 线时间格式无效，无法回测。"); }
    }

    private static BigDecimal volume(Candle candle) {
        try {
            BigDecimal volume = new BigDecimal(candle.volume());
            if (volume.signum() < 0) throw dataError("历史 K 线成交量无效，无法回测。");
            return volume;
        } catch (NumberFormatException | NullPointerException exception) {
            throw dataError("历史 K 线成交量无效，无法回测。");
        }
    }

    private static void addSources(Set<String> sources, String source) {
        if ("mixed".equals(source)) { sources.add("database"); sources.add("api"); }
        else sources.add("api".equals(source) ? "api" : "database");
    }

    private static ResponseStatusException dataError(String detail) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, detail);
    }

    private record History(List<Candle> candles, String source, List<String> warnings) { }
    public record DatasetCoverage(boolean complete, long requiredBars, long availableBars, String reason) { }
    public record DatasetWindow(List<Candle> candles, String dataset) { }
}
