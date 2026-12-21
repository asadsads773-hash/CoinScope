package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class QuantFusionExperimentServiceTest {
    private static final long INTERVAL = 14_400_000L;
    private static final Instant NOW = Instant.parse("2026-12-18T12:00:15Z");
    private static final long END = Instant.parse("2026-12-18T12:00:00Z").toEpochMilli();
    private static final AuthPrincipal ALICE = new AuthPrincipal("alice", "account-a");

    private final ObjectMapper mapper = new ObjectMapper();
    private QuantTradingService history;
    private QuantServiceClient quant;
    private JdbcTemplate jdbc;
    private QuantResearchJobRepository jobs;
    private QuantFusionExperimentRepository repository;
    private QuantFusionExperimentProperties properties;
    private QuantFusionExperimentService service;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:fusion-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        new QuantResearchJobSchema(jdbc).initialize();
        jobs = new QuantResearchJobRepository(jdbc);
        repository = new QuantFusionExperimentRepository(jobs, jdbc, mapper);
        properties = new QuantFusionExperimentProperties();
        history = mock(QuantTradingService.class);
        quant = mock(QuantServiceClient.class);
        service = new QuantFusionExperimentService(history, quant, repository, properties, mapper,
                Clock.fixed(NOW, ZoneOffset.UTC));
        stubHistory();
        when(quant.fusionExperiment(any())).thenAnswer(call -> validReport(call.getArgument(0)));
    }

    @Test
    void persistsLockedResultAndCanBeReopenedAfterServiceRestart() throws Exception {
        JsonNode created = service.create(ALICE, "fusion-key-0001", request("4H", 300, 6));
        assertEquals("SUCCEEDED", created.path("status").asText());
        assertEquals(100, created.path("progress").asInt());
        String taskId = created.path("taskId").asText();
        String snapshotDigest = created.path("result").path("inputSha256").asText();
        assertEquals(64, snapshotDigest.length());
        assertEquals(snapshotDigest, created.path("inputDigest").asText());
        assertEquals("FUSION_EXPERIMENT", created.path("taskType").asText());
        assertEquals(3, created.path("events").size());
        assertEquals("completed", created.path("events").get(2).path("kind").asText());
        assertEquals("multi-factor-fusion-v2", created.path("algorithmVersion").asText());
        assertEquals("multi-factor-fusion-v2", created.path("result").path("algorithmVersion").asText());
        assertEquals("OPEN_AND_CLOSE_NOTIONAL",
                created.path("result").path("costModel").path("basis").asText());
        assertEquals("momentum", created.path("result").path("contribution")
                .path("momentum").path("factorId").asText());

        var restarted = new QuantFusionExperimentService(history, quant,
                new QuantFusionExperimentRepository(new QuantResearchJobRepository(jdbc), jdbc, mapper),
                properties, mapper, Clock.fixed(NOW.plusSeconds(10), ZoneOffset.UTC));
        JsonNode reopened = restarted.detail(ALICE, taskId);
        assertEquals(created.path("result"), reopened.path("result"));
        assertEquals(snapshotDigest, reopened.path("result").path("inputSha256").asText());
        assertEquals(1, restarted.list(ALICE, 20).path("tasks").size());
        verify(history, times(2)).confirmedWindow(anyString(), anyString(), anyLong(), anyLong());
        verify(quant, times(1)).fusionExperiment(any());
    }

    @Test
    void idempotencyReturnsOneTaskAndRejectsDifferentInput() throws Exception {
        JsonNode first = service.create(ALICE, "fusion-key-same", request("4H", 300, 6));
        JsonNode replay = service.create(ALICE, "fusion-key-same", request("4H", 300, 6));
        assertEquals(first.path("taskId"), replay.path("taskId"));
        verify(quant, times(1)).fusionExperiment(any());
        ResponseStatusException conflict = assertThrows(ResponseStatusException.class,
                () -> service.create(ALICE, "fusion-key-same", request("4H", 300, 3)));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
    }

    @Test
    void failureIsPersistedWithReasonAndCanBeReopened() throws Exception {
        when(history.confirmedWindow("ETH-USDT-SWAP", "4H", END - 300 * INTERVAL, END))
                .thenThrow(new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "历史窗口缺失。"));
        JsonNode failed = service.create(ALICE, "fusion-key-fail", request("4H", 300, 6));
        assertEquals("FAILED", failed.path("status").asText());
        assertEquals("HTTP_422", failed.path("failureCode").asText());
        assertTrue(failed.path("failureReason").asText().contains("历史窗口缺失"));
        verify(quant, never()).fusionExperiment(any());
        JsonNode reopened = service.detail(ALICE, failed.path("taskId").asText());
        assertEquals("FAILED", reopened.path("status").asText());
        assertTrue(reopened.path("result").isNull());
        assertEquals("failed", reopened.path("events").get(reopened.path("events").size() - 1).path("kind").asText());
    }

    @Test
    void operatorCanDisableItemWithoutLosingPersistedHistory() throws Exception {
        JsonNode created = service.create(ALICE, "fusion-key-before", request("4H", 300, 6));
        JsonNode disabled = service.setEnabled(ALICE, mapper.readTree("{\"enabled\":false}"));
        assertFalse(disabled.path("enabled").asBoolean());
        assertFalse(disabled.path("operatorEnabled").asBoolean());
        ResponseStatusException blocked = assertThrows(ResponseStatusException.class,
                () -> service.create(ALICE, "fusion-key-after", request("4H", 300, 6)));
        assertEquals(HttpStatus.CONFLICT, blocked.getStatusCode());
        assertEquals(created.path("taskId"), service.detail(ALICE, created.path("taskId").asText()).path("taskId"));
        assertTrue(service.setEnabled(ALICE, mapper.readTree("{\"enabled\":true}")).path("enabled").asBoolean());
    }

    @Test
    void tasksAreOwnerScoped() throws Exception {
        JsonNode created = service.create(ALICE, "fusion-key-owner", request("4H", 300, 6));
        var bob = new AuthPrincipal("bob", "account-b");
        ResponseStatusException hidden = assertThrows(ResponseStatusException.class,
                () -> service.detail(bob, created.path("taskId").asText()));
        assertEquals(HttpStatus.NOT_FOUND, hidden.getStatusCode());
        assertEquals(0, service.list(bob, 20).path("tasks").size());
    }

    @Test
    void expiredRunningTaskIsRecoveredAsFailedWithReason() throws Exception {
        ObjectNode normalized = mapper.createObjectNode();
        normalized.putArray("instIds").add("BTC-USDT-SWAP").add("ETH-USDT-SWAP");
        normalized.put("bar", "4H").put("bars", 300).put("horizon", 6);
        String requestDigest = QuantResearchDigest.sha256(QuantResearchDigest.canonical(normalized));
        String id = UUID.randomUUID().toString();
        repository.insert(id, ALICE.username(), ALICE.accountId(), "fusion-key-expired",
                requestDigest, normalized.toString(), NOW.toEpochMilli());
        repository.markRunning(id, "dead-worker", "a".repeat(64), NOW.toEpochMilli(),
                NOW.toEpochMilli() - 1);
        JsonNode list = service.list(ALICE, 20);
        JsonNode task = list.path("tasks").get(0);
        assertEquals("FAILED", task.path("status").asText());
        assertEquals("TASK_INTERRUPTED", task.path("failureCode").asText());
        assertTrue(task.path("failureReason").asText().contains("租约"));
    }

    @Test
    void rejectsInvalidInstrumentCountAndOversizedWindow() {
        ResponseStatusException tooFew = assertThrows(ResponseStatusException.class,
                () -> service.create(ALICE, "fusion-key-invalid", mapper.readTree("""
                        {"instIds":["BTC-USDT-SWAP"],"bar":"4H","bars":300,"horizon":6}
                        """)));
        assertEquals(HttpStatus.BAD_REQUEST, tooFew.getStatusCode());
        ResponseStatusException tooMany = assertThrows(ResponseStatusException.class,
                () -> service.create(ALICE, "fusion-key-invalid-2", mapper.readTree("""
                        {"instIds":["BTC-USDT-SWAP","ETH-USDT-SWAP"],"bar":"4H","bars":601,"horizon":6}
                        """)));
        assertEquals(HttpStatus.BAD_REQUEST, tooMany.getStatusCode());
    }

    @Test
    void rejectsV2ReportWithoutCostScopeOrMatchedSubsetAttribution() throws Exception {
        ObjectNode incomplete = validReport(mapper.createObjectNode());
        incomplete.remove("costModel");
        doReturn(incomplete).when(quant).fusionExperiment(any());
        JsonNode failed = service.create(ALICE, "fusion-key-incomplete", request("4H", 300, 6));
        assertEquals("FAILED", failed.path("status").asText());
        assertEquals("HTTP_502", failed.path("failureCode").asText());
        assertTrue(failed.path("failureReason").asText().contains("不完整"));
        assertEquals("FAILED", service.detail(ALICE, failed.path("taskId").asText())
                .path("status").asText());
    }

    @Test
    void preservesPersistedLegacyVersionAndResultWithoutRewriting() {
        String id = UUID.randomUUID().toString();
        String legacyResult = "{\"algorithmVersion\":\"multi-factor-fusion-v1\","
                + "\"legacyLimitations\":[\"STRATEGY_CHARGES_EXIT_NOTIONAL_ONLY\"]}";
        String requestJson = "{\"instIds\":[\"BTC-USDT-SWAP\",\"ETH-USDT-SWAP\"],"
                + "\"bar\":\"4H\",\"bars\":300,\"horizon\":6}";
        jobs.insert(new QuantResearchJobRepository.NewJob(id, "FUSION_EXPERIMENT",
                ALICE.username(), ALICE.accountId(), "fusion-key-legacy", "a".repeat(64),
                "b".repeat(64), "c".repeat(64), "FACTOR_FUSION", "multi-factor-fusion-v1",
                "multi-factor-fusion-v1", BigDecimal.ZERO, requestJson, NOW.toEpochMilli()));
        jdbc.update("UPDATE quant_research_job SET status='SUCCEEDED', result_json=?,"
                + " progress=100, finished_at_ms=? WHERE id=?", legacyResult, NOW.toEpochMilli(), id);

        JsonNode reopened = service.detail(ALICE, id);
        assertEquals("multi-factor-fusion-v1", reopened.path("algorithmVersion").asText());
        assertEquals("multi-factor-fusion-v1", reopened.path("result").path("algorithmVersion").asText());
        assertEquals("STRATEGY_CHARGES_EXIT_NOTIONAL_ONLY",
                reopened.path("result").path("legacyLimitations").get(0).asText());
    }

    private JsonNode request(String bar, int bars, int horizon) throws Exception {
        return mapper.readTree("""
                {"instIds":["BTC-USDT-SWAP","ETH-USDT-SWAP"],"bar":"%s","bars":%d,"horizon":%d}
                """.formatted(bar, bars, horizon));
    }

    private void stubHistory() {
        List<Candle> rows = candles();
        for (String id : List.of("BTC-USDT-SWAP", "ETH-USDT-SWAP")) {
            when(history.confirmedWindow(id, "4H", END - 300 * INTERVAL, END)).thenReturn(rows);
        }
    }

    private List<Candle> candles() {
        long start = END - 300 * INTERVAL;
        return java.util.stream.IntStream.range(0, 300).mapToObj(index -> {
            BigDecimal opening = BigDecimal.valueOf(100 + index * 0.1);
            BigDecimal close = BigDecimal.valueOf(100 + index * 0.1 + (index % 2 == 0 ? 0.2 : -0.05));
            BigDecimal high = opening.max(close).add(BigDecimal.valueOf(0.3));
            BigDecimal low = opening.min(close).subtract(BigDecimal.valueOf(0.3));
            return new Candle(Instant.ofEpochMilli(start + index * INTERVAL).toString(),
                    opening, high, low, close, "1", "1", true);
        }).toList();
    }

    private ObjectNode validReport(JsonNode payload) {
        String digest = payload.path("sourceDigest").asText();
        ObjectNode report = mapper.createObjectNode();
        report.put("experimentType", QuantFusionExperimentService.EXPERIMENT_TYPE);
        report.put("algorithmVersion", QuantFusionExperimentService.ALGORITHM_VERSION);
        report.put("inputSha256", digest);
        report.put("normalizedInputSha256", "b".repeat(64));
        report.put("experimentSha256", "c".repeat(64));
        report.put("registryDigest", "d".repeat(64));
        report.putObject("factorScan").put("methodVersion", 1).put("inputSha256", "e".repeat(64));
        report.putObject("registry").putArray("factors").addObject().put("id", "momentum").put("version", 1);
        ObjectNode conditions = report.putObject("conditions");
        conditions.put("costBpsPerSide", 10).put("openCostBps", 10).put("closeCostBps", 10)
                .put("costBasis", "OPEN_AND_CLOSE_NOTIONAL")
                .put("costSource", "FIXED_RESEARCH_ASSUMPTION")
                .put("costScope", "ALL_STRATEGY_BENCHMARK_SINGLE_FACTOR_AND_LEAVE_ONE_OUT_GROUPS")
                .put("fundingIncluded", false);
        ObjectNode costModel = report.putObject("costModel");
        costModel.put("version", QuantFusionExperimentService.ALGORITHM_VERSION)
                .put("source", "FIXED_RESEARCH_ASSUMPTION")
                .put("basis", "OPEN_AND_CLOSE_NOTIONAL")
                .put("openBps", 10).put("closeBps", 10).put("fundingIncluded", false)
                .put("scope", "ALL_STRATEGY_BENCHMARK_SINGLE_FACTOR_AND_LEAVE_ONE_OUT_GROUPS");
        report.putObject("training").put("samples", 32).put("fromAt", 1).put("toAt", 2);
        report.putObject("evaluation").put("samples", 13).put("fromAt", 3).put("toAt", 4);
        report.putArray("factors").addObject().put("id", "momentum").put("negativeIncrement", false)
                .put("groupStrategyDelta", 0.002).put("coverageAndSkipDelta", 0.0)
                .put("matchedSamples", 13).put("recomputedSamples", 13).put("comparable", true)
                .put("noIncrement", false);
        ObjectNode group = report.putArray("groups").addObject().put("id", "fusion");
        ObjectNode summary = mapper.createObjectNode().put("net", 0.01).put("benchmarkNet", -0.02)
                .put("periods", 13).put("skippedPeriods", 0);
        group.set("summary", summary);
        group.set("comparability", mapper.createObjectNode());
        group.put("benchmarkMethod", "SAME_SIGNED_AND_GROSS_EQUAL_MARKET_BASKET_V2_SIDE_COST");
        report.putObject("contribution").set("momentum", mapper.createObjectNode()
                .put("factorId", "momentum").put("delta", 0.002).put("subsetContribution", 0.002)
                .put("coverageAndSkipDelta", 0.0).put("matchedSamples", 13)
                .put("recomputedSamples", 13).put("comparable", true).put("negativeIncrement", false)
                .put("noIncrement", false));
        return report;
    }
}
