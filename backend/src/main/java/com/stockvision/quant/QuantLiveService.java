package com.stockvision.quant;

import static com.stockvision.quant.QuantLiveModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Persistent execution ownership; all exchange mutations use the fixed OKX demo gateway. */
@Service
public class QuantLiveService {
    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry("double-ma", "双均线策略"), Map.entry("boll-channel", "布林通道策略"),
            Map.entry("atr-rsi", "ATR / RSI 策略"), Map.entry("dual-thrust", "Dual Thrust 策略"),
            Map.entry("king-keltner", "肯特纳通道策略"), Map.entry("multi-signal", "多信号组合策略"),
            Map.entry("multi-timeframe", "多周期策略"), Map.entry("test-strategy", "委托测试策略"),
            Map.entry("turtle-signal", "海龟信号策略"), Map.entry("adx-regime", "ADX 行情状态切换"),
            Map.entry("tsmom", "时间序列动量"), Map.entry("zscore-reversion", "Z 值均值回归"),
            Map.entry("supertrend", "Supertrend 趋势策略"), Map.entry("squeeze", "波动率压缩突破"));
    private final QuantLiveRepository repository;
    private final QuantTradingService history;
    private final QuantServiceClient runtime;
    private final OKXDemoGateway gateway;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final ReentrantLock execution = new ReentrantLock();

    @Autowired
    public QuantLiveService(QuantLiveRepository repository, QuantTradingService history, QuantServiceClient runtime,
                            OKXDemoGateway gateway, ObjectMapper mapper) {
        this(repository, history, runtime, gateway, mapper, Clock.systemUTC());
    }
    QuantLiveService(QuantLiveRepository repository, QuantTradingService history, QuantServiceClient runtime,
                     OKXDemoGateway gateway, ObjectMapper mapper, Clock clock) {
        this.repository = repository; this.history = history; this.runtime = runtime;
        this.gateway = gateway; this.mapper = mapper; this.clock = clock;
    }
    @PostConstruct void recoverAfterRestart() { repository.recover(clock.instant()); }

    public State state(String rawAccount) {
        String account = uuid(rawAccount, "X-Paper-Account");
        JsonNode snapshot;
        try { snapshot = gateway.state(); }
        catch (ResponseStatusException exception) {
            ObjectNode unavailable = mapper.createObjectNode().put("gatewayName", "OKX_DEMO");
            unavailable.putNull("account"); unavailable.putArray("positions"); unavailable.putArray("orders"); unavailable.putArray("trades");
            ObjectNode connection = gateway.connection().deepCopy().put("connected", false).put("message", detail(exception));
            unavailable.set("connection", connection); snapshot = unavailable;
        }
        List<Session> sessions = repository.sessions(account);
        for (Session session : sessions) refreshOrders(session, snapshot);
        List<JsonNode> instruments = new ArrayList<>();
        java.util.Set<String> symbols = new java.util.LinkedHashSet<>(List.of("BTC-USDT-SWAP", "ETH-USDT-SWAP"));
        sessions.stream().map(Session::instId).filter(QuantInstruments::swap).forEach(symbols::add);
        for (String symbol : symbols) {
            try { instruments.add(gateway.instrument(symbol)); } catch (RuntimeException ignored) { /* Private connection state remains visible if public metadata is offline. */ }
        }
        JsonNode connection = snapshot.has("connection") ? snapshot.path("connection") : gateway.connection();
        return new State(sessions.stream().map(this::data).toList(), snapshot, snapshot, connection, instruments, 5);
    }

    /** Public metadata lookup. It never opens an account connection or starts an execution engine. */
    public JsonNode instrument(String instId) { return gateway.instrument(instId); }

    public SessionData start(String rawAccount, JsonNode input) {
        String account = uuid(rawAccount, "X-Paper-Account");
        QuantLiveRequest request = QuantLiveRequest.parse(input, mapper);
        if (!gateway.configured()) throw failure(HttpStatus.SERVICE_UNAVAILABLE, "请先在后端配置 OKX 模拟盘 API Key、Secret 和 Passphrase。");
        execution.lock();
        try {
            String symbol = request.history().instId();
            if (repository.active().stream().anyMatch(session -> session.instId().equals(symbol))) {
                throw failure(HttpStatus.CONFLICT, "此 OKX 模拟盘品种已有策略运行，请先停止原策略。");
            }
            JsonNode snapshot = gateway.state();
            requireConnection(snapshot);
            requireEmptyInstrument(snapshot, symbol);
            JsonNode pending = gateway.pendingOrders(symbol);
            if (pending != null && !pending.isEmpty()) throw failure(HttpStatus.CONFLICT, "此品种已有 OKX 模拟挂单，请先撤单后启动策略。");
            JsonNode instrument = gateway.instrument(symbol);
            if (!symbol.equals(instrument.path("instId").asText())
                    || !"USDT".equals(instrument.path("settleCcy").asText())
                    || !"linear".equals(instrument.path("ctType").asText())) {
                throw failure(HttpStatus.BAD_GATEWAY, "OKX 合约规格品种或结算类型不匹配，不能启动策略。");
            }
            if (!instrument.path("state").asText().equals("live")) {
                throw failure(HttpStatus.CONFLICT, "此 OKX 合约当前不可交易，请更换品种或稍后重试。");
            }
            BigDecimal lot = numeric(instrument, "lotSz");
            BigDecimal minimum = numeric(instrument, "minSz");
            BigDecimal tick = numeric(instrument, "tickSz");
            if (lot.signum() <= 0 || minimum.signum() <= 0 || tick.signum() <= 0) throw failure(HttpStatus.BAD_GATEWAY, "OKX 合约规格无效。");
            if (request.priceTick().compareTo(tick) != 0) throw failure(HttpStatus.BAD_REQUEST, "价格最小变动必须使用 OKX 合约 tickSz：" + tick.toPlainString() + "。");
            JsonNode parameters = request.history().payload().path("parameters");
            BigDecimal strategySize = parameters.has("fixed_size") ? parameters.path("fixed_size").decimalValue() : BigDecimal.ONE;
            requireVolume(request.unitVolume(), lot, minimum);
            if (QuantBacktestRequest.customTemplate(request.history().templateId())) {
                // Dynamic volatility sizing is rounded DOWN to lotSz by the custom runtime; below-minimum signals are skipped.
                // Check its worst-case contract cap without rejecting fractional strategy units before that rounding.
                if (request.unitVolume().multiply(parameters.path("max_position").decimalValue()).compareTo(new BigDecimal("100")) > 0) {
                    throw failure(HttpStatus.BAD_REQUEST, "单位张数与最大策略仓位的乘积不能超过 100 张。");
                }
            } else {
                requireVolume(request.unitVolume().multiply(strategySize), lot, minimum);
                int combined = switch (request.history().templateId()) { case "multi-signal" -> 3; case "turtle-signal" -> 4; default -> 1; };
                requireVolume(request.unitVolume().multiply(strategySize).multiply(BigDecimal.valueOf(combined)), lot, minimum);
            }
            Instant now = clock.instant();
            Session session = new Session(UUID.randomUUID().toString(), account, request.history().templateId(),
                    NAMES.get(request.history().templateId()), symbol, request.history().bar(), parameters,
                    request.unitVolume(), tick, "STARTING", "STOPPED", now, now, null, null,
                    "正在读取实时行情并预热策略。", mapper.createObjectNode());
            try { repository.insert(session); }
            catch (DuplicateKeyException exception) { throw failure(HttpStatus.CONFLICT, "此 OKX 模拟盘品种已有策略运行，请先停止原策略。"); }
            try {
                ObjectNode payload = history.prepareLiveHistory(request.history());
                JsonNode candles = payload.path("candles");
                Instant lastBar = Instant.parse(candles.get(candles.size() - 1).path("datetime").asText());
                // History pagination can take time; never start from an earlier account snapshot.
                JsonNode startingSnapshot = gateway.state();
                requireConnection(startingSnapshot);
                requireEmptyInstrument(startingSnapshot, symbol);
                JsonNode startingPending = gateway.pendingOrders(symbol);
                if (startingPending != null && !startingPending.isEmpty()) throw failure(HttpStatus.CONFLICT,
                        "读取行情期间此品种新增了模拟挂单，请先撤单后重新启动策略。");
                payload.put("sessionId", session.sessionId()).put("unitVolume", request.unitVolume())
                        .put("lotSize", lot).put("minSize", minimum).put("priceTick", tick);
                payload.set("snapshot", startingSnapshot);
                persist(session, "STARTING", "STOPPED", "指标预热完成，正在启动策略。", session.runtime(), lastBar, null);
                JsonNode response = runtime.live("start", payload);
                response = executeIntents(session, response, false);
                persistRuntime(session, response, "RUNNING", "已连接 OKX 官方模拟盘，等待策略信号。", lastBar, null);
            } catch (RuntimeException exception) {
                failAndCleanup(session, detail(exception));
                throw exception;
            }
            return data(required(account, session.sessionId()));
        } finally { execution.unlock(); }
    }

    public SessionData stop(String rawAccount, String rawSession) {
        String account = uuid(rawAccount, "X-Paper-Account");
        String sessionId = uuid(rawSession, "sessionId");
        execution.lock();
        try {
            Session session = required(account, sessionId);
            if (Set.of("STOPPED", "ERROR").contains(session.status())) return data(session);
            persist(session, "STOPPING", "STOPPED", "正在停止策略并撤销此策略挂单，已有持仓保留。", session.runtime(), session.lastBarTime(), session.lastTickTime());
            cleanup(required(account, sessionId));
            return data(required(account, sessionId));
        } finally { execution.unlock(); }
    }

    void poll() {
        if (!execution.tryLock()) return;
        try {
            for (Session session : repository.active()) {
                try {
                    if (session.status().equals("STOPPING")) { cleanup(session); continue; }
                    if (!session.status().equals("RUNNING")) {
                        failAndCleanup(session, "策略启动未完成，请重新启动。"); continue;
                    }
                    JsonNode snapshot = reconcileOwnOrders(session, gateway.state());
                    requireConnection(snapshot);
                    refreshOrders(session, snapshot);
                    requireOwnedOpenOrders(session, snapshot);
                    JsonNode pending = gateway.pendingOrders(session.instId());
                    if (pending != null) for (JsonNode order : pending) {
                        if (!repository.owns(session, order.path("clientOrderId").asText())) throw failure(HttpStatus.CONFLICT,
                                "发现此品种的手动或其他委托，策略已停止；请清理委托后重新启动。");
                    }
                    JsonNode ticker = gateway.ticker(session.instId());
                    Instant tickTime = Instant.parse(ticker.path("datetime").asText());
                    BigDecimal price = ticker.has("last") ? numeric(ticker, "last") : numeric(ticker, "price");
                    if (price.signum() <= 0 || tickTime.isBefore(clock.instant().minusSeconds(30)) || tickTime.isAfter(clock.instant().plusSeconds(5))) {
                        throw failure(HttpStatus.SERVICE_UNAVAILABLE, "OKX 实时报价已过期，策略已停止，请恢复行情后重新启动。");
                    }
                    ObjectNode payload = mapper.createObjectNode().put("sessionId", session.sessionId());
                    payload.set("snapshot", snapshot);
                    ObjectNode tick = payload.putObject("tick").put("price", price).put("datetime", tickTime.toString());
                    for (String field : List.of("bidPrice", "askPrice")) if (ticker.hasNonNull(field)) tick.set(field, ticker.get(field));
                    ArrayNode candles = history.liveCandles(session.instId(), session.bar(), session.lastBarTime());
                    payload.set("candles", candles);
                    JsonNode response = runtime.live("step", payload);
                    response = executeIntents(session, response, false);
                    Instant lastBar = candles.isEmpty() ? session.lastBarTime() : Instant.parse(candles.get(candles.size() - 1).path("datetime").asText());
                    persistRuntime(session, response, "RUNNING", "策略运行中，订单发送至 OKX 官方模拟盘。", lastBar, tickTime);
                } catch (RuntimeException exception) { failAndCleanup(session, detail(exception)); }
            }
        } finally { execution.unlock(); }
    }

    private JsonNode executeIntents(Session session, JsonNode initial, boolean stopping) {
        JsonNode response = initial;
        Set<String> seen = new HashSet<>();
        int actions = 0;
        while (actions < 20) {
            if (response == null || !response.isObject()) throw failure(HttpStatus.BAD_GATEWAY, "策略服务返回无效运行状态。");
            if (!stopping && response.path("status").asText().equals("ERROR")) throw failure(HttpStatus.CONFLICT, response.path("message").asText("策略运行失败，已停止。"));
            JsonNode intents = response.path("intents");
            if (!intents.isArray() || intents.isEmpty()) break;
            ArrayNode feedback = mapper.createArrayNode();
            for (JsonNode intent : intents) {
                if (actions >= 20) break;
                String command = uuid(intent.path("commandId").asText(), "commandId");
                if (!seen.add(command)) continue;
                actions++;
                ObjectNode item = feedback.addObject().put("commandId", command);
                try {
                    String client = uuid(intent.path("clientOrderId").asText(), "clientOrderId");
                    if (!session.instId().equals(intent.path("instId").asText(session.instId()))) throw failure(HttpStatus.BAD_REQUEST, "策略委托品种不匹配。");
                    JsonNode order;
                    switch (intent.path("action").asText()) {
                        case "PLACE" -> {
                            if (stopping) throw failure(HttpStatus.CONFLICT, "策略已停止，不再接受新委托。");
                            // Commit ownership before HTTP; a crash after exchange acceptance can still cancel this order.
                            repository.own(session, client, clock.instant());
                            try { order = gateway.place(intent); }
                            catch (RuntimeException exception) {
                                // Start the visibility grace after the failed call, conservatively later than its POST expiry.
                                repository.uncertainAttempt(session, client, clock.instant());
                                throw exception;
                            }
                        }
                        case "CANCEL" -> {
                            if (!repository.owns(session, client)) {
                                absent(item, client, "NOT_SUBMITTED");
                                continue;
                            }
                            order = gateway.cancel(session.instId(), client);
                        }
                        default -> throw failure(HttpStatus.BAD_REQUEST, "未知策略委托动作。");
                    }
                    repository.saveOrder(session, order);
                    item.set("order", order);
                } catch (ResponseStatusException exception) {
                    if (exception.getStatusCode().is5xxServerError()) throw exception;
                    if (intent.path("action").asText().equals("CANCEL") && exception.getStatusCode().value() == 404) {
                        String client = intent.path("clientOrderId").asText();
                        requireAbsenceGrace(session, client);
                        absent(item, client, "EXCHANGE_NOT_FOUND");
                    } else item.put("error", detail(exception));
                }
            }
            if (feedback.isEmpty()) break;
            JsonNode snapshot = gateway.state();
            requireConnection(snapshot);
            refreshOrders(session, snapshot);
            ObjectNode ack = mapper.createObjectNode().put("sessionId", session.sessionId());
            ack.set("snapshot", snapshot); ack.set("feedback", feedback);
            response = runtime.live("ack", ack);
        }
        return response;
    }

    private void failAndCleanup(Session session, String message) {
        Session current = repository.find(session.accountId(), session.sessionId()).orElse(session);
        persist(current, "STOPPING", "ERROR", message, current.runtime(), current.lastBarTime(), current.lastTickTime());
        cleanup(required(session.accountId(), session.sessionId()));
    }

    private void cleanup(Session session) {
        String message = session.message();
        JsonNode stoppedRuntime = session.runtime();
        try {
            JsonNode closingResponse = null;
            RuntimeException contextFailure = null;
            {
                JsonNode snapshot = gateway.state();
                refreshOrders(session, snapshot);
                try {
                    ObjectNode stop = mapper.createObjectNode().put("sessionId", session.sessionId()); stop.set("snapshot", snapshot);
                    closingResponse = executeIntents(session, runtime.live("stop", stop), true);
                    if (closingResponse.path("runtime").isObject()) stoppedRuntime = closingResponse.path("runtime");
                } catch (RuntimeException exception) {
                    // Continue exchange cleanup, then retry a reachable context until its outbox is acknowledged.
                    if (!(exception instanceof ResponseStatusException status && status.getStatusCode().value() == 404)) contextFailure = exception;
                }
            }
            Map<String, JsonNode> terminalOrders = new LinkedHashMap<>();
            Set<String> confirmedMissing = new HashSet<>();
            for (QuantLiveRepository.Owned link : repository.links(session)) {
                JsonNode order = link.order();
                if (order != null && !open(order)) { terminalOrders.put(link.clientOrderId(), order); continue; }
                try {
                    order = gateway.order(session.instId(), link.clientOrderId());
                    if (open(order)) order = gateway.cancel(session.instId(), link.clientOrderId());
                    repository.saveOrder(session, order);
                    if (open(order)) throw failure(HttpStatus.CONFLICT, "OKX 尚未确认撤单，正在重试。");
                    terminalOrders.put(link.clientOrderId(), order);
                } catch (ResponseStatusException exception) {
                    // A durable intent without an accepted exchange order is safe to retire.
                    if (exception.getStatusCode().value() != 404) throw exception;
                    requireAbsenceGrace(session, link.clientOrderId());
                    confirmedMissing.add(link.clientOrderId());
                }
            }
            if (contextFailure != null) throw contextFailure;
            if (closingResponse != null && closingResponse.path("intents").isArray() && !closingResponse.path("intents").isEmpty()) {
                ArrayNode finalFeedback = mapper.createArrayNode();
                for (JsonNode command : closingResponse.path("intents")) {
                    if (!command.path("action").asText().equals("CANCEL")) throw failure(HttpStatus.BAD_GATEWAY, "停止后的策略仍返回新下单命令。");
                    String client = uuid(command.path("clientOrderId").asText(), "clientOrderId");
                    ObjectNode item = finalFeedback.addObject().put("commandId", uuid(command.path("commandId").asText(), "commandId"));
                    if (!repository.owns(session, client)) absent(item, client, "NOT_SUBMITTED");
                    else if (confirmedMissing.contains(client)) absent(item, client, "EXCHANGE_NOT_FOUND");
                    else if (terminalOrders.containsKey(client)) item.set("order", terminalOrders.get(client));
                    else throw failure(HttpStatus.CONFLICT, "此策略撤单尚未确认，正在重试。");
                }
                ObjectNode snapshot = gateway.state().deepCopy();
                for (JsonNode order : terminalOrders.values()) snapshot.withArray("orders").add(order);
                ObjectNode ack = mapper.createObjectNode().put("sessionId", session.sessionId());
                ack.set("snapshot", snapshot); ack.set("feedback", finalFeedback);
                JsonNode response = runtime.live("ack", ack);
                if (!response.path("intents").isArray() || !response.path("intents").isEmpty()) {
                    throw failure(HttpStatus.CONFLICT, "策略停止回执尚未清空，正在重试。");
                }
                if (response.path("runtime").isObject()) stoppedRuntime = response.path("runtime");
            }
            persist(session, session.terminalStatus(), session.terminalStatus(), message, stoppedRuntime, session.lastBarTime(), session.lastTickTime());
        } catch (RuntimeException exception) {
            persist(session, "STOPPING", session.terminalStatus(), message + "；撤单未完成，后台继续重试：" + detail(exception),
                    stoppedRuntime, session.lastBarTime(), session.lastTickTime());
        }
    }
    private void requireAbsenceGrace(Session session, String client) {
        QuantLiveRepository.Owned link = repository.links(session).stream().filter(owned -> owned.clientOrderId().equals(client)).findFirst()
                .orElseThrow(() -> failure(HttpStatus.CONFLICT, "策略委托归属记录尚未确认。"));
        if (link.lastAttemptAt() == null || clock.instant().isBefore(link.lastAttemptAt().plusSeconds(10))) {
            throw failure(HttpStatus.SERVICE_UNAVAILABLE, "OKX 下单结果仍在确认窗口内，保留策略停止状态并继续核对撤单。");
        }
    }
    private static void absent(ObjectNode feedback, String client, String reason) {
        feedback.put("clientOrderId", client).put("absent", true).put("absenceReason", reason);
    }

    private void refreshOrders(Session session, JsonNode snapshot) {
        for (JsonNode order : snapshot.path("orders")) {
            String client = order.path("clientOrderId").asText();
            if (repository.owns(session, client)) repository.saveOrder(session, order);
        }
    }
    private JsonNode reconcileOwnOrders(Session session, JsonNode snapshot) {
        ObjectNode result = snapshot.deepCopy();
        ArrayNode orders = result.withArray("orders");
        Set<String> present = new HashSet<>();
        for (JsonNode order : orders) present.add(order.path("clientOrderId").asText());
        for (QuantLiveRepository.Owned link : repository.links(session)) {
            if (present.contains(link.clientOrderId()) || link.order() != null && !open(link.order())) continue;
            try {
                JsonNode order = gateway.order(session.instId(), link.clientOrderId());
                repository.saveOrder(session, order); orders.add(order);
            } catch (ResponseStatusException exception) { if (exception.getStatusCode().value() != 404) throw exception; }
        }
        return result;
    }
    private void requireOwnedOpenOrders(Session session, JsonNode snapshot) {
        for (JsonNode order : snapshot.path("orders")) {
            if (session.instId().equals(order.path("instId").asText()) && open(order)
                    && !repository.owns(session, order.path("clientOrderId").asText())) {
                throw failure(HttpStatus.CONFLICT, "发现此品种的手动或其他委托，策略已停止；请清理委托后重新启动。");
            }
        }
    }
    private void requireEmptyInstrument(JsonNode snapshot, String symbol) {
        for (JsonNode position : snapshot.path("positions")) {
            if (symbol.equals(position.path("instId").asText()) && numeric(position, "volume").signum() != 0) {
                throw failure(HttpStatus.CONFLICT, "此品种已有 OKX 模拟持仓，请先自行平仓后启动策略。");
            }
        }
        for (JsonNode order : snapshot.path("orders")) if (symbol.equals(order.path("instId").asText()) && open(order)) {
            throw failure(HttpStatus.CONFLICT, "此品种已有 OKX 模拟挂单，请先撤单后启动策略。");
        }
    }
    private void requireConnection(JsonNode snapshot) {
        JsonNode connection = snapshot.path("connection");
        if (!connection.path("connected").asBoolean(false)) throw failure(HttpStatus.SERVICE_UNAVAILABLE, connection.path("message").asText("OKX 模拟盘未连接。"));
        if (connection.path("acctLv").asText().equals("1")) throw failure(HttpStatus.CONFLICT,
                "请先在 OKX 官方模拟盘切换为支持永续合约的账户模式，再启动策略。");
        if (!connection.path("posMode").asText().equals("net_mode")) throw failure(HttpStatus.CONFLICT, "请先在 OKX 模拟交易中切换为单向持仓模式，再启动策略。");
    }
    private void requireVolume(BigDecimal amount, BigDecimal lot, BigDecimal minimum) {
        if (amount.compareTo(minimum) < 0 || amount.compareTo(new BigDecimal("100")) > 0 || amount.remainder(lot).signum() != 0) {
            throw failure(HttpStatus.BAD_REQUEST, "单笔合约数量必须至少 " + minimum.toPlainString() + " 张、最多 100 张，并符合 lotSz " + lot.toPlainString() + "。");
        }
    }
    private void persistRuntime(Session session, JsonNode response, String status, String message, Instant lastBar, Instant lastTick) {
        JsonNode state = response.path("runtime");
        if (!state.isObject()) throw failure(HttpStatus.BAD_GATEWAY, "策略服务返回无效运行变量。");
        // A suspended engine or repeated tick may not consume the bars we sent.
        // Persist its actual cursor so those bars are offered again after reconciliation.
        Instant consumedBar = cursor(state, "lastBarTime", lastBar);
        Instant consumedTick = cursor(state, "lastTickTime", lastTick);
        String currentMessage = response.path("message").isTextual() && !response.path("message").asText().isBlank()
                ? response.path("message").asText() : message;
        persist(session, status, "STOPPED", currentMessage, state, consumedBar, consumedTick);
    }
    private static Instant cursor(JsonNode state, String key, Instant fallback) {
        if (!state.has(key)) return fallback;
        if (state.path(key).isNull()) return null;
        try { return Instant.parse(state.path(key).asText()); }
        catch (RuntimeException exception) { throw failure(HttpStatus.BAD_GATEWAY, "策略服务返回无效行情时间。"); }
    }
    private void persist(Session session, String status, String terminal, String message, JsonNode state, Instant bar, Instant tick) {
        repository.update(session.sessionId(), status, terminal, clock.instant(), message, state, bar, tick);
    }
    private Session required(String account, String id) { return repository.find(account, id).orElseThrow(() -> failure(HttpStatus.NOT_FOUND, "当前用户没有此策略实例。")); }
    private SessionData data(Session session) {
        JsonNode runtimeState = session.runtime();
        return new SessionData(session.sessionId(), session.templateId(), session.strategyName(), session.instId(), session.bar(),
                session.parameters(), session.unitVolume(), session.priceTick(), session.status(), session.createdAt(), session.updatedAt(),
                session.lastBarTime(), session.lastTickTime(), session.message(), runtimeState.path("variables"), runtimeState.path("positionUnits"),
                runtimeState.has("logs") ? runtimeState.path("logs") : mapper.createArrayNode(), repository.orders(session),
                runtimeState.has("stops") ? runtimeState.path("stops") : mapper.createArrayNode());
    }
    private static boolean open(JsonNode order) { return Set.of("NOTTRADED", "PARTTRADED", "SUBMITTING").contains(order.path("status").asText()); }
    private static BigDecimal numeric(JsonNode node, String field) {
        try { return new BigDecimal(node.path(field).asText()); }
        catch (RuntimeException exception) { throw failure(HttpStatus.BAD_GATEWAY, "交易服务返回无效 " + field + "。"); }
    }
    private static String uuid(String raw, String label) {
        try { String id = UUID.fromString(raw).toString(); if (!id.equalsIgnoreCase(raw)) throw new IllegalArgumentException(); return id; }
        catch (RuntimeException exception) { throw failure(HttpStatus.BAD_REQUEST, label + " 必须是 UUID。"); }
    }
    private static String detail(RuntimeException exception) {
        if (exception instanceof ResponseStatusException response && response.getReason() != null) return response.getReason();
        return "策略交易服务暂不可用，已停止策略并撤销此策略挂单。";
    }
    private static ResponseStatusException failure(HttpStatus status, String detail) { return new ResponseStatusException(status, detail); }
}
