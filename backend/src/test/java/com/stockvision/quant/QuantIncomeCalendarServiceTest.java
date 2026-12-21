package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class QuantIncomeCalendarServiceTest {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;
    private OKXDemoGateway gateway;
    private QuantIncomeCalendarStore store;

    @BeforeEach
    void setUp() {
        String name = "income-calendar-" + UUID.randomUUID();
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE quant_income_bill (
                    environment VARCHAR(8) NOT NULL, account_id VARCHAR(128) NOT NULL,
                    bill_id VARCHAR(40) NOT NULL, ts BIGINT NOT NULL, beijing_date DATE NOT NULL,
                    type VARCHAR(8) NOT NULL, sub_type VARCHAR(8) NOT NULL, ccy VARCHAR(16) NOT NULL,
                    inst_type VARCHAR(16) NOT NULL, ct_type VARCHAR(16) NOT NULL, inst_id VARCHAR(64) NOT NULL,
                    mgn_mode VARCHAR(16) NOT NULL, ord_id VARCHAR(64) NOT NULL,
                    pnl DECIMAL(38,18), fee DECIMAL(38,18), bal_chg DECIMAL(38,18), bal DECIMAL(38,18),
                    sz DECIMAL(38,18), px DECIMAL(38,18), content_hash CHAR(64) NOT NULL,
                    raw_json LONGTEXT NOT NULL, first_seen_at TIMESTAMP(6) NOT NULL, last_seen_at TIMESTAMP(6) NOT NULL,
                    PRIMARY KEY (environment, account_id, bill_id))
                """);
        jdbc.execute("""
                CREATE TABLE quant_income_sync_state (
                    environment VARCHAR(8) NOT NULL, account_id VARCHAR(128) NOT NULL,
                    status VARCHAR(24) NOT NULL, phase VARCHAR(16) NOT NULL, cursor VARCHAR(40),
                    window_from BIGINT, window_to BIGINT, covered_from BIGINT, covered_to BIGINT,
                    last_success_at TIMESTAMP(6), last_attempt_at TIMESTAMP(6), last_error VARCHAR(500),
                    pages INT NOT NULL, inserted_count INT NOT NULL, duplicate_count INT NOT NULL,
                    run_id VARCHAR(36), run_started_at TIMESTAMP(6), credential_version VARCHAR(64),
                    PRIMARY KEY (environment, account_id))
                """);
        store = new QuantIncomeCalendarStore(jdbc, mapper, new DataSourceTransactionManager(dataSource),
                OkxTradingEnvironment.DEMO);
        gateway = mock(OKXDemoGateway.class);
        when(gateway.configured()).thenReturn(true);
        when(gateway.stableAccountId()).thenReturn("OKX-DEMO-UID");
        stubBinding(gateway, OkxTradingEnvironment.DEMO, "OKX-DEMO-UID");
        when(gateway.transferBills(anyLong(), anyLong(), nullable(String.class)))
                .thenReturn(mapper.createArrayNode());
    }

    @Test
    void monthEndCrossesBeijingMidnightWithoutBorrowingTheNextDay() {
        Instant now = Instant.parse("2026-02-02T06:00:00Z");
        when(gateway.incomeBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode()
                .add(bill("101", "2026-01-31T15:59:59Z", "2", "3", "10", "-1", "BTC-USDT-SWAP"))
                .add(bill("102", "2026-01-31T16:00:00Z", "2", "3", "20", "-2", "BTC-USDT-SWAP")));
        var service = service(now, properties(7));
        service.sync("OKX-DEMO-UID");
        var january = service.day("OKX-DEMO-UID", "2026-01-31");
        var february = service.day("OKX-DEMO-UID", "2026-02-01");
        assertEquals(9, january.at("/day/netRealizedPnl").decimalValue().intValue());
        assertEquals(18, february.at("/day/netRealizedPnl").decimalValue().intValue());
        assertEquals("2026-01-31", january.at("/bills/0/beijingDate").asText());
        assertEquals("2026-02-01", february.at("/bills/0/beijingDate").asText());
    }

    @Test
    void paginationInterruptionResumesFromPersistedCursorWithoutLossOrDuplicates() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        ArrayNode firstPage = mapper.createArrayNode();
        for (int index = 1; index <= 100; index++) {
            firstPage.add(bill("" + index, "2026-12-17T01:00:00Z", "2", "3", "1", "-0.1", "BTC-USDT-SWAP"));
        }
        when(gateway.incomeBills(anyLong(), anyLong(), isNull())).thenReturn(firstPage);
        when(gateway.incomeBills(anyLong(), anyLong(), eq("100")))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模拟分页中断"))
                .thenReturn(mapper.createArrayNode().add(
                        bill("101", "2026-12-17T02:00:00Z", "2", "3", "2", "-0.2", "ETH-USDT-SWAP")));
        var service = service(now, properties(7));
        assertThrows(ResponseStatusException.class, () -> service.sync("OKX-DEMO-UID"));
        assertEquals("FAILED", store.state("OKX-DEMO-UID").status());
        assertEquals("100", store.state("OKX-DEMO-UID").cursor());

        var resumed = service.sync("OKX-DEMO-UID");
        assertEquals("COMPLETE", resumed.path("status").asText());
        assertEquals(101, store.bills("OKX-DEMO-UID", 0, Long.MAX_VALUE, false).size());
        assertEquals(101, resumed.path("insertedBills").asInt());
    }

    @Test
    void singlePageBudgetAdvancesAcrossSchedulesWithoutRepeatingTheFirstPage() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        when(gateway.incomeBills(anyLong(), anyLong(), isNull())).thenReturn(page(1, 100));
        when(gateway.incomeBills(anyLong(), anyLong(), eq("100"))).thenReturn(page(101, 100));
        when(gateway.incomeBills(anyLong(), anyLong(), eq("200")))
                .thenReturn(mapper.createArrayNode().add(
                        bill("201", "2026-12-17T03:00:00Z", "2", "3", "1", "-0.1", "BTC-USDT-SWAP")));
        when(gateway.transferBills(anyLong(), anyLong(), nullable(String.class)))
                .thenReturn(mapper.createArrayNode());

        var properties = properties(7);
        properties.setMaxPages(1);
        var service = service(now, properties);

        var first = service.sync("OKX-DEMO-UID");
        assertEquals("RUNNING", first.path("status").asText());
        assertEquals("INCOME", store.state("OKX-DEMO-UID").phase());
        assertEquals("100", store.state("OKX-DEMO-UID").cursor());
        assertEquals(1, store.state("OKX-DEMO-UID").pages());
        assertEquals(1, first.path("pages").asInt());

        var second = service.sync("OKX-DEMO-UID");
        assertEquals("RUNNING", second.path("status").asText());
        assertEquals("INCOME", store.state("OKX-DEMO-UID").phase());
        assertEquals("200", store.state("OKX-DEMO-UID").cursor());
        assertEquals(2, store.state("OKX-DEMO-UID").pages());
        assertEquals(1, second.path("pages").asInt());

        var third = service.sync("OKX-DEMO-UID");
        assertEquals("RUNNING", third.path("status").asText());
        assertEquals("TRANSFER", store.state("OKX-DEMO-UID").phase());
        assertNull(store.state("OKX-DEMO-UID").cursor());
        assertEquals(3, store.state("OKX-DEMO-UID").pages());
        assertEquals(1, third.path("pages").asInt());

        var fourth = service.sync("OKX-DEMO-UID");
        assertEquals("COMPLETE", fourth.path("status").asText());
        assertEquals("DONE", store.state("OKX-DEMO-UID").phase());
        assertEquals(4, store.state("OKX-DEMO-UID").pages());
        assertEquals(1, fourth.path("pages").asInt());
        assertEquals(201, store.bills("OKX-DEMO-UID", 0, Long.MAX_VALUE, false).size());
        assertNotNull(store.state("OKX-DEMO-UID").coveredTo());
    }

    @Test
    void restartResumesAtThePersistedPhaseWithoutAdvancingCoverageEarly() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        when(gateway.incomeBills(anyLong(), anyLong(), isNull())).thenReturn(page(1, 100));
        when(gateway.incomeBills(anyLong(), anyLong(), eq("100")))
                .thenReturn(mapper.createArrayNode().add(
                        bill("101", "2026-12-17T02:00:00Z", "2", "3", "1", "-0.1", "BTC-USDT-SWAP")));
        when(gateway.transferBills(anyLong(), anyLong(), nullable(String.class)))
                .thenReturn(mapper.createArrayNode());

        var properties = properties(7);
        properties.setMaxPages(1);
        var firstService = service(now, properties);
        firstService.sync("OKX-DEMO-UID");
        String runId = store.state("OKX-DEMO-UID").runId();
        assertNull(store.state("OKX-DEMO-UID").coveredTo());

        var restartedStore = new QuantIncomeCalendarStore(jdbc, mapper,
                new DataSourceTransactionManager(jdbc.getDataSource()), OkxTradingEnvironment.DEMO);
        var restarted = new QuantIncomeCalendarService(gateway, restartedStore, mapper,
                Clock.fixed(now, ZoneOffset.UTC), OkxTradingEnvironment.DEMO, properties);
        var second = restarted.sync("OKX-DEMO-UID");

        assertEquals("RUNNING", second.path("status").asText());
        assertEquals("TRANSFER", restartedStore.state("OKX-DEMO-UID").phase());
        assertEquals(runId, restartedStore.state("OKX-DEMO-UID").runId());
        assertNull(restartedStore.state("OKX-DEMO-UID").coveredTo());

        var third = restarted.sync("OKX-DEMO-UID");
        assertEquals("COMPLETE", third.path("status").asText());
        assertEquals("DONE", restartedStore.state("OKX-DEMO-UID").phase());
        assertEquals(now.toEpochMilli(), restartedStore.state("OKX-DEMO-UID").coveredTo());
    }

    @Test
    void credentialSwitchBeforePageCommitWritesNothingUnderTheOldUid() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        var fake = new BoundFakeGateway(mapper, page(1, 100), page(101, 100), true, false);
        var properties = properties(7);
        properties.setMaxPages(2);
        var service = new QuantIncomeCalendarService(fake, store, mapper, Clock.fixed(now, ZoneOffset.UTC),
                OkxTradingEnvironment.DEMO, properties);

        var result = service.sync(null);

        assertEquals("NEEDS_RECONCILIATION", result.path("status").asText());
        assertEquals(0, store.bills("OLD-UID", 0, Long.MAX_VALUE, false).size());
        assertEquals(0, store.bills("NEW-UID", 0, Long.MAX_VALUE, false).size());
        assertEquals("NEEDS_RECONCILIATION", store.state("OLD-UID").status());
        assertNull(store.state("OLD-UID").cursor());
        assertEquals(0, store.state("OLD-UID").pages());
        assertFalse(result.path("reconciliation").path("automaticDataDeletion").asBoolean(true));
        assertEquals(3, result.at("/reconciliation/reviewPlan").size());
        assertTrue(result.at("/reconciliation/accountMasked").asText().endsWith("-UID"));
        assertFalse(result.toString().contains("OLD-UID"));
    }

    @Test
    void unreadableTrustedUidReturnsPendingInsteadOfUsingTheAccountHint() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        when(gateway.requireBillBinding()).thenThrow(
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "配置读取失败"));
        var result = service(now, properties(7)).sync("client-hint-uid");

        assertEquals("NEEDS_RECONCILIATION", result.path("status").asText());
        assertTrue(result.path("reconciliation").path("accountMasked").isNull());
        assertFalse(result.toString().contains("client-hint-uid"));
        assertEquals(0, store.bills("client-hint-uid", 0, Long.MAX_VALUE, false).size());
    }

    @Test
    void switchedCredentialsBetweenPagesKeepOldCursorAndNeverWriteTheNewPage() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        var fake = new BoundFakeGateway(mapper, page(1, 100), page(101, 100), false, true);
        var properties = properties(7);
        properties.setMaxPages(2);
        var service = new QuantIncomeCalendarService(fake, store, mapper, Clock.fixed(now, ZoneOffset.UTC),
                OkxTradingEnvironment.DEMO, properties);

        var result = service.sync(null);
        var state = store.state("OLD-UID");

        assertEquals("NEEDS_RECONCILIATION", result.path("status").asText());
        assertEquals("NEEDS_RECONCILIATION", state.status());
        assertEquals("100", state.cursor());
        assertEquals(1, state.pages());
        assertEquals(100, store.bills("OLD-UID", 0, Long.MAX_VALUE, false).size());
        assertEquals(0, store.bills("NEW-UID", 0, Long.MAX_VALUE, false).size());
        assertEquals("***", result.path("reconciliation").path("cursorMasked").asText());
        assertEquals("***-UID", result.path("reconciliation").path("accountMasked").asText());
    }

    @Test
    void legacyUnboundPagesReturnMaskedReviewPlanWithoutDeletingThem() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        store.archiveBills("OKX-DEMO-UID", mapper.createArrayNode().add(
                bill("1", "2026-12-17T01:00:00Z", "2", "3", "10", "-1", "BTC-USDT-SWAP")), now);
        jdbc.update("""
                INSERT INTO quant_income_sync_state(
                    environment,account_id,status,phase,`cursor`,window_from,window_to,covered_from,covered_to,
                    last_success_at,last_attempt_at,last_error,pages,inserted_count,duplicate_count,run_id,
                    run_started_at,credential_version
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, "DEMO", "OKX-DEMO-UID", "RUNNING", "INCOME", "100",
                now.minusSeconds(7 * 86_400L).toEpochMilli(), now.toEpochMilli(), null, null,
                null, null, null, 1, 1, 0, UUID.randomUUID().toString(), now, null);
        var service = service(now, properties(7));

        var result = service.sync(null);

        assertEquals("NEEDS_RECONCILIATION", result.path("status").asText());
        assertEquals("100", store.state("OKX-DEMO-UID").cursor());
        assertEquals(1, store.bills("OKX-DEMO-UID", 0, Long.MAX_VALUE, false).size());
        assertEquals(3, result.at("/reconciliation/reviewPlan").size());
        assertTrue(result.at("/reconciliation/accountMasked").asText().endsWith("-UID"));
        assertFalse(result.toString().contains("OKX-DEMO-UID"));
        assertFalse(result.path("reconciliation").path("automaticDataDeletion").asBoolean(true));

        var month = service.month("OKX-DEMO-UID", "2026-12");
        assertEquals("NEEDS_RECONCILIATION", month.path("coverage").path("status").asText());
        assertEquals("PENDING_RECONCILIATION", month.path("coverage").path("gaps").get(0).path("reason").asText());
        assertEquals("GAP", month.at("/days/0/status").asText());
        assertTrue(month.at("/totals/netRealizedPnl").isNull());
        assertEquals(0, month.path("checks").path("persistedBillCount").asInt());
    }

    @Test
    void staleRunIdOrCursorCannotWriteBillsOrAdvanceWatermark() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        String version = "a".repeat(64);
        var run = store.beginOrResumeBound("OKX-DEMO-UID", now.minusSeconds(604_800).toEpochMilli(),
                now.toEpochMilli(), now, version);
        assertThrows(ResponseStatusException.class, () -> store.completeRun("OKX-DEMO-UID", now));
        assertNull(store.state("OKX-DEMO-UID").coveredTo());
        var firstPage = page(1, 100);
        assertThrows(ResponseStatusException.class, () -> store.applyPageBound("OKX-DEMO-UID",
                new QuantIncomeCalendarStore.PageSpec("wrong-run", "INCOME", null, "INCOME", "100"),
                version, firstPage, now));
        assertEquals(0, store.bills("OKX-DEMO-UID", 0, Long.MAX_VALUE, false).size());
        assertEquals(0, store.state("OKX-DEMO-UID").pages());

        var committed = store.applyPageBound("OKX-DEMO-UID",
                new QuantIncomeCalendarStore.PageSpec(run.runId(), "INCOME", null, "INCOME", "100"),
                version, firstPage, now);
        assertEquals(100, committed.inserted());
        var stale = mapper.createArrayNode().add(
                bill("101", "2026-12-17T02:00:00Z", "2", "3", "1", "-0.1", "BTC-USDT-SWAP"));
        assertThrows(ResponseStatusException.class, () -> store.applyPageBound("OKX-DEMO-UID",
                new QuantIncomeCalendarStore.PageSpec(run.runId(), "INCOME", null, "TRANSFER", null),
                version, stale, now));
        assertEquals(100, store.bills("OKX-DEMO-UID", 0, Long.MAX_VALUE, false).size());
        assertEquals("100", store.state("OKX-DEMO-UID").cursor());
        assertEquals(1, store.state("OKX-DEMO-UID").pages());
        assertNull(store.state("OKX-DEMO-UID").coveredTo());
    }

    @Test
    void staleFailureOrPauseCannotReviveAQuarantinedRun() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        var run = store.beginOrResumeBound("OKX-DEMO-UID", now.minusSeconds(604_800).toEpochMilli(),
                now.toEpochMilli(), now, "a".repeat(64));
        assertTrue(store.markNeedsReconciliation("OKX-DEMO-UID", run.runId(), run.phase(), run.cursor(),
                "等待复核", now));
        assertFalse(store.failRunBound("OKX-DEMO-UID", run.runId(), run.phase(), run.cursor(),
                "旧执行者失败回写", now));
        assertFalse(store.pauseRunBound("OKX-DEMO-UID", run.runId(), run.phase(), run.cursor(),
                "旧执行者暂停回写", now));
        assertEquals("NEEDS_RECONCILIATION", store.state("OKX-DEMO-UID").status());
    }

    @Test
    void schemaUpgradeAddsProvenanceColumnAndKeepsExistingSyncState() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:income-calendar-upgrade-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        var legacyJdbc = new JdbcTemplate(dataSource);
        legacyJdbc.execute("""
                CREATE TABLE quant_income_sync_state (
                    environment VARCHAR(8) NOT NULL, account_id VARCHAR(128) NOT NULL,
                    status VARCHAR(16) NOT NULL, phase VARCHAR(16) NOT NULL, cursor VARCHAR(40),
                    window_from BIGINT, window_to BIGINT, covered_from BIGINT, covered_to BIGINT,
                    last_success_at TIMESTAMP(6), last_attempt_at TIMESTAMP(6), last_error VARCHAR(500),
                    pages INT NOT NULL, inserted_count INT NOT NULL, duplicate_count INT NOT NULL,
                    run_id VARCHAR(36), run_started_at TIMESTAMP(6),
                    PRIMARY KEY (environment, account_id))
                """);
        legacyJdbc.update("""
                INSERT INTO quant_income_sync_state(
                    environment,account_id,status,phase,cursor,window_from,window_to,covered_from,covered_to,
                    last_success_at,last_attempt_at,last_error,pages,inserted_count,duplicate_count,run_id,run_started_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, "DEMO", "LEGACY-UID", "COMPLETE", "DONE", null, 1L, 2L, 1L, 2L,
                null, null, null, 3, 300, 0, "legacy-run", null);

        new QuantIncomeCalendarSchema(legacyJdbc).initialize();

        assertEquals("LEGACY-UID", legacyJdbc.queryForObject("""
                SELECT account_id FROM quant_income_sync_state WHERE environment='DEMO'
                """, String.class));
        assertNull(legacyJdbc.queryForObject("""
                SELECT credential_version FROM quant_income_sync_state WHERE environment='DEMO'
                """, String.class));
        legacyJdbc.update("""
                UPDATE quant_income_sync_state SET status='NEEDS_RECONCILIATION'
                WHERE environment='DEMO' AND account_id='LEGACY-UID'
                """);
        assertEquals("NEEDS_RECONCILIATION", legacyJdbc.queryForObject("""
                SELECT status FROM quant_income_sync_state WHERE environment='DEMO'
                """, String.class));
    }

    @Test
    void repeatedSyncKeepsOneBillPerEnvironmentAccountAndBillId() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        when(gateway.incomeBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode()
                .add(bill("1", "2026-12-18T01:00:00Z", "2", "3", "10", "-1", "BTC-USDT-SWAP"))
                .add(bill("2", "2026-12-18T02:00:00Z", "8", "173", "-2", "0", "BTC-USDT-SWAP")));
        var service = service(now, properties(7));
        service.sync("OKX-DEMO-UID");
        var second = service.sync("OKX-DEMO-UID");
        assertTrue(second.path("duplicateBills").asInt() >= 2);
        assertEquals(2, store.bills("OKX-DEMO-UID", 0, Long.MAX_VALUE, false).size());
        assertEquals(0, store.bills("OTHER", 0, Long.MAX_VALUE, false).size());
    }

    @Test
    void sameBillIdWithChangedEconomicsFailsClosedAndKeepsOriginalRawBill() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        when(gateway.incomeBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode()
                .add(bill("7", "2026-12-18T05:00:00Z", "2", "3", "10", "-1", "BTC-USDT-SWAP")));
        var service = service(now, properties(7));
        service.sync("OKX-DEMO-UID");
        String original = store.contentHash("OKX-DEMO-UID", "7").orElseThrow();
        when(gateway.incomeBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode()
                .add(bill("7", "2026-12-18T05:00:00Z", "2", "3", "99", "-1", "BTC-USDT-SWAP")));
        assertThrows(ResponseStatusException.class, () -> service.sync("OKX-DEMO-UID"));
        assertEquals(original, store.contentHash("OKX-DEMO-UID", "7").orElseThrow());
        assertEquals(10, store.bills("OKX-DEMO-UID", 0, Long.MAX_VALUE, false).getFirst().pnl().intValue());
        assertTrue(store.state("OKX-DEMO-UID").lastError().contains("不一致"));
    }

    @Test
    void fundingOnlyAndTransferOnlyDaysAreNotTreatedAsZeroProfitOrTradingDays() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        when(gateway.incomeBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode()
                .add(bill("9001", "2026-12-17T01:00:00Z", "8", "173", "-3", "0", "BTC-USDT-SWAP")));
        when(gateway.transferBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode()
                .add(transfer("9002", "2026-12-16T01:00:00Z", "11", "100")));
        var service = service(now, properties(7));
        service.sync("OKX-DEMO-UID");
        var funding = service.day("OKX-DEMO-UID", "2026-12-17");
        var transfer = service.day("OKX-DEMO-UID", "2026-12-16");
        assertEquals("FUNDING_ONLY", funding.at("/day/activity").asText());
        assertEquals(-3, funding.at("/day/netRealizedPnl").asInt());
        assertEquals("TRANSFER_ONLY", transfer.at("/day/activity").asText());
        assertEquals(0, transfer.at("/day/netRealizedPnl").asInt());
        assertEquals(100, transfer.at("/day/transferIn").asInt());
    }

    @Test
    void missingAndPartialDatesAreExplicitGapsAndNeverZero() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        when(gateway.incomeBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode());
        var service = service(now, properties(1));
        var beforeAnySync = service.month("OKX-DEMO-UID", "2026-11");
        assertEquals("GAP", beforeAnySync.at("/days/0/status").asText());
        assertEquals("NEVER_SYNCED", beforeAnySync.at("/days/0/gapReason").asText());
        assertTrue(beforeAnySync.at("/days/0/netRealizedPnl").isNull());

        service.sync("OKX-DEMO-UID");
        var month = service.month("OKX-DEMO-UID", "2026-12");
        assertEquals("GAP", month.at("/days/0/status").asText());
        assertEquals("BEFORE_EARLIEST_VERIFIABLE", month.at("/days/0/gapReason").asText());
        assertEquals("PARTIAL", month.at("/days/17/status").asText());
        assertTrue(month.path("coverage").path("earliestVerifiedAt").asText().startsWith("2026-12-17T06:00:00Z"));
        assertFalse(month.path("coverage").path("gaps").isEmpty());
    }

    @Test
    void calendarRangeTotalsEqualItem15ForTheSameAccountAndWindow() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        ArrayNode incomeRows = mapper.createArrayNode()
                .add(bill("1", "2026-12-17T01:00:00Z", "2", "3", "100", "-2", "BTC-USDT-SWAP"))
                .add(bill("2", "2026-12-17T02:00:00Z", "8", "173", "-3", "0", "BTC-USDT-SWAP"))
                .add(transfer("3", "2026-12-16T01:00:00Z", "11", "1000"));
        when(gateway.incomeBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(incomeRows);
        when(gateway.transferBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode()
                .add(transfer("3", "2026-12-16T01:00:00Z", "11", "1000"))
                .add(transfer("4", "2026-12-16T02:00:00Z", "12", "-300")));
        var calendar = service(now, properties(7));
        calendar.sync("OKX-DEMO-UID");
        var item15 = new QuantIncomeService(gateway, mapper, Clock.fixed(now, ZoneOffset.UTC)).income();
        LocalDate from = Instant.parse(item15.path("from").asText()).atZone(BEIJING).toLocalDate();
        LocalDate to = Instant.parse(item15.path("asOf").asText()).atZone(BEIJING).toLocalDate();
        var range = calendar.range("OKX-DEMO-UID", from.toString(), to.toString());
        assertEquals(0, item15.path("netRealizedPnl").decimalValue()
                .compareTo(range.at("/totals/netRealizedPnl").decimalValue()));
        assertEquals(0, item15.path("grossRealizedPnl").decimalValue()
                .compareTo(range.at("/totals/grossRealizedPnl").decimalValue()));
        assertEquals(0, item15.path("tradingFees").decimalValue()
                .compareTo(range.at("/totals/tradingFees").decimalValue()));
        assertEquals(0, item15.path("fundingPnl").decimalValue()
                .compareTo(range.at("/totals/fundingPnl").decimalValue()));
        assertEquals(item15.path("billCount").asInt(), range.at("/totals/incomeBillCount").asInt());
        assertEquals(0, item15.at("/transfers/transferIn").decimalValue()
                .compareTo(range.at("/totals/transferIn").decimalValue()));
        assertEquals(0, item15.at("/transfers/transferOut").decimalValue()
                .compareTo(range.at("/totals/transferOut").decimalValue()));
        assertTrue(range.at("/checks/sumMatches").asBoolean());
    }

    @Test
    void environmentAndAccountArePartOfTheDeduplicationKey() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        when(gateway.incomeBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode()
                .add(bill("1", "2026-12-17T01:00:00Z", "2", "3", "10", "-1", "BTC-USDT-SWAP")));
        var demo = service(now, properties(7));
        demo.sync("OKX-DEMO-UID");
        var realGateway = mock(OkxTradingGateway.class);
        when(realGateway.configured()).thenReturn(true);
        when(realGateway.stableAccountId()).thenReturn("OKX-REAL-UID");
        stubBinding(realGateway, OkxTradingEnvironment.REAL, "OKX-REAL-UID");
        when(realGateway.incomeBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode()
                .add(bill("1", "2026-12-17T01:00:00Z", "2", "3", "99", "-1", "BTC-USDT-SWAP")));
        when(realGateway.transferBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode());
        var realStore = new QuantIncomeCalendarStore(jdbc, mapper,
                new DataSourceTransactionManager(jdbc.getDataSource()), OkxTradingEnvironment.REAL);
        var real = new QuantIncomeCalendarService(realGateway, realStore, mapper, Clock.fixed(now, ZoneOffset.UTC),
                OkxTradingEnvironment.REAL, properties(7));
        real.sync("OKX-REAL-UID");
        assertEquals(10, store.bills("OKX-DEMO-UID", 0, Long.MAX_VALUE, false).getFirst().pnl().intValue());
        assertEquals(99, realStore.bills("OKX-REAL-UID", 0, Long.MAX_VALUE, false).getFirst().pnl().intValue());
    }

    @Test
    void disablingReadAndSyncPathKeepsRawBillsForRollbackAndReenable() {
        Instant now = Instant.parse("2026-12-18T06:00:00Z");
        when(gateway.incomeBills(anyLong(), anyLong(), nullable(String.class))).thenReturn(mapper.createArrayNode()
                .add(bill("1", "2026-12-17T01:00:00Z", "2", "3", "10", "-1", "BTC-USDT-SWAP")));
        var properties = properties(7);
        var service = service(now, properties);
        service.sync("OKX-DEMO-UID");
        properties.setReadEnabled(false);
        assertFalse(service.month("OKX-DEMO-UID", "2026-12").path("enabled").asBoolean());
        properties.setSyncEnabled(false);
        var disabled = service.sync("OKX-DEMO-UID");
        assertEquals("DISABLED", disabled.path("status").asText());
        assertEquals(1, store.bills("OKX-DEMO-UID", 0, Long.MAX_VALUE, false).size());
        properties.setReadEnabled(true);
        properties.setSyncEnabled(true);
        assertEquals(9, service.day("OKX-DEMO-UID", "2026-12-17").at("/day/netRealizedPnl").asInt());
    }

    private QuantIncomeCalendarService service(Instant now, QuantIncomeCalendarProperties properties) {
        return new QuantIncomeCalendarService(gateway, store, mapper, Clock.fixed(now, ZoneOffset.UTC),
                OkxTradingEnvironment.DEMO, properties);
    }

    private QuantIncomeCalendarProperties properties(int lookbackDays) {
        var properties = new QuantIncomeCalendarProperties();
        properties.setInitialLookbackDays(lookbackDays);
        properties.setOverlapDays(1);
        properties.setMaxPages(50);
        properties.setScanBudgetMs(30_000);
        properties.setMaxDayItems(1_000);
        properties.setReadEnabled(true);
        properties.setSyncEnabled(true);
        properties.setRealSyncEnabled(true);
        return properties;
    }

    private static final class BoundFakeGateway extends OKXDemoGateway {
        private final ObjectMapper mapper;
        private final ArrayNode firstPage;
        private final ArrayNode secondPage;
        private final boolean switchBeforeFirstResponse;
        private final boolean switchAfterFirstPageCommit;
        private String uid = "OLD-UID";
        private String credentialVersion = "a".repeat(64);
        private long revision = 1;
        private int incomeCalls;
        private boolean switched;

        BoundFakeGateway(ObjectMapper mapper, ArrayNode firstPage, ArrayNode secondPage,
                         boolean switchBeforeFirstResponse, boolean switchAfterFirstPageCommit) {
            super(mapper, "https://openapi.okx.com", "old-key", "old-secret", "old-passphrase");
            this.mapper = mapper;
            this.firstPage = firstPage;
            this.secondPage = secondPage;
            this.switchBeforeFirstResponse = switchBeforeFirstResponse;
            this.switchAfterFirstPageCommit = switchAfterFirstPageCommit;
        }

        @Override
        public boolean configured() {
            return true;
        }

        @Override
        OkxTradingGateway.BillBinding requireBillBinding() {
            return currentBinding();
        }

        @Override
        JsonNode incomeBills(long begin, long end, String after, OkxTradingGateway.BillBinding binding) {
            requireBinding(binding);
            incomeCalls++;
            if (switchBeforeFirstResponse && !switched && incomeCalls == 1) {
                switchAccount();
                return firstPage;
            }
            if (!switched || !switchBeforeFirstResponse) {
                if (incomeCalls == 1) return firstPage;
                if (incomeCalls == 2) return secondPage;
            }
            return mapper.createArrayNode();
        }

        @Override
        JsonNode transferBills(long begin, long end, String after, OkxTradingGateway.BillBinding binding) {
            requireBinding(binding);
            return mapper.createArrayNode();
        }

        @Override
        <T> T withBillBinding(OkxTradingGateway.BillBinding binding, Supplier<T> action) {
            requireBinding(binding);
            T result = action.get();
            if (switchAfterFirstPageCommit && !switched
                    && result instanceof QuantIncomeCalendarStore.PageOutcome outcome
                    && outcome.rows() == 100) {
                switchAccount();
            }
            return result;
        }

        private OkxTradingGateway.BillBinding currentBinding() {
            return new OkxTradingGateway.BillBinding("DEMO", uid, credentialVersion, revision);
        }

        private void requireBinding(OkxTradingGateway.BillBinding binding) {
            if (!currentBinding().equals(binding))
                throw new OkxTradingGateway.BillBindingPendingException("模拟凭证切换，账单页待核对。");
        }

        private void switchAccount() {
            uid = "NEW-UID";
            credentialVersion = "b".repeat(64);
            revision++;
            switched = true;
        }
    }

    private void stubBinding(OkxTradingGateway target, OkxTradingEnvironment environment, String uid) {
        var binding = new OkxTradingGateway.BillBinding(environment.name(), uid, "a".repeat(64), 0L);
        when(target.requireBillBinding()).thenReturn(binding);
        when(target.withBillBinding(any(OkxTradingGateway.BillBinding.class),
                org.mockito.ArgumentMatchers.<Supplier<?>>any()))
                .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        when(target.incomeBills(anyLong(), anyLong(), nullable(String.class),
                any(OkxTradingGateway.BillBinding.class)))
                .thenAnswer(invocation -> target.incomeBills(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2)));
        when(target.transferBills(anyLong(), anyLong(), nullable(String.class),
                any(OkxTradingGateway.BillBinding.class)))
                .thenAnswer(invocation -> target.transferBills(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2)));
    }

    private ArrayNode page(int firstId, int count) {
        ArrayNode rows = mapper.createArrayNode();
        for (int index = 0; index < count; index++) {
            rows.add(bill(Integer.toString(firstId + index), "2026-12-17T01:00:00Z",
                    "2", "3", "1", "-0.1", "BTC-USDT-SWAP"));
        }
        return rows;
    }

    private ObjectNode bill(String id, String ts, String type, String subType, String pnl, String fee,
                            String instId) {
        BigDecimal profit = new BigDecimal(pnl), charge = new BigDecimal(fee);
        return mapper.createObjectNode().put("billId", id).put("ts", Instant.parse(ts).toEpochMilli())
                .put("type", type).put("subType", subType).put("ccy", "USDT")
                .put("instType", "SWAP").put("ctType", "linear").put("instId", instId)
                .put("mgnMode", "isolated").put("ordId", "order-" + id)
                .put("pnl", profit).put("fee", charge).put("balChg", profit.add(charge))
                .put("bal", "1000").put("sz", "1").put("px", "100");
    }

    private ObjectNode transfer(String id, String ts, String subType, String amount) {
        return mapper.createObjectNode().put("billId", id).put("ts", Instant.parse(ts).toEpochMilli())
                .put("type", "1").put("subType", subType).put("ccy", "USDT")
                .put("balChg", new BigDecimal(amount)).put("pnl", "0").put("fee", "0");
    }
}
