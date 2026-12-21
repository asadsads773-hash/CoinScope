package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class AiGatewayServiceTest {
    private static final String PROFILE = "profile-fixture";
    private static final String IDEMPOTENCY_ONE = "fixture-idempotency-one";
    private static final String IDEMPOTENCY_TWO = "fixture-idempotency-two";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T10:00:00Z"), ZoneOffset.UTC);

    private final ObjectMapper mapper = new ObjectMapper();
    private FixtureWorker worker;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        worker = new FixtureWorker(mapper);
        worker.start();
    }

    @AfterEach
    void tearDown() {
        worker.close();
    }

    @Test
    void successRedactsInputRecordsUsageCostAndRequestId() {
        worker.pricing(1000, 2000);
        Gateway fixture = gateway("5.00", "2.00", 300, 3000);
        JsonNode response = fixture.service.test(mapper.createObjectNode()
                        .put("id", PROFILE)
                        .put("prompt", "email alice@example.com apiKey=sk-live1234567890 accountId=account-private"),
                "operator", IDEMPOTENCY_ONE);

        assertEquals("safe analysis", response.path("text").asText());
        assertEquals("SUCCEEDED", response.path("status").asText());
        assertFalse(response.path("cacheHit").asBoolean());
        assertTrue(response.path("requestId").asText().length() == 36);
        assertEquals(100, response.path("usage").path("inputTokens").asInt());
        assertEquals(50, response.path("usage").path("outputTokens").asInt());
        assertEquals(0, new BigDecimal("0.20000000").compareTo(
                response.path("cost").path("amountUsd").decimalValue()));
        assertEquals("KNOWN", response.path("cost").path("status").asText());
        assertEquals("fixture-service-token", worker.lastToken.get());
        assertFalse(worker.lastText.get().contains("alice@example.com"));
        assertFalse(worker.lastText.get().contains("sk-live1234567890"));
        assertFalse(worker.lastText.get().contains("account-private"));
        JsonNode dispatched = worker.lastRequest.get();
        assertEquals(15, dispatched.size());
        assertEquals(AiGatewayService.CONTRACT_VERSION, dispatched.path("contractVersion").asText());
        assertEquals("coinscope-java-gateway", dispatched.path("serviceIdentity").asText());
        assertEquals("TEST", dispatched.path("action").asText());
        assertEquals("revision-fixture", dispatched.path("profileRevision").asText());
        assertEquals("fixture-model", dispatched.path("model").asText());
        assertTrue(dispatched.path("configDigest").asText().matches("[0-9a-f]{64}"));
        assertEquals(256, dispatched.path("maxTokens").asInt());
        assertEquals(48000, dispatched.path("maxInputBytes").asInt());
        assertEquals(2, dispatched.path("timeoutSeconds").asInt());

        JsonNode audit = fixture.service.requests(response.path("requestId").asText(), 10);
        String serialized = audit.toString();
        assertFalse(serialized.contains("alice@example.com"));
        assertFalse(serialized.contains("sk-live1234567890"));
        assertTrue(serialized.contains("[已脱敏]"));
        assertEquals("SUCCEEDED", audit.path("requests").get(0).path("status").asText());
        assertEquals("operator", audit.path("requests").get(0).path("actor").asText());
        assertEquals("safe analysis", audit.path("requests").get(0).path("resultPreview").asText());
        assertEquals("revision-fixture", audit.path("requests").get(0).path("profileRevision").asText());
        assertTrue(audit.path("requests").get(0).path("configDigest").asText().matches("[0-9a-f]{64}"));
        assertTrue(audit.path("requests").get(0).path("estimatedUsd").decimalValue().signum() > 0);
    }

    @Test
    void directAuthorizationIsBoundToRevisionAndKeepsUsageAndIdempotency() {
        Gateway fixture=gateway("0","0.001",300,3000);
        fixture.properties.setDirectRevision("revision-fixture");
        JsonNode response=fixture.service.test(testPayload("hello"),"operator",IDEMPOTENCY_ONE);
        assertEquals("SUCCEEDED",response.path("status").asText());
        assertEquals(100,response.path("usage").path("inputTokens").asInt());
        assertTrue(fixture.service.test(testPayload("hello"),"operator",IDEMPOTENCY_ONE).path("replayed").asBoolean());
        assertFalse(fixture.properties.direct("revision-fixture","MONTHLY_REVIEW"));
        fixture.properties.setDirectRevision("another-revision");
        assertThrows(AiGatewayException.class,
                ()->fixture.service.test(testPayload("new call"),"operator","new-request-0000001"));
    }

    @Test
    void zeroBudgetAndRemainingBudgetRejectWithoutCallingProvider() {
        Gateway disabled = gateway("0", "0.25", 300, 3000);
        AiGatewayException zero = assertThrows(AiGatewayException.class,
                () -> disabled.service.test(testPayload("hello"), "operator", IDEMPOTENCY_ONE));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, zero.status());
        assertEquals("PAID_BUDGET_DISABLED", zero.code());
        assertNotNull(zero.requestId());
        assertEquals(0, worker.completions.get());
        JsonNode zeroAudit = disabled.service.requests(zero.requestId(), 10);
        assertEquals("BUDGET_REJECTED", zeroAudit.path("requests").get(0).path("status").asText());

        Gateway unproven = gateway("1.00", "0.25", 300, 3000);
        AiGatewayException noBound = assertThrows(AiGatewayException.class,
                () -> unproven.service.test(testPayload("hello"), "operator", IDEMPOTENCY_ONE));
        assertEquals("COST_BOUND_UNAVAILABLE", noBound.code());
        assertEquals(0, worker.completions.get());
        JsonNode noBoundAudit = unproven.service.requests(noBound.requestId(), 10).path("requests").get(0);
        assertEquals("BUDGET_REJECTED", noBoundAudit.path("status").asText());
        assertEquals("COST_BOUND_UNAVAILABLE", noBoundAudit.path("errorCode").asText());

        worker.pricing(1000, 2000);
        Gateway insufficient = gateway("0.50", "2.00", 300, 3000);
        AiGatewayException exhausted = assertThrows(AiGatewayException.class,
                () -> insufficient.service.test(testPayload("hello"), "operator", IDEMPOTENCY_ONE));
        assertEquals("BUDGET_EXHAUSTED", exhausted.code());
        assertEquals(0, worker.completions.get());

        Gateway capped = gateway("1.00", "0.0005", 300, 3000);
        AiGatewayException cap = assertThrows(AiGatewayException.class,
                () -> capped.service.test(testPayload("hello"), "operator", IDEMPOTENCY_ONE));
        assertEquals("REQUEST_COST_LIMIT", cap.code());
        AiGatewayException capReplay = assertThrows(AiGatewayException.class,
                () -> capped.service.test(testPayload("hello"), "operator", IDEMPOTENCY_ONE));
        assertEquals(cap.requestId(), capReplay.requestId());
        assertEquals(0, worker.completions.get());

        AiGatewayProperties callerProperties = properties("1.00", "0.01", 300, 3000);
        callerProperties.setMaxCallerCostUsd(new BigDecimal("0.0005"));
        Gateway callerCapped = gateway(callerProperties, CLOCK);
        AiGatewayException caller = assertThrows(AiGatewayException.class,
                () -> callerCapped.service.test(testPayload("hello"), "operator", IDEMPOTENCY_ONE));
        assertEquals("REQUEST_COST_LIMIT", caller.code());
        assertEquals(0, worker.completions.get());
    }

    @Test
    void duplicateIdempotencyAndContentCacheNeverChargeTwice() {
        worker.pricing(1000, 2000);
        Gateway fixture = gateway("5.00", "2.00", 300, 3000);
        JsonNode first = fixture.service.test(testPayload("hello"), "operator", IDEMPOTENCY_ONE);
        JsonNode replay = fixture.service.test(testPayload("hello"), "operator", IDEMPOTENCY_ONE);
        JsonNode cached = fixture.service.test(testPayload("hello"), "operator", IDEMPOTENCY_TWO);

        assertEquals(first.path("requestId").asText(), replay.path("requestId").asText());
        assertTrue(replay.path("replayed").asBoolean());
        assertNotEquals(first.path("requestId").asText(), cached.path("requestId").asText());
        assertTrue(cached.path("cacheHit").asBoolean());
        assertEquals(first.path("requestId").asText(), cached.path("sourceRequestId").asText());
        assertEquals(0, cached.path("usage").path("totalTokens").asInt());
        assertEquals(0, BigDecimal.ZERO.compareTo(cached.path("cost").path("amountUsd").decimalValue()));
        assertEquals(1, worker.completions.get());
        assertEquals(0, new BigDecimal("0.20000000").compareTo(fixture.ledger.budget().committedUsd()));
        assertEquals(0, BigDecimal.ZERO.compareTo(fixture.ledger.budget().reservedUsd()));

        AiGatewayException conflict = assertThrows(AiGatewayException.class,
                () -> fixture.service.test(testPayload("different"), "operator", IDEMPOTENCY_ONE));
        assertEquals("AI_IDEMPOTENCY_CONFLICT", conflict.code());
        assertEquals(1, worker.completions.get());
    }

    @Test
    void concurrentRequestCannotReservePastTheMonthlyBudget() throws Exception {
        worker.pricing(1000, 2000);
        Gateway fixture = gateway("1.10", "2.00", 300, 5000);
        worker.blockNextCompletion();
        ExecutorServiceFixture executor = new ExecutorServiceFixture();
        try {
            Future<JsonNode> first = executor.submit(() ->
                    fixture.service.test(testPayload("first"), "operator", IDEMPOTENCY_ONE));
            assertTrue(worker.entered.await(3, TimeUnit.SECONDS));
            AiGatewayException rejected = assertThrows(AiGatewayException.class,
                    () -> fixture.service.test(testPayload("second"), "operator", IDEMPOTENCY_TWO));
            assertEquals("BUDGET_EXHAUSTED", rejected.code());
            worker.release.countDown();
            JsonNode success = first.get(5, TimeUnit.SECONDS);
            assertEquals("SUCCEEDED", success.path("status").asText());
            assertEquals(1, worker.completions.get());
            assertEquals(0, new BigDecimal("0.20000000").compareTo(fixture.ledger.budget().committedUsd()));
            assertEquals(0, BigDecimal.ZERO.compareTo(fixture.ledger.budget().reservedUsd()));
        } finally {
            worker.release.countDown();
            executor.close();
        }
    }

    @Test
    void concurrentSameIdempotencyDispatchesAndSettlesOnce() throws Exception {
        worker.pricing(1000, 2000);
        Gateway fixture = gateway("5.00", "2.00", 300, 5000);
        worker.blockNextCompletion();
        ExecutorServiceFixture executor = new ExecutorServiceFixture();
        try {
            Future<JsonNode> first = executor.submit(() ->
                    fixture.service.test(testPayload("same request"), "operator", IDEMPOTENCY_ONE));
            assertTrue(worker.entered.await(3, TimeUnit.SECONDS));

            AiGatewayException inProgress = assertThrows(AiGatewayException.class,
                    () -> fixture.service.test(testPayload("same request"), "operator", IDEMPOTENCY_ONE));
            assertEquals("AI_REQUEST_IN_PROGRESS", inProgress.code());
            assertEquals(1, worker.completions.get());

            worker.release.countDown();
            JsonNode success = first.get(5, TimeUnit.SECONDS);
            assertEquals("SUCCEEDED", success.path("status").asText());
            assertEquals(1, worker.completions.get());
            assertEquals(0, new BigDecimal("0.20000000").compareTo(fixture.ledger.budget().committedUsd()));
            assertEquals(0, BigDecimal.ZERO.compareTo(fixture.ledger.budget().reservedUsd()));
        } finally {
            worker.release.countDown();
            executor.close();
        }
    }

    @Test
    void reservationOf008WithActualCost010OpensCircuitAndRejectsNextPaidCall() {
        worker.pricing(new BigDecimal("138.88888888"), BigDecimal.ZERO);
        worker.usage(720, 0, 720);
        Gateway fixture = gateway("0.09", "0.09", 300, 3000);

        AiGatewayException overage = assertThrows(AiGatewayException.class,
                () -> fixture.service.test(testPayload("xxxxxxxxxxxxxxx"), "operator", IDEMPOTENCY_ONE));
        assertEquals("AI_OVERAGE_CIRCUIT_OPEN", overage.code());
        assertEquals("AI_OVER_RESERVATION", overage.callStatus());
        assertEquals(1, worker.completions.get());

        JsonNode audit = fixture.service.requests(overage.requestId(), 10);
        JsonNode record = audit.path("requests").get(0);
        assertEquals("AI_OVER_RESERVATION", record.path("status").asText());
        assertEquals("AI_OVERAGE_CIRCUIT_OPEN", record.path("errorCode").asText());
        assertEquals(0, new BigDecimal("0.08000000").compareTo(record.path("reservedUsd").decimalValue()));
        assertEquals(0, new BigDecimal("0.10000000").compareTo(record.path("committedUsd").decimalValue()));
        assertEquals(0, new BigDecimal("0.10000000").compareTo(record.path("costUsd").decimalValue()));
        assertEquals("KNOWN", record.path("costStatus").asText());
        assertEquals("OVER_LIMIT", record.path("recoveryState").asText());
        assertTrue(record.path("costReason").asText().contains("实际费用超过预留"));
        assertTrue(audit.path("budget").path("circuitOpen").asBoolean());
        assertTrue(audit.path("budget").path("overBudget").asBoolean());
        assertEquals(0, new BigDecimal("0.10000000").compareTo(
                audit.path("budget").path("committedUsd").decimalValue()));
        assertEquals(0, BigDecimal.ZERO.compareTo(audit.path("budget").path("reservedUsd").decimalValue()));

        AiGatewayException next = assertThrows(AiGatewayException.class,
                () -> fixture.service.test(testPayload("yyyyyyyyyyyyyyy"), "operator", IDEMPOTENCY_TWO));
        assertEquals("AI_OVERAGE_CIRCUIT_OPEN", next.code());
        assertEquals("BUDGET_REJECTED", next.callStatus());
        assertEquals(1, worker.completions.get());
        JsonNode rejected = fixture.service.requests(next.requestId(), 10).path("requests").get(0);
        assertEquals("BUDGET_REJECTED", rejected.path("status").asText());
        assertEquals("AI_OVERAGE_CIRCUIT_OPEN", rejected.path("errorCode").asText());
        assertEquals("REJECTED", rejected.path("costStatus").asText());
    }

    @Test
    void timeoutKeepsReservationAsUnknownCostAndReplayDoesNotRetry() {
        worker.pricing(1000, 2000);
        worker.delay(1500);
        Gateway fixture = gateway("5.00", "2.00", 300, 1000);
        AiGatewayException timeout = assertThrows(AiGatewayException.class,
                () -> fixture.service.test(testPayload("slow"), "operator", IDEMPOTENCY_ONE));
        assertEquals(HttpStatus.GATEWAY_TIMEOUT, timeout.status());
        assertEquals("AI_TIMEOUT_OUTCOME_UNKNOWN", timeout.code());
        assertNotNull(timeout.requestId());
        assertEquals(1, worker.completions.get());

        AiGatewayException replay = assertThrows(AiGatewayException.class,
                () -> fixture.service.test(testPayload("slow"), "operator", IDEMPOTENCY_ONE));
        assertEquals(HttpStatus.GATEWAY_TIMEOUT, replay.status());
        assertEquals(timeout.requestId(), replay.requestId());
        assertEquals(1, worker.completions.get());
        JsonNode audit = fixture.service.requests(timeout.requestId(), 10).path("requests").get(0);
        assertEquals("AI_TIMEOUT_OUTCOME_UNKNOWN", audit.path("status").asText());
        assertEquals("UNKNOWN", audit.path("costStatus").asText());
        assertTrue(audit.path("costUsd").isNull());
        assertEquals(0, audit.path("reservedUsd").decimalValue()
                .compareTo(audit.path("committedUsd").decimalValue()));
        assertTrue(audit.path("reservedUsd").decimalValue().signum() > 0);
        assertEquals("OUTCOME_UNKNOWN", audit.path("recoveryState").asText());
        assertHasReason(audit);
        assertEquals(0, audit.path("committedUsd").decimalValue()
                .compareTo(fixture.ledger.budget().committedUsd()));
        assertEquals(0, BigDecimal.ZERO.compareTo(fixture.ledger.budget().reservedUsd()));
    }

    @Test
    void missingUsageKeepsCostUnknownAndCommitsTheReservation() {
        worker.pricing(1000, 2000);
        worker.withoutUsage();
        Gateway fixture = gateway("5.00", "2.00", 300, 3000);
        JsonNode response = fixture.service.test(testPayload("unknown cost"), "operator", IDEMPOTENCY_ONE);
        assertEquals("SUCCEEDED", response.path("status").asText());
        assertTrue(response.path("cost").path("amountUsd").isNull());
        assertEquals("UNKNOWN", response.path("cost").path("status").asText());
        assertTrue(response.path("usage").path("inputTokens").isNull());
        assertHasReason(response);
        JsonNode audit = fixture.service.requests(response.path("requestId").asText(), 10)
                .path("requests").get(0);
        assertEquals("UNKNOWN", audit.path("costStatus").asText());
        assertTrue(audit.path("costUsd").isNull());
        assertEquals(0, audit.path("reservedUsd").decimalValue()
                .compareTo(audit.path("committedUsd").decimalValue()));
        assertTrue(audit.path("committedUsd").decimalValue().signum() > 0);
        assertHasReason(audit);
        assertEquals("COMPLETED", audit.path("recoveryState").asText());
        assertEquals(0, audit.path("committedUsd").decimalValue()
                .compareTo(fixture.ledger.budget().committedUsd()));
    }

    @Test
    void providerQuotaAndDisconnectAreTraceableAndDisconnectCanUseExplicitStaleCache() {
        worker.pricing(1000, 2000);
        Gateway quota = gateway("5.00", "2.00", 300, 3000);
        worker.mode = Mode.QUOTA;
        AiGatewayException quotaError = assertThrows(AiGatewayException.class,
                () -> quota.service.test(testPayload("quota"), "operator", IDEMPOTENCY_ONE));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, quotaError.status());
        assertEquals("AI_QUOTA_EXHAUSTED", quotaError.code());
        assertEquals("AI_QUOTA_EXHAUSTED", quotaError.callStatus());
        JsonNode quotaAudit = quota.service.requests(quotaError.requestId(), 10).path("requests").get(0);
        assertEquals("AI_QUOTA_EXHAUSTED", quotaAudit.path("status").asText());
        assertEquals("AI_OVERAGE_CIRCUIT_OPEN", quotaAudit.path("errorCode").asText());
        assertEquals("UNKNOWN", quotaAudit.path("costStatus").asText());
        assertTrue(quotaAudit.path("costUsd").isNull());
        assertEquals(0, quotaAudit.path("reservedUsd").decimalValue()
                .compareTo(quotaAudit.path("committedUsd").decimalValue()));
        assertEquals("OVER_LIMIT", quotaAudit.path("recoveryState").asText());
        assertTrue(quota.ledger.budget().circuitOpen());
        assertEquals(1, worker.completions.get());

        AiGatewayException quotaRejected = assertThrows(AiGatewayException.class,
                () -> quota.service.test(testPayload("quota next"), "operator", IDEMPOTENCY_TWO));
        assertEquals("AI_OVERAGE_CIRCUIT_OPEN", quotaRejected.code());
        assertEquals(1, worker.completions.get());

        worker.mode = Mode.SUCCESS;
        Gateway fallback = gateway("5.00", "2.00", 0, 3000);
        JsonNode original = fallback.service.test(testPayload("cached"), "operator", IDEMPOTENCY_ONE);
        worker.mode = Mode.DISCONNECTED;
        JsonNode degraded = fallback.service.test(testPayload("cached"), "operator", IDEMPOTENCY_TWO);
        assertTrue(degraded.path("cacheHit").asBoolean());
        assertTrue(degraded.path("degraded").asBoolean());
        assertEquals("PROVIDER_DISCONNECTED", degraded.path("degradedReason").asText());
        assertEquals(original.path("requestId").asText(), degraded.path("sourceRequestId").asText());
        assertEquals("safe analysis", degraded.path("text").asText());
        assertEquals("UNKNOWN", degraded.path("cost").path("status").asText());
        assertTrue(degraded.path("cost").path("amountUsd").isNull());
        assertHasReason(degraded);
        JsonNode audit = fallback.service.requests(degraded.path("requestId").asText(), 10)
                .path("requests").get(0);
        assertEquals("DEGRADED_CACHE", audit.path("status").asText());
        assertEquals("PROVIDER_DISCONNECTED", audit.path("errorCode").asText());
        assertEquals("UNKNOWN", audit.path("costStatus").asText());
        assertTrue(audit.path("costUsd").isNull());
        assertHasReason(audit);
        assertEquals(0, audit.path("reservedUsd").decimalValue()
                .compareTo(audit.path("committedUsd").decimalValue()));
        BigDecimal expectedCommitted = original.path("cost").path("amountUsd").decimalValue()
                .add(audit.path("committedUsd").decimalValue());
        assertEquals(0, expectedCommitted
                .compareTo(fallback.ledger.budget().committedUsd()));
        assertEquals(0, BigDecimal.ZERO.compareTo(fallback.ledger.budget().reservedUsd()));
        assertEquals(3, worker.completions.get());
    }

    @Test
    void disconnectedServiceWithoutCacheReturnsRequestIdAndLeavesNoReservation() {
        worker.pricing(1000, 2000);
        worker.mode = Mode.ABRUPT;
        Gateway fixture = gateway("5.00", "2.00", 300, 3000);
        AiGatewayException error = assertThrows(AiGatewayException.class,
                () -> fixture.service.test(testPayload("drop"), "operator", IDEMPOTENCY_ONE));
        assertEquals(HttpStatus.GATEWAY_TIMEOUT, error.status());
        assertEquals("AI_TRANSPORT_OUTCOME_UNKNOWN", error.code());
        assertNotNull(error.requestId());
        JsonNode audit = fixture.service.requests(error.requestId(), 10).path("requests").get(0);
        assertTrue(audit.path("status").asText().startsWith("AI_TRANSPORT"));
        assertEquals("OUTCOME_UNKNOWN", audit.path("recoveryState").asText());
        assertEquals(0, audit.path("reservedUsd").decimalValue()
                .compareTo(audit.path("committedUsd").decimalValue()));
        assertTrue(audit.path("committedUsd").decimalValue().signum() > 0);
        assertHasReason(audit);
        assertEquals(0, BigDecimal.ZERO.compareTo(fixture.ledger.budget().reservedUsd()));
        assertEquals(0, audit.path("committedUsd").decimalValue()
                .compareTo(fixture.ledger.budget().committedUsd()));
    }

    @Test
    void unprovenCostBoundFailsClosedBeforeContactingUnavailableProvider() {
        String baseUrl = worker.baseUrl();
        worker.close();
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.setMonthlyBudgetUsd(new BigDecimal("1.00"));
        properties.setMaxCallCostUsd(new BigDecimal("0.20"));
        properties.setTimeoutMs(1000);
        properties.setGatewayToken("fixture-service-token");
        String name = "ai-gateway-" + UUID.randomUUID();
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate database = new JdbcTemplate(dataSource);
        new AiCallSchema(database).initialize();
        AiCallLedger ledger = new AiCallLedger(database, new DataSourceTransactionManager(dataSource),
                properties, CLOCK);
        AiWorkerClient client = new AiWorkerClient(baseUrl, properties.getGatewayToken(),
                properties.getTimeoutMs(), mapper);
        AiGatewayService service = new AiGatewayService(client, ledger, new AiInputRedactor(mapper),
                properties, mapper, CLOCK);

        AiGatewayException error = assertThrows(AiGatewayException.class,
                () -> service.test(testPayload("offline"), "operator", IDEMPOTENCY_ONE));
        assertEquals("COST_BOUND_UNAVAILABLE", error.code());
        assertNotNull(error.requestId());
        JsonNode audit = service.requests(error.requestId(), 10).path("requests").get(0);
        assertEquals("BUDGET_REJECTED", audit.path("status").asText());
        assertEquals("COST_BOUND_UNAVAILABLE", audit.path("errorCode").asText());
        assertEquals("REJECTED", audit.path("costStatus").asText());
        assertTrue(audit.path("costUsd").isNull());
        assertEquals(0, BigDecimal.ZERO.compareTo(ledger.budget().committedUsd()));
        assertEquals(0, BigDecimal.ZERO.compareTo(ledger.budget().reservedUsd()));
    }

    @Test
    void internalMonthlyCompletionRequiresTheGatewayToken() {
        worker.pricing(1000, 2000);
        Gateway fixture = gateway("5.00", "5.00", 300, 3000);
        ObjectNode payload = mapper.createObjectNode()
                .put("id", PROFILE).put("action", "MONTHLY_REVIEW")
                .put("instructions", "仅按已给报告总结").put("text", "{\"month\":\"2026-12\"}")
                .put("maxTokens", 1500).put("idempotencyKey", "monthly-fixture-key")
                .put("profileRevision", "revision-fixture");
        AiGatewayException missing = assertThrows(AiGatewayException.class,
                () -> fixture.service.completeInternal(payload, null));
        assertEquals(HttpStatus.FORBIDDEN, missing.status());
        assertEquals(0, worker.completions.get());
        JsonNode response = fixture.service.completeInternal(payload, "fixture-service-token");
        assertEquals("SUCCEEDED", response.path("status").asText());
        assertEquals(1, worker.completions.get());
        assertEquals(15, worker.lastRequest.get().size());
        assertEquals("MONTHLY_REVIEW", worker.lastRequest.get().path("action").asText());
        assertEquals("revision-fixture", worker.lastRequest.get().path("profileRevision").asText());
    }

    @Test
    void monthlyReviewRejectsFrozenRevisionAfterConfigurationChanges() {
        worker.pricing(1000, 2000);
        Gateway fixture = gateway("5.00", "5.00", 300, 3000);
        worker.revision("revision-after-change");
        ObjectNode payload = mapper.createObjectNode()
                .put("id", PROFILE).put("action", "MONTHLY_REVIEW")
                .put("instructions", "仅按已给报告总结").put("text", "{\"month\":\"2026-12\"}")
                .put("maxTokens", 1500).put("idempotencyKey", "monthly-fixture-key")
                .put("profileRevision", "revision-fixture");

        AiGatewayException mismatch = assertThrows(AiGatewayException.class,
                () -> fixture.service.completeInternal(payload, "fixture-service-token"));
        assertEquals("AI_PROFILE_REVISION_MISMATCH", mismatch.code());
        assertEquals(0, worker.completions.get());

        payload.put("profileRevision", "revision-after-change");
        JsonNode response = fixture.service.completeInternal(payload, "fixture-service-token");
        assertEquals("SUCCEEDED", response.path("status").asText());
        assertEquals("revision-after-change",
                fixture.service.requests(response.path("requestId").asText(), 10)
                        .path("requests").get(0).path("profileRevision").asText());
        assertEquals(1, worker.completions.get());
    }

    @Test
    void abnormalUsageTotalOpensCircuitWithoutBecomingRegularSuccess() {
        worker.pricing(1000, 2000);
        worker.usage(100, 50, 999);
        Gateway fixture = gateway("5.00", "2.00", 300, 3000);

        AiGatewayException error = assertThrows(AiGatewayException.class,
                () -> fixture.service.test(testPayload("abnormal usage"), "operator", IDEMPOTENCY_ONE));
        assertEquals("AI_OVERAGE_CIRCUIT_OPEN", error.code());
        assertEquals("AI_OVER_RESERVATION", error.callStatus());
        JsonNode record = fixture.service.requests(error.requestId(), 10).path("requests").get(0);
        assertEquals("AI_OVER_RESERVATION", record.path("status").asText());
        assertEquals("AI_OVERAGE_CIRCUIT_OPEN", record.path("errorCode").asText());
        assertEquals("KNOWN", record.path("costStatus").asText());
        assertEquals(0, new BigDecimal("0.20000000").compareTo(record.path("costUsd").decimalValue()));
        assertTrue(record.path("costReason").asText().contains("usage 字段异常"));
        assertEquals("OVER_LIMIT", record.path("recoveryState").asText());
        assertTrue(fixture.ledger.budget().circuitOpen());

        AiGatewayException next = assertThrows(AiGatewayException.class,
                () -> fixture.service.test(testPayload("next"), "operator", IDEMPOTENCY_TWO));
        assertEquals("AI_OVERAGE_CIRCUIT_OPEN", next.code());
        assertEquals(1, worker.completions.get());
    }

    @Test
    void invalidUsageStatusKeepsUnknownCostAndOpensCircuit() {
        worker.pricing(1000, 2000);
        worker.withoutUsage();
        worker.usageStatus("INVALID");
        Gateway fixture = gateway("5.00", "2.00", 300, 3000);

        AiGatewayException error = assertThrows(AiGatewayException.class,
                () -> fixture.service.test(testPayload("invalid usage"), "operator", IDEMPOTENCY_ONE));
        assertEquals("AI_USAGE_INVALID", error.code());
        assertEquals("AI_USAGE_INVALID", error.callStatus());
        JsonNode record = fixture.service.requests(error.requestId(), 10).path("requests").get(0);
        assertEquals("AI_USAGE_INVALID", record.path("status").asText());
        assertEquals("AI_OVERAGE_CIRCUIT_OPEN", record.path("errorCode").asText());
        assertEquals("UNKNOWN", record.path("costStatus").asText());
        assertTrue(record.path("costUsd").isNull());
        assertEquals(0, record.path("reservedUsd").decimalValue()
                .compareTo(record.path("committedUsd").decimalValue()));
        assertTrue(record.path("costReason").asText().contains("usage 字段异常"));
        assertEquals("OVER_LIMIT", record.path("recoveryState").asText());
        assertTrue(fixture.ledger.budget().circuitOpen());
        assertEquals(1, worker.completions.get());
    }

    @Test
    void dailyBudgetRejectsNextPaidCallBeforeDispatch() {
        worker.pricing(new BigDecimal("104.16666666"), BigDecimal.ZERO);
        AiGatewayProperties properties = properties("1.00", "0.10", 300, 3000);
        properties.setDailyBudgetUsd(new BigDecimal("0.07"));
        Gateway fixture = gateway(properties, CLOCK);

        JsonNode first = fixture.service.test(testPayload("xxxxxxxxxxxxxxx"), "operator", IDEMPOTENCY_ONE);
        assertEquals("SUCCEEDED", first.path("status").asText());
        assertEquals(0, new BigDecimal("0.01041667").compareTo(
                fixture.ledger.budget().dailyCommittedUsd()));

        AiGatewayException rejected = assertThrows(AiGatewayException.class,
                () -> fixture.service.test(testPayload("yyyyyyyyyyyyyyy"), "operator", IDEMPOTENCY_TWO));
        assertEquals("DAILY_BUDGET_EXHAUSTED", rejected.code());
        assertEquals(1, worker.completions.get());
        JsonNode record = fixture.service.requests(rejected.requestId(), 10).path("requests").get(0);
        assertEquals("BUDGET_REJECTED", record.path("status").asText());
        assertEquals("DAILY_BUDGET_EXHAUSTED", record.path("errorCode").asText());
        assertEquals("REJECTED", record.path("costStatus").asText());
        assertFalse(fixture.ledger.budget().circuitOpen());
    }

    @Test
    void reservedCallRecoversAsNotDispatchedWithZeroCharge() {
        worker.pricing(1000, 2000);
        Gateway fixture = gateway("5.00", "2.00", 300, 3000);
        String requestId = UUID.randomUUID().toString();
        AiCallLedger.Reservation reserved = fixture.ledger.reserve(reserveCommand(
                requestId, "reserved-fixture-key", new BigDecimal("0.08")));
        assertEquals(AiCallLedger.ReservationStatus.RESERVED, reserved.status());
        assertEquals(0, new BigDecimal("0.08").compareTo(fixture.ledger.budget().reservedUsd()));

        Gateway restarted = gateway(fixture.dataSource(), fixture.properties(),
                Clock.offset(CLOCK, Duration.ofMinutes(10)));
        assertEquals(1, restarted.service().recoverStaleCalls());
        assertEquals(0, worker.completions.get());

        JsonNode record = restarted.service().requests(requestId, 10).path("requests").get(0);
        assertEquals("AI_NOT_DISPATCHED", record.path("status").asText());
        assertEquals("AI_RESTART_NOT_DISPATCHED", record.path("errorCode").asText());
        assertEquals("NOT_DISPATCHED", record.path("recoveryState").asText());
        assertEquals("ZERO", record.path("costStatus").asText());
        assertEquals(0, BigDecimal.ZERO.compareTo(record.path("costUsd").decimalValue()));
        assertEquals(0, BigDecimal.ZERO.compareTo(record.path("committedUsd").decimalValue()));
        assertHasReason(record);
        assertEquals(0, BigDecimal.ZERO.compareTo(restarted.ledger().budget().reservedUsd()));
        assertEquals(0, BigDecimal.ZERO.compareTo(restarted.ledger().budget().committedUsd()));
    }

    @Test
    void dispatchedCallRecoversAsOutcomeUnknownWithoutRetryOrDoubleSettlement() throws Exception {
        worker.pricing(1000, 2000);
        Gateway fixture = gateway("5.00", "2.00", 300, 5000);
        worker.blockNextCompletion();
        ExecutorServiceFixture executor = new ExecutorServiceFixture();
        try {
            Future<JsonNode> original = executor.submit(() ->
                    fixture.service.test(testPayload("in flight"), "operator", IDEMPOTENCY_ONE));
            assertTrue(worker.entered.await(3, TimeUnit.SECONDS));
            AiCallLedger.CallRecord dispatched = fixture.ledger.list(null, 10).stream()
                    .filter(record -> "DISPATCHED".equals(record.status()))
                    .findFirst().orElseThrow();
            BigDecimal reserved = dispatched.reservedUsd();
            assertTrue(reserved.signum() > 0);

            Gateway restarted = gateway(fixture.dataSource(), fixture.properties(),
                    Clock.offset(CLOCK, Duration.ofMinutes(10)));
            assertEquals(1, restarted.service().recoverStaleCalls());
            assertEquals(1, worker.completions.get());

            JsonNode recovered = restarted.service().requests(dispatched.requestId(), 10);
            JsonNode record = recovered.path("requests").get(0);
            assertEquals("AI_OUTCOME_UNKNOWN", record.path("status").asText());
            assertEquals("AI_RESTART_OUTCOME_UNKNOWN", record.path("errorCode").asText());
            assertEquals("OUTCOME_UNKNOWN", record.path("recoveryState").asText());
            assertEquals("UNKNOWN", record.path("costStatus").asText());
            assertTrue(record.path("costUsd").isNull());
            assertEquals(0, reserved.compareTo(record.path("committedUsd").decimalValue()));
            assertTrue(record.path("costReason").asText().contains("崩溃恢复"));
            assertEquals(0, reserved.compareTo(restarted.ledger().budget().committedUsd()));
            assertEquals(0, BigDecimal.ZERO.compareTo(restarted.ledger().budget().reservedUsd()));

            worker.release.countDown();
            assertThrows(ExecutionException.class, () -> original.get(5, TimeUnit.SECONDS));
            JsonNode afterLateCompletion = restarted.service().requests(dispatched.requestId(), 10);
            assertEquals(record, afterLateCompletion.path("requests").get(0));
            assertEquals(1, worker.completions.get());
            assertEquals(0, reserved.compareTo(restarted.ledger().budget().committedUsd()));
            assertEquals(0, BigDecimal.ZERO.compareTo(restarted.ledger().budget().reservedUsd()));
        } finally {
            worker.release.countDown();
            executor.close();
        }
    }

    private AiCallLedger.ReserveCommand reserveCommand(String requestId, String idempotencyKey,
                                                        BigDecimal reservedUsd) {
        return new AiCallLedger.ReserveCommand(
                requestId, idempotencyKey, "TEST", "operator", PROFILE, "fixture-model", "chat",
                "a".repeat(64), "[已脱敏] reserved", 0, 64, 256, null, false, reservedUsd,
                new AiCallLedger.Pricing(new BigDecimal("1000"), new BigDecimal("2000")),
                "revision-fixture", "b".repeat(64));
    }

    private static void assertHasReason(JsonNode record) {
        assertTrue(record.path("costReason").isTextual(), "costReason must be a text value");
        assertFalse(record.path("costReason").asText().isBlank(), "costReason must not be blank");
    }

    private Gateway gateway(String budget, String maxCall, int cacheTtl, int timeoutMs) {
        return gateway(properties(budget, maxCall, cacheTtl, timeoutMs), CLOCK);
    }

    private AiGatewayProperties properties(String budget, String maxCall, int cacheTtl, int timeoutMs) {
        AiGatewayProperties properties = new AiGatewayProperties();
        properties.setMonthlyBudgetUsd(new BigDecimal(budget));
        properties.setMaxCallCostUsd(new BigDecimal(maxCall));
        properties.setMaxCallerCostUsd(new BigDecimal(maxCall));
        properties.setCacheTtlSeconds(cacheTtl);
        properties.setTimeoutMs(timeoutMs);
        properties.setGatewayToken("fixture-service-token");
        return properties;
    }

    private Gateway gateway(AiGatewayProperties properties, Clock clock) {
        String name = "ai-gateway-" + UUID.randomUUID();
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        return gateway(dataSource, properties, clock);
    }

    private Gateway gateway(DriverManagerDataSource dataSource, AiGatewayProperties properties, Clock clock) {
        JdbcTemplate database = new JdbcTemplate(dataSource);
        new AiCallSchema(database).initialize();
        AiCallLedger ledger = new AiCallLedger(database, new DataSourceTransactionManager(dataSource),
                properties, clock);
        AiWorkerClient client = new AiWorkerClient(worker.baseUrl(), properties.getGatewayToken(),
                properties.getTimeoutMs(), mapper);
        AiGatewayService service = new AiGatewayService(client, ledger, new AiInputRedactor(mapper),
                properties, mapper, clock);
        return new Gateway(service, ledger, properties, dataSource, clock);
    }

    private ObjectNode testPayload(String prompt) {
        return mapper.createObjectNode().put("id", PROFILE).put("prompt", prompt);
    }

    private enum Mode {
        SUCCESS, UNKNOWN_USAGE, QUOTA, DISCONNECTED, ABRUPT
    }

    private record Gateway(AiGatewayService service, AiCallLedger ledger, AiGatewayProperties properties,
                           DriverManagerDataSource dataSource, Clock clock) {
    }

    private static final class ExecutorServiceFixture implements AutoCloseable {
        private final java.util.concurrent.ExecutorService executor = Executors.newSingleThreadExecutor();

        private <T> Future<T> submit(java.util.concurrent.Callable<T> task) {
            return executor.submit(task);
        }

        @Override
        public void close() {
            executor.shutdownNow();
        }
    }

    private static final class FixtureWorker implements AutoCloseable {
        private final ObjectMapper mapper;
        private final HttpServer server;
        private final AtomicInteger completions = new AtomicInteger();
        private final AtomicReference<String> lastText = new AtomicReference<>();
        private final AtomicReference<String> lastToken = new AtomicReference<>();
        private final AtomicReference<JsonNode> lastRequest = new AtomicReference<>();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile Mode mode = Mode.SUCCESS;
        private volatile boolean noUsage;
        private volatile boolean customUsage;
        private volatile long usageInput;
        private volatile long usageOutput;
        private volatile long usageTotal;
        private volatile String usageStatus;
        private volatile String revision = "revision-fixture";
        private volatile BigDecimal inputPrice;
        private volatile BigDecimal outputPrice;
        private volatile long delayMs;
        private volatile boolean block;

        private FixtureWorker(ObjectMapper mapper) throws IOException {
            this.mapper = mapper;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/llm", this::handle);
        }

        private void start() {
            server.start();
        }

        private String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void pricing(int input, int output) {
            inputPrice = BigDecimal.valueOf(input);
            outputPrice = BigDecimal.valueOf(output);
        }

        private void clearPricing() {
            inputPrice = null;
            outputPrice = null;
        }

        private void pricing(BigDecimal input, BigDecimal output) {
            inputPrice = input;
            outputPrice = output;
        }

        private void withoutUsage() {
            noUsage = true;
        }

        private void usage(long input, long output, long total) {
            customUsage = true;
            usageInput = input;
            usageOutput = output;
            usageTotal = total;
        }

        private void usageStatus(String status) {
            usageStatus = status;
        }

        private void revision(String value) {
            revision = value;
        }

        private void delay(long milliseconds) {
            delayMs = milliseconds;
        }

        private void blockNextCompletion() {
            block = true;
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if ("GET".equals(exchange.getRequestMethod()) && "/llm".equals(path)) {
                    ObjectNode profile = mapper.createObjectNode()
                            .put("id", PROFILE).put("name", "Fixture")
                            .put("format", "chat").put("baseUrl", "https://provider.example.com/v1")
                            .put("model", "fixture-model").put("maxTokensField", "max_tokens")
                            .put("hasKey", true).put("revision", revision);
                    if (inputPrice == null) profile.putNull("inputUsdPerMillion");
                    else profile.put("inputUsdPerMillion", inputPrice);
                    if (outputPrice == null) profile.putNull("outputUsdPerMillion");
                    else profile.put("outputUsdPerMillion", outputPrice);
                    ObjectNode response = mapper.createObjectNode();
                    response.putArray("profiles").add(profile);
                    response.put("defaultProfileId", PROFILE);
                    response.putArray("formats");
                    write(exchange, 200, response);
                    return;
                }
                if ("POST".equals(exchange.getRequestMethod()) && "/llm/complete".equals(path)) {
                    JsonNode request = mapper.readTree(exchange.getRequestBody());
                    completions.incrementAndGet();
                    lastRequest.set(request);
                    lastText.set(request.path("text").asText());
                    lastToken.set(exchange.getRequestHeaders().getFirst("X-CoinScope-Internal-Token"));
                    if (block) {
                        entered.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    if (delayMs > 0) sleep(delayMs);
                    if (mode == Mode.QUOTA) {
                        write(exchange, 429, error("PROVIDER_QUOTA_EXHAUSTED", "供应商额度不足。"));
                        return;
                    }
                    if (mode == Mode.DISCONNECTED) {
                        write(exchange, 502, error("PROVIDER_DISCONNECTED", "供应商连接中断。"));
                        return;
                    }
                    if (mode == Mode.ABRUPT) {
                        exchange.close();
                        return;
                    }
                    ObjectNode response = mapper.createObjectNode()
                            .put("model", "fixture-model").put("text", "safe analysis")
                            .put("providerRequestId", "provider-fixture");
                    if (!noUsage && mode != Mode.UNKNOWN_USAGE) {
                        ObjectNode usage = response.putObject("usage");
                        if (customUsage) {
                            usage.put("inputTokens", usageInput).put("outputTokens", usageOutput)
                                    .put("totalTokens", usageTotal);
                        } else {
                            usage.put("inputTokens", 100).put("outputTokens", 50).put("totalTokens", 150);
                        }
                    }
                    if (usageStatus != null) response.put("usageStatus", usageStatus);
                    write(exchange, 200, response);
                    return;
                }
                exchange.sendResponseHeaders(404, -1);
            }
        }

        private ObjectNode error(String code, String detail) {
            return mapper.createObjectNode().put("errorCode", code).put("detail", detail);
        }

        private void write(HttpExchange exchange, int status, JsonNode body) throws IOException {
            byte[] bytes = mapper.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        private static void sleep(long milliseconds) {
            try {
                Thread.sleep(milliseconds);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() {
            release.countDown();
            server.stop(0);
        }
    }
}
