package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.server.ResponseStatusException;

class QuantEquitySnapshotServiceTest {
    private static final Instant START = Instant.parse("2026-12-18T00:00:00Z");
    private static final long BASE = START.toEpochMilli();
    private static final long BUCKET_MS = 300_000L;

    @Test
    void sameBucketIsIdempotentAndRestartContinuesFromThePersistedSample() {
        Fixture fixture = new Fixture();
        fixture.observe("1000", "100");
        fixture.clock.set(START.plusSeconds(10));
        var first = fixture.service.sample();
        assertEquals("SAMPLED", first.status());
        assertEquals(1, fixture.rows());
        Instant firstSample = Instant.ofEpochMilli(first.row().sampledAtMs());

        fixture.observe("9999", "999");
        fixture.clock.set(START.plusSeconds(30));
        var duplicate = fixture.service.sample();
        assertEquals("DUPLICATE", duplicate.status());
        assertEquals(first.row().sampledAtMs(), duplicate.row().sampledAtMs());
        assertEquals(1, fixture.source.observeCalls);
        assertEquals(1, fixture.rows());

        fixture.observe("1010", "105");
        fixture.source.flow = new QuantEquitySnapshotSource.TransferFlow(
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0, "empty", true, "OK");
        fixture.clock.set(Instant.ofEpochMilli(BASE + BUCKET_MS + 10_000));
        var restarted = new QuantEquitySnapshotService(
                fixture.source, fixture.repository, fixture.properties, fixture.mapper, fixture.clock);
        var second = restarted.sample();
        assertEquals("SAMPLED", second.status());
        assertEquals(2, fixture.rows());
        assertEquals(firstSample, fixture.source.flowRanges.getFirst().from());
        assertEquals(fixture.clock.instant(), fixture.source.flowRanges.getFirst().to());
        assertEquals(first.row().sampledAtMs(),
                fixture.jdbc.queryForObject("""
                        SELECT sampled_at_ms FROM quant_equity_snapshot WHERE bucket_start_ms=?
                        """, Long.class, BASE));
    }

    @Test
    void knownDepositAndWithdrawalDoNotChangeTransferAdjustedProfit() {
        Fixture fixture = new Fixture();
        fixture.observe("1000", "10");
        fixture.clock.set(START.plusSeconds(10));
        fixture.service.sample();

        fixture.observe("1500", "10");
        fixture.source.flow = new QuantEquitySnapshotSource.TransferFlow(
                new BigDecimal("500"), BigDecimal.ZERO, new BigDecimal("500"), 1, "deposit", true, "OK");
        fixture.clock.set(Instant.ofEpochMilli(BASE + BUCKET_MS + 10_000));
        fixture.service.sample();

        JsonNode deposit = fixture.query("DEMO", START, fixture.clock.instant());
        JsonNode deposited = deposit.path("points").get(1);
        assertEquals(500, deposited.path("equityChangeSincePrevious").decimalValue().intValue());
        assertEquals(500, deposited.path("netExternalFlow").decimalValue().intValue());
        assertEquals(0, deposited.path("transferAdjustedChangeSincePrevious").decimalValue().signum());
        assertEquals(1500, deposited.path("equity").decimalValue().intValue());

        fixture.observe("1200", "10");
        fixture.source.flow = new QuantEquitySnapshotSource.TransferFlow(
                BigDecimal.ZERO, new BigDecimal("-300"), new BigDecimal("-300"), 1, "withdrawal", true, "OK");
        fixture.clock.set(Instant.ofEpochMilli(BASE + 2 * BUCKET_MS + 10_000));
        fixture.service.sample();

        JsonNode withdrawal = fixture.query("DEMO", Instant.ofEpochMilli(BASE + BUCKET_MS), fixture.clock.instant())
                .path("points").get(1);
        assertEquals(-300, withdrawal.path("equityChangeSincePrevious").decimalValue().intValue());
        assertEquals(-300, withdrawal.path("netExternalFlow").decimalValue().intValue());
        assertEquals(0, withdrawal.path("transferAdjustedChangeSincePrevious").decimalValue().signum());
    }

