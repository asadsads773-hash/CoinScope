package com.stockvision.paper;

import static com.stockvision.paper.PaperModels.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class PaperLedgerTest {
    private static final Instant NOW = Instant.parse("2026-10-10T00:00:00Z");
    private Account account() { return new Account("account", bd("100000"), bd("0"), bd("0"), bd("0")); }
    private Position empty() { return new Position("BTC-USDT", bd("0"), bd("0"), bd("0")); }
    private Order order(Direction direction, String price, String volume) {
        BigDecimal p = bd(price), v = bd(volume);
        return new Order("order", "account", "client", "BTC-USDT", direction, OrderType.LIMIT, p, v,
                bd("0"), Status.NOTTRADED, direction == Direction.LONG ? PaperLedger.buyReservation(p, v) : bd("0"),
                direction == Direction.SHORT ? v : bd("0"), NOW, NOW);
    }
    @Test void buyReservationIncludesFeeWithoutSpendingCash() {
        var reserved = PaperLedger.reserve(account(), empty(), order(Direction.LONG, "100", "2"));
        eq("100000", reserved.account().balance()); eq("200.2", reserved.account().frozen());
        eq("0", reserved.position().volume()); eq("0", reserved.account().fees());
    }
    @Test void cancellationReturnsEntireBuyReservation() {
        Order order = order(Direction.LONG, "100", "2");
        var reserved = PaperLedger.reserve(account(), empty(), order);
        var cancelled = PaperLedger.release(reserved.account(), reserved.position(), order);
        eq("0", cancelled.account().frozen()); eq("100000", cancelled.account().balance());
    }
    @Test void reservationChecksFeesAsWellAsNotional() {
        Account cash = new Account("account", bd("200"), bd("0"), bd("0"), bd("0"));
        assertThrows(ResponseStatusException.class, () -> PaperLedger.reserve(cash, empty(), order(Direction.LONG, "100", "2")));
    }
    @Test void improvedBuyPriceReleasesUnusedCashAndIncludesFeesInCost() {
        Order order = order(Direction.LONG, "100", "2");
        var reserved = PaperLedger.reserve(account(), empty(), order);
        var fill = PaperLedger.fill(reserved.account(), reserved.position(), order, bd("90"));
        eq("180", fill.notional()); eq("0.18", fill.fee()); eq("99819.82", fill.posting().account().balance());
        eq("0", fill.posting().account().frozen()); eq("2", fill.posting().position().volume());
        eq("180.18", fill.posting().position().cost());
    }
    @Test void sellCannotBorrowAnotherOrdersFrozenInventory() {
        Position held = new Position("BTC-USDT", bd("2"), bd("1.5"), bd("200"));
        assertThrows(ResponseStatusException.class, () -> PaperLedger.reserve(account(), held, order(Direction.SHORT, "100", "1")));
        assertThrows(ResponseStatusException.class, () -> PaperLedger.reserve(account(), empty(), order(Direction.SHORT, "100", "1")));
    }
    @Test void sellCancellationReleasesInventoryWithoutChangingCost() {
        Position held = new Position("BTC-USDT", bd("2"), bd("0"), bd("200.2"));
        Order order = order(Direction.SHORT, "120", "1");
        var reserved = PaperLedger.reserve(account(), held, order);
        eq("1", reserved.position().frozen());
        var cancelled = PaperLedger.release(reserved.account(), reserved.position(), order);
        eq("0", cancelled.position().frozen()); eq("2", cancelled.position().volume()); eq("200.2", cancelled.position().cost());
    }
    @Test void partialSellRealizesNetProfitAndPreservesRemainingCost() {
        Order buy = order(Direction.LONG, "100", "2");
        var reservation = PaperLedger.reserve(account(), empty(), buy);
        var bought = PaperLedger.fill(reservation.account(), reservation.position(), buy, bd("100")).posting();
        Order sell = order(Direction.SHORT, "120", "1");
        var selling = PaperLedger.reserve(bought.account(), bought.position(), sell);
        var sold = PaperLedger.fill(selling.account(), selling.position(), sell, bd("120")).posting();
        eq("99919.68", sold.account().balance()); eq("19.78", sold.account().realizedPnl());
        eq("0.32", sold.account().fees()); eq("1", sold.position().volume()); eq("100.1", sold.position().cost());
    }
    @Test void fullSellRemovesEntireCostWithoutRoundingResidue() {
        Position held = new Position("BTC-USDT", bd("3"), bd("0"), bd("100.000000000000000001"));
        Order sell = order(Direction.SHORT, "50", "3");
        var reserved = PaperLedger.reserve(account(), held, sell);
        var sold = PaperLedger.fill(reserved.account(), reserved.position(), sell, bd("50")).posting();
        eq("0", sold.position().cost()); eq("0", sold.position().volume());
        eq("49.849999999999999999", sold.account().realizedPnl());
    }
    @Test void fillCannotSpendMoneyReservedForOtherOrders() {
        Account cash = new Account("account", bd("101"), bd("100.1"), bd("0"), bd("0"));
        Order order = order(Direction.LONG, "1", "1");
        Account reserved = new Account("account", bd("102"), bd("101.101"), bd("0"), bd("0"));
        assertThrows(ResponseStatusException.class, () -> PaperLedger.fill(reserved, empty(), order, bd("2")));
        eq("100.1", cash.frozen());
    }
    @Test void tinyQuantityKeepsDecimalPrecision() {
        Order order = order(Direction.LONG, "123456.12345678", "0.00000001");
        var reserved = PaperLedger.reserve(account(), empty(), order);
        var filled = PaperLedger.fill(reserved.account(), reserved.position(), order, bd("123456.12345678"));
        eq("0.0012345612345678", filled.notional()); eq("0.000001234561234568", filled.fee());
        eq("0.00000001", filled.posting().position().volume());
    }
    private static BigDecimal bd(String value) { return new BigDecimal(value); }
    private static void eq(String expected, BigDecimal actual) { assertEquals(0, bd(expected).compareTo(actual), actual.toPlainString()); }
}
