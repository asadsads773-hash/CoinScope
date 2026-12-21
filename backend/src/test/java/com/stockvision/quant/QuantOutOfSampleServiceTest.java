package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class QuantOutOfSampleServiceTest {
    private static final String BTC = "BTC-USDT-SWAP";
    private static final String DATASET = "coinscope-market-candles";
    private static final long INTERVAL = 900_000L;
    private static final long ANCHOR = Instant.parse("2026-12-18T00:00:00Z").toEpochMilli();
    private static final long WARMUP = 100;
    private static final long INITIAL = 301;
    private static final long VALIDATION = 301;
    private static final long FOLDS = 2;
    private static final long EMBARGO = 8;
    private static final long HOLDOUT = 301;

    private final ObjectMapper mapper = new ObjectMapper();
    private QuantTradingService history;
    private OKXDemoGateway market;
    private QuantServiceClient runtime;
    private JdbcTemplate jdbc;
    private QuantOutOfSampleRepository repository;
    private QuantOutOfSampleService service;
    private List<long[]> ranges;
    private AtomicReference<String> historyFailure;
    private AtomicReference<JsonNode> currentInstrument;
    private AtomicReference<String> strategyCodeDigest;
    private AtomicReference<QuantTradingService.DatasetCoverage> coverageOverride;
    private AtomicReference<Boolean> crashOnHoldout;
    private AtomicReference<CountDownLatch> holdoutEntered;
    private AtomicReference<CountDownLatch> holdoutRelease;

    @BeforeEach
    void setUp() {
        history = mock(QuantTradingService.class);
        market = mock(OKXDemoGateway.class);
        runtime = mock(QuantServiceClient.class);
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:oos-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        new QuantOutOfSampleSchema(jdbc).initialize();
        repository = new QuantOutOfSampleRepository(jdbc);
        ranges = new ArrayList<>();
        historyFailure = new AtomicReference<>();
        currentInstrument = new AtomicReference<>(instrument());
        strategyCodeDigest = new AtomicReference<>("b".repeat(64));
        coverageOverride = new AtomicReference<>();
        crashOnHoldout = new AtomicReference<>(false);
        holdoutEntered = new AtomicReference<>();
        holdoutRelease = new AtomicReference<>();
        when(market.instrument(BTC)).thenAnswer(invocation -> currentInstrument.get());
        when(runtime.templates()).thenAnswer(invocation -> catalog());
        when(history.confirmedWindow(eq(BTC), eq("15m"), anyLong(), anyLong()))
                .thenAnswer(invocation -> {
                    long start = invocation.getArgument(2);
                    long end = invocation.getArgument(3);
                    ranges.add(new long[] { start, end });
                    if (historyFailure.get() != null) {
                        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, historyFailure.get());
                    }
                    int count = Math.toIntExact((end - start) / INTERVAL);
                    return candles(start, count);
                });
        when(history.coverage(eq(BTC), eq("15m"), anyLong(), anyLong(), eq(DATASET)))
                .thenAnswer(invocation -> {
                    if (coverageOverride.get() != null) return coverageOverride.get();
                    long start = invocation.getArgument(2);
                    long end = invocation.getArgument(3);
                    long required = (end - start) / INTERVAL;
                    return new QuantTradingService.DatasetCoverage(true, required, required, "");
                });
        when(history.confirmedDatasetWindow(eq(BTC), eq("15m"), anyLong(), anyLong(), eq(DATASET)))
                .thenAnswer(invocation -> {
                    long start = invocation.getArgument(2);
                    long end = invocation.getArgument(3);
                    ranges.add(new long[] { start, end });
                    if (historyFailure.get() != null) {
                        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, historyFailure.get());
                    }
                    int count = Math.toIntExact((end - start) / INTERVAL);
                    return new QuantTradingService.DatasetWindow(candles(start, count), DATASET);
                });
        when(runtime.outOfSample(any())).thenAnswer(invocation -> {
            JsonNode payload = invocation.getArgument(0);
            if ("holdout".equals(payload.path("mode").asText())) {
                if (crashOnHoldout.get()) throw new AssertionError("simulated process death");
                if (holdoutEntered.get() != null) {
                    holdoutEntered.get().countDown();
                    try {
                        if (!holdoutRelease.get().await(10, TimeUnit.SECONDS)) {
                            throw new AssertionError("holdout latch timed out");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                }
            }
            return response(payload);
        });
        service = new QuantOutOfSampleService(history, market, runtime, repository, mapper,
                Clock.fixed(Instant.ofEpochMilli(ANCHOR + INTERVAL), ZoneOffset.UTC), true);
    }

    @Test
    void acceptsDemoCapitalWithoutLoweringOtherBacktestLimits() {
        ObjectNode valid = request("capital-200");
        ((ObjectNode) valid.get("costs")).put("capital",200);
        assertEquals("200",service.create("owner-1","operator",valid).at("/plan/costs/capital").asText());
        ObjectNode invalid = request("capital-199");
        ((ObjectNode) invalid.get("costs")).put("capital",199);
        assertThrows(ResponseStatusException.class,()->service.create("owner-1","operator",invalid));
    }

    @Test
    void createLocksImmutablePlanAndIsIdempotentBeforeAnyHistoryRead() {
        JsonNode first = service.create("owner-1", "operator", request("key-1"));
        JsonNode replay = service.create("owner-1", "operator", request("key-1"));
        assertEquals(first.path("taskId").asText(), replay.path("taskId").asText());
        assertEquals("REGISTERED", first.path("status").asText());
        assertEquals("UNSEEN", first.path("holdout").path("status").asText());
        assertEquals(64, first.path("planDigest").asText().length());
        assertEquals(64, first.path("holdoutKey").asText().length());
        assertEquals("HISTORICAL_BLIND", first.path("plan").path("observationType").asText());
        assertEquals(DATASET, first.path("plan").path("dataset").asText());
        assertEquals(64, first.path("plan").path("executionLockDigest").asText().length());
        verifyNoInteractions(history);
        verify(runtime, never()).outOfSample(any());
        verify(market, times(2)).instrument(BTC);

        ObjectNode conflict = request("key-1");
        conflict.put("initialTrainBars", 302);
        var error = assertThrows(ResponseStatusException.class,
                () -> service.create("owner-1", "operator", conflict));
        assertEquals(409, error.getStatusCode().value());
    }

    @Test
    void developmentNeverLoadsHoldoutAndRetuningCreatesImmutableVersions() {
        JsonNode task = service.create("owner-1", "operator", request("key-2"));
        String id = task.path("taskId").asText();
        JsonNode first = service.run("owner-1", "operator", id, candidates(5, 20));
        assertEquals("READY_FOR_HOLDOUT", first.path("status").asText(), first.toString());
        assertEquals(1, first.path("versions").size());
        assertEquals("SEALED", first.path("versions").get(0).path("result")
                .path("holdout").path("state").asText());
        assertEquals(first.path("holdout").path("status").asText(), "UNSEEN");
        assertEquals(1, ranges.size());
        assertEquals(task.path("plan").path("inputStartMs").asLong(), ranges.getFirst()[0]);
        assertEquals(task.path("plan").path("developmentEndMs").asLong(), ranges.getFirst()[1]);
        assertTrue(ranges.getFirst()[1] < task.path("plan").path("holdoutStartMs").asLong());

        JsonNode second = service.run("owner-1", "operator", id, candidates(7, 25));
        assertEquals(2, second.path("versions").size());
        assertEquals(2, second.path("latestVersion").asInt());
        assertNotEquals(second.path("versions").get(0).path("parameterDigest").asText(),
                second.path("versions").get(1).path("parameterDigest").asText());
        assertNotEquals(second.path("versions").get(0).path("inputDigest").asText(),
                second.path("versions").get(1).path("inputDigest").asText());
        assertEquals(2, ranges.size());
        verify(runtime, times(2)).outOfSample(any());
    }

    @Test
    void firstHoldoutViewIsLoggedAndRepeatedViewUsesCacheWithoutReloading() {
        String id = service.create("owner-1", "operator", request("key-3")).path("taskId").asText();
        service.run("owner-1", "operator", id, candidates(5, 20));
        assertEquals(1, ranges.size());

        JsonNode opened = service.holdout("owner-1", "operator", id, null);
        assertEquals("COMPLETED", opened.path("status").asText());
        assertEquals("FIRST_INDEPENDENT_VIEW", opened.path("viewDisposition").asText());
        assertEquals("COMPLETED", opened.path("holdout").path("status").asText());
        assertTrue(opened.path("holdout").path("result").path("holdout")
                .path("independent").asBoolean());
        assertEquals(2, ranges.size());
        assertEquals("HOLDOUT_VIEW_STARTED", lastOfType(opened, "HOLDOUT_VIEW_STARTED")
                .path("eventType").asText());
        assertEquals("HOLDOUT_VIEW_COMPLETED", lastOfType(opened, "HOLDOUT_VIEW_COMPLETED")
                .path("eventType").asText());

        JsonNode repeated = service.holdout("owner-1", "operator", id, null);
        assertEquals("REPEATED_CACHED_VIEW", repeated.path("viewDisposition").asText());
        assertTrue(repeated.path("holdout").path("result").isObject());
        assertEquals(2, ranges.size());
        assertEquals("REPEATED_CACHED_VIEW",
                repeated.path("viewLog").get(repeated.path("viewLog").size() - 1)
                        .path("eventType").asText());
    }

    @Test
    void retunedVersionAndDifferentTaskCannotRelabelViewedWindowAsIndependent() {
        String id = service.create("owner-1", "operator", request("key-4")).path("taskId").asText();
        service.run("owner-1", "operator", id, candidates(5, 20));
        service.holdout("owner-1", "operator", id, null);
        service.run("owner-1", "operator", id, candidates(7, 25));
        var retuned = assertThrows(ResponseStatusException.class,
                () -> service.holdout("owner-1", "operator", id,
                        mapper.createObjectNode().put("version", 2)));
        assertEquals(409, retuned.getStatusCode().value());
        assertTrue(retuned.getReason().contains("不能重标为独立新样本"));

        String other = service.create("owner-1", "operator", request("key-5")).path("taskId").asText();
        service.run("owner-1", "operator", other, candidates(5, 20));
        int before = ranges.size();
        var replay = assertThrows(ResponseStatusException.class,
                () -> service.holdout("owner-1", "operator", other, null));
        assertEquals(409, replay.getStatusCode().value());
        assertEquals(before, ranges.size());
        JsonNode stored = service.get("owner-1", other);
        assertEquals("HOLDOUT_REFUSED_ALREADY_VIEWED",
                stored.path("viewLog").get(stored.path("viewLog").size() - 1)
                        .path("eventType").asText());
    }

    @Test
    void missingQualifiedDataWaitsWithoutShorteningAndPersistsAcrossRestart() {
        String id = service.create("owner-1", "operator", request("key-6")).path("taskId").asText();
        historyFailure.set("历史 K 线有缺口，合格样本不足。");
        JsonNode waiting = service.run("owner-1", "operator", id, candidates(5, 20));
        assertEquals("WAITING_FOR_NEW_SAMPLE", waiting.path("status").asText());
        assertTrue(waiting.path("failureReason").asText().contains("缺口"));
        assertEquals("WAITING_FOR_NEW_SAMPLE",
                waiting.path("versions").get(0).path("status").asText());
        verify(runtime, never()).outOfSample(any());

        QuantOutOfSampleService restarted = new QuantOutOfSampleService(
                history, market, runtime, repository, mapper,
                Clock.fixed(Instant.ofEpochMilli(ANCHOR + 2 * INTERVAL), ZoneOffset.UTC), true);
        JsonNode reopened = restarted.get("owner-1", id);
        assertEquals("WAITING_FOR_NEW_SAMPLE", reopened.path("status").asText());
        assertEquals(id, reopened.path("taskId").asText());
    }

    @Test
    void missingHoldoutCoverageWaitsWithoutOpeningAndRetriesSameVersionAfterRestart() {
        String id = service.create("owner-1", "operator", request("key-7")).path("taskId").asText();
        service.run("owner-1", "operator", id, candidates(5, 20));
        assertEquals(1, ranges.size());
        coverageOverride.set(new QuantTradingService.DatasetCoverage(
                false, WARMUP + HOLDOUT, WARMUP + HOLDOUT - 1, "保留期还缺一根；未打开行情。"));
        JsonNode waiting = service.holdout("owner-1", "operator", id, null);
        assertEquals("WAITING_FOR_DATA", waiting.path("status").asText());
        assertEquals("WAITING_FOR_DATA", waiting.path("viewDisposition").asText());
        assertEquals("WAITING_FOR_DATA", waiting.path("holdout").path("status").asText());
        assertTrue(waiting.path("holdout").path("retryable").asBoolean());
        assertEquals(1, ranges.size());
        verify(runtime, times(1)).outOfSample(any());
        JsonNode waitingEvent = lastOfType(waiting, "HOLDOUT_WAITING_FOR_DATA");
        assertTrue(waitingEvent.path("detail").path("noHoldoutDataOpened").asBoolean());
        assertTrue(waitingEvent.path("detail").path("retryableSameVersion").asBoolean());

        coverageOverride.set(null);
        QuantOutOfSampleService restarted = new QuantOutOfSampleService(
                history, market, runtime, repository, mapper,
                Clock.fixed(Instant.ofEpochMilli(ANCHOR + 2 * INTERVAL), ZoneOffset.UTC), true);
        JsonNode reopened = restarted.get("owner-1", id);
        assertEquals("WAITING_FOR_DATA", reopened.path("status").asText());
        JsonNode completed = restarted.holdout("owner-1", "operator", id, null);
        assertEquals("FIRST_INDEPENDENT_VIEW", completed.path("viewDisposition").asText());
        assertEquals("COMPLETED", completed.path("holdout").path("status").asText());
        assertEquals(1, completed.path("versions").size());
        assertEquals(2, ranges.size());
        verify(runtime, times(2)).outOfSample(any());
    }

    @Test
    void openedHoldoutFailureConsumesWindowAndCannotRetryAfterDataAppears() {
        String id = service.create("owner-1", "operator", request("key-7b")).path("taskId").asText();
        service.run("owner-1", "operator", id, candidates(5, 20));
        historyFailure.set("最终保留期行情不足。");
        JsonNode failed = service.holdout("owner-1", "operator", id, null);
        assertEquals("FAILED_CONSUMED", failed.path("viewDisposition").asText());
        assertEquals("FAILED_CONSUMED", failed.path("holdout").path("status").asText());
        assertTrue(failed.path("holdout").path("failureReason").asText().contains("不足"));
        assertEquals("HOLDOUT_SAMPLE_OPENED",
                lastOfType(failed, "HOLDOUT_SAMPLE_OPENED").path("eventType").asText());

        historyFailure.set(null);
        var retry = assertThrows(ResponseStatusException.class,
                () -> service.holdout("owner-1", "operator", id, null));
        assertEquals(409, retry.getStatusCode().value());
        assertTrue(retry.getReason().contains("已失败消耗"));
    }

    @Test
    void shiftedWindowOverlapping300BarsIsRejectedButBoundaryAdjacentWindowIsIndependent() {
        String first = service.create("owner-1", "operator", request("key-overlap-1"))
                .path("taskId").asText();
        service.run("owner-1", "operator", first, candidates(5, 20));
        assertEquals("COMPLETED",
                service.holdout("owner-1", "operator", first, null).path("holdout").path("status").asText());

        String shifted = service.create("owner-1", "operator",
                request("key-overlap-2", ANCHOR + INTERVAL, "HISTORICAL_BLIND")).path("taskId").asText();
        service.run("owner-1", "operator", shifted, candidates(5, 20));
        int beforeShifted = ranges.size();
        var overlap = assertThrows(ResponseStatusException.class,
                () -> service.holdout("owner-1", "operator", shifted, null));
        assertEquals(409, overlap.getStatusCode().value());
        assertTrue(overlap.getReason().contains("相交"));
        assertEquals(beforeShifted, ranges.size());
        JsonNode refused = service.get("owner-1", shifted);
        assertEquals("HOLDOUT_REFUSED_ALREADY_VIEWED",
                refused.path("viewLog").get(refused.path("viewLog").size() - 1)
                        .path("eventType").asText());

        String adjacent = service.create("owner-1", "operator",
                request("key-overlap-3", ANCHOR - HOLDOUT * INTERVAL, "HISTORICAL_BLIND"))
                .path("taskId").asText();
        service.run("owner-1", "operator", adjacent, candidates(5, 20));
        JsonNode boundary = service.holdout("owner-1", "operator", adjacent, null);
        assertEquals("FIRST_INDEPENDENT_VIEW", boundary.path("viewDisposition").asText());
        assertEquals("COMPLETED", boundary.path("holdout").path("status").asText());
        assertEquals(ANCHOR - HOLDOUT * INTERVAL,
                boundary.path("holdout").path("windowEndMs").asLong());
    }

    @Test
    void concurrentTasksInSameStudyScopeAtomicallyRejectOverlappingView() throws Exception {
        String first = service.create("owner-1", "operator", request("key-concurrent-1"))
                .path("taskId").asText();
        String second = service.create("owner-1", "operator",
                request("key-concurrent-2", ANCHOR + INTERVAL, "HISTORICAL_BLIND"))
                .path("taskId").asText();
        service.run("owner-1", "operator", first, candidates(5, 20));
        service.run("owner-1", "operator", second, candidates(5, 20));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holdoutEntered.set(entered);
        holdoutRelease.set(release);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var future = pool.submit(() -> service.holdout("owner-1", "operator", first, null));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var rejected = assertThrows(ResponseStatusException.class,
                    () -> service.holdout("owner-1", "operator", second, null));
            assertEquals(409, rejected.getStatusCode().value());
            release.countDown();
            assertEquals("FIRST_INDEPENDENT_VIEW",
                    future.get(10, TimeUnit.SECONDS).path("viewDisposition").asText());
        } finally {
            release.countDown();
            pool.shutdownNow();
            holdoutEntered.set(null);
            holdoutRelease.set(null);
        }
    }

    @Test
    void retryingWaitingVersionIsRejectedIfOverlappingWindowWasRevealedMeanwhile() {
        String waitingTask = service.create("owner-1", "operator", request("key-wait-race-1"))
                .path("taskId").asText();
        service.run("owner-1", "operator", waitingTask, candidates(5, 20));
        coverageOverride.set(new QuantTradingService.DatasetCoverage(false, WARMUP + HOLDOUT, 0, "未备齐"));
        assertEquals("WAITING_FOR_DATA",
                service.holdout("owner-1", "operator", waitingTask, null).path("status").asText());

        coverageOverride.set(null);
        String overlapping = service.create("owner-1", "operator",
                request("key-wait-race-2", ANCHOR + INTERVAL, "HISTORICAL_BLIND"))
                .path("taskId").asText();
        service.run("owner-1", "operator", overlapping, candidates(5, 20));
        assertEquals("COMPLETED", service.holdout("owner-1", "operator", overlapping, null)
                .path("holdout").path("status").asText());

        var rejected = assertThrows(ResponseStatusException.class,
                () -> service.holdout("owner-1", "operator", waitingTask, null));
        assertEquals(409, rejected.getStatusCode().value());
        JsonNode stored = service.get("owner-1", waitingTask);
        assertEquals("FAILED", stored.path("status").asText());
        assertEquals("OVERLAP_BLOCKED", stored.path("holdout").path("status").asText());
        assertFalse(stored.path("holdout").path("retryable").asBoolean());
    }

    @Test
    void changedContractMultiplierOrStrategyCodeRequiresPlanRebuildWithoutConsumingWindow() {
        String changedContract = service.create("owner-1", "operator", request("key-spec-1"))
                .path("taskId").asText();
        service.run("owner-1", "operator", changedContract, candidates(5, 20));
        currentInstrument.set(instrument("0.02"));
        JsonNode rebuild = service.holdout("owner-1", "operator", changedContract, null);
        assertEquals("NEEDS_PLAN_REBUILD", rebuild.path("status").asText());
        assertEquals("NEEDS_PLAN_REBUILD", rebuild.path("viewDisposition").asText());
        assertEquals("UNSEEN", rebuild.path("holdout").path("status").asText());
        assertEquals(1, ranges.size());
        verify(runtime, times(1)).outOfSample(any());
        assertTrue(lastOfType(rebuild, "EXECUTION_LOCK_CHANGED").path("detail")
                .path("rebuildPlanRequired").asBoolean());

        currentInstrument.set(instrument("0.01"));
        String changedCode = service.create("owner-1", "operator", request("key-spec-2"))
                .path("taskId").asText();
        service.run("owner-1", "operator", changedCode, candidates(5, 20));
        strategyCodeDigest.set("c".repeat(64));
        JsonNode codeRebuild = service.holdout("owner-1", "operator", changedCode, null);
        assertEquals("NEEDS_PLAN_REBUILD", codeRebuild.path("viewDisposition").asText());
        assertEquals("UNSEEN", codeRebuild.path("holdout").path("status").asText());
    }

    @Test
    void revealedEvidenceCanStillBeReadByOriginalVersionAfterSpecificationChanges() {
        String id = service.create("owner-1", "operator", request("key-cache-1"))
                .path("taskId").asText();
        service.run("owner-1", "operator", id, candidates(5, 20));
        assertEquals("COMPLETED", service.holdout("owner-1", "operator", id, null)
                .path("holdout").path("status").asText());
        int before = ranges.size();
        int calls = mockingDetails(runtime).getInvocations().stream()
                .filter(item -> "outOfSample".equals(item.getMethod().getName())).toList().size();
        currentInstrument.set(instrument("0.02"));
        strategyCodeDigest.set("d".repeat(64));
        JsonNode cached = service.holdout("owner-1", "operator", id, null);
        assertEquals("REPEATED_CACHED_VIEW", cached.path("viewDisposition").asText());
        assertTrue(cached.path("holdout").path("result").path("holdout").path("independent").asBoolean());
        assertEquals(before, ranges.size());
        int after = mockingDetails(runtime).getInvocations().stream()
                .filter(item -> "outOfSample".equals(item.getMethod().getName())).toList().size();
        assertEquals(calls, after);
    }

    @Test
    void processInterruptionAfterOpeningBecomesInterruptedAndConsumesSameWindow() {
        String id = service.create("owner-1", "operator", request("key-crash-1"))
                .path("taskId").asText();
        service.run("owner-1", "operator", id, candidates(5, 20));
        crashOnHoldout.set(true);
        assertThrows(AssertionError.class, () -> service.holdout("owner-1", "operator", id, null));
        JsonNode inFlight = service.get("owner-1", id);
        assertEquals("OPENED", inFlight.path("holdout").path("status").asText());

        QuantOutOfSampleService restarted = new QuantOutOfSampleService(
                history, market, runtime, repository, mapper,
                Clock.fixed(Instant.ofEpochMilli(ANCHOR + 31 * 60_000L + INTERVAL), ZoneOffset.UTC), true);
        JsonNode interrupted = restarted.get("owner-1", id);
        assertEquals("INTERRUPTED", interrupted.path("status").asText());
        assertEquals("INTERRUPTED", interrupted.path("holdout").path("status").asText());
        assertEquals("HOLDOUT_VIEW_INTERRUPTED",
                lastOfType(interrupted, "HOLDOUT_VIEW_INTERRUPTED").path("eventType").asText());
        assertTrue(interrupted.path("holdout").path("result").isMissingNode());
        crashOnHoldout.set(false);
        var retry = assertThrows(ResponseStatusException.class,
                () -> restarted.holdout("owner-1", "operator", id, null));
        assertEquals(409, retry.getStatusCode().value());
        assertTrue(retry.getReason().contains("中断"));
    }

    @Test
    void preregisteredForwardObservationWaitsBeforeDeadlineThenCompletesOnce() {
        long forwardAnchor = ANCHOR + 2 * INTERVAL;
        String id = service.create("owner-1", "operator",
                request("key-forward-1", forwardAnchor, "PREREGISTERED_FORWARD"))
                .path("taskId").asText();
        JsonNode task = service.get("owner-1", id);
        assertEquals("PREREGISTERED_FORWARD", task.path("plan").path("observationType").asText());
        service.run("owner-1", "operator", id, candidates(5, 20));
        JsonNode waiting = service.holdout("owner-1", "operator", id, null);
        assertEquals("WAITING_FOR_DATA", waiting.path("status").asText());
        assertEquals("PREREGISTERED_FORWARD",
                lastOfType(waiting, "HOLDOUT_WAITING_FOR_DATA").path("detail")
                        .path("observationType").asText());
        assertEquals(1, ranges.size());

        QuantOutOfSampleService later = new QuantOutOfSampleService(
                history, market, runtime, repository, mapper,
                Clock.fixed(Instant.ofEpochMilli(forwardAnchor + INTERVAL), ZoneOffset.UTC), true);
        JsonNode completed = later.holdout("owner-1", "operator", id, null);
        assertEquals("FIRST_INDEPENDENT_VIEW", completed.path("viewDisposition").asText());
        assertEquals("PREREGISTERED_FORWARD",
                completed.path("holdout").path("result").path("holdout")
                        .path("observationType").asText());
        assertEquals(1, completed.path("versions").size());
    }

    @Test
    void disableIsSingleTaskAndPreservesHistoryButBlocksRunAndReveal() {
        String id = service.create("owner-1", "operator", request("key-8")).path("taskId").asText();
        service.run("owner-1", "operator", id, candidates(5, 20));
        JsonNode disabled = service.disable("owner-1", "operator", id);
        assertFalse(disabled.path("taskEnabled").asBoolean());
        assertEquals("DISABLED", disabled.path("status").asText());
        assertEquals(1, disabled.path("versions").size());
        assertThrows(ResponseStatusException.class,
                () -> service.run("owner-1", "operator", id, candidates(7, 25)));
        assertThrows(ResponseStatusException.class,
                () -> service.holdout("owner-1", "operator", id, null));
        assertEquals("DISABLED", service.get("owner-1", id).path("status").asText());
    }

    @Test
    void featureFlagIsFailClosedAndOwnerIsolationIsEnforced() {
        QuantOutOfSampleService off = new QuantOutOfSampleService(
                history, market, runtime, repository, mapper,
                Clock.fixed(Instant.ofEpochMilli(ANCHOR), ZoneOffset.UTC), false);
        JsonNode listed = off.list("owner-1");
        assertFalse(listed.path("enabled").asBoolean());
        assertEquals(503, assertThrows(ResponseStatusException.class,
                () -> off.create("owner-1", "operator", request("key-off"))).getStatusCode().value());

        String id = service.create("owner-1", "operator", request("key-9")).path("taskId").asText();
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> service.get("owner-2", id)).getStatusCode().value());
    }

    private ObjectNode request(String key) {
        return request(key, ANCHOR, "HISTORICAL_BLIND");
    }

    private ObjectNode request(String key, long anchor, String observationType) {
        ObjectNode costs = mapper.createObjectNode().put("capital", 100000)
                .put("rate", 0.0005).put("slippageBps", 2).put("unitVolume", 1);
        ObjectNode request = mapper.createObjectNode().put("idempotencyKey", key)
                .put("templateId", "double-ma").put("instId", BTC).put("bar", "15m")
                .put("warmupBars", WARMUP).put("initialTrainBars", INITIAL)
                .put("validationBars", VALIDATION).put("validationFolds", FOLDS)
                .put("embargoBars", EMBARGO).put("labelHorizonBars", 1)
                .put("holdoutBars", HOLDOUT).put("anchorEndMs", anchor)
                .put("observationType", observationType);
        request.set("costs", costs);
        return request;
    }

    private ObjectNode candidates(int fast, int slow) {
        ObjectNode input = mapper.createObjectNode();
        input.putArray("candidates").addObject().putObject("parameters")
                .put("fast_window", fast).put("slow_window", slow);
        return input;
    }

    private ObjectNode instrument() {
        return instrument("0.01");
    }

    private ObjectNode instrument(String ctVal) {
        return mapper.createObjectNode().put("instId", BTC).put("ctVal", new BigDecimal(ctVal))
                .put("ctValCcy", "BTC").put("settleCcy", "USDT").put("ctType", "linear")
                .put("state", "live").put("tickSz", new BigDecimal("0.1"))
                .put("lotSz", new BigDecimal("0.01")).put("minSz", new BigDecimal("0.01"));
    }

    private ObjectNode catalog() {
        ObjectNode catalog = mapper.createObjectNode();
        catalog.putObject("engine").put("name", "vn.py CTA").put("version", "4.0.0")
                .put("ctaVersion", "1.4.0").put("ctaCommit", "test-commit");
        catalog.putObject("rules").put("matchingRule",
                "next-bar-open-ohlc-no-intrabar-ordering-v1");
        catalog.putArray("templates").addObject().put("id", "double-ma")
                .put("version", "1.0.0").put("codeDigest", strategyCodeDigest.get());
        return catalog;
    }

    private static JsonNode lastOfType(JsonNode snapshot, String type) {
        JsonNode found = null;
        for (JsonNode event : snapshot.path("viewLog")) {
            if (type.equals(event.path("eventType").asText())) found = event;
        }
        assertNotNull(found, type);
        return found;
    }

    private List<Candle> candles(long start, int count) {
        var result = new ArrayList<Candle>();
        for (int index = 0; index < count; index++) {
            String datetime = Instant.ofEpochMilli(start + index * INTERVAL).toString();
            BigDecimal price = new BigDecimal("60000").add(new BigDecimal(index % 50));
            result.add(new Candle(datetime, price, price.add(BigDecimal.TEN),
                    price.subtract(BigDecimal.TEN), price.add(BigDecimal.ONE), "100", "6000000", true));
        }
        return result;
    }

    private JsonNode response(JsonNode payload) {
        String mode = payload.path("mode").asText();
        String planDigest = payload.path("planDigest").asText();
        String holdoutKey = payload.path("holdoutKey").asText();
        String dataDigest = payload.path("dataDigest").asText();
        String contractDigest = payload.path("instrumentDigest").asText();
        ObjectNode response = mapper.createObjectNode().put("mode", mode)
                .put("algorithmVersion", QuantOutOfSampleSupport.ALGORITHM_VERSION)
                .put("planDigest", planDigest).put("holdoutKey", holdoutKey)
                .put("dataDigest", dataDigest)
                .put("executionLockDigest", payload.path("plan").path("executionLockDigest").asText())
                .put("evidenceVersion", QuantOutOfSampleSupport.EVIDENCE_VERSION);
        response.set("executionLock", payload.path("plan").path("executionLock").deepCopy());
        if ("development".equals(mode)) {
            ArrayNode digests = mapper.createArrayNode();
            payload.path("candidates").forEach(item ->
                    digests.add(QuantOutOfSampleSupport.parameterDigest(item.path("parameters"), mapper)));
            String candidateDigest = QuantOutOfSampleSupport.digest(digests, mapper);
            String parameterDigest = digests.get(0).asText();
            String inputDigest = QuantOutOfSampleSupport.inputDigest(
                    "development", planDigest, candidateDigest, dataDigest, contractDigest, mapper);
            response.put("status", "READY_FOR_HOLDOUT")
                    .put("version", "oos-" + parameterDigest.substring(0, 16))
                    .put("candidateDigest", candidateDigest)
                    .put("parameterDigest", parameterDigest)
                    .put("inputDigest", inputDigest);
            response.putObject("selectedParameters")
                    .setAll((ObjectNode) payload.path("candidates").get(0).path("parameters").deepCopy());
            response.putArray("folds").addObject().put("number", 1);
            response.putObject("standardization").put("fitDigest", "a".repeat(64));
            response.putObject("holdout").put("state", "SEALED").putNull("result").putNull("inputDigest");
            return response;
        }
        String parameterDigest = payload.path("parameterDigest").asText();
        String inputDigest = QuantOutOfSampleSupport.inputDigest(
                "holdout", planDigest, parameterDigest, dataDigest, contractDigest, mapper);
        response.put("status", "COMPLETED").put("parameterDigest", parameterDigest)
                .put("inputDigest", inputDigest);
        response.putObject("holdout").put("independent", true)
                .put("observationType", payload.path("plan").path("observationType").asText())
                .putObject("standardizationApplied")
                .put("frozenFitDigest", payload.path("standardization").path("fitDigest").asText());
        return response;
    }
}
