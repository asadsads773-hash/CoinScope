package com.stockvision.quant;

import static com.stockvision.quant.QuantLiveModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.jin10.QqqNewsShadowStore;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Durable strategy execution on the repository and gateway for a single environment. */
@Service
@Primary
public class QuantLiveService {
    private static final String STOP_AND_CLOSE = "FLATTEN";
    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry(QuantBacktestRequest.BTC_DRIFT, "BTC 双向趋势动量"),
            Map.entry("double-ma", "双均线策略"), Map.entry("boll-channel", "布林通道策略"),
            Map.entry("ema-cross", "EMA 双均线策略"),
            Map.entry("trend-pullback", "趋势回踩策略"),
            Map.entry("rsi-trend-pullback", "顺势 RSI 回撤"),
            Map.entry("keltner-breakout", "肯特纳通道突破"),
            Map.entry("donchian-one", "唐奇安单仓突破"),
            Map.entry("atr-rsi", "ATR / RSI 策略"), Map.entry("dual-thrust", "Dual Thrust 策略"),
            Map.entry("test-strategy", "委托测试策略"),
            Map.entry("turtle-signal", "海龟信号策略"), Map.entry("adx-regime", "ADX 行情状态切换"),
            Map.entry("tsmom", "时间序列动量"), Map.entry("zscore-reversion", "Z 值均值回归"),
            Map.entry("supertrend", "Supertrend 趋势策略"), Map.entry("squeeze", "波动率压缩突破"));
    private final QuantLiveRepository repository;
    private final QuantTradingService history;
    private final QuantServiceClient runtime;
    private final OkxTradingGateway gateway;
    private final OkxTradingEnvironment environment;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final QuantLivePortfolio portfolio;
    private QqqNewsShadowStore newsShadow;
    private final BtcEventExecution eventExecution;
    void observeEvents(BtcEventAutomation.Config config, JsonNode report) {
        execution.lock();
        try { eventExecution.observe(config,report); eventExecution.ready(); }
        finally { execution.unlock(); }
    }
    void disableEventEntries() {
        execution.lock();
        try { eventExecution.disabled(); eventExecution.ready(); } finally { execution.unlock(); }
    }
    private final ReentrantLock execution = new ReentrantLock();
    private record ReadRetry(int failures, Instant nextAttempt) {}
    private final Map<String, ReadRetry> readRetries = new LinkedHashMap<>();
    private final Set<String> pendingIntents = new HashSet<>();

    @Autowired
    public QuantLiveService(@Qualifier("quantLiveRepository") QuantLiveRepository repository, QuantTradingService history, QuantServiceClient runtime,
                            OKXDemoGateway gateway, ObjectMapper mapper) {
        this(repository, history, runtime, gateway, mapper, Clock.systemUTC());
    }
    QuantLiveService(QuantLiveRepository repository, QuantTradingService history, QuantServiceClient runtime,
                     OKXDemoGateway gateway, ObjectMapper mapper, Clock clock) {
        this(repository, history, runtime, gateway, mapper, clock, OkxTradingEnvironment.DEMO);
    }
    QuantLiveService(QuantLiveRepository repository, QuantTradingService history, QuantServiceClient runtime,
                     OkxTradingGateway gateway, ObjectMapper mapper, Clock clock, OkxTradingEnvironment environment) {
        this.repository = repository; this.history = history; this.runtime = runtime;
        this.gateway = gateway; this.mapper = mapper; this.clock = clock;
        this.environment = environment;
        this.portfolio = new QuantLivePortfolio(repository, gateway, mapper, clock, environment);
        this.eventExecution = environment == OkxTradingEnvironment.DEMO ? new BtcEventExecution(repository,history,gateway,portfolio,clock,mapper) : null;
    }
    @PostConstruct void recoverAfterRestart() { repository.recover(clock.instant()); }

    @Autowired(required = false)
    void setNewsShadow(QqqNewsShadowStore newsShadow) { this.newsShadow = newsShadow; }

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
            ObjectNode unavailable = mapper.createObjectNode().put("gatewayName", environment.gatewayName());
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
            } else if (environment == OkxTradingEnvironment.DEMO && book.hasOpposingPositions()
                    || environment == OkxTradingEnvironment.REAL && book.sessions().stream().filter(book::holdsOwnership).limit(2).count() > 1) {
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

    public JsonNode leverage(String rawAccount, String instId) {
        uuid(rawAccount, "X-Paper-Account");
        return mapper.createObjectNode().put("instId", instId).put("leverage", gateway.isolatedLeverage(instId));
    }

    public SessionData start(String rawAccount, JsonNode input) {
        String account = uuid(rawAccount, "X-Paper-Account");
        QuantLiveRequest request = QuantLiveRequest.parse(input, mapper);
        QuantStrategyAvailability.requireSelectable(request.history());
        String templateId = request.history().templateId();
        if (environment == OkxTradingEnvironment.REAL) {
            if ("test-strategy".equals(templateId)) throw failure(HttpStatus.BAD_REQUEST, "委托测试策略仅支持模拟盘。");
            if (QuantBacktestRequest.paperOnly(templateId)) throw failure(HttpStatus.BAD_REQUEST, NAMES.get(templateId) + "处于模拟验证阶段。");
            if (request.unitNotionalUsdt() == null || request.leverage() == null) {
                throw failure(HttpStatus.BAD_REQUEST, "实盘启动需要明确填写每策略单位金额和逐仓杠杆。");
            }
        }
        if (!gateway.configured()) throw failure(HttpStatus.SERVICE_UNAVAILABLE, "请先在后端配置 OKX " + environment.label() + "凭据。");
        JsonNode parameters = request.history().payload().path("parameters");
        boolean dynamic = QuantBacktestRequest.customTemplate(templateId);
        BigDecimal strategySize = parameters.has("fixed_size") ? parameters.path("fixed_size").decimalValue() : BigDecimal.ONE;
        BigDecimal maximumUnits = dynamic ? parameters.path("max_position").decimalValue()
                : "turtle-signal".equals(templateId) ? strategySize.multiply(BigDecimal.valueOf(4)) : strategySize;
        execution.lock();
        try {
            String symbol = request.history().instId();
            JsonNode snapshot = gateway.state();
            requireConnection(snapshot);
            checkRealFunds(snapshot, request, maximumUnits);
            QuantLivePortfolio.Book initialBook = portfolio.refresh(symbol, snapshot);
            portfolio.requireManaged(initialBook, true);
            portfolio.requireStart(initialBook, templateId, request.history().bar());
            if (environment == OkxTradingEnvironment.DEMO && request.leverage() != null
                    && initialBook.sessions().stream().anyMatch(initialBook::holdsOwnership)
                    && gateway.isolatedLeverage(symbol).compareTo(request.leverage()) != 0) {
                throw failure(HttpStatus.CONFLICT, "同合约的模拟策略共用逐仓杠杆，请使用 OKX 当前倍数。");
            }
            if (request.leverage() == null) requireSafeIsolatedLeverage(symbol);
            JsonNode instrument = gateway.instrument(symbol);
            if (!symbol.equals(instrument.path("instId").asText())
                    || !"USDT".equals(instrument.path("settleCcy").asText())
                    || !"linear".equals(instrument.path("ctType").asText())) {
                throw failure(HttpStatus.BAD_GATEWAY, "OKX 合约规格品种或结算类型不匹配，不能启动策略。");
            }
            if (!instrument.path("state").asText().equals("live")) {
                throw failure(HttpStatus.CONFLICT, "此 OKX 合约当前不可交易，请更换品种或稍后重试。");
            }
            JsonNode maxLeverage = instrument.path("maxLeverage");
            if (request.leverage() != null && maxLeverage.isNumber() && maxLeverage.decimalValue().signum() > 0
                    && request.leverage().compareTo(maxLeverage.decimalValue()) > 0) {
                throw failure(HttpStatus.BAD_REQUEST, "此合约的逐仓杠杆最高为 " + maxLeverage.asText() + " 倍。");
            }
            BigDecimal lot = numeric(instrument, "lotSz");
            BigDecimal minimum = numeric(instrument, "minSz");
            BigDecimal tick = numeric(instrument, "tickSz");
            if (lot.signum() <= 0 || minimum.signum() <= 0 || tick.signum() <= 0) throw failure(HttpStatus.BAD_GATEWAY, "OKX 合约规格无效。");
            if (request.priceTick().compareTo(tick) != 0) throw failure(HttpStatus.BAD_REQUEST, "价格最小变动必须使用 OKX 合约 tickSz：" + tick.toPlainString() + "。");
            BigDecimal unitVolume = request.unitNotionalUsdt() == null ? request.unitVolume()
                    : QuantNotionalSizing.contracts(request.unitNotionalUsdt(), instrument, gateway.ticker(symbol), clock.instant());
            requireVolume(unitVolume, lot, minimum);
            if (dynamic) {
                // Dynamic volatility sizing is rounded DOWN to lotSz by the custom runtime; below-minimum signals are skipped.
                // Check its worst-case contract cap without rejecting fractional strategy units before that rounding.
                if (unitVolume.multiply(maximumUnits).compareTo(new BigDecimal("100")) > 0) {
                    throw failure(HttpStatus.BAD_REQUEST, "单位张数与最大策略仓位的乘积不能超过 100 张。");
                }
            } else {
                requireVolume(unitVolume.multiply(strategySize), lot, minimum);
                requireVolume(unitVolume.multiply(maximumUnits), lot, minimum);
            }
            Instant now = clock.instant();
            Session session = new Session(UUID.randomUUID().toString(), account, request.history().templateId(),
                    NAMES.get(request.history().templateId()), symbol, request.history().bar(), parameters,
                    unitVolume, tick, "STARTING", "STOPPED", now, now, null, null,
                    "正在读取实时行情并预热策略。", mapper.createObjectNode());
            try { repository.insert(session); }
            catch (DuplicateKeyException exception) {
                throw failure(HttpStatus.CONFLICT, environment == OkxTradingEnvironment.REAL
                        ? "该合约已有启动或运行中的实盘策略，请刷新状态。" : "该合约和周期已有同一模板的模拟实例，请刷新状态。");
            }
            boolean leverageChanged = false;
            try {
                ObjectNode payload = history.prepareLiveHistory(request.history());
                JsonNode candles = payload.path("candles");
                Instant lastBar = Instant.parse(candles.get(candles.size() - 1).path("datetime").asText());
                // History pagination can take time; never start from an earlier account snapshot.
                JsonNode startingSnapshot = gateway.state();
                requireConnection(startingSnapshot);
                checkRealFunds(startingSnapshot, request, maximumUnits);
                QuantLivePortfolio.Book startingBook = portfolio.refresh(symbol, startingSnapshot);
                portfolio.requireManaged(startingBook, true);
                if (request.leverage() == null) requireSafeIsolatedLeverage(symbol);
                payload.put("sessionId", session.sessionId()).put("unitVolume", unitVolume)
                        .put("lotSize", lot).put("minSize", minimum).put("priceTick", tick);
                payload.set("snapshot", portfolio.project(session, startingBook));
                persist(session, "STARTING", "STOPPED", "指标预热完成，正在启动策略。", session.runtime(), lastBar, null);
                JsonNode response = strategyCall(session,"start", payload);
                if (environment == OkxTradingEnvironment.REAL && (!response.path("runtime").isObject()
                        || !response.path("intents").isArray() || !response.path("intents").isEmpty())) {
                    throw failure(HttpStatus.BAD_GATEWAY, "实盘预热未返回空委托队列，策略未启动。");
                }
                if (request.leverage() != null) {
                    if (!response.path("runtime").isObject()) throw failure(HttpStatus.BAD_GATEWAY, "策略预热暂未确认。");
                    leverageChanged = applyLeverage(session, request.leverage());
                }
                response = executeIntents(session, response, false);
                persistRuntime(session, response, "RUNNING", "已连接 OKX 官方" + environment.label() + "，等待策略信号。", lastBar, null);
            } catch (RuntimeException exception) {
                if (leverageChanged) {
                    String message = "OKX 已确认逐仓杠杆为 " + request.leverage().stripTrailingZeros().toPlainString()
                            + " 倍，策略启动未完成。" + detail(exception);
                    failAndCleanup(session, message);
                    throw failure(HttpStatus.BAD_GATEWAY, message);
                }
                failAndCleanup(session, detail(exception));
                throw exception;
            }
            return data(required(account, session.sessionId()));
        } finally { execution.unlock(); }
    }

    private void checkRealFunds(JsonNode snapshot, QuantLiveRequest request, BigDecimal maximumUnits) {
        if (environment != OkxTradingEnvironment.REAL) return;
        BigDecimal available = numeric(snapshot.path("account"), "available");
        BigDecimal maximumNotional = request.unitNotionalUsdt().multiply(maximumUnits);
        if (available.signum() <= 0 || maximumNotional.compareTo(available.multiply(request.leverage())) > 0) {
            throw failure(HttpStatus.CONFLICT, "实盘可用 USDT 不足以覆盖策略最大仓位的保证金，请调整单位金额或仓位参数。");
        }
    }

    private void requireSafeIsolatedLeverage(String symbol) {
        BigDecimal current = gateway.isolatedLeverage(symbol);
        if (current == null || current.compareTo(BigDecimal.ONE) < 0) {
            throw failure(HttpStatus.BAD_GATEWAY, "OKX 当前逐仓杠杆暂无法确认。");
        }
        if (!QuantLiveRequest.allowsLeverage(current)) {
            throw failure(HttpStatus.CONFLICT, "OKX 当前逐仓杠杆为 " + current.stripTrailingZeros().toPlainString()
                    + " 倍，超过 " + QuantLiveRequest.MAX_LEVERAGE + " 倍上限。请填写允许范围内的逐仓杠杆。");
        }
    }

    private boolean applyLeverage(Session session, BigDecimal requested) {
        String symbol = session.instId();
        if (gateway.isolatedLeverage(symbol).compareTo(requested) == 0) return false;
        JsonNode snapshot = gateway.state();
        requireConnection(snapshot);
        if (!snapshot.path("positions").isArray()) throw failure(HttpStatus.BAD_GATEWAY, "持仓未确认，暂不能调整逐仓杠杆。");
        QuantLivePortfolio.Book book = portfolio.refresh(symbol, snapshot);
        portfolio.requireManaged(book, true);
        portfolio.requireExclusive(book, session);
        if (!book.exchangeFlat() || book.hasOpenOrders()) {
            throw failure(HttpStatus.CONFLICT, "调整逐仓杠杆前，请先确认该合约空仓且没有未完成委托。");
        }
        try {
            gateway.setIsolatedLeverage(symbol, requested);
            if (gateway.isolatedLeverage(symbol).compareTo(requested) == 0) return true;
        } catch (ResponseStatusException exception) {
            throw failure(HttpStatus.BAD_GATEWAY, "逐仓杠杆调整未获确认，策略未启动。请重新读取当前倍数。" + detail(exception));
        }
        throw failure(HttpStatus.BAD_GATEWAY, "OKX 逐仓杠杆与所选倍数不符，策略未启动。请重新读取当前倍数。");
    }

    public SessionData stop(String rawAccount, String rawSession) {
        String account = uuid(rawAccount, "X-Paper-Account");
        String sessionId = uuid(rawSession, "sessionId");
        execution.lock();
        try {
            Session session = required(account, sessionId);
            if (!Set.of("STOPPED", "ERROR", "FLATTENING").contains(session.status()) && !STOP_AND_CLOSE.equals(session.terminalStatus())) {
                persist(session, "STOPPING", "STOPPED", "正在停止策略并撤销此策略挂单，已有持仓保留。", session.runtime(), session.lastBarTime(), session.lastTickTime());
                if (!BtcEventExecution.TEMPLATE.equals(session.templateId())) cleanup(required(account, sessionId));
            }
            JsonNode snapshot = accountSnapshot();
            ReconciliationData reconciliation = reconciliation(account, session.instId(), snapshot, clock.instant());
            return data(required(account, sessionId), reconciliation);
        } finally { execution.unlock(); }
    }

    public SessionData stopAndClose(String rawAccount, String rawSession) {
        String account = uuid(rawAccount, "X-Paper-Account");
        String sessionId = uuid(rawSession, "sessionId");
        execution.lock();
        try {
            Session session = required(account, sessionId);
            if (Set.of("STOPPED", "ERROR").contains(session.status())) {
                if (session.flatReconciledAt() == null && portfolio.position(session).signum() != 0) {
                    QuantLivePortfolio.Book book = portfolio.refresh(session.instId(), gateway.state());
                    portfolio.requireManaged(book, true);
                    portfolio.requireExecutionAccess(book, session);
                    if (!repository.reopenForClose(session, clock.instant())) throw failure(HttpStatus.CONFLICT, "实例状态已变更，请刷新后核对。");
                }
            } else if (!"FLATTENING".equals(session.status()) && !STOP_AND_CLOSE.equals(session.terminalStatus())) {
                persist(session, "STOPPING", STOP_AND_CLOSE, "已冻结策略，正在撤销原挂单。", session.runtime(), session.lastBarTime(), session.lastTickTime());
            }
            return data(required(account, sessionId));
        } finally { execution.unlock(); }
    }

    void poll() {
        if (!execution.tryLock()) return;
        try {
            List<Session> active = repository.active();
            readRetries.keySet().retainAll(active.stream().map(Session::sessionId).toList());
            pendingIntents.retainAll(active.stream().map(Session::sessionId).toList());
            var demoBooks = new java.util.HashMap<String, QuantLivePortfolio.Book>();
            var demoQuotes = new java.util.HashMap<String, JsonNode>();
            var demoCandles = new java.util.HashMap<CandleRead, ArrayNode>();
            for (Session session : active) {
                boolean runtimeAdvanced = false;
                String symbol = session.instId();
                try {
                    if (eventExecution!=null && BtcEventExecution.TEMPLATE.equals(session.templateId()) && !session.status().equals("FLATTENING")) {
                        demoBooks.remove(symbol);
                        try { eventExecution.tick(session); }
                        catch (RuntimeException e) {
                            String message="事件委托或行情待核对："+detail(e);
                            if (!message.equals(session.message())) persist(session,session.status(),session.terminalStatus(),message,
                                    session.runtime(),session.lastBarTime(),session.lastTickTime());
                        }
                        continue;
                    }
                    if (session.status().equals("STOPPING")) { demoBooks.remove(symbol); cleanup(session); continue; }
                    if (session.status().equals("FLATTENING")) { demoBooks.remove(symbol); flatten(session); continue; }
                    if (!Set.of("RUNNING", "RECOVERING").contains(session.status())) {
                        demoBooks.remove(symbol);
                        failAndCleanup(session, "策略启动未完成，请重新启动。"); continue;
                    }
                    // A legacy runtime may survive a Java-only restart. Gate it before recovery
                    // or outbox execution; normal shutdown preserves positions and saved history.
                    if (!QuantBacktestRequest.supports(session.templateId(), session.bar())) {
                        demoBooks.remove(symbol);
                        failAndCleanup(session, "原策略模板或 K 线周期已停用，停止执行并保留已有持仓，请选择可用模板重新启动。");
                        continue;
                    }
                    ReadRetry retry = readRetries.get(session.sessionId());
                    if (retry != null && clock.instant().isBefore(retry.nextAttempt())) continue;
                    QuantLivePortfolio.Book book = demoBooks.get(symbol);
                    if (book == null) {
                        JsonNode snapshot = gateway.state();
                        requireConnection(snapshot);
                        book = portfolio.refresh(symbol, snapshot);
                        if (environment == OkxTradingEnvironment.DEMO) demoBooks.put(symbol, book);
                    }
                    portfolio.requireManaged(book, false);
                    portfolio.requireExecutionAccess(book, session);
                    if (pendingIntents.contains(session.sessionId()) && session.status().equals("RUNNING")) {
                        demoBooks.remove(symbol);
                        JsonNode pending = strategyState(session);
                        runtimeAdvanced = true;
                        JsonNode reconciled = executeIntents(session, pending, false);
                        persistRuntime(session, reconciled, "RUNNING", "正在逐笔核对策略委托。", session.lastBarTime(), session.lastTickTime());
                        continue;
                    }
                    if (session.status().equals("RECOVERING")) {
                        JsonNode context = strategyState(session);
                        if (context == null || !session.sessionId().equals(context.path("sessionId").asText())
                                || !"RUNNING".equals(context.path("status").asText())
                                || !context.path("intents").isArray() || !context.path("intents").isEmpty()
                                || !sameExecutionRuntime(session.runtime(), context.path("runtime"))) {
                            throw failure(HttpStatus.CONFLICT, "策略上下文丢失或与持久快照不一致，不能自动续跑；核对并撤销本实例挂单后需重新启动。");
                        }
                        persist(session, "RUNNING", session.terminalStatus(), "重启核对通过，已恢复原策略上下文。",
                                context.path("runtime"), session.lastBarTime(), session.lastTickTime());
                        readRetries.remove(session.sessionId());
                        continue;
                    }
                    JsonNode ticker = environment == OkxTradingEnvironment.DEMO
                            ? demoQuotes.computeIfAbsent(symbol, gateway::ticker) : gateway.ticker(symbol);
                    Instant tickTime = Instant.parse(ticker.path("datetime").asText());
                    BigDecimal price = ticker.has("last") ? numeric(ticker, "last") : numeric(ticker, "price");
                    if (price.signum() <= 0) throw failure(HttpStatus.BAD_GATEWAY, "OKX 行情价格无效，暂停策略并核对数据。");
                    if (tickTime.isBefore(clock.instant().minusSeconds(30)) || tickTime.isAfter(clock.instant().plusSeconds(5))) {
                        throw new OkxTradingGateway.TransientReadException("OKX 报价未更新，暂停新交易并等待自动重试。");
                    }
                    ObjectNode payload = mapper.createObjectNode().put("sessionId", session.sessionId());
                    payload.set("snapshot", portfolio.project(session, book));
                    ObjectNode tick = payload.putObject("tick").put("price", price).put("datetime", tickTime.toString());
                    for (String field : List.of("bidPrice", "askPrice")) if (ticker.hasNonNull(field)) tick.set(field, ticker.get(field));
                    var key = new CandleRead(symbol, session.bar(), session.lastBarTime());
                    ArrayNode candles = environment == OkxTradingEnvironment.DEMO
                            ? demoCandles.computeIfAbsent(key, read -> history.liveCandles(read.symbol(), read.bar(), read.lastBar()))
                            : history.liveCandles(symbol, session.bar(), session.lastBarTime());
                    payload.set("candles", candles);
                    runtimeAdvanced = true;
                    JsonNode response = strategyCall(session,"step", payload);
                    // A sibling must refresh its book after any order or cancellation.
                    if (!response.path("intents").isEmpty()) demoBooks.remove(symbol);
                    response = executeIntents(session, response, false);
                    Instant lastBar = candles.isEmpty() ? session.lastBarTime() : Instant.parse(candles.get(candles.size() - 1).path("datetime").asText());
                    persistRuntime(session, response, "RUNNING", "策略运行中，订单发送至 OKX 官方" + environment.label() + "。", lastBar, tickTime);
                    readRetries.remove(session.sessionId());
                } catch (RuntimeException exception) {
                    demoBooks.remove(symbol);
                    demoQuotes.remove(symbol);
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

    private record CandleRead(String symbol, String bar, Instant lastBar) { }

    private boolean isDrift(Session session) {
        return environment == OkxTradingEnvironment.DEMO && QuantBacktestRequest.BTC_DRIFT.equals(session.templateId());
    }

    private JsonNode strategyCall(Session session,String action,JsonNode payload) {
        return isDrift(session) ? runtime.liveDrift(action,payload) : runtime.live(action,payload);
    }

    private JsonNode strategyState(Session session) {
        return isDrift(session) ? runtime.driftLiveState(session.sessionId()) : runtime.liveState(session.sessionId());
    }

    private static boolean sameExecutionRuntime(JsonNode saved, JsonNode running) {
        if (!(saved instanceof ObjectNode savedObject) || !(running instanceof ObjectNode runningObject)) return false;
        // Logs are diagnostic, while positions, cursors and executable state must still agree exactly.
        ObjectNode savedState = savedObject.deepCopy();
        ObjectNode runningState = runningObject.deepCopy();
        savedState.remove("logs");
        runningState.remove("logs");
        return !savedState.isEmpty() && savedState.equals(runningState);
    }

    private JsonNode executeIntents(Session session, JsonNode initial, boolean stopping) {
        JsonNode response = initial;
        String openingBlocked = null;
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
                            boolean opening = "OPEN".equals(intent.path("offset").asText());
                            boolean driftOrder = isDrift(session);
                            if (driftOrder && !(opening ? "FOK_ENTRY" : "IOC_EXIT").equals(intent.path("executionPolicy").asText())) {
                                throw failure(HttpStatus.BAD_REQUEST,"动量策略委托类型不匹配。");
                            }
                            if (driftOrder && opening && !clock.instant().plusSeconds(5).isBefore(
                                    Instant.parse(intent.path("entryDeadline").asText()))) {
                                rejectOpening(item,session,intent,"已错过收盘后的开盘窗口。");
                                continue;
                            }
                            QuantLivePortfolio.Book book;
                            JsonNode executionIntent;
                            try {
                                JsonNode fresh = gateway.state();
                                requireConnection(fresh);
                                book = portfolio.refresh(session.instId(), fresh);
                                portfolio.requireManaged(book, false);
                                portfolio.requireExecutionAccess(book, session);
                                JsonNode quote = gateway.ticker(session.instId());
                                if (driftOrder && !opening) {
                                    executionIntent = ((ObjectNode) intent.deepCopy()).put("price",
                                            QuantMakerOrder.protectiveClosePrice(quote,session.priceTick(),
                                                    "LONG".equals(intent.path("direction").asText()),clock.instant()));
                                } else {
                                    executionIntent = driftOrder ? intent : QuantMakerOrder.prepare(intent,quote,session.priceTick(),clock.instant());
                                }
                            } catch (com.stockvision.common.TransientReadException exception) {
                                // No ownership or POST for this command yet. Keep its runtime outbox intact.
                                feedback.remove(feedback.size() - 1);
                                deferred = true;
                                break intentsLoop;
                            }
                            if ("OPEN".equals(intent.path("offset").asText())) {
                                if (portfolio.conflictsWithDemoOpening(book, executionIntent)) {
                                    openingBlocked = "模拟盘开仓已跳过，同合约已有反向持仓或开仓委托。";
                                    rejectOpening(item, session, intent, openingBlocked);
                                    continue;
                                }
                                try {
                                    requireSafeIsolatedLeverage(session.instId());
                                } catch (ResponseStatusException exception) {
                                    openingBlocked = "已拦截新开仓。" + detail(exception);
                                    // Retire the unsent intent without stopping the strategy or creating an exchange order record.
                                    rejectOpening(item, session, intent, openingBlocked);
                                    continue;
                                }
                            }
                            if (newsShadow != null && environment == OkxTradingEnvironment.DEMO
                                    && "OPEN".equals(intent.path("offset").asText())) {
                                newsShadow.observeDemoOpening(session.instId(), session.bar(), command, clock.instant());
                            }
                            // Commit ownership before HTTP; a crash after exchange acceptance can still cancel this order.
                            repository.own(session, client, clock.instant());
                            JsonNode routed = portfolio.route(session, executionIntent, book);
                            try {
                                order = !driftOrder ? gateway.place(routed)
                                        : opening ? gateway.placeDriftEntry(routed) : gateway.placeProtectiveClose(routed);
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
            response = strategyCall(session,"ack", ack);
            if (!stopping && (placed || deferred)) break;
        }
        if (!stopping) {
            if (response.path("intents").isArray() && !response.path("intents").isEmpty()) pendingIntents.add(session.sessionId());
            else pendingIntents.remove(session.sessionId());
        }
        if (openingBlocked != null && response instanceof ObjectNode body && !"ERROR".equals(body.path("status").asText())) {
            return body.deepCopy().put("message", openingBlocked);
        }
        return response;
    }

    private static void rejectOpening(ObjectNode feedback, Session session, JsonNode intent, String message) {
        feedback.put("skippedReason", message).putObject("order")
                .put("clientOrderId", intent.path("clientOrderId").asText()).put("instId", session.instId())
                .put("direction", intent.path("direction").asText()).put("status", "REJECTED").put("traded", 0);
    }

    private void failAndCleanup(Session session, String message) {
        Session current = repository.find(session.accountId(), session.sessionId()).orElse(session);
        persist(current, "STOPPING", isDrift(current) ? STOP_AND_CLOSE : "ERROR", message,
                current.runtime(), current.lastBarTime(), current.lastTickTime());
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
                    closingResponse = executeIntents(session, strategyCall(session,"stop", stop), true);
                    if (closingResponse.path("runtime").isObject()) stoppedRuntime = closingResponse.path("runtime");
                } catch (RuntimeException exception) {
                    // Continue exchange cleanup, then retry a reachable context until its outbox is acknowledged.
                    if (!isDrift(session) && !(exception instanceof ResponseStatusException status
                            && status.getStatusCode().value() == 404)) contextFailure = exception;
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
                JsonNode response = strategyCall(session,"ack", ack);
                if (!response.path("intents").isArray() || !response.path("intents").isEmpty()) {
                    throw failure(HttpStatus.CONFLICT, "策略停止回执尚未清空，正在重试。");
                }
                if (response.path("runtime").isObject()) stoppedRuntime = response.path("runtime");
            }
            if (STOP_AND_CLOSE.equals(session.terminalStatus())) {
                persist(session, "FLATTENING", "STOPPED", "撤单已核对，正在确认本策略可平仓位。", stoppedRuntime, session.lastBarTime(), session.lastTickTime());
            } else {
                persist(session, session.terminalStatus(), session.terminalStatus(), message, stoppedRuntime, session.lastBarTime(), session.lastTickTime());
            }
        } catch (RuntimeException exception) {
            persist(session, "STOPPING", session.terminalStatus(), message + "；撤单未完成，后台继续重试：" + detail(exception),
                    stoppedRuntime, session.lastBarTime(), session.lastTickTime());
        }
    }

    private void flatten(Session session) {
        String message;
        try {
            JsonNode snapshot = gateway.state();
            requireConnection(snapshot);
            QuantLivePortfolio.Book book = portfolio.refresh(session.instId(), snapshot);
            if (book.uncertain()) throw failure(HttpStatus.CONFLICT, "原保护委托结果尚待确认。");
            BigDecimal own = book.own(session);
            boolean blockingOrders = portfolio.hasBlockingCloseOrders(book, session);
            if (own.signum() == 0 && book.difference().signum() == 0 && !book.incompatibleMargin() && !blockingOrders) {
                persist(session, "STOPPED", "STOPPED", "已停止，交易所成交与策略账本核对完成。本策略已空仓。",
                        session.runtime(), session.lastBarTime(), session.lastTickTime());
                return;
            }
            portfolio.requireManaged(book, false);
            portfolio.requireExecutionAccess(book, session);
            if (blockingOrders) throw failure(HttpStatus.CONFLICT, "仍有未终结委托，等待交易所回执。");
            Instant now = clock.instant();
            if (repository.links(session).stream().anyMatch(link -> link.intent() != null && link.intent().path("protectionExit").asBoolean()
                    && link.lastAttemptAt() != null && now.isBefore(link.lastAttemptAt().plusSeconds(15)))) return;

            JsonNode specification = gateway.instrument(session.instId());
            BigDecimal lot = numeric(specification, "lotSz");
            BigDecimal tick = numeric(specification, "tickSz");
            BigDecimal amount = own.abs().min(new BigDecimal("100")).divide(lot, 0, java.math.RoundingMode.DOWN).multiply(lot);
            requireVolume(amount, lot, numeric(specification, "minSz"));
            boolean buy = own.signum() < 0;
            BigDecimal limit = QuantMakerOrder.protectiveClosePrice(gateway.ticker(session.instId()), tick, buy, now);
            String client = java.util.UUID.randomUUID().toString();
            ObjectNode intent = mapper.createObjectNode().put("clientOrderId", client).put("instId", session.instId())
                    .put("direction", buy ? "LONG" : "SHORT").put("offset", "CLOSE").put("type", "LIMIT")
                    .put("volume", amount).put("price", limit).put("protectionExit", true);
            repository.own(session, client, clock.instant());
            ObjectNode routed = portfolio.route(session, intent, book);
            try {
                repository.saveOrder(session, gateway.placeProtectiveClose(routed));
            } catch (RuntimeException exception) {
                repository.uncertainAttempt(session, client, clock.instant());
                throw exception;
            }
            message = "已提交只减仓保护委托，等待成交与剩余仓位核对。";
        } catch (RuntimeException exception) {
            message = "保护平仓待确认。" + detail(exception);
        }
        persist(session, "FLATTENING", "STOPPED", message, session.runtime(), session.lastBarTime(), session.lastTickTime());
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
        if (!connection.path("connected").asBoolean(false)) throw failure(HttpStatus.SERVICE_UNAVAILABLE, connection.path("message").asText("OKX " + environment.label() + "未连接。"));
        String accountMode = connection.path("acctLv").asText();
        if (environment == OkxTradingEnvironment.REAL && (!"REAL".equals(connection.path("environment").asText())
                || !connection.path("tradePermission").asBoolean())) {
            throw failure(HttpStatus.CONFLICT, "OKX 实盘连接未确认交易权限。");
        }
        if (environment == OkxTradingEnvironment.REAL ? !"2".equals(accountMode) : !Set.of("2", "3").contains(accountMode)) {
            throw failure(HttpStatus.CONFLICT, "请先在 OKX " + environment.label() + "切换为支持逐仓永续合约的合约模式，再启动策略。");
        }
        if (!connection.path("posMode").asText().equals("net_mode")) throw failure(HttpStatus.CONFLICT, "请先在 OKX " + environment.label() + "切换为单向持仓模式，再启动策略。");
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