    @Test
    void missingBucketsStayNullAndFlowIsVerifiedAcrossTheGap() {
        Fixture fixture = new Fixture();
        fixture.observe("1000", "10");
        fixture.clock.set(START.plusSeconds(10));
        fixture.service.sample();

        fixture.observe("1500", "10");
        fixture.source.flow = new QuantEquitySnapshotSource.TransferFlow(
                new BigDecimal("200"), BigDecimal.ZERO, new BigDecimal("200"), 1, "deposit", true, "OK");
        fixture.clock.set(Instant.ofEpochMilli(BASE + 3 * BUCKET_MS + 10_000));
        fixture.service.sample();

        JsonNode report = fixture.query("DEMO", START, fixture.clock.instant());
        assertEquals(4, report.path("points").size());
        assertEquals(2, report.path("missingBucketCount").asInt());
        assertEquals(1, report.path("gaps").size());
        assertEquals(2, report.path("gaps").get(0).path("bucketCount").asInt());
        assertEquals("NO_SNAPSHOT", report.path("gaps").get(0).path("reason").asText());
        for (int index = 1; index <= 2; index++) {
            JsonNode missing = report.path("points").get(index);
            assertFalse(missing.path("recorded").asBoolean());
            assertTrue(missing.path("equity").isNull());
            assertTrue(missing.path("transferAdjustedChangeSincePrevious").isNull());
            assertFalse(missing.path("comparisonAnchorOutsideWindow").asBoolean());
            assertEquals("NO_SNAPSHOT", missing.path("reasonCode").asText());
        }
        JsonNode afterGap = report.path("points").get(3);
        assertEquals(500, afterGap.path("equityChangeSincePrevious").decimalValue().intValue());
        assertEquals(200, afterGap.path("netExternalFlow").decimalValue().intValue());
        assertEquals(300, afterGap.path("transferAdjustedChangeSincePrevious").decimalValue().intValue());
        assertFalse(afterGap.path("comparisonAnchorOutsideWindow").asBoolean());
        assertFalse(report.path("coverageComplete").asBoolean());
    }

    @Test
    void queryUsesActualSampledAtInsideTheSameBucketAndKeepsANullGapBeforeTheStart() {
        Fixture fixture = new Fixture();
        fixture.observe("1000", "10");
        fixture.clock.set(START.plusSeconds(12));
        fixture.service.sample();

        JsonNode sameBucket = fixture.query("DEMO", START.plusSeconds(10), START.plusSeconds(20));
        assertEquals(1, sameBucket.path("pointCount").asInt());
        assertEquals(1, sameBucket.path("recordedBucketCount").asInt());
        assertEquals(0, sameBucket.path("missingBucketCount").asInt());
        assertEquals(0, sameBucket.path("excludedSampleCount").asInt());
        JsonNode recorded = sameBucket.path("points").get(0);
        assertTrue(recorded.path("recorded").asBoolean());
        assertEquals(START.plusSeconds(12).toString(), recorded.path("sampledAt").asText());
        assertEquals(START.plusSeconds(12).toEpochMilli(), recorded.path("sampledAtMs").asLong());
        assertFalse(recorded.path("comparisonAnchorOutsideWindow").asBoolean());

        JsonNode afterStart = fixture.query("DEMO", START.plusSeconds(13), START.plusSeconds(20));
        assertEquals(1, afterStart.path("pointCount").asInt());
        assertEquals(0, afterStart.path("recordedBucketCount").asInt());
        assertEquals(1, afterStart.path("missingBucketCount").asInt());
        assertEquals(1, afterStart.path("excludedSampleCount").asInt());
        assertEquals(0, afterStart.path("outsideWindowAnchorCount").asInt());
        assertTrue(afterStart.path("comparisonAnchor").isNull());
        JsonNode missing = afterStart.path("points").get(0);
        assertFalse(missing.path("recorded").asBoolean());
        assertTrue(missing.path("sampledAt").isNull());
        assertTrue(missing.path("equity").isNull());
        assertTrue(missing.path("transferAdjustedChangeSincePrevious").isNull());
        assertEquals("NO_IN_WINDOW_SAMPLE", missing.path("reasonCode").asText());
    }

