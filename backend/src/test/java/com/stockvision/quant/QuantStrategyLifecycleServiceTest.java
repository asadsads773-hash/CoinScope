package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class QuantStrategyLifecycleServiceTest {
    @Test
    void validTransitionsAreAuditedAndNeverCreateTradingState() {
        Fixture fixture = new Fixture();
        JsonNode created = fixture.create("create-qualified-001", "qualified-v1");
        String versionId = created.at("/version/versionId").asText();
        assertEquals("RESEARCH", created.at("/lifecycle/state").asText());
        assertEquals(0, created.at("/lifecycle/revision").asLong());
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM quant_live_session"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM quant_live_order"));

        JsonNode candidate = fixture.transition(versionId, 0, "CANDIDATE",
                "confirm-candidate-001", "研究检查全部通过，提交候选。");
        assertEquals("CANDIDATE", candidate.at("/lifecycle/state").asText());
        assertEquals(1, candidate.at("/lifecycle/revision").asLong());
        assertEquals("operator", candidate.at("/event/actor").asText());
        assertEquals("task-28-001", candidate.at("/event/evidenceTaskId").asText());
        assertFalse(candidate.at("/executionRequested").asBoolean(true));
        assertFalse(candidate.at("/accountMutation").asBoolean(true));
        assertFalse(candidate.at("/liveTradingEnabled").asBoolean(true));

        JsonNode observing = fixture.transition(versionId, 1, "OBSERVING",
                "confirm-observing-001", "候选准入与模拟观察风险检查通过。");
        assertEquals("OBSERVING", observing.at("/lifecycle/state").asText());
        assertTrue(observing.at("/lifecycle/newRiskAllowed").asBoolean());

        JsonNode paused = fixture.transition(versionId, 2, "PAUSED",
                "confirm-paused-001", "人工暂停，保留减仓和平仓通道。");
        assertEquals("PAUSED", paused.at("/lifecycle/state").asText());
        assertFalse(paused.at("/lifecycle/newRiskAllowed").asBoolean(true));
        assertEquals("OBSERVING", paused.at("/lifecycle/pausedFromState").asText());

        JsonNode resumed = fixture.transition(versionId, 3, "OBSERVING",
                "confirm-resume-001", "复核后恢复模拟观察，不改变冻结版本。");
        assertEquals("OBSERVING", resumed.at("/lifecycle/state").asText());

        JsonNode review = fixture.transition(versionId, 4, "PENDING_MANUAL_REVIEW",
                "confirm-review-001", "观察样本与对账门槛满足，提交人工评审。");
        assertEquals("PENDING_MANUAL_REVIEW", review.at("/lifecycle/state").asText());

        JsonNode retired = fixture.transition(versionId, 5, "RETIRED",
                "confirm-retired-001", "人工评审结论为淘汰。");
        assertEquals("RETIRED", retired.at("/lifecycle/state").asText());
        assertEquals(0, retired.at("/lifecycle/allowedTargets").size());

        JsonNode detail = fixture.service.detail(versionId);
        assertEquals(7, detail.path("events").size());
        assertEquals("RETIRED", detail.at("/lifecycle/state").asText());
        assertEquals(6, detail.at("/lifecycle/revision").asLong());
        assertEquals(1, detail.path("manualReviews").size());
        assertEquals("operator", detail.at("/manualReviews/0/reviewer").asText());
        assertEquals(versionId, detail.at("/manualReviews/0/confirmedVersionId").asText());
        assertEquals(0, detail.path("riskBoundaries").size());
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM quant_live_session"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM quant_live_order"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM quant_live_control"));
    }

    @Test
    void unqualifiedVersionsCannotSkipResearchOrSimulationAdmission() {
        Fixture fixture = new Fixture();
        JsonNode unqualified = fixture.create("create-unqualified-001", "unqualified-v1");
        String versionId = unqualified.at("/version/versionId").asText();
        ResponseStatusException research = assertThrows(ResponseStatusException.class,
                () -> fixture.previewWithEvidence(versionId, 0, "CANDIDATE", "research-fail-001",
                        List.of()));
        assertEquals(HttpStatus.CONFLICT, research.getStatusCode());
        assertTrue(research.getReason().contains("researchPassed"));
        assertEquals("RESEARCH", fixture.service.detail(versionId).at("/lifecycle/state").asText());

        fixture.transition(versionId, 0, "CANDIDATE", "confirm-research-001",
                "研究检查通过，进入候选。");
        ResponseStatusException observing = assertThrows(ResponseStatusException.class,
                () -> fixture.previewWithEvidence(versionId, 1, "OBSERVING", "observe-fail-001",
                        List.of("RESEARCH")));
        assertEquals(HttpStatus.CONFLICT, observing.getStatusCode());
        assertTrue(observing.getReason().contains("candidateReviewPassed"));
        assertTrue(observing.getReason().contains("demoRiskApproved"));
        JsonNode detail = fixture.service.detail(versionId);
        assertEquals("CANDIDATE", detail.at("/lifecycle/state").asText());
        assertEquals(1, detail.at("/lifecycle/revision").asLong());
        assertEquals(2, detail.path("events").size());
    }

    @Test
    void skippedExpiredDuplicateAndFrozenVersionRequestsFailClosed() {
        Fixture fixture = new Fixture();
        JsonNode created = fixture.create("create-guard-001", "guarded-v1");
        String versionId = created.at("/version/versionId").asText();

        ResponseStatusException skipped = assertThrows(ResponseStatusException.class,
                () -> fixture.preview(versionId, 0, "OBSERVING", "skip-001"));
        assertEquals(HttpStatus.CONFLICT, skipped.getStatusCode());
        assertTrue(skipped.getReason().contains("不允许从 RESEARCH"));

        String previewId = fixture.preview(versionId, 0, "CANDIDATE", "preview-expiry-001");
        fixture.clock.advanceSeconds(301);
        ResponseStatusException expired = assertThrows(ResponseStatusException.class,
                () -> fixture.confirm(versionId, previewId, 0, "CANDIDATE",
                        "confirm-expired-001", "确认已过期预览。"));
        assertEquals(HttpStatus.GONE, expired.getStatusCode());
        assertEquals("RESEARCH", fixture.service.detail(versionId).at("/lifecycle/state").asText());

        ResponseStatusException frozen = assertThrows(ResponseStatusException.class,
                () -> fixture.service.rejectVersionMutation(versionId));
        assertEquals(HttpStatus.CONFLICT, frozen.getStatusCode());
        assertEquals(created.at("/version/contentDigest").asText(),
                fixture.service.detail(versionId).at("/version/contentDigest").asText());
    }

    @Test
    void duplicateSubmissionAndConcurrentApprovalsApplyExactlyOnce() throws Exception {
        Fixture fixture = new Fixture();
        JsonNode created = fixture.create("create-concurrent-001", "concurrent-v1");
        String versionId = created.at("/version/versionId").asText();
        String previewId = fixture.preview(versionId, 0, "CANDIDATE", "preview-concurrent-001");

        JsonNode first = fixture.confirm(versionId, previewId, 0, "CANDIDATE",
                "confirm-concurrent-001", "第一次确认候选。");
        JsonNode duplicate = fixture.confirm(versionId, previewId, 0, "CANDIDATE",
                "confirm-concurrent-001", "第一次确认候选。");
        assertTrue(duplicate.path("duplicate").asBoolean());
        assertEquals(first.at("/event/eventId").asText(), duplicate.at("/event/eventId").asText());
        assertEquals(2, fixture.service.detail(versionId).path("events").size());

        JsonNode second = fixture.create("create-concurrent-002", "concurrent-v2");
        String secondId = second.at("/version/versionId").asText();
        String previewA = fixture.preview(secondId, 0, "CANDIDATE", "preview-race-a");
        String previewB = fixture.preview(secondId, 0, "CANDIDATE", "preview-race-b");
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<String> a = () -> {
                start.await(5, TimeUnit.SECONDS);
                try {
                    fixture.confirm(secondId, previewA, 0, "CANDIDATE",
                            "confirm-race-a", "并发审批 A。");
                    return "OK";
                } catch (ResponseStatusException exception) {
                    return exception.getStatusCode().toString();
                }
            };
            Callable<String> b = () -> {
                start.await(5, TimeUnit.SECONDS);
                try {
                    fixture.confirm(secondId, previewB, 0, "CANDIDATE",
                            "confirm-race-b", "并发审批 B。");
                    return "OK";
                } catch (ResponseStatusException exception) {
                    return exception.getStatusCode().toString();
                }
            };
            var futureA = pool.submit(a);
            var futureB = pool.submit(b);
            start.countDown();
            List<String> results = List.of(futureA.get(10, TimeUnit.SECONDS),
                    futureB.get(10, TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter("OK"::equals).count(), results.toString());
            assertEquals(1, results.stream().filter(value -> value.contains("409")).count(),
                    results.toString());
        } finally {
            pool.shutdownNow();
        }
        JsonNode detail = fixture.service.detail(secondId);
        assertEquals("CANDIDATE", detail.at("/lifecycle/state").asText());
        assertEquals(1, detail.at("/lifecycle/revision").asLong());
        assertEquals(2, detail.path("events").size());
    }

    @Test
    void oldVersionsAndPreviewsSurviveServiceRestart() {
        Fixture fixture = new Fixture();
        JsonNode v1 = fixture.create("create-history-v1", "history-key");
        JsonNode v2 = fixture.create("create-history-v2", "history-key");
        String firstId = v1.at("/version/versionId").asText();
        String secondId = v2.at("/version/versionId").asText();
        assertEquals(1, v1.at("/version/versionNo").asInt());
        assertEquals(2, v2.at("/version/versionNo").asInt());
        fixture.transition(firstId, 0, "CANDIDATE", "confirm-history-v1",
                "旧版本进入候选。");
        String preview = fixture.preview(secondId, 0, "CANDIDATE", "preview-after-restart");

        Fixture restarted = fixture.restart();
        restarted.previewReasons.putAll(fixture.previewReasons);
        restarted.previewEvidence.putAll(fixture.previewEvidence);
        restarted.previewManualReview.putAll(fixture.previewManualReview);
        JsonNode old = restarted.service.detail(firstId);
        JsonNode next = restarted.service.detail(secondId);
        assertEquals("CANDIDATE", old.at("/lifecycle/state").asText());
        assertEquals(1, old.at("/lifecycle/revision").asLong());
        assertEquals(2, old.path("events").size());
        assertEquals("RESEARCH", next.at("/lifecycle/state").asText());
        restarted.confirm(secondId, preview, 0, "CANDIDATE", "confirm-after-restart",
                "重启后确认未过期预览。");
        assertEquals(1, restarted.service.detail(firstId).path("events").size() - 1);
        assertEquals("CANDIDATE", restarted.service.detail(secondId).at("/lifecycle/state").asText());
    }

    @Test
    void researchBudgetRenewalNeverPromotesOrChangesLifecycleRevision() {
        Fixture fixture = new Fixture();
        String end = fixture.clock.instant().plusSeconds(10 * 86_400L).toString();
        JsonNode created = fixture.createWithBudget("create-budget-001", "budget-v1", end);
        String versionId = created.at("/version/versionId").asText();
        String newEnd = fixture.clock.instant().plusSeconds(40 * 86_400L).toString();
        ObjectNode renewal = fixture.mapper.createObjectNode()
                .put("requestId", "renew-budget-001")
                .put("expectedRevision", 0)
                .put("newPeriodEndsAt", newEnd)
                .put("reason", "研究预算到期，仅续期继续研究。")
                .put("evidenceTaskId", "task-28-budget");
        JsonNode response = fixture.service.renewBudget(versionId, renewal, "operator");
        assertFalse(response.path("stateChanged").asBoolean(true));
        assertFalse(response.path("promotion").asBoolean(true));
        assertEquals("RESEARCH", response.at("/lifecycleAfter/state").asText());
        assertEquals(0, response.at("/lifecycleAfter/revision").asLong());
        assertEquals(1, response.at("/lifecycleAfter/budgetRenewalCount").asInt());

        JsonNode detail = fixture.service.detail(versionId);
        assertEquals("RESEARCH", detail.at("/lifecycle/state").asText());
        assertEquals(0, detail.at("/lifecycle/revision").asLong());
        assertEquals(1, detail.path("budgetRenewals").size());
        assertEquals("RESEARCH_BUDGET_RENEWED",
                detail.path("events").get(1).path("eventType").asText());
        assertThrows(ResponseStatusException.class,
                () -> fixture.previewWithEvidence(versionId, 0, "CANDIDATE",
                        "budget-is-not-promotion",
                        List.of()));

        JsonNode duplicate = fixture.service.renewBudget(versionId, renewal, "operator");
        assertTrue(duplicate.path("duplicate").asBoolean());
        assertEquals(0, duplicate.at("/lifecycleAfter/revision").asLong());
        assertEquals(1, fixture.service.detail(versionId).path("budgetRenewals").size());
    }

    @Test
    void releaseMigrationIsIdempotentAndPreservesLifecycleRows() throws Exception {
        Fixture fixture = new Fixture(false);
        List<String> migrations = List.of(
                "db/migration/V12_28__quant_strategy_lifecycle.sql",
                "db/migration/V12_28B__strategy_lifecycle_evidence.sql");
        for (String path : migrations) {
            String ddl = new ClassPathResource(path)
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            for (String statement : ddl.split(";")) {
                if (!statement.isBlank()) fixture.jdbc.execute(statement);
            }
        }
        new QuantStrategyLifecycleSchema(fixture.jdbc).initialize();
        JsonNode created = fixture.create("create-migration-001", "migration-v1");
        String versionId = created.at("/version/versionId").asText();
        for (String path : migrations) {
            String ddl = new ClassPathResource(path)
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            for (String statement : ddl.split(";")) {
                if (!statement.isBlank()) fixture.jdbc.execute(statement);
            }
        }
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM quant_strategy_version"));
        assertEquals("RESEARCH", fixture.service.detail(versionId)
                .at("/lifecycle/state").asText());
    }

    @Test
    void serverEvidenceRejectsFrontendBooleansAndMissing29Acceptance() {
        Fixture fixture = new Fixture();
        String versionId = fixture.create("create-evidence-guard-001", "evidence-guard")
                .at("/version/versionId").asText();
        ObjectNode forged = fixture.mapper.createObjectNode();
        forged
                .put("expectedRevision", 0).put("targetState", "CANDIDATE")
                .put("reason", "尝试伪造机器判定。").put("evidenceTaskId", "fake");
        forged.set("evidence", fixture.mapper.createObjectNode()
                .put("researchPassed", true).put("liveTradingApproved", false));
        ResponseStatusException booleanRejected = assertThrows(ResponseStatusException.class,
                () -> fixture.service.previewTransition(versionId, forged, "operator"));
        assertEquals(HttpStatus.BAD_REQUEST, booleanRejected.getStatusCode());

        ObjectNode binding = fixture.mapper.createObjectNode()
                .put("kind", "OBSERVATION_MINIMUM").put("sourceType", "FORWARD_OBSERVATION")
                .put("sourceId", "missing-observation")
                .put("accountId", "paper-account").put("sessionId", UUID.randomUUID().toString());
        ResponseStatusException missing29 = assertThrows(ResponseStatusException.class,
                () -> fixture.service.bindEvidence(versionId, binding, "operator"));
        assertEquals(HttpStatus.CONFLICT, missing29.getStatusCode());
        assertTrue(missing29.getReason().contains("第 29 项"));
    }

    @Test
    void evidenceExpiryWrongVersionAndDifferentOperatorFailClosed() throws Exception {
        Fixture fixture = new Fixture();
        String first = fixture.create("create-evidence-owner-001", "evidence-owner")
                .at("/version/versionId").asText();
        String second = fixture.create("create-evidence-other-001", "evidence-other")
                .at("/version/versionId").asText();
        List<ObjectNode> firstEvidence = new ArrayList<>();
        for (JsonNode item : fixture.seedEvidence(first, List.of("RESEARCH"))) {
            firstEvidence.add((ObjectNode) item);
        }

        ObjectNode wrongVersion = fixture.mapper.createObjectNode()
                .put("expectedRevision", 0).put("targetState", "CANDIDATE")
                .put("reason", "尝试绑定其他版本证据。").put("evidenceTaskId", "wrong-version");
        ArrayNode wrongIds = wrongVersion.putArray("evidenceIds");
        firstEvidence.forEach(item -> wrongIds.add(item.deepCopy()));
        ResponseStatusException mismatch = assertThrows(ResponseStatusException.class,
                () -> fixture.service.previewTransition(second, wrongVersion, "operator"));
        assertEquals(HttpStatus.CONFLICT, mismatch.getStatusCode());
        assertTrue(mismatch.getReason().contains("不属于"));

        String previewId = fixture.preview(first, 0, "CANDIDATE", "evidence-expiry");
        fixture.jdbc.update("""
                UPDATE quant_strategy_admission_evidence SET expires_at_ms=?
                WHERE version_id=? AND kind='RESEARCH'
                """, fixture.clock.millis() + 60_000L, first);
        fixture.clock.advanceSeconds(120);
        ResponseStatusException expired = assertThrows(ResponseStatusException.class,
                () -> fixture.confirm(first, previewId, 0, "CANDIDATE", "confirm-evidence-expired",
                        "证据在预览后过期，确认应阻断。"));
        assertEquals(HttpStatus.CONFLICT, expired.getStatusCode());
        assertTrue(expired.getReason().contains("过期"));
        assertEquals("RESEARCH", fixture.service.detail(first).at("/lifecycle/state").asText());

        Fixture operatorFixture = new Fixture();
        String operatorVersion = operatorFixture.create("create-operator-preview-001",
                "operator-preview").at("/version/versionId").asText();
        String operatorPreview = operatorFixture.preview(operatorVersion, 0, "CANDIDATE",
                "operator-preview");
        ObjectNode body = operatorFixture.mapper.createObjectNode()
                .put("requestId", "confirm-by-other-operator").put("previewId", operatorPreview)
                .put("expectedRevision", 0).put("targetState", "CANDIDATE")
                .put("reason", "预览生命周状态变更：operator-preview。")
                .put("evidenceTaskId", "task-28-001");
        ArrayNode ids = body.putArray("evidenceIds");
        operatorFixture.previewEvidence.get(operatorPreview).forEach(ids::add);
        ResponseStatusException otherOperator = assertThrows(ResponseStatusException.class,
                () -> operatorFixture.service.confirmTransition(operatorVersion, body, "other-operator"));
        assertEquals(HttpStatus.CONFLICT, otherOperator.getStatusCode());
        assertTrue(otherOperator.getReason().contains("同一操作员"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void formalResearchJobEvidenceIsServerResolvedAndManualReviewIsSeparate() throws Exception {
        Fixture fixture = new Fixture();
        String versionId = fixture.create("create-formal-evidence-001", "formal-evidence")
                .at("/version/versionId").asText();
        new QuantResearchJobSchema(fixture.jdbc).initialize();
        long now = fixture.clock.millis();
        ObjectNode result = fixture.mapper.createObjectNode()
                .put("instId", "BTC-USDT-SWAP").put("bar", "4H")
                .put("passed", true).put("verdict", "PASSED")
                .put("researchPassed", true).put("outsideSamplePassed", true)
                .put("costStressPassed", true).put("riskPolicyPassed", true);
        String jobId = UUID.randomUUID().toString();
        fixture.jdbc.update("""
                INSERT INTO quant_research_job
                (id,task_type,owner_username,owner_account_id,idempotency_key,submission_digest,
                 request_digest,input_digest,strategy_template_id,strategy_version,algorithm_version,
                 starting_budget_usdt,input_json,result_json,status,progress,message,error,
                 cancel_requested,attempt,lease_owner,lease_expires_at_ms,created_at_ms,
                 started_at_ms,finished_at_ms,updated_at_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, jobId, "BACKTEST", "operator", "acct-formal", "idem-formal",
                "a".repeat(64), "b".repeat(64), "c".repeat(64), "double-ma", "1.0.0",
                "test-algorithm", new java.math.BigDecimal("1000"), "{}", result.toString(),
                "SUCCEEDED", 100, "done", null, false, 1, null, null, now, now, now, now);
        QuantResearchJobRepository jobs = new QuantResearchJobRepository(fixture.jdbc);
        ObjectProvider<QuantResearchJobRepository> provider = org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(jobs);
        QuantStrategyLifecycleService evidenceService = new QuantStrategyLifecycleService(
                fixture.repository, fixture.mapper, fixture.properties,
                new DataSourceTransactionManager(fixture.jdbc.getDataSource()), fixture.clock,
                null, provider, null);
        ObjectNode binding = fixture.mapper.createObjectNode()
                .put("kind", "RESEARCH").put("sourceType", "RESEARCH_JOB")
                .put("sourceId", jobId).put("accountId", "acct-formal");
        JsonNode bound = evidenceService.bindEvidence(versionId, binding, "operator");
        String evidenceId = bound.at("/evidence/evidenceId").asText();
        assertEquals("PASSED", bound.at("/evidence/verdict").asText());
        assertEquals("RESEARCH_JOB", bound.at("/evidence/sourceType").asText());
        assertTrue(bound.at("/evidence/expiresAt").asText().compareTo(
                fixture.clock.instant().toString()) > 0);
        assertTrue(bound.at("/evidence/evidenceDigest").asText().matches("[0-9a-f]{64}"));
        java.util.Map<String, String> formalEvidence = new java.util.LinkedHashMap<>();
        formalEvidence.put("RESEARCH", evidenceId);
        for (String kind : List.of("OUT_OF_SAMPLE", "COST_STRESS", "RISK_POLICY")) {
            ObjectNode extra = fixture.mapper.createObjectNode()
                    .put("kind", kind).put("sourceType", "RESEARCH_JOB")
                    .put("sourceId", jobId).put("accountId", "acct-formal");
            formalEvidence.put(kind, evidenceService.bindEvidence(versionId, extra, "operator")
                    .at("/evidence/evidenceId").asText());
        }

        ObjectNode body = fixture.mapper.createObjectNode()
                .put("expectedRevision", 0).put("targetState", "CANDIDATE")
                .put("reason", "绑定服务端正式研究证据。").put("evidenceTaskId", "formal-job");
        ArrayNode formalIds = body.putArray("evidenceIds");
        formalEvidence.forEach((kind, id) -> formalIds.addObject()
                .put("kind", kind).put("evidenceId", id));
        String preview = evidenceService.previewTransition(versionId, body, "operator")
                .path("previewId").asText();
        assertTrue(preview.length() == 36);

        Fixture reviewFixture = new Fixture();
        String reviewVersion = reviewFixture.create("create-review-separation-001",
                "review-separation").at("/version/versionId").asText();
        reviewFixture.transition(reviewVersion, 0, "CANDIDATE", "review-candidate", "进入候选。");
        reviewFixture.transition(reviewVersion, 1, "OBSERVING", "review-observing", "进入观察。");
        reviewFixture.transition(reviewVersion, 2, "PENDING_MANUAL_REVIEW", "review-pending",
                "提交人工评审。");
        ObjectNode noReview = reviewFixture.mapper.createObjectNode()
                .put("expectedRevision", 3).put("targetState", "RETIRED")
                .put("reason", "缺少人工审核主体和结论。").put("evidenceTaskId", "manual-missing");
        ArrayNode reviewIds = noReview.putArray("evidenceIds");
        for (QuantStrategyLifecycleRepository.EvidenceRow row
                : reviewFixture.repository.evidenceForVersion(reviewVersion)) {
            reviewIds.addObject().put("kind", row.kind()).put("evidenceId", row.evidenceId());
        }
        ResponseStatusException missingReview = assertThrows(ResponseStatusException.class,
                () -> reviewFixture.service.previewTransition(reviewVersion, noReview, "operator"));
        assertEquals(HttpStatus.CONFLICT, missingReview.getStatusCode());
        assertTrue(missingReview.getReason().contains("人工审核"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void forwardObservationEvidenceBinds29ResultTo28BindingAndExpiresWithSamplingGap() {
        Fixture fixture = new Fixture();
        String versionId = fixture.create("create-forward-evidence-001", "forward-evidence")
                .at("/version/versionId").asText();
        fixture.transition(versionId, 0, "CANDIDATE", "forward-candidate", "研究通过进入候选。");
        fixture.transition(versionId, 1, "OBSERVING", "forward-observing", "进入模拟观察。");
        String account = "1a027754-7359-4d35-8dd4-c33579c6e501";
        String sessionId = UUID.randomUUID().toString();
        QuantLiveRepository live = new QuantLiveRepository(fixture.jdbc, fixture.mapper,
                new QuantLiveSchema(fixture.jdbc));
        ObjectNode parameters = fixture.mapper.createObjectNode()
                .put("fast_window", 10).put("slow_window", 20);
        live.insert(new QuantLiveModels.Session(sessionId, account, "double-ma", "BTC 4H 双均线",
                "BTC-USDT-SWAP", "4H", parameters, java.math.BigDecimal.ONE,
                new java.math.BigDecimal("0.1"), "RUNNING", "STOPPED",
                fixture.clock.instant(), fixture.clock.instant(), null, null, "running",
                fixture.mapper.createObjectNode()));
        fixture.service.bindSession(versionId, OkxTradingEnvironment.DEMO, account, sessionId,
                "operator");

        String parameterDigest;
        try {
            parameterDigest = QuantIncomeAttribution.parametersDigest(
                    fixture.mapper.readTree(fixture.repository.version(versionId).orElseThrow()
                            .parametersJson()), fixture.mapper);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
        ObjectNode report = fixture.mapper.createObjectNode()
                .put("enabled", true).put("environment", "DEMO").put("scope", "FORWARD_OBSERVATION")
                .put("observationId", "obs-forward-28b").put("accountId", "okx-uid")
                .put("status", "PASSED").put("passed", true)
                .put("durationSatisfied", true).put("sampleSatisfied", true)
                .put("requiresNewObservation", false)
                .put("lastSampledAt", "2026-12-18T12:00:00Z");
        report.putArray("integrityFailures");
        report.putArray("passFailures");
        report.putObject("strategy").put("sessionId", sessionId)
                .put("templateId", "double-ma").put("instId", "BTC-USDT-SWAP")
                .put("bar", "4H").put("parametersDigest", parameterDigest);
        report.putObject("criteria").put("criteriaDigest", "c".repeat(64))
                .put("maxEvidenceGapSeconds", 60);
        report.putObject("metrics").put("closedTradeCount", 20);
        QuantStrategyForwardEvidenceSource forward = org.mockito.Mockito.mock(
                QuantStrategyForwardEvidenceSource.class);
        org.mockito.Mockito.when(forward.report("obs-forward-28b")).thenReturn(report);
        ObjectProvider<QuantStrategyForwardEvidenceSource> provider =
                org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(forward);
        QuantStrategyLifecycleService evidenceService = new QuantStrategyLifecycleService(
                fixture.repository, fixture.mapper, fixture.properties,
                new DataSourceTransactionManager(fixture.jdbc.getDataSource()), fixture.clock,
                provider, null, null);
        ObjectNode binding = fixture.mapper.createObjectNode()
                .put("kind", "OBSERVATION_MINIMUM").put("sourceType", "FORWARD_OBSERVATION")
                .put("sourceId", "obs-forward-28b").put("accountId", account)
                .put("sessionId", sessionId);
        JsonNode bound = evidenceService.bindEvidence(versionId, binding, "operator");
        assertEquals("PASSED", bound.at("/evidence/verdict").asText());
        assertEquals("FORWARD_OBSERVATION", bound.at("/evidence/sourceType").asText());
        assertTrue(bound.at("/evidence/expiresAt").asText()
                .startsWith("2026-12-18T12:01"));

        report.put("status", "FAILED").put("passed", false);
        report.putArray("integrityFailures").add("SAMPLE_EVIDENCE_DIGEST_MISMATCH");
        ObjectNode failed = fixture.mapper.createObjectNode()
                .put("kind", "RECONCILIATION").put("sourceType", "FORWARD_OBSERVATION")
                .put("sourceId", "obs-forward-28b-failed").put("accountId", account)
                .put("sessionId", sessionId);
        org.mockito.Mockito.when(forward.report("obs-forward-28b-failed")).thenReturn(report);
        ResponseStatusException rejected = assertThrows(ResponseStatusException.class,
                () -> evidenceService.bindEvidence(versionId, failed, "operator"));
        assertEquals(HttpStatus.CONFLICT, rejected.getStatusCode());
    }

    private static final class Fixture {
        private final ObjectMapper mapper = new ObjectMapper();
        private final Map<String, String> previewReasons = new HashMap<>();
        private final Map<String, List<ObjectNode>> previewEvidence = new HashMap<>();
        private final Map<String, ObjectNode> previewManualReview = new HashMap<>();
        private final MutableClock clock = new MutableClock(
                Instant.parse("2026-12-18T12:00:00Z"));
        private final String database;
        private final JdbcTemplate jdbc;
        private final QuantStrategyLifecycleRepository repository;
        private final QuantStrategyLifecycleProperties properties =
                new QuantStrategyLifecycleProperties();
        private final QuantStrategyLifecycleService service;

        private Fixture() {
            this("jdbc:h2:mem:lifecycle-" + UUID.randomUUID()
                    + ";MODE=MySQL;DB_CLOSE_DELAY=-1", true);
        }

        private Fixture(boolean initialize) {
            this("jdbc:h2:mem:lifecycle-" + UUID.randomUUID()
                    + ";MODE=MySQL;DB_CLOSE_DELAY=-1", initialize);
        }

        private Fixture(String database, boolean initialize) {
            this.database = database;
            jdbc = new JdbcTemplate(new DriverManagerDataSource(database, "sa", ""));
            if (initialize) {
                new QuantLiveSchema(jdbc).initialize();
                new QuantStrategyLifecycleSchema(jdbc).initialize();
            }
            repository = new QuantStrategyLifecycleRepository(jdbc);
            service = new QuantStrategyLifecycleService(repository, mapper, properties,
                    new DataSourceTransactionManager(jdbc.getDataSource()), clock);
        }

        private Fixture restart() {
            return new Fixture(database, false);
        }

        private JsonNode create(String requestId, String strategyKey) {
            return createWithBudget(requestId, strategyKey, null);
        }

        private JsonNode createWithBudget(String requestId, String strategyKey, String budgetEnd) {
            ObjectNode criteria = mapper.createObjectNode()
                    .put("requireResearch", true)
                    .put("requireOutsideSample", true)
                    .put("requireCostStress", true)
                    .put("requireRiskPolicy", true)
                    .put("requireCandidateReview", true)
                    .put("requireDemoRisk", true)
                    .put("requireObservationMinimum", true)
                    .put("requireReconciliation", true)
                    .put("livePromotionProhibited", true);
            ObjectNode body = mapper.createObjectNode()
                    .put("requestId", requestId)
                    .put("strategyKey", strategyKey)
                    .put("displayName", "BTC 4H 双均线")
                    .put("templateId", "double-ma")
                    .put("instId", "BTC-USDT-SWAP")
                    .put("bar", "4H")
                    .put("evidenceTaskId", "task-28-001");
            body.set("parameters", mapper.createObjectNode()
                    .put("fast_window", 10).put("slow_window", 20));
            body.set("admissionCriteria", criteria);
            if (budgetEnd != null) body.put("researchBudgetEndsAt", budgetEnd);
            return service.createVersion(body, "operator");
        }

        private String preview(String versionId, long revision, String target, String suffix) {
            return previewWithEvidence(versionId, revision, target, suffix,
                    List.of("RESEARCH", "OUT_OF_SAMPLE", "COST_STRESS", "RISK_POLICY",
                            "CANDIDATE_REVIEW", "DEMO_RISK", "OBSERVATION_MINIMUM",
                            "RECONCILIATION"));
        }

        private String previewWithEvidence(String versionId, long revision, String target,
                                           String suffix, List<String> kinds) {
            ArrayNode evidenceIds = seedEvidence(versionId, kinds);
            ObjectNode body = mapper.createObjectNode()
                    .put("expectedRevision", revision)
                    .put("targetState", target)
                    .put("reason", "预览生命周状态变更：" + suffix + "。")
                    .put("evidenceTaskId", "task-28-001");
            body.set("evidenceIds", evidenceIds);
            String from = service.detail(versionId).at("/lifecycle/state").asText();
            ObjectNode manual = manualReview(from, target);
            if (manual != null) body.set("manualReview", manual);
            String previewId = service.previewTransition(versionId, body, "operator")
                    .path("previewId").asText();
            previewReasons.put(previewId, body.path("reason").asText());
            List<ObjectNode> ids = new ArrayList<>();
            evidenceIds.forEach(item -> ids.add((ObjectNode) item.deepCopy()));
            previewEvidence.put(previewId, ids);
            if (manual != null) previewManualReview.put(previewId, manual.deepCopy());
            return previewId;
        }

        private ObjectNode manualReview(String from, String target) {
            if (!"PENDING_MANUAL_REVIEW".equals(from)
                    || !Set.of("OBSERVING", "RETIRED").contains(target)) return null;
            return mapper.createObjectNode()
                    .put("decision", "OBSERVING".equals(target) ? "APPROVE" : "REJECT")
                    .put("reason", "人工审核确认版本与正式证据后作出结论。");
        }

        private ArrayNode seedEvidence(String versionId, List<String> kinds) {
            QuantStrategyLifecycleRepository.VersionRow version = repository.version(versionId)
                    .orElseThrow();
            ArrayNode result = mapper.createArrayNode();
            for (String kind : kinds) {
                QuantStrategyLifecycleRepository.EvidenceRow existing = repository.evidenceForVersion(versionId)
                        .stream().filter(row -> kind.equals(row.kind())).findFirst().orElse(null);
                QuantStrategyLifecycleRepository.EvidenceRow row = existing;
                if (row == null) {
                    String evidenceId = UUID.randomUUID().toString();
                    long now = clock.millis();
                    ObjectNode snapshot = mapper.createObjectNode()
                            .put("fixture", kind).put("versionId", versionId)
                            .put("digest", "a".repeat(64));
                    ObjectNode payload = mapper.createObjectNode().put("fixture", true)
                            .put("kind", kind).put("serverResolved", true)
                            .put("verdict", "PASSED");
                    JsonNode parameters;
                    try {
                        parameters = mapper.readTree(version.parametersJson());
                    } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
                        throw new IllegalStateException(exception);
                    }
                    row = new QuantStrategyLifecycleRepository.EvidenceRow(
                            evidenceId, versionId, kind, "FIXTURE_TEST", "fixture-" + evidenceId,
                            "v1", "fixture-account", "", version.templateId(), version.instId(),
                            version.bar(),
                            QuantIncomeAttribution.parametersDigest(parameters, mapper),
                            version.strategyDigest(), "f".repeat(64), snapshot.toString(),
                            "PASSED", now, now + 86_400_000L, payload.toString(), "",
                            "operator", now);
                    row = new QuantStrategyLifecycleRepository.EvidenceRow(
                            row.evidenceId(), row.versionId(), row.kind(), row.sourceType(),
                            row.sourceId(), row.sourceVersion(), row.accountId(), row.sessionId(),
                            row.templateId(), row.instId(), row.bar(), row.parametersDigest(),
                            row.strategyDigest(), row.dataSnapshotDigest(), row.dataSnapshotJson(),
                            row.verdict(), row.issuedAtMs(), row.expiresAtMs(), row.payloadJson(),
                            service.evidenceDigest(row), row.createdBy(), row.createdAtMs());
                    repository.insertEvidence(row);
                }
                result.addObject().put("kind", kind).put("evidenceId", row.evidenceId());
            }
            return result;
        }

        private JsonNode transition(String versionId, long revision, String target,
                                    String requestId, String reason) {
            String previewId = preview(versionId, revision, target, requestId);
            return confirm(versionId, previewId, revision, target, requestId, reason);
        }

        private JsonNode confirm(String versionId, String previewId, long revision,
                                 String target, String requestId, String reason) {
            ObjectNode body = mapper.createObjectNode()
                    .put("requestId", requestId)
                    .put("previewId", previewId)
                    .put("expectedRevision", revision)
                    .put("targetState", target)
                    .put("reason", previewReasons.getOrDefault(previewId, reason))
                    .put("evidenceTaskId", "task-28-001");
            ArrayNode ids = mapper.createArrayNode();
            List<ObjectNode> stored = previewEvidence.get(previewId);
            if (stored == null) {
                stored = new ArrayList<>();
                for (JsonNode item : seedEvidence(versionId, List.of("RESEARCH"))) {
                    stored.add((ObjectNode) item);
                }
            }
            for (ObjectNode item : stored) ids.add(item);
            body.set("evidenceIds", ids);
            if (previewManualReview.containsKey(previewId)) {
                body.set("manualReview", previewManualReview.get(previewId));
            }
            return service.confirmTransition(versionId, body, "operator");
        }

        private int count(String sql) {
            Integer value = jdbc.queryForObject(sql, Integer.class);
            return value == null ? 0 : value;
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        private void advanceSeconds(long seconds) {
            now = now.plusSeconds(seconds);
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
