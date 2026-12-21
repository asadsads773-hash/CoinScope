package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class QuantSafetyServiceTest {
    private static final String OWNER = "1a027754-7359-4d35-8dd4-c33579c6e501";
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-12-18T05:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;
    private final MutableClock clock = new MutableClock(NOW);
    private QuantLiveRepository repository;
    private QuantLiveService live;
    private QuantEmergencyService emergency;
    private QuantIncomeService income;
    private QuantSafetyService safety;
    private QuantLiveModels.SessionData session;
    private String sessionId;
    private ObjectNode snapshot;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:safety-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        var schema = new QuantLiveSchema(jdbc);
        schema.initialize();
        for (String table : List.of("quant_live_alert", "quant_live_control", "quant_live_action_preview",
                "quant_live_order_event", "quant_live_order", "quant_live_session")) {
            jdbc.execute("DELETE FROM " + table);
        }
        repository = new QuantLiveRepository(jdbc, mapper, schema);
        live = mock(QuantLiveService.class);
        emergency = mock(QuantEmergencyService.class);
        income = mock(QuantIncomeService.class);
        safety = new QuantSafetyService(live, emergency, income, repository, mapper,
                OkxTradingEnvironment.DEMO, clock);
        sessionId = UUID.randomUUID().toString();
        snapshot = baseSnapshot();
        session = session(0);
        repository.insert(sessionModel());
    }

    @Test
    void riskRecomputesExposureBudgetFreshnessAndSynchronizesAlerts() {
        String client = UUID.randomUUID().toString();
        repository.own(sessionModel(), client, NOW);
        repository.saveOrder(sessionModel(), openOrder(client));
        snapshot.withArray("orders").add(openOrder(client));
        session = session(1, mapper.createArrayNode().add(openOrder(client)));
        when(live.state(OWNER)).thenReturn(state(1));

        var ready = safety.risk(OWNER);
        assertEquals("READY", ready.path("status").asText());
        assertTrue(ready.path("newRiskAllowed").asBoolean());
        assertEquals(0, new BigDecimal("2").compareTo(ready.path("exposure").path("positionGrossUsdt").decimalValue()));
        assertEquals(0, new BigDecimal("1").compareTo(ready.path("exposure").path("pendingOpeningUsdt").decimalValue()));
        assertEquals(0, new BigDecimal("3").compareTo(ready.path("exposure").path("grossRiskUsdt").decimalValue()));
        assertEquals(0, new BigDecimal("3").compareTo(ready.path("exposure").path("netUsdt").decimalValue()));
        assertEquals(0, new BigDecimal("197").compareTo(ready.path("budget").path("remainingUsdt").decimalValue()));
        assertEquals(0, new BigDecimal("0.75").compareTo(ready.path("account").path("availableBufferRatio").decimalValue()));
        assertEquals(0, ready.path("blockers").size());

        snapshot.withObject("account").put("available", 50);
        var blocked = safety.risk(OWNER);
        assertEquals("BLOCKED", blocked.path("status").asText());
        assertFalse(blocked.path("newRiskAllowed").asBoolean());
        assertTrue(blocked.path("blockers").findValuesAsText("code").contains("AVAILABLE_BUFFER_BELOW_MINIMUM"));
        var alerts = safety.alerts(OWNER, null, null, 20);
        assertEquals(1, alerts.path("items").size());
        long alertId = alerts.path("items").get(0).path("id").asLong();
        safety.risk(OWNER);
        assertEquals(2, safety.alerts(OWNER, null, null, 20).path("items").get(0)
                .path("occurrenceCount").asInt());

        var acknowledged = safety.acknowledge(OWNER, alertId, "operator");
        assertEquals("ACKNOWLEDGED", acknowledged.path("status").asText());
        assertEquals("operator", acknowledged.path("acknowledgedBy").asText());
        assertEquals("ACKNOWLEDGED", safety.acknowledge(OWNER, alertId, "operator")
                .path("status").asText());

        snapshot.withObject("account").put("available", 150);
        var recovered = safety.risk(OWNER);
        assertEquals("READY", recovered.path("status").asText());
        assertEquals(0, recovered.path("alerts").size());
        assertEquals(1, safety.alerts(OWNER, "RESOLVED", null, 20).path("items").size());
        assertFalse(safety.alerts(OWNER, "RESOLVED", null, 20).path("items").get(0)
                .path("resolvedAt").isNull());
    }

    @Test
    void missingValuationAndProtectionBlockNewRiskWithoutMarkingExposureZero() {
        String client = UUID.randomUUID().toString();
        repository.own(sessionModel(), client, NOW);
        repository.saveOrder(sessionModel(), openOrder(client));
        session = session(1, mapper.createArrayNode().add(openOrder(client)));
        when(live.state(OWNER)).thenReturn(new QuantLiveModels.State(List.of(session), snapshot, snapshot,
                snapshot.path("connection"), List.of(), 5, NOW));

        var unknown = safety.risk(OWNER);
        assertEquals("UNKNOWN", unknown.path("status").asText());
        assertFalse(unknown.path("newRiskAllowed").asBoolean());
        assertTrue(unknown.path("exposure").path("positionGrossUsdt").isNull());
        assertTrue(unknown.path("exposure").path("unknown").asBoolean());
        assertTrue(unknown.path("blockers").findValuesAsText("code").contains("POSITION_VALUATION_UNAVAILABLE"));

        repository.activateProtection(OWNER, "人工触发", mapper.createObjectNode(), "preview",
                "digest", "operator", false, mapper.createObjectNode(), NOW);
        when(live.state(OWNER)).thenReturn(state(1));
        var blocked = safety.risk(OWNER);
        assertTrue(blocked.path("protection").path("active").asBoolean());
        assertTrue(blocked.path("blockers").findValuesAsText("code").contains("PROTECTION_ACTIVE"));
        assertFalse(blocked.path("newRiskAllowed").asBoolean());
    }

    @Test
    void contractMultiplierUsesVerifiedSpecAndMissingSpecStaysUnknown() {
        when(live.state(OWNER)).thenReturn(new QuantLiveModels.State(List.of(session), snapshot, snapshot,
                snapshot.path("connection"),
                List.of(mapper.createObjectNode().put("instId", SYMBOL).put("ctVal", "1").put("ctMult", "2")),
                5, NOW));

        var known = safety.risk(OWNER);
        assertEquals(0, new BigDecimal("400").compareTo(known.path("exposure").path("positionGrossUsdt").decimalValue()));
        assertEquals(0, new BigDecimal("400").compareTo(known.path("exposure").path("grossRiskUsdt").decimalValue()));
        assertFalse(known.path("newRiskAllowed").asBoolean());
        assertTrue(known.path("blockers").findValuesAsText("code").contains("EXPOSURE_LIMIT_EXCEEDED"));

        when(live.state(OWNER)).thenReturn(new QuantLiveModels.State(List.of(session), snapshot, snapshot,
                snapshot.path("connection"),
                List.of(mapper.createObjectNode().put("instId", SYMBOL)), 5, NOW));
        var missing = safety.risk(OWNER);
        assertTrue(missing.path("exposure").path("unknown").asBoolean());
        assertTrue(missing.path("exposure").path("positionGrossUsdt").isNull());
        assertFalse(missing.path("newRiskAllowed").asBoolean());
        assertTrue(missing.path("blockers").findValuesAsText("code").contains("POSITION_VALUATION_UNAVAILABLE"));
    }

    @Test
    void missingAndMismatchedConnectionEnvironmentBlockNewRisk() {
        when(live.state(OWNER)).thenReturn(state(0));
        snapshot.withObject("connection").remove("environment");
        var missing = safety.risk(OWNER);
        assertEquals("UNKNOWN", missing.path("status").asText());
        assertFalse(missing.path("newRiskAllowed").asBoolean());
        assertTrue(missing.path("blockers").findValuesAsText("code").contains("ACCOUNT_ENVIRONMENT_UNKNOWN"));

        snapshot.withObject("connection").put("environment", "REAL");
        var mismatch = safety.risk(OWNER);
        assertEquals("UNKNOWN", mismatch.path("status").asText());
        assertFalse(mismatch.path("newRiskAllowed").asBoolean());
        assertTrue(mismatch.path("blockers").findValuesAsText("code").contains("ACCOUNT_ENVIRONMENT_MISMATCH"));
    }

    @Test
    void newRiskAdmissionCountsPartialFillsExistingOrdersAndRejectsInvalidSnapshots() {
        String client = UUID.randomUUID().toString();
        repository.own(sessionModel(), client, NOW);
        ObjectNode partial = openOrder(client).put("status", "PARTTRADED").put("volume", 2).put("traded", 1);
        repository.saveOrder(sessionModel(), partial);
        snapshot.withArray("positions").removeAll();
        snapshot.withArray("orders").add(partial);
        session = session(1, mapper.createArrayNode().add(partial));
        var state = stateWithSpec("1", "1");
        when(live.riskState(eq(OWNER), same(snapshot), eq(NOW))).thenReturn(state);

        safety.requireNewRisk(OWNER, snapshot, new QuantRiskProposal(SYMBOL, "LONG", BigDecimal.ONE,
                new BigDecimal("100"), spec("1", "1")));
        ResponseStatusException exceeded = assertThrows(ResponseStatusException.class,
                () -> safety.requireNewRisk(OWNER, snapshot, new QuantRiskProposal(SYMBOL, "LONG",
                        new BigDecimal("2"), new BigDecimal("100"), spec("1", "1"))));
        assertEquals(409, exceeded.getStatusCode().value());
        assertTrue(exceeded.getReason().contains("200 USDT"));

        snapshot.withObject("account").put("available", 50);
        when(live.riskState(eq(OWNER), same(snapshot), eq(NOW))).thenReturn(stateWithSpec("1", "1"));
        ResponseStatusException low = assertThrows(ResponseStatusException.class,
                () -> safety.requireNewRisk(OWNER, snapshot, new QuantRiskProposal(SYMBOL, "LONG",
                        BigDecimal.ONE, new BigDecimal("100"), spec("1", "1"))));
        assertTrue(low.getReason().contains("可用资金"));

        snapshot.withObject("connection").remove("environment");
        when(live.riskState(eq(OWNER), same(snapshot), eq(NOW))).thenReturn(stateWithSpec("1", "1"));
        ResponseStatusException environment = assertThrows(ResponseStatusException.class,
                () -> safety.requireNewRisk(OWNER, snapshot, new QuantRiskProposal(SYMBOL, "LONG",
                        BigDecimal.ONE, new BigDecimal("100"), spec("1", "1"))));
        assertTrue(environment.getReason().contains("环境标识缺失"));
    }

    @Test
    void unifiedOrdersExposeStrategyManualRejectedAndTimeoutRecordsWithEvents() {
        String strategy = UUID.randomUUID().toString();
        repository.own(sessionModel(), strategy, NOW);
        ObjectNode partial = openOrder(strategy).put("status", "PARTTRADED").put("traded", 0.5);
        repository.saveOrder(sessionModel(), partial);
        repository.saveOrder(sessionModel(), partial);
        assertEquals(1, repository.orderEvents(OWNER).stream()
                .filter(event -> strategy.equals(event.clientOrderId())).count());
        ObjectNode rejectedIntent = mapper.createObjectNode().put("clientOrderId", UUID.randomUUID().toString())
                .put("instId", SYMBOL).put("direction", "LONG").put("offset", "OPEN").put("volume", 1);
        repository.recordRejected(sessionModel(), rejectedIntent, "紧急保护已启用");
        String timeoutClient = UUID.randomUUID().toString();
        repository.own(sessionModel(), timeoutClient, NOW.minusSeconds(30));
        repository.saveIntent(sessionModel(), timeoutClient, mapper.createObjectNode().put("instId", SYMBOL)
                .put("direction", "SHORT").put("type", "LIMIT").put("offset", "OPEN")
                .put("price", 101).put("volume", 2));
        jdbc.update("UPDATE quant_live_order SET last_attempt_at=? WHERE client_order_id=?",
                Timestamp.from(NOW.minusSeconds(30)), timeoutClient);
        repository.recordTimeout(sessionModel(), timeoutClient, NOW);
        String manualClient = UUID.randomUUID().toString();
        snapshot.withArray("orders").add(openOrder(manualClient).put("orderId", "manual"));
        session = session(1, mapper.createArrayNode().add(partial));
        when(live.state(OWNER)).thenReturn(state(1));

        var result = safety.orders(OWNER, null, null, 100);
        JsonNode strategyRow = find(result.path("items"), "clientOrderId", strategy);
        assertEquals("STRATEGY", strategyRow.path("ownership").asText());
        assertEquals("PARTTRADED", strategyRow.path("status").asText());
        assertFalse(strategyRow.path("events").isEmpty());
        JsonNode manual = find(result.path("items"), "clientOrderId", manualClient);
        assertEquals("MANUAL", manual.path("ownership").asText());
        assertTrue(manual.path("events").isArray());
        JsonNode rejected = find(result.path("items"), "clientOrderId", rejectedIntent.path("clientOrderId").asText());
        assertEquals("REJECTED", rejected.path("status").asText());
        assertTrue(rejected.path("rejectReason").asText().contains("紧急保护"));
        JsonNode timeout = find(result.path("items"), "clientOrderId", timeoutClient);
        assertEquals("TIMEOUT", timeout.path("status").asText());
        assertEquals("PENDING_RECONCILIATION", timeout.path("reconcileState").asText());
        assertEquals("SHORT", timeout.path("direction").asText());
        assertEquals(0, new BigDecimal("101").compareTo(timeout.path("price").decimalValue()));
        assertEquals(0, new BigDecimal("2").compareTo(timeout.path("volume").decimalValue()));
        assertTrue(timeout.path("timeoutAt").isNumber());
    }

    @Test
    void needsReconciliationOrderStaysVisibleAndBlocksNewRisk() {
        String client = UUID.randomUUID().toString();
        ObjectNode conflict = openOrder(client).put("orderId", "conflict-order")
                .put("status", "NEEDS_RECONCILIATION").put("conflictReason", "CONTRADICTORY_ORDER_STATE");
        snapshot.withArray("orders").add(conflict);
        when(live.state(OWNER)).thenReturn(state(0));

        var orders = safety.orders(OWNER, null, null, 100);
        JsonNode row = find(orders.path("items"), "clientOrderId", client);
        assertEquals("NEEDS_RECONCILIATION", row.path("status").asText());
        assertEquals("PENDING_RECONCILIATION", row.path("reconcileState").asText());
        assertEquals("MANUAL", row.path("ownership").asText());

        var risk = safety.risk(OWNER);
        assertEquals("BLOCKED", risk.path("status").asText());
        assertFalse(risk.path("newRiskAllowed").asBoolean());
        assertTrue(risk.path("blockers").findValuesAsText("code").contains("EXTERNAL_ORDER"));
    }

    @Test
    void ordersKeepSameExchangeIdAcrossScopesAndPropagateSnapshotTruncation() {
        snapshot.put("possiblyTruncated", true).put("pendingLimitReached", true).put("historyLimitReached", false);
        snapshot.withArray("orders").add(openOrder("same-client").put("orderId", "same-order")
                .put("status", "NEEDS_RECONCILIATION").put("conflictReason", "SAME_ORDER_ID_DIFFERENT_SCOPE"));
        snapshot.withArray("orders").add(openOrder("same-client").put("orderId", "same-order")
                .put("instId", "ETH-USDT-SWAP").put("status", "NEEDS_RECONCILIATION")
                .put("conflictReason", "SAME_ORDER_ID_DIFFERENT_SCOPE"));
        when(live.state(OWNER)).thenReturn(state(0));

        var result = safety.orders(OWNER, null, "NEEDS_RECONCILIATION", 100);
        assertEquals(2, result.path("items").size());
        assertEquals(2, result.path("items").findValuesAsText("status").stream()
                .filter("NEEDS_RECONCILIATION"::equals).count());
        assertTrue(result.path("possiblyTruncated").asBoolean());
        assertTrue(result.path("pendingLimitReached").asBoolean());
        assertFalse(result.path("historyLimitReached").asBoolean());
    }

    @Test
    void orderFiltersApplyBeforeLimitSoThe101stRejectedRecordIsNotHidden() {
        for (int index = 0; index < 100; index++) {
            String client = UUID.randomUUID().toString();
            repository.own(sessionModel(), client, NOW.minusSeconds(index));
            repository.saveOrder(sessionModel(), openOrder(client).put("orderId", "filled-" + index)
                    .put("status", "ALLTRADED").put("traded", 1).put("averageFillPrice", 100)
                    .put("updatedAt", NOW.plusSeconds(1000L - index).toString()));
        }
        String rejectedClient = UUID.randomUUID().toString();
        ObjectNode rejectedIntent = mapper.createObjectNode().put("clientOrderId", rejectedClient)
                .put("instId", "ETH-USDT-SWAP").put("direction", "SHORT").put("offset", "OPEN").put("volume", 1);
        repository.recordRejected(sessionModel(), rejectedIntent, "风控拒单");
        jdbc.update("UPDATE quant_live_order_event SET occurred_at=? WHERE client_order_id=?",
                Timestamp.from(NOW.minusSeconds(500)), rejectedClient);
        when(live.state(OWNER)).thenReturn(state(0));

        var firstPage = safety.orders(OWNER, null, null, 100);
        assertEquals(100, firstPage.path("items").size());
        assertEquals(101, firstPage.path("matchedCount").asInt());
        assertEquals(100, firstPage.path("returnedCount").asInt());
        assertTrue(firstPage.path("filteredTruncated").asBoolean());
        assertTrue(firstPage.path("possiblyTruncated").asBoolean());
        assertTrue(firstPage.path("items").findValuesAsText("clientOrderId").stream()
                .noneMatch(rejectedClient::equals));

        var rejected = safety.orders(OWNER, null, "REJECTED", 100);
        assertEquals(1, rejected.path("items").size());
        assertEquals(1, rejected.path("matchedCount").asInt());
        assertEquals(1, rejected.path("returnedCount").asInt());
        assertFalse(rejected.path("filteredTruncated").asBoolean());
        assertFalse(rejected.path("possiblyTruncated").asBoolean());
        JsonNode onlyRejected = rejected.path("items").get(0);
        assertEquals(rejectedClient, onlyRejected.path("clientOrderId").asText());
        assertEquals("ETH-USDT-SWAP", onlyRejected.path("instId").asText());
        assertEquals("REJECTED", onlyRejected.path("status").asText());

        var btc = safety.orders(OWNER, "btc-usdt-swap", null, 100);
        assertEquals(100, btc.path("items").size());
        assertEquals(100, btc.path("matchedCount").asInt());
        assertFalse(btc.path("filteredTruncated").asBoolean(), btc.toString());
        assertFalse(btc.path("possiblyTruncated").asBoolean());

        var ethRejected = safety.orders(OWNER, "ETH-USDT-SWAP", "REJECTED", 100);
        assertEquals(1, ethRejected.path("items").size());
        assertFalse(ethRejected.path("possiblyTruncated").asBoolean());

        var cleared = safety.orders(OWNER, "  ", "", 100);
        assertEquals(101, cleared.path("matchedCount").asInt());
        assertEquals(100, cleared.path("items").size());
        assertTrue(cleared.path("filteredTruncated").asBoolean());
    }

    @Test
    void ordersStayIsolatedByAccount() {
        String otherAccount = UUID.randomUUID().toString();
        String otherSessionId = UUID.randomUUID().toString();
        String otherSymbol = "ETH-USDT-SWAP";
        String otherClient = UUID.randomUUID().toString();
        var otherSession = new QuantLiveModels.Session(otherSessionId, otherAccount, "double-ma", "双均线",
                otherSymbol, "4H", mapper.createObjectNode(), BigDecimal.ONE, new BigDecimal("0.1"), "RUNNING",
                "STOPPED", NOW.minusSeconds(300), NOW, NOW.minusSeconds(300), NOW, "运行中",
                mapper.createObjectNode());
        repository.insert(otherSession);
        repository.own(otherSession, otherClient, NOW);
        repository.saveOrder(otherSession, openOrder(otherClient).put("orderId", "other-order")
                .put("instId", otherSymbol).put("status", "ALLTRADED").put("traded", 1)
                .put("averageFillPrice", 100));
        ObjectNode otherRejected = mapper.createObjectNode().put("clientOrderId", UUID.randomUUID().toString())
                .put("instId", otherSymbol).put("direction", "LONG").put("offset", "OPEN").put("volume", 1);
        repository.recordRejected(otherSession, otherRejected, "风控拒单");
        when(live.state(OWNER)).thenReturn(state(0));
        when(live.state(otherAccount)).thenReturn(new QuantLiveModels.State(List.of(), snapshot, snapshot,
                snapshot.path("connection"), List.of(), 5, NOW));

        var ownerResult = safety.orders(OWNER, null, null, 100);
        assertEquals("DEMO", ownerResult.path("environment").asText());
        assertEquals(OWNER, ownerResult.path("accountId").asText());
        assertEquals(0, ownerResult.path("items").size());

        var otherResult = safety.orders(otherAccount, null, null, 100);
        assertEquals(otherAccount, otherResult.path("accountId").asText());
        assertEquals(2, otherResult.path("items").size());
        assertTrue(otherResult.path("items").findValuesAsText("clientOrderId").stream()
                .anyMatch(otherClient::equals));
        assertTrue(otherResult.path("items").findValuesAsText("clientOrderId").stream()
                .anyMatch(otherRejected.path("clientOrderId").asText()::equals));
    }

    @Test
    void executionEvidenceJoinsOrdersTradesPositionAndBillsAndListsMissingParts() {
        String client = UUID.randomUUID().toString();
        repository.own(sessionModel(), client, NOW);
        ObjectNode order = openOrder(client).put("status", "ALLTRADED").put("traded", 1)
                .put("averageFillPrice", 100);
        repository.saveOrder(sessionModel(), order);
        ObjectNode rejected = mapper.createObjectNode().put("clientOrderId", UUID.randomUUID().toString())
                .put("instId", SYMBOL).put("direction", "LONG").put("offset", "OPEN").put("volume", 1);
        repository.recordRejected(sessionModel(), rejected, "紧急保护已启用");
        snapshot.withArray("trades").addObject().put("tradeId", "open-1").put("billId", "bill-1")
                .put("orderId", "1").put("clientOrderId", client)
                .put("instId", SYMBOL).put("direction", "LONG").put("price", 100).put("volume", 1);
        ((ObjectNode) snapshot.withArray("positions").get(0)).put("volume", 1);
        session = session(1, mapper.createArrayNode().add(order), "MATCHED", false, false, BigDecimal.ONE);
        when(live.state(OWNER)).thenReturn(state(1));
        ObjectNode account = mapper.createObjectNode().put("complete", true).put("billCount", 2)
                .put("environment", "DEMO").put("netRealizedPnl", 1).put("asOf", NOW.toString());
        ObjectNode strategies = mapper.createObjectNode().put("environment", "DEMO")
                .put("complete", true).put("asOf", NOW.toString());
        strategies.putArray("strategies").addObject().put("sessionId", sessionId).put("reconciled", true)
                .put("instId", SYMBOL).put("tradeBillCount", 1).put("netRealizedPnl", 1)
                .put("fundingPnl", 0).put("fundingBillCount", 0).putArray("fundingBillIds");
        when(income.income()).thenReturn(account);
        when(income.strategyIncome()).thenReturn(strategies);

        var evidence = safety.evidence(OWNER, sessionId);
        assertEquals(sessionId, evidence.path("session").path("sessionId").asText());
        assertEquals(SYMBOL, evidence.path("session").path("instId").asText(), evidence.toString());
        assertEquals(2, evidence.path("orders").size());
        assertTrue(evidence.path("orders").findValuesAsText("status").contains("REJECTED"));
        assertTrue(evidence.path("requestIds").toString().contains(rejected.path("clientOrderId").asText()));
        assertEquals(1, evidence.path("trades").size());
        assertTrue(evidence.path("evidenceComplete").asBoolean());
        assertFalse(evidence.path("cycleComplete").asBoolean());
        assertFalse(evidence.path("complete").asBoolean());
        assertEquals("PENDING", evidence.path("closure").path("status").asText());
        assertTrue(texts(evidence.path("closure").path("pending")).contains("EXIT_ORDER_EVIDENCE_MISSING"));
        assertTrue(texts(evidence.path("closure").path("pending")).contains("ATTRIBUTED_POSITION_REMAINING"));
        assertTrue(texts(evidence.path("evidenceIds").path("tradeIds")).contains("open-1"));
        assertTrue(texts(evidence.path("evidenceIds").path("billIds")).contains("bill-1"));
    }

    @Test
    void executionEvidenceRequiresEveryFilledOrderToHaveItsOwnTrade() {
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        ObjectNode firstOrder = openOrder(first).put("orderId", "1").put("status", "ALLTRADED").put("traded", 1);
        ObjectNode secondOrder = openOrder(second).put("orderId", "2").put("status", "ALLTRADED").put("traded", 1);
        repository.own(sessionModel(), first, NOW);
        repository.own(sessionModel(), second, NOW);
        repository.saveOrder(sessionModel(), firstOrder);
        repository.saveOrder(sessionModel(), secondOrder);
        snapshot.withArray("trades").addObject().put("tradeId", "open-1").put("billId", "bill-1")
                .put("orderId", "1").put("clientOrderId", first)
                .put("instId", SYMBOL).put("direction", "LONG").put("price", 100).put("volume", 1);
        session = session(2, mapper.createArrayNode().add(firstOrder).add(secondOrder));
        when(live.state(OWNER)).thenReturn(state(2));
        when(income.income()).thenReturn(mapper.createObjectNode().put("complete", false));
        when(income.strategyIncome()).thenReturn(mapper.createObjectNode().put("reconciled", false));

        var evidence = safety.evidence(OWNER, sessionId);
        assertFalse(evidence.path("evidenceComplete").asBoolean());
        assertFalse(evidence.path("complete").asBoolean());
        assertTrue(texts(evidence.path("missing")).contains("TRADE_EVIDENCE_MISSING"));
        assertEquals(2, evidence.path("orders").size());
        long matchedOrders = 0;
        for (JsonNode order : evidence.path("orders")) {
            if (order.path("tradeEvidenceComplete").asBoolean()) matchedOrders++;
        }
        assertEquals(1, matchedOrders);
    }

    @Test
    void executionEvidenceDistinguishesPartialExitUnfilledReduceOnlyAndCompleteCycle() {
        String client = UUID.randomUUID().toString();
        String exit = UUID.randomUUID().toString();
        ObjectNode opening = openOrder(client).put("status", "ALLTRADED").put("traded", 1);
        repository.own(sessionModel(), client, NOW);
        repository.own(sessionModel(), exit, NOW);
        repository.saveOrder(sessionModel(), opening);
        snapshot.withArray("trades").addObject().put("tradeId", "open-1").put("billId", "bill-1")
                .put("orderId", "1").put("clientOrderId", client)
                .put("instId", SYMBOL).put("direction", "LONG").put("price", 100).put("volume", 1);
        ObjectNode unfilledExit = openOrder(exit).put("orderId", "2").put("direction", "SHORT")
                .put("reduceOnly", true).put("offset", "CLOSE").put("status", "NOTTRADED").put("traded", 0);
        session = session(2, mapper.createArrayNode().add(opening).add(unfilledExit));
        when(live.state(OWNER)).thenReturn(state(2));
        stubIncome(1, true, BigDecimal.ZERO);

        var unfilled = safety.evidence(OWNER, sessionId);
        assertTrue(unfilled.path("evidenceComplete").asBoolean());
        assertFalse(unfilled.path("cycleComplete").asBoolean());
        assertEquals("PENDING", unfilled.path("closure").path("status").asText());
        assertTrue(texts(unfilled.path("closure").path("pending")).contains("EXIT_FILL_EVIDENCE_MISSING"));
        assertTrue(texts(unfilled.path("closure").path("pending")).contains("ORDER_PENDING"));

        ObjectNode partialExit = unfilledExit.deepCopy().put("status", "PARTTRADED").put("traded", 0.5)
                .put("averageFillPrice", 100);
        snapshot.withArray("trades").addObject().put("tradeId", "exit-1").put("billId", "bill-2")
                .put("orderId", "2").put("clientOrderId", exit)
                .put("instId", SYMBOL).put("direction", "SHORT").put("price", 100).put("volume", 0.5);
        ((ObjectNode) snapshot.withArray("positions").get(0)).put("volume", 0.5);
        session = session(2, mapper.createArrayNode().add(opening).add(partialExit),
                "MATCHED", false, false, new BigDecimal("0.5"));
        when(live.state(OWNER)).thenReturn(state(2));
        stubIncome(2, true, BigDecimal.ZERO);

        var partial = safety.evidence(OWNER, sessionId);
        assertTrue(partial.path("evidenceComplete").asBoolean());
        assertFalse(partial.path("cycleComplete").asBoolean());
        assertEquals("PENDING", partial.path("closure").path("status").asText());
        assertTrue(texts(partial.path("closure").path("pending")).contains("ATTRIBUTED_POSITION_REMAINING"));
        assertTrue(texts(partial.path("closure").path("pending")).contains("CLOSE_QUANTITY_MISMATCH"));
        assertTrue(texts(partial.path("closure").path("pending")).contains("ORDER_PENDING"));

        snapshot.withArray("positions").removeAll();
        snapshot.withArray("trades").removeAll();
        snapshot.withArray("trades").addObject().put("tradeId", "open-1").put("billId", "bill-1")
                .put("orderId", "1").put("clientOrderId", client)
                .put("instId", SYMBOL).put("direction", "LONG").put("price", 100).put("volume", 1);
        snapshot.withArray("trades").addObject().put("tradeId", "exit-2").put("billId", "bill-3")
                .put("orderId", "2").put("clientOrderId", exit)
                .put("instId", SYMBOL).put("direction", "SHORT").put("price", 100).put("volume", 1);
        ObjectNode fullExit = unfilledExit.deepCopy().put("status", "ALLTRADED").put("traded", 1)
                .put("averageFillPrice", 100);
        session = session(2, mapper.createArrayNode().add(opening).add(fullExit), "MATCHED", true, true, BigDecimal.ZERO);
        when(live.state(OWNER)).thenReturn(state(2));
        stubIncome(2, true, BigDecimal.ZERO);

        var complete = safety.evidence(OWNER, sessionId);
        assertTrue(complete.path("evidenceComplete").asBoolean(), complete.toString());
        assertTrue(complete.path("cycleComplete").asBoolean());
        assertTrue(complete.path("complete").asBoolean());
        assertEquals("COMPLETE", complete.path("closure").path("status").asText());
        assertEquals(0, complete.path("missing").size());
        assertEquals(0, BigDecimal.ONE.compareTo(complete.path("closure").path("openingFilledVolume").decimalValue()));
        assertEquals(0, BigDecimal.ONE.compareTo(complete.path("closure").path("exitFilledVolume").decimalValue()));
        assertEquals("NONE_OCCURRED", complete.path("funding").path("status").asText());
        assertEquals(1, complete.path("exitOrders").size());
    }

    @Test
    void executionEvidenceDoesNotClaimClosureWhenOneAttributableBillIsMissing() {
        String client = UUID.randomUUID().toString();
        String exit = UUID.randomUUID().toString();
        ObjectNode opening = openOrder(client).put("status", "ALLTRADED").put("traded", 1);
        ObjectNode closing = openOrder(exit).put("orderId", "2").put("direction", "SHORT")
                .put("reduceOnly", true).put("offset", "CLOSE").put("status", "ALLTRADED")
                .put("traded", 1).put("averageFillPrice", 100);
        repository.own(sessionModel(), client, NOW);
        repository.own(sessionModel(), exit, NOW);
        snapshot.withArray("positions").removeAll();
        snapshot.withArray("trades").addObject().put("tradeId", "open-1").put("billId", "bill-1")
                .put("orderId", "1").put("clientOrderId", client)
                .put("instId", SYMBOL).put("direction", "LONG").put("price", 100).put("volume", 1);
        snapshot.withArray("trades").addObject().put("tradeId", "exit-1")
                .put("orderId", "2").put("clientOrderId", exit)
                .put("instId", SYMBOL).put("direction", "SHORT").put("price", 100).put("volume", 1);
        session = session(2, mapper.createArrayNode().add(opening).add(closing), "MATCHED", true, true, BigDecimal.ZERO);
        when(live.state(OWNER)).thenReturn(state(2));
        stubIncome(2, true, BigDecimal.ZERO);

        var evidence = safety.evidence(OWNER, sessionId);
        assertFalse(evidence.path("evidenceComplete").asBoolean());
        assertFalse(evidence.path("cycleComplete").asBoolean());
        assertEquals("PENDING", evidence.path("closure").path("status").asText());
        assertTrue(texts(evidence.path("missing")).contains("BILL_ID_MISSING"));
        assertFalse(evidence.path("bills").path("complete").asBoolean());
    }

    @Test
    void executionEvidenceSeparatesRejectedOnlyAndNoEvidenceCases() {
        ObjectNode rejectedIntent = mapper.createObjectNode().put("clientOrderId", UUID.randomUUID().toString())
                .put("instId", SYMBOL).put("direction", "LONG").put("offset", "OPEN").put("volume", 1);
        repository.recordRejected(sessionModel(), rejectedIntent, "紧急保护已启用");
        when(live.state(OWNER)).thenReturn(state(0));
        stubIncome(0, true, BigDecimal.ZERO);

        var rejected = safety.evidence(OWNER, sessionId);
        assertTrue(rejected.path("evidenceComplete").asBoolean());
        assertEquals("REJECTED", rejected.path("closure").path("status").asText());
        assertFalse(rejected.path("cycleComplete").asBoolean());
        assertTrue(texts(rejected.path("evidenceIds").path("requestIds"))
                .contains(rejectedIntent.path("clientOrderId").asText()));
        assertEquals("NONE_OCCURRED", rejected.path("funding").path("status").asText());

        jdbc.update("DELETE FROM quant_live_order_event");
        jdbc.update("DELETE FROM quant_live_order");
        snapshot.withObject("connection").put("connected", false);
        session = session(0, mapper.createArrayNode(), "UNAVAILABLE");
        when(live.state(OWNER)).thenReturn(state(0));
        var empty = safety.evidence(OWNER, sessionId);
        assertEquals("NO_EVIDENCE", empty.path("closure").path("status").asText());
        assertFalse(empty.path("evidenceComplete").asBoolean());
        assertFalse(empty.path("cycleComplete").asBoolean());
    }

    @Test
    void executionEvidenceDistinguishesMissingFundingFromExplicitlyAttributedFunding() {
        String client = UUID.randomUUID().toString();
        ObjectNode opening = openOrder(client).put("status", "ALLTRADED").put("traded", 1);
        repository.own(sessionModel(), client, NOW);
        snapshot.withArray("trades").addObject().put("tradeId", "open-1").put("billId", "bill-1")
                .put("orderId", "1").put("clientOrderId", client)
                .put("instId", SYMBOL).put("direction", "LONG").put("price", 100).put("volume", 1);
        session = session(1, mapper.createArrayNode().add(opening));
        when(live.state(OWNER)).thenReturn(state(1));
        stubIncome(1, true, null);

        var missing = safety.evidence(OWNER, sessionId);
        assertEquals("MISSING", missing.path("funding").path("status").asText());
        assertTrue(missing.path("funding").path("pnl").isNull());
        assertTrue(texts(missing.path("missing")).contains("FUNDING_EVIDENCE_MISSING"));

        stubIncome(1, true, new BigDecimal("-0.25"));
        var attributed = safety.evidence(OWNER, sessionId);
        assertEquals("ATTRIBUTED", attributed.path("funding").path("status").asText());
        assertEquals(1, attributed.path("funding").path("billCount").asInt());
        assertEquals(new BigDecimal("-0.25"), attributed.path("funding").path("pnl").decimalValue());
        assertTrue(texts(attributed.path("evidenceIds").path("fundingBillIds")).contains("funding-1"));
    }

    @Test
    void demoAvailableRatioBlocksEvenWhenAbsoluteBufferIsStillAboveSixty() {
        snapshot.withObject("account").put("equity", 500).put("available", 100);
        when(live.state(OWNER)).thenReturn(state(0));

        var risk = safety.risk(OWNER);
        assertEquals("BLOCKED", risk.path("status").asText());
        assertEquals(0, new BigDecimal("0.2").compareTo(
                risk.path("account").path("availableBufferRatio").decimalValue()));
        assertEquals(60, risk.path("budget").path("minimumAvailableBufferUsdt").asInt());
        assertTrue(risk.path("blockers").findValuesAsText("code").contains("AVAILABLE_BUFFER_BELOW_MINIMUM"));
    }

    @Test
    void staleAccountMarketAndReconciliationSnapshotsBlockAndExposeNestedLimits() {
        Instant staleAt = NOW.minusSeconds(70);
        var check = new QuantLiveModels.ReconciliationData("MATCHED", BigDecimal.valueOf(2),
                BigDecimal.valueOf(2), BigDecimal.ZERO, "一致", staleAt, false, "ACCOUNT_INSTRUMENT",
                BigDecimal.valueOf(2), false);
        var staleSession = new QuantLiveModels.SessionData(sessionId, "double-ma", "双均线", SYMBOL, "4H",
                mapper.createObjectNode(), BigDecimal.ONE, new BigDecimal("0.1"), "RUNNING",
                NOW.minusSeconds(300), NOW.minusSeconds(5), NOW.minusSeconds(300), staleAt,
                "运行中", mapper.createObjectNode(), mapper.getNodeFactory().numberNode(2),
                mapper.createArrayNode(), new java.util.ArrayList<>(),
                mapper.createArrayNode(), check);
        when(live.state(OWNER)).thenReturn(new QuantLiveModels.State(List.of(staleSession), snapshot, snapshot,
                snapshot.path("connection"), List.of(mapper.createObjectNode().put("instId", SYMBOL).put("ctVal", "0.01")),
                5, staleAt));

        var risk = safety.risk(OWNER);
        assertEquals("BLOCKED", risk.path("status").asText());
        var codes = risk.path("blockers").findValuesAsText("code");
        assertTrue(codes.contains("ACCOUNT_SNAPSHOT_STALE"));
        assertTrue(codes.contains("MARKET_DATA_STALE"));
        assertTrue(codes.contains("RECONCILIATION_STALE"));
        assertEquals(30, risk.path("freshness").path("limits").path("marketStaleSeconds").asInt());
        assertEquals(65, risk.path("freshness").path("limits").path("accountMaxAgeSeconds").asInt());
        assertEquals(65, risk.path("freshness").path("limits").path("reconciliationMaxAgeSeconds").asInt());
    }

    @Test
    void externalOrderAndDisconnectedSnapshotRequireUnknownRatherThanZeroExposure() {
        snapshot.withArray("orders").add(openOrder(UUID.randomUUID().toString()));
        when(live.state(OWNER)).thenReturn(state(0));
        var external = safety.risk(OWNER);
        assertEquals("BLOCKED", external.path("status").asText());
        assertTrue(external.path("blockers").findValuesAsText("code").contains("EXTERNAL_ORDER"));

        snapshot.withArray("orders").removeAll();
        snapshot.withObject("connection").put("connected", false);
        var disconnected = safety.risk(OWNER);
        assertEquals("UNKNOWN", disconnected.path("status").asText());
        assertTrue(disconnected.path("exposure").path("unknown").asBoolean());
        assertTrue(disconnected.path("exposure").path("grossRiskUsdt").isNull());
        assertTrue(disconnected.path("blockers").findValuesAsText("code").contains("ACCOUNT_DISCONNECTED"));
    }

    @Test
    void evidenceMarksMissingExecutionPartsInsteadOfPretendingComplete() {
        snapshot.withObject("connection").put("connected", false);
        session = session(0, mapper.createArrayNode(), "UNAVAILABLE");
        when(live.state(OWNER)).thenReturn(state(0));
        when(income.income()).thenReturn(mapper.createObjectNode().put("complete", false).put("billCount", 0));
        when(income.strategyIncome()).thenReturn(mapper.createObjectNode().put("complete", false)
                .set("strategies", mapper.createArrayNode()));

        var evidence = safety.evidence(OWNER, sessionId);
        assertFalse(evidence.path("complete").asBoolean());
        assertFalse(evidence.path("bills").path("complete").asBoolean());
        var missing = new java.util.ArrayList<String>();
        evidence.path("missing").forEach(item -> missing.add(item.asText()));
        assertTrue(missing.contains("ACCOUNT_SNAPSHOT_MISSING"));
        assertTrue(missing.contains("POSITION_RECONCILIATION_INCOMPLETE"));
        assertTrue(missing.contains("NO_ORDER_EVIDENCE"));
        assertTrue(missing.contains("BILLS_INCOMPLETE"));
        assertTrue(missing.contains("STRATEGY_INCOME_UNRECONCILED"));
    }

    @Test
    void demoAndRealAlertsAndProtectionUseSeparateTables() {
        var realRepo = new QuantLiveRepository(jdbc, mapper, new QuantLiveSchema(jdbc), OkxTradingEnvironment.REAL);
        snapshot.withObject("account").put("available", 50);
        when(live.state(OWNER)).thenReturn(state(0));

        safety.risk(OWNER);
        assertEquals(1, repository.unresolvedAlerts(OWNER).size());
        assertTrue(realRepo.unresolvedAlerts(OWNER).isEmpty());
        repository.activateProtection(OWNER, "模拟保护", mapper.createArrayNode(), "demo-preview",
                "demo-digest", "operator", false, mapper.createObjectNode(), NOW);
        assertTrue(repository.protection(OWNER).active());
        assertFalse(realRepo.protection(OWNER).active());

        realRepo.activateProtection(OWNER, "实盘保护", mapper.createArrayNode(), "real-preview",
                "real-digest", "operator", false, mapper.createObjectNode(), NOW);
        realRepo.insertAlert(OWNER, "REAL_ONLY|ACCOUNT", "REAL_ONLY", "ERROR", "仅实盘",
                mapper.createObjectNode(), NOW, -1L);
        assertTrue(repository.protection(OWNER).active());
        assertTrue(realRepo.protection(OWNER).active());
        assertEquals(1, repository.unresolvedAlerts(OWNER).size());
        assertEquals(1, realRepo.unresolvedAlerts(OWNER).size());
        assertEquals("REAL_ONLY", realRepo.unresolvedAlerts(OWNER).getFirst().code());
    }

    @Test
    void unreadableRiskSnapshotDoesNotResolveExistingFaultAlerts() {
        snapshot.withObject("account").put("available", 50);
        when(live.state(OWNER)).thenReturn(state(0));
        safety.risk(OWNER);
        long alertId = safety.alerts(OWNER, "ACTIVE", null, 20).path("items").get(0).path("id").asLong();

        when(live.state(OWNER)).thenThrow(new IllegalStateException("snapshot unavailable"));
        var unknown = safety.risk(OWNER);

        assertEquals("UNKNOWN", unknown.path("status").asText());
        assertEquals(2, unknown.path("alerts").size());
        var prior = find(unknown.path("alerts"), "id", String.valueOf(alertId));
        assertEquals("ACTIVE", prior.path("status").asText());
        assertTrue(prior.path("resolvedAt").isNull());
        assertTrue(unknown.path("alerts").findValuesAsText("code").contains("RISK_SNAPSHOT_UNAVAILABLE"));
    }

    @Test
    void springWiresBothEnvironmentSafetyStacksWithIndependentRepositories() {
        QuantLiveService demoLive = mock(QuantLiveService.class), realLive = mock(QuantLiveService.class);
        QuantLiveRepository demoRepo = mock(QuantLiveRepository.class), realRepo = mock(QuantLiveRepository.class);
        QuantIncomeService demoIncome = mock(QuantIncomeService.class), realIncome = mock(QuantIncomeService.class);
        new ApplicationContextRunner()
                .withUserConfiguration(QuantSafetyConfiguration.class)
                .withBean("quantLiveService", QuantLiveService.class, () -> demoLive)
                .withBean("quantRealLiveService", QuantLiveService.class, () -> realLive)
                .withBean("quantLiveRepository", QuantLiveRepository.class, () -> demoRepo)
                .withBean("quantRealRepository", QuantLiveRepository.class, () -> realRepo)
                .withBean("quantIncomeService", QuantIncomeService.class, () -> demoIncome)
                .withBean("quantRealIncomeService", QuantIncomeService.class, () -> realIncome)
                .withBean(OKXDemoGateway.class, () -> mock(OKXDemoGateway.class))
                .withBean("quantRealGateway", OkxTradingGateway.class, () -> mock(OkxTradingGateway.class))
                .withBean(ObjectMapper.class, () -> mapper)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean("quantDemoEmergencyService"));
                    assertNotNull(context.getBean("quantRealEmergencyService"));
                    assertNotNull(context.getBean("quantDemoSafetyService"));
                    assertNotNull(context.getBean("quantRealSafetyService"));
                    assertEquals(OkxTradingEnvironment.DEMO,
                            ((QuantRiskAdmission) context.getBean("quantDemoRiskAdmission")).environment());
                    assertEquals(OkxTradingEnvironment.REAL,
                            ((QuantRiskAdmission) context.getBean("quantRealRiskAdmission")).environment());
                });
    }

    private ObjectNode baseSnapshot() {
        ObjectNode value = mapper.createObjectNode();
        value.putObject("connection").put("connected", true).put("environment", "DEMO");
        value.putObject("account").put("equity", 200).put("available", 150).put("frozen", 50)
                .put("unrealizedPnl", 0);
        value.putArray("positions").addObject().put("instId", SYMBOL).put("volume", 2)
                .put("lastPrice", 100).put("marginMode", "isolated").put("posSide", "net");
        value.putArray("orders");
        value.putArray("trades");
        return value;
    }

    private JsonNode spec(String ctVal, String ctMult) {
        return mapper.createObjectNode().put("instId", SYMBOL).put("ctVal", ctVal).put("ctMult", ctMult);
    }

    private QuantLiveModels.State stateWithSpec(String ctVal, String ctMult) {
        return new QuantLiveModels.State(List.of(session), snapshot, snapshot, snapshot.path("connection"),
                List.of(spec(ctVal, ctMult)), 5, NOW);
    }

    private ObjectNode openOrder(String client) {
        return mapper.createObjectNode().put("orderId", "1").put("clientOrderId", client)
                .put("instId", SYMBOL).put("direction", "LONG").put("type", "LIMIT")
                .put("status", "NOTTRADED").put("price", 100).put("averageFillPrice", 0)
                .put("volume", 1).put("traded", 0).put("reduceOnly", false).put("offset", "OPEN")
                .put("sessionId", sessionId).put("createdAt", NOW.toString()).put("updatedAt", NOW.toString());
    }

    private QuantLiveModels.SessionData session(int orders, JsonNode orderArray) {
        return session(orders, orderArray, "MATCHED");
    }

    private QuantLiveModels.SessionData session(int orders) {
        return session(orders, mapper.createArrayNode(), "MATCHED");
    }

    private QuantLiveModels.SessionData session(int orders, JsonNode orderArray, String reconciliationStatus) {
        return session(orders, orderArray, reconciliationStatus, false, null, BigDecimal.valueOf(2));
    }

    private QuantLiveModels.SessionData session(int orders, JsonNode orderArray, String reconciliationStatus,
            boolean exchangeFlat, Boolean recordedExchangeFlat, BigDecimal remainingContracts) {
        BigDecimal actual = exchangeFlat ? BigDecimal.ZERO : BigDecimal.valueOf(2);
        var check = new QuantLiveModels.ReconciliationData(reconciliationStatus, actual,
                remainingContracts.signum() == 0 ? actual : BigDecimal.valueOf(2),
                BigDecimal.ZERO, "一致", NOW, false, "ACCOUNT_INSTRUMENT",
                remainingContracts, recordedExchangeFlat);
        List<JsonNode> orderList = new java.util.ArrayList<>();
        orderArray.forEach(orderList::add);
        return new QuantLiveModels.SessionData(sessionId, "double-ma", "双均线", SYMBOL, "4H",
                mapper.createObjectNode(), BigDecimal.ONE, new BigDecimal("0.1"), "RUNNING",
                NOW.minusSeconds(300), NOW.minusSeconds(5), NOW.minusSeconds(300), NOW.minusSeconds(5),
                "运行中", mapper.createObjectNode(), mapper.getNodeFactory().numberNode(2),
                mapper.createArrayNode(), orderList, mapper.createArrayNode(), check);
    }

    private QuantLiveModels.Session sessionModel() {
        return new QuantLiveModels.Session(sessionId, OWNER, "double-ma", "双均线", SYMBOL, "4H",
                mapper.createObjectNode(), BigDecimal.ONE, new BigDecimal("0.1"), "RUNNING", "STOPPED",
                NOW.minusSeconds(300), NOW, NOW.minusSeconds(300), NOW, "运行中", mapper.createObjectNode());
    }

    private QuantLiveModels.State state(int orderCount) {
        List<JsonNode> instruments = List.of(mapper.createObjectNode().put("instId", SYMBOL)
                .put("ctVal", "0.01").put("tickSz", "0.1"));
        return new QuantLiveModels.State(List.of(session), snapshot, snapshot, snapshot.path("connection"),
                instruments, 5, NOW);
    }

    private JsonNode find(JsonNode rows, String field, String value) {
        for (JsonNode row : rows) if (value.equals(row.path(field).asText())) return row;
        fail("Missing row for " + value);
        return mapper.nullNode();
    }

    private List<String> texts(JsonNode rows) {
        List<String> values = new java.util.ArrayList<>();
        rows.forEach(row -> values.add(row.asText()));
        return values;
    }

    private void stubIncome(int tradeBillCount, boolean complete, BigDecimal fundingPnl) {
        ObjectNode account = mapper.createObjectNode().put("complete", complete)
                .put("environment", "DEMO").put("billCount", tradeBillCount);
        ObjectNode strategies = mapper.createObjectNode().put("environment", "DEMO")
                .put("complete", complete).put("asOf", NOW.toString());
        ObjectNode row = strategies.putArray("strategies").addObject().put("sessionId", sessionId)
                .put("instId", SYMBOL).put("reconciled", complete).put("tradeBillCount", tradeBillCount);
        if (fundingPnl == null) {
            row.putNull("fundingPnl").putNull("fundingBillCount").putArray("fundingBillIds");
        } else {
            row.put("fundingPnl", fundingPnl);
            row.put("fundingBillCount", fundingPnl.signum() == 0 ? 0 : 1);
            var ids = row.putArray("fundingBillIds");
            if (fundingPnl.signum() != 0) ids.add("funding-1");
        }
        when(income.income()).thenReturn(account);
        when(income.strategyIncome()).thenReturn(strategies);
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