    @Test
    void outsideWindowAnchorIsReportedSeparatelyAndNeverCountsAsAnInWindowSample() {
        Fixture fixture = new Fixture();
        fixture.observe("1000", "10");
        fixture.clock.set(START.plusSeconds(10));
        fixture.service.sample();

        fixture.observe("1100", "10");
        fixture.source.flow = new QuantEquitySnapshotSource.TransferFlow(
                new BigDecimal("50"), BigDecimal.ZERO, new BigDecimal("50"), 1, "deposit", true, "OK");
        fixture.clock.set(Instant.ofEpochMilli(BASE + BUCKET_MS + 10_000));
        fixture.service.sample();

        JsonNode report = fixture.query("DEMO", START.plusSeconds(11),
                Instant.ofEpochMilli(BASE + BUCKET_MS + 20_000));
        assertEquals(2, report.path("pointCount").asInt());
        assertEquals(1, report.path("recordedBucketCount").asInt());
        assertEquals(1, report.path("missingBucketCount").asInt());
        assertEquals(1, report.path("excludedSampleCount").asInt());
        assertEquals(1, report.path("outsideWindowAnchorCount").asInt());
        assertEquals("NO_IN_WINDOW_SAMPLE", report.path("points").get(0).path("reasonCode").asText());

        JsonNode anchor = report.path("comparisonAnchor");
        assertTrue(anchor.path("outsideQueryWindow").asBoolean());
        assertEquals(START.plusSeconds(10).toEpochMilli(), anchor.path("sampledAtMs").asLong());
        assertEquals(1000, anchor.path("equity").decimalValue().intValue());

        JsonNode point = report.path("points").get(1);
        assertTrue(point.path("recorded").asBoolean());
        assertTrue(point.path("comparisonAnchorOutsideWindow").asBoolean());
        assertEquals(START.plusSeconds(10).toString(), point.path("comparisonFrom").asText());
        assertEquals(100, point.path("equityChangeSincePrevious").decimalValue().intValue());
        assertEquals(50, point.path("netExternalFlow").decimalValue().intValue());
        assertEquals(50, point.path("transferAdjustedChangeSincePrevious").decimalValue().intValue());
    }

    @Test
    void unknownExchangeIdentityNeverFallsBackToTheOnlyStoredAccount() {
        Fixture fixture = new Fixture();
        fixture.observe("1000", "10");
        fixture.clock.set(START.plusSeconds(10));
        fixture.service.sample();
        assertEquals(1, fixture.rows());

        fixture.source.accountId = null;
        fixture.source.observation = new QuantEquitySnapshotSource.Observation(
                null, true, BigDecimal.TEN, true, BigDecimal.ZERO, true, "OK");
        JsonNode history = fixture.service.history(START.toString(), START.plusSeconds(3600).toString());

        assertEquals("PENDING_VERIFICATION", history.path("identityStatus").asText());
        assertTrue(history.path("accountId").isNull());
        assertEquals(0, history.path("recordedBucketCount").asInt());
        assertEquals(0, history.path("points").size());
        assertEquals("ACCOUNT_ID_UNAVAILABLE", history.path("gaps").get(0).path("reason").asText());
        assertEquals(1, fixture.rows());
    }

    @Test
    void credentialSwitchDuringObservationDoesNotWriteAMixedSnapshot() {
        Fixture fixture = new Fixture();
        fixture.observe("1000", "10");
        fixture.source.afterObserve = () -> fixture.source.credentialVersion = 2;
        fixture.clock.set(START.plusSeconds(10));

        var result = fixture.service.sample();
        assertEquals("CREDENTIAL_CHANGED", result.status());
        assertNull(result.row());
        assertEquals(0, fixture.rows());
    }

