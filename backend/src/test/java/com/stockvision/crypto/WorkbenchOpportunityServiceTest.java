package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.WorkbenchStructureCalculator.Analysis;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class WorkbenchOpportunityServiceTest {
    private static final long H4 = WorkbenchStructureCalculator.FOUR_HOURS;
    private static final Instant CLOSED = Instant.ofEpochMilli(61 * H4);
    private static final long GRACE = 60_000;
    private static final long RETRY = 120_000;
    private final ObjectMapper mapper = new ObjectMapper();
    private final MutableClock clock = new MutableClock(CLOSED.plusSeconds(90));
    private final CandleOutlookService outlooks = mock(CandleOutlookService.class);
    private final CryptoInstrumentAvailabilityService availability =
            mock(CryptoInstrumentAvailabilityService.class);
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:workbenchOpportunity;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
    private final WorkbenchOpportunityService service =
            new WorkbenchOpportunityService(jdbc, mapper, outlooks, availability, clock, GRACE, RETRY);

    @BeforeEach
    void prepare() {
        jdbc.execute("DROP TABLE IF EXISTS market_structure_observation");
        service.setup();
    }

    @Test
    void persistsFourMarketsOnceAndRestartReusesFinalRows() {
        when(availability.getAvailability(String.join(",", WorkbenchOpportunityService.INSTRUMENTS)))
                .thenReturn(all("available"));
        for (String instId : WorkbenchOpportunityService.INSTRUMENTS) {
            when(outlooks.getOutlook(instId, "4H", CLOSED.toString()))
                    .thenReturn(outlook(instId, instId.equals("BTC-USDT-SWAP") ? actionableRows() : neutralRows()));
        }

        service.ensureBoundary(CLOSED);
        var response = service.latest(null, "4H", 8);
        assertEquals("OBSERVATION_ONLY", response.path("role").asText());
        assertEquals("zones-v1", response.path("algorithmVersion").asText());
        assertEquals(4, response.path("items").size());
        var btc = item(response, "BTC-USDT-SWAP");
        assertEquals("OPPORTUNITY", btc.path("status").asText());
        assertEquals("LONG", btc.path("preferredDirection").asText());
        assertEquals(CLOSED.toString(), btc.path("dataCutoffAt").asText());
        assertEquals(CLOSED.plusMillis(H4).toString(), btc.path("validUntil").asText());
        assertEquals("OKX_PUBLIC", btc.path("source").asText());
        assertEquals(64, btc.path("inputDigest").asText().length());
        assertEquals(2, btc.path("plans").size());
        assertTrue(btc.path("plans").get(0).path("confirmed").asBoolean());
        assertEquals(91.45626597870421, btc.path("plans").get(0).path("trigger").asDouble(), 1e-12);
        assertEquals(88.54373402129579, btc.path("plans").get(0).path("invalid").asDouble(), 1e-12);
        assertEquals(108.54373402129579, btc.path("plans").get(0).path("target").asDouble(), 1e-12);
        assertFalse(btc.path("plans").get(0).path("triggerCondition").asText().isBlank());
        assertFalse(btc.path("plans").get(0).path("invalidationCondition").asText().isBlank());
        assertEquals("NO_SIGNAL", item(response, "XAU-USDT-SWAP").path("status").asText());
        assertEquals("NONE", item(response, "XAU-USDT-SWAP").path("preferredDirection").asText());
        assertEquals("收盘价未确认支撑反弹或阻力回落条件。",
                item(response, "XAU-USDT-SWAP").path("rejectionReason").asText());
        assertEquals(4, count());

        var restarted = new WorkbenchOpportunityService(jdbc, mapper, outlooks, availability, clock, GRACE, RETRY);
        restarted.setup();
        restarted.ensureBoundary(CLOSED);
        assertEquals(4, count());
        for (String instId : WorkbenchOpportunityService.INSTRUMENTS) {
            verify(outlooks, times(1)).getOutlook(instId, "4H", CLOSED.toString());
        }
        verify(availability, times(1)).getAvailability(
                String.join(",", WorkbenchOpportunityService.INSTRUMENTS));
    }

    @Test
    void unavailableMarketRecordsReasonThenRecoversWithoutDuplicating() {
        Map<String, String> states = all("available");
        states.put("XAU-USDT-SWAP", "inactive");
        states.put("QQQ-USDT-SWAP", "missing");
        states.put("SPY-USDT-SWAP", "unavailable");
        when(availability.getAvailability(anyString())).thenReturn(states);
        when(outlooks.getOutlook(eq("BTC-USDT-SWAP"), eq("4H"), eq(CLOSED.toString())))
                .thenReturn(outlook("BTC-USDT-SWAP", neutralRows()));

        service.ensureBoundary(CLOSED);
        assertEquals("REJECTED", item(service.latest(null, "4H", 8), "XAU-USDT-SWAP").path("status").asText());
        assertEquals("REJECTED", item(service.latest(null, "4H", 8), "QQQ-USDT-SWAP").path("status").asText());
        assertEquals("UNAVAILABLE", item(service.latest(null, "4H", 8), "SPY-USDT-SWAP").path("status").asText());
        for (String unavailable : List.of("XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP")) {
            verify(outlooks, never()).getOutlook(unavailable, "4H", CLOSED.toString());
            assertFalse(item(service.latest(null, "4H", 8), unavailable).path("rejectionReason").asText().isBlank());
            assertEquals(0, item(service.latest(null, "4H", 8), unavailable).path("plans").size());
        }

        clock.set(CLOSED.plusSeconds(90).plusMillis(RETRY + 1));
        when(availability.getAvailability(anyString())).thenReturn(all("available"));
        when(outlooks.getOutlook(eq("SPY-USDT-SWAP"), eq("4H"), eq(CLOSED.toString())))
                .thenReturn(outlook("SPY-USDT-SWAP", neutralRows()));
        service.ensureBoundary(CLOSED);

        var spy = item(service.latest("SPY-USDT-SWAP", "4H", 8), "SPY-USDT-SWAP");
        assertEquals("NO_SIGNAL", spy.path("status").asText());
        assertEquals(clock.instant().toString(), spy.path("observedAt").asText());
        assertEquals(2, spy.path("plans").size());
        assertEquals(4, count());
        verify(outlooks, never()).getOutlook("XAU-USDT-SWAP", "4H", CLOSED.toString());
        verify(outlooks, never()).getOutlook("QQQ-USDT-SWAP", "4H", CLOSED.toString());
    }

    @Test
    void outlookFailureIsRetryableAndReplacementRemainsOneRow() {
        when(availability.getAvailability(anyString())).thenReturn(all("available"));
        when(outlooks.getOutlook(eq("BTC-USDT-SWAP"), eq("4H"), eq(CLOSED.toString())))
                .thenThrow(new RuntimeException("network down"));
        for (String instId : List.of("XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP")) {
            when(outlooks.getOutlook(instId, "4H", CLOSED.toString()))
                    .thenReturn(outlook(instId, neutralRows()));
        }

        service.ensureBoundary(CLOSED);
        var failed = item(service.latest("BTC-USDT-SWAP", "4H", 8), "BTC-USDT-SWAP");
        assertEquals("UNAVAILABLE", failed.path("status").asText());
        assertEquals("已收盘 4H 行情暂不可用，等待重试。", failed.path("rejectionReason").asText());

        clock.set(CLOSED.plusSeconds(90).plusMillis(RETRY + 1));
        when(outlooks.getOutlook(eq("BTC-USDT-SWAP"), eq("4H"), eq(CLOSED.toString())))
                .thenReturn(outlook("BTC-USDT-SWAP", neutralRows()));
        service.ensureBoundary(CLOSED);

        assertEquals("NO_SIGNAL", item(service.latest("BTC-USDT-SWAP", "4H", 8),
                "BTC-USDT-SWAP").path("status").asText());
        assertEquals(4, count());
    }

    @Test
    void repeatedUnavailableAttemptRefreshesItsThrottleWithoutAddingRows() {
        when(availability.getAvailability(anyString())).thenReturn(all("available"));
        when(outlooks.getOutlook(eq("BTC-USDT-SWAP"), eq("4H"), eq(CLOSED.toString())))
                .thenThrow(new RuntimeException("network down"));
        for (String instId : List.of("XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP")) {
            when(outlooks.getOutlook(instId, "4H", CLOSED.toString()))
                    .thenReturn(outlook(instId, neutralRows()));
        }
        service.ensureBoundary(CLOSED);
        assertEquals(4, count());
        String firstObserved = item(service.latest("BTC-USDT-SWAP", "4H", 8),
                "BTC-USDT-SWAP").path("observedAt").asText();

        clock.set(CLOSED.plusSeconds(90).plusMillis(RETRY + 1));
        service.ensureBoundary(CLOSED);

        var retried = item(service.latest("BTC-USDT-SWAP", "4H", 8), "BTC-USDT-SWAP");
        assertEquals("UNAVAILABLE", retried.path("status").asText());
        assertEquals(clock.instant().toString(), retried.path("observedAt").asText());
        assertNotEquals(firstObserved, retried.path("observedAt").asText());
        assertEquals(4, count());
        verify(outlooks, times(2)).getOutlook("BTC-USDT-SWAP", "4H", CLOSED.toString());
    }

    @Test
    void signalBeyondTheOppositeTargetIsPersistedAsNoSignalWithoutChasing() {
        when(availability.getAvailability(anyString())).thenReturn(all("available"));
        List<Candle> chased = actionableRows();
        Analysis neutral = WorkbenchStructureCalculator.calculate(
                "BTC-USDT-SWAP", neutralRows(), CLOSED).analysis();
        double close = neutral.resistance().lower() + 1;
        chased.set(60, candle(60, close - 0.25, close + 0.25, neutral.support().upper() - 0.1, close, 20));
        when(outlooks.getOutlook(eq("BTC-USDT-SWAP"), eq("4H"), eq(CLOSED.toString())))
                .thenReturn(outlook("BTC-USDT-SWAP", chased));
        for (String instId : List.of("XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP")) {
            when(outlooks.getOutlook(instId, "4H", CLOSED.toString()))
                    .thenReturn(outlook(instId, neutralRows()));
        }

        service.ensureBoundary(CLOSED);

        var btc = item(service.latest("BTC-USDT-SWAP", "4H", 8), "BTC-USDT-SWAP");
        assertEquals("NO_SIGNAL", btc.path("status").asText());
        assertEquals("NONE", btc.path("preferredDirection").asText());
        assertEquals(1, btc.path("zoneSide").asInt());
        assertTrue(btc.path("plans").findValues("confirmed").stream().noneMatch(JsonNode::asBoolean));
        assertTrue(btc.path("rejectionReason").asText().contains("不追价"));
    }

    @Test
    void malformedSingleMarketPayloadIsIsolatedAndRecoversWithoutDuplicatingRows() throws Exception {
        persistBaseline();
        String valid = storedPayload("BTC-USDT-SWAP");
        updatePayload("BTC-USDT-SWAP", "{not-json");

        var isolated = service.latest(null, "4H", 8);
        assertEquals(4, isolated.path("items").size());
        var btc = item(isolated, "BTC-USDT-SWAP");
        assertEquals("UNAVAILABLE", btc.path("status").asText());
        assertEquals("NONE", btc.path("preferredDirection").asText());
        assertEquals(0, btc.path("plans").size());
        assertTrue(btc.path("rejectionReason").asText().contains("已隔离此合约"));
        assertEquals("NO_SIGNAL", item(isolated, "XAU-USDT-SWAP").path("status").asText());
        assertEquals("NO_SIGNAL", item(isolated, "QQQ-USDT-SWAP").path("status").asText());
        assertEquals("NO_SIGNAL", item(isolated, "SPY-USDT-SWAP").path("status").asText());
        assertEquals(4, count());

        updatePayload("BTC-USDT-SWAP", valid);
        var recovered = service.latest(null, "4H", 8);
        assertEquals("OPPORTUNITY", item(recovered, "BTC-USDT-SWAP").path("status").asText());
        assertEquals("LONG", item(recovered, "BTC-USDT-SWAP").path("preferredDirection").asText());
        assertEquals(4, count());
    }

    @Test
    void contractViolationsAreIsolatedThenRecoverOnTheSameBoundary() throws Exception {
        persistBaseline();
        String valid = storedPayload("BTC-USDT-SWAP");

        ObjectNode missingDeadline = (ObjectNode) mapper.readTree(valid);
        missingDeadline.remove("validUntil");
        assertIsolatedWhileOthersStayReadable(missingDeadline, "有效期限缺失");

        ObjectNode unconfirmed = (ObjectNode) mapper.readTree(valid);
        ((ObjectNode) unconfirmed.withArray("plans").get(0)).put("confirmed", false);
        assertIsolatedWhileOthersStayReadable(unconfirmed, "同向已确认计划");

        ObjectNode contradictory = (ObjectNode) mapper.readTree(valid);
        contradictory.put("preferredDirection", "SHORT");
        assertIsolatedWhileOthersStayReadable(contradictory, "同向已确认计划");

        ObjectNode badOrder = (ObjectNode) mapper.readTree(valid);
        ((ObjectNode) badOrder.withArray("plans").get(0)).put("invalid", 200);
        assertIsolatedWhileOthersStayReadable(badOrder, "价格顺序无效");

        ObjectNode metadataMismatch = (ObjectNode) mapper.readTree(valid);
        metadataMismatch.put("observedAt", CLOSED.plusSeconds(100).toString());
        assertIsolatedWhileOthersStayReadable(metadataMismatch, "持久化元数据不一致");

        updatePayload("BTC-USDT-SWAP", valid);
        var recovered = service.latest(null, "4H", 8);
        assertEquals("OPPORTUNITY", item(recovered, "BTC-USDT-SWAP").path("status").asText());
        assertEquals("LONG", item(recovered, "BTC-USDT-SWAP").path("preferredDirection").asText());
        assertEquals(4, count());
    }

    @Test
    void validOldObservationRemainsReadableForFrontendExpiryDisplay() {
        persistBaseline();
        clock.set(CLOSED.plusMillis(H4).plusSeconds(1));

        var old = item(service.latest("BTC-USDT-SWAP", "4H", 8), "BTC-USDT-SWAP");
        assertEquals("OPPORTUNITY", old.path("status").asText());
        assertEquals(CLOSED.plusMillis(H4).toString(), old.path("validUntil").asText());
        assertEquals("LONG", old.path("preferredDirection").asText());
    }

    @Test
    void boundaryWaitsForGraceAndQueryRejectsInvalidSelection() {
        assertEquals(63 * H4, WorkbenchOpportunityService.currentBoundary(
                Instant.ofEpochMilli(64 * H4 + GRACE - 1), GRACE).toEpochMilli());
        assertEquals(64 * H4, WorkbenchOpportunityService.currentBoundary(
                Instant.ofEpochMilli(64 * H4 + GRACE), GRACE).toEpochMilli());
        List<org.junit.jupiter.api.function.Executable> invalid = List.of(
                () -> service.latest("SOL-USDT-SWAP", "4H", 8),
                () -> service.latest(null, "1H", 8),
                () -> service.latest(null, "4H", 0),
                () -> service.latest(null, "4H", 101));
        for (var operation : invalid) {
            var error = assertThrows(org.springframework.web.server.ResponseStatusException.class, operation);
            assertEquals(400, error.getStatusCode().value());
        }
        var mvc = MockMvcBuilders.standaloneSetup(new WorkbenchOpportunityController(service)).build();
        assertDoesNotThrow(() -> mvc.perform(get("/api/crypto/opportunities")));
    }

    @Test
    void controllerReturnsNoStoreJson() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new WorkbenchOpportunityController(service)).build();
        mvc.perform(get("/api/crypto/opportunities").param("instIds", "BTC-USDT-SWAP")
                        .param("bar", "4H").param("limit", "2"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.role").value("OBSERVATION_ONLY"))
                .andExpect(jsonPath("$.items").isArray());
    }

    @Test
    void springWiresIndependentSchedulerAndMillisecondProperties() {
        new ApplicationContextRunner()
                .withUserConfiguration(WorkbenchOpportunityService.class, WorkbenchOpportunityScheduling.class)
                .withPropertyValues("coinscope.workbench-opportunities.initial-delay-ms=600000",
                        "coinscope.workbench-opportunities.scan-delay-ms=610000",
                        "coinscope.workbench-opportunities.grace-ms=620000",
                        "coinscope.workbench-opportunities.retry-ms=630000")
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(ObjectMapper.class, () -> mapper)
                .withBean(CandleOutlookService.class, () -> outlooks)
                .withBean(CryptoInstrumentAvailabilityService.class, () -> availability)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean("workbenchOpportunityScheduler"));
                    assertNotNull(context.getBean(WorkbenchOpportunityService.class));
                });
    }

    private List<Candle> neutralRows() {
        List<Candle> rows = new ArrayList<>();
        for (int index = 0; index <= 61; index++) {
            double high = index % 6 == 3 ? 110 : 103;
            double low = index % 6 == 2 ? 90 : 97;
            rows.add(candle(index, 100, high, low, 100, 10));
        }
        return rows;
    }

    private List<Candle> actionableRows() {
        Analysis neutral = WorkbenchStructureCalculator.calculate(
                "BTC-USDT-SWAP", neutralRows(), CLOSED).analysis();
        List<Candle> rows = new ArrayList<>(neutralRows());
        double close = neutral.support().upper() + 0.5;
        rows.set(60, candle(60, close - 0.25, close + 0.25, neutral.support().upper() - 0.1, close, 20));
        return rows;
    }

    private CandleOutlook outlook(String instId, List<Candle> rows) {
        return new CandleOutlook(instId, "4H", "READY", "NEUTRAL", "中性", "summary", "ma",
                new TechnicalOutlook.Indicators(null, null, null, null, null, null, null, null, null),
                BigDecimal.valueOf(100), CLOSED.toString(), CLOSED.toString(), rows.size(),
                clock.instant().toString(), null, "OKX_PUBLIC", CLOSED.toString(),
                rows.getFirst().datetime(), rows.getLast().datetime(), rows, null);
    }

    private Candle candle(int index, double open, double high, double low, double close, double volume) {
        return new Candle(Instant.ofEpochMilli(index * H4).toString(), decimal(open), decimal(high),
                decimal(low), decimal(close), decimal(volume).toPlainString(),
                decimal(volume * 10).toPlainString(), true);
    }

    private static BigDecimal decimal(double value) {
        return BigDecimal.valueOf(value);
    }

    private Map<String, String> all(String status) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String instId : WorkbenchOpportunityService.INSTRUMENTS) result.put(instId, status);
        return result;
    }

    private void persistBaseline() {
        when(availability.getAvailability(String.join(",", WorkbenchOpportunityService.INSTRUMENTS)))
                .thenReturn(all("available"));
        when(outlooks.getOutlook(eq("BTC-USDT-SWAP"), eq("4H"), eq(CLOSED.toString())))
                .thenReturn(outlook("BTC-USDT-SWAP", actionableRows()));
        for (String instId : List.of("XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP")) {
            when(outlooks.getOutlook(instId, "4H", CLOSED.toString()))
                    .thenReturn(outlook(instId, neutralRows()));
        }
        service.ensureBoundary(CLOSED);
    }

    private void assertIsolatedWhileOthersStayReadable(ObjectNode broken, String expectedReason) {
        updatePayload("BTC-USDT-SWAP", broken.toString());
        var response = service.latest(null, "4H", 8);
        assertEquals(4, response.path("items").size());
        var btc = item(response, "BTC-USDT-SWAP");
        assertEquals("UNAVAILABLE", btc.path("status").asText());
        assertTrue(btc.path("rejectionReason").asText().contains(expectedReason));
        assertEquals("NO_SIGNAL", item(response, "XAU-USDT-SWAP").path("status").asText());
        assertEquals("NO_SIGNAL", item(response, "QQQ-USDT-SWAP").path("status").asText());
    }

    private String storedPayload(String instId) {
        return jdbc.queryForObject("""
                SELECT payload FROM market_structure_observation
                WHERE inst_id=? AND timeframe=? AND data_cutoff_at=? AND algorithm_version=?
                """, String.class, instId, "4H", Timestamp.from(CLOSED), WorkbenchStructureCalculator.VERSION);
    }

    private void updatePayload(String instId, String payload) {
        int updated = jdbc.update("""
                UPDATE market_structure_observation SET payload=?
                WHERE inst_id=? AND timeframe=? AND data_cutoff_at=? AND algorithm_version=?
                """, payload, instId, "4H", Timestamp.from(CLOSED), WorkbenchStructureCalculator.VERSION);
        assertEquals(1, updated);
    }

    private com.fasterxml.jackson.databind.JsonNode item(
            com.fasterxml.jackson.databind.JsonNode response, String instId) {
        for (var item : response.path("items")) {
            if (instId.equals(item.path("instId").asText())) return item;
        }
        fail("Missing observation for " + instId);
        return mapper.nullNode();
    }

    private int count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM market_structure_observation", Integer.class);
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        void set(Instant value) {
            instant = value;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
