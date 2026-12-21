package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class QuantCapitalEfficiencyServiceTest {
    private static final Instant FROM = Instant.parse("2026-12-18T00:00:00Z");
    private static final Instant TO = FROM.plus(Duration.ofHours(1));
    private static final String ACCOUNT_A = "acct-demo-a";
    private static final String ACCOUNT_B = "acct-demo-b";

    private ObjectMapper mapper;
    private JdbcTemplate jdbc;
    private QuantEquitySnapshotRepository snapshots;
    private QuantIncomeCalendarStore ledger;
    private QuantEquipmentFixture fixture;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:capital-efficiency-" + UUID.randomUUID()
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        new QuantEquitySnapshotSchema(jdbc).initialize();
        new QuantIncomeCalendarSchema(jdbc).initialize();
        snapshots = new QuantEquitySnapshotRepository(jdbc);
        ledger = new QuantIncomeCalendarStore(jdbc, mapper,
                new DataSourceTransactionManager(dataSource), OkxTradingEnvironment.DEMO);
        fixture = new QuantEquipmentFixture(ACCOUNT_A);
    }

    @Test
    void reportMatchesTheHandCalculationAndTransfersNeverEnterNetIncome() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(10)), "200", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(25)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(45)), "0", true);
        insertSnapshot(ACCOUNT_A, TO, "0", true);
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(trade("101", FROM.plus(Duration.ofMinutes(30)), "-18", "-2")),
                java.util.List.of(transfer("201", FROM.plus(Duration.ofMinutes(40)), "11", "1000")));

        JsonNode report = fixture.service(TO, 1200).report(FROM.toString(), TO.toString());

        assertTrue(report.path("enabled").asBoolean());
        assertEquals("ACCOUNT_CAPITAL_EFFICIENCY", report.path("scope").asText());
        assertEquals("USDT", report.path("currency").asText());
        assertEquals(ACCOUNT_A, report.path("accountId").asText());
        assertTrue(report.path("coverage").path("complete").asBoolean());
        assertTrue(report.path("complete").asBoolean());
        assertTrue(report.path("scopeAligned").asBoolean());
        assertTrue(report.path("efficiencyAvailable").asBoolean());
        assertEquals("NONE", report.at("/efficiency/annualization").asText());
        assertDecimal("3600", report.at("/coverage/coverageSeconds"));
        assertDecimal("100", report.at("/denominator/averageOccupiedUsdt"));
        assertDecimal("360000", report.at("/denominator/capitalTimeUsdtSeconds"));
        assertDecimal("-20", report.at("/numerator/netRealizedPnl"));
        assertDecimal("1000", report.at("/numerator/transferIn"));
        assertEquals(1, report.at("/numerator/tradeBillCount").asInt());
        assertEquals(1, report.at("/numerator/transferBillCount").asInt());
        assertDecimal("-0.2", report.at("/efficiency/ratio"));
        assertDecimal("-20", report.at("/efficiency/percent"));
        assertEquals(4, report.at("/samples/validIntervalCount").asInt());
        assertEquals(1, report.at("/samples/zeroMarginIntervalCount").asInt());
    }

    @Test
    void transferOnlyLedgerHasZeroNetIncomeAndZeroIntervalEfficiency() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "100", true);
        insertSnapshot(ACCOUNT_A, TO, "100", true);
        seedLedger(ACCOUNT_A, FROM, TO, java.util.List.of(),
                java.util.List.of(transfer("301", FROM.plus(Duration.ofMinutes(20)), "11", "500")));

        JsonNode report = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());

        assertTrue(report.path("complete").asBoolean());
        assertTrue(report.path("efficiencyAvailable").asBoolean());
        assertDecimal("0", report.at("/numerator/netRealizedPnl"));
        assertDecimal("500", report.at("/numerator/transferIn"));
        assertDecimal("100", report.at("/denominator/averageOccupiedUsdt"));
        assertDecimal("0", report.at("/efficiency/ratio"));
        assertDecimal("0", report.at("/efficiency/percent"));
        assertEquals(0, report.at("/numerator/tradeBillCount").asInt());
        assertEquals(1, report.at("/numerator/transferBillCount").asInt());
    }

    @Test
    void missingMarginAndLongGapAreReportedAndWithholdEfficiency() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(10)), "200", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(25)), null, false);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(45)), "100", true);
        insertSnapshot(ACCOUNT_A, TO, "100", true);
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(trade("102", FROM.plus(Duration.ofMinutes(30)), "-20", "0")),
                java.util.List.of());

        JsonNode report = fixture.service(TO, 1200).report(FROM.toString(), TO.toString());

        assertTrue(report.path("enabled").asBoolean());
        assertFalse(report.path("coverageComplete").asBoolean());
        assertFalse(report.path("scopeAligned").asBoolean());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertTrue(report.at("/efficiency/ratio").isNull());
        assertTrue(report.at("/efficiency/percent").isNull());
        assertTrue(report.at("/denominator/averageOccupiedUsdt").isNumber());
        assertTrue(report.at("/coverage/gaps").isArray());
        assertTrue(report.at("/coverage/gaps").findValuesAsText("reason")
                .contains("MARGIN_UNAVAILABLE"));
        assertTrue(report.at("/reasonCodes").toString().contains("DENOMINATOR_COVERAGE_INCOMPLETE"));
        assertDecimal("-20", report.at("/numerator/netRealizedPnl"));
    }

    @Test
    void ledgerCoverageThatEndsBeforeTheSnapshotWindowMakesScopesMismatch() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "100", true);
        insertSnapshot(ACCOUNT_A, TO, "100", true);
        seedLedger(ACCOUNT_A, FROM, TO.minus(Duration.ofMinutes(30)),
                java.util.List.of(trade("103", FROM.plus(Duration.ofMinutes(10)), "5", "0")),
                java.util.List.of());

        JsonNode report = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());

        assertTrue(report.path("coverageComplete").asBoolean());
        assertFalse(report.path("scopeAligned").asBoolean());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertTrue(report.at("/efficiency/ratio").isNull());
        assertTrue(report.at("/numerator/netRealizedPnl").isNull());
        assertEquals("INCOME_COVERAGE_END_GAP", report.at("/numerator/reasonCode").asText());
        assertTrue(report.at("/reasonCodes").toString().contains("INCOME_COVERAGE_END_GAP"));
    }

    @Test
    void longGapIsVisibleInTheApiAndNeverProducesAnEfficiencyNumber() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(25)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "100", true);
        seedLedger(ACCOUNT_A, FROM, FROM.plus(Duration.ofMinutes(30)),
                java.util.List.of(trade("105", FROM.plus(Duration.ofMinutes(10)), "5", "0")),
                java.util.List.of());

        JsonNode report = fixture.service(FROM.plus(Duration.ofMinutes(30)), 600)
                .report(FROM.toString(), FROM.plus(Duration.ofMinutes(30)).toString());

        assertFalse(report.path("coverageComplete").asBoolean());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertTrue(report.at("/efficiency/ratio").isNull());
        assertTrue(report.at("/coverage/gaps").findValuesAsText("reason").contains("LONG_GAP"));
        assertTrue(report.at("/reasonCodes").toString().contains("DENOMINATOR_COVERAGE_INCOMPLETE"));
        assertDecimal("100", report.at("/denominator/averageOccupiedUsdt"));
    }

    @Test
    void allZeroOccupationIsVerifiedButTheDenominatorIsZero() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "0", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "0", true);
        insertSnapshot(ACCOUNT_A, TO, "0", true);
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(trade("106", FROM.plus(Duration.ofMinutes(10)), "12", "0")),
                java.util.List.of());

        JsonNode report = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());

        assertTrue(report.path("coverageComplete").asBoolean());
        assertTrue(report.path("complete").asBoolean());
        assertTrue(report.path("zeroDenominator").asBoolean());
        assertTrue(report.path("zeroMarginCovered").asBoolean());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertTrue(report.at("/efficiency/ratio").isNull());
        assertDecimal("0", report.at("/denominator/averageOccupiedUsdt"));
        assertDecimal("0", report.at("/denominator/capitalTimeUsdtSeconds"));
        assertTrue(report.at("/reasonCodes").toString().contains("ZERO_AVERAGE_OCCUPIED_CAPITAL"));
    }

    @Test
    void defaultSevenDayWindowAlignsToTheLatestCommonVerifiedCutoff() {
        Instant analysisTo = TO;
        Instant analysisFrom = analysisTo.minus(Duration.ofDays(7));
        Instant requestedAt = analysisTo.plus(Duration.ofMinutes(10));
        insertSnapshot(ACCOUNT_A, analysisFrom.minus(Duration.ofHours(1)), "100", true);
        for (int index = 1; index <= 14; index++) {
            insertSnapshot(ACCOUNT_A, analysisFrom.plus(Duration.ofHours(12L * index)), "100", true);
        }
        seedLedger(ACCOUNT_A, analysisFrom, analysisTo,
                java.util.List.of(trade("107", analysisFrom.plus(Duration.ofHours(24)), "-20", "0")),
                java.util.List.of());

        JsonNode report = fixture.service(requestedAt, 86_400).report(null, null);

        assertEquals(requestedAt.toString(), report.path("requestedTo").asText());
        assertEquals(analysisFrom.toString(), report.path("from").asText());
        assertEquals(analysisTo.toString(), report.path("to").asText());
        assertTrue(report.path("coverageComplete").asBoolean());
        assertTrue(report.path("scopeAligned").asBoolean());
        assertTrue(report.path("efficiencyAvailable").asBoolean());
        assertDecimal("100", report.at("/denominator/averageOccupiedUsdt"));
        assertDecimal("-20", report.at("/efficiency/percent"));
        assertEquals(14, report.at("/samples/validIntervalCount").asInt());
    }

    @Test
    void accountSwitchReadsOnlyTheNewAccountAndAmbiguousIdentityFailsClosed() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "100", true);
        insertSnapshot(ACCOUNT_A, TO, "100", true);
        insertSnapshot(ACCOUNT_B, FROM.minus(Duration.ofMinutes(5)), "200", true);
        insertSnapshot(ACCOUNT_B, FROM.plus(Duration.ofMinutes(30)), "200", true);
        insertSnapshot(ACCOUNT_B, TO, "200", true);
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(trade("104", FROM.plus(Duration.ofMinutes(5)), "10", "0")),
                java.util.List.of());

        fixture.accountId = ACCOUNT_A;
        JsonNode accountA = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());
        assertEquals(ACCOUNT_A, accountA.path("accountId").asText());
        assertDecimal("100", accountA.at("/denominator/averageOccupiedUsdt"));
        assertDecimal("10", accountA.at("/efficiency/percent"));

        fixture.accountId = ACCOUNT_B;
        JsonNode accountB = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());
        assertEquals(ACCOUNT_B, accountB.path("accountId").asText());
        assertDecimal("200", accountB.at("/denominator/averageOccupiedUsdt"));
        assertFalse(accountB.path("efficiencyAvailable").asBoolean());
        assertEquals("INCOME_LEDGER_NOT_SYNCED", accountB.at("/numerator/reasonCode").asText());
        assertTrue(accountB.at("/numerator/netRealizedPnl").isNull());

        fixture.accountId = null;
        JsonNode ambiguous = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());
        assertTrue(ambiguous.path("accountId").isNull());
        assertFalse(ambiguous.path("complete").asBoolean());
        assertEquals("ACCOUNT_ID_UNAVAILABLE", ambiguous.at("/reasonCodes/0").asText());
    }

    @Test
    void unknownIdentityNeverFallsBackToTheOnlyStoredLegacyUid() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "100", true);
        insertSnapshot(ACCOUNT_A, TO, "100", true);
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(trade("110", FROM.plus(Duration.ofMinutes(5)), "10", "0")),
                java.util.List.of());
        fixture.accountId = null;

        JsonNode report = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());

        assertTrue(report.path("accountId").isNull());
        assertEquals("ACCOUNT_ID_UNAVAILABLE", report.at("/reasonCodes/0").asText());
        assertTrue(report.path("enabled").asBoolean());
        assertFalse(report.path("complete").asBoolean());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertTrue(report.at("/denominator/averageOccupiedUsdt").isNull());
        assertTrue(report.at("/numerator/netRealizedPnl").isNull());
        assertEquals(0, report.at("/samples/inputCount").asInt());
        assertDecimal("0", report.at("/coverage/coverageSeconds"));
    }

    @Test
    void expiredTailCounterexampleIsCoveredOnlyUntilTheOriginalSampleDeadline() {
        Instant analysisTo = FROM.plus(Duration.ofMinutes(12));
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(10)), "100", true);
        seedLedger(ACCOUNT_A, FROM, analysisTo,
                java.util.List.of(), java.util.List.of());

        JsonNode report = fixture.service(analysisTo, 1200)
                .report(FROM.toString(), analysisTo.toString());

        assertDecimal("600", report.at("/coverage/coverageSeconds"));
        assertDecimal("120000", report.at("/coverage/expiredMilliseconds"));
        assertDecimal("100", report.at("/denominator/averageOccupiedUsdt"));
        assertFalse(report.path("coverageComplete").asBoolean());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertTrue(report.at("/efficiency/ratio").isNull());
        assertEquals("SAMPLE_EXPIRED", report.at("/coverage/gaps/0/reason").asText());
        assertEquals(FROM.plus(Duration.ofMinutes(10)).toString(),
                report.at("/coverage/gaps/0/from").asText());
        assertEquals(analysisTo.toString(), report.at("/coverage/gaps/0/to").asText());
        assertEquals(FROM.toString(), report.at("/coverage/coveredSegments/0/from").asText());
        assertEquals(FROM.plus(Duration.ofMinutes(10)).toString(),
                report.at("/coverage/coveredSegments/0/to").asText());
        assertTrue(report.at("/samples/outsideAnchorUsed").asBoolean());
        assertTrue(report.at("/reasonCodes").toString().contains("SAMPLE_EXPIRED"));
    }

    @Test
    void missingSnapshotsWithACompleteLedgerWithholdTheDenominatorAndEfficiency() {
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(trade("116", FROM.plus(Duration.ofMinutes(10)), "10", "0")),
                java.util.List.of());

        JsonNode report = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());

        assertDecimal("0", report.at("/coverage/coverageSeconds"));
        assertFalse(report.at("/denominator/available").asBoolean());
        assertTrue(report.at("/denominator/capitalTimeUsdtSeconds").isNull());
        assertTrue(report.at("/denominator/capitalTimeUsdtHours").isNull());
        assertTrue(report.at("/denominator/averageOccupiedUsdt").isNull());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertTrue(report.at("/efficiency/ratio").isNull());
        assertTrue(report.at("/coverage/gaps").findValuesAsText("reason")
                .contains("NO_LEFT_ANCHOR"));
        assertEquals(1, report.at("/coverage/gapCount").asInt());
    }

    @Test
    void runningSyncReusesOnlyACommittedWatermarkThatCoversTheQueryRange() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "100", true);
        insertSnapshot(ACCOUNT_A, TO, "100", true);
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(trade("111", FROM.plus(Duration.ofMinutes(10)), "10", "0")),
                java.util.List.of());
        Instant nextFrom = TO.plusSeconds(1);
        Instant nextTo = TO.plus(Duration.ofMinutes(30));
        ledger.beginOrResume(ACCOUNT_A, nextFrom.toEpochMilli(), nextTo.toEpochMilli(), nextTo);

        JsonNode covered = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());

        assertTrue(covered.path("coverageComplete").asBoolean());
        assertTrue(covered.path("scopeAligned").asBoolean());
        assertTrue(covered.path("efficiencyAvailable").asBoolean());
        assertDecimal("10", covered.at("/efficiency/percent"));
        assertEquals("RUNNING", covered.at("/numerator/watermark/syncStatus").asText());
        assertTrue(covered.at("/numerator/watermark/committed").asBoolean());
        assertTrue(covered.at("/numerator/watermark/reused").asBoolean());
        assertTrue(covered.at("/numerator/watermark/queryCovered").asBoolean());
        assertEquals(FROM.toString(), covered.at("/numerator/watermark/coveredFrom").asText());
        assertEquals(TO.toString(), covered.at("/numerator/watermark/coveredTo").asText());
        assertEquals(nextFrom.toString(), covered.at("/numerator/watermark/windowFrom").asText());
        assertEquals(nextTo.toString(), covered.at("/numerator/watermark/windowTo").asText());
        assertFalse(covered.at("/numerator/watermark/runId").asText().isBlank());
        assertTrue(covered.path("message").asText().contains("沿用"));

        Instant extendedTo = TO.plus(Duration.ofMinutes(5));
        JsonNode extended = fixture.service(extendedTo, 2400)
                .report(FROM.toString(), extendedTo.toString());

        assertFalse(extended.path("efficiencyAvailable").asBoolean());
        assertFalse(extended.at("/numerator/watermark/reused").asBoolean());
        assertFalse(extended.at("/numerator/watermark/queryCovered").asBoolean());
        assertEquals("INCOME_COVERAGE_END_GAP",
                extended.at("/numerator/watermark/reasonCode").asText());
        assertEquals("INCOME_COVERAGE_END_GAP", extended.at("/numerator/reasonCode").asText());
    }

    @Test
    void runningSyncWithoutAnyCommittedWatermarkFailsClosed() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "100", true);
        insertSnapshot(ACCOUNT_A, TO, "100", true);
        ledger.beginOrResume(ACCOUNT_A, FROM.toEpochMilli(), TO.toEpochMilli(), TO);
        ledger.applyPage(ACCOUNT_A, "INCOME", "cursor-100",
                array(java.util.List.of(
                        trade("117", FROM.plus(Duration.ofMinutes(10)), "10", "0"))), TO);

        JsonNode report = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());

        assertTrue(report.path("coverageComplete").asBoolean());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertEquals("INCOME_SYNC_INCOMPLETE", report.at("/numerator/reasonCode").asText());
        assertEquals("RUNNING", report.at("/numerator/watermark/syncStatus").asText());
        assertFalse(report.at("/numerator/watermark/committed").asBoolean());
        assertFalse(report.at("/numerator/watermark/reused").asBoolean());
        assertTrue(report.at("/numerator/netRealizedPnl").isNull());
        assertEquals("cursor-100", ledger.state(ACCOUNT_A).cursor());
        assertEquals(1, ledger.state(ACCOUNT_A).pages());
    }

    @Test
    void overlappingRunningWindowDoesNotMixUncommittedPagesIntoACommittedWatermark() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "100", true);
        insertSnapshot(ACCOUNT_A, TO, "100", true);
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(trade("118", FROM.plus(Duration.ofMinutes(10)), "10", "0")),
                java.util.List.of());
        ledger.beginOrResume(ACCOUNT_A, FROM.toEpochMilli(), TO.toEpochMilli(), TO);

        JsonNode report = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());

        assertTrue(report.path("coverageComplete").asBoolean());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertEquals("INCOME_SYNC_IN_PROGRESS", report.at("/numerator/reasonCode").asText());
        assertEquals("INCOME_SYNC_IN_PROGRESS", report.at("/numerator/watermark/reasonCode").asText());
        assertEquals("RUNNING", report.at("/numerator/watermark/syncStatus").asText());
        assertTrue(report.at("/numerator/watermark/committed").asBoolean());
        assertTrue(report.at("/numerator/watermark/queryCovered").asBoolean());
        assertFalse(report.at("/numerator/watermark/reused").asBoolean());
        assertTrue(report.at("/numerator/netRealizedPnl").isNull());
    }

    @Test
    void credentialVersionChangingDuringReadFailsClosed() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "100", true);
        insertSnapshot(ACCOUNT_A, TO, "100", true);
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(trade("112", FROM.plus(Duration.ofMinutes(10)), "10", "0")),
                java.util.List.of());
        fixture.rotateOnNextVersionRead = true;

        JsonNode report = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());

        assertTrue(report.path("accountId").isNull());
        assertEquals("ACCOUNT_IDENTITY_CHANGED", report.at("/reasonCodes/0").asText());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertTrue(report.at("/denominator/averageOccupiedUsdt").isNull());
        assertTrue(report.at("/numerator/netRealizedPnl").isNull());
    }

    @Test
    void billWindowIncludesFromAndExcludesExclusiveTo() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "100", true);
        insertSnapshot(ACCOUNT_A, TO, "100", true);
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(
                        trade("113", FROM, "10", "0"),
                        trade("114", TO, "99", "0")),
                java.util.List.of());

        JsonNode report = fixture.service(TO, 2400).report(FROM.toString(), TO.toString());

        assertDecimal("10", report.at("/numerator/netRealizedPnl"));
        assertEquals(1, report.at("/numerator/tradeBillCount").asInt());
        assertDecimal("10", report.at("/efficiency/percent"));
    }

    @Test
    void sameWindowRecomputeReturnsTheSameCoverageAndEfficiency() {
        insertSnapshot(ACCOUNT_A, FROM.minus(Duration.ofMinutes(5)), "100", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(10)), "200", true);
        insertSnapshot(ACCOUNT_A, FROM.plus(Duration.ofMinutes(30)), "50", true);
        insertSnapshot(ACCOUNT_A, TO, "50", true);
        seedLedger(ACCOUNT_A, FROM, TO,
                java.util.List.of(trade("115", FROM.plus(Duration.ofMinutes(15)), "-20", "-1")),
                java.util.List.of());

        QuantCapitalEfficiencyService service = fixture.service(TO, 2400);
        JsonNode first = service.report(FROM.toString(), TO.toString());
        JsonNode second = service.report(FROM.toString(), TO.toString());

        assertEquals(first, second);
        assertTrue(first.path("efficiencyAvailable").asBoolean());
        assertDecimal("3600", first.at("/coverage/coverageSeconds"));
        assertDecimal("-21", first.at("/numerator/netRealizedPnl"));
    }

    @Test
    void disabledFlagReturnsNoDataAndTheOriginalIncomePageCanRemainTheFallback() {
        QuantCapitalEfficiencyProperties disabled = new QuantCapitalEfficiencyProperties();
        disabled.setReadEnabled(false);
        QuantCapitalEfficiencyService service = new QuantCapitalEfficiencyService(
                new FakeSource(OkxTradingEnvironment.DEMO, ACCOUNT_A), snapshots,
                new QuantEquitySnapshotProperties(), ledger, disabled, mapper, Clock.fixed(TO, ZoneOffset.UTC));
        JsonNode report = service.report(null, null);
        assertFalse(report.path("enabled").asBoolean());
        assertFalse(report.path("complete").asBoolean());
        assertFalse(report.path("efficiencyAvailable").asBoolean());
        assertEquals("CAPITAL_EFFICIENCY_DISABLED", report.at("/reasonCodes/0").asText());
        assertTrue(report.at("/efficiency/ratio").isNull());
    }

    private void insertSnapshot(String accountId, Instant sampledAt, String margin, boolean marginComplete) {
        long at = sampledAt.toEpochMilli();
        BigDecimal value = margin == null ? null : new BigDecimal(margin);
        snapshots.insertIfAbsent(new QuantEquitySnapshotRepository.Row(
                "DEMO", accountId, 300, at, at, "USDT", new BigDecimal("1000"),
                value, marginComplete ? "OKX_BALANCE_USDT_IMR" : null,
                null, null, null, null, null, null, null, false,
                true, marginComplete, false, marginComplete ? "OK" : "MARGIN_UNAVAILABLE", null, at));
    }

    private void seedLedger(String accountId, Instant from, Instant to,
                            java.util.List<ObjectNode> incomeRows,
                            java.util.List<ObjectNode> transferRows) {
        ledger.beginOrResume(accountId, from.toEpochMilli(), to.toEpochMilli(), to);
        ledger.applyPage(accountId, "TRANSFER", null, array(incomeRows), to);
        ledger.applyPage(accountId, "DONE", null, array(transferRows), to);
        ledger.completeRun(accountId, to);
    }

    private ArrayNode array(java.util.List<ObjectNode> rows) {
        ArrayNode result = mapper.createArrayNode();
        rows.forEach(result::add);
        return result;
    }

    private ObjectNode trade(String billId, Instant ts, String pnl, String fee) {
        BigDecimal pnlValue = new BigDecimal(pnl);
        BigDecimal feeValue = new BigDecimal(fee);
        return mapper.createObjectNode().put("billId", billId).put("type", "2")
                .put("subType", "3").put("ccy", "USDT").put("instType", "SWAP")
                .put("ctType", "linear").put("instId", "BTC-USDT-SWAP").put("mgnMode", "isolated")
                .put("ordId", "order-" + billId).put("ts", Long.toString(ts.toEpochMilli()))
                .put("pnl", pnl).put("fee", fee).put("balChg", pnlValue.add(feeValue).toPlainString());
    }

    private ObjectNode transfer(String billId, Instant ts, String subType, String amount) {
        return mapper.createObjectNode().put("billId", billId).put("type", "1")
                .put("subType", subType).put("ccy", "USDT").put("instType", "")
                .put("ctType", "").put("instId", "").put("mgnMode", "")
                .put("ordId", "").put("ts", Long.toString(ts.toEpochMilli()))
                .put("pnl", "0").put("fee", "0").put("balChg", amount);
    }

    private static void assertDecimal(String expected, JsonNode actual) {
        assertTrue(actual.isNumber(), () -> "expected numeric " + expected + " but was " + actual);
        assertEquals(0, new BigDecimal(expected).compareTo(actual.decimalValue()),
                () -> "expected " + expected + " but was " + actual);
    }

    private final class QuantEquipmentFixture {
        private String accountId;
        private long credentialVersion;
        private boolean rotateOnNextVersionRead;

        private QuantEquipmentFixture(String accountId) {
            this.accountId = accountId;
        }

        private QuantCapitalEfficiencyService service(Instant now, int maxGapSeconds) {
            QuantEquitySnapshotProperties snapshotProperties = new QuantEquitySnapshotProperties();
            QuantCapitalEfficiencyProperties properties = new QuantCapitalEfficiencyProperties();
            properties.setReadEnabled(true);
            properties.setMaxGapSeconds(maxGapSeconds);
            return new QuantCapitalEfficiencyService(
                    new FakeSource(OkxTradingEnvironment.DEMO, accountId, credentialVersion,
                            rotateOnNextVersionRead), snapshots,
                    snapshotProperties, ledger, properties, mapper,
                    Clock.fixed(now, ZoneOffset.UTC));
        }
    }

    private static final class FakeSource implements QuantEquitySnapshotSource {
        private final OkxTradingEnvironment environment;
        private final String accountId;
        private long credentialVersion;
        private boolean rotateOnNextVersionRead;

        private FakeSource(OkxTradingEnvironment environment, String accountId) {
            this(environment, accountId, 0, false);
        }

        private FakeSource(OkxTradingEnvironment environment, String accountId,
                           long credentialVersion, boolean rotateOnNextVersionRead) {
            this.environment = environment;
            this.accountId = accountId;
            this.credentialVersion = credentialVersion;
            this.rotateOnNextVersionRead = rotateOnNextVersionRead;
        }

        @Override
        public OkxTradingEnvironment environment() {
            return environment;
        }

        @Override
        public String accountId() {
            return accountId;
        }

        @Override
        public long credentialVersion() {
            long current = credentialVersion;
            if (rotateOnNextVersionRead) {
                rotateOnNextVersionRead = false;
                credentialVersion++;
            }
            return current;
        }

        @Override
        public Observation observe() {
            return new Observation(accountId, false, null, false, null, false, "NOT_USED");
        }

        @Override
        public TransferFlow transferFlow(Instant fromExclusive, Instant toInclusive) {
            return TransferFlow.unavailable("NOT_USED");
        }
    }
}