    @Test
    void credentialSwitchDuringFlowDoesNotWriteAMixedSnapshot() {
        Fixture fixture = new Fixture();
        fixture.observe("1000", "10");
        fixture.clock.set(START.plusSeconds(10));
        fixture.service.sample();

        fixture.observe("1100", "10");
        fixture.source.flow = new QuantEquitySnapshotSource.TransferFlow(
                new BigDecimal("50"), BigDecimal.ZERO, new BigDecimal("50"), 1, "deposit", true, "OK");
        fixture.source.afterFlow = () -> fixture.source.credentialVersion = 2;
        fixture.clock.set(Instant.ofEpochMilli(BASE + BUCKET_MS + 10_000));

        var result = fixture.service.sample();
        assertEquals("IDENTITY_CHANGED", result.status());
        assertNull(result.row());
        assertEquals(1, fixture.rows());
    }

    @Test
    void accountSwitchDuringFlowDoesNotWriteAMixedSnapshotOrLinkHistory() {
        Fixture fixture = new Fixture();
        fixture.observe("1000", "10");
        fixture.clock.set(START.plusSeconds(10));
        fixture.service.sample();

        fixture.observe("1100", "10");
        fixture.source.flow = new QuantEquitySnapshotSource.TransferFlow(
                new BigDecimal("50"), BigDecimal.ZERO, new BigDecimal("50"), 1, "deposit", true, "OK");
        fixture.source.afterFlow = () -> {
            fixture.source.accountId = "other-account";
            fixture.source.credentialVersion = 2;
        };
        fixture.clock.set(Instant.ofEpochMilli(BASE + BUCKET_MS + 10_000));

        var result = fixture.service.sample();
        assertEquals("IDENTITY_CHANGED", result.status());
        assertNull(result.row());
        assertEquals(1, fixture.rows());
        assertEquals(1, fixture.query("DEMO", "99887766", START, fixture.clock.instant())
                .path("recordedBucketCount").asInt());
        assertEquals(0, fixture.query("DEMO", "other-account", START, fixture.clock.instant())
                .path("recordedBucketCount").asInt());
    }

    @Test
    void zeroBalanceAndZeroMarginRemainVerifiedValues() {
        Fixture fixture = new Fixture();
        fixture.observe("0", "0");
        fixture.clock.set(START.plusSeconds(10));
        fixture.service.sample();
        fixture.source.flow = new QuantEquitySnapshotSource.TransferFlow(
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0, "empty", true, "OK");
        fixture.clock.set(Instant.ofEpochMilli(BASE + BUCKET_MS + 10_000));
        fixture.service.sample();

        JsonNode point = fixture.query("DEMO", Instant.ofEpochMilli(BASE + BUCKET_MS), fixture.clock.instant())
                .path("points").get(0);
        assertTrue(point.path("equity").isNumber());
        assertEquals(0, point.path("equity").decimalValue().signum());
        assertTrue(point.path("marginUsed").isNumber());
        assertEquals(0, point.path("marginUsed").decimalValue().signum());
        assertTrue(point.path("valuationComplete").asBoolean());
        assertTrue(point.path("marginComplete").asBoolean());
    }

