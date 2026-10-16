package com.stockvision.paper;

import static com.stockvision.paper.PaperModels.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Decimal-only spot accounting. Money includes fees; inventory cost includes buy fees. */
final class PaperLedger {
    static final BigDecimal INITIAL_BALANCE = new BigDecimal("100000");
    static final BigDecimal FEE_RATE = new BigDecimal("0.001");
    static final BigDecimal ZERO = BigDecimal.ZERO;
    record Posting(Account account, Position position) { }
    record Fill(Posting posting, BigDecimal notional, BigDecimal fee) { }

    static BigDecimal money(BigDecimal value) { return value.setScale(18, RoundingMode.HALF_UP); }
    static BigDecimal notional(BigDecimal price, BigDecimal volume) { return money(price.multiply(volume)); }
    static BigDecimal fee(BigDecimal notional) { return money(notional.multiply(FEE_RATE)); }
    static BigDecimal buyReservation(BigDecimal price, BigDecimal volume) {
        BigDecimal notional = notional(price, volume);
        return notional.add(fee(notional));
    }
    static Posting reserve(Account account, Position position, Order order) {
        if (order.direction() == Direction.LONG) {
            if (account.balance().subtract(account.frozen()).compareTo(order.reservedCash()) < 0)
                throw conflict("可用虚拟资金不足（买单需包含 0.1% 手续费）。");
            account = new Account(account.accountId(), account.balance(), account.frozen().add(order.reservedCash()),
                    account.realizedPnl(), account.fees());
        } else {
            if (position.volume().subtract(position.frozen()).compareTo(order.reservedVolume()) < 0)
                throw conflict("可卖持仓不足；现货模拟交易不支持做空。");
            position = new Position(position.instId(), position.volume(),
                    position.frozen().add(order.reservedVolume()), position.cost());
        }
        return checked(account, position);
    }
    static Posting release(Account account, Position position, Order order) {
        account = new Account(account.accountId(), account.balance(), account.frozen().subtract(order.reservedCash()),
                account.realizedPnl(), account.fees());
        position = new Position(position.instId(), position.volume(),
                position.frozen().subtract(order.reservedVolume()), position.cost());
        return checked(account, position);
    }
    static Fill fill(Account account, Position position, Order order, BigDecimal price) {
        BigDecimal notional = notional(price, order.volume());
        BigDecimal fee = fee(notional);
        Posting released = release(account, position, order);
        account = released.account(); position = released.position();
        if (order.direction() == Direction.LONG) {
            BigDecimal paid = notional.add(fee);
            // Other open orders retain their reservations; this fill cannot spend them.
            if (account.balance().subtract(account.frozen()).compareTo(paid) < 0)
                throw conflict("可用虚拟资金不足。");
            account = new Account(account.accountId(), account.balance().subtract(paid), account.frozen(),
                    account.realizedPnl(), account.fees().add(fee));
            position = new Position(position.instId(), position.volume().add(order.volume()),
                    position.frozen(), position.cost().add(paid));
        } else {
            if (position.volume().subtract(position.frozen()).compareTo(order.volume()) < 0)
                throw conflict("可卖持仓不足。");
            BigDecimal removedCost = order.volume().compareTo(position.volume()) == 0 ? position.cost()
                    : money(position.cost().multiply(order.volume()).divide(position.volume(), 18, RoundingMode.HALF_UP));
            BigDecimal received = notional.subtract(fee);
            account = new Account(account.accountId(), account.balance().add(received), account.frozen(),
                    account.realizedPnl().add(received.subtract(removedCost)), account.fees().add(fee));
            position = new Position(position.instId(), position.volume().subtract(order.volume()),
                    position.frozen(), position.cost().subtract(removedCost));
        }
        return new Fill(checked(account, position), notional, fee);
    }
    private static Posting checked(Account account, Position position) {
        if (account.balance().signum() < 0 || account.frozen().signum() < 0
                || account.balance().compareTo(account.frozen()) < 0
                || position.volume().signum() < 0 || position.frozen().signum() < 0
                || position.volume().compareTo(position.frozen()) < 0 || position.cost().signum() < 0)
            throw new IllegalStateException("Paper ledger invariant violated");
        return new Posting(account, position);
    }
    private static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }
}
