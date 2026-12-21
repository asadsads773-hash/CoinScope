package com.stockvision.quant;

import static com.stockvision.quant.QuantLiveModels.Session;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class QuantLiveExecutionMySqlModeTest {
    private static final String OWNER = "1a027754-7359-4d35-8dd4-c33579c6e501";
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-12-18T05:00:00Z");
    private static final Instant LAST = NOW.minusSeconds(60);

    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<ObjectNode> stepResponse = new AtomicReference<>();
    private final AtomicReference<ObjectNode> startResponse = new AtomicReference<>();
    private JdbcTemplate jdbc;
    private QuantLiveRepository repository;
    private OKXDemoGateway gateway;
    private QuantTradingService history;
    private QuantServiceClient runtime;
    private ObjectNode snapshot;
    private QuantLiveService service;
    private QuantStrategyLifecycleService lifecycleService;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:execution-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        var schema = new QuantLiveSchema(jdbc);
        schema.initialize();
        new QuantStrategyLifecycleSchema(jdbc).initialize();
        repository = new QuantLiveRepository(jdbc, mapper, schema);
        gateway = mock(OKXDemoGateway.class);
        history = mock(QuantTradingService.class);
        runtime = mock(QuantServiceClient.class);
        snapshot = mapper.createObjectNode();
        snapshot.putObject("connection").put("configured", true).put("connected", true)
                .put("posMode", "net_mode").put("acctLv", "2").put("environment", "DEMO");
        snapshot.putObject("account").put("equity", 50000).put("available", 40000);
        snapshot.putArray("positions");
        snapshot.putArray("orders");
        snapshot.putArray("trades");
        startResponse.set(response());
        stepResponse.set(response());
        when(gateway.configured()).thenReturn(true);
        when(gateway.state()).thenAnswer(call -> snapshot.deepCopy());
        when(gateway.connection()).thenAnswer(call -> snapshot.path("connection").deepCopy());
        when(gateway.isolatedLeverage(anyString())).thenReturn(BigDecimal.valueOf(3));
        when(gateway.pendingOrders(anyString())).thenReturn(mapper.createArrayNode());
        when(gateway.instrument(anyString())).thenAnswer(call -> mapper.createObjectNode()
                .put("instId", call.getArgument(0, String.class)).put("state", "live")
                .put("settleCcy", "USDT").put("ctType", "linear").put("maxLeverage", 20)
                .put("lotSz", new BigDecimal("0.01")).put("minSz", new BigDecimal("0.01"))
                .put("tickSz", new BigDecimal("0.1")));
        when(gateway.ticker(anyString())).thenReturn(mapper.createObjectNode().put("datetime", NOW.toString())
                .put("last", 60000).put("bidPrice", 59999).put("askPrice", 60001));
        when(gateway.place(any())).thenAnswer(call -> {
            JsonNode intent = call.getArgument(0);
            return ((ObjectNode) intent).deepCopy().put("orderId", UUID.randomUUID().toString())
                    .put("marginMode", "isolated").put("status", "NOTTRADED").put("traded", 0);
        });
        when(history.prepareLiveHistory(any())).thenAnswer(call -> {
            QuantBacktestRequest request = call.getArgument(0);
            ObjectNode payload = request.payload().deepCopy();
            payload.putArray("candles").addObject().put("datetime", LAST.toString());
            return payload;
        });
        when(history.liveCandles(anyString(), anyString(), any())).thenReturn(mapper.createArrayNode());
        when(runtime.live(anyString(), any())).thenAnswer(call -> switch (call.getArgument(0, String.class)) {
            case "start" -> startResponse.get().deepCopy();
            case "step" -> stepResponse.get().deepCopy();
            default -> response();
        });
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return NOW; }
        };
        service = new QuantLiveService(repository, history, runtime, gateway, mapper, clock);
        var lifecycleProperties = new QuantStrategyLifecycleProperties();
        lifecycleService = new QuantStrategyLifecycleService(
                new QuantStrategyLifecycleRepository(jdbc), mapper, lifecycleProperties,
                new DataSourceTransactionManager(jdbc.getDataSource()), clock);
        service.setLifecycleAdmission(lifecycleService);
        service.setTransactionManager(new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    @Test
    void lifecyclePauseBlocksOpeningIntentButAllowsReduceOnlyClose() {
        JsonNode created = lifecycleService.createVersion(lifecycleVersionInput(), "operator");
        String versionId = created.at("/version/versionId").asText();
        transitionLifecycle(versionId, 0, "CANDIDATE", "lifecycle-confirm-candidate");
        transitionLifecycle(versionId, 1, "OBSERVING", "lifecycle-confirm-observing");
        assertFalse(lifecycleService.newRiskAllowed(OkxTradingEnvironment.DEMO, "not-bound"));

        ObjectNode request = input(SYMBOL).put("lifecycleVersionId", versionId);
        QuantLiveModels.SessionData started = service.start(OWNER, request);
        Session stored = repository.find(OWNER, started.sessionId()).orElseThrow();
        assertEquals(versionId, jdbc.queryForObject("""
                SELECT version_id FROM quant_strategy_lifecycle_session
                WHERE environment='DEMO' AND session_id=?
                """, String.class, started.sessionId()));

        String filledClient = UUID.randomUUID().toString();
        repository.own(stored, filledClient, NOW);
        repository.saveOrder(stored, filledOrder(filledClient));
        snapshot.withArray("positions").addObject().put("instId", SYMBOL)
                .put("marginMode", "isolated").put("volume", 1).put("lastPrice", 60000);
        transitionLifecycle(versionId, 2, "PAUSED", "lifecycle-confirm-paused");
        assertFalse(lifecycleService.newRiskAllowed(OkxTradingEnvironment.DEMO,
                started.sessionId()));

        ObjectNode opening = intent("LONG", "OPEN", 59990);
        ObjectNode closing = intent("SHORT", "CLOSE", 60010);
        stepResponse.get().withArray("intents").removeAll();
        stepResponse.get().withArray("intents").add(opening).add(closing);
        service.poll();

        verify(gateway, never()).place(argThat(order -> opening.path("clientOrderId").asText()
                .equals(order.path("clientOrderId").asText())));
        verify(gateway).place(argThat(order -> closing.path("clientOrderId").asText()
                .equals(order.path("clientOrderId").asText())
                && order.path("exchangeReduceOnly").asBoolean()));
        assertTrue(repository.orderEvents(OWNER).stream().anyMatch(event ->
                opening.path("clientOrderId").asText().equals(event.clientOrderId())
                        && "REJECTED".equals(event.status())
                        && event.message().contains("生命周期")));
        assertEquals("RUNNING", repository.find(OWNER, started.sessionId()).orElseThrow().status());
    }

    @Test
    void managedStartBindingRollsBackSessionOnWriteFailure() {
        JsonNode created = lifecycleService.createVersion(lifecycleVersionInput(), "operator");
        String versionId = created.at("/version/versionId").asText();
        transitionLifecycle(versionId, 0, "CANDIDATE", "rollback-candidate");
        transitionLifecycle(versionId, 1, "OBSERVING", "rollback-observing");
        QuantStrategyLifecycleService failingBinding = spy(lifecycleService);
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT, "绑定写入失败"))
                .when(failingBinding).bindSession(anyString(), any(), anyString(), anyString(), anyString());
        service.setLifecycleAdmission(failingBinding);
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                () -> service.start(OWNER, input(SYMBOL).put("lifecycleVersionId", versionId)));
        assertEquals(HttpStatus.CONFLICT, failure.getStatusCode());
        assertEquals(0, repository.sessions(OWNER).size());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM quant_strategy_lifecycle_session", Integer.class));
    }

    @Test
    void managedStartRejectsParameterMismatchAndRecoveryKeepsBindingGateClosed() {
        JsonNode created = lifecycleService.createVersion(lifecycleVersionInput(), "operator");
        String versionId = created.at("/version/versionId").asText();
        transitionLifecycle(versionId, 0, "CANDIDATE", "mismatch-candidate");
        transitionLifecycle(versionId, 1, "OBSERVING", "mismatch-observing");
        ObjectNode mismatch = input(SYMBOL).put("lifecycleVersionId", versionId);
        mismatch.set("parameters", mapper.createObjectNode()
                .put("fast_window", 5).put("slow_window", 25));
        ResponseStatusException rejected = assertThrows(ResponseStatusException.class,
                () -> service.start(OWNER, mismatch));
        assertEquals(HttpStatus.CONFLICT, rejected.getStatusCode());
        assertEquals(0, repository.sessions(OWNER).size());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM quant_strategy_lifecycle_session", Integer.class));

        ObjectNode request = mapper.createObjectNode().put("templateId", "double-ma")
                .put("instId", SYMBOL).put("bar", "15m")
                .put("unitVolume", 1).put("priceTick", new BigDecimal("0.1"))
                .put("lifecycleVersionId", versionId);
        request.set("parameters", mapper.createObjectNode()
                .put("fast_window", 10).put("slow_window", 20));
        QuantLiveModels.SessionData started = service.start(OWNER, request);
        assertTrue(lifecycleService.newRiskAllowed(OkxTradingEnvironment.DEMO, started.sessionId()));
        assertEquals("BOUND", lifecycleService.bindingInfo(OkxTradingEnvironment.DEMO,
                started.sessionId()).bindingStatus());

        QuantStrategyLifecycleService restarted = new QuantStrategyLifecycleService(
                new QuantStrategyLifecycleRepository(jdbc), mapper,
                new QuantStrategyLifecycleProperties(),
                new DataSourceTransactionManager(jdbc.getDataSource()), serviceClock());
        assertTrue(restarted.newRiskAllowed(OkxTradingEnvironment.DEMO, started.sessionId()));
        jdbc.update("UPDATE quant_live_session SET parameters_json=? WHERE session_id=?",
                "{\"fast_window\":5,\"slow_window\":25}", started.sessionId());
        assertFalse(restarted.newRiskAllowed(OkxTradingEnvironment.DEMO, started.sessionId()));
        assertFalse(restarted.bindingInfo(OkxTradingEnvironment.DEMO, started.sessionId())
                .newRiskAllowed());
    }

    @Test
    void pauseCancelsExistingPendingEntryAndRecordsNoReceiptState() {
        JsonNode created = lifecycleService.createVersion(lifecycleVersionInput(), "operator");
        String versionId = created.at("/version/versionId").asText();
        transitionLifecycle(versionId, 0, "CANDIDATE", "pending-candidate");
        transitionLifecycle(versionId, 1, "OBSERVING", "pending-observing");
        ObjectNode request = input(SYMBOL).put("lifecycleVersionId", versionId);
        request.set("parameters", mapper.createObjectNode()
                .put("fast_window", 10).put("slow_window", 20));
        QuantLiveModels.SessionData started = service.start(OWNER, request);
        Session stored = repository.find(OWNER, started.sessionId()).orElseThrow();
        transitionLifecycle(versionId, 2, "PAUSED", "pending-paused");
        assertFalse(lifecycleService.newRiskAllowed(OkxTradingEnvironment.DEMO, stored.sessionId()));

        String client = UUID.randomUUID().toString();
        ObjectNode intent = mapper.createObjectNode().put("clientOrderId", client)
                .put("instId", SYMBOL).put("offset", "OPEN").put("action", "PLACE")
                .put("direction", "LONG").put("type", "LIMIT").put("volume", 1).put("price", 59990);
        ObjectNode openOrder = mapper.createObjectNode().put("orderId", UUID.randomUUID().toString())
                .put("clientOrderId", client).put("instId", SYMBOL).put("status", "NOTTRADED")
                .put("direction", "LONG").put("offset", "OPEN").put("price", 59990)
                .put("volume", 1).put("traded", 0).put("marginMode", "isolated")
                .put("reduceOnly", false);
        repository.own(stored, client, NOW.minusSeconds(60));
        repository.saveIntent(stored, client, intent);
        repository.saveOrder(stored, openOrder);
        var pendingBeforePause = repository.links(stored).stream()
                .filter(link -> client.equals(link.clientOrderId())).findFirst().orElseThrow();
        assertNotNull(pendingBeforePause.intent());
        assertEquals("OPEN", pendingBeforePause.intent().path("offset").asText());
        assertEquals("NOTTRADED", pendingBeforePause.order().path("status").asText());
        ObjectNode cancelled = openOrder.deepCopy().put("status", "CANCELLED");
        when(gateway.order(SYMBOL, client)).thenReturn(openOrder.deepCopy());
        when(gateway.cancel(SYMBOL, client)).thenReturn(cancelled);
        stepResponse.get().withArray("intents").removeAll();
        service.poll();

        verify(gateway).cancel(SYMBOL, client);
        assertTrue(repository.orderEvents(OWNER).stream().anyMatch(event ->
                client.equals(event.clientOrderId()) && "CANCELLED_OR_TERMINAL".equals(event.status())
                        && event.message().contains("生命周期")));
        assertEquals("CANCELLED", repository.links(stored).stream()
                .filter(link -> client.equals(link.clientOrderId())).findFirst().orElseThrow()
                .order().path("status").asText());
    }

    @Test
    void acceptedButUnacknowledgedPendingEntryIsRetainedWithoutReplay() {
        JsonNode created = lifecycleService.createVersion(lifecycleVersionInput(), "operator");
        String versionId = created.at("/version/versionId").asText();
        transitionLifecycle(versionId, 0, "CANDIDATE", "unknown-candidate");
        transitionLifecycle(versionId, 1, "OBSERVING", "unknown-observing");
        ObjectNode request = input(SYMBOL).put("lifecycleVersionId", versionId);
        request.set("parameters", mapper.createObjectNode()
                .put("fast_window", 10).put("slow_window", 20));
        QuantLiveModels.SessionData started = service.start(OWNER, request);
        Session stored = repository.find(OWNER, started.sessionId()).orElseThrow();
        transitionLifecycle(versionId, 2, "PAUSED", "unknown-paused");
        assertFalse(lifecycleService.newRiskAllowed(OkxTradingEnvironment.DEMO, stored.sessionId()));

        String client = UUID.randomUUID().toString();
        ObjectNode intent = mapper.createObjectNode().put("clientOrderId", client)
                .put("instId", SYMBOL).put("offset", "OPEN").put("action", "PLACE")
                .put("direction", "LONG").put("type", "LIMIT").put("volume", 1).put("price", 59990);
        repository.own(stored, client, NOW.minusSeconds(1));
        repository.saveIntent(stored, client, intent);
        ObjectNode openOrder = mapper.createObjectNode().put("orderId", UUID.randomUUID().toString())
                .put("clientOrderId", client)
                .put("instId", SYMBOL).put("status", "NOTTRADED").put("offset", "OPEN")
                .put("direction", "LONG").put("marginMode", "isolated")
                .put("reduceOnly", false).put("volume", 1).put("traded", 0);
        when(gateway.order(SYMBOL, client)).thenReturn(openOrder);
        when(gateway.cancel(SYMBOL, client)).thenThrow(new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "OKX 撤单结果未知"));
        stepResponse.get().withArray("intents").removeAll();
        service.poll();

        verify(gateway, never()).place(any());
        assertTrue(repository.orderEvents(OWNER).stream().anyMatch(event ->
                client.equals(event.clientOrderId()) && "CANCEL_UNKNOWN".equals(event.status())
                        && event.message().contains("禁止重发入场")));
        assertTrue(repository.orderEvents(OWNER).stream().anyMatch(event ->
                client.equals(event.clientOrderId()) && "TIMEOUT".equals(event.status())));
    }

    @Test
    void concurrentPauseAndStartLeavesNoOpenRisk() throws Exception {
        JsonNode created = lifecycleService.createVersion(lifecycleVersionInput(), "operator");
        String versionId = created.at("/version/versionId").asText();
        transitionLifecycle(versionId, 0, "CANDIDATE", "race-pause-candidate");
        transitionLifecycle(versionId, 1, "OBSERVING", "race-pause-observing");
        var evidenceIds = mapper.createArrayNode();
        for (QuantStrategyLifecycle.EvidenceKind kind : QuantStrategyLifecycle.EvidenceKind.values()) {
            evidenceIds.add(seedEvidence(versionId, kind));
        }
        ObjectNode preview = mapper.createObjectNode().put("expectedRevision", 2)
                .put("targetState", "PAUSED").put("reason", "并发暂停测试。")
                .put("evidenceTaskId", "task-28-race");
        preview.set("evidenceIds", evidenceIds);
        String previewId = lifecycleService.previewTransition(versionId, preview, "operator")
                .path("previewId").asText();
        ObjectNode confirm = mapper.createObjectNode().put("requestId", "race-pause-confirm")
                .put("previewId", previewId).put("expectedRevision", 2)
                .put("targetState", "PAUSED").put("reason", "并发暂停测试。")
                .put("evidenceTaskId", "task-28-race");
        confirm.set("evidenceIds", evidenceIds);
        ObjectNode request = input(SYMBOL).put("lifecycleVersionId", versionId);
        request.set("parameters", mapper.createObjectNode()
                .put("fast_window", 10).put("slow_window", 20));

        var startLatch = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var startFuture = pool.submit(() -> {
                startLatch.await();
                try {
                    service.start(OWNER, request.deepCopy());
                    return "STARTED";
                } catch (ResponseStatusException exception) {
                    return exception.getStatusCode().toString();
                }
            });
            var pauseFuture = pool.submit(() -> {
                startLatch.await();
                try {
                    lifecycleService.confirmTransition(versionId, confirm.deepCopy(), "operator");
                    return "PAUSED";
                } catch (ResponseStatusException exception) {
                    return exception.getStatusCode().toString();
                }
            });
            startLatch.countDown();
            String startResult = startFuture.get(15, java.util.concurrent.TimeUnit.SECONDS);
            String pauseResult = pauseFuture.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue("PAUSED".equals(pauseResult) || pauseResult.contains("409"),
                    startResult + "/" + pauseResult);
            assertEquals("PAUSED", lifecycleService.detail(versionId)
                    .at("/lifecycle/state").asText());
            var bindings = jdbc.queryForList(
                    "SELECT session_id FROM quant_strategy_lifecycle_session WHERE version_id=?",
                    String.class, versionId);
            if ("STARTED".equals(startResult)) {
                assertFalse(bindings.isEmpty());
                assertFalse(lifecycleService.newRiskAllowed(OkxTradingEnvironment.DEMO,
                        bindings.getFirst()));
            } else {
                assertTrue(bindings.isEmpty());
                assertTrue(repository.sessions(OWNER).isEmpty());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void activeProtectionBlocksStartupAndOpeningButAllowsReduceOnlyCloseThroughPersistentTables() {
        repository.activateProtection(OWNER, "人工保护", mapper.createArrayNode().add(SYMBOL),
                "preview", "digest", "operator", false, mapper.createObjectNode(), NOW);
        var blockedStart = assertThrows(ResponseStatusException.class,
                () -> service.start(OWNER, input(SYMBOL)));
        assertEquals(HttpStatus.CONFLICT, blockedStart.getStatusCode());
        assertTrue(repository.sessions(OWNER).isEmpty());

        repository.resumeProtection(OWNER, "operator", mapper.createObjectNode(), NOW);
        QuantLiveModels.SessionData started = service.start(OWNER, input(SYMBOL));
        Session stored = repository.find(OWNER, started.sessionId()).orElseThrow();
        String filledClient = UUID.randomUUID().toString();
        repository.own(stored, filledClient, NOW);
        repository.saveOrder(stored, filledOrder(filledClient));
        snapshot.withArray("positions").addObject().put("instId", SYMBOL).put("marginMode", "isolated")
                .put("volume", 1).put("lastPrice", 60000);
        repository.activateProtection(OWNER, "再次保护", mapper.createArrayNode().add(SYMBOL),
                "preview-2", "digest-2", "operator", false, mapper.createObjectNode(), NOW);

        ObjectNode opening = intent("LONG", "OPEN", 59990);
        ObjectNode closing = intent("SHORT", "CLOSE", 60010);
        stepResponse.get().withArray("intents").add(opening).add(closing);
        service.poll();

        verify(gateway).place(argThat(order -> closing.path("clientOrderId").asText()
                .equals(order.path("clientOrderId").asText()) && order.path("exchangeReduceOnly").asBoolean()));
        verify(gateway, never()).place(argThat(order -> opening.path("clientOrderId").asText()
                .equals(order.path("clientOrderId").asText())));
        var events = repository.orderEvents(OWNER);
        assertTrue(events.stream().anyMatch(event -> opening.path("clientOrderId").asText()
                .equals(event.clientOrderId()) && "REJECTED".equals(event.status())));
        assertEquals("RUNNING", repository.find(OWNER, started.sessionId()).orElseThrow().status());
    }

    @Test
    void closePreviewRejectsChangedDigestThenConsumesOnceAndPersistsPartialFailure() {
        QuantLiveModels.SessionData first = service.start(OWNER, input(SYMBOL));
        QuantLiveModels.SessionData second = service.start(OWNER, input("ETH-USDT-SWAP"));
        QuantLiveService spied = spy(service);
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT, "单项状态冲突"))
                .when(spied).stopAndCloseInternal(OWNER, first.sessionId());
        var request = mapper.createObjectNode();
        request.putArray("sessionIds").add(first.sessionId()).add(second.sessionId());
        var preview = spied.previewCloseBatch(OWNER, request);
        String previewId = preview.path("previewId").asText();

        repository.update(first.sessionId(), "RECOVERING", "STOPPED", NOW.plusSeconds(1),
                "changed", mapper.createObjectNode(), LAST, null);
        request.put("previewId", previewId).put("confirmClose", true);
        assertEquals(HttpStatus.CONFLICT,
                assertThrows(ResponseStatusException.class, () -> spied.closeBatch(OWNER, request)).getStatusCode());

        repository.update(first.sessionId(), "RUNNING", "STOPPED", NOW.plusSeconds(2),
                "已恢复状态", mapper.createObjectNode(), LAST, null);
        ObjectNode result = spied.closeBatch(OWNER, request);
        assertEquals(1, result.path("accepted").size());
        assertEquals("REJECTED", result.path("items").get(0).path("status").asText());
        assertEquals("ACCEPTED", result.path("items").get(1).path("status").asText());
        assertEquals(result, spied.closeBatch(OWNER, request));
        var stored = repository.actionPreview(OWNER, previewId, "CLOSE").orElseThrow();
        assertNotNull(stored.consumedAt());
        assertEquals("REJECTED", stored.result().path("items").get(0).path("status").asText());
    }

    @Test
    void closePreviewSkipsAnExcludedEmptyStoppedInstance() {
        String sessionId = UUID.randomUUID().toString();
        repository.insert(new Session(sessionId, OWNER, "double-ma", "双均线策略", SYMBOL, "15m",
                mapper.createObjectNode(), BigDecimal.ONE, new BigDecimal("0.1"), "STOPPED", "STOPPED",
                NOW, NOW, null, null, "已停止", mapper.createObjectNode()));
        repository.update(sessionId, "STOPPED", "STOPPED", NOW, "已停止", mapper.createObjectNode(), null, null);
        QuantLiveService spied = spy(service);
        var request = mapper.createObjectNode();
        request.putArray("sessionIds").add(sessionId);
        var preview = spied.previewCloseBatch(OWNER, request);
        assertTrue(preview.path("items").get(0).path("excluded").asBoolean());

        request.put("previewId", preview.path("previewId").asText()).put("confirmClose", true);
        var result = spied.closeBatch(OWNER, request);

        assertEquals("REJECTED", result.path("items").get(0).path("status").asText());
        assertEquals(1, result.path("rejected").size());
        verify(spied, never()).stopAndCloseInternal(anyString(), eq(sessionId));
    }

    @Test
    void singlePreviewConfirmPersistsConsumptionAndCannotBeUsedByAnotherAccount() {
        QuantLiveModels.SessionData started = service.start(OWNER, input(SYMBOL));
        Session storedSession = repository.find(OWNER, started.sessionId()).orElseThrow();
        String client = UUID.randomUUID().toString();
        repository.own(storedSession, client, NOW.minusSeconds(30));
        repository.saveOrder(storedSession, mapper.createObjectNode().put("orderId", UUID.randomUUID().toString())
                .put("clientOrderId", client).put("instId", SYMBOL).put("direction", "LONG")
                .put("status", "ALLTRADED").put("volume", 1).put("traded", 1).put("offset", "OPEN")
                .put("reduceOnly", false).put("createdAt", NOW.toString()).put("updatedAt", NOW.toString()));
        snapshot.withArray("positions").addObject().put("instId", SYMBOL).put("marginMode", "isolated").put("volume", 1);
        ObjectNode request = mapper.createObjectNode();
        request.putArray("sessionIds").add(started.sessionId());
        ObjectNode preview = service.previewCloseBatch(OWNER, request);
        String previewId = preview.path("previewId").asText();
        assertEquals("SINGLE", preview.path("scope").asText());
        assertEquals("LONG", preview.path("items").get(0).path("direction").asText());
        request.put("previewId", previewId).put("confirmClose", true);

        String other = UUID.randomUUID().toString();
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.closeBatch(other, request)).getStatusCode());
        assertTrue(repository.actionPreview(other, previewId, "CLOSE").isEmpty());

        ObjectNode result = service.closeBatch(OWNER, request);
        assertEquals(1, result.path("accepted").size());
        assertEquals(result, service.closeBatch(OWNER, request));
        var stored = repository.actionPreview(OWNER, previewId, "CLOSE").orElseThrow();
        assertNotNull(stored.consumedAt());
        assertEquals("ACCEPTED", stored.result().path("items").get(0).path("status").asText());
        verify(gateway, never()).placeProtectiveClose(any());
    }

    private ObjectNode filledOrder(String client) {
        return mapper.createObjectNode().put("orderId", UUID.randomUUID().toString())
                .put("clientOrderId", client).put("instId", SYMBOL).put("direction", "LONG")
                .put("type", "LIMIT").put("status", "ALLTRADED").put("reduceOnly", false)
                .put("offset", "OPEN").put("price", 60000).put("averageFillPrice", 60000)
                .put("volume", 1).put("traded", 1).put("createdAt", NOW.toString())
                .put("updatedAt", NOW.toString());
    }

    private ObjectNode intent(String direction, String offset, int price) {
        return mapper.createObjectNode().put("commandId", UUID.randomUUID().toString())
                .put("clientOrderId", UUID.randomUUID().toString()).put("instId", SYMBOL)
                .put("action", "PLACE").put("direction", direction).put("offset", offset)
                .put("type", "LIMIT").put("volume", 1).put("price", price);
    }

    private ObjectNode input(String symbol) {
        return mapper.createObjectNode().put("templateId", "double-ma").put("instId", symbol)
                .put("bar", "15m").put("unitVolume", 1).put("priceTick", new BigDecimal("0.1"));
    }

    private ObjectNode lifecycleVersionInput() {
        ObjectNode criteria = mapper.createObjectNode()
                .put("requireResearch", true).put("requireOutsideSample", true)
                .put("requireCostStress", true).put("requireRiskPolicy", true)
                .put("requireCandidateReview", true).put("requireDemoRisk", true)
                .put("requireObservationMinimum", true).put("requireReconciliation", true)
                .put("livePromotionProhibited", true);
        ObjectNode body = mapper.createObjectNode().put("requestId", "risk-gate-create-001")
                .put("strategyKey", "risk-gate-double-ma").put("displayName", "风险门禁双均线")
                .put("templateId", "double-ma").put("instId", SYMBOL).put("bar", "15m")
                .put("evidenceTaskId", "task-28-risk-gate");
        body.set("parameters", mapper.createObjectNode().put("fast_window", 10)
                .put("slow_window", 20));
        body.set("admissionCriteria", criteria);
        return body;
    }

    private void transitionLifecycle(String versionId, long revision, String target,
                                     String requestPrefix) {
        var evidenceIds = mapper.createArrayNode();
        for (QuantStrategyLifecycle.EvidenceKind kind : QuantStrategyLifecycle.EvidenceKind.values()) {
            evidenceIds.add(seedEvidence(versionId, kind));
        }
        ObjectNode preview = mapper.createObjectNode().put("expectedRevision", revision)
                .put("targetState", target)
                .put("reason", "风险门禁场景转换至 " + target + "。")
                .put("evidenceTaskId", "task-28-risk-gate");
        preview.set("evidenceIds", evidenceIds);
        String previewId = lifecycleService.previewTransition(versionId, preview, "operator")
                .path("previewId").asText();
        ObjectNode confirm = mapper.createObjectNode().put("requestId", requestPrefix)
                .put("previewId", previewId).put("expectedRevision", revision)
                .put("targetState", target)
                .put("reason", "风险门禁场景转换至 " + target + "。")
                .put("evidenceTaskId", "task-28-risk-gate");
        confirm.set("evidenceIds", evidenceIds);
        lifecycleService.confirmTransition(versionId, confirm, "operator");
    }

    private ObjectNode seedEvidence(String versionId, QuantStrategyLifecycle.EvidenceKind kind) {
        QuantStrategyLifecycleRepository repository = new QuantStrategyLifecycleRepository(jdbc);
        var existing = repository.evidenceForVersion(versionId).stream()
                .filter(row -> kind.name().equals(row.kind())).findFirst();
        var version = repository.version(versionId).orElseThrow();
        long now = NOW.toEpochMilli();
        QuantStrategyLifecycleRepository.EvidenceRow row;
        if (existing.isPresent()) {
            row = existing.get();
        } else {
            ObjectNode snapshot = mapper.createObjectNode().put("fixture", kind.name())
                    .put("versionId", versionId).put("digest", "a".repeat(64));
            ObjectNode payload = mapper.createObjectNode().put("fixture", true)
                    .put("serverResolved", true).put("verdict", "PASSED");
            String evidenceId = UUID.randomUUID().toString();
            try {
                row = new QuantStrategyLifecycleRepository.EvidenceRow(
                        evidenceId, versionId, kind.name(), "FIXTURE_TEST",
                        "fixture-" + evidenceId, "v1", OWNER, "", version.templateId(),
                        version.instId(), version.bar(),
                        QuantIncomeAttribution.parametersDigest(
                                mapper.readTree(version.parametersJson()), mapper),
                        version.strategyDigest(), "f".repeat(64), snapshot.toString(), "PASSED",
                        now, now + 86_400_000L, payload.toString(), "", "operator", now);
            } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
                throw new IllegalStateException(exception);
            }
            row = new QuantStrategyLifecycleRepository.EvidenceRow(
                    row.evidenceId(), row.versionId(), row.kind(), row.sourceType(),
                    row.sourceId(), row.sourceVersion(), row.accountId(), row.sessionId(),
                    row.templateId(), row.instId(), row.bar(), row.parametersDigest(),
                    row.strategyDigest(), row.dataSnapshotDigest(), row.dataSnapshotJson(),
                    row.verdict(), row.issuedAtMs(), row.expiresAtMs(), row.payloadJson(),
                    lifecycleService.evidenceDigest(row), row.createdBy(), row.createdAtMs());
            repository.insertEvidence(row);
        }
        return mapper.createObjectNode().put("kind", kind.name()).put("evidenceId", row.evidenceId());
    }

    private ObjectNode response() {
        ObjectNode result = mapper.createObjectNode().put("status", "RUNNING");
        result.putArray("intents");
        result.putObject("runtime").putObject("variables").put("pos", 0);
        return result;
    }

    private Clock serviceClock() {
        return new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return NOW; }
        };
    }
}