    @Test
    void environmentsAndStableAccountsNeverShareBuckets() {
        Fixture demo = new Fixture();
        Fixture real = new Fixture(demo.jdbc, OkxTradingEnvironment.REAL);
        demo.observe("1000", "10");
        real.observe("2000", "20");
        demo.clock.set(START.plusSeconds(10));
        real.clock.set(START.plusSeconds(10));
        demo.service.sample();
        real.service.sample();

        assertEquals(2, demo.rows());
        assertEquals(1000, demo.query("DEMO", START, demo.clock.instant()).path("points").get(0)
                .path("equity").decimalValue().intValue());
        assertEquals(2000, real.query("REAL", START, real.clock.instant()).path("points").get(0)
                .path("equity").decimalValue().intValue());

        demo.source.observeCalls = 0;
        demo.source.accountId = "other-account";
        demo.observe("1001", "11");
        demo.clock.set(Instant.ofEpochMilli(BASE + 2 * BUCKET_MS + 10_000));
        demo.service.sample();
        assertEquals(3, demo.rows());
        assertEquals(1, demo.query("DEMO", "99887766", START, demo.clock.instant())
                .path("recordedBucketCount").asInt());
        assertEquals(1, demo.query("DEMO", "other-account", START, demo.clock.instant())
                .path("recordedBucketCount").asInt());
        assertEquals(1001, demo.query("DEMO", "other-account", START, demo.clock.instant())
                .path("points").get(2).path("equity").decimalValue().intValue());
    }

    @Test
    void unavailableMarginAndDisconnectedReadsAreStoredAsNullWithReasons() {
        Fixture fixture = new Fixture();
        fixture.source.observation = new QuantEquitySnapshotSource.Observation(
                fixture.source.accountId, true, new BigDecimal("1200"), true, null, false, "OK");
        fixture.clock.set(START.plusSeconds(10));
        var first = fixture.service.sample();
        assertEquals("MARGIN_UNAVAILABLE", first.row().reasonCode());
        assertNull(first.row().marginUsedUsdt());
        assertEquals(new BigDecimal("1200"), first.row().equityUsdt());

        fixture.source.observation = new QuantEquitySnapshotSource.Observation(
                fixture.source.accountId, false, null, false, null, false, "ACCOUNT_DISCONNECTED");
        fixture.clock.set(Instant.ofEpochMilli(BASE + BUCKET_MS + 10_000));
        var second = fixture.service.sample();
        assertEquals("ACCOUNT_DISCONNECTED", second.row().reasonCode());
        assertNull(second.row().equityUsdt());
        JsonNode point = fixture.query("DEMO", Instant.ofEpochMilli(BASE + BUCKET_MS), fixture.clock.instant())
                .path("points").get(0);
        assertTrue(point.path("recorded").asBoolean());
        assertTrue(point.path("equity").isNull());
        assertTrue(point.path("marginUsed").isNull());
        assertFalse(point.path("complete").asBoolean());
    }

    @Test
    void transferFlowFromAnEquityMissingSampleIsStillDeductedAcrossTheNextValidSample() {
        Fixture fixture = new Fixture();
        fixture.observe("1000", "10");
        fixture.clock.set(START.plusSeconds(10));
        fixture.service.sample();

        fixture.source.observation = new QuantEquitySnapshotSource.Observation(
                fixture.source.accountId, false, null, false, null, false, "ACCOUNT_DISCONNECTED");
        fixture.source.flow = new QuantEquitySnapshotSource.TransferFlow(
                new BigDecimal("40"), BigDecimal.ZERO, new BigDecimal("40"), 1, "gap-in", true, "OK");
        fixture.clock.set(Instant.ofEpochMilli(BASE + BUCKET_MS + 10_000));
        fixture.service.sample();

        fixture.observe("1100", "10");
        fixture.source.flow = new QuantEquitySnapshotSource.TransferFlow(
                new BigDecimal("60"), BigDecimal.ZERO, new BigDecimal("60"), 1, "next-in", true, "OK");
        fixture.clock.set(Instant.ofEpochMilli(BASE + 2 * BUCKET_MS + 10_000));
        fixture.service.sample();

        JsonNode last = fixture.query("DEMO", "99887766", START, fixture.clock.instant())
                .path("points").get(2);
        assertEquals(100, last.path("equityChangeSincePrevious").decimalValue().intValue());
        assertEquals(60, last.path("netExternalFlow").decimalValue().intValue());
        assertEquals(0, last.path("transferAdjustedChangeSincePrevious").decimalValue().signum());
    }

