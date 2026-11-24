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
            Map.entry("test-strategy", "委托测试策略"),
            Map.entry("turtle-signal", "海龟信号策略"), Map.entry("adx-regime", "ADX 行情状态切换"),
            Map.entry("tsmom", "时间序列动量"), Map.entry("zscore-reversion", "Z 值均值回归"),
            Map.entry("supertrend", "Supertrend 趋势策略"), Map.entry("squeeze", "波动率压缩突破"));
    private final QuantLiveRepository repository;
    private final QuantTradingService history;
    private final QuantServiceClient runtime;
    private final OKXDemoGateway gateway;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final QuantLivePortfolio portfolio;
    private final ReentrantLock execution = new ReentrantLock();
    private record ReadRetry(int failures, Instant nextAttempt) {}
    private final Map<String, ReadRetry> readRetries = new LinkedHashMap<>();
    private final Set<String> pendingIntents = new HashSet<>();

    @Autowired
    public QuantLiveService(QuantLiveRepository repository, QuantTradingService history, QuantServiceClient runtime,
                            OKXDemoGateway gateway, ObjectMapper mapper) {
        this(repository, history, runtime, gateway, mapper, Clock.systemUTC());
    }
    QuantLiveService(QuantLiveRepository repository, QuantTradingService history, QuantServiceClient runtime,
                     OKXDemoGateway gateway, ObjectMapper mapper, Clock clock) {
        this.repository = repository; this.history = history; this.runtime = runtime;
        this.gateway = gateway; this.mapper = mapper; this.clock = clock;
        this.portfolio = new QuantLivePortfolio(repository, gateway, mapper, clock);
    }
    @PostConstruct void recoverAfterRestart() { repository.recover(clock.instant()); }

    public State state(String rawAccount) {
        String account = uuid(rawAccount, "X-Paper-Account");
        JsonNode snapshot;
        List<SessionData> sessions;
        Map<String, ReconciliationData> reconciliations = new java.util.HashMap<>();
        execution.lock();
        try {
            snapshot = accountSnapshot();
            Instant checkedAt = clock.instant();
            for (Session session : repository.sessions(account)) {
                if (!reconciliations.containsKey(session.instId())) {
                    reconciliations.put(session.instId(), reconciliation(account, session.instId(), snapshot, checkedAt));
                }
            }
            // Refresh may update durable order fills; read the current session data afterwards.
            sessions = repository.sessions(account).stream().map(s -> data(s, reconciliations.get(s.instId()))).toList();
        } finally { execution.unlock(); }
        List<JsonNode> instruments = new ArrayList<>();
        java.util.Set<String> symbols = new java.util.LinkedHashSet<>(List.of("BTC-USDT-SWAP", "ETH-USDT-SWAP"));
        sessions.stream().map(SessionData::instId).filter(QuantInstruments::swap).forEach(symbols::add);
        for (String symbol : symbols) {
            JsonNode cached = gateway.cachedInstrument(symbol);
            if (cached != null) instruments.add(cached);
        }
        JsonNode connection = snapshot.has("connection") ? snapshot.path("connection") : gateway.connection();
        return new State(sessions, snapshot, snapshot, connection, instruments, 5);
    }

    private JsonNode accountSnapshot() {
        try { return gateway.state(); }
        catch (ResponseStatusException exception) {
            ObjectNode unavailable = mapper.createObjectNode().put("gatewayName", "OKX_DEMO");
            unavailable.putNull("account"); unavailable.putArray("positions"); unavailable.putArray("orders"); unavailable.putArray("trades");
            ObjectNode connection = gateway.connection().deepCopy().put("connected", false).put("message", detail(exception));
            unavailable.set("connection", connection);
            return unavailable;
        }
    }

    private ReconciliationData reconciliation(String account, String symbol, JsonNode snapshot, Instant checkedAt) {
        BigDecimal actual = BigDecimal.ZERO;
        if (!snapshot.path("connection").path("connected").asBoolean(false) || !snapshot.path("positions").isArray()) {
            return new ReconciliationData("UNAVAILABLE", null, null, null, "交易所仓位暂不可读，不能确认当前持仓。", checkedAt);
        }
        try {
            for (JsonNode row : snapshot.path("positions")) if (symbol.equals(row.path("instId").asText())) {
                actual = actual.add(numeric(row, "volume"));
            }
        } catch (ResponseStatusException exception) {
            return new ReconciliationData("UNAVAILABLE", null, null, null, "交易所仓位数据无效，等待重新读取。", checkedAt);
        }
        try {
            QuantLivePortfolio.Book book = portfolio.refresh(symbol, snapshot);
            List<String> contributors = flatContributors(book, account);
            String message = "该合约的交易所账户净仓与账户策略账本合计一致。";
            String status = "MATCHED";
            if (book.incompatibleMargin()) {
                status = "EXTERNAL_CHANGE";
                message = "该合约存在全仓或保证金模式未知的持仓或挂单，逐仓策略已暂停发送新委托。";
            } else if (book.difference().signum() != 0 || book.exchangeFlat()
                    && book.sessions().stream().anyMatch(session -> book.own(session).signum() != 0)) {
                status = "EXTERNAL_CHANGE";
                message = book.exchangeFlat()
                        ? "交易所已空仓；策略历史成交账本尚未对齐手动调整，新交易暂停，避免重新开仓。"
                        : "交易所净仓与策略账本不一致，新交易暂停，等待核对外部调整。";
            } else if (book.sessions().stream().filter(book::holdsOwnership).limit(2).count() > 1) {
                status = "EXTERNAL_CHANGE";
                message = "该合约有多个活跃策略或策略留仓，等待处理仓位归属。";
            } else if (book.uncertain()) {
                status = "UNAVAILABLE";
                message = "交易所仓位已更新，策略委托结果仍在核对。";
            } else {
                for (JsonNode order : book.snapshot().path("orders")) if (open(order)
                        && !book.clients().contains(order.path("clientOrderId").asText())) {
                    status = "EXTERNAL_CHANGE";
                    message = "存在手动或无归属挂单，新交易暂停，等待核对。";
                    break;
                }
            }
            JsonNode connection = snapshot.path("connection");
            boolean canConfirmFlat = status.equals("EXTERNAL_CHANGE") && snapshot.path("orders").isArray()
                    && "net_mode".equals(connection.path("posMode").asText()) && Set.of("2", "3").contains(connection.path("acctLv").asText())
                    && flatConfirmationSafe(book) && !contributors.isEmpty();
            return new ReconciliationData(status, actual, book.managed(), book.difference(), message, checkedAt,
                    canConfirmFlat, "ACCOUNT_INSTRUMENT", null, book.exchangeFlat());
        } catch (ResponseStatusException exception) {
            // An order-history outage must not hide a successfully read live account or position.
            return new ReconciliationData("UNAVAILABLE", actual, null, null,
                    "交易所仓位已更新；策略账本核对暂未完成：" + detail(exception), checkedAt);
        }
    }

    public ReconciliationData confirmFlat(String rawAccount, String symbol) {
        String account = uuid(rawAccount, "X-Paper-Account");
        if (!QuantInstruments.swap(symbol)) throw failure(HttpStatus.BAD_REQUEST, "请选择有效的 OKX USDT 永续合约。");
        execution.lock();
        try {
            JsonNode snapshot = gateway.state();
            requireConnection(snapshot);
            if (!snapshot.path("positions").isArray() || !snapshot.path("orders").isArray()) {
                throw failure(HttpStatus.BAD_GATEWAY, "交易所仓位或委托数据不完整，请刷新后重试。");
            }
            QuantLivePortfolio.Book book = portfolio.refresh(symbol, snapshot);
            if (!flatConfirmationSafe(book)) throw failure(HttpStatus.CONFLICT,
                    "只有交易所空仓、此合约的所有实例已结束且没有挂单或待确认委托时，才能确认账本。");
            List<String> contributors = flatContributors(book, account);
            if (contributors.isEmpty() && !book.sessions().stream()
                    .anyMatch(session -> account.equals(session.accountId()) && session.flatReconciledAt() != null)) {
                throw failure(HttpStatus.CONFLICT, "当前账户没有可确认的策略账本。");
            }
            Instant confirmedAt = clock.instant();
            repository.confirmFlat(account, symbol, contributors, confirmedAt);
            var remaining = book.sessions().stream().filter(session -> !account.equals(session.accountId()))
                    .map(book::own).filter(position -> position.signum() != 0).toList();
            if (!remaining.isEmpty()) {
                BigDecimal managed = remaining.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
                return new ReconciliationData("EXTERNAL_CHANGE", BigDecimal.ZERO, managed, managed.negate(),
                        "当前账户的策略成交已归档，仍有其他账户的策略账本待确认。", confirmedAt);
            }
            return new ReconciliationData("MATCHED", BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    "已确认交易所空仓，旧策略成交已归档，可以重新启动策略。", confirmedAt);
        } finally { execution.unlock(); }
    }

    private static boolean flatConfirmationSafe(QuantLivePortfolio.Book book) {
        return book.exchangeFlat() && !book.uncertain() && !book.hasOpenOrders()
                && book.sessions().stream().allMatch(session -> Set.of("STOPPED", "ERROR").contains(session.status()));
    }

    private static List<String> flatContributors(QuantLivePortfolio.Book book, String account) {
        return book.sessions().stream().filter(session -> account.equals(session.accountId()) && book.own(session).signum() != 0)
                .map(Session::sessionId).toList();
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
            JsonNode snapshot = gateway.state();
            requireConnection(snapshot);
            QuantLivePortfolio.Book initialBook = portfolio.refresh(symbol, snapshot);
            portfolio.requireManaged(initialBook, true);
            portfolio.requireExclusive(initialBook, null);
            if (initialBook.hasOpenOrders()) throw failure(HttpStatus.CONFLICT, "此合约仍有未完成委托，请等待核对。");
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
            BigDecimal unitVolume = request.unitNotionalUsdt() == null ? request.unitVolume()
                    : QuantNotionalSizing.contracts(request.unitNotionalUsdt(), instrument, gateway.ticker(symbol), clock.instant());
            JsonNode parameters = request.history().payload().path("parameters");
            BigDecimal strategySize = parameters.has("fixed_size") ? parameters.path("fixed_size").decimalValue() : BigDecimal.ONE;
            requireVolume(unitVolume, lot, minimum);
            if (QuantBacktestRequest.customTemplate(request.history().templateId())) {
                // Dynamic volatility sizing is rounded DOWN to lotSz by the custom runtime; below-minimum signals are skipped.
                // Check its worst-case contract cap without rejecting fractional strategy units before that rounding.
                if (unitVolume.multiply(parameters.path("max_position").decimalValue()).compareTo(new BigDecimal("100")) > 0) {
                    throw failure(HttpStatus.BAD_REQUEST, "单位张数与最大策略仓位的乘积不能超过 100 张。");
                }
            } else {
                requireVolume(unitVolume.multiply(strategySize), lot, minimum);
                int combined = "turtle-signal".equals(request.history().templateId()) ? 4 : 1;
                requireVolume(unitVolume.multiply(strategySize).multiply(BigDecimal.valueOf(combined)), lot, minimum);
            }
            Instant now = clock.instant();
            Session session = new Session(UUID.randomUUID().toString(), account, request.history().templateId(),
                    NAMES.get(request.history().templateId()), symbol, request.history().bar(), parameters,
                    unitVolume, tick, "STARTING", "STOPPED", now, now, null, null,
                    "正在读取实时行情并预热策略。", mapper.createObjectNode());
            try { repository.insert(session); }
            catch (DuplicateKeyException exception) { throw failure(HttpStatus.CONFLICT, "策略实例标识发生冲突，请重试。"); }
            try {
                ObjectNode payload = history.prepareLiveHistory(request.history());
                JsonNode candles = payload.path("candles");
                Instant lastBar = Instant.parse(candles.get(candles.size() - 1).path("datetime").asText());
                // History pagination can take time; never start from an earlier account snapshot.
                JsonNode startingSnapshot = gateway.state();
                requireConnection(startingSnapshot);
                QuantLivePortfolio.Book startingBook = portfolio.refresh(symbol, startingSnapshot);
                portfolio.requireManaged(startingBook, true);
                payload.put("sessionId", session.sessionId()).put("unitVolume", unitVolume)
                        .put("lotSize", lot).put("minSize", minimum).put("priceTick", tick);
                payload.set("snapshot", portfolio.project(session, startingBook));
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
            if (!Set.of("STOPPED", "ERROR").contains(session.status())) {
                persist(session, "STOPPING", "STOPPED", "正在停止策略并撤销此策略挂单，已有持仓保留。", session.runtime(), session.lastBarTime(), session.lastTickTime());
                cleanup(required(account, sessionId));
            }
            JsonNode snapshot = accountSnapshot();
            ReconciliationData reconciliation = reconciliation(account, session.instId(), snapshot, clock.instant());
            return data(required(account, sessionId), reconciliation);
        } finally { execution.unlock(); }
    }

    void poll() {
        if (!execution.tryLock()) return;
        try {
            List<Session> active = repository.active();
            readRetries.keySet().retainAll(active.stream().map(Session::sessionId).toList());
            pendingIntents.retainAll(active.stream().map(Session::sessionId).toList());
            for (Session session : active) {
                boolean runtimeAdvanced = false;
                try {
                    if (session.status().equals("STOPPING")) { cleanup(session); continue; }
                    if (!Set.of("RUNNING", "RECOVERING").contains(session.status())) {
                        failAndCleanup(session, "策略启动未完成，请重新启动。"); continue;
                    }
                    // A legacy runtime may survive a Java-only restart. Gate it before recovery
                    // or outbox execution; normal shutdown preserves positions and saved history.
                    if (!QuantBacktestRequest.supports(session.templateId(), session.bar())) {
                        failAndCleanup(session, "原策略模板或 K 线周期已停用，停止执行并保留已有持仓，请选择可用模板重新启动。");
                        continue;
                    }
                    ReadRetry retry = readRetries.get(session.sessionId());
                    if (retry != null && clock.instant().isBefore(retry.nextAttempt())) continue;
                    JsonNode snapshot = gateway.state();
                    requireConnection(snapshot);
                    QuantLivePortfolio.Book book = portfolio.refresh(session.instId(), snapshot);
                    portfolio.requireManaged(book, false);
                    portfolio.requireExclusive(book, session);
                    if (pendingIntents.contains(session.sessionId()) && session.status().equals("RUNNING")) {
                        JsonNode pending = runtime.liveState(session.sessionId());
                        runtimeAdvanced = true;
                        JsonNode reconciled = executeIntents(session, pending, false);
                        persistRuntime(session, reconciled, "RUNNING", "正在逐笔核对策略委托。", session.lastBarTime(), session.lastTickTime());
                        continue;
                    }
                    if (session.status().equals("RECOVERING")) {
                        JsonNode context = runtime.liveState(session.sessionId());
                        if (context == null || !session.sessionId().equals(context.path("sessionId").asText())
                                || !"RUNNING".equals(context.path("status").asText())
                                || !context.path("intents").isArray() || !context.path("intents").isEmpty()
                                || !context.path("runtime").equals(session.runtime())) {
                            throw failure(HttpStatus.CONFLICT, "策略上下文丢失或与持久快照不一致，不能自动续跑；核对并撤销本实例挂单后需重新启动。");
                        }
                        persist(session, "RUNNING", session.terminalStatus(), "重启核对通过，已恢复原策略上下文。",
                                session.runtime(), session.lastBarTime(), session.lastTickTime());
                        readRetries.remove(session.sessionId());
                        continue;
                    }
                    JsonNode ticker = gateway.ticker(session.instId());
                    Instant tickTime = Instant.parse(ticker.path("datetime").asText());
                    BigDecimal price = ticker.has("last") ? numeric(ticker, "last") : numeric(ticker, "price");
                    if (price.signum() <= 0) throw failure(HttpStatus.BAD_GATEWAY, "OKX 行情价格无效，暂停策略并核对数据。");
                    if (tickTime.isBefore(clock.instant().minusSeconds(30)) || tickTime.isAfter(clock.instant().plusSeconds(5))) {
                        throw new OKXDemoGateway.TransientReadException("OKX 报价未更新，暂停新交易并等待自动重试。");
                    }
                    ObjectNode payload = mapper.createObjectNode().put("sessionId", session.sessionId());
                    payload.set("snapshot", portfolio.project(session, book));
                    ObjectNode tick = payload.putObject("tick").put("price", price).put("datetime", tickTime.toString());
                    for (String field : List.of("bidPrice", "askPrice")) if (ticker.hasNonNull(field)) tick.set(field, ticker.get(field));
                    ArrayNode candles = history.liveCandles(session.instId(), session.bar(), session.lastBarTime());
                    payload.set("candles", candles);
                    runtimeAdvanced = true;
                    JsonNode response = runtime.live("step", payload);
                    response = executeIntents(session, response, false);
                    Instant lastBar = candles.isEmpty() ? session.lastBarTime() : Instant.parse(candles.get(candles.size() - 1).path("datetime").asText());
                    persistRuntime(session, response, "RUNNING", "策略运行中，订单发送至 OKX 官方模拟盘。", lastBar, tickTime);
                    readRetries.remove(session.sessionId());
                } catch (RuntimeException exception) {
                    if (!runtimeAdvanced && exception instanceof com.stockvision.common.TransientReadException) {
                        ReadRetry previous = readRetries.get(session.sessionId());
                        int failures = previous == null ? 1 : Math.min(previous.failures() + 1, 3);
                        long seconds = 15L << (failures - 1);
                        readRetries.put(session.sessionId(), new ReadRetry(failures, clock.instant().plusSeconds(seconds)));
                        persist(session, session.status(), session.terminalStatus(),
                                detail(exception) + " 暂停新交易，" + seconds + " 秒后自动重试；已有持仓与委托保留。",
                                session.runtime(), session.lastBarTime(), session.lastTickTime());
                    } else {
                        readRetries.remove(session.sessionId());
                        failAndCleanup(session, detail(exception));
                    }
                }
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
            boolean placed = false, deferred = false;
            intentsLoop:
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
                            if (repository.owns(session, client)) {
                                // A repeated outbox command must never issue another POST, even if the first lookup is 404.
                                try { order = gateway.order(session.instId(), client); }
                                catch (ResponseStatusException exception) {
                                    if (exception.getStatusCode().value() == 404) throw failure(HttpStatus.SERVICE_UNAVAILABLE,
                                            "已有发单记录但交易所尚未查到结果，继续核对，禁止重复发单。");
                                    throw exception;
                                }
                                break;
                            }
                            if (!"LIMIT".equals(intent.path("type").asText())) {
                                throw failure(HttpStatus.BAD_REQUEST, "策略仅支持限价挂单。");
                            }
                            QuantLivePortfolio.Book book;
                            JsonNode executionIntent;
                            try {
                                JsonNode fresh = gateway.state();
                                requireConnection(fresh);
                                book = portfolio.refresh(session.instId(), fresh);
                                portfolio.requireManaged(book, false);
                                portfolio.requireExclusive(book, session);
                                executionIntent = QuantMakerOrder.prepare(intent, gateway.ticker(session.instId()), session.priceTick(), clock.instant());
                            } catch (com.stockvision.common.TransientReadException exception) {
                                // No ownership or POST for this command yet. Keep its runtime outbox intact.
                                feedback.remove(feedback.size() - 1);
                                deferred = true;
                                break intentsLoop;
                            }
                            // Commit ownership before HTTP; a crash after exchange acceptance can still cancel this order.
                            repository.own(session, client, clock.instant());
                            JsonNode routed = portfolio.route(session, executionIntent, book);
                            try {
                                order = gateway.place(routed);
                                placed = true;
                            }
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
                // A fill and account positions are not an atomic exchange snapshot. Ack one placement
                // then recheck on a later poll before sending the next command (e.g. close then reverse).
                if (placed && !stopping) break;
            }
            if (feedback.isEmpty()) break;
            JsonNode snapshot = gateway.state();
            requireConnection(snapshot);
            QuantLivePortfolio.Book book = portfolio.refresh(session.instId(), snapshot);
            ObjectNode ack = mapper.createObjectNode().put("sessionId", session.sessionId());
            ack.set("snapshot", portfolio.project(session, book)); ack.set("feedback", feedback);
            response = runtime.live("ack", ack);
            if (!stopping && (placed || deferred)) break;
        }
        if (!stopping) {
            if (response.path("intents").isArray() && !response.path("intents").isEmpty()) pendingIntents.add(session.sessionId());
            else pendingIntents.remove(session.sessionId());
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
                QuantLivePortfolio.Book book = portfolio.refresh(session.instId(), snapshot);
                try {
                    ObjectNode stop = mapper.createObjectNode().put("sessionId", session.sessionId()); stop.set("snapshot", portfolio.project(session, book));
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
                QuantLivePortfolio.Book book = portfolio.refresh(session.instId(), snapshot);
                ObjectNode ack = mapper.createObjectNode().put("sessionId", session.sessionId());
                ack.set("snapshot", portfolio.project(session, book)); ack.set("feedback", finalFeedback);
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

    private void requireConnection(JsonNode snapshot) {
        JsonNode connection = snapshot.path("connection");
        if (!connection.path("connected").asBoolean(false)) throw failure(HttpStatus.SERVICE_UNAVAILABLE, connection.path("message").asText("OKX 模拟盘未连接。"));
        if (!Set.of("2", "3").contains(connection.path("acctLv").asText())) throw failure(HttpStatus.CONFLICT,
                "请先在 OKX 官方模拟盘切换为支持逐仓永续合约的账户模式，再启动策略。");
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
        return data(session, new ReconciliationData("UNAVAILABLE", null, null, null, "等待下一次交易所仓位核对。", null));
    }
    private SessionData data(Session session, ReconciliationData reconciliation) {
        JsonNode runtimeState = session.runtime();
        BigDecimal contracts = portfolio.position(session);
        BigDecimal units = portfolio.positionUnits(session, contracts);
        if (reconciliation == null) reconciliation = new ReconciliationData("UNAVAILABLE", null, null, null, "等待下一次交易所仓位核对。", null);
        return new SessionData(session.sessionId(), session.templateId(), session.strategyName(), session.instId(), session.bar(),
                session.parameters(), session.unitVolume(), session.priceTick(), session.status(), session.createdAt(), session.updatedAt(),
                session.lastBarTime(), session.lastTickTime(), session.message(), runtimeState.path("variables"), mapper.getNodeFactory().numberNode(units),
                runtimeState.has("logs") ? runtimeState.path("logs") : mapper.createArrayNode(), repository.orders(session),
                runtimeState.has("stops") ? runtimeState.path("stops") : mapper.createArrayNode(),
                reconciliation.forSession(session.flatReconciledAt() == null ? contracts : BigDecimal.ZERO));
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
