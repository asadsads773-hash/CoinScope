package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class QuantRiskEvaluator {
    private static final BigDecimal DEMO_BUDGET = new BigDecimal("200");
    private static final BigDecimal DEMO_MINIMUM_BUFFER = new BigDecimal("60");
    private static final BigDecimal DEMO_MINIMUM_BUFFER_RATIO = new BigDecimal("0.30");
    private static final long MARKET_STALE_SECONDS = 30;
    private static final long ACCOUNT_STALE_SECONDS = 65;
    private static final long RECONCILIATION_STALE_SECONDS = 65;

    record RiskBlocker(String code, String severity, String message, String scope) { }

    record Result(ObjectNode body, ArrayList<RiskBlocker> blockers) {
        boolean allowed() {
            return body.path("newRiskAllowed").asBoolean(false);
        }

        String reason() {
            return blockers.stream().map(RiskBlocker::message).distinct().limit(4)
                    .reduce((left, right) -> left + " " + right).orElse("风险快照未通过校验。");
        }
    }

    private final ObjectMapper mapper;
    private final OkxTradingEnvironment environment;
    private final QuantLiveRepository repository;

    QuantRiskEvaluator(ObjectMapper mapper, OkxTradingEnvironment environment, QuantLiveRepository repository) {
        this.mapper = mapper;
        this.environment = environment;
        this.repository = repository;
    }

    Result evaluate(String account, Instant now, QuantLiveModels.State state,
                    QuantLiveRepository.ProtectionState protection, QuantRiskProposal proposed) {
        if (protection == null) protection = QuantLiveRepository.ProtectionState.inactive(now);
        ArrayList<RiskBlocker> blockers = new ArrayList<>();
        ObjectNode response = mapper.createObjectNode().put("environment", environment.name())
                .put("accountId", account).put("at", now.toEpochMilli());
        if (state == null) {
            blockers.add(new RiskBlocker("RISK_SNAPSHOT_UNAVAILABLE", "CRITICAL",
                    "账户状态暂不可读，新增风险已阻止。", "ACCOUNT"));
            if (protection.active()) {
                blockers.add(new RiskBlocker("PROTECTION_ACTIVE", "CRITICAL",
                        "紧急风险保护已启用：" + protection.reason() + "。", "ACCOUNT"));
            }
            response.put("status", "UNKNOWN").put("newRiskAllowed", false);
            response.set("protection", protectionNode(protection, now));
            response.putObject("account").putNull("equity").putNull("available").putNull("frozen")
                    .putNull("unrealizedPnl").putNull("occupiedUsdt").putNull("availableBufferRatio");
            response.putObject("exposure").putNull("positionGrossUsdt").putNull("pendingOpeningUsdt")
                    .putNull("pendingReduceOnlyUsdt").putNull("proposedOpeningUsdt")
                    .putNull("grossRiskUsdt").putNull("netUsdt").put("unknown", true);
            response.putObject("budget").put("limitUsdt", environment == OkxTradingEnvironment.DEMO ? DEMO_BUDGET : null)
                    .putNull("remainingUsdt").putNull("usageRatio")
                    .put("minimumAvailableBufferUsdt", environment == OkxTradingEnvironment.DEMO ? DEMO_MINIMUM_BUFFER : BigDecimal.ZERO);
            response.set("freshness", freshness(null, now, blockers));
            response.putObject("reconciliation").put("matchedSessions", 0).putArray("mismatched");
            response.set("blockers", blockers(blockers));
            return new Result(response, blockers);
        }

        JsonNode snapshot = state.exchange();
        JsonNode connection = state.connection();
        boolean environmentKnown = connection.hasNonNull("environment")
                && !connection.path("environment").asText().isBlank();
        boolean environmentMatches = environmentKnown && environment.name().equals(connection.path("environment").asText());
        boolean snapshotIncomplete = !connection.path("connected").asBoolean(false)
                || !snapshot.path("positions").isArray() || !snapshot.path("orders").isArray()
                || !environmentMatches;
        if (!connection.path("connected").asBoolean(false)) {
            blockers.add(new RiskBlocker("ACCOUNT_DISCONNECTED", "CRITICAL",
                    connection.path("message").asText("OKX账户尚未连接，不能读取持仓与敞口。"), "ACCOUNT"));
        }
        if (!environmentKnown) {
            blockers.add(new RiskBlocker("ACCOUNT_ENVIRONMENT_UNKNOWN", "CRITICAL",
                    "账户环境标识缺失，无法确认 DEMO/REAL，新增风险已阻断。", "ACCOUNT"));
        } else if (!environmentMatches) {
            blockers.add(new RiskBlocker("ACCOUNT_ENVIRONMENT_MISMATCH", "CRITICAL",
                    "账户环境为 " + connection.path("environment").asText()
                            + "，与当前 " + environment.name() + " 不一致，新增风险已阻断。", "ACCOUNT"));
        }

        BigDecimal equity = decimal(snapshot.path("account").path("equity"));
        BigDecimal available = decimal(snapshot.path("account").path("available"));
        BigDecimal frozen = decimal(snapshot.path("account").path("frozen"));
        BigDecimal unrealized = decimal(snapshot.path("account").path("unrealizedPnl"));
        if (equity == null || available == null || equity.signum() <= 0 || available.signum() < 0) {
            blockers.add(new RiskBlocker("ACCOUNT_VALUATION_UNAVAILABLE", "ERROR",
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
        BigDecimal proposedOpening = BigDecimal.ZERO;
        boolean exposureUnknown = snapshotIncomplete;
        Map<String, BigDecimal> actualBySymbol = new LinkedHashMap<>();
        for (JsonNode position : snapshot.path("positions")) {
            String symbol = position.path("instId").asText();
            BigDecimal volume = decimal(position.path("volume"));
            if (volume == null) {
                exposureUnknown = true;
                blockers.add(new RiskBlocker("POSITION_VOLUME_UNKNOWN", "ERROR", "持仓数量缺失。", symbol));
                continue;
            }
            if (volume.signum() == 0) continue;
            actualBySymbol.merge(symbol, volume, BigDecimal::add);
            BigDecimal price = decimal(position.path("lastPrice"));
            BigDecimal contractValue = QuantContractSpec.contractValue(instruments.get(symbol));
            if (price == null || price.signum() <= 0 || contractValue == null || contractValue.signum() <= 0) {
                exposureUnknown = true;
                blockers.add(new RiskBlocker("POSITION_VALUATION_UNAVAILABLE", "ERROR",
                        "持仓价格或合约乘数缺失，无法计算名义敞口。", symbol));
                continue;
            }
            BigDecimal notional = volume.multiply(price).multiply(contractValue);
            signedPositions = signedPositions.add(notional);
            positionGross = positionGross.add(notional.abs());
        }

        Set<String> ownedClients = new HashSet<>();
        for (QuantLiveRepository.AccountOwned owned : repository.accountOwned(account)) {
            ownedClients.add(owned.clientOrderId());
        }
        Map<String, JsonNode> openOrders = new LinkedHashMap<>();
        for (JsonNode order : snapshot.path("orders")) if (open(order)) {
            String key = order.path("orderId").asText("");
            if (key.isBlank()) key = order.path("clientOrderId").asText("");
            openOrders.putIfAbsent(key, order);
        }
        for (QuantLiveModels.SessionData session : state.sessions()) {
            for (JsonNode order : session.orders()) if (open(order)) {
                String key = order.path("orderId").asText("");
                if (key.isBlank()) key = order.path("clientOrderId").asText("");
                openOrders.putIfAbsent(key, order);
            }
        }
        for (JsonNode order : openOrders.values()) {
            String symbol = order.path("instId").asText();
            boolean reduceOnly = order.path("reduceOnly").asBoolean()
                    || "CLOSE".equals(order.path("offset").asText());
            if (!ownedClients.contains(order.path("clientOrderId").asText())) {
                blockers.add(new RiskBlocker("EXTERNAL_ORDER", "ERROR",
                        "存在人工或无归属挂单，新增风险暂停。", symbol));
            }
            BigDecimal volume = decimal(order.path("volume"));
            BigDecimal traded = decimal(order.path("traded"));
            BigDecimal remaining = volume == null ? null : volume.subtract(traded == null ? BigDecimal.ZERO : traded);
            BigDecimal price = decimal(order.path("price"));
            if (price == null || price.signum() <= 0) price = decimal(order.path("averageFillPrice"));
            BigDecimal contractValue = QuantContractSpec.contractValue(instruments.get(symbol));
            if (remaining == null || remaining.signum() <= 0 || price == null || price.signum() <= 0
                    || contractValue == null || contractValue.signum() <= 0) {
                exposureUnknown = true;
                blockers.add(new RiskBlocker("ORDER_VALUATION_UNAVAILABLE", "ERROR",
                        "挂单剩余数量、价格或合约乘数缺失，无法计算占用。", symbol));
                continue;
            }
            BigDecimal notional = remaining.multiply(price).multiply(contractValue);
            boolean longSide = "LONG".equals(order.path("direction").asText());
            signedOrders = signedOrders.add(longSide ? notional : notional.negate());
            if (reduceOnly) pendingReduce = pendingReduce.add(notional.abs());
            else pendingOpening = pendingOpening.add(notional.abs());
        }

        if (proposed != null) {
            BigDecimal volume = proposed.volume();
            BigDecimal price = proposed.price();
            BigDecimal contractValue = QuantContractSpec.contractValue(proposed.instrument());
            if (volume == null || volume.signum() <= 0 || price == null || price.signum() <= 0
                    || contractValue == null || contractValue.signum() <= 0) {
                exposureUnknown = true;
                blockers.add(new RiskBlocker("PROPOSED_RISK_VALUATION_UNAVAILABLE", "ERROR",
                        "拟新增委托的价格、数量或合约规格缺失，无法计算新增风险。", proposed.instId()));
            } else {
                proposedOpening = volume.abs().multiply(price).multiply(contractValue);
                signedOrders = signedOrders.add("LONG".equals(proposed.direction())
                        ? proposedOpening : proposedOpening.negate());
                pendingOpening = pendingOpening.add(proposedOpening);
            }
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
            blockers.add(new RiskBlocker("UNAVAILABLE".equals(status) ? "RECONCILIATION_UNAVAILABLE"
                    : "RECONCILIATION_MISMATCH", "ERROR",
                    check == null ? "策略仓位尚未核对。" : check.message(), session.instId()));
        }
        for (Map.Entry<String, BigDecimal> actual : actualBySymbol.entrySet()) {
            if (!sessionSymbols.contains(actual.getKey())) {
                blockers.add(new RiskBlocker("EXTERNAL_POSITION", "ERROR",
                        "存在不属于任何策略实例的手动仓位，新增风险暂停。", actual.getKey()));
            } else if (managedBySymbol.containsKey(actual.getKey())
                    && actual.getValue().compareTo(managedBySymbol.get(actual.getKey())) != 0) {
                blockers.add(new RiskBlocker("EXTERNAL_POSITION", "ERROR",
                        "交易所仓位与策略账本不一致，新增风险暂停。", actual.getKey()));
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
            blockers.add(new RiskBlocker("EXPOSURE_LIMIT_EXCEEDED", "ERROR",
                    "模拟研究名义敞口超过 200 USDT 预算上限。", "ACCOUNT"));
        }
        if (available != null && environment == OkxTradingEnvironment.DEMO
                && (available.compareTo(minimumBuffer) < 0
                    || availableRatio != null && availableRatio.compareTo(DEMO_MINIMUM_BUFFER_RATIO) < 0)) {
            blockers.add(new RiskBlocker("AVAILABLE_BUFFER_BELOW_MINIMUM", "ERROR",
                    "可用资金低于 60 USDT 或权益的 30% 最低缓冲。", "ACCOUNT"));
        }
        if (protection.active()) {
            blockers.add(new RiskBlocker("PROTECTION_ACTIVE", "CRITICAL",
                    "紧急风险保护已启用：" + protection.reason() + "。", "ACCOUNT"));
        }

        ObjectNode freshness = freshness(state, now, blockers);
        boolean unknown = exposureUnknown || blockers.stream().anyMatch(item -> item.code().contains("UNAVAILABLE")
                || item.code().contains("UNKNOWN"));
        boolean allowed = blockers.isEmpty();
        response.put("status", allowed ? "READY" : unknown ? "UNKNOWN" : "BLOCKED")
                .put("newRiskAllowed", allowed).set("protection", protectionNode(protection, now));
        response.set("account", mapper.createObjectNode().put("equity", equity).put("available", available)
                .put("frozen", frozen).put("unrealizedPnl", unrealized).put("occupiedUsdt", occupied)
                .put("availableBufferRatio", availableRatio));
        response.set("exposure", mapper.createObjectNode().put("positionGrossUsdt", exposureUnknown ? null : positionGross)
                .put("pendingOpeningUsdt", exposureUnknown ? null : pendingOpening)
                .put("pendingReduceOnlyUsdt", exposureUnknown ? null : pendingReduce)
                .put("proposedOpeningUsdt", exposureUnknown ? null : proposedOpening)
                .put("grossRiskUsdt", grossRisk).put("netUsdt", net).put("unknown", exposureUnknown));
        response.set("budget", mapper.createObjectNode().put("limitUsdt", budgetLimit)
                .put("remainingUsdt", remainingBudget).put("usageRatio", usageRatio)
                .put("minimumAvailableBufferUsdt", minimumBuffer));
        response.set("freshness", freshness);
        response.set("reconciliation", mapper.createObjectNode().put("matchedSessions", matched)
                .set("mismatched", mismatched));
        response.set("blockers", blockers(blockers));
        return new Result(response, blockers);
    }

    private ObjectNode protectionNode(QuantLiveRepository.ProtectionState state, Instant now) {
        return mapper.createObjectNode().put("active", state.active()).put("reason", state.reason())
                .put("pendingReconcile", state.pendingReconcile())
                .put("triggeredAt", state.triggeredAt() == null ? null : state.triggeredAt().toEpochMilli())
                .put("resumedAt", state.resumedAt() == null ? null : state.resumedAt().toEpochMilli())
                .put("triggeredBy", state.triggeredBy()).put("resumedBy", state.resumedBy())
                .put("reduceOnlyAllowed", true)
                .set("scope", state.scope() == null ? mapper.createObjectNode() : state.scope());
    }

    private ObjectNode freshness(QuantLiveModels.State state, Instant now, ArrayList<RiskBlocker> blockers) {
        Instant accountAt = state == null ? null : state.at();
        Instant oldestTick = null, oldestReconciliation = null;
        if (state != null) {
            if (accountAt == null) {
                blockers.add(new RiskBlocker("ACCOUNT_SNAPSHOT_UNAVAILABLE", "ERROR",
                        "账户快照时间缺失，无法确认账户与持仓新鲜度。", "ACCOUNT"));
            } else if (accountAt.isBefore(now.minusSeconds(ACCOUNT_STALE_SECONDS))) {
                blockers.add(new RiskBlocker("ACCOUNT_SNAPSHOT_STALE", "ERROR",
                        "账户快照超过 65 秒未更新，新增风险暂停。", "ACCOUNT"));
            }
            for (QuantLiveModels.SessionData session : state.sessions()) {
                if (active(session.status())) {
                    Instant tick = session.lastTickTime();
                    if (tick == null) {
                        blockers.add(new RiskBlocker("MARKET_DATA_UNAVAILABLE", "ERROR",
                                "活动策略尚未取得实时报价，新增风险暂停。", session.instId()));
                    } else {
                        if (tick.isBefore(now.minusSeconds(MARKET_STALE_SECONDS))) {
                            blockers.add(new RiskBlocker("MARKET_DATA_STALE", "ERROR",
                                    "活动策略实时报价超过 30 秒未更新，新增风险暂停。", session.instId()));
                        }
                        oldestTick = oldestTick == null || tick.isBefore(oldestTick) ? tick : oldestTick;
                    }
                }
                QuantLiveModels.ReconciliationData check = session.reconciliation();
                Instant checked = check == null ? null : check.checkedAt();
                if (checked == null) {
                    if (blockers.stream().noneMatch(item -> item.scope().equals(session.instId())
                            && item.code().equals("RECONCILIATION_UNAVAILABLE"))) {
                        blockers.add(new RiskBlocker("RECONCILIATION_UNAVAILABLE", "ERROR",
                                "策略仓位核对时间缺失。", session.instId()));
                    }
                } else {
                    oldestReconciliation = oldestReconciliation == null || checked.isBefore(oldestReconciliation)
                            ? checked : oldestReconciliation;
                    if (checked.isBefore(now.minusSeconds(RECONCILIATION_STALE_SECONDS))) {
                        blockers.add(new RiskBlocker("RECONCILIATION_STALE", "ERROR",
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

    private ArrayNode blockers(ArrayList<RiskBlocker> values) {
        ArrayNode array = mapper.createArrayNode();
        values.stream().distinct().forEach(item -> array.addObject().put("code", item.code())
                .put("severity", item.severity()).put("message", item.message()).put("scope", item.scope()));
        return array;
    }

    private static boolean active(String status) {
        return Set.of("STARTING", "RUNNING", "RECOVERING", "STOPPING", "FLATTENING").contains(status);
    }

    private static boolean open(JsonNode order) {
        return Set.of("SUBMITTING", "NOTTRADED", "PARTTRADED", "NEEDS_RECONCILIATION")
                .contains(order.path("status").asText());
    }

    private static BigDecimal decimal(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode() || node.isObject() || node.isArray()) return null;
        String value = node.asText("");
        if (value.isBlank()) return null;
        try {
            return new BigDecimal(value);
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
