package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public class QuantSafetyService {
    private static final Logger LOGGER = LoggerFactory.getLogger(QuantSafetyService.class);
    private static final BigDecimal DEMO_BUDGET = new BigDecimal("200");
    private static final BigDecimal DEMO_MINIMUM_BUFFER = new BigDecimal("60");
    private static final BigDecimal DEMO_MINIMUM_BUFFER_RATIO = new BigDecimal("0.30");
    private static final long MARKET_STALE_SECONDS = 30;
    private static final long ACCOUNT_STALE_SECONDS = 65;
    private static final long RECONCILIATION_STALE_SECONDS = 65;
    private static final Set<String> ORDER_STATUSES = Set.of("SIMULATED", "SUBMITTING", "UNKNOWN",
            "NEEDS_RECONCILIATION", "NOTTRADED", "PARTTRADED", "ALLTRADED", "CANCELLED", "REJECTED", "TIMEOUT");

    private record Blocker(String code, String severity, String message, String scope) { }
    private record Signal(String fingerprint, String code, String severity, String message, String scope) { }

    private final QuantLiveService live;
    private final QuantEmergencyService emergency;
    private final QuantIncomeService income;
    private final QuantLiveRepository repository;
    private final ObjectMapper mapper;
    private final OkxTradingEnvironment environment;
    private final Clock clock;
    private final QuantRiskEvaluator evaluator;

    QuantSafetyService(QuantLiveService live, QuantEmergencyService emergency, QuantIncomeService income,
            QuantLiveRepository repository, ObjectMapper mapper, OkxTradingEnvironment environment, Clock clock) {
        this.live = live;
        this.emergency = emergency;
        this.income = income;
        this.repository = repository;
        this.mapper = mapper;
        this.environment = environment;
        this.clock = clock;
        this.evaluator = new QuantRiskEvaluator(mapper, environment, repository);
    }

    public ObjectNode risk(String rawAccount) {
        String account = account(rawAccount);
        Instant now = clock.instant();
        QuantLiveModels.State state;
        RuntimeException stateFailure = null;
        try {
            state = live.state(account);
        } catch (RuntimeException failure) {
            state = null;
            stateFailure = failure;
        }
        QuantLiveRepository.ProtectionState protection = repository.protection(account);
        if (protection == null) protection = QuantLiveRepository.ProtectionState.inactive(now);
        QuantRiskEvaluator.Result assessment = evaluator.evaluate(account, now, state, protection, null);
        ObjectNode response = assessment.body();
        response.set("protection", protectionNode(account, protection, now));
        response.set("alerts", unresolvedAlertNodes(account));
        return response;
    }

    public ObjectNode evaluateAlerts(String rawAccount) {
        String account = account(rawAccount);
        Instant now = clock.instant();
        QuantLiveModels.State state;
        try {
            state = live.state(account);
        } catch (RuntimeException failure) {
            state = null;
        }
        QuantLiveRepository.ProtectionState protection = repository.protection(account);
        QuantRiskEvaluator.Result assessment = evaluator.evaluate(account, now, state, protection, null);
        List<Blocker> blockers = assessment.blockers().stream()
                .map(item -> new Blocker(item.code(), item.severity(), item.message(), item.scope())).toList();
        ObjectNode result = mapper.createObjectNode().put("environment", environment.name())
                .put("accountId", account).put("at", now.toEpochMilli())
                .put("status", assessment.body().path("status").asText())
                .put("newRiskAllowed", assessment.allowed());
        result.set("alerts", syncAlerts(account, blockers, now,
                readableSources(state, now, assessment.body())));
        return result;
    }

    public int evaluateConfiguredAccounts() {
        int evaluated = 0;
        for (String account : repository.configuredAccounts()) {
            try {
                evaluateAlerts(account);
                evaluated++;
            } catch (RuntimeException failure) {
                LOGGER.warn("Alert evaluation failed for account {}", account, failure);
            }
        }
        return evaluated;
    }

    public void requireNewRisk(String rawAccount, JsonNode snapshot, QuantRiskProposal proposal) {
        String account = account(rawAccount);
        Instant now = clock.instant();
        QuantLiveModels.State state = live.riskState(account, snapshot, now);
        QuantRiskEvaluator.Result assessment = evaluator.evaluate(account, now, state,
                repository.protection(account), proposal);
        if (!assessment.allowed()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "新增风险已阻断：" + assessment.reason());
        }
    }

    OkxTradingEnvironment environment() {
        return environment;
    }

    private ObjectNode legacyRisk(String rawAccount) {
        String account = account(rawAccount);
        Instant now = clock.instant();
        QuantLiveModels.State state;
        RuntimeException stateFailure = null;
        try {
            state = live.state(account);
        } catch (RuntimeException failure) {
            state = null;
            stateFailure = failure;
        }
        QuantLiveRepository.ProtectionState protection = repository.protection(account);
        List<Blocker> blockers = new ArrayList<>();
        ObjectNode response = mapper.createObjectNode().put("environment", environment.name())
                .put("accountId", account).put("at", now.toEpochMilli());
        if (state == null) {
            blockers.add(new Blocker("RISK_SNAPSHOT_UNAVAILABLE", "CRITICAL",
                    "账户状态暂不可读，新增风险已阻止。", "ACCOUNT"));
            if (protection.active()) {
                blockers.add(new Blocker("PROTECTION_ACTIVE", "CRITICAL",
                        "紧急风险保护已启用：" + protection.reason() + "。", "ACCOUNT"));
            }
            response.put("status", "UNKNOWN").put("newRiskAllowed", false);
            response.set("protection", protectionNode(account, protection, now));
            response.putObject("account").putNull("equity").putNull("available").putNull("frozen")
                    .putNull("unrealizedPnl").putNull("occupiedUsdt").putNull("availableBufferRatio");
            response.putObject("exposure").putNull("positionGrossUsdt").putNull("pendingOpeningUsdt")
                    .putNull("pendingReduceOnlyUsdt").putNull("grossRiskUsdt").putNull("netUsdt").put("unknown", true);
            response.putObject("budget").put("limitUsdt", environment == OkxTradingEnvironment.DEMO ? DEMO_BUDGET : null)
                    .putNull("remainingUsdt").putNull("usageRatio")
                    .put("minimumAvailableBufferUsdt", environment == OkxTradingEnvironment.DEMO ? DEMO_MINIMUM_BUFFER : BigDecimal.ZERO);
            response.set("freshness", freshness(state, now, blockers));
            response.putObject("reconciliation").put("matchedSessions", 0).putArray("mismatched");
            response.set("blockers", blockers(blockers));
            response.set("alerts", syncAlerts(account, blockers, now, Map.of("PROTECTION", true)));
            return response;
        }

        JsonNode snapshot = state.exchange();
        JsonNode connection = state.connection();
        boolean snapshotIncomplete = !connection.path("connected").asBoolean(false)
                || !snapshot.path("positions").isArray() || !snapshot.path("orders").isArray();
        if (snapshotIncomplete
                || (environment == OkxTradingEnvironment.DEMO && connection.has("environment")
                    && !"DEMO".equals(connection.path("environment").asText()))
                || (environment == OkxTradingEnvironment.REAL
                    && !"REAL".equals(connection.path("environment").asText()))) {
            blockers.add(new Blocker("ACCOUNT_DISCONNECTED", "CRITICAL",
                    connection.path("message").asText("OKX账户尚未连接，不能读取持仓与敞口。"), "ACCOUNT"));
        }

        BigDecimal equity = decimal(snapshot.path("account").path("equity"));
        BigDecimal available = decimal(snapshot.path("account").path("available"));
        BigDecimal frozen = decimal(snapshot.path("account").path("frozen"));
        BigDecimal unrealized = decimal(snapshot.path("account").path("unrealizedPnl"));
        if (equity == null || available == null || equity.signum() <= 0 || available.signum() < 0) {
            blockers.add(new Blocker("ACCOUNT_VALUATION_UNAVAILABLE", "ERROR",
                    "账户权益或可用资金缺失，无法复算风险预算。", "ACCOUNT"));
        }
        BigDecimal occupied = equity == null || available == null ? null
                : equity.subtract(available).max(BigDecimal.ZERO);
        BigDecimal availableRatio = equity == null || available == null || equity.signum() <= 0 ? null
                : available.divide(equity, 8, RoundingMode.HALF_UP);

        Map<String, JsonNode> instruments = new LinkedHashMap<>();
        for (JsonNode instrument : state.instruments()) instruments.put(instrument.path("instId").asText(), instrument);
        BigDecimal positionGross = BigDecimal.ZERO, pendingOpening = BigDecimal.ZERO, pendingReduce = BigDecimal.ZERO;
        BigDecimal signedPositions = BigDecimal.ZERO, signedOrders = BigDecimal.ZERO;
        boolean exposureUnknown = snapshotIncomplete;
        Map<String, BigDecimal> actualBySymbol = new LinkedHashMap<>();
        for (JsonNode position : snapshot.path("positions")) {
            String symbol = position.path("instId").asText();
            BigDecimal volume = decimal(position.path("volume"));
            if (volume == null) {
                exposureUnknown = true;
                blockers.add(new Blocker("POSITION_VOLUME_UNKNOWN", "ERROR", "持仓数量缺失。", symbol));
                continue;
            }
            if (volume.signum() == 0) continue;
            actualBySymbol.merge(symbol, volume, BigDecimal::add);
            BigDecimal price = decimal(position.path("lastPrice"));
            BigDecimal multiplier = multiplier(instruments.get(symbol));
            if (price == null || price.signum() <= 0 || multiplier == null || multiplier.signum() <= 0) {
                exposureUnknown = true;
                blockers.add(new Blocker("POSITION_VALUATION_UNAVAILABLE", "ERROR",
                        "持仓价格或合约乘数缺失，无法计算名义敞口。", symbol));
                continue;
            }
            BigDecimal notional = volume.multiply(price).multiply(multiplier);
            signedPositions = signedPositions.add(notional);
            positionGross = positionGross.add(notional.abs());
        }

        Set<String> ownedClients = new HashSet<>();
        for (QuantLiveRepository.AccountOwned owned : repository.accountOwned(account)) {
            ownedClients.add(owned.clientOrderId());
        }
        Map<String, JsonNode> openOrders = new LinkedHashMap<>();
        for (JsonNode order : snapshot.path("orders")) if (open(order) || needsReconciliation(order)) {
            String key = needsReconciliation(order) ? "reconcile:" + order.path("orderId").asText("")
                    : order.path("orderId").asText("");
            if (key.isBlank()) key = order.path("clientOrderId").asText("");
            openOrders.putIfAbsent(key, order);
        }
        for (QuantLiveModels.SessionData session : state.sessions()) {
            for (JsonNode order : session.orders()) if (open(order) || needsReconciliation(order)) {
                String key = needsReconciliation(order) ? "reconcile:" + order.path("orderId").asText("")
                        : order.path("orderId").asText("");
                if (key.isBlank()) key = order.path("clientOrderId").asText("");
                openOrders.putIfAbsent(key, order);
            }
        }
        for (JsonNode order : openOrders.values()) {
            String symbol = order.path("instId").asText();
            boolean reduceOnly = order.path("reduceOnly").asBoolean()
                    || "CLOSE".equals(order.path("offset").asText());
            if (!ownedClients.contains(order.path("clientOrderId").asText())) {
                blockers.add(new Blocker("EXTERNAL_ORDER", "ERROR",
                        "存在人工或无归属挂单，新增风险暂停。", symbol));
            }
            BigDecimal volume = decimal(order.path("volume"));
            BigDecimal traded = decimal(order.path("traded"));
            BigDecimal remaining = volume == null ? null : volume.subtract(traded == null ? BigDecimal.ZERO : traded);
            BigDecimal price = decimal(order.path("price"));
            if (price == null || price.signum() <= 0) price = decimal(order.path("averageFillPrice"));
            BigDecimal multiplier = multiplier(instruments.get(symbol));
            if (remaining == null || remaining.signum() <= 0 || price == null || price.signum() <= 0
                    || multiplier == null || multiplier.signum() <= 0) {
                exposureUnknown = true;
                blockers.add(new Blocker("ORDER_VALUATION_UNAVAILABLE", "ERROR",
                        "挂单剩余数量、价格或合约乘数缺失，无法计算占用。", symbol));
                continue;
            }
            BigDecimal notional = remaining.multiply(price).multiply(multiplier);
            boolean longSide = "LONG".equals(order.path("direction").asText());
            signedOrders = signedOrders.add(longSide ? notional : notional.negate());
            if (reduceOnly) pendingReduce = pendingReduce.add(notional.abs());
            else pendingOpening = pendingOpening.add(notional.abs());
        }

        Map<String, BigDecimal> managedBySymbol = new LinkedHashMap<>();
        Set<String> sessionSymbols = new HashSet<>();
        int matched = 0;
        ArrayNode mismatched = mapper.createArrayNode();
        for (QuantLiveModels.SessionData session : state.sessions()) {
            sessionSymbols.add(session.instId());
            QuantLiveModels.ReconciliationData check = session.reconciliation();
            String status = check == null ? "UNAVAILABLE" : check.status();
            BigDecimal managed = check == null ? null : check.sessionManagedNetContracts();
            if (managed != null) managedBySymbol.merge(session.instId(), managed, BigDecimal::add);
            if ("MATCHED".equals(status)) {
                matched++;
                continue;
            }
            mismatched.addObject().put("sessionId", session.sessionId()).put("instId", session.instId())
                    .put("status", status).put("differenceContracts", check == null ? null : check.differenceContracts())
                    .put("message", check == null ? "等待仓位核对。" : check.message());
            blockers.add(new Blocker("UNAVAILABLE".equals(status) ? "RECONCILIATION_UNAVAILABLE"
                    : "RECONCILIATION_MISMATCH", "ERROR",
                    check == null ? "策略仓位尚未核对。" : check.message(), session.instId()));
        }
        for (Map.Entry<String, BigDecimal> actual : actualBySymbol.entrySet()) {
            if (!sessionSymbols.contains(actual.getKey())) {
                blockers.add(new Blocker("EXTERNAL_POSITION", "ERROR",
                        "存在不属于任何策略实例的手动仓位，新增风险暂停。", actual.getKey()));
            } else if (managedBySymbol.containsKey(actual.getKey())
                    && actual.getValue().compareTo(managedBySymbol.get(actual.getKey())) != 0) {
                blockers.add(new Blocker("EXTERNAL_POSITION", "ERROR",
                        "交易所仓位与策略账本不一致，新品险暂停。", actual.getKey()));
            }
        }

        BigDecimal grossRisk = exposureUnknown ? null : positionGross.add(pendingOpening);
        BigDecimal net = exposureUnknown ? null : signedPositions.add(signedOrders);
        BigDecimal budgetLimit = environment == OkxTradingEnvironment.DEMO ? DEMO_BUDGET : null;
        BigDecimal minimumBuffer = environment == OkxTradingEnvironment.DEMO ? DEMO_MINIMUM_BUFFER : BigDecimal.ZERO;
        BigDecimal remainingBudget = budgetLimit == null || grossRisk == null ? null
                : budgetLimit.subtract(grossRisk).max(BigDecimal.ZERO);
        BigDecimal usageRatio = budgetLimit == null || grossRisk == null ? null
                : grossRisk.divide(budgetLimit, 8, RoundingMode.HALF_UP);
        if (environment == OkxTradingEnvironment.DEMO && grossRisk != null && grossRisk.compareTo(DEMO_BUDGET) > 0) {
            blockers.add(new Blocker("EXPOSURE_LIMIT_EXCEEDED", "ERROR",
                    "模拟研究名义敞口超过 200 USDT 预算上限。", "ACCOUNT"));
        }
        if (available != null && environment == OkxTradingEnvironment.DEMO
                && (available.compareTo(minimumBuffer) < 0
                    || availableRatio != null && availableRatio.compareTo(DEMO_MINIMUM_BUFFER_RATIO) < 0)) {
            blockers.add(new Blocker("AVAILABLE_BUFFER_BELOW_MINIMUM", "ERROR",
                    "可用资金低于 60 USDT 或权益的 30% 最低缓冲。", "ACCOUNT"));
        }
        if (protection.active()) {
            blockers.add(new Blocker("PROTECTION_ACTIVE", "CRITICAL",
                    "紧急风险保护已启用：" + protection.reason() + "。", "ACCOUNT"));
        }

        ObjectNode freshness = freshness(state, now, blockers);
        boolean unknown = exposureUnknown || blockers.stream().anyMatch(item -> item.code().contains("UNAVAILABLE")
                || item.code().contains("UNKNOWN"));
        boolean allowed = blockers.isEmpty();
        response.put("status", allowed ? "READY" : unknown ? "UNKNOWN" : "BLOCKED")
                .put("newRiskAllowed", allowed).set("protection", protectionNode(account, protection, now));
        response.set("account", mapper.createObjectNode().put("equity", equity).put("available", available)
                .put("frozen", frozen).put("unrealizedPnl", unrealized).put("occupiedUsdt", occupied)
                .put("availableBufferRatio", availableRatio));
        response.set("exposure", mapper.createObjectNode().put("positionGrossUsdt", exposureUnknown ? null : positionGross)
                .put("pendingOpeningUsdt", exposureUnknown ? null : pendingOpening)
                .put("pendingReduceOnlyUsdt", exposureUnknown ? null : pendingReduce)
                .put("grossRiskUsdt", grossRisk).put("netUsdt", net).put("unknown", exposureUnknown));
        response.set("budget", mapper.createObjectNode().put("limitUsdt", budgetLimit)
                .put("remainingUsdt", remainingBudget).put("usageRatio", usageRatio)
                .put("minimumAvailableBufferUsdt", minimumBuffer));
        response.set("freshness", freshness);
        response.set("reconciliation", mapper.createObjectNode().put("matchedSessions", matched)
                .set("mismatched", mismatched));
        response.set("blockers", blockers(blockers));
        response.set("alerts", syncAlerts(account, blockers, now, readableSources(state, now, response)));
        return response;
    }

    public ObjectNode alerts(String rawAccount, String status, String severity, int limit) {
        String account = account(rawAccount);
        String normalizedStatus = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
        if (normalizedStatus != null && !Set.of("ACTIVE", "ACKNOWLEDGED", "RESOLVED").contains(normalizedStatus)) {
            throw bad("告警状态无效。");
        }
        List<String> severities = alertSeverities(severity);
        if (limit < 1 || limit > 200) throw bad("告警数量应为 1 至 200。");
        List<QuantLiveRepository.AlertRecord> rows = repository.alerts(account, normalizedStatus, severities, limit);
        long total = repository.countAlerts(account, normalizedStatus, severities);
        ObjectNode result = mapper.createObjectNode().put("environment", environment.name())
                .put("accountId", account).put("at", clock.millis())
                .put("total", total).put("limit", limit).put("truncated", total > rows.size());
        ArrayNode items = result.putArray("items");
        rows.forEach(item -> items.add(alertNode(item)));
        return result;
    }

    private static List<String> alertSeverities(String severity) {
        String value = severity == null ? "" : severity.trim().toUpperCase(Locale.ROOT);
        return switch (value) {
            case "" -> List.of();
            case "CRITICAL" -> List.of("CRITICAL");
            case "ERROR", "WARNING", "IMPORTANT" -> List.of("ERROR", "WARNING", "IMPORTANT");
            case "INFO" -> List.of("INFO");
            default -> throw bad("告警级别无效。");
        };
    }

    public ObjectNode acknowledge(String rawAccount, long id, String actor) {
        String account = account(rawAccount);
        if (id <= 0) throw bad("告警编号无效。");
        QuantLiveRepository.AlertRecord current = repository.alert(account, id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "告警不存在。"));
        if ("ACTIVE".equals(current.status())) {
            repository.acknowledgeAlert(account, id, actor, clock.instant());
            current = repository.alert(account, id).orElseThrow();
        }
        return alertNode(current);
    }

    public ObjectNode orders(String rawAccount, String rawInstId, String rawStatus, int limit) {
        String account = account(rawAccount);
        if (limit < 1 || limit > 200) throw bad("订单数量应为 1 至 200。");
        String instFilter = rawInstId == null || rawInstId.isBlank() ? null
                : rawInstId.trim().toUpperCase(Locale.ROOT);
        if (instFilter != null && !QuantInstruments.swap(instFilter)) throw bad("订单合约标识无效。");
        String statusFilter = rawStatus == null || rawStatus.isBlank() ? null
                : rawStatus.trim().toUpperCase(Locale.ROOT);
        if (statusFilter != null && !ORDER_STATUSES.contains(statusFilter)) throw bad("订单状态无效。");
        QuantLiveModels.State state = live.state(account);
        Map<String, List<QuantLiveRepository.OrderEvent>> events = new LinkedHashMap<>();
        for (QuantLiveRepository.OrderEvent event : repository.orderEvents(account)) {
            events.computeIfAbsent(event.clientOrderId(), ignored -> new ArrayList<>()).add(event);
        }
        Set<String> seenExchangeOrders = new HashSet<>();
        Map<String, ObjectNode> rows = new LinkedHashMap<>();
        for (QuantLiveModels.SessionData session : state.sessions()) {
            for (JsonNode order : session.orders()) {
                String exchangeIdentity = exchangeIdentity(order);
                if (!exchangeIdentity.isBlank()) seenExchangeOrders.add(exchangeIdentity);
                String client = order.path("clientOrderId").asText("");
                String key = client.isBlank() ? "exchange:" + order.path("orderId").asText() : client;
                ObjectNode item = orderNode(order, session.sessionId(), "STRATEGY");
                item.set("events", eventNodes(events.get(client)));
                rows.put(key, item);
            }
        }
        Set<String> owned = new HashSet<>();
        for (QuantLiveRepository.AccountOwned link : repository.accountOwned(account)) {
            owned.add(link.clientOrderId());
            if (!rows.containsKey(link.clientOrderId())) {
                JsonNode order = link.order();
                if (order != null) {
                    String exchangeIdentity = exchangeIdentity(order);
                    if (!exchangeIdentity.isBlank()) seenExchangeOrders.add(exchangeIdentity);
                }
                JsonNode intent = link.intent();
                ObjectNode item;
                if (order != null) {
                    item = orderNode(order, link.sessionId(), "STRATEGY");
                } else {
                    JsonNode basis = intent == null ? mapper.createObjectNode() : intent;
                    Instant timeout = link.lastAttemptAt() == null ? null : link.lastAttemptAt().plusSeconds(10);
                    boolean timedOut = timeout != null && !clock.instant().isBefore(timeout);
                    item = mapper.createObjectNode().put("sessionId", link.sessionId()).put("ownership", "STRATEGY")
                            .put("instId", link.instId()).put("clientOrderId", link.clientOrderId())
                            .putNull("exchangeOrderId").put("direction", basis.path("direction").asText("UNKNOWN"))
                            .put("type", basis.path("type").asText(null))
                            .put("status", timedOut ? "TIMEOUT" : "UNKNOWN")
                            .put("reduceOnly", basis.path("exchangeReduceOnly").asBoolean()
                                    || basis.path("reduceOnly").asBoolean() || "CLOSE".equals(basis.path("offset").asText()))
                            .put("offset", basis.path("offset").asText(null))
                            .put("price", decimal(basis.path("price"))).putNull("averageFillPrice")
                            .put("volume", decimal(basis.path("volume"))).put("traded", BigDecimal.ZERO)
                            .put("createdAt", link.lastAttemptAt() == null ? null : link.lastAttemptAt().toString())
                            .put("updatedAt", link.lastAttemptAt() == null ? null : link.lastAttemptAt().toString())
                            .putNull("rejectReason").put("timeoutAt", timedOut ? timeout.toEpochMilli() : null)
                            .put("reconcileState", "PENDING_RECONCILIATION");
                    BigDecimal volume = decimal(basis.path("volume"));
                    item.put("remaining", volume);
                }
                item.set("events", eventNodes(events.get(link.clientOrderId())));
                rows.put(link.clientOrderId(), item);
            }
        }
        for (JsonNode order : state.exchange().path("orders")) {
            String client = order.path("clientOrderId").asText("");
            String identity = exchangeIdentity(order);
            if (!identity.isBlank() && seenExchangeOrders.contains(identity)) continue;
            String key = !identity.isBlank() ? "exchange:" + identity
                    : client.isBlank() ? "exchange-client:" + order.path("positionId").asText()
                    : "exchange-client:" + client;
            if (!owned.contains(client) || !identity.isBlank()) {
                rows.putIfAbsent(key, orderNode(order, null, "MANUAL"));
            }
        }
        if (statusFilter == null || Set.of("REJECTED", "TIMEOUT").contains(statusFilter)) {
            for (QuantLiveRepository.OrderEvent event : repository.orderEvents(account)) {
                if (rows.containsKey(event.clientOrderId())) continue;
                if (!Set.of("REJECTED", "TIMEOUT").contains(event.status())) continue;
                rows.put(event.clientOrderId(), eventOrderNode(event, events.get(event.clientOrderId())));
            }
        }
        List<ObjectNode> matched = rows.values().stream()
                .filter(item -> instFilter == null || instFilter.equals(item.path("instId").asText()))
                .filter(item -> statusFilter == null || statusFilter.equals(item.path("status").asText()))
                .sorted(Comparator.comparingLong((ObjectNode item) ->
                        epochMillis(item.path("updatedAt"))).reversed())
                .toList();
        boolean filteredTruncated = matched.size() > limit;
        List<ObjectNode> page = matched.stream().limit(limit).toList();
        ObjectNode result = mapper.createObjectNode().put("environment", environment.name())
                .put("accountId", account).put("at", clock.millis())
                .put("matchedCount", matched.size()).put("returnedCount", page.size())
                .put("filteredTruncated", filteredTruncated)
                .put("possiblyTruncated", filteredTruncated
                        || state.exchange().path("possiblyTruncated").asBoolean(false))
                .put("pendingLimitReached", state.exchange().path("pendingLimitReached").asBoolean(false))
                .put("historyLimitReached", state.exchange().path("historyLimitReached").asBoolean(false));
        ArrayNode items = result.putArray("items");
        page.forEach(items::add);
        return result;
    }

    public ObjectNode evidence(String rawAccount, String rawSession) {
        String account = account(rawAccount);
        String sessionId = uuid(rawSession, "sessionId");
        QuantLiveModels.State state = live.state(account);
        QuantLiveModels.SessionData session = state.sessions().stream()
                .filter(item -> item.sessionId().equals(sessionId)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "当前账户没有此策略实例。"));
        List<QuantLiveRepository.AccountOwned> links = repository.accountOwned(account).stream()
                .filter(item -> item.sessionId().equals(sessionId)).toList();
        List<QuantLiveRepository.OrderEvent> allOrderEvents = repository.orderEvents(account);
        Map<String, List<QuantLiveRepository.OrderEvent>> orderEvents = new LinkedHashMap<>();
        Map<String, QuantLiveRepository.OrderEvent> sessionLatestEvents = new LinkedHashMap<>();
        for (QuantLiveRepository.OrderEvent event : allOrderEvents) {
            orderEvents.computeIfAbsent(event.clientOrderId(), ignored -> new ArrayList<>()).add(event);
            if (sessionId.equals(event.sessionId())) sessionLatestEvents.put(event.clientOrderId(), event);
        }
        Set<String> evidencedClients = new LinkedHashSet<>();
        links.forEach(item -> {
            evidencedClients.add(item.clientOrderId());
        });

        Set<String> missingKeys = new LinkedHashSet<>();
        ArrayNode missing = mapper.createArrayNode();
        ArrayNode identityMismatches = mapper.createArrayNode();
        String expectedEnvironment = environment.name();
        String connectionEnvironment = state.connection().path("environment").asText("");
        if (!expectedEnvironment.equals(connectionEnvironment)) {
            identityMismatch(identityMismatches, missingKeys, missing, "ENVIRONMENT_MISMATCH",
                    "connection=" + connectionEnvironment);
        }
        ArrayNode orders = mapper.createArrayNode();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode order : session.orders()) {
            if (!orderBelongsToSession(order, sessionId, session.instId())) {
                identityMismatch(identityMismatches, missingKeys, missing, "ORDER_IDENTITY_MISMATCH",
                        "order=" + orderIdentity(order));
                continue;
            }
            String key = orderKey(order.path("clientOrderId").asText(""), order.path("orderId").asText(""));
            if (!seen.add(key)) continue;
            evidencedClients.add(order.path("clientOrderId").asText());
            ObjectNode item = orderNode(order, sessionId, "STRATEGY");
            item.set("events", eventNodes(orderEvents.get(order.path("clientOrderId").asText())));
            orders.add(item);
        }
        for (QuantLiveRepository.AccountOwned link : links) if (link.order() != null) {
            if (!orderBelongsToSession(link.order(), sessionId, session.instId())
                    || !session.instId().equals(link.instId())) {
                identityMismatch(identityMismatches, missingKeys, missing, "ORDER_IDENTITY_MISMATCH",
                        "link=" + link.clientOrderId());
                continue;
            }
            String key = orderKey(link.clientOrderId(), link.order().path("orderId").asText(""));
            if (!seen.add(key)) continue;
            ObjectNode item = orderNode(link.order(), sessionId, "STRATEGY");
            item.set("events", eventNodes(orderEvents.get(link.clientOrderId())));
            orders.add(item);
        }
        for (QuantLiveRepository.AccountOwned link : links) if (link.order() == null) {
            String key = orderKey(link.clientOrderId(), "");
            if (!seen.add(key)) continue;
            Instant timeout = link.lastAttemptAt() == null ? null : link.lastAttemptAt().plusSeconds(10);
            boolean timedOut = timeout != null && !clock.instant().isBefore(timeout);
            JsonNode basis = link.intent() == null ? mapper.createObjectNode() : link.intent();
            ObjectNode unresolved = mapper.createObjectNode().put("sessionId", sessionId)
                    .put("ownership", "STRATEGY").put("instId", link.instId())
                    .put("clientOrderId", link.clientOrderId()).putNull("exchangeOrderId")
                    .put("direction", basis.path("direction").asText("UNKNOWN"))
                    .put("type", basis.path("type").asText(null))
                    .put("status", timedOut ? "TIMEOUT" : "UNKNOWN")
                    .put("reduceOnly", basis.path("reduceOnly").asBoolean()
                            || basis.path("exchangeReduceOnly").asBoolean()
                            || "CLOSE".equals(basis.path("offset").asText()))
                    .put("offset", basis.path("offset").asText(null))
                    .put("price", decimal(basis.path("price"))).putNull("averageFillPrice")
                    .put("volume", decimal(basis.path("volume"))).put("traded", BigDecimal.ZERO)
                    .putNull("remaining").put("createdAt", link.lastAttemptAt() == null ? null
                            : link.lastAttemptAt().toString())
                    .put("updatedAt", link.lastAttemptAt() == null ? null : link.lastAttemptAt().toString())
                    .putNull("rejectReason").put("timeoutAt", timedOut ? timeout.toEpochMilli() : null)
                    .put("reconcileState", "PENDING_RECONCILIATION");
            unresolved.set("events", eventNodes(orderEvents.get(link.clientOrderId())));
            orders.add(unresolved);
        }
        for (QuantLiveRepository.OrderEvent event : sessionLatestEvents.values()) {
            if (evidencedClients.contains(event.clientOrderId())) continue;
            if (!Set.of("REJECTED", "TIMEOUT").contains(event.status())) continue;
            if (event.instId() != null && !event.instId().isBlank()
                    && !session.instId().equals(event.instId())) {
                identityMismatch(identityMismatches, missingKeys, missing, "ORDER_IDENTITY_MISMATCH",
                        "event=" + event.clientOrderId());
                continue;
            }
            orders.add(eventOrderNode(event, orderEvents.get(event.clientOrderId())));
            evidencedClients.add(event.clientOrderId());
        }
        ArrayNode exitOrders = mapper.createArrayNode();
        for (JsonNode order : orders) if (order.path("reduceOnly").asBoolean()
                || "CLOSE".equals(order.path("offset").asText())) exitOrders.add(order.deepCopy());

        if (!state.connection().path("connected").asBoolean(false)) addOnce(missingKeys, missing, "ACCOUNT_SNAPSHOT_MISSING");
        if (!state.exchange().path("positions").isArray()) addOnce(missingKeys, missing, "POSITION_SNAPSHOT_MISSING");
        if (!state.exchange().path("trades").isArray()) addOnce(missingKeys, missing, "TRADE_SNAPSHOT_MISSING");
        if (!state.exchange().path("orders").isArray()) addOnce(missingKeys, missing, "ORDER_SNAPSHOT_MISSING");
        if (orders.isEmpty()) addOnce(missingKeys, missing, "NO_ORDER_EVIDENCE");
        if (orders != null && java.util.stream.StreamSupport.stream(orders.spliterator(), false)
                .anyMatch(order -> needsReconciliation(order)))
            addOnce(missingKeys, missing, "ORDER_RECONCILIATION_REQUIRED");

        ArrayNode trades = mapper.createArrayNode();
        Map<String, JsonNode> tradesById = new LinkedHashMap<>();
        for (JsonNode trade : state.exchange().path("trades")) {
            JsonNode owner = matchingOrder(trade, orders);
            if (owner == null) continue;
            if (!session.instId().equals(trade.path("instId").asText(""))) {
                identityMismatch(identityMismatches, missingKeys, missing, "TRADE_IDENTITY_MISMATCH",
                        "trade=" + trade.path("tradeId").asText("") + ",instId=" + trade.path("instId").asText(""));
                continue;
            }
            String gatewayName = trade.path("gatewayName").asText("");
            if (!gatewayName.isBlank() && !environment.gatewayName().equals(gatewayName)) {
                identityMismatch(identityMismatches, missingKeys, missing, "ENVIRONMENT_MISMATCH",
                        "tradeGateway=" + gatewayName);
            }
            String tradeId = trade.path("tradeId").asText("");
            if (tradeId.isBlank()) {
                trades.add(trade.deepCopy());
                addOnce(missingKeys, missing, "TRADE_ID_MISSING");
                continue;
            }
            JsonNode previous = tradesById.putIfAbsent(tradeId, trade);
            if (previous != null) {
                if (!previous.equals(trade)) {
                    identityMismatch(identityMismatches, missingKeys, missing, "TRADE_ID_CONFLICT",
                            "tradeId=" + tradeId);
                }
                continue;
            }
            trades.add(trade.deepCopy());
        }

        boolean openingFilled = false;
        boolean exitFilled = false;
        boolean pendingOrder = false;
        BigDecimal openingFilledVolume = BigDecimal.ZERO;
        BigDecimal exitFilledVolume = BigDecimal.ZERO;
        ArrayNode exitTradeIds = mapper.createArrayNode();
        for (JsonNode orderNode : orders) {
            ObjectNode order = (ObjectNode) orderNode;
            String tradeIds = "tradeIds";
            order.putArray(tradeIds);
            BigDecimal matchedVolume = BigDecimal.ZERO;
            boolean fillUnknown = false;
            for (JsonNode trade : trades) {
                if (!tradeMatchesOrder(trade, order)) continue;
                String tradeId = trade.path("tradeId").asText("");
                if (!tradeId.isBlank()) ((ArrayNode) order.path(tradeIds)).add(tradeId);
                BigDecimal volume = decimal(trade.path("volume"));
                if (volume == null) fillUnknown = true;
                else matchedVolume = matchedVolume.add(volume);
            }
            order.put("matchedTradeVolume", fillUnknown ? null : matchedVolume);
            String status = order.path("status").asText();
            boolean rejected = "REJECTED".equals(status);
            boolean reduceOnly = order.path("reduceOnly").asBoolean();
            boolean statusFilled = Set.of("PARTTRADED", "ALLTRADED").contains(status);
            BigDecimal traded = decimal(order.path("traded"));
            BigDecimal volume = decimal(order.path("volume"));
            boolean hasFill = statusFilled || traded != null && traded.signum() > 0 || matchedVolume.signum() > 0;
            boolean fillMatched = !fillUnknown && traded != null && matchedVolume.compareTo(traded) == 0;
            order.put("tradeEvidenceComplete", rejected ? !hasFill : !hasFill || fillMatched);
            if (!rejected && (order.path("exchangeOrderId").isNull()
                    || order.path("exchangeOrderId").asText("").isBlank())) {
                addOnce(missingKeys, missing, "EXCHANGE_ORDER_MISSING");
            }
            if (Set.of("TIMEOUT", "UNKNOWN", "SUBMITTING").contains(status)) {
                addOnce(missingKeys, missing, "ORDER_EVIDENCE_INCOMPLETE");
                pendingOrder = true;
            }
            if (Set.of("NOTTRADED", "PARTTRADED").contains(status)) pendingOrder = true;
            if (rejected) {
                if (hasFill) addOnce(missingKeys, missing, "REJECTED_ORDER_FILL_CONFLICT");
                continue;
            }
            if (hasFill) {
                if (matchedVolume.signum() <= 0 && order.path("tradeIds").isEmpty()) {
                    addOnce(missingKeys, missing, "TRADE_EVIDENCE_MISSING");
                } else if (!fillMatched) {
                    addOnce(missingKeys, missing, "TRADE_EVIDENCE_INCOMPLETE");
                }
                if ("ALLTRADED".equals(status) && traded != null && volume != null
                        && traded.compareTo(volume) != 0) {
                    addOnce(missingKeys, missing, "ORDER_STATUS_QUANTITY_CONFLICT");
                }
                if (!reduceOnly && matchedVolume.signum() > 0) {
                    openingFilled = true;
                    openingFilledVolume = openingFilledVolume.add(matchedVolume);
                }
                if (reduceOnly && matchedVolume.signum() > 0) {
                    exitFilled = true;
                    exitFilledVolume = exitFilledVolume.add(matchedVolume);
                    for (JsonNode tradeId : order.path("tradeIds")) exitTradeIds.add(tradeId.asText());
                }
            } else if (matchedVolume.signum() > 0) {
                addOnce(missingKeys, missing, "ORDER_TRADE_CONFLICT");
            }
        }

        ArrayNode positions = mapper.createArrayNode();
        BigDecimal exchangeNetContracts = BigDecimal.ZERO;
        boolean exchangePositionUnknown = false;
        for (JsonNode position : state.exchange().path("positions")) if (session.instId().equals(position.path("instId").asText())) {
            positions.add(position.deepCopy());
            BigDecimal volume = decimal(position.path("volume"));
            if (volume == null) exchangePositionUnknown = true;
            else exchangeNetContracts = exchangeNetContracts.add(volume);
        }
        QuantLiveModels.ReconciliationData reconciliation = session.reconciliation();
        BigDecimal attributedRemaining = reconciliation == null ? null : reconciliation.sessionManagedNetContracts();
        boolean positionReconciled = reconciliation != null && "MATCHED".equals(reconciliation.status())
                && reconciliation.checkedAt() != null && attributedRemaining != null;
        Boolean exchangeFlat = reconciliation != null && reconciliation.exchangeFlat() != null
                ? reconciliation.exchangeFlat() : exchangePositionUnknown ? null : exchangeNetContracts.signum() == 0;
        if (!positionReconciled) addOnce(missingKeys, missing, "POSITION_RECONCILIATION_INCOMPLETE");

        ArrayNode requestIds = mapper.createArrayNode();
        evidencedClients.stream().filter(item -> item != null && !item.isBlank()).sorted().forEach(requestIds::add);

        JsonNode accountIncome = null, strategyIncome = null, strategyReport = null;
        try { accountIncome = income.income(); } catch (RuntimeException ignored) { }
        try {
            strategyReport = income.strategyIncome();
            if (!expectedEnvironment.equals(strategyReport.path("environment").asText(""))) {
                identityMismatch(identityMismatches, missingKeys, missing, "ENVIRONMENT_MISMATCH",
                        "strategyIncome=" + strategyReport.path("environment").asText(""));
            }
            strategyIncome = findStrategy(strategyReport.path("strategies"), sessionId);
            if (strategyIncome == null) strategyIncome = mapper.createObjectNode().put("reconciled", false);
        } catch (RuntimeException ignored) { }

        if (accountIncome != null) {
            String incomeEnvironment = accountIncome.path("environment").asText("");
            if (!incomeEnvironment.isBlank() && !expectedEnvironment.equals(incomeEnvironment)) {
                identityMismatch(identityMismatches, missingKeys, missing, "ENVIRONMENT_MISMATCH",
                        "accountIncome=" + incomeEnvironment);
            }
            String incomeAccount = accountIncome.path("accountId").asText("");
            if (!incomeAccount.isBlank() && !account.equals(incomeAccount)) {
                identityMismatch(identityMismatches, missingKeys, missing, "ACCOUNT_ID_MISMATCH",
                        "accountIncome=" + incomeAccount);
            }
        }
        if (strategyIncome != null) {
            String strategyInstrument = strategyIncome.path("instId").asText("");
            if (!strategyInstrument.isBlank() && !session.instId().equals(strategyInstrument)) {
                identityMismatch(identityMismatches, missingKeys, missing, "SESSION_IDENTITY_MISMATCH",
                        "strategyInstrument=" + strategyInstrument);
            }
        }

        Set<String> billIds = new LinkedHashSet<>();
        for (JsonNode trade : trades) {
            String billId = trade.path("billId").asText("");
            if (billId.isBlank()) addOnce(missingKeys, missing, "BILL_ID_MISSING");
            else billIds.add(billId);
        }
        if (accountIncome == null || !accountIncome.path("complete").asBoolean(false))
            addOnce(missingKeys, missing, "BILLS_INCOMPLETE");
        if (strategyIncome == null || !strategyIncome.path("reconciled").asBoolean(false))
            addOnce(missingKeys, missing, "STRATEGY_INCOME_UNRECONCILED");
        JsonNode tradeBillCountNode = strategyIncome == null ? null : strategyIncome.path("tradeBillCount");
        if (tradeBillCountNode == null || !tradeBillCountNode.isNumber()
                || tradeBillCountNode.asInt() != trades.size()
                || billIds.size() != trades.size()) {
            addOnce(missingKeys, missing, "STRATEGY_BILL_COUNT_MISMATCH");
        }

        ObjectNode funding = mapper.createObjectNode();
        String fundingStatus = "MISSING";
        if (strategyIncome != null && strategyIncome.path("reconciled").asBoolean(false)
                && strategyIncome.path("fundingPnl").isNumber()
                && strategyIncome.path("fundingBillCount").isNumber()) {
            int fundingBillCount = strategyIncome.path("fundingBillCount").asInt();
            fundingStatus = fundingBillCount == 0 ? "NONE_OCCURRED" : "ATTRIBUTED";
            ArrayNode fundingBillIds = mapper.createArrayNode();
            strategyIncome.path("fundingBillIds").forEach(id -> fundingBillIds.add(id.asText()));
            funding.put("billCount", fundingBillCount).set("billIds", fundingBillIds);
            if (fundingBillCount != fundingBillIds.size()) addOnce(missingKeys, missing, "FUNDING_BILL_ID_MISSING");
            if (fundingBillCount == 0 && strategyIncome.path("fundingPnl").decimalValue().signum() != 0) {
                addOnce(missingKeys, missing, "FUNDING_EVIDENCE_CONFLICT");
            }
            funding.put("pnl", strategyIncome.path("fundingPnl").decimalValue());
        } else {
            funding.putNull("pnl").putNull("billCount").putArray("billIds");
            addOnce(missingKeys, missing, "FUNDING_EVIDENCE_MISSING");
        }
        funding.put("status", fundingStatus);

        ArrayNode closurePending = mapper.createArrayNode();
        Set<String> closurePendingKeys = new LinkedHashSet<>();
        if (orders.isEmpty()) addOnce(closurePendingKeys, closurePending, "NO_ORDER_EVIDENCE");
        if (!openingFilled) addOnce(closurePendingKeys, closurePending, "OPEN_FILL_EVIDENCE_MISSING");
        boolean acceptedExitOrder = false;
        for (JsonNode order : orders) if (order.path("reduceOnly").asBoolean()
                && !"REJECTED".equals(order.path("status").asText())) acceptedExitOrder = true;
        if (!acceptedExitOrder) addOnce(closurePendingKeys, closurePending, "EXIT_ORDER_EVIDENCE_MISSING");
        else if (!exitFilled) addOnce(closurePendingKeys, closurePending, "EXIT_FILL_EVIDENCE_MISSING");
        if (openingFilled && exitFilled && openingFilledVolume.compareTo(exitFilledVolume) != 0) {
            addOnce(closurePendingKeys, closurePending, "CLOSE_QUANTITY_MISMATCH");
        }
        if (pendingOrder) addOnce(closurePendingKeys, closurePending, "ORDER_PENDING");
        if (!positionReconciled) addOnce(closurePendingKeys, closurePending, "ATTRIBUTED_POSITION_UNKNOWN");
        else if (attributedRemaining.signum() != 0) addOnce(closurePendingKeys, closurePending, "ATTRIBUTED_POSITION_REMAINING");
        if (!missing.isEmpty()) addOnce(closurePendingKeys, closurePending, "EVIDENCE_INCOMPLETE");
        boolean quantitiesClosed = openingFilled && exitFilled
                && openingFilledVolume.signum() > 0 && openingFilledVolume.compareTo(exitFilledVolume) == 0;
        boolean cycleComplete = missing.isEmpty() && quantitiesClosed && acceptedExitOrder
                && !pendingOrder && positionReconciled && attributedRemaining.signum() == 0;
        boolean evidenceComplete = missing.isEmpty();

        ObjectNode evidenceIds = mapper.createObjectNode().put("environment", expectedEnvironment)
                .put("accountId", account).put("sessionId", sessionId).set("requestIds", requestIds.deepCopy());
        ArrayNode orderIds = evidenceIds.putArray("orderIds");
        for (JsonNode order : orders) if (!order.path("exchangeOrderId").isNull()
                && !order.path("exchangeOrderId").asText("").isBlank()) orderIds.add(order.path("exchangeOrderId").asText());
        ArrayNode tradeIds = evidenceIds.putArray("tradeIds");
        for (JsonNode trade : trades) if (!trade.path("tradeId").asText("").isBlank()) tradeIds.add(trade.path("tradeId").asText());
        ArrayNode evidenceBillIds = evidenceIds.putArray("billIds");
        billIds.forEach(evidenceBillIds::add);
        ArrayNode exitOrderIds = evidenceIds.putArray("exitOrderIds");
        for (JsonNode order : exitOrders) if (!order.path("exchangeOrderId").isNull()
                && !order.path("exchangeOrderId").asText("").isBlank()) exitOrderIds.add(order.path("exchangeOrderId").asText());
        evidenceIds.set("exitTradeIds", exitTradeIds.deepCopy());
        evidenceIds.set("fundingBillIds", funding.path("billIds").deepCopy());

        ObjectNode positionCheck = mapper.createObjectNode().put("reconciled", positionReconciled)
                .put("status", reconciliation == null ? "UNAVAILABLE" : reconciliation.status())
                .put("attributedRemainingContracts", attributedRemaining)
                .put("exchangeNetContracts", exchangePositionUnknown ? null : exchangeNetContracts)
                .put("exchangeFlat", exchangeFlat)
                .put("canConfirmFlat", reconciliation != null && reconciliation.canConfirmFlat())
                .put("checkedAt", reconciliation == null || reconciliation.checkedAt() == null
                        ? null : reconciliation.checkedAt().toString())
                .put("message", reconciliation == null ? "等待仓位核对。" : reconciliation.message());

        boolean onlyRejectedOrders = !orders.isEmpty();
        for (JsonNode order : orders) if (!"REJECTED".equals(order.path("status").asText())) onlyRejectedOrders = false;
        String closureStatus = cycleComplete ? "COMPLETE"
                : orders.isEmpty() ? "NO_EVIDENCE"
                : onlyRejectedOrders ? "REJECTED" : "PENDING";
        ObjectNode closure = mapper.createObjectNode().put("complete", cycleComplete)
                .put("status", closureStatus)
                .put("openingFilled", openingFilled).put("exitFilled", exitFilled)
                .put("openingFilledVolume", openingFilledVolume).put("exitFilledVolume", exitFilledVolume)
                .put("attributedRemainingContracts", attributedRemaining);
        closure.set("pending", closurePending);
        closure.set("exitTradeIds", exitTradeIds.deepCopy());

        ObjectNode identity = mapper.createObjectNode().put("environment", expectedEnvironment)
                .put("accountId", account).put("sessionId", sessionId).put("instId", session.instId())
                .put("matched", identityMismatches.isEmpty());
        identity.set("mismatches", identityMismatches);

        ObjectNode result = mapper.createObjectNode().put("environment", expectedEnvironment)
                .put("accountId", account).put("at", clock.millis()).put("sessionId", sessionId)
                .put("instId", session.instId()).put("bar", session.bar()).put("status", session.status())
                .put("complete", cycleComplete).put("evidenceComplete", evidenceComplete)
                .put("cycleComplete", cycleComplete).put("role", "EXECUTION_EVIDENCE");
        result.set("requestIds", requestIds);
        result.set("evidenceIds", evidenceIds);
        result.set("identity", identity);
        result.set("orders", orders);
        result.set("trades", trades);
        result.set("positions", positions);
        result.set("positionCheck", positionCheck);
        result.set("exitOrders", exitOrders);
        result.set("closure", closure);
        result.set("funding", funding);
        result.set("accountIncome", accountIncome == null ? mapper.nullNode() : accountIncome.deepCopy());
        result.set("strategyIncome", strategyIncome == null ? mapper.nullNode() : strategyIncome.deepCopy());
        result.set("session", mapper.createObjectNode().put("sessionId", session.sessionId())
                .put("instId", session.instId()).put("bar", session.bar())
                .put("strategyName", session.strategyName()).put("templateId", session.templateId())
                .put("status", session.status()).put("createdAt", session.createdAt().toString())
                .put("updatedAt", session.updatedAt().toString()));
        boolean billsComplete = accountIncome != null && accountIncome.path("complete").asBoolean(false)
                && strategyIncome != null && strategyIncome.path("reconciled").asBoolean(false)
                && !missingKeys.contains("STRATEGY_BILL_COUNT_MISMATCH")
                && !missingKeys.contains("BILL_ID_MISSING");
        result.set("bills", mapper.createObjectNode().put("complete", billsComplete)
                .set("account", accountIncome == null ? mapper.nullNode() : accountIncome.deepCopy()));
        ((ObjectNode) result.path("bills")).set("strategy",
                strategyIncome == null ? mapper.nullNode() : strategyIncome.deepCopy());
        result.set("missing", missing);
        return result;
    }

    private static void addOnce(Set<String> keys, ArrayNode rows, String value) {
        if (keys.add(value)) rows.add(value);
    }

    private void identityMismatch(ArrayNode mismatches, Set<String> missingKeys, ArrayNode missing,
            String code, String detail) {
        mismatches.addObject().put("code", code).put("detail", detail);
        addOnce(missingKeys, missing, code);
    }

    private static boolean orderBelongsToSession(JsonNode order, String sessionId, String instId) {
        if (order.hasNonNull("sessionId") && !sessionId.equals(order.path("sessionId").asText())) return false;
        return order.hasNonNull("instId") && instId.equals(order.path("instId").asText());
    }

    private static String orderIdentity(JsonNode order) {
        return order.path("clientOrderId").asText("") + "/" + order.path("orderId").asText("");
    }

    private static String orderKey(String clientOrderId, String exchangeOrderId) {
        return clientOrderId == null || clientOrderId.isBlank()
                ? "exchange:" + exchangeOrderId
                : "client:" + clientOrderId;
    }

    private static JsonNode matchingOrder(JsonNode trade, ArrayNode orders) {
        for (JsonNode order : orders) if (tradeMatchesOrder(trade, order)) return order;
        return null;
    }

    private static boolean tradeMatchesOrder(JsonNode trade, JsonNode order) {
        String tradeOrderId = trade.path("orderId").asText("");
        String orderExchangeId = order.path("exchangeOrderId").asText("");
        String tradeClientId = trade.path("clientOrderId").asText("");
        String orderClientId = order.path("clientOrderId").asText("");
        boolean orderIdMatch = !tradeOrderId.isBlank() && !orderExchangeId.isBlank()
                && tradeOrderId.equals(orderExchangeId);
        boolean clientIdMatch = !tradeClientId.isBlank() && !orderClientId.isBlank()
                && tradeClientId.equals(orderClientId);
        if (!orderIdMatch && !clientIdMatch) return false;
        if (!tradeOrderId.isBlank() && !orderExchangeId.isBlank() && !orderIdMatch) return false;
        return tradeClientId.isBlank() || orderClientId.isBlank() || clientIdMatch;
    }

    private ObjectNode orderNode(JsonNode order, String sessionId, String ownership) {
        BigDecimal volume = decimal(order.path("volume"));
        BigDecimal traded = decimal(order.path("traded"));
        ObjectNode item = mapper.createObjectNode().put("sessionId", sessionId).put("ownership", ownership)
                .put("instId", order.path("instId").asText(""))
                .put("clientOrderId", order.path("clientOrderId").asText(""))
                .put("exchangeOrderId", order.path("orderId").asText(null))
                .put("direction", order.path("direction").asText("UNKNOWN"))
                .put("type", order.path("type").asText(null))
                .put("status", orderStatus(order.path("status").asText()))
                .put("reduceOnly", order.path("reduceOnly").asBoolean()
                        || "CLOSE".equals(order.path("offset").asText()))
                .put("offset", order.path("offset").asText(null))
                .put("price", decimal(order.path("price")))
                .put("averageFillPrice", decimal(order.path("averageFillPrice")))
                .put("volume", volume).put("traded", traded)
                .put("createdAt", order.path("createdAt").asText(null))
                .put("updatedAt", order.path("updatedAt").asText(null))
                .putNull("rejectReason").putNull("timeoutAt")
                .put("reconcileState", open(order) || needsReconciliation(order) ? "PENDING_RECONCILIATION" : "RESOLVED");
        item.put("remaining", volume == null ? null : volume.subtract(traded == null ? BigDecimal.ZERO : traded));
        item.putArray("events");
        return item;
    }

    private static String orderStatus(String raw) {
        String status = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return ORDER_STATUSES.contains(status) ? status : "UNKNOWN";
    }

    private static String exchangeIdentity(JsonNode order) {
        String orderId = order.path("orderId").asText("");
        String instId = order.path("instId").asText("");
        return orderId.isBlank() || instId.isBlank() ? "" : instId + "|" + orderId;
    }

    private static long epochMillis(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) return 0L;
        if (value.isNumber()) return value.asLong();
        String text = value.asText("");
        if (text.isBlank()) return 0L;
        try {
            return Instant.parse(text).toEpochMilli();
        } catch (RuntimeException ignored) {
            try {
                return new BigDecimal(text).longValue();
            } catch (RuntimeException ignoredNumber) {
                return 0L;
            }
        }
    }

    private ArrayNode eventNodes(List<QuantLiveRepository.OrderEvent> values) {
        ArrayNode events = mapper.createArrayNode();
        if (values == null) return events;
        for (QuantLiveRepository.OrderEvent event : values) {
            events.addObject().put("id", event.id()).put("at", event.occurredAt().toEpochMilli())
                    .put("status", event.status()).put("source", event.source()).put("message", event.message())
                    .put("exchangeOrderId", event.exchangeOrderId());
        }
        return events;
    }

    private ObjectNode eventOrderNode(QuantLiveRepository.OrderEvent event,
                                      List<QuantLiveRepository.OrderEvent> history) {
        JsonNode payload = event.payload() == null ? mapper.createObjectNode() : event.payload();
        JsonNode basis = payload.path("intent").isObject() ? payload.path("intent") : payload;
        ObjectNode item = mapper.createObjectNode().put("sessionId", event.sessionId()).put("ownership", "STRATEGY")
                .put("instId", event.instId()).put("clientOrderId", event.clientOrderId())
                .put("exchangeOrderId", event.exchangeOrderId())
                .put("direction", basis.path("direction").asText("UNKNOWN"))
                .put("type", basis.path("type").asText(null))
                .put("status", event.status())
                .put("reduceOnly", basis.path("exchangeReduceOnly").asBoolean()
                        || basis.path("reduceOnly").asBoolean() || "CLOSE".equals(basis.path("offset").asText()))
                .put("offset", basis.path("offset").asText(null))
                .put("price", decimal(basis.path("price"))).putNull("averageFillPrice")
                .put("volume", decimal(basis.path("volume"))).put("traded", BigDecimal.ZERO)
                .put("createdAt", event.occurredAt().toString()).put("updatedAt", event.occurredAt().toString())
                .put("rejectReason", "REJECTED".equals(event.status()) ? event.message() : null)
                .put("timeoutAt", "TIMEOUT".equals(event.status()) ? event.occurredAt().toEpochMilli() : null)
                .put("reconcileState", "REJECTED".equals(event.status()) ? "RESOLVED" : "PENDING_RECONCILIATION");
        item.put("remaining", decimal(basis.path("volume")));
        item.set("events", eventNodes(history));
        return item;
    }

    private ArrayNode unresolvedAlertNodes(String account) {
        ArrayNode alerts = mapper.createArrayNode();
        repository.unresolvedAlerts(account).forEach(item -> alerts.add(alertNode(item)));
        return alerts;
    }

    private ArrayNode syncAlerts(String account, List<Blocker> blockers, Instant now,
                                 Map<String, Boolean> readableSources) {
        Map<String, Signal> current = new LinkedHashMap<>();
        for (Blocker blocker : blockers) {
            String scope = blocker.scope() == null ? "ACCOUNT" : blocker.scope();
            String fingerprint = blocker.code() + "|" + scope;
            current.put(fingerprint, new Signal(fingerprint, blocker.code(), blocker.severity(), blocker.message(), scope));
        }
        for (QuantLiveRepository.AlertRecord alert : repository.unresolvedAlerts(account)) {
            if (current.containsKey(alert.fingerprint())) continue;
            if (recoveryConfirmed(alert, readableSources)) repository.resolveAlert(alert.id(), now);
            else repository.markAlertPending(alert.id());
        }
        for (Signal signal : current.values()) {
            QuantLiveRepository.AlertRecord prior = repository.activeAlert(account, signal.fingerprint()).orElse(null);
            if (prior != null) repository.touchAlert(prior.id(), now);
            else repository.insertAlert(account, signal.fingerprint(), signal.code(), signal.severity(),
                    signal.message(), mapper.createObjectNode().put("scope", signal.scope()), now,
                    repository.lastResolvedAlert(account, signal.fingerprint()).orElse(-1));
        }
        return unresolvedAlertNodes(account);
    }

    private boolean recoveryConfirmed(QuantLiveRepository.AlertRecord alert, Map<String, Boolean> readableSources) {
        String token = recoveryToken(alert.code(), alertScope(alert));
        if (token == null) return false;
        Boolean readable = readableSources.get(token);
        if (readable != null) return readable;
        return token.startsWith("RECONCILIATION|") || token.startsWith("MARKET|");
    }

    private static String alertScope(QuantLiveRepository.AlertRecord alert) {
        JsonNode scope = alert.scope();
        if (scope == null || scope.isNull()) return "ACCOUNT";
        if (scope.isObject()) return scope.path("scope").asText("ACCOUNT");
        if (scope.isTextual()) return scope.asText("ACCOUNT");
        return "ACCOUNT";
    }

    private static String recoveryToken(String code, String scope) {
        return switch (code) {
            case "RISK_SNAPSHOT_UNAVAILABLE", "ACCOUNT_SNAPSHOT_UNAVAILABLE", "ACCOUNT_SNAPSHOT_STALE" ->
                    "ACCOUNT_SNAPSHOT";
            case "ACCOUNT_DISCONNECTED", "ACCOUNT_ENVIRONMENT_UNKNOWN", "ACCOUNT_ENVIRONMENT_MISMATCH" ->
                    "CONNECTION";
            case "ACCOUNT_VALUATION_UNAVAILABLE", "AVAILABLE_BUFFER_BELOW_MINIMUM" -> "ACCOUNT_VALUATION";
            case "POSITION_VOLUME_UNKNOWN", "POSITION_VALUATION_UNAVAILABLE", "EXTERNAL_POSITION" -> "POSITIONS";
            case "EXTERNAL_ORDER", "ORDER_VALUATION_UNAVAILABLE" -> "ORDERS";
            case "EXPOSURE_LIMIT_EXCEEDED" -> "EXPOSURE";
            case "RECONCILIATION_UNAVAILABLE", "RECONCILIATION_MISMATCH", "RECONCILIATION_STALE" ->
                    "RECONCILIATION|" + scope;
            case "MARKET_DATA_UNAVAILABLE", "MARKET_DATA_STALE" -> "MARKET|" + scope;
            case "PROTECTION_ACTIVE" -> "PROTECTION";
            default -> null;
        };
    }

    private Map<String, Boolean> readableSources(QuantLiveModels.State state, Instant now, JsonNode body) {
        Map<String, Boolean> sources = new LinkedHashMap<>();
        sources.put("PROTECTION", true);
        if (state == null) return sources;
        sources.put("ACCOUNT_SNAPSHOT", state.at() != null);
        JsonNode snapshot = state.exchange();
        JsonNode connection = state.connection();
        boolean connected = connection.path("connected").asBoolean(false);
        boolean environmentKnown = connection.hasNonNull("environment")
                && !connection.path("environment").asText().isBlank();
        boolean environmentMatches = environmentKnown
                && environment.name().equals(connection.path("environment").asText());
        boolean transport = connected && environmentMatches;
        sources.put("CONNECTION", transport);
        JsonNode account = snapshot.path("account");
        BigDecimal equity = decimal(account.path("equity"));
        BigDecimal available = decimal(account.path("available"));
        sources.put("ACCOUNT_VALUATION", transport && equity != null && available != null
                && equity.signum() > 0 && available.signum() >= 0);
        sources.put("POSITIONS", transport && snapshot.path("positions").isArray());
        sources.put("ORDERS", transport && snapshot.path("orders").isArray());
        sources.put("EXPOSURE", transport && !body.path("exposure").path("unknown").asBoolean(true));
        Map<String, Boolean> reconciliation = new LinkedHashMap<>();
        Map<String, Boolean> market = new LinkedHashMap<>();
        for (QuantLiveModels.SessionData session : state.sessions()) {
            QuantLiveModels.ReconciliationData check = session.reconciliation();
            reconciliation.merge(session.instId(), check != null && check.checkedAt() != null, Boolean::logicalAnd);
            if (active(session.status())) {
                Instant tick = session.lastTickTime();
                market.merge(session.instId(),
                        tick != null && !tick.isBefore(now.minusSeconds(MARKET_STALE_SECONDS)), Boolean::logicalAnd);
            }
        }
        reconciliation.forEach((instId, readable) -> sources.put("RECONCILIATION|" + instId, readable));
        market.forEach((instId, readable) -> sources.put("MARKET|" + instId, readable));
        return sources;
    }

    private ObjectNode alertNode(QuantLiveRepository.AlertRecord alert) {
        ObjectNode node = mapper.createObjectNode().put("id", alert.id()).put("fingerprint", alert.fingerprint())
                .put("code", alert.code()).put("severity", alert.severity()).put("status", alert.status())
                .put("triggeredAt", alert.triggeredAt().toEpochMilli())
                .put("lastSeenAt", alert.lastSeenAt().toEpochMilli()).put("occurrenceCount", alert.occurrenceCount())
                .put("acknowledgedAt", alert.acknowledgedAt() == null ? null : alert.acknowledgedAt().toEpochMilli())
                .put("acknowledgedBy", alert.acknowledgedBy())
                .put("resolvedAt", alert.resolvedAt() == null ? null : alert.resolvedAt().toEpochMilli())
                .put("message", alert.message());
        JsonNode scope = alert.scope();
        node.set("scope", scope != null && scope.isObject() && scope.has("scope")
                ? scope.path("scope") : scope);
        node.put("verification", alert.verification());
        node.put("pendingVerification", "PENDING".equals(alert.verification()));
        return node;
    }

    private ObjectNode freshness(QuantLiveModels.State state, Instant now, List<Blocker> blockers) {
        Instant accountAt = state == null ? null : state.at();
        Instant oldestTick = null, oldestReconciliation = null;
        if (state != null) {
            if (accountAt == null) {
                blockers.add(new Blocker("ACCOUNT_SNAPSHOT_UNAVAILABLE", "ERROR",
                        "账户快照时间缺失，无法确认账户与持仓新鲜度。", "ACCOUNT"));
            } else if (accountAt.isBefore(now.minusSeconds(ACCOUNT_STALE_SECONDS))) {
                blockers.add(new Blocker("ACCOUNT_SNAPSHOT_STALE", "ERROR",
                        "账户快照超过 65 秒未更新，新增风险暂停。", "ACCOUNT"));
            }
            for (QuantLiveModels.SessionData session : state.sessions()) {
                if (active(session.status())) {
                    Instant tick = session.lastTickTime();
                    if (tick == null) {
                        blockers.add(new Blocker("MARKET_DATA_UNAVAILABLE", "ERROR",
                                "活动策略尚未取得实时报价，新增风险暂停。", session.instId()));
                    } else {
                        if (tick.isBefore(now.minusSeconds(MARKET_STALE_SECONDS))) {
                            blockers.add(new Blocker("MARKET_DATA_STALE", "ERROR",
                                    "活动策略实时报价超过 30 秒未更新，新增风险暂停。", session.instId()));
                        }
                        oldestTick = oldestTick == null || tick.isBefore(oldestTick) ? tick : oldestTick;
                    }
                }
                QuantLiveModels.ReconciliationData check = session.reconciliation();
                Instant checked = check == null ? null : check.checkedAt();
                if (checked == null) {
                    if (!blockers.stream().anyMatch(item -> item.scope().equals(session.instId())
                            && item.code().equals("RECONCILIATION_UNAVAILABLE"))) {
                        blockers.add(new Blocker("RECONCILIATION_UNAVAILABLE", "ERROR",
                                "策略仓位核对时间缺失。", session.instId()));
                    }
                } else {
                    oldestReconciliation = oldestReconciliation == null || checked.isBefore(oldestReconciliation)
                            ? checked : oldestReconciliation;
                    if (checked.isBefore(now.minusSeconds(RECONCILIATION_STALE_SECONDS))) {
                        blockers.add(new Blocker("RECONCILIATION_STALE", "ERROR",
                                "策略仓位核对超过 65 秒未更新，新增风险暂停。", session.instId()));
                    }
                }
            }
        }
        ObjectNode result = mapper.createObjectNode()
                .put("accountCheckedAt", accountAt == null ? null : accountAt.toEpochMilli())
                .put("oldestMarketTickAt", oldestTick == null ? null : oldestTick.toEpochMilli())
                .put("oldestReconciliationAt", oldestReconciliation == null ? null : oldestReconciliation.toEpochMilli())
                .put("marketMaxAgeSeconds", MARKET_STALE_SECONDS).put("accountMaxAgeSeconds", ACCOUNT_STALE_SECONDS)
                .put("reconciliationMaxAgeSeconds", RECONCILIATION_STALE_SECONDS);
        result.putObject("limits").put("marketStaleSeconds", MARKET_STALE_SECONDS)
                .put("accountMaxAgeSeconds", ACCOUNT_STALE_SECONDS)
                .put("reconciliationMaxAgeSeconds", RECONCILIATION_STALE_SECONDS);
        return result;
    }

    private ObjectNode protectionNode(String account, QuantLiveRepository.ProtectionState state, Instant now) {
        ObjectNode node = mapper.createObjectNode().put("active", state.active()).put("reason", state.reason())
                .put("pendingReconcile", state.pendingReconcile())
                .put("triggeredAt", state.triggeredAt() == null ? null : state.triggeredAt().toEpochMilli())
                .put("resumedAt", state.resumedAt() == null ? null : state.resumedAt().toEpochMilli())
                .put("triggeredBy", state.triggeredBy()).put("resumedBy", state.resumedBy())
                .put("reduceOnlyAllowed", true);
        node.set("scope", state.scope() == null ? mapper.createObjectNode() : state.scope());
        ArrayNode pending = emergency == null ? null : emergency.pendingOrders(account, state);
        if (pending == null) {
            pending = mapper.createArrayNode();
            if (state.pendingReconcile() && state.lastResult() != null
                    && state.lastResult().path("cancellations").isArray()) {
                for (JsonNode item : state.lastResult().path("cancellations")) {
                    if (!Set.of("CANCELLED", "ALREADY_TERMINAL").contains(item.path("status").asText())) {
                        pending.add(item.deepCopy());
                    }
                }
            }
        }
        node.set("pendingReconciliation", pending);
        return node;
    }

    private ArrayNode blockers(List<Blocker> values) {
        ArrayNode array = mapper.createArrayNode();
        values.stream().distinct().forEach(item -> array.addObject().put("code", item.code())
                .put("severity", item.severity()).put("message", item.message()).put("scope", item.scope()));
        return array;
    }

    private static JsonNode findStrategy(JsonNode rows, String sessionId) {
        if (rows == null || !rows.isArray()) return null;
        for (JsonNode row : rows) if (sessionId.equals(row.path("sessionId").asText())) return row;
        return null;
    }

    private static BigDecimal multiplier(JsonNode instrument) {
        return QuantContractSpec.contractValue(instrument);
    }

    private static boolean active(String status) {
        return Set.of("STARTING", "RUNNING", "RECOVERING", "STOPPING", "FLATTENING").contains(status);
    }

    private static boolean open(JsonNode order) {
        return Set.of("SUBMITTING", "NOTTRADED", "PARTTRADED", "NEEDS_RECONCILIATION").contains(order.path("status").asText());
    }

    private static boolean needsReconciliation(JsonNode order) {
        return "NEEDS_RECONCILIATION".equals(order.path("status").asText());
    }

    private static BigDecimal decimal(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode() || node.isObject() || node.isArray()) return null;
        String value = node.asText("");
        if (value.isBlank()) return null;
        try { return new BigDecimal(value); }
        catch (RuntimeException ignored) { return null; }
    }

    private static String account(String raw) {
        return uuid(raw, "X-Paper-Account");
    }

    private static String uuid(String raw, String label) {
        try {
            String id = UUID.fromString(raw).toString();
            if (!id.equalsIgnoreCase(raw)) throw new IllegalArgumentException();
            return id;
        } catch (RuntimeException exception) {
            throw bad(label + " 必须是 UUID。");
        }
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
