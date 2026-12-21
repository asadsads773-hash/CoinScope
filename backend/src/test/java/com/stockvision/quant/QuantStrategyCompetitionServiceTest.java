package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthPrincipal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class QuantStrategyCompetitionServiceTest {
    private static final String INST = "BTC-USDT-SWAP";
    private final ObjectMapper mapper = new ObjectMapper();
    private final AuthPrincipal operator = new AuthPrincipal("operator", "account-1");
    private final AuthPrincipal other = new AuthPrincipal("other", "account-2");
    private final Instant now = Instant.parse("2026-12-18T12:00:00Z");

    private JdbcTemplate jdbc;
    private QuantResearchJobRepository repository;
    private QuantStrategyCompetitionProperties properties;
    private QuantTradingService history;
    private OKXDemoGateway market;
    private QuantServiceClient runtime;
    private QuantStrategyCompetitionService service;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:competition-" + UUID.randomUUID()
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        new QuantResearchJobSchema(jdbc).initialize();
        repository = new QuantResearchJobRepository(jdbc);
        properties = new QuantStrategyCompetitionProperties();
        properties.setEnabled(true);
        history = mock(QuantTradingService.class);
        market = mock(OKXDemoGateway.class);
        runtime = mock(QuantServiceClient.class);
        when(history.prepareRobustnessHistory(any())).thenReturn(frozen());
        when(market.instrument(INST)).thenReturn(instrument());
        when(runtime.competition(any())).thenAnswer(invocation -> result(invocation.getArgument(0)));
        service = new QuantStrategyCompetitionService(repository, properties, history, market,
                runtime, mapper, jdbc, Clock.fixed(now, ZoneOffset.UTC));
        service.setTypeEnabled(operator, true);
    }

    @Test
    void submitPersistsTaskVersionDigestResultAndCanReopen() throws Exception {
        JsonNode submitted = service.submit(operator, "idem-1", body("double-ma"));

        assertEquals(QuantStrategyCompetitionService.TASK_TYPE, submitted.path("taskType").asText());
        assertEquals("SUCCEEDED", submitted.path("status").asText());
        assertEquals(64, submitted.path("inputDigest").asText().length());
        assertEquals(QuantStrategyCompetitionService.ALGORITHM_VERSION,
                submitted.path("algorithmVersion").asText());
        assertTrue(submitted.path("strategyVersion").asText().startsWith("competition-"));
        assertEquals(10000, submitted.path("startingBudget").asDouble());
        assertTrue(submitted.path("result").path("ordinaryReplayOnly").booleanValue());
        assertFalse(submitted.path("result").path("allEliminated").booleanValue());
        assertTrue(submitted.path("result").path("noQualifiedStrategy").booleanValue());
        String jobId = submitted.path("jobId").asText();
        assertFalse(jobId.isBlank());

        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtime).competition(payload.capture());
        assertEquals(jobId, payload.getValue().path("taskId").asText());
        assertFalse(payload.getValue().path("includeFunding").booleanValue());
        assertEquals("double-ma", payload.getValue().path("baselineId").asText());

        JsonNode reopened = service.detail(operator, jobId);
        assertEquals(jobId, reopened.path("jobId").asText());
        assertEquals("SUCCEEDED", reopened.path("status").asText());
        assertEquals(submitted.path("inputDigest").asText(), reopened.path("inputDigest").asText());
        assertEquals("double-ma", reopened.path("result").path("baselineId").asText());
        assertEquals(jobId, reopened.path("input").path("taskId").asText());
        assertEquals(3, reopened.path("events").size());
        assertEquals(1, service.list(operator, null, 20).path("jobs").size());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM quant_research_job WHERE id=?",
                Integer.class, jobId));
    }

    @Test
    void sameIdempotencyKeyReplaysAndDifferentBodyConflicts() throws Exception {
        JsonNode first = service.submit(operator, "idem-2", body("double-ma"));
        JsonNode replay = service.submit(operator, "idem-2", body("double-ma"));
        assertEquals(first.path("jobId").asText(), replay.path("jobId").asText());
        verify(runtime, times(1)).competition(any());

        ResponseStatusException conflict = assertThrows(ResponseStatusException.class,
                () -> service.submit(operator, "idem-2", body("ema-cross")));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
    }

    @Test
    void singleTypeToggleBlocksAndRestoresEntryWithoutTouchingOtherTypes() {
        service.setTypeEnabled(operator, false);
        ResponseStatusException disabled = assertThrows(ResponseStatusException.class,
                () -> service.submit(operator, "idem-3", body("double-ma")));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, disabled.getStatusCode());
        assertFalse(service.types().path("types").get(0).path("enabled").booleanValue());

        service.setTypeEnabled(operator, true);
        assertEquals("SUCCEEDED", service.submit(operator, "idem-3", body("double-ma")).path("status").asText());
        assertTrue(service.types().path("types").get(0).path("effectiveEnabled").booleanValue());
    }

    @Test
    void globalSwitchStillFailsClosedWhenTypeIsEnabled() {
        properties.setEnabled(false);
        ResponseStatusException disabled = assertThrows(ResponseStatusException.class,
                () -> service.submit(operator, "idem-4", body("double-ma")));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, disabled.getStatusCode());
        assertEquals("GLOBAL_DISABLED", service.types().path("types").get(0).path("reason").asText());
    }

    @Test
    void upstreamFailureIsPersistedWithReasonAndReopenable() {
        doThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务未完成策略竞争。"))
                .when(runtime).competition(any());
        JsonNode failed = service.submit(operator, "idem-5", body("double-ma"));
        assertEquals("FAILED", failed.path("status").asText());
        assertEquals("量化服务未完成策略竞争。", failed.path("error").asText());
        assertTrue(failed.path("result").isMissingNode() || failed.path("result").isNull());
        assertEquals("FAILED", service.detail(operator, failed.path("jobId").asText()).path("status").asText());
    }

    @Test
    void invalidBaselineIsRejectedBeforeAnyTaskIsStored() {
        ResponseStatusException invalid = assertThrows(ResponseStatusException.class,
                () -> service.submit(operator, "idem-6", body("absent")));
        assertEquals(HttpStatus.BAD_REQUEST, invalid.getStatusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM quant_research_job", Integer.class));
    }

    @Test
    void ownerIsolationHidesOtherOperatorsTasks() throws Exception {
        JsonNode submitted = service.submit(operator, "idem-7", body("double-ma"));
        ResponseStatusException hidden = assertThrows(ResponseStatusException.class,
                () -> service.detail(other, submitted.path("jobId").asText()));
        assertEquals(HttpStatus.NOT_FOUND, hidden.getStatusCode());
        assertEquals(0, service.list(other, null, 20).path("jobs").size());
    }

    @Test
    void taskSurvivesServiceRecreationAndReopensById() throws Exception {
        JsonNode submitted = service.submit(operator, "idem-restart", body("double-ma"));
        QuantStrategyCompetitionService restarted = new QuantStrategyCompetitionService(
                new QuantResearchJobRepository(jdbc), properties, history, market, runtime,
                mapper, jdbc, Clock.fixed(now.plusSeconds(1), ZoneOffset.UTC));
        JsonNode reopened = restarted.detail(operator, submitted.path("jobId").asText());
        assertEquals(submitted.path("jobId").asText(), reopened.path("jobId").asText());
        assertEquals(submitted.path("inputDigest").asText(), reopened.path("inputDigest").asText());
        assertEquals("SUCCEEDED", reopened.path("status").asText());
        assertTrue(reopened.path("result").path("ordinaryReplayOnly").booleanValue());
        assertNull(reopened.path("result").path("champion").textValue());
    }

    @Test
    void ordinaryReplayWithoutRegistrationNeverClaimsChampionOrCandidateRecord() {
        JsonNode submitted = service.submit(operator, "idem-ordinary", body("double-ma"));
        assertEquals("ORDINARY_REPLAY_COMPARISON",
                submitted.path("result").path("selection").path("window").asText());
        assertEquals("ABSENT", submitted.path("result").path("registrationStatus").asText());
        assertTrue(submitted.path("result").path("champion").isNull());
        assertTrue(submitted.path("result").path("candidateRecord").isNull());
        assertTrue(submitted.path("result").path("noQualifiedStrategy").booleanValue());
        assertTrue(submitted.path("result").path("budget").path("limited").booleanValue());
    }

    @Test
    void sameTemplateDifferentParametersKeepDistinctCandidateIdentity() {
        ObjectNode request = body("double-ma-fast");
        ArrayNode cases = (ArrayNode) request.withArray("cases");
        cases.removeAll();
        cases.addObject().put("candidateId", "double-ma-fast").put("templateId", "double-ma")
                .set("parameters", mapper.createObjectNode().put("fast_window", 8).put("slow_window", 21));
        cases.addObject().put("candidateId", "double-ma-slow").put("templateId", "double-ma")
                .set("parameters", mapper.createObjectNode().put("fast_window", 12).put("slow_window", 34));

        JsonNode submitted = service.submit(operator, "idem-same-template", request);

        assertEquals("SUCCEEDED", submitted.path("status").asText());
        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtime).competition(payload.capture());
        assertEquals(2, payload.getValue().path("cases").size());
        assertEquals("double-ma-fast",
                payload.getValue().path("cases").get(0).path("candidateId").asText());
        assertEquals("double-ma-slow",
                payload.getValue().path("cases").get(1).path("candidateId").asText());
    }

    @Test
    void registeredValidationBindsTrustedEvidenceVersionWindowAndDigests() throws Exception {
        new QuantOutOfSampleSchema(jdbc).initialize();
        String inputDigest = QuantResearchDigest.sha256("evidence-input");
        String resultDigest = QuantResearchDigest.sha256("evidence-result");
        ObjectNode plan = mapper.createObjectNode()
                .put("trainStartMs", Instant.parse("2025-12-01T00:00:00Z").toEpochMilli())
                .put("developmentEndMs", Instant.parse("2026-03-01T00:00:00Z").toEpochMilli())
                .put("holdoutStartMs", Instant.parse("2026-03-01T00:00:00Z").toEpochMilli())
                .put("holdoutEndMs", Instant.parse("2026-04-01T00:00:00Z").toEpochMilli());
        jdbc.update("""
                INSERT INTO quant_oos_task(
                    task_id,owner_account_id,created_by,idempotency_key,request_digest,plan_digest,
                    holdout_key,template_id,inst_id,bar,plan_json,status,enabled,created_at_ms,updated_at_ms
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, "oos-evidence-1", operator.accountId(), "operator", "oos-evidence-key",
                inputDigest, inputDigest, inputDigest, "double-ma", INST, "4H",
                mapper.writeValueAsString(plan), "COMPLETED", true, now.toEpochMilli(), now.toEpochMilli());
        jdbc.update("""
                INSERT INTO quant_oos_version(
                    task_id,version_number,version_key,status,candidate_digest,parameter_digest,
                    input_digest,parameters_json,result_json,result_digest,created_at_ms,updated_at_ms
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, "oos-evidence-1", 1, "oos-v1", "READY_FOR_HOLDOUT", inputDigest, inputDigest,
                inputDigest, "{}", "{\"net\":1}", resultDigest, now.toEpochMilli(), now.toEpochMilli());

        ObjectNode request = body("double-ma");
        ArrayNode cases = (ArrayNode) request.withArray("cases");
        ((ObjectNode) cases.get(0)).set("parameters",
                mapper.createObjectNode().put("fast_window", 10).put("slow_window", 20));
        ((ObjectNode) cases.get(0)).put("strategyVersion", "v-double");
        ((ObjectNode) cases.get(1)).set("parameters",
                mapper.createObjectNode().put("fast_window", 20).put("slow_window", 60));
        ((ObjectNode) cases.get(1)).put("strategyVersion", "oos-v1");
        ObjectNode registration = request.putObject("registration");
        registration.putObject("validationWindow")
                .put("from", "2026-01-01T00:00:00Z").put("to", "2026-03-01T00:00:00Z");
        registration.putObject("holdoutWindow")
                .put("from", "2026-03-01T00:00:00Z").put("to", "2026-04-01T00:00:00Z");
        ArrayNode registeredCases = registration.putArray("candidates");
        registeredCases.addObject().put("candidateId", "double-ma").put("templateId", "double-ma")
                .put("strategyVersion", "v-double")
                .set("parameters", mapper.createObjectNode().put("fast_window", 10).put("slow_window", 20));
        registeredCases.addObject().put("candidateId", "ema-cross").put("templateId", "ema-cross")
                .put("strategyVersion", "oos-v1")
                .set("parameters", mapper.createObjectNode().put("fast_window", 20).put("slow_window", 60));
        registration.putArray("evidence").addObject()
                .put("taskType", "OUT_OF_SAMPLE").put("taskId", "oos-evidence-1")
                .put("versionNumber", 1).put("candidateId", "ema-cross").put("strategyVersion", "oos-v1")
                .put("inputDigest", inputDigest).put("resultDigest", resultDigest).put("verified", true)
                .set("window", mapper.createObjectNode()
                        .put("from", "2026-01-01T00:00:00Z").put("to", "2026-03-01T00:00:00Z"));

        JsonNode submitted = service.submit(operator, "idem-registered", request);

        assertEquals("SUCCEEDED", submitted.path("status").asText());
        assertEquals("REGISTERED_VALIDATION",
                submitted.path("result").path("selection").path("window").asText());
        assertEquals("ema-cross", submitted.path("result").path("champion").asText());
        assertEquals("CANDIDATE_ONLY", submitted.path("result").path("candidateRecord").path("state").asText());
        assertFalse(submitted.path("result").path("candidateRecord").path("promotion").booleanValue());

        ObjectNode wrong = request.deepCopy();
        ((ObjectNode) wrong.path("registration").path("evidence").get(0))
                .put("resultDigest", "c".repeat(64));
        ResponseStatusException rejected = assertThrows(ResponseStatusException.class,
                () -> service.submit(operator, "idem-wrong-evidence", wrong));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, rejected.getStatusCode());
    }

    @Test
    void newSubmissionDoesNotFailPreviouslyQueuedJob() {
        QuantResearchJobRepository.NewJob prior = new QuantResearchJobRepository.NewJob(
                "prior-queued", QuantStrategyCompetitionService.TASK_TYPE,
                operator.username(), operator.accountId(), "prior-key",
                "a".repeat(64), "b".repeat(64), "c".repeat(64),
                "double-ma", "prior-version", QuantStrategyCompetitionService.ALGORITHM_VERSION,
                new java.math.BigDecimal("10000"), "{}", now.toEpochMilli());
        repository.insert(prior);

        JsonNode submitted = service.submit(operator, "idem-new-task", body("double-ma"));

        assertEquals("SUCCEEDED", submitted.path("status").asText());
        var old = repository.findById("prior-queued").orElseThrow();
        assertEquals("QUEUED", old.status());
        assertTrue(old.error() == null);
        assertTrue(repository.events("prior-queued", 0).stream()
                .noneMatch(event -> "failed".equals(event.type())));
    }

    @Test
    void restartRecoversQueuedFrozenInputUsingLeaseAndEventInterface() throws Exception {
        JsonNode submitted = service.submit(operator, "idem-capture", body("double-ma"));
        ArgumentCaptor<JsonNode> captured = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtime).competition(captured.capture());
        String frozen = mapper.writeValueAsString(captured.getValue());
        repository.insert(new QuantResearchJobRepository.NewJob(
                "restart-queued", QuantStrategyCompetitionService.TASK_TYPE,
                operator.username(), operator.accountId(), "restart-key",
                "a".repeat(64), "b".repeat(64), "c".repeat(64),
                "double-ma", "restart-version", QuantStrategyCompetitionService.ALGORITHM_VERSION,
                new java.math.BigDecimal("10000"), frozen, now.toEpochMilli()));
        QuantStrategyCompetitionService restarted = new QuantStrategyCompetitionService(
                new QuantResearchJobRepository(jdbc), properties, history, market, runtime,
                mapper, jdbc, Clock.fixed(now.plusSeconds(120), ZoneOffset.UTC));

        JsonNode recovered = restarted.resume(operator, "restart-queued");

        assertEquals("SUCCEEDED", recovered.path("status").asText());
        assertEquals(1, recovered.path("attempt").asInt());
        assertEquals(submitted.path("result").path("algorithmVersion").asText(),
                recovered.path("result").path("algorithmVersion").asText());
        assertTrue(recovered.path("events").findValues("type").stream()
                .anyMatch(type -> "running".equals(type.asText())));
        assertTrue(recovered.path("events").findValues("type").stream()
                .anyMatch(type -> "completed".equals(type.asText())));
    }

    @Test
    void concurrentSubmissionsWithSameKeyReplayOneTerminalTask() throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var submit = (java.util.concurrent.Callable<JsonNode>) () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return service.submit(operator, "idem-concurrent", body("double-ma"));
            };
            var first = pool.submit(submit);
            var second = pool.submit(submit);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            JsonNode left = first.get(20, TimeUnit.SECONDS);
            JsonNode right = second.get(20, TimeUnit.SECONDS);
            assertEquals(left.path("jobId").asText(), right.path("jobId").asText());
            assertEquals("SUCCEEDED", left.path("status").asText());
            assertEquals("SUCCEEDED", right.path("status").asText());
            verify(runtime, times(1)).competition(any());
            assertEquals("SUCCEEDED",
                    service.detail(operator, left.path("jobId").asText()).path("status").asText());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void referencesTo23Through26RegisteredResultsAreVerifiedAndBound() throws Exception {
        new QuantFactorTaskSchema(jdbc).initialize();
        new QuantOutOfSampleSchema(jdbc).initialize();
        insertCompletedResearchJob("BACKTEST", "bt-1", "{\"net\":1}");
        insertCompletedResearchJob("FUSION_EXPERIMENT", "fusion-1", "{\"net\":2}");
        String input = QuantResearchDigest.sha256("{\"input\":1}");
        jdbc.update("""
                INSERT INTO quant_factor_task(
                    id,owner_id,trigger_type,enabled,request_sha256,input_sha256,method_version,
                    search_version,code_revision,status,progress_completed,progress_total,event_seq,
                    attempt,max_attempts,cancel_requested,request_json,result_json,created_at_ms,updated_at_ms
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, "factor-1", operator.accountId(), "API", true, input, input, 1, 1, "factor-v1",
                "COMPLETED", 1, 1, 0, 1, 1, false, "{}", "{\"net\":3}", now.toEpochMilli(), now.toEpochMilli());
        String oosDigest = QuantResearchDigest.sha256("{\"net\":4}");
        jdbc.update("""
                INSERT INTO quant_oos_task(
                    task_id,owner_account_id,created_by,idempotency_key,request_digest,plan_digest,
                    holdout_key,template_id,inst_id,bar,plan_json,status,enabled,created_at_ms,updated_at_ms
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, "oos-1", operator.accountId(), "operator", "oos-key", input, input, input,
                "double-ma", INST, "4H", "{}", "COMPLETED", true, now.toEpochMilli(), now.toEpochMilli());
        jdbc.update("""
                INSERT INTO quant_oos_version(
                    task_id,version_number,status,candidate_digest,input_digest,result_json,
                    result_digest,execution_lock_digest,created_at_ms,updated_at_ms
                ) VALUES (?,?,?,?,?,?,?,?,?,?)
                """, "oos-1", 1, "READY_FOR_HOLDOUT", oosDigest, input, "{\"net\":4}", oosDigest,
                input, now.toEpochMilli(), now.toEpochMilli());
        jdbc.update("""
                INSERT INTO quant_oos_holdout_claim(
                    holdout_key,dataset,inst_id,bar,interval_ms,observation_type,window_start_ms,
                    window_end_ms,task_id,version_number,execution_lock_digest,claim_token,status,
                    input_digest,result_json,result_digest,claimed_at_ms,completed_at_ms
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, input, "local-test", INST, "4H", 14_400_000L, "bar_close", 0L, 1L,
                "oos-1", 1, input, "claim-token-1", "COMPLETED", input, "{\"net\":4}",
                oosDigest, now.toEpochMilli(), now.toEpochMilli());

        ObjectNode body = body("double-ma");
        body.putArray("references").addObject().put("taskType", "OUT_OF_SAMPLE").put("taskId", "oos-1");
        body.withArray("references").addObject().put("taskType", "FACTOR_MINING").put("taskId", "factor-1");
        body.withArray("references").addObject().put("taskType", "FUSION_EXPERIMENT").put("taskId", "fusion-1");
        body.withArray("references").addObject().put("taskType", "BACKTEST").put("taskId", "bt-1");
        JsonNode submitted = service.submit(operator, "idem-8", body);
        assertEquals("SUCCEEDED", submitted.path("status").asText());
        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtime, times(1)).competition(payload.capture());
        assertEquals(4, payload.getValue().path("references").size());
        assertTrue(payload.getValue().path("references").get(0).path("verified").booleanValue());
        assertEquals("BACKTEST", payload.getValue().path("references").get(0).path("taskType").asText());
        JsonNode oosReference = null;
        for (JsonNode item : payload.getValue().path("references")) {
            if ("OUT_OF_SAMPLE".equals(item.path("taskType").asText())) oosReference = item;
        }
        assertNotNull(oosReference);
        assertEquals("oos-walk-forward-2", oosReference.path("algorithmVersion").asText());
        assertEquals(input, oosReference.path("inputDigest").asText());
        assertEquals(oosDigest, oosReference.path("resultDigest").asText());

        ObjectNode missing = body("double-ma");
        missing.putArray("references").addObject().put("taskType", "BACKTEST").put("taskId", "absent");
        ResponseStatusException unavailable = assertThrows(ResponseStatusException.class,
                () -> service.submit(operator, "idem-9", missing));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, unavailable.getStatusCode());
        assertNotNull(unavailable.getReason());
    }

    private ObjectNode body(String baselineId) {
        ObjectNode body = mapper.createObjectNode();
        body.put("instId", INST).put("bar", "4H").put("bars", 600).put("capital", 10000)
                .put("rate", 0.0005).put("slippageBps", 2).put("unitVolume", 1)
                .put("includeFunding", false).put("baselineId", baselineId);
        ObjectNode first = body.putArray("cases").addObject();
        first.put("templateId", "double-ma");
        first.putObject("parameters");
        ObjectNode second = body.withArray("cases").addObject();
        second.put("templateId", "ema-cross");
        second.putObject("parameters");
        return body;
    }

    private ObjectNode frozen() {
        return mapper.createObjectNode().put("instId", INST).put("bar", "4H")
                .put("capital", 10000).put("rate", 0.0005).put("slippage", 0.0002)
                .put("dataSource", "local-test");
    }

    private JsonNode instrument() {
        return mapper.createObjectNode().put("instId", INST).put("ctType", "linear")
                .put("settleCcy", "USDT").put("ctValCcy", "BTC").put("state", "live")
                .put("ctVal", 0.01).put("lotSz", 0.01).put("minSz", 0.01).put("tickSz", 0.01);
    }

    private JsonNode result(JsonNode payload) {
        boolean registered = payload.path("registration").isObject();
        ObjectNode result = mapper.createObjectNode();
        result.put("taskType", QuantStrategyCompetitionService.TASK_TYPE)
                .put("executionMode", "research").put("inputDigest", "a".repeat(64))
                .put("algorithmVersion", QuantStrategyCompetitionService.ALGORITHM_VERSION)
                .put("strategyStarted", false).put("ordersSubmitted", 0)
                .put("paperFillsConfirmedByExchange", false)
                .put("baselineId", payload.path("baselineId").asText())
                .put("allEliminated", false).put("noQualifiedStrategy", !registered)
                .put("ordinaryReplayOnly", !registered)
                .put("registrationStatus", registered ? "VERIFIED" : "ABSENT")
                .put("taskId", payload.path("taskId").asText());
        result.putObject("capital").put("merged", false);
        result.putObject("selection").put("holdoutUsedForComparison", false)
                .put("independentValidationChampion", registered)
                .put("window", registered ? "REGISTERED_VALIDATION" : "ORDINARY_REPLAY_COMPARISON");
        result.putObject("budget").put("limited", true).put("deployedCapitalUsdt", 0)
                .put("ordersSubmitted", 0);
        var candidates = result.putArray("candidates");
        String champion = null;
        for (JsonNode item : payload.path("cases")) {
            String id = item.path("candidateId").asText();
            boolean baseline = id.equals(payload.path("baselineId").asText());
            String status = baseline ? "BENCHMARK" : registered ? "QUALIFIED" : "REPLAY_RANKED";
            ObjectNode candidate = candidates.addObject().put("candidateId", id)
                    .put("templateId", item.path("templateId").asText())
                    .put("candidateVersion", item.path("strategyVersion").asText())
                    .put("strategyVersion", item.path("strategyVersion").asText())
                    .put("registered", true).put("status", status);
            candidate.set("parameters", item.path("parameters").deepCopy());
            if (!baseline && registered && champion == null) champion = id;
        }
        if (champion == null) {
            result.putNull("champion").putNull("candidateRecord");
        } else {
            result.put("champion", champion);
            result.putObject("candidateRecord").put("state", "CANDIDATE_ONLY")
                    .put("candidateId", champion).put("promotion", false)
                    .put("executionStarted", false);
        }
        if (registered) result.set("registration", payload.path("registration").deepCopy());
        else result.putNull("registration");
        return result;
    }

    private void insertCompletedResearchJob(String type, String id, String resultJson) {
        String digest = QuantResearchDigest.sha256(resultJson);
        QuantResearchJobRepository.NewJob job = new QuantResearchJobRepository.NewJob(
                id, type, operator.username(), operator.accountId(), "ref-" + id,
                digest, digest, digest, "double-ma", "strategy-v1", "algorithm-v1",
                new java.math.BigDecimal("10000"), "{}", now.toEpochMilli());
        repository.insert(job);
        assertEquals(id, repository.claimNext(type, "reference-worker", now.toEpochMilli(),
                30_000, 1).id());
        assertTrue(repository.complete(id, "reference-worker", resultJson, now.toEpochMilli() + 1));
    }
}
