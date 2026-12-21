package com.stockvision.quant;

import static com.stockvision.quant.QuantLiveModels.Session;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** In-memory durable-order ledger fixtures; no HTTP, Spring context, account or exchange calls. */
class QuantLivePortfolioTest {
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-10-18T08:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<Session> sessions = new ArrayList<>();
    private final Map<String, Map<String, QuantLiveRepository.Owned>> ledger = new LinkedHashMap<>();
    private QuantLiveRepository repository;
    private OKXDemoGateway gateway;
    private QuantLivePortfolio portfolio;

    @BeforeEach void setUp() {
        repository = mock(QuantLiveRepository.class);
        gateway = mock(OKXDemoGateway.class);
        portfolio = new QuantLivePortfolio(repository, gateway, mapper, Clock.fixed(NOW, ZoneOffset.UTC));
        when(repository.instrumentSessions(anyString())).thenAnswer(call -> sessions.stream()
                .filter(session -> session.instId().equals(call.getArgument(0))).toList());
        when(repository.links(any())).thenAnswer(call -> List.copyOf(entries(call.getArgument(0)).values()));
        when(repository.owns(any(), anyString())).thenAnswer(call -> entries(call.getArgument(0)).containsKey(call.getArgument(1)));
        doAnswer(call -> {
            Session session = call.getArgument(0);
            JsonNode order = call.getArgument(1);
            String client = order.path("clientOrderId").asText();
            QuantLiveRepository.Owned before = entries(session).get(client);
            assertNotNull(before, "Only previously owned client IDs may update a strategy ledger");
            entries(session).put(client, new QuantLiveRepository.Owned(client, order.deepCopy(),
                    before.lastAttemptAt(), before.intent()));
            return null;
        }).when(repository).saveOrder(any(), any());
        doAnswer(call -> {
            Session session = call.getArgument(0);
            String client = call.getArgument(1);
            JsonNode intent = call.getArgument(2);
            QuantLiveRepository.Owned before = entries(session).get(client);
            assertNotNull(before, "The service owns an intent before routing it");
            entries(session).put(client, new QuantLiveRepository.Owned(client, before.order(), before.lastAttemptAt(),
                    before.intent() == null ? intent.deepCopy() : before.intent()));
            return null;
        }).when(repository).saveIntent(any(), anyString(), any());
        when(gateway.pendingOrders(SYMBOL)).thenAnswer(call -> mapper.createArrayNode());
        when(gateway.order(eq(SYMBOL), anyString())).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "Fixture order not found"));
    }

    @Test void demoHedgeLegsReconcileIndependentlyEvenWhenNetIsZero() {
        Session a=session("a","RUNNING"), b=session("b","RUNNING");
        own(a,order("long","LONG","1","1","ALLTRADED").put("posSide","long"),null);
        ObjectNode raw=snapshot("1");
        raw.putObject("connection").put("environment","DEMO").put("posMode","long_short_mode");
        ((ObjectNode)raw.path("positions").get(0)).put("posSide","long");
        var before=portfolio.refresh(SYMBOL,raw);
        assertEquals("short",route(b,intent("short","SHORT","OPEN","1"),before).path("posSide").asText());
        assertConflict(()->portfolio.route(a,intent("reverse","SHORT","OPEN","1"),before));
        own(b,order("short","SHORT","1","1","ALLTRADED").put("posSide","short"),null);
        ((ArrayNode)raw.path("positions")).addObject().put("instId",SYMBOL).put("posSide","short")
                .put("marginMode","isolated").put("volume",-1);
        var book=portfolio.refresh(SYMBOL,raw);
        portfolio.requireManaged(book,true);
        assertFalse(book.exchangeFlat());
        decimal("0",book.actual());
        assertEquals("long",route(a,intent("close-a","SHORT","CLOSE","1"),book).path("posSide").asText());
        assertEquals("short",route(b,intent("close-b","LONG","CLOSE","1"),book).path("posSide").asText());
        ((ObjectNode)raw.path("positions").get(0)).put("volume",2);
        ((ObjectNode)raw.path("positions").get(1)).put("volume",-2);
        var changed=portfolio.refresh(SYMBOL,raw);
        assertTrue(changed.mismatch());
        assertConflict(()->portfolio.requireManaged(changed,true));
    }

    @Test void realNetModeBlocksOppositeOpenButAllowsReduceOnlyExit() {
        var real = new QuantLivePortfolio(repository, gateway, mapper, Clock.systemUTC(), OkxTradingEnvironment.REAL);
        Session a = session("owner-a", "RUNNING");
        own(a, order("open", "LONG", "1", "1", "ALLTRADED"), null);
        var book = real.refresh(SYMBOL, snapshot("1"));
        assertTrue(real.conflictsWithOpening(book, intent("short", "SHORT", "OPEN", "1")));
        assertFalse(real.conflictsWithOpening(book, intent("exit", "SHORT", "CLOSE", "1")));
        assertFalse(real.conflictsWithOpening(book, intent("add", "LONG", "OPEN", "1")));
    }

    @Test void offsettingFillsAcrossOwnersKeepSeparatePositionsOrdersAndTrades() {
        Session a = session("owner-a", "RUNNING"), b = session("owner-b", "RUNNING");
        ObjectNode aOrder = order("a-open", "LONG", "1", "1", "ALLTRADED");
        ObjectNode bOrder = order("b-open", "SHORT", "1", "1", "ALLTRADED");
        own(a, aOrder, null); own(b, bOrder, null);
        ObjectNode raw = snapshot("0", aOrder, bOrder);
        raw.withArray("trades").addObject().put("clientOrderId", "a-open").put("tradeId", "a-fill");
        raw.withArray("trades").addObject().put("clientOrderId", "b-open").put("tradeId", "b-fill");
        var book = portfolio.refresh(SYMBOL, raw);
        decimal("0", book.managed()); decimal("0", book.difference());
        decimal("1", book.own(a)); decimal("-1", book.own(b));
        ObjectNode projectedA = portfolio.project(a, book), projectedB = portfolio.project(b, book);
        decimal("1", projectedA.path("positions").get(0).path("volume").decimalValue());
        decimal("-1", projectedB.path("positions").get(0).path("volume").decimalValue());
        assertEquals(List.of("a-open"), clients(projectedA.path("orders")));
        assertEquals(List.of("b-open"), clients(projectedB.path("orders")));
        assertEquals("a-fill", projectedA.path("trades").get(0).path("tradeId").asText());
        assertEquals("b-fill", projectedB.path("trades").get(0).path("tradeId").asText());
        assertConflict(() -> portfolio.requireManaged(book, true));
        assertNotEquals(a.accountId(), b.accountId());
    }

    @Test void externalQuarterContractDifferenceRemainsVisibleAndPreventsAnotherStart() {
        Session a = session("owner-a", "RUNNING"), b = session("owner-b", "RUNNING");
        own(a, order("a-open", "LONG", "1", "1", "ALLTRADED"), null);
        own(b, order("b-open", "SHORT", "1", "1", "ALLTRADED"), null);
        var book = portfolio.refresh(SYMBOL, snapshot("0.25"));
        decimal("0.25", book.difference());
        decimal("1.25", portfolio.project(a, book).path("positions").get(0).path("volume").decimalValue());
        decimal("-0.75", portfolio.project(b, book).path("positions").get(0).path("volume").decimalValue());
        assertConflict(() -> portfolio.requireManaged(book, true));
        assertThrows(com.stockvision.common.TransientReadException.class, () -> portfolio.requireManaged(book, false));
        decimal("1", portfolio.position(a)); decimal("-1", portfolio.position(b));
    }

    @Test void manualOrdersWithoutClientIdsRemainDistinctAndBlockStrategies() {
        ObjectNode pending = order("", "LONG", "1", "0", "NOTTRADED").put("orderId", "manual-pending");
        ObjectNode partial = order("", "SHORT", "1", "0.25", "PARTTRADED").put("orderId", "manual-partial");
        ObjectNode filled = order("", "LONG", "2", "2", "ALLTRADED").put("orderId", "manual-filled");
        when(gateway.pendingOrders(SYMBOL)).thenReturn(mapper.createArrayNode().add(pending).add(partial));
        var book = portfolio.refresh(SYMBOL, snapshot("0", pending, filled));
        assertEquals(3, book.snapshot().path("orders").size());
        assertConflict(() -> portfolio.requireManaged(book, true));
        assertThrows(com.stockvision.common.TransientReadException.class, () -> portfolio.requireManaged(book, false));
        verify(repository, never()).saveOrder(any(), any());
    }

    @Test void needsReconciliationOrderBlocksStrategiesInsteadOfBecomingAnEmptyOrderList() {
        ObjectNode conflict = order("unresolved-client", "LONG", "1", "0", "NEEDS_RECONCILIATION")
                .put("orderId", "conflict-order").put("conflictReason", "CONTRADICTORY_ORDER_STATE");
        var book = portfolio.refresh(SYMBOL, snapshot("0", conflict));

        assertTrue(book.hasOpenOrders());
        assertTrue(book.hasReconciliation());
        assertConflict(() -> portfolio.requireManaged(book, true));
        assertThrows(com.stockvision.common.TransientReadException.class,
                () -> portfolio.requireManaged(book, false));
    }

    @Test void reusedExternalClientIdCannotHideAnotherExchangeOrder() {
        ObjectNode pending = order("manual-reused", "LONG", "1", "0", "NOTTRADED").put("orderId", "manual-new");
        ObjectNode filled = order("manual-reused", "LONG", "2", "2", "ALLTRADED").put("orderId", "manual-old");
        when(gateway.pendingOrders(SYMBOL)).thenReturn(mapper.createArrayNode().add(pending));
        var book = portfolio.refresh(SYMBOL, snapshot("0", pending, filled));
        assertEquals(2, book.snapshot().path("orders").size());
        assertConflict(() -> portfolio.requireManaged(book, true));
        assertThrows(com.stockvision.common.TransientReadException.class, () -> portfolio.requireManaged(book, false));
    }

    @Test void stoppedSiblingResidualStillContributesAndBlocksExclusiveRouting() {
        Session a = session("owner-a", "RUNNING"), stopped = session("owner-b", "STOPPED");
        own(a, order("a-open", "LONG", "1", "1", "ALLTRADED"), null);
        own(stopped, order("stopped-open", "SHORT", "0.4", "0.4", "ALLTRADED"), null);
        var book = portfolio.refresh(SYMBOL, snapshot("0.6"));
        decimal("0.6", book.managed()); decimal("-0.4", book.own(stopped));
        assertConflict(() -> portfolio.requireManaged(book, true));
        assertThrows(com.stockvision.common.TransientReadException.class, () -> portfolio.requireExclusive(book, a));
    }

    @Test void exclusiveCloseIsReduceOnlyButCannotExceedOwnPositionOrUseWrongDirection() {
        Session a = session("owner-a", "RUNNING");
        own(a, order("a-open", "LONG", "2", "2", "ALLTRADED"), null);
        var book = portfolio.refresh(SYMBOL, snapshot("2"));
        assertTrue(route(a, intent("close-half", "SHORT", "CLOSE", "0.5"), book).path("exchangeReduceOnly").asBoolean());
        assertConflict(() -> route(a, intent("open-short", "SHORT", "OPEN", "0.25"), book));
        assertFalse(route(a, intent("open-long", "LONG", "OPEN", "0.25"), book).path("exchangeReduceOnly").asBoolean());
        assertConflict(() -> route(a, intent("bad", "SHORT", "UNKNOWN", "0.25"), book));
        var flat = portfolio.refresh(SYMBOL, snapshot("0"));
        assertConflict(() -> route(a, intent("stale", "SHORT", "CLOSE", "0.5"), flat));
        assertConflict(() -> route(a, intent("over-close", "SHORT", "CLOSE", "2.01"), book));
        assertConflict(() -> route(a, intent("wrong-side", "LONG", "CLOSE", "0.1"), book));
    }

    @Test void demoLetsAnotherTemplateStartAndCloseItsOwnPositionWithoutOffsettingASibling() {
        Session a = session("owner-a", "RUNNING"), b = session("owner-b", "RUNNING");
        own(a, order("a-open", "LONG", "1", "1", "ALLTRADED"), null);
        own(b, order("b-open", "LONG", "2", "2", "ALLTRADED"), null);
        var book = portfolio.refresh(SYMBOL, snapshot("3"));
        assertDoesNotThrow(() -> portfolio.requireManaged(book, true));
        assertDoesNotThrow(() -> portfolio.requireStart(book, "ema-cross", a.bar()));
        assertConflict(() -> portfolio.requireStart(book, a.templateId(), a.bar()));
        assertTrue(portfolio.conflictsWithOpening(book, intent("new-short", "SHORT", "OPEN", "1")));
        assertFalse(portfolio.conflictsWithOpening(book, intent("new-long", "LONG", "OPEN", "1")));
        assertFalse(portfolio.conflictsWithOpening(book, intent("close-1", "SHORT", "CLOSE", "1")));
        assertTrue(route(a, intent("close-1", "SHORT", "CLOSE", "1"), book).path("exchangeReduceOnly").asBoolean());
        assertConflict(() -> route(a, intent("close-2", "SHORT", "CLOSE", "1.01"), book));
    }

    @Test void opposingPendingOpeningBlocksEvenBeforeAnyPositionFills() {
        Session a = session("owner-a", "RUNNING");
        var pending = order("short-pending", "SHORT", "1", "0", "NOTTRADED").put("reduceOnly", false);
        own(a, pending, null);
        var book = portfolio.refresh(SYMBOL, snapshot("0", pending));
        assertTrue(portfolio.conflictsWithOpening(book, intent("new-long", "LONG", "OPEN", "1")));
        assertFalse(portfolio.conflictsWithOpening(book, intent("new-short", "SHORT", "OPEN", "1")));
    }

    @Test void sharedLegacyStrategiesMustPauseNewOrders() {
        Session a = session("owner-a", "RUNNING"), b = session("owner-b", "RUNNING");
        own(a, order("a-open", "LONG", "1", "1", "ALLTRADED"), null);
        own(b, order("b-open", "SHORT", "1", "1", "ALLTRADED"), null);
        var book = portfolio.refresh(SYMBOL, snapshot("0"));
        assertThrows(com.stockvision.common.TransientReadException.class, () -> portfolio.requireExclusive(book, a));
        assertThrows(com.stockvision.common.TransientReadException.class, () -> portfolio.requireExclusive(book, b));
        verify(gateway, never()).place(any());
    }

    @Test void partialFillAndUnacknowledgedCloseReserveOnlyRemainingVolumeAndCancellationReleasesIt() {
        Session a = session("owner-a", "RUNNING");
        own(a, order("opening", "LONG", "2", "2", "ALLTRADED"), null);
        ObjectNode partial = order("partial-close", "SHORT", "1", "0.25", "PARTTRADED").put("offset", "CLOSE");
        own(a, partial, intent("partial-close", "SHORT", "CLOSE", "1"));
        entries(a).put("unack-close", new QuantLiveRepository.Owned("unack-close", null, NOW,
                intent("unack-close", "SHORT", "CLOSE", "0.25")));
        var book = portfolio.refresh(SYMBOL, snapshot("1.75", partial));
        decimal("1.75", book.own(a));
        // 1.75 owned - 0.75 unfilled partial close - 0.25 unacknowledged close = 0.75 available.
        assertConflict(() -> route(a, intent("too-large", "SHORT", "CLOSE", "0.76"), book));
        assertNotNull(route(a, intent("available", "SHORT", "CLOSE", "0.75"), book));
        own(a, partial.deepCopy().put("status", "CANCELLED"), intent("partial-close", "SHORT", "CLOSE", "1"));
        own(a, order("unack-close", "SHORT", "0.25", "0", "CANCELLED").put("offset", "CLOSE"), intent("unack-close", "SHORT", "CLOSE", "0.25"));
        var cancelled = portfolio.refresh(SYMBOL, snapshot("1.75"));
        // Only the newly committed 0.75 close remains reserved; cancelled unfilled quantities are available again.
        assertNotNull(route(a, intent("released", "SHORT", "CLOSE", "1"), cancelled));
        assertConflict(() -> route(a, intent("nothing-left", "SHORT", "CLOSE", "0.01"), cancelled));
        decimal("1.75", portfolio.position(a));
    }

    @Test void committedIntentRetryKeepsOriginalReduceOnlyWhenSiblingBookChanges() {
        Session a = session("owner-a", "RUNNING");
        own(a, order("a-open", "LONG", "1", "1", "ALLTRADED"), null);
        ObjectNode request = intent("durable-close", "SHORT", "CLOSE", "0.5").put("postOnly", true).put("exchangePrice", 100);
        request.putObject("costReference").put("source","ARRIVAL_BOOK").put("bid",100).put("ask",101).put("quoteAt",NOW.toString());
        ObjectNode committed = route(a, request, portfolio.refresh(SYMBOL, snapshot("1")));
        assertTrue(committed.path("exchangeReduceOnly").asBoolean());
        session("owner-b", "RUNNING");
        var shared = portfolio.refresh(SYMBOL, snapshot("1"));
        ObjectNode retriedRequest = request.deepCopy().put("exchangePrice", 200);
        ((ObjectNode) retriedRequest.path("costReference")).put("bid",99);
        ObjectNode retried = portfolio.route(a, retriedRequest, shared);
        assertEquals(committed, retried);
        assertTrue(retried.path("exchangeReduceOnly").asBoolean());
        assertEquals(100,retried.at("/costReference/bid").asInt());
        verify(repository, times(1)).saveIntent(eq(a), eq("durable-close"), any());
        assertConflict(() -> portfolio.route(a, request.deepCopy().put("volume", new BigDecimal("0.6")), shared));
    }

    @Test void accountSnapshotTruncationRecoversAll125OwnedPendingOrdersByClientId() {
        Session a = session("owner-a", "RUNNING");
        ObjectNode raw = snapshot("0.25");
        for (int index = 0; index < 125; index++) {
            String client = "own-pending-" + index;
            ObjectNode pending = order(client, "LONG", "1", "0", "NOTTRADED");
            own(a, pending, intent(client, "LONG", "OPEN", "1"));
            if (index < 100) raw.withArray("orders").add(pending);
            else doReturn(pending.deepCopy().put("traded", new BigDecimal("0.01")).put("status", "PARTTRADED"))
                    .when(gateway).order(SYMBOL, client);
        }
        var book = portfolio.refresh(SYMBOL, raw);
        assertEquals(125, book.snapshot().path("orders").size());
        assertEquals(125, portfolio.project(a, book).path("orders").size());
        decimal("0.25", book.own(a)); decimal("0", book.difference());
        assertDoesNotThrow(() -> portfolio.requireManaged(book, true));
        verify(gateway, times(25)).order(eq(SYMBOL), anyString());
        for (int index = 100; index < 125; index++) verify(gateway).order(SYMBOL, "own-pending-" + index);
        verify(gateway, never()).place(any()); verify(gateway, never()).cancel(anyString(), anyString());
    }

    @Test void ownedOrderStillMissingAfterGraceRecordsTimeoutEvent() {
        Session a = session("owner-a", "RUNNING");
        String client = "missing-after-grace";
        ObjectNode pending = order(client, "LONG", "1", "0", "NOTTRADED");
        entries(a).put(client, new QuantLiveRepository.Owned(client, pending, NOW.minusSeconds(30),
                intent(client, "LONG", "OPEN", "1")));

        var book = portfolio.refresh(SYMBOL, snapshot("0"));

        assertTrue(book.absent().contains(client));
        verify(repository).recordTimeout(a, client, NOW);
        assertEquals(0, book.managed().signum());
    }

    @Test void projectionBoundsTerminalHistoryWithoutLosingPersistentFillsOrAnyActiveOrder() {
        Session a = session("owner-a", "RUNNING");
        for (int index = 0; index < 1005; index++) own(a, order("fill-" + index, "LONG", "1", "1", "ALLTRADED"), null);
        ObjectNode one = order("pending-one", "LONG", "1", "0", "NOTTRADED");
        ObjectNode two = order("pending-two", "LONG", "1", "0", "NOTTRADED");
        own(a, one, null); own(a, two, null);
        var book = portfolio.refresh(SYMBOL, snapshot("1005", one, two));
        decimal("1005", book.own(a)); decimal("1005", portfolio.position(a));
        JsonNode projected = portfolio.project(a, book);
        assertEquals(1002, projected.path("orders").size());
        assertTrue(clients(projected.path("orders")).containsAll(List.of("pending-one", "pending-two")));
        decimal("1005", projected.path("positions").get(0).path("volume").decimalValue());
    }

    private Session session(String owner, String status) {
        Session session = new Session(UUID.randomUUID().toString(), UUID.nameUUIDFromBytes(owner.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(),
                "double-ma", "双均线策略", SYMBOL, "15m", mapper.createObjectNode(), BigDecimal.ONE,
                new BigDecimal("0.1"), status, "STOPPED", NOW.minusSeconds(60), NOW, null, null, "fixture", mapper.createObjectNode());
        sessions.add(session); ledger.put(session.sessionId(), new LinkedHashMap<>()); return session;
    }
    private Map<String, QuantLiveRepository.Owned> entries(Session session) { return ledger.get(session.sessionId()); }
    private void own(Session session, JsonNode order, JsonNode intent) {
        String client = order.path("clientOrderId").asText();
        entries(session).put(client, new QuantLiveRepository.Owned(client, order.deepCopy(), NOW, intent == null ? null : intent.deepCopy()));
    }
    private ObjectNode route(Session session, ObjectNode intent, QuantLivePortfolio.Book book) {
        String client = intent.path("clientOrderId").asText();
        entries(session).putIfAbsent(client, new QuantLiveRepository.Owned(client, null, NOW));
        return portfolio.route(session, intent, book);
    }
    private ObjectNode intent(String client, String direction, String offset, String volume) {
        return mapper.createObjectNode().put("clientOrderId", client).put("instId", SYMBOL).put("direction", direction)
                .put("offset", offset).put("type", "LIMIT").put("volume", new BigDecimal(volume)).put("price", new BigDecimal("60000"));
    }
    private ObjectNode order(String client, String direction, String volume, String traded, String status) {
        return intent(client, direction, "OPEN", volume).put("orderId", "exchange-" + client).put("marginMode", "isolated")
                .put("traded", new BigDecimal(traded)).put("status", status).put("createdAt", NOW.toString())
                .put("updatedAt", NOW.toString()).put("gatewayName", "OKX_DEMO");
    }
    private ObjectNode snapshot(String actual, JsonNode... orders) {
        ObjectNode result = mapper.createObjectNode();
        result.putArray("positions").addObject().put("instId", SYMBOL).put("posSide", "net").put("marginMode", "isolated").put("volume", new BigDecimal(actual));
        ArrayNode array = result.putArray("orders"); for (JsonNode order : orders) array.add(order.deepCopy());
        result.putArray("trades"); result.putNull("account"); return result;
    }
    private static List<String> clients(JsonNode orders) {
        List<String> result = new ArrayList<>(); orders.forEach(order -> result.add(order.path("clientOrderId").asText())); return result;
    }
    private static void decimal(String expected, BigDecimal actual) { assertEquals(0, new BigDecimal(expected).compareTo(actual)); }
    private static void assertConflict(org.junit.jupiter.api.function.Executable action) {
        assertEquals(409, assertThrows(ResponseStatusException.class, action).getStatusCode().value());
    }
}
