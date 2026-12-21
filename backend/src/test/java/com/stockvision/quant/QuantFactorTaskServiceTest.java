package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class QuantFactorTaskServiceTest {
    private static final long INTERVAL = 14_400_000L;
    private final ObjectMapper mapper = new ObjectMapper();
    private MutableClock clock;
    private JdbcTemplate jdbc;
    private QuantFactorTaskProperties properties;
    private QuantFactorTaskStore store;
    private QuantTradingService history;
    private QuantServiceClient quant;
    private QuantFactorScanService snapshotService;
    private QuantFactorTaskService tasks;
    private QuantFactorTaskWorker worker;
    private final AtomicInteger searchCalls = new AtomicInteger();
    private final List<JsonNode> requests = new ArrayList<>();
    private volatile BiFunction<JsonNode, Integer, String> statusPolicy = this::defaultStatus;
    private volatile boolean leakagePassed = true;
    private volatile RuntimeException searchFailure;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        String database = "factor-task-" + UUID.randomUUID();
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + database + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        var schema = new QuantFactorTaskSchema(jdbc);
        schema.initialize();
        schema.initialize();
        store = new QuantFactorTaskStore(jdbc, new DataSourceTransactionManager(dataSource));
        properties = new QuantFactorTaskProperties();
        properties.setEnabled(true);
        properties.setScheduleEnabled(true);
        properties.setLeaseMs(30_000);
        properties.setMaxAttempts(2);
        properties.setMaxHypotheses(24);
        properties.setMaxDurationMs(15_000);
        history = mock(QuantTradingService.class);
        quant = mock(QuantServiceClient.class);
        when(history.confirmedWindow(anyString(), anyString(), anyLong(), anyLong())).thenAnswer(invocation -> {
            String inst = invocation.getArgument(0);
            double base = "BTC-USDT-SWAP".equals(inst) ? 100.0 : 200.0;
            var candles = new ArrayList<Candle>();
            for (int index = 0; index < 300; index++) {
                double close = base + index + Math.sin(index / 7.0);
                candles.add(new Candle(null, null, null, null, BigDecimal.valueOf(close), null, null, true));
            }
            return candles;
        });
        when(quant.factorSearch(any())).thenAnswer(invocation -> search(invocation.getArgument(0)));
        snapshotService = new QuantFactorScanService(history, quant, mapper, clock);
        tasks = new QuantFactorTaskService(store, properties, mapper, clock, "test-revision");
        worker = new QuantFactorTaskWorker(store, tasks, snapshotService, quant, properties, mapper, clock,
                "test-worker");
    }

    @Test
    void scheduledMethodCreatesOneBoundedTaskPerClosedBucketAndRunsWithoutManualSubmit() {
        tasks.setSchedule(true, "operator-account");
        worker.runScheduledOnce();
        worker.runScheduledOnce();

        var before = tasks.list("reader-account", "FACTOR_SCAN");
        assertEquals(1, before.path("tasks").size());
        JsonNode scheduled = before.path("tasks").get(0);
        assertEquals("SYSTEM", scheduled.path("owner").asText());
        assertEquals("SCHEDULE", scheduled.path("triggerType").asText());
        assertEquals("COMPLETED", scheduled.path("status").asText());
        assertEquals(12, scheduled.path("progress").path("total").asInt());
        assertEquals(4, before.path("schedule").size());
        assertTrue(before.path("schedule").path("workerEnabled").asBoolean());
        assertTrue(before.path("schedule").path("enabled").asBoolean());
        assertTrue(before.path("schedule").path("configuredEnabled").asBoolean());

        JsonNode detail = tasks.detail("reader-account", scheduled.path("id").asText());
        assertEquals("COMPLETED", detail.path("status").asText());
        assertEquals(12, detail.path("trials").size());
        assertEquals(12, detail.path("progress").path("completed").asInt());
        assertTrue(detail.path("trials").get(0).path("pValue").isNumber());
        assertTrue(detail.path("trials").get(0).path("development").path("rankIc").isNumber());
        var stored = store.findTask(scheduled.path("id").asText()).orElseThrow();
        assertEquals(tasks.taskPlanSha(stored, stored.inputSha256(),
                        tasks.hypotheses(stored, stored.inputSha256())),
                detail.path("result").path("planSha256").asText());
        assertEquals(6, searchCalls.get());
        assertTrue(requests.stream().allMatch(request -> request.path("familySize").asInt() == 12));
        assertTrue(requests.stream().allMatch(request -> request.path("hypotheses").size() == 1));
        assertTrue(requests.stream().allMatch(request -> !request.path("hypotheses").get(0).has("instId")));
        assertTrue(requests.stream().allMatch(request -> request.path("budget").has("maxTrials")
                && request.path("budget").has("remainingMs")));
        assertTrue(requests.stream().allMatch(request -> request.path("maxWallMs").asLong() <= 15_000));
        assertEquals(1, detail.path("events").findValues("kind").stream()
                .filter(node -> "SCHEDULED".equals(node.asText())).count());
        assertFalse(detail.path("leakageCheck").path("passed").isMissingNode());

        clock.advance(Duration.ofMillis(INTERVAL));
        worker.runScheduledOnce();
        assertEquals(2, tasks.list("reader-account", "FACTOR_SCAN").path("tasks").size());
    }

    @Test
    void sharedEvaluationKeyVectorMatchesPythonSelectionPolicy() {
        String input = "a".repeat(64);
        String hypothesis = "momentum:1:20:1:8:BTC-USDT-SWAP:4H:6:3:2";
        assertEquals("2fe385362c0683dcedbf0c3036f84ab28ddb3cf725241b2e224f7642718cb707",
                QuantFactorTaskService.sha256(input + "|" + hypothesis));
        assertEquals("455d2e4ee05cf111e6123ebb978360578ae88e3e84b6719d3f254bbdfa58d519",
                QuantFactorTaskService.evaluationKey(input, hypothesis, 24));
    }

    @Test
    void idempotencyOwnerIsolationDisableEnableAndCancelArePersisted() {
        JsonNode request = request();
        JsonNode first = tasks.submit("account-a", "request-key-001", request);
        JsonNode same = tasks.submit("account-a", "request-key-001", request);
        assertEquals(first.path("id").asText(), same.path("id").asText());
        assertEquals("request-key-001", first.path("idempotencyKey").asText());
        assertThrows(ResponseStatusException.class,
                () -> tasks.submit("account-a", "request-key-001", changedRequest()));
        JsonNode other = tasks.submit("account-b", "request-key-001", request);
        assertNotEquals(first.path("id").asText(), other.path("id").asText());
        assertThrows(ResponseStatusException.class,
                () -> tasks.detail("account-b", first.path("id").asText()));
        assertEquals(1, tasks.list("account-b", "FACTOR_SCAN").path("tasks").size());

        String id = first.path("id").asText();
        assertEquals("DISABLED", tasks.disable("account-a", id).path("status").asText());
        assertFalse(tasks.detail("account-a", id).path("enabled").asBoolean());
        assertEquals("QUEUED", tasks.enable("account-a", id).path("status").asText());
        assertEquals("CANCELLED", tasks.cancel("account-a", id).path("status").asText());
        assertThrows(ResponseStatusException.class, () -> tasks.cancel("account-a", id));
    }

    @Test
    void scheduledSystemTaskCanBeDisabledReenabledAndCancelledByOperatorScope() {
        tasks.setSchedule(true, "operator-account");
        var task = tasks.ensureScheduledTask(clock.millis());
        assertNotNull(task);
        String id = task.id();
        assertEquals("DISABLED", tasks.disable("operator-account", id).path("status").asText());
        assertEquals("QUEUED", tasks.enable("operator-account", id).path("status").asText());
        assertEquals("CANCELLED", tasks.cancel("operator-account", id).path("status").asText());
    }

    @Test
    void scheduleCannotClaimEnabledWhenDeploymentConfigurationIsOff() {
        properties.setScheduleEnabled(false);
        assertThrows(ResponseStatusException.class, () -> tasks.setSchedule(true, "operator-account"));
        JsonNode listed = tasks.list("operator-account", "FACTOR_SCAN");
        assertFalse(listed.path("schedule").path("enabled").asBoolean());
        assertFalse(listed.path("schedule").path("configuredEnabled").asBoolean());
    }

    @Test
    void runningCancelIsFinalizedAfterLeaseExpiryWithoutScoring() {
        JsonNode submitted = tasks.submit("account-a", "cancel-recovery-001", request());
        String id = submitted.path("id").asText();
        long started = clock.millis();
        assertEquals(1, store.claimTask(id, "crashed-worker", started, started + 1_000));
        tasks.cancel("account-a", id);
        clock.advance(Duration.ofSeconds(5));

        worker.runWorkerOnce();

        JsonNode detail = tasks.detail("account-a", id);
        assertEquals("CANCELLED", detail.path("status").asText());
        assertEquals(0, searchCalls.get());
        assertTrue(detail.path("events").findValues("kind").stream()
                .anyMatch(node -> "CANCELLED".equals(node.asText())));
    }

    @Test
    void inFlightDuplicateDoesNotClaimDuplicateScoreOrCompletedStatus() {
        JsonNode first = tasks.submit("account-a", "inflight-source-001", request());
        worker.runWorkerOnce();
        String firstId = first.path("id").asText();
        int before = searchCalls.get();
        long leaseUntil = clock.millis() + 60_000;
        jdbc.update("""
                UPDATE quant_factor_evaluation SET status='RUNNING',owner_token='other-live-worker',
                    lease_until_ms=?,updated_at_ms=? WHERE task_id=?
                """, leaseUntil, clock.millis(), firstId);

        JsonNode second = tasks.submit("account-a", "inflight-wait-001", request());
        worker.runWorkerOnce();
        JsonNode detail = tasks.detail("account-a", second.path("id").asText());

        assertEquals(before, searchCalls.get());
        assertEquals("FAILED", detail.path("status").asText());
        assertEquals("NO_SCORED_TRIALS", detail.path("failureCode").asText());
        assertEquals(12, detail.path("trials").size());
        for (JsonNode trial : detail.path("trials")) {
            assertEquals("FAILED", trial.path("status").asText());
            assertTrue(trial.path("duplicateRelationship").asText().startsWith("IN_FLIGHT_TASK:"));
        }
    }

    @Test
    void expiredLeaseIsRecoveredWithNewAttemptAndOldWorkerCannotWriteBack() {
        JsonNode submitted = tasks.submit("account-a", "lease-recovery-001", request());
        String id = submitted.path("id").asText();
        long started = clock.millis();
        assertEquals(1, store.claimTask(id, "old-worker:lease", started, started + 1_000));
        clock.advance(Duration.ofSeconds(5));

        worker.runWorkerOnce();

        JsonNode detail = tasks.detail("account-a", id);
        assertEquals("COMPLETED", detail.path("status").asText());
        assertEquals(2, detail.path("attempt").asInt());
        assertEquals(6, searchCalls.get());
        assertEquals(0, store.finishTask(id, "old-worker:lease", 1, "COMPLETED", "{}", null,
                null, null, 0, 12, clock.millis()));
        assertEquals(0, store.heartbeat(id, "old-worker:lease", 1, clock.millis() + 30_000, clock.millis()));
        assertEquals("COMPLETED", store.findTask(id).orElseThrow().status());
    }

    @Test
    void repeatedWorkerDeathAtAttemptLimitEndsFailedWithRemainingTrialsQueryable() {
        JsonNode submitted = tasks.submit("account-a", "lease-exhausted-001", request());
        String id = submitted.path("id").asText();
        long first = clock.millis();
        assertEquals(1, store.claimTask(id, "dead-worker-1", first, first + 1_000));
        clock.advance(Duration.ofSeconds(5));
        long second = clock.millis();
        assertEquals(1, store.claimTask(id, "dead-worker-2", second, second + 1_000));
        clock.advance(Duration.ofSeconds(5));

        worker.runWorkerOnce();

        JsonNode detail = tasks.detail("account-a", id);
        assertEquals("FAILED", detail.path("status").asText());
        assertEquals("MAX_ATTEMPTS_EXCEEDED", detail.path("failureCode").asText());
        assertEquals(2, detail.path("attempt").asInt());
        assertEquals(0, detail.path("trials").size());
        assertTrue(detail.path("failureReason").asText().contains("最大尝试次数"));
        assertEquals(0, searchCalls.get());
    }

    @Test
    void sameFrozenHypothesisAcrossTasksReusesGlobalEvaluationWithoutCallingPython() {
        JsonNode first = tasks.submit("account-a", "duplicate-eval-001", request());
        worker.runWorkerOnce();
        assertEquals("COMPLETED", tasks.detail("account-a", first.path("id").asText()).path("status").asText());
        assertEquals(6, searchCalls.get());

        JsonNode second = tasks.submit("account-a", "duplicate-eval-002", request());
        worker.runWorkerOnce();
        JsonNode detail = tasks.detail("account-a", second.path("id").asText());

        assertEquals("COMPLETED", detail.path("status").asText());
        assertEquals(6, searchCalls.get());
        int duplicateCount = 0;
        for (JsonNode trial : detail.path("trials")) {
            if ("DUPLICATE_REUSED".equals(trial.path("status").asText())) duplicateCount++;
        }
        assertEquals(12, duplicateCount);
        assertTrue(detail.path("trials").findValues("duplicateRelationship").stream()
                .allMatch(node -> node.asText().startsWith("DUPLICATE_OF_TASK:")));
        for (JsonNode trial : detail.path("trials")) {
            assertEquals("DEDUPLICATION", trial.path("stage").asText());
            assertTrue(trial.path("pValue").isNull());
            assertTrue(trial.path("holdout").isNull());
            assertEquals("REUSED_NOT_INDEPENDENT",
                    trial.path("result").path("evidenceUse").asText());
            assertFalse(trial.path("result").path("independentHoldout").asBoolean(true));
            assertEquals(first.path("id").asText(),
                    trial.path("result").path("sourceTaskId").asText());
        }
        assertEquals(0, detail.path("result").path("resultSummary")
                .path("independentCandidateCount").asInt());
        assertEquals(12, detail.path("result").path("resultSummary")
                .path("duplicateReuseCount").asInt());
        assertEquals(QuantFactorTaskService.BUCKET_RULE,
                detail.path("result").path("resultSummary")
                        .path("bucketRule").path("method").asText());
        assertEquals(64, detail.path("result").path("resultSummary")
                .path("decisionSha256").asText().length());
    }

    @Test
    void familySizeChangePreventsCrossFamilyConclusionReuse() {
        when(history.confirmedWindow(eq("ETH-USDT-SWAP"), anyString(), anyLong(), anyLong()))
                .thenThrow(new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "fixture unavailable"));
        statusPolicy = (request, index) -> request.path("familySize").asInt() == 12
                ? "ELIMINATED" : defaultStatus(request, index);
        JsonNode broad = tasks.submit("account-a", "family-broad-001", request());
        worker.runWorkerOnce();
        assertEquals("COMPLETED", tasks.detail("account-a", broad.path("id").asText())
                .path("status").asText());
        int broadCalls = searchCalls.get();
        assertEquals(6, broadCalls);

        ObjectNode narrowRequest = request();
        ((ArrayNode) narrowRequest.path("instIds")).remove(1);
        JsonNode narrow = tasks.submit("account-a", "family-narrow-001", narrowRequest);
        worker.runWorkerOnce();
        JsonNode narrowDetail = tasks.detail("account-a", narrow.path("id").asText());
        JsonNode broadDetail = tasks.detail("account-a", broad.path("id").asText());

        assertEquals(12, searchCalls.get(), "不同试验族必须重新计算，不得复用旧校正结论");
        assertEquals("COMPLETED", narrowDetail.path("status").asText());
        JsonNode broadTrial = findByHypothesis(broadDetail, "momentum", 1, "BTC-USDT-SWAP");
        JsonNode narrowTrial = findByHypothesis(narrowDetail, "momentum", 1, "BTC-USDT-SWAP");
        assertEquals(broadTrial.path("hypothesisKey").asText(), narrowTrial.path("hypothesisKey").asText());
        assertEquals(broadTrial.path("rawMetricsKey").asText(), narrowTrial.path("rawMetricsKey").asText());
        assertNotEquals(broadTrial.path("evaluationKey").asText(),
                narrowTrial.path("evaluationKey").asText());
        assertEquals("CANDIDATE", narrowTrial.path("status").asText());
        assertEquals(12, broadTrial.path("selectionPolicy").path("familySize").asInt());
        assertEquals(6, narrowTrial.path("selectionPolicy").path("familySize").asInt());
    }

    @Test
    void overlappingPriorHoldoutIsRetainedAsNonIndependentEvidence() {
        JsonNode first = tasks.submit("account-a", "overlap-first-001", request());
        worker.runWorkerOnce();
        String firstId = first.path("id").asText();
        clock.advance(Duration.ofMillis(INTERVAL));

        JsonNode second = tasks.submit("account-a", "overlap-second-001", request());
        worker.runWorkerOnce();
        JsonNode detail = tasks.detail("account-a", second.path("id").asText());
        JsonNode trial = findByHypothesis(detail, "momentum", 1, "BTC-USDT-SWAP");

        assertEquals(12, searchCalls.get(), "重叠窗口应重新计算，但不能计为新的独立确认");
        assertEquals("DUPLICATE_REUSED", trial.path("status").asText());
        assertEquals("DEDUPLICATION", trial.path("stage").asText());
        assertEquals("OVERLAPPING_HOLDOUT_NOT_INDEPENDENT", trial.path("reason").asText());
        assertEquals("OVERLAPS_TASK:" + firstId, trial.path("duplicateOf").asText());
        assertFalse(trial.path("independentHoldout").asBoolean(true));
        assertTrue(trial.path("result").path("holdoutOverlap").asBoolean());
        assertEquals("RECOMPUTED_OVERLAP_NOT_INDEPENDENT",
                trial.path("result").path("evidenceUse").asText());
        assertFalse(trial.path("result").path("evidenceSummary")
                .path("independentHoldout").asBoolean(true));
        assertEquals(0, detail.path("result").path("resultSummary")
                .path("independentCandidateCount").asInt());
        assertEquals(1, detail.path("result").path("resultSummary")
                .path("duplicateReuseCount").asInt());
        assertEquals(QuantFactorTaskService.BUCKET_RULE,
                detail.path("result").path("resultSummary")
                        .path("bucketRule").path("method").asText());
    }

    @Test
    void restartedWorkerResumesCompletedGroupsFromPersistedEvidence() {
        JsonNode submitted = tasks.submit("account-a", "restart-resume-001", request());
        String id = submitted.path("id").asText();
        doAnswer(invocation -> {
            JsonNode request = invocation.getArgument(0);
            JsonNode response = search(request);
            if (searchCalls.get() == 2) {
                jdbc.update("""
                        UPDATE quant_factor_task SET lease_owner='simulated-crash',lease_until_ms=?
                        WHERE id=?
                        """, clock.millis() + 1_000, id);
            }
            return response;
        }).when(quant).factorSearch(any());

        worker.runWorkerOnce();
        assertEquals("RUNNING", store.findTask(id).orElseThrow().status());
        assertEquals(2, searchCalls.get());
        var completedBefore = store.trials(id).stream()
                .filter(item -> "CANDIDATE".equals(item.status()) || "ELIMINATED".equals(item.status()))
                .toList();
        assertFalse(completedBefore.isEmpty());
        Map<Long, Long> finishedBefore = new java.util.HashMap<>();
        for (var trial : completedBefore) {
            assertNotNull(trial.finishedAtMs());
            finishedBefore.put(trial.id(), trial.finishedAtMs());
        }

        int requestsBeforeRestart = requests.size();
        clock.advance(Duration.ofSeconds(31));
        QuantFactorTaskWorker restarted = new QuantFactorTaskWorker(
                store, tasks, snapshotService, quant, properties, mapper, clock, "restarted-worker");
        restarted.runWorkerOnce();

        JsonNode detail = tasks.detail("account-a", id);
        assertEquals("COMPLETED", detail.path("status").asText());
        assertEquals(2, detail.path("attempt").asInt());
        assertEquals(7, searchCalls.get());
        assertTrue(requests.subList(requestsBeforeRestart, requests.size()).stream()
                .noneMatch(request -> "momentum".equals(request.path("hypotheses").get(0)
                        .path("formulaId").asText())
                        && request.path("hypotheses").get(0).path("direction").asInt() == 1));
        for (var trial : store.trials(id).stream()
                .filter(item -> finishedBefore.containsKey(item.id())).toList()) {
            assertEquals(finishedBefore.get(trial.id()), trial.finishedAtMs(),
                    "已完成的试验在重启后不得被重新写入");
        }
    }

    @Test
    void incompatibleStoredResearchVersionFailsClosedAfterFreezingEvidence() {
        JsonNode submitted = tasks.submit("account-a", "old-version-001", request());
        String id = submitted.path("id").asText();
        jdbc.update("UPDATE quant_factor_task SET method_version=2,search_version=1 WHERE id=?", id);

        worker.runWorkerOnce();

        JsonNode detail = tasks.detail("account-a", id);
        assertEquals("FAILED", detail.path("status").asText());
        assertTrue(detail.path("failureReason").asText().contains("版本"));
        assertEquals(0, searchCalls.get());
        assertFalse(detail.path("inputSha256").isNull());
        assertTrue(detail.path("events").findValues("kind").stream()
                .anyMatch(node -> "INPUT_FROZEN".equals(node.asText())));
    }

    @Test
    void failedEliminatedAndBudgetExhaustedTrialsRemainQueryableAndBudgetStopsSearch() {
        properties.setMaxHypotheses(3);
        statusPolicy = (request, index) -> {
            JsonNode hypothesis = request.path("hypotheses").get(0);
            boolean secondDirection = hypothesis.path("direction").asInt() == -1;
            if (secondDirection && "momentum".equals(hypothesis.path("formulaId").asText())
                    && index == 0) return "FAILED";
            if ("momentum".equals(hypothesis.path("formulaId").asText())
                    && hypothesis.path("direction").asInt() == 1
                    && index == 0) return "CANDIDATE";
            return "ELIMINATED";
        };
        JsonNode submitted = tasks.submit("account-a", "budget-stop-001", request());
        worker.runWorkerOnce();
        JsonNode detail = tasks.detail("account-a", submitted.path("id").asText());
        Map<String, Integer> counts = new java.util.HashMap<>();
        detail.path("trials").forEach(trial -> counts.merge(trial.path("status").asText(), 1, Integer::sum));

        assertEquals("COMPLETED", detail.path("status").asText());
        assertEquals(12, detail.path("progress").path("completed").asInt());
        assertEquals(1, counts.getOrDefault("CANDIDATE", 0));
        assertEquals(1, counts.getOrDefault("ELIMINATED", 0));
        assertEquals(1, counts.getOrDefault("FAILED", 0));
        assertEquals(9, counts.getOrDefault("BUDGET_EXHAUSTED", 0));
        assertTrue(searchCalls.get() <= 2, "预算跨组用尽后不得继续调用 Python");
        for (JsonNode request : requests) {
            assertTrue(request.path("budget").path("maxTrials").asInt() <= 3);
        }
        assertTrue(detail.path("trials").findValues("reason").stream()
                .anyMatch(node -> node.asText().contains("预算")));
    }

    @Test
    void timeoutStopsRemainingGroupsAndAllTrialsHaveTerminalStatus() {
        searchFailure = new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "timeout");
        JsonNode submitted = tasks.submit("account-a", "timeout-stop-001", request());
        worker.runWorkerOnce();
        JsonNode detail = tasks.detail("account-a", submitted.path("id").asText());

        assertEquals("FAILED", detail.path("status").asText());
        assertEquals("NO_SCORED_TRIALS", detail.path("failureCode").asText());
        assertEquals(1, searchCalls.get());
        assertEquals(12, detail.path("trials").size());
        for (JsonNode trial : detail.path("trials")) {
            assertEquals("TIMED_OUT", trial.path("status").asText());
        }
        assertEquals(12, detail.path("progress").path("completed").asInt());
    }

    @Test
    void leakageFailureFailsClosedAndStatusesStayInspectable() {
        leakagePassed = false;
        JsonNode submitted = tasks.submit("account-a", "leakage-fail-001", request());
        worker.runWorkerOnce();
        JsonNode detail = tasks.detail("account-a", submitted.path("id").asText());

        assertEquals("FAILED", detail.path("status").asText());
        assertTrue(detail.path("failureReason").asText().contains("泄漏"));
        assertEquals(12, detail.path("trials").size());
        for (JsonNode trial : detail.path("trials")) assertEquals("FAILED", trial.path("status").asText());
        assertTrue(detail.path("events").size() > 0);
    }

    @Test
    void malformedOrExtraPythonTrialFailsClosed() {
        doAnswer(invocation -> {
            searchCalls.incrementAndGet();
            ObjectNode response = baseResponse(invocation.getArgument(0), true);
            ((ArrayNode) response.path("trials")).remove(0);
            return response;
        }).when(quant).factorSearch(any());
        JsonNode submitted = tasks.submit("account-a", "malformed-report-001", request());
        worker.runWorkerOnce();
        JsonNode detail = tasks.detail("account-a", submitted.path("id").asText());

        assertEquals("FAILED", detail.path("status").asText());
        assertTrue(detail.path("failureReason").asText().contains("缺失"));
    }

    @Test
    void leakagePassedFlagAloneDoesNotOverrideOverlapEvidence() {
        doAnswer(invocation -> {
            searchCalls.incrementAndGet();
            ObjectNode response = baseResponse(invocation.getArgument(0), true);
            ((ObjectNode) response.path("leakageCheck")).put("overlap", true);
            return response;
        }).when(quant).factorSearch(any());
        JsonNode submitted = tasks.submit("account-a", "leakage-structure-001", request());
        worker.runWorkerOnce();
        JsonNode detail = tasks.detail("account-a", submitted.path("id").asText());

        assertEquals("FAILED", detail.path("status").asText());
        assertTrue(detail.path("failureReason").asText().contains("泄漏"));
        for (JsonNode trial : detail.path("trials")) {
            assertEquals("FAILED", trial.path("status").asText());
        }
    }

    private JsonNode search(JsonNode request) {
        searchCalls.incrementAndGet();
        requests.add(request.deepCopy());
        if (searchFailure != null) throw searchFailure;
        return baseResponse(request, leakagePassed);
    }

    private ObjectNode baseResponse(JsonNode request, boolean leakage) {
        JsonNode snapshot = request.path("snapshot");
        JsonNode hypothesis = request.path("hypotheses").get(0);
        String inputSha = tasks.canonicalSha(snapshot);
        ObjectNode response = mapper.createObjectNode();
        response.put("methodVersion", QuantFactorTaskService.METHOD_VERSION);
        response.put("searchVersion", QuantFactorTaskService.SEARCH_VERSION);
        response.put("inputSha256", inputSha);
        response.put("planSha256", QuantFactorTaskService.sha256(hypothesis.toString() + "|" + inputSha));
        ObjectNode selectionPolicy = response.putObject("selectionPolicy");
        putSelectionPolicy(selectionPolicy, request.path("familySize").asInt());
        ObjectNode plan = response.putObject("plan");
        plan.put("familySize", request.path("familySize").asInt());
        plan.put("alpha", QuantFactorTaskService.ALPHA);
        plan.put("decisionPolicyVersion", QuantFactorTaskService.DECISION_POLICY_VERSION);
        putBucketRule(plan.putObject("bucketRule"));
        ObjectNode resultSummary = response.putObject("resultSummary");
        resultSummary.put("schemaVersion", 1);
        resultSummary.put("familySize", request.path("familySize").asInt());
        resultSummary.put("alpha", QuantFactorTaskService.ALPHA);
        resultSummary.put("decisionPolicyVersion", QuantFactorTaskService.DECISION_POLICY_VERSION);
        putBucketRule(resultSummary.putObject("bucketRule"));
        ObjectNode check = response.putObject("leakageCheck");
        check.put("passed", leakage).put("overlap", !leakage);
        check.put("developmentEndsBeforeHoldout", true).put("selectionUsesHoldout", false)
                .put("holdoutReadOnlyAfterDevelopmentGate", true);
        ArrayNode trials = response.putArray("trials");
        int maxTrials = request.path("budget").path("maxTrials").asInt();
        Set<String> targetIds = new LinkedHashSet<>();
        if (request.path("targetInstIds").isArray()) {
            request.path("targetInstIds").forEach(node -> targetIds.add(node.asText()));
        }
        int index = 0;
        for (JsonNode series : snapshot.path("series")) {
            String inst = series.path("instId").asText();
            if (!targetIds.isEmpty() && !targetIds.contains(inst)) continue;
            int direction = hypothesis.path("direction").asInt();
            int formulaVersion = hypothesis.path("formulaVersion").asInt();
            int lookback = hypothesis.path("lookback").asInt();
            int cost = hypothesis.path("costBps").asInt();
            String formula = hypothesis.path("formulaId").asText();
            String hypothesisKey = formula + ":" + formulaVersion + ":" + lookback + ":" + direction + ":"
                    + cost + ":" + inst + ":" + snapshot.path("bar").asText() + ":"
                    + snapshot.path("horizon").asInt() + ":3:2";
            String rawMetricsKey = QuantFactorTaskService.sha256(inputSha + "|" + hypothesisKey);
            String evaluationKey = QuantFactorTaskService.evaluationKey(
                    inputSha, hypothesisKey, request.path("familySize").asInt());
            ObjectNode trial = trials.addObject();
            trial.put("evaluationKey", evaluationKey).put("rawMetricsKey", rawMetricsKey)
                    .put("hypothesisKey", hypothesisKey);
            trial.set("selectionPolicy", selectionPolicy.deepCopy());
            trial.put("formulaId", formula).put("formulaVersion", formulaVersion).put("instId", inst);
            trial.put("source", "snapshot.closes").put("applicableMarket", "USDT_PERPETUAL");
            trial.put("predictionTarget",
                    "forward_log_return_" + snapshot.path("horizon").asInt() + "_bars");
            trial.put("direction", direction).put("lookbackBars", lookback).put("costBps", cost);
            String status = index >= maxTrials ? "BUDGET_EXHAUSTED" : currentStatus(request, index);
            trial.put("status", status).put("stage", "BUDGET".equals(status) ? "BUDGET" : "HOLDOUT");
            trial.put("reason", "BUDGET_EXHAUSTED".equals(status) ? "TRIAL_BUDGET" : status + "_FIXTURE");
            trial.put("pValue", status.equals("CANDIDATE") ? 0.005 : 0.4);
            trial.put("adjustedPValue", status.equals("CANDIDATE") ? 0.03 : 1.0);
            trial.put("costAdjustedContribution", status.equals("CANDIDATE") ? 6.5 : -1.0);
            trial.put("invalidationCondition", QuantFactorTaskService.INVALIDATION);
            trial.putNull("duplicateOf");
            trial.put("independentHoldout", status.equals("CANDIDATE"));
            trial.put("evidenceUse", "CURRENT_RUN");
            ObjectNode development = trial.putObject("development");
            development.put("samples", 32)
                    .put("rankIc", status.equals("CANDIDATE") ? 0.3 : 0.01);
            if (!status.equals("CANDIDATE")) {
                development.put("effectiveSamples", 20);
                putCostEvidence(development.putObject("costEvidence"), status.equals("CANDIDATE"));
            }
            if (status.equals("CANDIDATE")) {
                development.put("effectiveSamples", 20);
                putCostEvidence(development.putObject("costEvidence"), true);
                ObjectNode holdout = trial.putObject("holdout");
                holdout.put("samples", 13).put("rankIc", 0.25).put("effectiveSamples", 8);
                holdout.set("sampleWindow", sampleWindow(snapshot, true));
                putCostEvidence(holdout.putObject("costEvidence"), true);
            }
            ObjectNode evidenceSummary = trial.putObject("evidenceSummary");
            evidenceSummary.put("status", status);
            evidenceSummary.put("independentHoldout", status.equals("CANDIDATE"));
            evidenceSummary.put("decisionSha256", QuantFactorTaskService.sha256(
                    evaluationKey + "|" + status + "|" + request.path("familySize").asInt()));
            index++;
        }
        resultSummary.put("independentCandidateCount", trials.findValues("status").stream()
                .filter(node -> "CANDIDATE".equals(node.asText())).count());
        resultSummary.put("duplicateReuseCount", 0);
        resultSummary.put("allTrialsTerminal", true);
        resultSummary.put("decisionSha256", QuantFactorTaskService.sha256(response.path("trials").toString()));
        return response;
    }

    private static void putSelectionPolicy(ObjectNode policy, int familySize) {
        policy.put("familySize", familySize);
        policy.put("alpha", QuantFactorTaskService.ALPHA);
        policy.put("alphaToken", Double.toHexString(QuantFactorTaskService.ALPHA));
        policy.put("decisionPolicyVersion", QuantFactorTaskService.DECISION_POLICY_VERSION);
        policy.put("minimumSelectionSamples", QuantFactorTaskService.MIN_SELECTION_SAMPLES);
        policy.put("multiplicityMethod", "bonferroni");
        policy.put("directionRule", "rank_ic_times_direction_positive");
        policy.put("costRule", "cost_adjusted_contribution_positive");
        putBucketRule(policy.putObject("bucketRule"));
    }

    private static void putBucketRule(ObjectNode rule) {
        rule.put("version", 1);
        rule.put("method", QuantFactorTaskService.BUCKET_RULE);
        rule.put("orderDependent", false);
    }

    private void putCostEvidence(ObjectNode evidence, boolean identified) {
        evidence.put("totalSamples", 32);
        evidence.put("effectiveSamples", identified ? 20 : 0);
        putBucketRule(evidence.putObject("bucketRule"));
        ObjectNode summary = evidence.putObject("resultSummary");
        summary.put("status", identified ? "IDENTIFIED" : "INDETERMINATE_BOUNDARY_TIE");
        summary.put("costAdjustedContribution", identified ? 6.5 : 0.0);
        evidence.put("resultSha256", QuantFactorTaskService.sha256("cost-" + identified));
    }

    private ObjectNode sampleWindow(JsonNode snapshot, boolean holdout) {
        int bars = snapshot.path("bars").asInt();
        int horizon = snapshot.path("horizon").asInt();
        int split = 20 + (bars - 20) * 7 / 10;
        List<Integer> indices = new ArrayList<>();
        for (int index = 20; index < bars - horizon; index += horizon) {
            if (holdout ? index >= split : index + horizon < split) indices.add(index);
        }
        int first = indices.getFirst();
        int last = indices.getLast();
        long interval = QuantBacktestRequest.intervalMillis(snapshot.path("bar").asText());
        long end = snapshot.path("closedThrough").asLong();
        ObjectNode window = mapper.createObjectNode();
        window.put("bar", snapshot.path("bar").asText());
        window.put("firstBarIndex", first);
        window.put("lastBarIndex", last);
        window.put("firstFeatureAtMs", end - (bars - 1L - first) * interval);
        window.put("lastFeatureAtMs", end - (bars - 1L - last) * interval);
        window.put("firstOutcomeAtMs", end - (bars - 1L - first - horizon) * interval);
        window.put("lastOutcomeAtMs", end - (bars - 1L - last - horizon) * interval);
        window.put("sampleCount", indices.size());
        window.putArray("sampleIndices").addAll(indices.stream()
                .map(mapper.getNodeFactory()::numberNode).toList());
        window.put("sampleIndicesSha256", QuantFactorTaskService.sha256(indices.toString()));
        return window;
    }

    private String currentStatus(JsonNode request, int marketIndex) {
        return statusPolicy.apply(request, marketIndex);
    }

    private String defaultStatus(JsonNode request, int marketIndex) {
        JsonNode hypothesis = request.path("hypotheses").get(0);
        boolean candidate = "momentum".equals(hypothesis.path("formulaId").asText())
                && hypothesis.path("direction").asInt() == 1
                && marketIndex == 0;
        return candidate ? "CANDIDATE" : "ELIMINATED";
    }

    private JsonNode findByHypothesis(JsonNode detail, String formula, int direction, String instId) {
        for (JsonNode trial : detail.path("trials")) {
            if (formula.equals(trial.path("formulaId").asText())
                    && direction == trial.path("direction").asInt()
                    && instId.equals(trial.path("instId").asText())) {
                return trial;
            }
        }
        throw new AssertionError("未找到试验：" + formula + "/" + direction + "/" + instId);
    }

    private ObjectNode request() {
        ObjectNode request = mapper.createObjectNode();
        request.put("bar", "4H").put("bars", 300).put("horizon", 6);
        request.putArray("instIds").add("BTC-USDT-SWAP").add("ETH-USDT-SWAP");
        return request;
    }

    private JsonNode changedRequest() {
        ObjectNode request = mapper.createObjectNode();
        request.put("bar", "4H").put("bars", 310).put("horizon", 6);
        request.putArray("instIds").add("BTC-USDT-SWAP").add("ETH-USDT-SWAP");
        return request;
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant current) {
            this.current = current;
        }

        void advance(Duration duration) {
            current = current.plus(duration);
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
