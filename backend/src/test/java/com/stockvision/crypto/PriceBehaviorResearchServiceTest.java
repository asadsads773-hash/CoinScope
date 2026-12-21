package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.crypto.PriceBehaviorCandleSource.Snapshot;
import com.stockvision.crypto.WorkbenchStructureCalculator.Analysis;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class PriceBehaviorResearchServiceTest {
    private static final long H4 = WorkbenchStructureCalculator.FOUR_HOURS;
    private static final Instant CUTOFF_ONE = Instant.ofEpochMilli(61 * H4);
    private static final Instant CUTOFF_TWO = Instant.ofEpochMilli(63 * H4);
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(100 * H4), ZoneOffset.UTC);
    private static final AuthPrincipal OPERATOR = new AuthPrincipal("operator", "account-1");

    private final ObjectMapper mapper = new ObjectMapper();
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:price-behavior-" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
    private PriceBehaviorResearchService service;
    private FakeCandleSource candles;

    @BeforeEach
    void setUp() {
        WorkbenchOpportunityService opportunity = new WorkbenchOpportunityService(jdbc, mapper,
                mock(CandleOutlookService.class), mock(CryptoInstrumentAvailabilityService.class), CLOCK,
                60_000, 120_000);
        opportunity.setup();
        new PriceBehaviorResearchSchema(jdbc).initialize();
        candles = new FakeCandleSource();
        service = new PriceBehaviorResearchService(jdbc, mapper, candles, true, true, false, 6, 200, 31,
                CLOCK, Runnable::run);
        service.setTypeEnabled(OPERATOR, true);
    }

    @Test
    void taskPersistsSamplesAndCanBeReopenedFromObservationToInputWindow() throws Exception {
        seedObservation(1, CUTOFF_ONE, true);
        seedObservation(2, CUTOFF_TWO, true);

        JsonNode submitted = service.submit(OPERATOR, request("task-one", "2026-01-01T00:00:00Z"));

        assertEquals("SUCCEEDED", submitted.path("status").asText());
        assertEquals(64, submitted.path("inputDigest").asText().length());
        JsonNode reopened = service.getTask(OPERATOR, submitted.path("taskId").asText());
        assertEquals("SUCCEEDED", reopened.path("status").asText());
        assertTrue(reopened.path("result").path("totals").path("observations").asInt() >= 2);

        JsonNode observations = service.observations("BTC-USDT-SWAP", null, null, null, null, 6, 50, 0);
        assertTrue(observations.path("total").asInt() >= 2);
        JsonNode first = observations.path("items").get(0);
        assertEquals(61, first.path("inputWindow").path("bars").asInt());
        assertEquals(64, first.path("inputWindow").path("digest").asText().length());
        assertEquals("MATCHED", first.path("inputWindow").path("rebuildStatus").asText());
        assertTrue(first.path("inputWindow").path("startAt").asText()
                .compareTo(first.path("inputWindow").path("endAt").asText()) < 0);

        JsonNode detail = service.observation(first.path("id").asLong());
        assertTrue(detail.path("zones").path("support").isObject());
        assertTrue(detail.path("plans").isArray());
        assertTrue(detail.path("payload").isObject());
        assertEquals("OKX_PUBLIC", detail.path("dataSource").asText());
    }

    @Test
    void duplicateTaskReusesSamplesWithoutInflatingCounts() {
        seedObservation(1, CUTOFF_ONE, true);
        seedObservation(2, CUTOFF_TWO, true);

        JsonNode first = service.submit(OPERATOR, request("task-a", "2026-01-01T00:00:00Z"));
        JsonNode second = service.submit(OPERATOR, request("task-b", "2026-01-01T00:00:00Z"));

        assertEquals(2L, count("SELECT COUNT(*) FROM price_behavior_observation"));
        JsonNode result = service.getTask(OPERATOR, second.path("taskId").asText()).path("result");
        assertEquals(0, result.path("newSampleCount").asInt());
        assertEquals(2, result.path("reusedSampleCount").asInt());
        assertEquals(service.getTask(OPERATOR, first.path("taskId").asText()).path("result")
                .path("totals").path("triggered").asInt(), result.path("totals").path("triggered").asInt());
    }

    @Test
    void overlappingObservationWindowsAreListedButCountedOnlyOnce() {
        seedObservation(1, CUTOFF_ONE, true);
        seedObservation(2, CUTOFF_TWO, true);
        service.submit(OPERATOR, request("overlap", "2026-01-01T00:00:00Z"));

        JsonNode summary = service.summary(null, null, 6);
        JsonNode longRow = null;
        for (JsonNode market : summary.path("markets")) {
            if ("BTC-USDT-SWAP".equals(market.path("instId").asText())) {
                for (JsonNode direction : market.path("directions")) {
                    if ("LONG".equals(direction.path("direction").asText())) longRow = direction;
                }
            }
        }
        assertNotNull(longRow);
        assertEquals(1, longRow.path("triggered").asInt());
        assertEquals(1, longRow.path("overlapSkipped").asInt());
        assertEquals(2, service.observations(null, null, null, null, null, 6, 50, 0).path("total").asInt());
    }

    @Test
    void sameIdempotencyKeyWithDifferentInputIsRejected() {
        seedObservation(1, CUTOFF_ONE, true);
        service.submit(OPERATOR, request("fixed-key", "2026-01-01T00:00:00Z"));
        ObjectNode changed = request("fixed-key", "2026-02-01T00:00:00Z");
        changed.put("horizonBars", 5);

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.submit(OPERATOR, changed));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
    }

    @Test
    void typeDisableBlocksNewTasksAndEnableRestores() {
        seedObservation(1, CUTOFF_ONE, true);
        JsonNode disabled = service.setTypeEnabled(OPERATOR, false);
        assertFalse(disabled.path("enabled").asBoolean());
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.submit(OPERATOR, request("blocked", "2026-01-01T00:00:00Z")));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        service.setTypeEnabled(OPERATOR, true);
        assertEquals("SUCCEEDED", service.submit(OPERATOR, request("allowed", "2026-01-01T00:00:00Z"))
                .path("status").asText());
    }

    @Test
    void rebuildMismatchIsExposedInSummaryInsteadOfBeingHidden() {
        seedObservation(1, CUTOFF_ONE, false);
        service.submit(OPERATOR, request("mismatch", "2026-01-01T00:00:00Z"));
        JsonNode summary = service.summary(null, null, 6);
        JsonNode longRow = null;
        for (JsonNode market : summary.path("markets")) {
            for (JsonNode direction : market.path("directions")) {
                if ("LONG".equals(direction.path("direction").asText())
                        && "BTC-USDT-SWAP".equals(market.path("instId").asText())) longRow = direction;
            }
        }
        assertNotNull(longRow);
        assertEquals(1, longRow.path("rebuild").path("mismatch").asInt());
        assertEquals(0, longRow.path("triggered").asInt());
        assertEquals(1, longRow.path("pendingVerification").asInt());
        assertTrue(longRow.path("performance").path("meanForwardReturn").isNull());
        assertEquals(1, summary.path("totals").path("pendingVerification").asInt());
    }

    @Test
    void futureBarsOnlyAdvancePendingAndVerifiedConclusionCannotRegress() {
        seedObservation(1, CUTOFF_ONE, true);
        candles.visibleThrough = 61;

        JsonNode first = service.submit(OPERATOR, request("pending-first", "x"));
        assertEquals("SUCCEEDED", first.path("status").asText());
        JsonNode observation = service.observations("BTC-USDT-SWAP", null, null, null, null, 6, 50, 0)
                .path("items").get(0);
        assertEquals("PENDING", observation.path("outcome").asText());
        long observationId = observation.path("id").asLong();

        candles.visibleThrough = 79;
        JsonNode advanced = service.submit(OPERATOR, request("pending-advance", "x"));
        assertEquals(1, advanced.path("result").path("updatedSampleCount").asInt());
        JsonNode afterAdvance = service.observation(observationId);
        assertNotEquals("PENDING", afterAdvance.path("outcome").asText());
        assertEquals(2, afterAdvance.path("evaluationRevision").asInt());
        assertEquals("PENDING_ADVANCE", afterAdvance.path("revisions").get(0).path("changeType").asText());
        assertEquals(true, afterAdvance.path("revisions").get(0).path("applied").asBoolean());

        candles.visibleThrough = 61;
        JsonNode regressed = service.submit(OPERATOR, request("pending-regress", "x"));
        assertEquals(1, regressed.path("result").path("ignoredCorrectionCount").asInt());
        JsonNode afterRegress = service.observation(observationId);
        assertNotEquals("PENDING", afterRegress.path("outcome").asText());
        assertEquals(2, afterRegress.path("evaluationRevision").asInt());
        assertEquals("REJECTED_CORRECTION", afterRegress.path("revisions").get(0).path("changeType").asText());
        assertEquals(false, afterRegress.path("revisions").get(0).path("applied").asBoolean());
    }

    @Test
    void localRerunSeesPrecedingNeighborAndMatchesFullRerun() {
        seedObservation(1, CUTOFF_ONE, true);
        seedObservation(2, CUTOFF_TWO, true);

        ObjectNode firstOnly = requestRange("first-only", CUTOFF_ONE.minusMillis(1), CUTOFF_ONE);
        service.submit(OPERATOR, firstOnly);
        ObjectNode secondOnly = requestRange("second-only", CUTOFF_TWO.minusMillis(1), CUTOFF_TWO);
        service.submit(OPERATOR, secondOnly);

        assertEquals(1, summaryLong().path("triggered").asInt());
        assertEquals(1, summaryLong().path("overlapSkipped").asInt());

        service.submit(OPERATOR, requestRange("full-rerun", CUTOFF_ONE.minusMillis(1), CUTOFF_TWO));
        assertEquals(1, summaryLong().path("triggered").asInt());
        assertEquals(1, summaryLong().path("overlapSkipped").asInt());
    }

    @Test
    void queuedTaskRecoversAfterServiceRestartWithFrozenInputAndEvents() {
        seedObservation(1, CUTOFF_ONE, true);
        Queue<Runnable> scheduled = new ArrayDeque<>();
        PriceBehaviorResearchService offline = new PriceBehaviorResearchService(jdbc, mapper, candles,
                true, true, false, 6, 200, 31, CLOCK, scheduled::add);
        JsonNode queued = offline.submit(OPERATOR, request("restart-queued", "x"));
        assertEquals("QUEUED", queued.path("status").asText());
        assertTrue(queued.path("frozenInputAvailable").asBoolean());
        String taskId = queued.path("taskId").asText();
        String frozenDigest = queued.path("inputDigest").asText();
        assertEquals(1, scheduled.size());
        jdbc.update("UPDATE market_structure_observation SET input_digest=?", "0".repeat(64));
        candles.visibleThrough = 61;

        PriceBehaviorResearchService restarted = new PriceBehaviorResearchService(jdbc, mapper, candles,
                true, true, false, 6, 200, 31, CLOCK, Runnable::run);
        restarted.recoverPendingTasks();

        JsonNode completed = restarted.getTask(OPERATOR, taskId);
        assertEquals("SUCCEEDED", completed.path("status").asText());
        assertEquals(frozenDigest, completed.path("inputDigest").asText());
        assertEquals(1, completed.path("attempt").asInt());
        assertEquals(3, completed.path("events").size());
        JsonNode completedEvent = completed.path("events").get(completed.path("events").size() - 1);
        assertEquals("completed", completedEvent.path("type").asText());
        assertEquals(completed.path("resultDigest").asText(),
                completedEvent.path("data").path("resultDigest").asText());
        assertTrue(completedEvent.path("data").has("result"));
        JsonNode restored = restarted.observations("BTC-USDT-SWAP", null, null, null, null, 6, 50, 0)
                .path("items").get(0);
        assertEquals("MATCHED", restored.path("inputWindow").path("rebuildStatus").asText());
        assertNotEquals("PENDING", restored.path("outcome").asText());
    }

    @Test
    void expiredRunningTaskIsRequeuedFromFrozenInputAndCompleted() {
        seedObservation(1, CUTOFF_ONE, true);
        Queue<Runnable> scheduled = new ArrayDeque<>();
        PriceBehaviorResearchService offline = new PriceBehaviorResearchService(jdbc, mapper, candles,
                true, true, false, 6, 200, 31, CLOCK, scheduled::add);
        String taskId = offline.submit(OPERATOR, request("interrupted", "x")).path("taskId").asText();
        jdbc.update("""
                UPDATE price_behavior_task SET status='RUNNING', attempt=1, lease_owner='dead-worker',
                  lease_until_ms=?, started_at_ms=?, updated_at_ms=? WHERE task_id=?
                """, CLOCK.millis() - 1, CLOCK.millis() - 1000, CLOCK.millis() - 1000, taskId);

        PriceBehaviorResearchService restarted = new PriceBehaviorResearchService(jdbc, mapper, candles,
                true, true, false, 6, 200, 31, CLOCK, Runnable::run);
        restarted.recoverPendingTasks();

        JsonNode completed = restarted.getTask(OPERATOR, taskId);
        assertEquals("SUCCEEDED", completed.path("status").asText());
        assertEquals(2, completed.path("attempt").asInt());
        assertEquals(1, completed.path("recoveryCount").asInt());
        assertTrue(eventTypes(completed).contains("lease_expired"));
        assertTrue(eventTypes(completed).contains("requeued"));
    }

    @Test
    void exhaustedInterruptedTaskGetsExplicitFailureTerminalState() {
        seedObservation(1, CUTOFF_ONE, true);
        Queue<Runnable> scheduled = new ArrayDeque<>();
        PriceBehaviorResearchService offline = new PriceBehaviorResearchService(jdbc, mapper, candles,
                true, true, false, 6, 200, 31, CLOCK, scheduled::add);
        String taskId = offline.submit(OPERATOR, request("exhausted", "x")).path("taskId").asText();
        jdbc.update("""
                UPDATE price_behavior_task SET status='RUNNING', attempt=3, max_attempts=3,
                  lease_owner='dead-worker', lease_until_ms=?, updated_at_ms=? WHERE task_id=?
                """, CLOCK.millis() - 1, CLOCK.millis() - 1000, taskId);

        PriceBehaviorResearchService restarted = new PriceBehaviorResearchService(jdbc, mapper, candles,
                true, true, false, 6, 200, 31, CLOCK, Runnable::run);
        restarted.recoverPendingTasks();

        JsonNode failed = restarted.getTask(OPERATOR, taskId);
        assertEquals("FAILED", failed.path("status").asText());
        assertTrue(failed.path("failureReason").asText().contains("TASK_INTERRUPTED"));
        assertTrue(eventTypes(failed).contains("lease_expired"));
        assertEquals("failed", failed.path("events").get(failed.path("events").size() - 1).path("type").asText());
    }

    @Test
    void legacyRunningTaskWithoutLeaseOrFrozenInputFailsExplicitly() {
        seedObservation(1, CUTOFF_ONE, true);
        Queue<Runnable> scheduled = new ArrayDeque<>();
        PriceBehaviorResearchService offline = new PriceBehaviorResearchService(jdbc, mapper, candles,
                true, true, false, 6, 200, 31, CLOCK, scheduled::add);
        String taskId = offline.submit(OPERATOR, request("legacy-running", "x")).path("taskId").asText();
        jdbc.update("""
                UPDATE price_behavior_task SET status='RUNNING', attempt=1, lease_owner='legacy',
                  lease_until_ms=NULL, input_json=NULL, updated_at_ms=? WHERE task_id=?
                """, CLOCK.millis() - 1000, taskId);

        PriceBehaviorResearchService restarted = new PriceBehaviorResearchService(jdbc, mapper, candles,
                true, true, false, 6, 200, 31, CLOCK, Runnable::run);
        restarted.recoverPendingTasks();

        JsonNode failed = restarted.getTask(OPERATOR, taskId);
        assertEquals("FAILED", failed.path("status").asText());
        assertTrue(failed.path("failureReason").asText().contains("FROZEN_INPUT_UNAVAILABLE"));
        assertTrue(eventTypes(failed).contains("lease_expired"));
    }

    @Test
    void idempotencyLookupSurvivesClockAdvanceAndListFilter() {
        seedObservation(1, CUTOFF_ONE, true);
        Queue<Runnable> scheduled = new ArrayDeque<>();
        PriceBehaviorResearchService offline = new PriceBehaviorResearchService(jdbc, mapper, candles,
                true, true, false, 6, 200, 31, CLOCK, scheduled::add);
        ObjectNode body = request("clock-stable", "x");
        body.remove("from");
        body.remove("to");
        JsonNode first = offline.submit(OPERATOR, body);
        assertEquals("QUEUED", first.path("status").asText());

        PriceBehaviorResearchService later = new PriceBehaviorResearchService(jdbc, mapper, candles,
                true, true, false, 6, 200, 31,
                Clock.fixed(CLOCK.instant().plusMillis(H4), ZoneOffset.UTC), Runnable::run);
        JsonNode replay = later.submit(OPERATOR, body.deepCopy());
        assertEquals(first.path("taskId").asText(), replay.path("taskId").asText());
        JsonNode listed = later.listTasks(OPERATOR, 20, "clock-stable");
        assertEquals(1, listed.path("total").asInt());
        assertEquals(first.path("taskId").asText(), listed.path("items").get(0).path("taskId").asText());
    }

    private ObjectNode request(String key, String ignored) {
        return requestRange(key, CUTOFF_ONE, CUTOFF_TWO);
    }

    private ObjectNode requestRange(String key, Instant from, Instant to) {
        ObjectNode body = mapper.createObjectNode();
        body.putArray("instIds").add("BTC-USDT-SWAP");
        body.put("from", from.toString()).put("to", to.toString())
                .put("horizonBars", 6).put("idempotencyKey", key);
        return body;
    }

    private JsonNode summaryLong() {
        JsonNode summary = service.summary(null, null, 6);
        for (JsonNode market : summary.path("markets")) {
            if (!"BTC-USDT-SWAP".equals(market.path("instId").asText())) continue;
            for (JsonNode direction : market.path("directions")) {
                if ("LONG".equals(direction.path("direction").asText())) return direction;
            }
        }
        throw new AssertionError("missing BTC LONG summary");
    }

    private static List<String> eventTypes(JsonNode task) {
        List<String> result = new ArrayList<>();
        for (JsonNode event : task.path("events")) result.add(event.path("type").asText());
        return result;
    }

    private void seedObservation(int id, Instant cutoff, boolean matchingDigest) {
        candles.ensureSeries();
        Analysis analysis = WorkbenchStructureCalculator.calculate("BTC-USDT-SWAP",
                candles.sliceFor(cutoff), cutoff).analysis();
        String digest = matchingDigest ? analysis.inputDigest()
                : "0000000000000000000000000000000000000000000000000000000000000000";
        ObjectNode payload = mapper.createObjectNode();
        payload.put("instId", "BTC-USDT-SWAP").put("timeframe", "4H")
                .put("dataCutoffAt", cutoff.toString()).put("observedAt", cutoff.plusSeconds(30).toString())
                .put("source", "OKX_PUBLIC").put("algorithmVersion", WorkbenchStructureCalculator.VERSION)
                .put("inputDigest", digest).put("status", "OPPORTUNITY")
                .put("preferredDirection", "LONG").put("signalOpenAt", analysis.signalOpenAt().toString());
        ObjectNode zones = payload.putObject("zones");
        zones.set("support", zone(analysis.support()));
        zones.set("resistance", zone(analysis.resistance()));
        ObjectNode base = payload.putObject("base");
        base.set("support", zone(analysis.baseSupport()));
        base.set("resistance", zone(analysis.baseResistance()));
        ArrayNode plans = payload.putArray("plans");
        analysis.plans().forEach(plan -> plans.addObject().put("direction", plan.direction())
                .put("trigger", plan.trigger()).put("invalid", plan.invalid())
                .put("target", plan.target()).put("confirmed", plan.confirmed()));
        jdbc.update("""
                INSERT INTO market_structure_observation(inst_id,timeframe,data_cutoff_at,observed_at,valid_until,
                  algorithm_version,source,input_digest,status,preferred_direction,rejection_reason,payload)
                VALUES(?,?,?,?,?,?,?,?,?,?,NULL,?)
                """, "BTC-USDT-SWAP", "4H", Timestamp.from(cutoff), Timestamp.from(cutoff.plusSeconds(30)),
                Timestamp.from(cutoff.plusMillis(H4)), WorkbenchStructureCalculator.VERSION, "OKX_PUBLIC",
                digest, "OPPORTUNITY", "LONG", payload.toString());
        assertTrue(id > 0);
    }

    private ObjectNode zone(WorkbenchStructureCalculator.Zone zone) {
        return mapper.createObjectNode().put("center", zone.center()).put("lower", zone.lower())
                .put("upper", zone.upper()).put("count", zone.count());
    }

    private long count(String sql) {
        return jdbc.queryForObject(sql, Long.class);
    }

    private final class FakeCandleSource implements PriceBehaviorCandleSource {
        private final List<Candle> series = new ArrayList<>();
        private int visibleThrough = 79;

        void ensureSeries() {
            if (!series.isEmpty()) return;
            for (int index = 0; index < 80; index++) {
                double high = index % 6 == 3 ? 110 : 103;
                double low = index % 6 == 2 ? 90 : 97;
                series.add(candle(index, 100, high, low, 100, 10));
            }
            Analysis first = WorkbenchStructureCalculator.calculate("BTC-USDT-SWAP",
                    new ArrayList<>(series.subList(0, 61)), CUTOFF_ONE).analysis();
            double firstClose = first.support().upper() + 0.5;
            series.set(60, candle(60, firstClose - 0.25, firstClose + 0.25,
                    first.support().upper() - 0.1, firstClose, 20));
            Analysis second = WorkbenchStructureCalculator.calculate("BTC-USDT-SWAP",
                    new ArrayList<>(series.subList(2, 63)), CUTOFF_TWO).analysis();
            double secondClose = second.support().upper() + 0.5;
            series.set(62, candle(62, secondClose - 0.25, secondClose + 0.25,
                    second.support().upper() - 0.1, secondClose, 20));
        }

        List<Candle> sliceFor(Instant cutoff) {
            ensureSeries();
            long lastOpen = cutoff.toEpochMilli() - H4;
            long firstOpen = lastOpen - 60 * H4;
            return series.stream().filter(candle -> {
                long open = Instant.parse(candle.datetime()).toEpochMilli();
                return open >= firstOpen && open <= lastOpen;
            }).toList();
        }

        @Override
        public Snapshot latest(String instId) {
            ensureSeries();
            return new Snapshot(List.copyOf(series.subList(0, visibleThrough + 1)),
                    Instant.ofEpochMilli(visibleThrough * H4), "OKX_PUBLIC");
        }

        private Candle candle(int index, double open, double high, double low, double close, double volume) {
            return new Candle(Instant.ofEpochMilli(index * H4).toString(), decimal(open), decimal(high),
                    decimal(low), decimal(close), decimal(volume).toPlainString(),
                    decimal(volume * 10).toPlainString(), true);
        }

        private BigDecimal decimal(double value) {
            return BigDecimal.valueOf(value);
        }
    }
}