    @Test
    void identityUnavailableAndDisabledReaderFailClosedWithoutNetwork() {
        Fixture fixture = new Fixture();
        fixture.source.accountId = null;
        fixture.source.observation = new QuantEquitySnapshotSource.Observation(
                null, true, BigDecimal.TEN, true, BigDecimal.ZERO, true, "OK");
        assertEquals("NO_ACCOUNT_ID", fixture.service.sample().status());
        assertEquals(0, fixture.rows());

        JsonNode history = fixture.service.history(START.toString(), START.plusSeconds(3600).toString());
        assertTrue(history.path("enabled").asBoolean());
        assertTrue(history.path("accountId").isNull());
        assertEquals(0, history.path("points").size());
        assertEquals(1, history.path("gapCount").asInt());
        assertEquals("ACCOUNT_ID_UNAVAILABLE", history.path("gaps").get(0).path("reason").asText());
        assertEquals(0, fixture.source.flowRanges.size());

        QuantEquitySnapshotProperties disabled = new QuantEquitySnapshotProperties();
        Fixture off = new Fixture(disabled);
        JsonNode response = off.service.history(START.toString(), START.plusSeconds(3600).toString());
        assertFalse(response.path("enabled").asBoolean());
        assertEquals(0, response.path("points").size());
        assertEquals(0, off.source.observeCalls);
        assertEquals(0, off.rows());
        assertThrows(ResponseStatusException.class,
                () -> off.service.history(START.toString(), START.plusSeconds(32L * 86_400).toString()));
    }

    @Test
    void scheduledWorkerRunsWithoutABrowserAndRealRequiresItsOwnSwitch() throws Exception {
        QuantEquitySnapshotProperties properties = new QuantEquitySnapshotProperties();
        QuantEquitySnapshotService demo = mock(QuantEquitySnapshotService.class);
        QuantEquitySnapshotService real = mock(QuantEquitySnapshotService.class);
        QuantEquitySnapshotWorker worker = new QuantEquitySnapshotWorker(properties, demo, real);
        worker.sampleEnabledAccounts();
        verifyNoInteractions(demo, real);

        properties.setSamplingEnabled(true);
        worker.sampleEnabledAccounts();
        verify(demo).sample();
        verifyNoInteractions(real);

        properties.setRealSamplingEnabled(true);
        worker.sampleEnabledAccounts();
        verify(real).sample();

        Scheduled scheduled = QuantEquitySnapshotWorker.class
                .getDeclaredMethod("sampleEnabledAccounts").getAnnotation(Scheduled.class);
        assertNotNull(scheduled);
        assertEquals("quantEquityScheduler", scheduled.scheduler());
        assertFalse(scheduled.fixedDelayString().isBlank());

        Fixture persisted = new Fixture();
        persisted.observe("100", "1");
        persisted.clock.set(START.plusSeconds(10));
        persisted.service.sample();
        new QuantEquitySnapshotSchema(persisted.jdbc).initialize();
        assertEquals(1, persisted.rows());
    }

    @Test
    void releaseMigrationDdlIsIdempotentAndKeepsExistingRows() throws Exception {
        JdbcTemplate migrationDb = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:equity-migration-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        String ddl = new ClassPathResource("db/migration/V12_17__quant_equity_snapshot.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        for (String statement : ddl.split(";")) {
            if (!statement.isBlank()) migrationDb.execute(statement);
        }
        migrationDb.update("""
                INSERT INTO quant_equity_snapshot(environment,account_id,bucket_seconds,bucket_start_ms,
                  sampled_at_ms,currency,flow_complete,valuation_complete,margin_complete,complete,
                  reason_code,created_at_ms) VALUES('DEMO','99887766',300,1000,1010,'USDT',1,1,1,1,'OK',1010)
                """);
        for (String statement : ddl.split(";")) {
            if (!statement.isBlank()) migrationDb.execute(statement);
        }
        assertEquals(1, migrationDb.queryForObject("SELECT COUNT(*) FROM quant_equity_snapshot", Integer.class));
        assertEquals("99887766", migrationDb.queryForObject(
                "SELECT account_id FROM quant_equity_snapshot WHERE bucket_start_ms=1000", String.class));
    }

