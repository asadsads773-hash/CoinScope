package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class QuantEmergencyServiceTest {
    private static final String OWNER = "1a027754-7359-4d35-8dd4-c33579c6e501";
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-12-18T05:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;
    private final ReentrantLock lock = new ReentrantLock();
    private final MutableClock clock = new MutableClock(NOW);
    private QuantLiveRepository repository;
    private QuantLiveService live;
    private OKXDemoGateway gateway;
    private QuantEmergencyService emergency;
    private String sessionId;
    private String openingClient;
    private String reduceClient;
    private String manualClient;
    private ObjectNode snapshot;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:emergency-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        var schema = new QuantLiveSchema(jdbc);
        schema.initialize();
        for (String table : List.of("quant_live_control", "quant_live_action_preview", "quant_live_order_event",
                "quant_live_order", "quant_live_session")) {
            jdbc.execute("DELETE FROM " + table);
        }
        repository = new QuantLiveRepository(jdbc, mapper, schema);
        live = mock(QuantLiveService.class);
        gateway = mock(OKXDemoGateway.class);
        when(live.executionLock()).thenReturn(lock);
        emergency = new QuantEmergencyService(live, repository, gateway, mapper,
                OkxTradingEnvironment.DEMO, clock);
        sessionId = UUID.randomUUID().toString();
        repository.insert(sessionModel());
        openingClient = UUID.randomUUID().toString();
        reduceClient = UUID.randomUUID().toString();
        manualClient = UUID.randomUUID().toString();
        repository.own(sessionModel(), openingClient, NOW);
        repository.own(sessionModel(), reduceClient, NOW);
        ObjectNode opening = order(openingClient, "open-1", false);
        ObjectNode reduce = order(reduceClient, "reduce-1", true);
        repository.saveOrder(sessionModel(), opening);
        repository.saveOrder(sessionModel(), reduce);
        snapshot = mapper.createObjectNode();
        snapshot.putObject("connection").put("connected", true).put("environment", "DEMO");
        snapshot.putObject("account").put("equity", 200).put("available", 150);
        snapshot.putArray("positions").addObject().put("instId", SYMBOL).put("volume", 2)
                .put("lastPrice", 100).put("marginMode", "isolated");
        snapshot.putArray("orders").add(opening.deepCopy()).add(reduce.deepCopy())
                .add(order(manualClient, "manual-1", false));
        snapshot.putArray("trades");
        var check = new QuantLiveModels.ReconciliationData("MATCHED", BigDecimal.valueOf(2),
                BigDecimal.valueOf(2), BigDecimal.ZERO, "一致", NOW, false, "ACCOUNT_INSTRUMENT",
                BigDecimal.valueOf(2), false);
        var session = new QuantLiveModels.SessionData(sessionId, "double-ma", "双均线", SYMBOL, "4H",
                mapper.createObjectNode(), BigDecimal.ONE, new BigDecimal("0.1"), "RUNNING",
                NOW.minusSeconds(300), NOW.minusSeconds(5), NOW.minusSeconds(300), NOW.minusSeconds(5),
                "运行中", mapper.createObjectNode(), mapper.getNodeFactory().numberNode(2),
                mapper.createArrayNode(), List.of(opening, reduce),
                mapper.createArrayNode(), check);
        when(live.state(OWNER)).thenReturn(new QuantLiveModels.State(List.of(session), snapshot, snapshot,
                snapshot.path("connection"), List.of(), 5, NOW));
    }

    @Test
    void previewAndConfirmCancelOnlyOwnedOpeningOrdersAndPersistLatch() {
        var preview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "行情断连"));
        assertEquals("DEMO", preview.path("environment").asText());
        assertEquals(1, preview.path("openingOrders").size());
        assertEquals(openingClient, preview.path("openingOrders").get(0).path("clientOrderId").asText());
        assertEquals(1, preview.path("reduceOnlyOrders").size());
        assertEquals(reduceClient, preview.path("reduceOnlyOrders").get(0).path("clientOrderId").asText());
        assertEquals(1, preview.path("manualOrdersExcluded").size());
        assertEquals(2, preview.path("affectedSessions").get(0).path("managedPosition").asInt());
        String previewId = preview.path("previewId").asText();

        ObjectNode cancelled = order(openingClient, "open-1", false).put("status", "CANCELLED");
        when(gateway.cancel(SYMBOL, openingClient)).thenAnswer(invocation -> {
            QuantLiveRepository.ProtectionState latch = repository.protection(OWNER);
            assertTrue(latch.active());
            assertTrue(latch.pendingReconcile());
            assertEquals("operator", latch.triggeredBy());
            assertEquals(previewId, latch.previewId());
            assertNull(latch.lastResult());
            return cancelled;
        });
        var result = emergency.confirm(OWNER, mapper.createObjectNode().put("previewId", previewId)
                .put("reason", "行情断连").put("confirm", true), "operator");

        assertTrue(result.path("active").asBoolean());
        assertTrue(result.path("reduceOnlyAllowed").asBoolean());
        assertFalse(result.path("pendingReconcile").asBoolean());
        assertEquals(1, result.path("cancellations").size());
        assertEquals("CANCELLED", result.path("cancellations").get(0).path("status").asText());
        verify(gateway).cancel(SYMBOL, openingClient);
        verify(gateway, never()).cancel(SYMBOL, reduceClient);
        verify(gateway, never()).cancel(SYMBOL, manualClient);
        var stored = repository.protection(OWNER);
        assertTrue(stored.active());
        assertFalse(stored.pendingReconcile());
        assertEquals("行情断连", stored.reason());
        assertEquals("operator", stored.triggeredBy());
        assertEquals("PROTECTION_ACTIVE", repository.unresolvedAlerts(OWNER).getFirst().code());

        var restarted = new QuantEmergencyService(live, repository, gateway, mapper,
                OkxTradingEnvironment.DEMO, clock);
        assertTrue(restarted.status(OWNER).path("active").asBoolean());
        assertEquals(0, restarted.status(OWNER).path("pendingReconciliation").size());
        var retried = emergency.confirm(OWNER, mapper.createObjectNode().put("previewId", previewId)
                .put("reason", "行情断连").put("confirm", true), "operator");
        assertEquals(result, retried);
        verify(gateway, times(1)).cancel(anyString(), anyString());
    }

    @Test
    void priceRefreshDoesNotBlockConfirmAndScopeOrderingIsNormalized() {
        ObjectNode request = mapper.createObjectNode().put("reason", "价格刷新");
        request.putArray("instIds").add("eth-usdt-swap").add("btc-usdt-swap").add("BTC-USDT-SWAP");
        var preview = emergency.preview(OWNER, request);
        List<String> scopes = new ArrayList<>();
        preview.path("scope").forEach(value -> scopes.add(value.asText()));
        assertEquals(List.of("BTC-USDT-SWAP", "ETH-USDT-SWAP"), scopes);

        ObjectNode refreshedOpening = order(openingClient, "open-1", false)
                .put("price", new BigDecimal("100.01")).put("updatedAt", NOW.plusSeconds(2).toString());
        repository.saveOrder(sessionModel(), refreshedOpening);
        ((ObjectNode) snapshot.withArray("orders").get(0))
                .put("price", new BigDecimal("100.01")).put("updatedAt", NOW.plusSeconds(2).toString());
        ((ObjectNode) snapshot.withArray("orders").get(2))
                .put("price", new BigDecimal("101.25")).put("updatedAt", NOW.plusSeconds(3).toString());
        snapshot.withObject("account").put("equity", new BigDecimal("203.25"))
                .put("available", new BigDecimal("153.25"));
        ((ObjectNode) snapshot.withArray("positions").get(0))
                .put("lastPrice", new BigDecimal("100.01"))
                .put("unrealizedPnl", new BigDecimal("3.25"))
                .put("quoteTime", NOW.plusSeconds(3).toString());
        when(gateway.cancel(SYMBOL, openingClient))
                .thenReturn(order(openingClient, "open-1", false).put("status", "CANCELLED"));

        var result = emergency.confirm(OWNER, mapper.createObjectNode()
                .put("previewId", preview.path("previewId").asText()).put("reason", "价格刷新")
                .put("confirm", true), "operator");

        assertTrue(result.path("active").asBoolean());
        assertFalse(result.path("pendingReconcile").asBoolean());
        assertTrue(repository.protection(OWNER).active());
        verify(gateway).cancel(SYMBOL, openingClient);
        verify(gateway, never()).cancel(SYMBOL, reduceClient);
        verify(gateway, never()).cancel(SYMBOL, manualClient);
    }

    @Test
    void materialOrderChangesStillRequireFreshPreview() {
        var directionPreview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "方向变化"));
        ((ObjectNode) snapshot.withArray("positions").get(0)).put("lastPrice", new BigDecimal("100.02"))
                .put("unrealizedPnl", new BigDecimal("4.5"));
        snapshot.withObject("account").put("equity", new BigDecimal("204.5"));
        repository.saveOrder(sessionModel(), order(openingClient, "open-1", false).put("direction", "SHORT"));
        var directionChanged = assertThrows(ResponseStatusException.class, () -> emergency.confirm(OWNER,
                mapper.createObjectNode().put("previewId", directionPreview.path("previewId").asText())
                        .put("reason", "方向变化").put("confirm", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, directionChanged.getStatusCode());
        assertFalse(repository.protection(OWNER).active());
        verify(gateway, never()).cancel(anyString(), anyString());
        repository.saveOrder(sessionModel(), order(openingClient, "open-1", false));

        var identityPreview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "标识变化"));
        repository.saveOrder(sessionModel(), order(openingClient, "open-2", false));
        var identityChanged = assertThrows(ResponseStatusException.class, () -> emergency.confirm(OWNER,
                mapper.createObjectNode().put("previewId", identityPreview.path("previewId").asText())
                        .put("reason", "标识变化").put("confirm", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, identityChanged.getStatusCode());
        assertFalse(repository.protection(OWNER).active());
        repository.saveOrder(sessionModel(), order(openingClient, "open-1", false));

        var ownershipPreview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "归属变化"));
        repository.own(sessionModel(), manualClient, NOW.plusSeconds(1));
        var ownershipChanged = assertThrows(ResponseStatusException.class, () -> emergency.confirm(OWNER,
                mapper.createObjectNode().put("previewId", ownershipPreview.path("previewId").asText())
                        .put("reason", "归属变化").put("confirm", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, ownershipChanged.getStatusCode());
        assertFalse(repository.protection(OWNER).active());
        verify(gateway, never()).cancel(anyString(), anyString());
    }

    @Test
    void environmentAndAccountChangesStillRequireCurrentOwnerPreview() {
        var preview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "上下文变化"));
        var real = new QuantEmergencyService(live, repository, gateway, mapper,
                OkxTradingEnvironment.REAL, clock);
        var environmentChanged = assertThrows(ResponseStatusException.class, () -> real.confirm(OWNER,
                mapper.createObjectNode().put("previewId", preview.path("previewId").asText())
                        .put("reason", "上下文变化").put("confirm", true).put("confirmReal", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, environmentChanged.getStatusCode());
        var accountChanged = assertThrows(ResponseStatusException.class, () -> emergency.confirm(
                UUID.randomUUID().toString(), mapper.createObjectNode()
                        .put("previewId", preview.path("previewId").asText())
                        .put("reason", "上下文变化").put("confirm", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, accountChanged.getStatusCode());
        assertFalse(repository.protection(OWNER).active());
        verify(gateway, never()).cancel(anyString(), anyString());
    }

    @Test
    void expiredPreviewCannotLatchOrCancel() {
        var preview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "过期预览"));
        clock.advance(Duration.ofSeconds(121));
        var expired = assertThrows(ResponseStatusException.class, () -> emergency.confirm(OWNER,
                mapper.createObjectNode().put("previewId", preview.path("previewId").asText())
                        .put("reason", "过期预览").put("confirm", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, expired.getStatusCode());
        assertFalse(repository.protection(OWNER).active());
        verify(gateway, never()).cancel(anyString(), anyString());
    }

    @Test
    void failedCancellationStaysPendingAndResumeRequiresConfirmedRecheck() {
        var preview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "对账异常"));
        String previewId = preview.path("previewId").asText();
        ObjectNode stillOpen = order(openingClient, "open-1", false);
        when(gateway.cancel(SYMBOL, openingClient)).thenReturn(stillOpen).thenReturn(stillOpen)
                .thenReturn(order(openingClient, "open-1", false).put("status", "CANCELLED"));
        var confirmed = emergency.confirm(OWNER, mapper.createObjectNode().put("previewId", previewId)
                .put("reason", "对账异常").put("confirm", true), "operator");
        assertTrue(confirmed.path("pendingReconcile").asBoolean());
        assertEquals(1, confirmed.path("pendingReconciliation").size());
        assertTrue(repository.protection(OWNER).pendingReconcile());

        var blocked = assertThrows(ResponseStatusException.class, () -> emergency.resume(OWNER,
                mapper.createObjectNode().put("confirmResume", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, blocked.getStatusCode());
        assertTrue(repository.protection(OWNER).active());
        assertTrue(blocked.getReason().contains(openingClient));

        var resumed = emergency.resume(OWNER, mapper.createObjectNode().put("confirmResume", true), "operator");
        assertFalse(resumed.path("active").asBoolean());
        assertEquals("operator", resumed.path("resumedBy").asText());
        assertEquals(0, resumed.path("pendingReconciliation").size());
        assertFalse(repository.protection(OWNER).active());
        assertTrue(repository.unresolvedAlerts(OWNER).isEmpty());
        verify(gateway, times(3)).cancel(SYMBOL, openingClient);
    }

    @Test
    void ownedAttemptWithoutReceiptIsIncludedAsUnconfirmedOpeningAndPendingIsReconstructable() {
        String uncertain = UUID.randomUUID().toString();
        repository.own(sessionModel(), uncertain, NOW);

        var preview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "回执未确认"));
        assertTrue(preview.path("openingOrders").findValuesAsText("clientOrderId").contains(uncertain));
        assertFalse(preview.path("manualOrdersExcluded").findValuesAsText("clientOrderId").contains(uncertain));
        String previewId = preview.path("previewId").asText();
        when(gateway.cancel(SYMBOL, openingClient))
                .thenReturn(order(openingClient, "open-1", false).put("status", "CANCELLED"));
        when(gateway.cancel(SYMBOL, uncertain))
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "not found"));

        var confirmed = emergency.confirm(OWNER, mapper.createObjectNode().put("previewId", previewId)
                .put("reason", "回执未确认").put("confirm", true), "operator");
        assertTrue(confirmed.path("pendingReconcile").asBoolean());
        assertEquals(uncertain, confirmed.path("pendingReconciliation").get(0).path("clientOrderId").asText());
        assertEquals(uncertain, emergency.status(OWNER).path("pendingReconciliation").get(0)
                .path("clientOrderId").asText());

        repository.activateProtection(OWNER, "进程中断", mapper.createArrayNode().add(SYMBOL), "crash",
                "digest", "operator", true, null, NOW);
        var restarted = new QuantEmergencyService(live, repository, gateway, mapper,
                OkxTradingEnvironment.DEMO, clock);
        var reconstructed = restarted.status(OWNER).path("pendingReconciliation");
        assertEquals(1, reconstructed.size());
        assertEquals(uncertain, reconstructed.get(0).path("clientOrderId").asText());
        assertEquals("PENDING_RECONCILIATION", reconstructed.get(0).path("status").asText());

        when(gateway.order(SYMBOL, uncertain))
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "not found"))
                .thenReturn(order(uncertain, "uncertain-1", false).put("status", "CANCELLED"));
        clock.advance(Duration.ofSeconds(11));
        var stillBlocked = assertThrows(ResponseStatusException.class, () -> restarted.resume(OWNER,
                mapper.createObjectNode().put("confirmResume", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, stillBlocked.getStatusCode());
        assertTrue(stillBlocked.getReason().contains(uncertain));
        assertTrue(repository.protection(OWNER).active());
        assertTrue(repository.protection(OWNER).pendingReconcile());
        assertEquals(1, restarted.status(OWNER).path("pendingReconciliation").size());

        var resumed = restarted.resume(OWNER, mapper.createObjectNode().put("confirmResume", true), "operator");
        assertFalse(resumed.path("active").asBoolean());
        assertFalse(repository.protection(OWNER).pendingReconcile());
        var reconciled = repository.accountOwned(OWNER).stream()
                .filter(item -> uncertain.equals(item.clientOrderId())).findFirst().orElseThrow();
        assertEquals("CANCELLED", reconciled.order().path("status").asText());
        verify(gateway, times(2)).order(SYMBOL, uncertain);
    }

    @Test
    void cancelNotFoundBeyondGraceSurvivesRestartUntilTerminalReconciliation() {
        when(gateway.cancel(SYMBOL, openingClient))
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "not found"))
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "still not found"))
                .thenReturn(order(openingClient, "open-1", false).put("status", "CANCELLED"));
        var preview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "撤单查无"));
        var confirmed = emergency.confirm(OWNER, mapper.createObjectNode()
                .put("previewId", preview.path("previewId").asText()).put("reason", "撤单查无")
                .put("confirm", true), "operator");
        assertTrue(confirmed.path("pendingReconcile").asBoolean());
        assertTrue(repository.protection(OWNER).active());
        assertTrue(repository.protection(OWNER).pendingReconcile());

        clock.advance(Duration.ofSeconds(11));
        var restarted = new QuantEmergencyService(live, repository, gateway, mapper,
                OkxTradingEnvironment.DEMO, clock);
        assertEquals(1, restarted.status(OWNER).path("pendingReconciliation").size());
        var blocked = assertThrows(ResponseStatusException.class, () -> restarted.resume(OWNER,
                mapper.createObjectNode().put("confirmResume", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, blocked.getStatusCode());
        assertTrue(blocked.getReason().contains(openingClient));
        assertTrue(repository.protection(OWNER).active());
        assertTrue(repository.protection(OWNER).pendingReconcile());

        var resumed = restarted.resume(OWNER, mapper.createObjectNode().put("confirmResume", true), "operator");
        assertFalse(resumed.path("active").asBoolean());
        assertFalse(repository.protection(OWNER).pendingReconcile());
        assertTrue(repository.unresolvedAlerts(OWNER).isEmpty());
        verify(gateway, times(3)).cancel(SYMBOL, openingClient);
    }

    @Test
    void filledOpeningOrderDoesNotSilentlyReleaseProtection() {
        when(gateway.cancel(SYMBOL, openingClient))
                .thenReturn(order(openingClient, "open-1", false).put("status", "ALLTRADED"))
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "not queried"))
                .thenReturn(order(openingClient, "open-1", false).put("status", "CANCELLED"));
        var preview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "成交终态"));
        var confirmed = emergency.confirm(OWNER, mapper.createObjectNode()
                .put("previewId", preview.path("previewId").asText()).put("reason", "成交终态")
                .put("confirm", true), "operator");

        assertTrue(confirmed.path("pendingReconcile").asBoolean());
        assertTrue(repository.protection(OWNER).active());
        assertTrue(repository.protection(OWNER).pendingReconcile());
        var blocked = assertThrows(ResponseStatusException.class, () -> emergency.resume(OWNER,
                mapper.createObjectNode().put("confirmResume", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, blocked.getStatusCode());
        assertTrue(repository.protection(OWNER).active());

        var resumed = emergency.resume(OWNER, mapper.createObjectNode().put("confirmResume", true), "operator");
        assertFalse(resumed.path("active").asBoolean());
        assertFalse(repository.protection(OWNER).pendingReconcile());
        verify(gateway, times(3)).cancel(SYMBOL, openingClient);
    }

    @Test
    void historicalCloseOffsetWithoutReduceFlagRemainsProtectedFromCancellation() {
        ObjectNode historicalReduce = order(reduceClient, "reduce-1", false).put("offset", "CLOSE");
        repository.saveOrder(sessionModel(), historicalReduce);
        ((ObjectNode) snapshot.withArray("orders").get(1)).put("reduceOnly", false).put("offset", "CLOSE");
        var preview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "历史减仓单"));

        assertTrue(preview.path("reduceOnlyOrders").findValuesAsText("clientOrderId").contains(reduceClient));
        assertFalse(preview.path("openingOrders").findValuesAsText("clientOrderId").contains(reduceClient));
        String previewId = preview.path("previewId").asText();
        when(gateway.cancel(SYMBOL, openingClient))
                .thenReturn(order(openingClient, "open-1", false).put("status", "CANCELLED"));
        emergency.confirm(OWNER, mapper.createObjectNode().put("previewId", previewId)
                .put("reason", "历史减仓单").put("confirm", true), "operator");
        verify(gateway, never()).cancel(SYMBOL, reduceClient);
    }

    @Test
    void previewRejectsChangedStateAndRealConfirmationIsSeparate() {
        var preview = emergency.preview(OWNER, mapper.createObjectNode().put("reason", "人工保护"));
        ((ObjectNode) snapshot.withArray("positions").get(0)).put("volume", 1);
        var changed = assertThrows(ResponseStatusException.class, () -> emergency.confirm(OWNER,
                mapper.createObjectNode().put("previewId", preview.path("previewId").asText())
                        .put("reason", "人工保护").put("confirm", true), "operator"));
        assertEquals(HttpStatus.CONFLICT, changed.getStatusCode());
        assertFalse(repository.protection(OWNER).active());
        verify(gateway, never()).cancel(anyString(), anyString());

        var real = new QuantEmergencyService(live, repository, gateway, mapper,
                OkxTradingEnvironment.REAL, clock);
        var missing = assertThrows(ResponseStatusException.class, () -> real.confirm(OWNER,
                mapper.createObjectNode().put("previewId", preview.path("previewId").asText())
                        .put("reason", "人工保护").put("confirm", true), "operator"));
        assertEquals(HttpStatus.BAD_REQUEST, missing.getStatusCode());
        var missingResume = assertThrows(ResponseStatusException.class, () -> real.resume(OWNER,
                mapper.createObjectNode().put("confirmResume", true), "operator"));
        assertEquals(HttpStatus.BAD_REQUEST, missingResume.getStatusCode());
    }

    private ObjectNode order(String client, String orderId, boolean reduceOnly) {
        return mapper.createObjectNode().put("orderId", orderId).put("clientOrderId", client)
                .put("instId", SYMBOL).put("direction", reduceOnly ? "SHORT" : "LONG")
                .put("type", "LIMIT").put("status", "NOTTRADED").put("price", 100)
                .put("volume", 1).put("traded", 0).put("reduceOnly", reduceOnly)
                .put("offset", reduceOnly ? "CLOSE" : "OPEN").put("createdAt", NOW.toString())
                .put("updatedAt", NOW.toString());
    }

    private QuantLiveModels.Session sessionModel() {
        return new QuantLiveModels.Session(sessionId, OWNER, "double-ma", "双均线", SYMBOL, "4H",
                mapper.createObjectNode(), BigDecimal.ONE, new BigDecimal("0.1"), "RUNNING", "STOPPED",
                NOW.minusSeconds(300), NOW, NOW.minusSeconds(300), NOW, "运行中", mapper.createObjectNode());
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
