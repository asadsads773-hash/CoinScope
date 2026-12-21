package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuantIncomeAttributionServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private static final Instant AS_OF = Instant.parse("2026-12-18T00:00:00Z");
    private static final Instant FROM = AS_OF.minusSeconds(7 * 24 * 3600);
    private JdbcTemplate jdbc;
    private QuantIncomeCalendarStore ledger;
    private QuantIncomeService income;
    private QuantLiveRepository repository;
    private OKXDemoGateway gateway;
    private QuantLiveModels.Session session;
    private QuantLiveRepository.Owned owned;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:attribution-service-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE quant_income_bill (
                    environment VARCHAR(8) NOT NULL, account_id VARCHAR(128) NOT NULL, bill_id VARCHAR(40) NOT NULL,
                    ts BIGINT NOT NULL, beijing_date DATE NOT NULL, type VARCHAR(8) NOT NULL, sub_type VARCHAR(8) NOT NULL,
                    ccy VARCHAR(16) NOT NULL, inst_type VARCHAR(16) NOT NULL, ct_type VARCHAR(16) NOT NULL,
                    inst_id VARCHAR(64) NOT NULL, mgn_mode VARCHAR(16) NOT NULL, ord_id VARCHAR(64) NOT NULL,
                    pnl DECIMAL(38,18), fee DECIMAL(38,18), bal_chg DECIMAL(38,18), bal DECIMAL(38,18),
                    sz DECIMAL(38,18), px DECIMAL(38,18), content_hash CHAR(64) NOT NULL, raw_json LONGTEXT NOT NULL,
                    first_seen_at TIMESTAMP(6) NOT NULL, last_seen_at TIMESTAMP(6) NOT NULL,
                    PRIMARY KEY (environment, account_id, bill_id))
                """);
        jdbc.execute("""
                CREATE TABLE quant_income_sync_state (
                    environment VARCHAR(8) NOT NULL, account_id VARCHAR(128) NOT NULL, status VARCHAR(24) NOT NULL,
                    phase VARCHAR(16) NOT NULL, cursor VARCHAR(40), window_from BIGINT, window_to BIGINT,
                    covered_from BIGINT, covered_to BIGINT, last_success_at TIMESTAMP(6), last_attempt_at TIMESTAMP(6),
                    last_error VARCHAR(500), pages INT NOT NULL, inserted_count INT NOT NULL, duplicate_count INT NOT NULL,
                    run_id VARCHAR(36), run_started_at TIMESTAMP(6), credential_version VARCHAR(64),
                    PRIMARY KEY (environment, account_id))
                """);
        jdbc.execute("""
                CREATE TABLE quant_income_strategy_version (
                    environment VARCHAR(8) NOT NULL, version_id VARCHAR(80) NOT NULL, session_id CHAR(36) NOT NULL,
                    account_id VARCHAR(128) NOT NULL, template_id VARCHAR(40) NOT NULL, strategy_name VARCHAR(80) NOT NULL,
                    inst_id VARCHAR(64) NOT NULL, bar VARCHAR(8) NOT NULL, parameters_json LONGTEXT NOT NULL,
                    parameters_digest VARCHAR(80) NOT NULL, frozen_at TIMESTAMP(6) NOT NULL,
                    snapshot_source VARCHAR(32) NOT NULL, PRIMARY KEY (environment, session_id, version_id))
                """);
        jdbc.execute("""
                CREATE TABLE quant_income_attribution (
                    environment VARCHAR(8) NOT NULL, account_id VARCHAR(128) NOT NULL, bill_id VARCHAR(40) NOT NULL,
                    bill_ts BIGINT NOT NULL, inst_id VARCHAR(64) NOT NULL, attribution_kind VARCHAR(24) NOT NULL,
                    reason VARCHAR(64) NOT NULL, session_id CHAR(36), strategy_version_id VARCHAR(80),
                    strategy_name VARCHAR(80), template_id VARCHAR(40), bar VARCHAR(8), direction VARCHAR(16),
                    order_id VARCHAR(64), client_order_id VARCHAR(64), fill_id VARCHAR(128),
                    pnl DECIMAL(38,18) NOT NULL, fee DECIMAL(38,18) NOT NULL, net DECIMAL(38,18) NOT NULL,
                    window_from TIMESTAMP(6) NOT NULL, window_as_of TIMESTAMP(6) NOT NULL,
                    computed_at TIMESTAMP(6) NOT NULL, evidence_json LONGTEXT NOT NULL,
                    PRIMARY KEY (environment, account_id, bill_id))
                """);
        ledger = new QuantIncomeCalendarStore(jdbc, mapper, new DataSourceTransactionManager(dataSource),
                OkxTradingEnvironment.DEMO);
        income = mock(QuantIncomeService.class);
        repository = mock(QuantLiveRepository.class);
        gateway = mock(OKXDemoGateway.class);
        when(gateway.configured()).thenReturn(true);
        when(gateway.stableAccountId()).thenReturn("OKX-DEMO-UID");
        session = new QuantLiveModels.Session("s1", "acct", "double-ma", "双均线", "BTC-USDT-SWAP", "4H",
                mapper.createObjectNode().put("fast", 5).put("slow", 20), BigDecimal.ONE,
                new BigDecimal("0.1"), "RUNNING", "STOPPED", FROM.plusSeconds(60), FROM.plusSeconds(60),
                null, null, "", mapper.createObjectNode());
        ObjectNode order = mapper.createObjectNode().put("orderId", "o1").put("direction", "LONG").put("traded", 2);
        owned = new QuantLiveRepository.Owned("client-1", order, AS_OF, null);
        when(repository.incomeSessions("acct")).thenReturn(List.of(session));
        when(repository.links(session)).thenReturn(List.of(owned));
    }

    @Test void archivesTheBillThenBuildsTraceableAttributionAndIsIdempotent() {
        when(income.attributionInput()).thenReturn(input(bill("1", "10", "-1"), fill("1", "o1", "10", "-1")));
        var service = new QuantIncomeAttributionService(income, repository, jdbc, gateway, mapper,
                Clock.fixed(AS_OF, ZoneOffset.UTC), OkxTradingEnvironment.DEMO);
        var report = service.attribution("acct");
        assertTrue(report.path("complete").asBoolean());
        assertEquals("STRATEGY", report.at("/items/0/attributionKind").asText());
        assertEquals("s1", report.at("/items/0/sessionId").asText());
        assertEquals("OKX-DEMO-UID", jdbc.queryForObject("""
                SELECT account_id FROM quant_income_attribution WHERE environment='DEMO' AND bill_id='1'
                """, String.class));
        service.attribution("acct");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_bill", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_attribution", Integer.class));
    }

    @Test void conflictingBillNumberStopsBeforeAttributionIsWritten() {
        when(income.attributionInput()).thenReturn(input(bill("1", "10", "-1"), fill("1", "o1", "10", "-1")));
        var service = new QuantIncomeAttributionService(income, repository, jdbc, gateway, mapper,
                Clock.fixed(AS_OF, ZoneOffset.UTC), OkxTradingEnvironment.DEMO);
        service.attribution("acct");
        when(income.attributionInput()).thenReturn(input(bill("1", "99", "-1"), fill("1", "o1", "99", "-1")));
        var error = assertThrows(ResponseStatusException.class, () -> service.attribution("acct"));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals(0, jdbc.queryForObject("""
                SELECT pnl FROM quant_income_bill WHERE environment='DEMO' AND bill_id='1'
                """, BigDecimal.class).compareTo(new BigDecimal("10")));
    }

    @Test void incompleteIncomeDoesNotReturnAnyAmount() {
        when(income.attributionInput()).thenReturn(new QuantIncomeService.AttributionInput(
                "DEMO", FROM.toString(), AS_OF.toString(), AS_OF.toEpochMilli(), false,
                "账单未读完", null, null, null, null, null, List.of(), List.of(), false, 0, null));
        var service = new QuantIncomeAttributionService(income, repository, jdbc, gateway, mapper,
                Clock.fixed(AS_OF, ZoneOffset.UTC), OkxTradingEnvironment.DEMO);
        var report = service.attribution("acct");
        assertFalse(report.path("complete").asBoolean());
        assertTrue(report.path("netRealizedPnl").isMissingNode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_attribution", Integer.class));
    }

    @Test void billLedgerIsScopedByTradingEnvironment() {
        var demo = new QuantIncomeCalendarStore(jdbc, mapper, OkxTradingEnvironment.DEMO);
        var real = new QuantIncomeCalendarStore(jdbc, mapper, OkxTradingEnvironment.REAL);
        var rows = mapper.createArrayNode().add(bill("1", "10", "-1"));
        long from = FROM.toEpochMilli();
        long to = AS_OF.toEpochMilli() + 1;
        demo.archiveBills("acct", rows, AS_OF);
        assertEquals(1, demo.bills("acct", from, to, false).size());
        assertEquals(0, real.bills("acct", from, to, false).size());
    }

    @Test void credentialRevisionChangeWhileReadingStopsBeforeBillArchive() {
        AtomicLong revision = new AtomicLong(4);
        when(gateway.accountRevision()).thenAnswer(invocation -> revision.get());
        when(income.attributionInput()).thenAnswer(invocation -> {
            revision.incrementAndGet();
            return input(bill("1", "10", "-1"), fill("1", "o1", "10", "-1"));
        });
        var service = new QuantIncomeAttributionService(income, repository, jdbc, gateway, mapper,
                Clock.fixed(AS_OF, ZoneOffset.UTC), OkxTradingEnvironment.DEMO);
        var error = assertThrows(ResponseStatusException.class, () -> service.attribution("acct"));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_bill", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_attribution", Integer.class));
    }

    @Test void uidSwitchDuringIdentityRefreshStopsBeforeBillArchive() {
        AtomicReference<String> uid = new AtomicReference<>("OKX-OLD-UID");
        when(gateway.stableAccountId()).thenAnswer(invocation -> uid.get());
        when(gateway.state()).thenAnswer(invocation -> {
            uid.set("OKX-NEW-UID");
            return mapper.createObjectNode();
        });
        when(income.attributionInput()).thenReturn(input(bill("1", "10", "-1"),
                fill("1", "o1", "10", "-1")));
        var service = new QuantIncomeAttributionService(income, repository, jdbc, gateway, mapper,
                Clock.fixed(AS_OF, ZoneOffset.UTC), OkxTradingEnvironment.DEMO);
        var error = assertThrows(ResponseStatusException.class, () -> service.attribution("acct"));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_bill", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_attribution", Integer.class));
    }

    @Test void missingTrustedUidNeverFallsBackToApplicationAccountId() {
        when(gateway.stableAccountId()).thenReturn(null);
        when(gateway.state()).thenReturn(mapper.createObjectNode());
        when(income.attributionInput()).thenReturn(input(bill("1", "10", "-1"),
                fill("1", "o1", "10", "-1")));
        var service = new QuantIncomeAttributionService(income, repository, jdbc, gateway, mapper,
                Clock.fixed(AS_OF, ZoneOffset.UTC), OkxTradingEnvironment.DEMO);
        var error = assertThrows(ResponseStatusException.class, () -> service.attribution("acct"));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertTrue(error.getReason().contains("UID"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_bill", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_attribution", Integer.class));
    }

    @Test void credentialChangeDuringAttributionDoesNotPersistAttribution() {
        AtomicLong revision = new AtomicLong(7);
        when(gateway.accountRevision()).thenAnswer(invocation -> revision.get());
        when(income.attributionInput()).thenReturn(input(bill("1", "10", "-1"),
                fill("1", "o1", "10", "-1")));
        when(repository.incomeSessions("acct")).thenAnswer(invocation -> {
            revision.incrementAndGet();
            return List.of(session);
        });
        var service = new QuantIncomeAttributionService(income, repository, jdbc, gateway, mapper,
                Clock.fixed(AS_OF, ZoneOffset.UTC), OkxTradingEnvironment.DEMO);
        var error = assertThrows(ResponseStatusException.class, () -> service.attribution("acct"));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_income_bill WHERE account_id='OKX-DEMO-UID' AND bill_id='1'
                """, Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM quant_income_attribution", Integer.class));
    }

    @Test void strategyPredatingWindowHasNoReplayEvidenceSoFundingStaysUnallocated() {
        var old = new QuantLiveModels.Session("s1", "acct", "double-ma", "旧策略", "BTC-USDT-SWAP", "4H",
                mapper.createObjectNode().put("fast", 5).put("slow", 20), BigDecimal.ONE,
                new BigDecimal("0.1"), "RUNNING", "STOPPED", FROM.minusSeconds(1200), FROM.minusSeconds(60),
                null, null, "", mapper.createObjectNode());
        when(repository.incomeSessions("acct")).thenReturn(List.of(old));
        when(income.attributionInput()).thenReturn(fundingInput());
        var service = new QuantIncomeAttributionService(income, repository, jdbc, gateway, mapper,
                Clock.fixed(AS_OF, ZoneOffset.UTC), OkxTradingEnvironment.DEMO);
        var report = service.attribution("acct");
        assertTrue(report.path("complete").asBoolean());
        assertEquals("FUNDING_UNALLOCATED", report.at("/items/0/attributionKind").asText());
        assertEquals("FUNDING_POSITION_EVIDENCE_MISSING", report.at("/items/0/reason").asText());
        assertEquals("-3", report.path("netRealizedPnl").decimalValue().toPlainString());
        for (String dimension : List.of("market", "direction", "strategy")) {
            assertTrue(report.at("/dimensions/" + dimension).path("reconciles").asBoolean());
            assertEquals("-3", report.at("/dimensions/" + dimension + "/totalNet")
                    .decimalValue().toPlainString());
        }
    }

    private QuantIncomeService.AttributionInput input(JsonNode bill, JsonNode fill) {
        return new QuantIncomeService.AttributionInput("DEMO", FROM.toString(), AS_OF.toString(),
                AS_OF.toEpochMilli(), true, "", new BigDecimal("9"), new BigDecimal("10"),
                new BigDecimal("-1"), BigDecimal.ZERO, "sha256:" + "a".repeat(64),
                List.of(bill), List.of(fill), true, 0, "sha256:" + "b".repeat(64));
    }

    private QuantIncomeService.AttributionInput fundingInput() {
        return new QuantIncomeService.AttributionInput("DEMO", FROM.toString(), AS_OF.toString(),
                AS_OF.toEpochMilli(), true, "", new BigDecimal("-3"), BigDecimal.ZERO,
                BigDecimal.ZERO, new BigDecimal("-3"), "sha256:" + "a".repeat(64),
                List.of(fundingBill("1", "-3")), List.of(), true, 0, "sha256:" + "b".repeat(64));
    }

    private JsonNode bill(String id, String pnl, String fee) {
        return mapper.createObjectNode().put("billId", id).put("ts", AS_OF.minusSeconds(600).toEpochMilli())
                .put("ccy", "USDT").put("type", "2").put("subType", "3").put("instType", "SWAP")
                .put("ctType", "linear").put("instId", "BTC-USDT-SWAP").put("mgnMode", "isolated")
                .put("ordId", "o1").put("pnl", new BigDecimal(pnl)).put("fee", new BigDecimal(fee))
                .put("balChg", new BigDecimal(pnl).add(new BigDecimal(fee)))
                .put("px", 100).put("sz", 1);
    }

    private JsonNode fill(String billId, String orderId, String pnl, String fee) {
        return mapper.createObjectNode().put("billId", billId).put("tradeId", "t-" + billId)
                .put("orderId", orderId).put("clientOrderId", "client-1")
                .put("instId", "BTC-USDT-SWAP").put("direction", "LONG").put("price", 100)
                .put("volume", 1).put("realizedPnl", new BigDecimal(pnl)).put("fee", new BigDecimal(fee))
                .put("feeCcy", "USDT");
    }

    private JsonNode fundingBill(String id, String pnl) {
        return mapper.createObjectNode().put("billId", id).put("ts", AS_OF.minusSeconds(600).toEpochMilli())
                .put("ccy", "USDT").put("type", "8").put("subType", "173").put("instType", "SWAP")
                .put("ctType", "linear").put("instId", "BTC-USDT-SWAP").put("mgnMode", "isolated")
                .put("ordId", "").put("pnl", new BigDecimal(pnl)).put("fee", BigDecimal.ZERO)
                .put("balChg", new BigDecimal(pnl));
    }
}