    private static final class Fixture {
        private final JdbcTemplate jdbc;
        private final ObjectMapper mapper = new ObjectMapper();
        private final MutableClock clock = new MutableClock(START);
        private final QuantEquitySnapshotProperties properties;
        private final QuantEquitySnapshotRepository repository;
        private final FakeSource source;
        private final QuantEquitySnapshotService service;

        private Fixture() {
            this(configured(new QuantEquitySnapshotProperties()));
        }

        private Fixture(QuantEquitySnapshotProperties properties) {
            this(new JdbcTemplate(new DriverManagerDataSource(
                    "jdbc:h2:mem:equity-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")),
                    properties, OkxTradingEnvironment.DEMO);
        }

        private Fixture(JdbcTemplate jdbc, OkxTradingEnvironment environment) {
            this(jdbc, configured(new QuantEquitySnapshotProperties()), environment);
        }

        private Fixture(JdbcTemplate jdbc, QuantEquitySnapshotProperties properties, OkxTradingEnvironment environment) {
            this.jdbc = jdbc;
            new QuantEquitySnapshotSchema(jdbc).initialize();
            this.properties = properties;
            this.repository = new QuantEquitySnapshotRepository(jdbc);
            this.source = new FakeSource(environment, "99887766");
            this.service = new QuantEquitySnapshotService(source, repository, properties, mapper, clock);
        }

        private static QuantEquitySnapshotProperties configured(QuantEquitySnapshotProperties properties) {
            properties.setReadEnabled(true);
            return properties;
        }

        private void observe(String equity, String margin) {
            source.observation = new QuantEquitySnapshotSource.Observation(
                    source.accountId, true, new BigDecimal(equity), true,
                    new BigDecimal(margin), true, "OK");
        }

        private int rows() {
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM quant_equity_snapshot", Integer.class);
            return count == null ? 0 : count;
        }

        private JsonNode query(String environment, Instant from, Instant to) {
            return query(environment, source.accountId, from, to);
        }

        private JsonNode query(String environment, String accountId, Instant from, Instant to) {
            var target = new QuantEquitySnapshotService(
                    new FakeSource(OkxTradingEnvironment.valueOf(environment), accountId),
                    repository, properties, mapper, clock);
            return target.history(from.toString(), to.toString());
        }
    }

    private static final class FakeSource implements QuantEquitySnapshotSource {
        private final OkxTradingEnvironment environment;
        private String accountId;
        private Observation observation;
        private TransferFlow flow = TransferFlow.unavailable("NOT_CONFIGURED");
        private final List<FlowRange> flowRanges = new ArrayList<>();
        private int observeCalls;
        private long credentialVersion = 1;
        private Runnable afterObserve = () -> { };
        private Runnable afterFlow = () -> { };

        private FakeSource(OkxTradingEnvironment environment, String accountId) {
            this.environment = environment;
            this.accountId = accountId;
            this.observation = new Observation(accountId, true, BigDecimal.ZERO, true,
                    BigDecimal.ZERO, true, "OK");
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
            return credentialVersion;
        }

        @Override
        public Observation observe() {
            observeCalls++;
            Observation result = observation;
            afterObserve.run();
            return result;
        }

        @Override
        public TransferFlow transferFlow(Instant fromExclusive, Instant toInclusive) {
            flowRanges.add(new FlowRange(fromExclusive, toInclusive));
            TransferFlow result = flow;
            afterFlow.run();
            return result;
        }
    }

    private record FlowRange(Instant from, Instant to) { }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        private void set(Instant now) {
            this.now = now;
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
            return now;
        }
    }
}
