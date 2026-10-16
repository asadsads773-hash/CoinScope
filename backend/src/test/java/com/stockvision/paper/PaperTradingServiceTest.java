package com.stockvision.paper;

import static com.stockvision.paper.PaperModels.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.stockvision.crypto.CryptoMarketDataService;
import com.stockvision.crypto.CryptoTicker;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class PaperTradingServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-10T00:00:00Z");
    private static final String ACCOUNT = "15e48b50-e833-49c2-9168-87a355e72c17";
    private static final String CLIENT = "7c8e98ea-53e2-4c83-9733-b7c2c338fc33";
    private static final String ORDER = "d205e7c5-d0fb-4fb2-81c2-026a9ecf119f";
    private PaperRepository repository;
    private CryptoMarketDataService market;
    private TransactionTemplate transaction;
    private PaperTradingService service;
    @BeforeEach void setUp() {
        repository = mock(PaperRepository.class); market = mock(CryptoMarketDataService.class);
        transaction = mock(TransactionTemplate.class);
        when(transaction.execute(any())).thenAnswer(call -> ((TransactionCallback<?>) call.getArgument(0))
                .doInTransaction(mock(TransactionStatus.class)));
        service = new PaperTradingService(repository, market, transaction, Clock.fixed(NOW, ZoneOffset.UTC));
        when(repository.clientOrder(anyString(), anyString())).thenReturn(Optional.empty());
        when(repository.lockAccount(ACCOUNT)).thenReturn(new Account(ACCOUNT, bd("100000"), bd("0"), bd("0"), bd("0")));
        when(repository.position(ACCOUNT, "BTC-USDT")).thenReturn(new Position("BTC-USDT", bd("0"), bd("0"), bd("0")));
        when(market.getTicker("BTC-USDT")).thenReturn(ticker(NOW, bd("100")));
    }
    @Test void marketFillUsesServerPriceAndIsInsideTransaction() {
        OrderData order = service.place(ACCOUNT, request(OrderType.MARKET, null));
        assertEquals(Status.ALLTRADED, order.status()); assertEquals(0, bd("100").compareTo(order.price()));
        var sequence = inOrder(market, transaction, repository);
        sequence.verify(market).getTicker("BTC-USDT");
        sequence.verify(transaction).execute(any()); sequence.verify(repository).lockAccount(ACCOUNT);
        sequence.verify(repository).clientOrder(ACCOUNT, CLIENT);
        sequence.verify(repository).openOrderCount(ACCOUNT);
        sequence.verify(repository).position(ACCOUNT, "BTC-USDT");
        sequence.verify(repository).save(eq(ACCOUNT), any()); sequence.verify(repository).insert(any());
        sequence.verify(repository).save(eq(ACCOUNT), any()); sequence.verify(repository).update(any());
        ArgumentCaptor<TradeData> trade = ArgumentCaptor.forClass(TradeData.class);
        verify(repository).trade(eq(ACCOUNT), trade.capture());
        assertEquals(0, bd("0.1").compareTo(trade.getValue().fee()));
    }
    @Test void uncrossedLimitRemainsReservedWithoutTrade() {
        OrderData order = service.place(ACCOUNT, request(OrderType.LIMIT, bd("90")));
        assertEquals(Status.NOTTRADED, order.status());
        ArgumentCaptor<PaperLedger.Posting> posting = ArgumentCaptor.forClass(PaperLedger.Posting.class);
        verify(repository).save(eq(ACCOUNT), posting.capture());
        assertEquals(0, bd("90.09").compareTo(posting.getValue().account().frozen()));
        verify(repository, never()).trade(any(), any());
    }
    @Test void committedIdempotentRetryDoesNotFetchQuoteOrMutate() {
        when(repository.clientOrder(ACCOUNT, CLIENT)).thenReturn(Optional.of(order(Status.ALLTRADED, "100")));
        assertEquals(ORDER, service.place(ACCOUNT, request(OrderType.MARKET, null)).orderId());
        verifyNoInteractions(market, transaction); verify(repository, never()).save(any(), any());
    }
    @Test void reusedClientIdWithDifferentPayloadConflicts() {
        when(repository.clientOrder(ACCOUNT, CLIENT)).thenReturn(Optional.of(order(Status.ALLTRADED, "100")));
        var bad = new OrderRequest(CLIENT, "ETH-USDT", Direction.LONG, OrderType.MARKET, bd("1"), null);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.place(ACCOUNT, bad)).getStatusCode().value());
        verifyNoInteractions(market);
    }
    @Test void duplicateRacingRequestIsCheckedAgainAfterAccountLock() {
        when(repository.clientOrder(ACCOUNT, CLIENT)).thenReturn(Optional.empty(), Optional.of(order(Status.ALLTRADED, "100")));
        assertEquals(ORDER, service.place(ACCOUNT, request(OrderType.MARKET, null)).orderId());
        verify(repository).lockAccount(ACCOUNT); verify(repository, never()).insert(any());
        verify(repository, never()).save(any(), any());
    }
    @Test void staleQuoteIsRejectedBeforeFundsLock() {
        when(market.getTicker("BTC-USDT")).thenReturn(ticker(NOW.minusSeconds(31), bd("100")));
        assertEquals(503, assertThrows(ResponseStatusException.class,
                () -> service.place(ACCOUNT, request(OrderType.MARKET, null))).getStatusCode().value());
        verify(repository, never()).lockAccount(any()); verify(repository, never()).insert(any());
    }
    @Test void quoteBecomingStaleWhileWaitingForLockIsRejected() {
        AtomicReference<Instant> time = new AtomicReference<>(NOW);
        Clock advancing = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() { return time.get(); }
        };
        service = new PaperTradingService(repository, market, transaction, advancing);
        when(repository.lockAccount(ACCOUNT)).thenAnswer(call -> {
            time.set(NOW.plusSeconds(31));
            return new Account(ACCOUNT, bd("100000"), bd("0"), bd("0"), bd("0"));
        });
        assertThrows(ResponseStatusException.class, () -> service.place(ACCOUNT, request(OrderType.MARKET, null)));
        verify(repository, never()).insert(any()); verify(repository, never()).save(any(), any());
    }
    @Test void cancellationReleasesReservationAndRepeatedCancelIsSafe() {
        Order open = new Order(ORDER, ACCOUNT, CLIENT, "BTC-USDT", Direction.LONG, OrderType.LIMIT,
                bd("90"), bd("1"), bd("0"), Status.NOTTRADED, bd("90.09"), bd("0"), NOW, NOW);
        when(repository.lockAccount(ACCOUNT)).thenReturn(new Account(ACCOUNT, bd("100000"), bd("90.09"), bd("0"), bd("0")));
        when(repository.order(ACCOUNT, ORDER)).thenReturn(Optional.of(open), Optional.of(open.transition(Status.CANCELLED, NOW)));
        assertEquals(Status.CANCELLED, service.cancel(ACCOUNT, ORDER).status());
        assertEquals(Status.CANCELLED, service.cancel(ACCOUNT, ORDER).status());
        ArgumentCaptor<PaperLedger.Posting> posting = ArgumentCaptor.forClass(PaperLedger.Posting.class);
        verify(repository).save(eq(ACCOUNT), posting.capture());
        assertEquals(0, posting.getValue().account().frozen().signum()); verify(repository, times(1)).update(any());
    }
    @Test void anotherAccountCannotCancelAnOrder() {
        when(repository.order(ACCOUNT, ORDER)).thenReturn(Optional.empty());
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> service.cancel(ACCOUNT, ORDER)).getStatusCode().value());
        verify(repository, never()).save(any(), any());
    }
    @Test void expiredPositionQuoteUsesCostAndFlagsIncompleteValuation() {
        when(repository.quotes()).thenReturn(List.of(new Quote("BTC-USDT", bd("999"), NOW.minusSeconds(31))));
        when(repository.positions(ACCOUNT)).thenReturn(List.of(new Position("BTC-USDT", bd("2"), bd("0"), bd("200.2"))));
        when(repository.orders(ACCOUNT)).thenReturn(List.of()); when(repository.trades(ACCOUNT)).thenReturn(List.of());
        State state = service.state(ACCOUNT);
        assertFalse(state.account().valuationComplete()); assertNull(state.positions().get(0).lastPrice());
        assertEquals(0, bd("200.2").compareTo(state.positions().get(0).marketValue()));
        assertEquals(0, state.positions().get(0).unrealizedPnl().signum());
    }
    @Test void currentValuationUsesQuoteAndFeeAdjustedPositionCost() {
        when(repository.quotes()).thenReturn(List.of(new Quote("BTC-USDT", bd("120"), NOW)));
        when(repository.positions(ACCOUNT)).thenReturn(List.of(new Position("BTC-USDT", bd("2"), bd("1"), bd("200.2"))));
        when(repository.orders(ACCOUNT)).thenReturn(List.of()); when(repository.trades(ACCOUNT)).thenReturn(List.of());
        State state = service.state(ACCOUNT);
        assertTrue(state.account().valuationComplete());
        assertEquals(0, bd("39.8").compareTo(state.account().unrealizedPnl()));
        assertEquals(0, bd("1").compareTo(state.positions().get(0).available()));
    }
    @Test void matchingDoesNotFetchMarketAndNeverTradesExpiredSnapshot() {
        when(repository.quotes()).thenReturn(List.of(new Quote("BTC-USDT", bd("100"), NOW.minusSeconds(31))));
        service.matchOpenOrders();
        verifyNoInteractions(market); verify(repository, never()).openAccounts(); verify(repository, never()).trade(any(), any());
    }
    @Test void matchingFillsCrossedLimitFromFreshSnapshotAndReleasesUnusedReservation() {
        Order pending = new Order(ORDER, ACCOUNT, CLIENT, "BTC-USDT", Direction.LONG, OrderType.LIMIT,
                bd("95"), bd("1"), bd("0"), Status.NOTTRADED, bd("95.095"), bd("0"), NOW, NOW);
        when(repository.quotes()).thenReturn(List.of(new Quote("BTC-USDT", bd("90"), NOW)));
        when(repository.openAccounts()).thenReturn(List.of(ACCOUNT));
        when(repository.openOrders(ACCOUNT)).thenReturn(List.of(pending));
        when(repository.lockAccount(ACCOUNT)).thenReturn(new Account(ACCOUNT, bd("100000"), bd("95.095"), bd("0"), bd("0")));
        service.matchOpenOrders();
        verifyNoInteractions(market);
        ArgumentCaptor<PaperLedger.Posting> posting = ArgumentCaptor.forClass(PaperLedger.Posting.class);
        verify(repository).save(eq(ACCOUNT), posting.capture());
        assertEquals(0, bd("99909.91").compareTo(posting.getValue().account().balance()));
        assertEquals(0, posting.getValue().account().frozen().signum());
        ArgumentCaptor<Order> completed = ArgumentCaptor.forClass(Order.class);
        verify(repository).update(completed.capture());
        assertEquals(Status.ALLTRADED, completed.getValue().status());
        assertEquals(0, bd("1").compareTo(completed.getValue().traded()));
        ArgumentCaptor<TradeData> trade = ArgumentCaptor.forClass(TradeData.class);
        verify(repository).trade(eq(ACCOUNT), trade.capture());
        assertEquals(0, bd("90").compareTo(trade.getValue().price()));
    }
    @Test void freshOtherSymbolCannotCauseFillUsingThisSymbolsExpiredSnapshot() {
        Order pending = new Order(ORDER, ACCOUNT, CLIENT, "BTC-USDT", Direction.LONG, OrderType.LIMIT,
                bd("95"), bd("1"), bd("0"), Status.NOTTRADED, bd("95.095"), bd("0"), NOW, NOW);
        when(repository.quotes()).thenReturn(List.of(new Quote("BTC-USDT", bd("90"), NOW.minusSeconds(31)),
                new Quote("ETH-USDT", bd("50"), NOW)));
        when(repository.openAccounts()).thenReturn(List.of(ACCOUNT));
        when(repository.openOrders(ACCOUNT)).thenReturn(List.of(pending));
        service.matchOpenOrders();
        verify(repository).lockAccount(ACCOUNT);
        verifyNoInteractions(market); verify(repository, never()).save(any(), any());
        verify(repository, never()).trade(any(), any());
    }
    @Test void pendingOrderLimitIsEnforcedInsideAccountLock() {
        when(repository.openOrderCount(ACCOUNT)).thenReturn(100L);
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.place(ACCOUNT, request(OrderType.LIMIT, bd("90")))).getStatusCode().value());
        verify(repository, never()).insert(any());
    }
    @Test void validationRejectsMarginSymbolsInvalidPrecisionAndClientPricesForMarket() {
        assertThrows(ResponseStatusException.class, () -> PaperTradingService.validate(
                new OrderRequest(CLIENT, "BTC-USDT-SWAP", Direction.LONG, OrderType.MARKET, bd("1"), null)));
        assertThrows(ResponseStatusException.class, () -> PaperTradingService.validate(
                new OrderRequest(CLIENT, "BTC-USDT", Direction.LONG, OrderType.MARKET, bd("0.000000001"), null)));
        assertThrows(ResponseStatusException.class, () -> PaperTradingService.validate(request(OrderType.MARKET, bd("100"))));
        assertThrows(ResponseStatusException.class, () -> PaperTradingService.validate(request(OrderType.LIMIT, null)));
        assertThrows(ResponseStatusException.class, () -> PaperTradingService.uuid("1-1-1-1-1", "account"));
        assertThrows(ResponseStatusException.class, () -> PaperTradingService.uuid(null, "account"));
    }
    @Test void quoteValidationRejectsFutureMissingAndNonPositivePrices() {
        assertFalse(PaperTradingService.fresh(new Quote("BTC-USDT", bd("100"), NOW.plusSeconds(6)), NOW));
        assertFalse(PaperTradingService.fresh(new Quote("BTC-USDT", bd("0"), NOW), NOW));
        assertFalse(PaperTradingService.fresh(new Quote("BTC-USDT", null, NOW), NOW));
        assertTrue(PaperTradingService.fresh(new Quote("BTC-USDT", bd("100"), NOW.minusSeconds(30)), NOW));
    }
    private Order order(Status status, String price) {
        return new Order(ORDER, ACCOUNT, CLIENT, "BTC-USDT", Direction.LONG, OrderType.MARKET, bd(price), bd("1"),
                status == Status.ALLTRADED ? bd("1") : bd("0"), status, bd("0"), bd("0"), NOW, NOW);
    }
    private OrderRequest request(OrderType type, BigDecimal price) {
        return new OrderRequest(CLIENT, "BTC-USDT", Direction.LONG, type, bd("1"), price);
    }
    private CryptoTicker ticker(Instant time, BigDecimal price) {
        return new CryptoTicker("BTC-USDT", "Bitcoin", "BTC", "USDT", "OKX", time.toString(), price,
                price, bd("0"), bd("0"), price, price, "0", "0", "0");
    }
    private static BigDecimal bd(String value) { return new BigDecimal(value); }
}
