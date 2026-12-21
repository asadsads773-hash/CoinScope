package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class QuantForwardValidationServiceTest {
    private static final String ACCOUNT = "OKX-DEMO-UID";
    private static final Instant NOW = Instant.parse("2026-12-19T00:00:00Z");
    private static final String SESSION_ID = "22222222-2222-2222-2222-222222222222";
    private static final String VERSION_ID = "33333333-3333-3333-3333-333333333333";

    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager transactions;
    private MutableClock clock;
    private QuantLiveRepository repository;
    private QuantIncomeCalendarStore ledger;
    private QuantForwardValidationStore store;
    private QuantStrategyLifecycleRepository lifecycle;
    private QuantForwardValidationProperties properties;
    private StubGateway gateway;
    private QuantForwardValidationService service;
    private String strategyDigest;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:forward-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
        new QuantLiveSchema(jdbc).initialize();
        new QuantIncomeCalendarSchema(jdbc).initialize();
        new QuantStrategyLifecycleSchema(jdbc).initialize();
        new QuantForwardValidationSchema(jdbc).initialize();
        clock = new MutableClock(NOW);
        repository = new QuantLiveRepository(jdbc, mapper, new QuantLiveSchema(jdbc),
                OkxTradingEnvironment.DEMO);
        ledger = new QuantIncomeCalendarStore(jdbc, mapper, transactions,
                OkxTradingEnvironment.DEMO);
        store = new QuantForwardValidationStore(jdbc, mapper, OkxTradingEnvironment.DEMO,
                transactions);
        lifecycle = new QuantStrategyLifecycleRepository(jdbc);
        properties = new QuantForwardValidationProperties();
        properties.setReadEnabled(true);
        properties.setFreezeEnabled(true);
        properties.setSamplingEnabled(true);
        properties.setSamplePageSize(2);
        properties.setSampleDelayMs(1_000);
        gateway = new StubGateway(mapper);
        QuantLiveModels.Session session = session(NOW.minusSeconds(600), parameters());
        strategyDigest = strategyDigest(session);
        repository.insert(session);
        service = newService();
    }

    @Test
    void freezeRequiresAuthoritativeLifecycleBindingAndFrozenVersion() {
        ResponseStatusException unbound = assertThrows(ResponseStatusException.class,
                () -> service.freeze(freezeRequest(NOW), "operator-a"));
        assertEquals(HttpStatus.CONFLICT, unbound.getStatusCode());

        bindVersion();
        sync(NOW.minusSeconds(60), NOW);
        ObjectNode frozen = (ObjectNode) service.freeze(freezeRequest(NOW), "operator-a");

        assertEquals(VERSION_ID, frozen.at("/strategy/lifecycleVersionId").asText());
        assertEquals(strategyDigest, frozen.at("/strategy/strategyDigest").asText());
        assertEquals("VERIFIED", frozen.at("/strategy/identityStatus").asText());
        assertEquals("SEALED", frozen.at("/baseline/status").asText());
        assertEquals(0, frozen.at("/metrics/closedTradeCount").asInt());
        assertFalse(frozen.path("passed").asBoolean(true));
    }

    @Test
    void orderVersionIsCapturedAtOwnershipAndNeverBackfilled() {
        QuantLiveModels.Session session = repository.find(ACCOUNT, SESSION_ID).orElseThrow();
        repository.own(session, "before-bind", NOW.minusSeconds(30));
        repository.saveOrder(session, order("before-bind", "before-order", "LONG", false));
        bindVersion();
        repository.own(session, "after-bind", NOW.plusSeconds(5));
        repository.saveOrder(session, order("after-bind", "after-order", "LONG", false));

        var rows = store.accountOrders(ACCOUNT);
        var before = rows.stream().filter(row -> "before-bind".equals(row.clientOrderId())).findFirst();
        var after = rows.stream().filter(row -> "after-bind".equals(row.clientOrderId())).findFirst();
        assertTrue(before.isPresent());
        assertNull(before.get().lifecycleVersionId());
        assertTrue(after.isPresent());
        assertEquals(VERSION_ID, after.get().lifecycleVersionId());
        assertEquals(strategyDigest, after.get().strategyDigest());
    }

    @Test
    void samplePersistsFillAndIsIdempotentForSameSamplingKey() {
        bindVersion();
        sync(NOW.minusSeconds(60), NOW);
        ObjectNode frozen = (ObjectNode) service.freeze(freezeRequest(NOW), "operator");
        String observationId = frozen.path("observationId").asText();
        clock.set(NOW.plusSeconds(10));
        postStartOrderAndFill();

        ObjectNode first = (ObjectNode) service.sample(observationId);
        ObjectNode second = (ObjectNode) service.sample(observationId);

        assertEquals(1, first.at("/metrics/matchedFillCount").asInt());
        assertEquals(1, first.at("/metrics/openingBillCount").asInt());
        assertEquals(0, first.at("/metrics/closedTradeCount").asInt());
        assertEquals(1, first.path("samples").size());
        assertEquals(1, second.path("samples").size());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM quant_forward_observation_sample", Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM quant_forward_fill", Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM quant_forward_session_event WHERE event_type='SAMPLING_FAULT'",
                Integer.class));
    }

    @Test
    void futureStartFreezesBaselineAtStartAndLatePreStartOrderFails() {
        bindVersion();
        Instant start = NOW.plusSeconds(60);
        ObjectNode frozen = (ObjectNode) service.freeze(freezeRequest(start), "operator");
        String observationId = frozen.path("observationId").asText();
        assertEquals("WAITING_FOR_START", frozen.at("/baseline/status").asText());

        clock.set(NOW.plusSeconds(70));
        gateway.positions.addObject().put("instId", "BTC-USDT-SWAP").put("posSide", "LONG")
                .put("volume", 1).put("averagePrice", 100);
        gateway.pending.addObject().put("orderId", "pending-1")
                .put("clientOrderId", "11111111-1111-1111-1111-111111111111")
                .put("instId", "BTC-USDT-SWAP").put("status", "NOTTRADED")
                .put("volume", 1).put("traded", 0);
        sync(NOW, clock.instant());
        ObjectNode sampled = (ObjectNode) service.sample(observationId);
        assertEquals("SEALED", sampled.at("/baseline/status").asText());
        assertEquals(1, sampled.at("/baseline/preStartPositionCount").asInt());
        assertEquals(1, sampled.at("/baseline/preStartPendingOrderCount").asInt());

        QuantLiveModels.Session session = repository.find(ACCOUNT, SESSION_ID).orElseThrow();
        repository.own(session, "late-prestart", NOW.plusSeconds(50));
        repository.saveOrder(session, order("late-prestart", "late-order", "LONG", false));
        ObjectNode report = (ObjectNode) service.report(observationId);
        assertTrue(report.path("integrityFailures").toString()
                .contains("BASELINE_ORDER_COUNT_CHANGED_AFTER_FREEZE"));
        assertFalse(report.path("passed").asBoolean(true));
    }

    @Test
    void dueSamplerTraversesMoreThanPageSizeAndPersistsFaultEvents() {
        bindVersion();
        for (int index = 0; index < 5; index++) {
            Instant start = NOW.minusSeconds(200 - index * 10L);
            store.insertObservation(observation("due-" + index, start, null),
                    "{}");
        }
        sync(NOW.minusSeconds(300), NOW);
        gateway.fillHistoryFailure = true;

        clock.set(NOW);
        service.sampleDue();

        assertEquals(5, jdbc.queryForObject(
                "SELECT COUNT(*) FROM quant_forward_observation_sample", Integer.class));
        assertEquals(5, jdbc.queryForObject("""
                SELECT COUNT(DISTINCT observation_id) FROM quant_forward_session_event
                WHERE event_type='SAMPLING_FAULT'
                """, Integer.class));
        assertEquals(5, jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_forward_observation
                WHERE last_sampled_at IS NOT NULL
                """, Integer.class));
    }

    @Test
    void duePaginationIsAccountIsolatedAndExcludesFutureRows() {
        bindVersion();
        store.insertObservation(observation("a-early", NOW.minusSeconds(300), ACCOUNT), "{}");
        store.insertObservation(observation("a-late", NOW.minusSeconds(200), ACCOUNT), "{}");
        store.insertObservation(observation("b-early", NOW.minusSeconds(100), "account-b"), "{}");
        store.insertObservation(observation("future", NOW.plusSeconds(60), ACCOUNT), "{}");

        var first = store.dueObservations(ACCOUNT, NOW, NOW, null, null, null, 1);
        var second = store.dueObservations(ACCOUNT, NOW, NOW, first.getFirst().cursorTime(),
                first.getFirst().observation().accountId(),
                first.getFirst().observation().observationId(), 1);
        assertTrue(first.stream().allMatch(item -> ACCOUNT.equals(item.observation().accountId())));
        assertTrue(second.stream().allMatch(item -> ACCOUNT.equals(item.observation().accountId())));
        assertTrue(first.stream().noneMatch(item -> "future".equals(item.observation().observationId())));
        assertTrue(second.stream().noneMatch(item -> "future".equals(item.observation().observationId())));
        assertEquals(2, first.size() + second.size());

        var all = store.dueObservations(null, NOW, NOW, null, null, null, 20);
        assertEquals(3, all.size());
        assertEquals("account-b", all.stream()
                .filter(item -> "b-early".equals(item.observation().observationId()))
                .findFirst().orElseThrow().observation().accountId());
    }

    @Test
    void sealedResultIsImmutableAndReadableBy28WithoutTradingMutation() {
        Instant start = NOW.minusSeconds(1_000);
        QuantForwardValidation.Observation observation = observation("sealed-obs", start, ACCOUNT);
        store.insertObservation(observation, "{}");
        QuantForwardValidationStore.SealedResult sealed = sealed("44".repeat(16),
                "sealed-obs", start.plusSeconds(90L * 86_400L), "PASSED");
        store.insertSealedResult(sealed);
        assertThrows(ResponseStatusException.class, () -> store.insertSealedResult(
                sealed("55".repeat(16), "sealed-obs", start.plusSeconds(90L * 86_400L),
                        "FAILED")));

        ObjectNode lookup = (ObjectNode) service.sealedResult(sealed.resultId());
        assertEquals("FORWARD_SEALED_RESULT", lookup.path("scope").asText());
        assertTrue(lookup.path("readOnly").asBoolean());
        assertEquals(sealed.resultId(), lookup.at("/acceptance/acceptanceId").asText());
        assertFalse(lookup.path("liveTradingEnabled").asBoolean(false));

        ObjectNode report = (ObjectNode) service.report("sealed-obs");
        assertEquals(sealed.resultId(), report.at("/sealedResult/acceptanceId").asText());
        assertTrue(report.path("historicalPassed").asBoolean());
        assertFalse(report.path("passed").asBoolean(true));
        assertEquals("UNKNOWN", report.at("/currentHealth/status").asText());
    }

    @Test
    void completeWindowSealsPassedEvidenceAndCanBeLookedUpByAcceptanceId() {
        Instant start = NOW.minusSeconds(91L * 86_400L);
        Instant requiredEnd = start.plusSeconds(90L * 86_400L);
        bindVersion();
        jdbc.update("DELETE FROM quant_forward_session_event");
        jdbc.update("UPDATE quant_strategy_lifecycle_session SET bound_at_ms=?",
                start.minusSeconds(1_000).toEpochMilli());
        jdbc.update("UPDATE quant_strategy_version SET frozen_at_ms=?",
                start.minusSeconds(2_000).toEpochMilli());
        QuantForwardValidation.Observation observation = observation("seal-obs", start, ACCOUNT);
        QuantForwardValidation.Criteria criteria = new QuantForwardValidation.Criteria(90, 20,
                BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("100"), 86_400);
        observation = new QuantForwardValidation.Observation(observation.observationId(), "DEMO",
                ACCOUNT, SESSION_ID, VERSION_ID, strategyDigest, "f".repeat(64),
                start.minusSeconds(1_000).toEpochMilli(), "double-ma", "双均线",
                "BTC-USDT-SWAP", "4H", strategyDigest, start, start.minusSeconds(60), "test",
                criteria, QuantForwardValidation.criteriaDigest(criteria),
                QuantForwardValidation.EVIDENCE_MODEL_VERSION, null);
        store.insertObservation(observation, "{}");
        String emptyDigest = QuantForwardValidation.sha256("SEAL_EMPTY");
        String baselineOrderDigest = QuantForwardValidationStore.baselineOrderDigest(
                List.of(), SESSION_ID, start);
        QuantForwardValidation.Baseline baseline = new QuantForwardValidation.Baseline(start,
                List.of(), QuantForwardValidationStore.digestPositions(List.of()), "[]", 0,
                baselineOrderDigest, 0, emptyDigest, "[]", "COMPLETE", start, NOW,
                QuantForwardValidation.billSetDigest(List.of(), start), emptyDigest);
        store.insertBaseline(observation.observationId(), baseline);

        List<QuantForwardValidation.Fill> fills = new java.util.ArrayList<>();
        ArrayNode billRows = mapper.createArrayNode();
        QuantLiveModels.Session session = repository.find(ACCOUNT, SESSION_ID).orElseThrow();
        int sequence = 0;
        for (int index = 0; index < 20; index++) {
            Instant opened = start.plusSeconds(100 + index * 20L);
            String openClient = "seal-open-" + index;
            String closeClient = "seal-close-" + index;
            repository.own(session, openClient, opened.minusSeconds(1));
            repository.saveOrder(session, order(openClient, "seal-open-order-" + index, "LONG", false));
            repository.own(session, closeClient, opened.plusSeconds(4));
            repository.saveOrder(session, order(closeClient, "seal-close-order-" + index,
                    "LONG", true));
            String openTrade = "seal-trade-" + sequence;
            String openBill = String.valueOf(810000 + sequence++);
            String closeTrade = "seal-trade-" + sequence;
            String closeBill = String.valueOf(810000 + sequence++);
            fills.add(new QuantForwardValidation.Fill("DEMO", ACCOUNT, openTrade, openBill,
                    "seal-open-order-" + index, openClient, "BTC-USDT-SWAP", "BUY", "LONG",
                    BigDecimal.ONE, new BigDecimal("100"), BigDecimal.ZERO, "USDT",
                    BigDecimal.ZERO, opened));
            fills.add(new QuantForwardValidation.Fill("DEMO", ACCOUNT, closeTrade, closeBill,
                    "seal-close-order-" + index, closeClient, "BTC-USDT-SWAP", "SELL", "LONG",
                    BigDecimal.ONE, new BigDecimal("100"), BigDecimal.ZERO, "USDT",
                    new BigDecimal("3"), opened.plusSeconds(5)));
            gateway.fills.add(normalizedFill(openTrade, openBill, "seal-open-order-" + index,
                    openClient, "BUY", "LONG", "0", opened));
            gateway.fills.add(normalizedFill(closeTrade, closeBill, "seal-close-order-" + index,
                    closeClient, "SELL", "LONG", "3", opened.plusSeconds(5)));
            billRows.add(bill(openBill, opened, "seal-open-order-" + index, openClient,
                    openTrade, "0", "0", "3"));
            billRows.add(bill(closeBill, opened.plusSeconds(5), "seal-close-order-" + index,
                    closeClient, closeTrade, "3", "0", "5"));
        }
        ledger.beginOrResume(ACCOUNT, start.toEpochMilli(), NOW.toEpochMilli(), NOW);
        ledger.applyPage(ACCOUNT, "DONE", null, billRows, NOW);

        for (int day = 0; day <= 90; day++) {
            Instant sampledAt = start.plusSeconds(day * 86_400L);
            QuantForwardValidation.Sample sample = seededSample(observation, sampledAt,
                    "seed-" + day, fills, List.of());
            store.commitSample(observation.observationId(), null, day == 0 ? fills : List.of(),
                    sample);
        }

        clock.set(NOW);
        ObjectNode report = (ObjectNode) service.sample(observation.observationId());
        assertEquals(20, report.at("/metrics/closedTradeCount").asInt());
        assertEquals(0, new BigDecimal("60").compareTo(
                report.at("/sealedResult/netProfitUsdt").decimalValue()));
        assertEquals("PASSED", report.at("/sealedResult/conclusion").asText());
        assertTrue(report.path("passed").asBoolean());
        assertTrue(report.path("sealedResult").isObject());
        String resultId = report.at("/sealedResult/acceptanceId").asText();
        ObjectNode lookup = (ObjectNode) service.sealedResult(resultId);
        assertEquals(resultId, lookup.at("/acceptance/acceptanceId").asText());
        assertEquals(20, lookup.at("/acceptance/closedRoundTripCount").asInt());
        assertEquals(requiredEnd.plusSeconds(86_400).toString(),
                report.at("/sealedResult/windowEndAt").asText());
    }

    @Test
    void releaseMigrationsAreIdempotentInH2MySqlMode() throws Exception {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:forward-migration-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        JdbcTemplate migrationJdbc = new JdbcTemplate(dataSource);
        for (String table : List.of("quant_live_order", "quant_real_order")) {
            migrationJdbc.execute("CREATE TABLE " + table + " ("
                    + "session_id CHAR(36),account_id CHAR(36),client_order_id CHAR(36),"
                    + "created_at TIMESTAMP(6))");
        }
        for (String name : List.of("V12_29__quant_forward_validation.sql",
                "V12_29_1__forward_validation_evidence.sql")) {
            String sql;
            try (var stream = getClass().getResourceAsStream("/db/migration/" + name)) {
                assertTrue(stream != null);
                sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) migrationJdbc.execute(statement);
            }
        }
        Integer tables = migrationJdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE LOWER(table_name) IN (
                    'quant_forward_observation','quant_forward_observation_sample',
                    'quant_forward_baseline','quant_forward_fill',
                    'quant_forward_session_event','quant_forward_sealed_result')
                """, Integer.class);
        assertEquals(6, tables);
    }

    private QuantForwardValidationService newService() {
        return new QuantForwardValidationService(repository, gateway, ledger, store, lifecycle,
                properties, mapper, clock);
    }

    private void bindVersion() {
        ObjectNode admission = mapper.createObjectNode();
        String admissionDigest = "c".repeat(64);
        String contentDigest = QuantResearchDigest.sha256(
                QuantResearchDigest.canonical(mapper.createObjectNode()
                        .put("strategyKey", "double-ma").put("displayName", "双均线")));
        lifecycle.insertVersion(new QuantStrategyLifecycleRepository.VersionRow(VERSION_ID,
                "request-1", "d".repeat(64), "double-ma", 1, "双均线", "double-ma",
                "BTC-USDT-SWAP", "4H", parameters().toString(), strategyDigest, contentDigest,
                admission.toString(), admissionDigest, "task-1", null,
                NOW.minusSeconds(600).toEpochMilli(), "operator"));
        lifecycle.insertLifecycle(new QuantStrategyLifecycleRepository.LifecycleRow(VERSION_ID,
                "OBSERVING", 1, null, NOW.minusSeconds(500).toEpochMilli(), null, 0,
                NOW.minusSeconds(500).toEpochMilli(), "operator", "bound", UUID.randomUUID().toString()));
        lifecycle.bindSession(new QuantStrategyLifecycleRepository.BindingRow("DEMO", SESSION_ID,
                ACCOUNT, VERSION_ID, "operator", NOW.minusSeconds(500).toEpochMilli(), "BOUND",
                "MANAGED", "e".repeat(64), 1L));
    }

    private void postStartOrderAndFill() {
        QuantLiveModels.Session session = repository.find(ACCOUNT, SESSION_ID).orElseThrow();
        repository.own(session, "strategy-client", NOW.plusSeconds(1));
        repository.saveOrder(session, order("strategy-client", "strategy-order", "LONG", false));
        ObjectNode fill = mapper.createObjectNode().put("exchangeTradeId", "trade-1")
                .put("billId", "9001").put("orderId", "strategy-order")
                .put("clientOrderId", "strategy-client").put("instId", "BTC-USDT-SWAP")
                .put("side", "BUY").put("posSide", "LONG").put("volume", 1)
                .put("price", 100).put("fee", new BigDecimal("-0.1"))
                .put("feeCcy", "USDT").put("realizedPnl", 0)
                .put("datetime", NOW.plusSeconds(5).toString());
        gateway.fills.add(fill);
        ArrayNode bills = mapper.createArrayNode();
        bills.add(bill("9001", NOW.plusSeconds(5), "strategy-order", "strategy-client",
                "trade-1", "0", "-0.1"));
        sync(NOW, clock.instant().isAfter(NOW) ? clock.instant() : NOW.plusSeconds(10), bills);
    }

    private ObjectNode order(String clientId, String orderId, String posSide, boolean reduceOnly) {
        return mapper.createObjectNode().put("clientOrderId", clientId).put("orderId", orderId)
                .put("instId", "BTC-USDT-SWAP").put("direction", "LONG").put("posSide", posSide)
                .put("reduceOnly", reduceOnly).put("offset", reduceOnly ? "CLOSE" : "OPEN")
                .put("volume", 1).put("traded", 1);
    }

    private ObjectNode bill(String billId, Instant at, String orderId, String clientId,
                            String tradeId, String pnl, String fee) {
        return bill(billId, at, orderId, clientId, tradeId, pnl, fee, "3");
    }

    private ObjectNode bill(String billId, Instant at, String orderId, String clientId,
                            String tradeId, String pnl, String fee, String subType) {
        BigDecimal pnlValue = new BigDecimal(pnl);
        BigDecimal feeValue = new BigDecimal(fee);
        return mapper.createObjectNode().put("billId", billId).put("ts", at.toEpochMilli())
                .put("ccy", "USDT").put("type", "2").put("subType", subType).put("instType", "SWAP")
                .put("ctType", "linear").put("instId", "BTC-USDT-SWAP").put("mgnMode", "isolated")
                .put("ordId", orderId).put("clOrdId", clientId).put("tradeId", tradeId)
                .put("pnl", pnlValue).put("fee", feeValue)
                .put("balChg", pnlValue.add(feeValue)).put("px", 100).put("sz", 1);
    }

    private ObjectNode normalizedFill(String tradeId, String billId, String orderId,
                                      String clientId, String side, String posSide,
                                      String pnl, Instant at) {
        return mapper.createObjectNode().put("exchangeTradeId", tradeId).put("billId", billId)
                .put("orderId", orderId).put("clientOrderId", clientId)
                .put("instId", "BTC-USDT-SWAP").put("side", side).put("posSide", posSide)
                .put("volume", 1).put("price", 100).put("fee", 0).put("feeCcy", "USDT")
                .put("realizedPnl", new BigDecimal(pnl)).put("datetime", at.toString());
    }

    private QuantForwardValidation.Sample seededSample(
            QuantForwardValidation.Observation observation, Instant sampledAt, String key,
            List<QuantForwardValidation.Fill> fills,
            List<QuantForwardValidation.Event> events) {
        String eventDigest = QuantForwardValidation.eventSetDigest(events, sampledAt);
        int eventCount = events.size();
        String fillDigest = QuantForwardValidation.fillSetDigest(fills, sampledAt);
        int fillCount = (int) fills.stream().filter(fill -> !fill.fillAt().isAfter(sampledAt)).count();
        List<String> ignored = new java.util.ArrayList<>();
        QuantForwardValidation.Bill[] billsForDigest = ledger.bills(ACCOUNT,
                observation.startAt().toEpochMilli(), NOW.toEpochMilli() + 1, true).stream()
                .map(row -> bill(ACCOUNT, row, ignored)).toArray(QuantForwardValidation.Bill[]::new);
        List<QuantForwardValidation.Bill> bills = List.of(billsForDigest);
        String billDigest = QuantForwardValidation.billSetDigest(bills, sampledAt);
        int billCount = (int) bills.stream().filter(bill -> !bill.ts().isAfter(sampledAt)).count();
        String evidence = QuantForwardValidation.sampleEvidenceDigest(
                observation.observationId(), sampledAt, key, "RUNNING", sampledAt, "COMPLETE",
                observation.startAt(), sampledAt, VERSION_ID, observation.startAt(), eventCount,
                eventDigest, fillCount, fillDigest, billCount, billDigest, true,
                QuantForwardValidation.EVIDENCE_MODEL_VERSION);
        return new QuantForwardValidation.Sample(sampledAt, key, "RUNNING", sampledAt,
                "COMPLETE", observation.startAt(), sampledAt, VERSION_ID, observation.startAt(),
                eventCount, eventDigest, fillCount, fillDigest, billCount, billDigest, true,
                QuantForwardValidation.EVIDENCE_MODEL_VERSION, evidence);
    }

    private QuantForwardValidation.Bill bill(String accountId,
                                             QuantIncomeCalendarStore.BillRow row,
                                             List<String> errors) {
        JsonNode raw = null;
        try {
            raw = mapper.readTree(row.rawJson());
        } catch (Exception exception) {
            errors.add("raw");
        }
        return new QuantForwardValidation.Bill(row.billId(), Instant.ofEpochMilli(row.ts()),
                "DEMO", accountId, row.type(), row.subType(), row.ccy(), row.instId(),
                row.orderId(), raw.path("clOrdId").asText(), raw.path("tradeId").asText(),
                row.pnl(), row.fee(), row.balanceChange(), row.size(), row.price());
    }

    private void sync(Instant from, Instant to) {
        sync(from, to, mapper.createArrayNode());
    }

    private void sync(Instant from, Instant to, ArrayNode rows) {
        ledger.beginOrResume(ACCOUNT, from.toEpochMilli(), to.toEpochMilli(), to);
        ledger.applyPage(ACCOUNT, "DONE", null, rows, to);
    }

    private ObjectNode freezeRequest(Instant startAt) {
        return mapper.createObjectNode().put("sessionId", SESSION_ID)
                .put("lifecycleVersionId", VERSION_ID).put("startAt", startAt.toString())
                .put("minDurationDays", 90).put("minClosedTrades", 20)
                .put("minNetProfitUsdt", 1).put("maxTradingCostUsdt", 100)
                .put("maxRealizedDrawdownUsdt", 100).put("maxEvidenceGapSeconds", 900);
    }

    private ObjectNode parameters() {
        return mapper.createObjectNode().put("fast", 5).put("slow", 20);
    }

    private QuantLiveModels.Session session(Instant createdAt, JsonNode parameters) {
        return new QuantLiveModels.Session(SESSION_ID, ACCOUNT, "double-ma", "双均线",
                "BTC-USDT-SWAP", "4H", parameters, BigDecimal.ONE, new BigDecimal("0.1"),
                "RUNNING", "STOPPED", createdAt, createdAt, null, null, "",
                mapper.createObjectNode());
    }

    private String strategyDigest(QuantLiveModels.Session session) {
        ObjectNode strategy = mapper.createObjectNode().put("templateId", session.templateId())
                .put("instId", session.instId()).put("bar", session.bar());
        strategy.set("parameters", digestNumbers(session.parameters()));
        return QuantResearchDigest.sha256(QuantResearchDigest.canonical(strategy));
    }

    private JsonNode digestNumbers(JsonNode node) {
        if (node.isNumber()) {
            return mapper.getNodeFactory().textNode(
                    node.decimalValue().stripTrailingZeros().toPlainString());
        }
        if (node.isObject()) {
            ObjectNode result = mapper.createObjectNode();
            node.fields().forEachRemaining(entry ->
                    result.set(entry.getKey(), digestNumbers(entry.getValue())));
            return result;
        }
        return node;
    }

    private QuantForwardValidation.Observation observation(String id, Instant start,
                                                           String accountId) {
        QuantForwardValidation.Criteria criteria = new QuantForwardValidation.Criteria(90, 20,
                BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("100"), 900);
        return new QuantForwardValidation.Observation(id, "DEMO",
                accountId == null ? ACCOUNT : accountId, SESSION_ID, VERSION_ID, strategyDigest,
                "f".repeat(64), NOW.minusSeconds(600).toEpochMilli(), "double-ma", "双均线",
                "BTC-USDT-SWAP", "4H", strategyDigest, start, start.minusSeconds(60), "test",
                criteria, QuantForwardValidation.criteriaDigest(criteria),
                QuantForwardValidation.EVIDENCE_MODEL_VERSION, null);
    }

    private QuantForwardValidationStore.SealedResult sealed(String resultId, String observationId,
                                                            Instant cutoff, String conclusion) {
        return new QuantForwardValidationStore.SealedResult(resultId, observationId, cutoff, cutoff,
                QuantForwardValidation.RESULT_MODEL_VERSION, "a".repeat(64), "b".repeat(64),
                "c".repeat(64), "d".repeat(64), "e".repeat(64), "f".repeat(64),
                "1".repeat(64), conclusion, new BigDecimal("49"), new BigDecimal("2"),
                BigDecimal.ZERO, 20, "{\"status\":\"sealed\"}", NOW, "test");
    }

    private static final class StubGateway extends OKXDemoGateway {
        final ArrayNode positions = mapperStatic().createArrayNode();
        final ArrayNode pending = mapperStatic().createArrayNode();
        final ArrayNode fills = mapperStatic().createArrayNode();
        boolean fillHistoryFailure;

        StubGateway(ObjectMapper mapper) {
            super(mapper, "https://openapi.okx.com", "", "", "", "");
        }

        @Override
        public boolean configured() {
            return true;
        }

        @Override
        String stableAccountId() {
            return ACCOUNT;
        }

        @Override
        public JsonNode state() {
            ObjectNode result = mapperStatic().createObjectNode();
            result.putObject("connection").put("connected", true).put("environment", "DEMO");
            result.set("positions", positions);
            result.set("orders", pending);
            return result;
        }

        @Override
        JsonNode fillHistory(long begin, long end, String after) {
            if (fillHistoryFailure) throw new IllegalStateException("simulated failure");
            return fills;
        }

        private static ObjectMapper mapperStatic() {
            return new ObjectMapper();
        }
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant current) {
            this.current = current;
        }

        void set(Instant value) {
            current = value;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
