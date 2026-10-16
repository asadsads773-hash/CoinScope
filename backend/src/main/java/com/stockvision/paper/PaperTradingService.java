package com.stockvision.paper;

import static com.stockvision.paper.PaperModels.*;

import com.stockvision.crypto.CryptoMarketDataService;
import com.stockvision.crypto.CryptoTicker;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PaperTradingService {
    static final List<String> SYMBOLS = List.of("BTC-USDT", "ETH-USDT", "XAUT-USDT");
    private static final BigDecimal MAX_PRICE = new BigDecimal("1000000000");
    private static final BigDecimal MAX_VOLUME = new BigDecimal("1000000");
    private final PaperRepository repository;
    private final CryptoMarketDataService market;
    private final TransactionTemplate transaction;
    private final Clock clock;

    @Autowired
    public PaperTradingService(PaperRepository repository, CryptoMarketDataService market, TransactionTemplate transaction) {
        this(repository, market, transaction, Clock.systemUTC());
    }
    PaperTradingService(PaperRepository repository, CryptoMarketDataService market, TransactionTemplate transaction, Clock clock) {
        this.repository = repository; this.market = market; this.transaction = transaction; this.clock = clock;
    }

    public State state(String rawAccountId) {
        String accountId = uuid(rawAccountId, "X-Paper-Account");
        Map<String, Quote> quotes = quotes();
        return inTransaction(() -> {
            Account account = repository.lockAccount(accountId);
            List<PositionData> positions = new ArrayList<>();
            BigDecimal marketValue = BigDecimal.ZERO;
            BigDecimal unrealized = BigDecimal.ZERO;
            boolean complete = true;
            for (Position position : repository.positions(accountId)) {
                Quote quote = quotes.get(position.instId());
                boolean current = fresh(quote, clock.instant());
                complete &= current;
                BigDecimal value = current ? PaperLedger.notional(quote.price(), position.volume()) : position.cost();
                BigDecimal pnl = value.subtract(position.cost());
                BigDecimal average = position.volume().signum() == 0 ? BigDecimal.ZERO
                        : position.cost().divide(position.volume(), 18, RoundingMode.HALF_UP);
                positions.add(new PositionData(position.instId(), position.volume(), position.frozen(),
                        position.volume().subtract(position.frozen()), average, current ? quote.price() : null,
                        value, pnl, quote == null ? null : quote.time()));
                marketValue = marketValue.add(value); unrealized = unrealized.add(pnl);
            }
            AccountData data = new AccountData(accountId, "USDT", PaperLedger.INITIAL_BALANCE, account.balance(),
                    account.frozen(), account.balance().subtract(account.frozen()), account.balance().add(marketValue),
                    account.realizedPnl(), unrealized, account.fees(), complete);
            return new State(data, positions, repository.orders(accountId).stream().map(Order::data).toList(),
                    repository.trades(accountId), SYMBOLS, PaperLedger.FEE_RATE, "PAPER",
                    repository.orderCount(accountId), repository.tradeCount(accountId));
        });
    }

    public OrderData place(String rawAccountId, OrderRequest rawRequest) {
        String accountId = uuid(rawAccountId, "X-Paper-Account");
        OrderRequest request = validate(rawRequest);
        // Retry a committed clientOrderId without requiring another network quote.
        Order existing = repository.clientOrder(accountId, request.clientOrderId()).orElse(null);
        if (existing != null) return sameRequest(existing, request).data();

        // A quote fetch may perform HTTP; it must finish before acquiring account locks.
        CryptoTicker ticker = market.getTicker(request.instId());
        Quote quote;
        try {
            quote = new Quote(ticker.instId(), ticker.last(), Instant.parse(ticker.datetime()));
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "报价无效，暂不能模拟成交。");
        }
        if (!request.instId().equals(quote.instId()) || !fresh(quote, clock.instant()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "报价已过期或无效，请刷新行情后重试。");

        return inTransaction(() -> {
            Account account = repository.lockAccount(accountId);
            Order duplicate = repository.clientOrder(accountId, request.clientOrderId()).orElse(null);
            if (duplicate != null) return sameRequest(duplicate, request).data();
            // Waiting for another request's lock can make an initially valid quote stale.
            if (!fresh(quote, clock.instant()))
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "报价已过期，请重试。");
            if (repository.openOrderCount(accountId) >= 100)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "最多保留 100 笔挂单，请先撤单。");
            Position position = repository.position(accountId, request.instId());
            BigDecimal price = request.type() == OrderType.MARKET ? quote.price() : request.price();
            Instant now = clock.instant();
            Order order = new Order(UUID.randomUUID().toString(), accountId, request.clientOrderId(), request.instId(),
                    request.direction(), request.type(), price, request.volume(), BigDecimal.ZERO, Status.NOTTRADED,
                    request.direction() == Direction.LONG ? PaperLedger.buyReservation(price, request.volume()) : BigDecimal.ZERO,
                    request.direction() == Direction.SHORT ? request.volume() : BigDecimal.ZERO, now, now);
            PaperLedger.Posting posting = PaperLedger.reserve(account, position, order);
            // Reservation, order and any fill are committed atomically by TransactionTemplate.
            repository.save(accountId, posting);
            repository.insert(order);
            if (crosses(order, quote.price())) order = fill(order, posting.account(), posting.position(), quote.price());
            return order.data();
        });
    }

    public OrderData cancel(String rawAccountId, String rawOrderId) {
        String accountId = uuid(rawAccountId, "X-Paper-Account");
        String orderId = uuid(rawOrderId, "orderId");
        return inTransaction(() -> {
            Account account = repository.lockAccount(accountId);
            Order order = repository.order(accountId, orderId).orElseThrow(() ->
                    new ResponseStatusException(HttpStatus.NOT_FOUND, "此模拟账户中没有该订单。"));
            // Repeated cancellation is safe; a completed fill cannot be reversed.
            if (order.status() == Status.CANCELLED) return order.data();
            if (order.status() != Status.NOTTRADED)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "该订单已成交或已结束，不能撤单。");
            Position position = repository.position(accountId, order.instId());
            repository.save(accountId, PaperLedger.release(account, position, order));
            Order cancelled = order.transition(Status.CANCELLED, clock.instant());
            repository.update(cancelled);
            return cancelled.data();
        });
    }

    void matchOpenOrders() {
        // Snapshot-only background matching: no HTTP calls and no real order gateway.
        Map<String, Quote> quotes = quotes();
        if (quotes.values().stream().noneMatch(quote -> fresh(quote, clock.instant()))) return;
        for (String accountId : repository.openAccounts()) {
            inTransaction(() -> {
                Account account = repository.lockAccount(accountId);
                for (Order order : repository.openOrders(accountId)) {
                    Quote quote = quotes.get(order.instId());
                    if (!fresh(quote, clock.instant()) || !crosses(order, quote.price())) continue;
                    Position position = repository.position(accountId, order.instId());
                    fill(order, account, position, quote.price());
                    // Reload the updated account for the next order in this same transaction.
                    account = repository.lockAccount(accountId);
                }
                return Boolean.TRUE;
            });
        }
    }

    private Order fill(Order order, Account account, Position position, BigDecimal price) {
        PaperLedger.Fill result = PaperLedger.fill(account, position, order, price);
        repository.save(order.accountId(), result.posting());
        Order completed = order.transition(Status.ALLTRADED, clock.instant());
        repository.update(completed);
        repository.trade(order.accountId(), new TradeData(UUID.randomUUID().toString(), order.orderId(), order.instId(),
                order.direction(), price, order.volume(), result.notional(), result.fee(), clock.instant(), "PAPER"));
        return completed;
    }
    private Map<String, Quote> quotes() {
        Map<String, Quote> result = new HashMap<>();
        for (Quote quote : repository.quotes()) result.put(quote.instId(), quote);
        return result;
    }
    static boolean fresh(Quote quote, Instant now) {
        return quote != null && quote.price() != null && quote.price().signum() > 0
                && quote.price().compareTo(MAX_PRICE) <= 0 && quote.price().scale() <= 18
                && quote.time() != null && !quote.time().isBefore(now.minusSeconds(30))
                && !quote.time().isAfter(now.plusSeconds(5));
    }
    static boolean crosses(Order order, BigDecimal marketPrice) {
        return order.type() == OrderType.MARKET
                || (order.direction() == Direction.LONG ? marketPrice.compareTo(order.price()) <= 0
                                                       : marketPrice.compareTo(order.price()) >= 0);
    }
    static OrderRequest validate(OrderRequest request) {
        if (request == null) throw badRequest("下单参数不能为空。");
        String clientOrderId = uuid(request.clientOrderId(), "clientOrderId");
        if (!SYMBOLS.contains(request.instId())) throw badRequest("仅支持 BTC-USDT、ETH-USDT、XAUT-USDT 现货。");
        if (request.direction() == null || request.type() == null) throw badRequest("direction 和 type 必填。");
        decimal(request.volume(), MAX_VOLUME, "volume");
        if (request.type() == OrderType.LIMIT) decimal(request.price(), MAX_PRICE, "price");
        else if (request.price() != null) throw badRequest("市价单不接受 price；成交价由后端最新报价确定。");
        return new OrderRequest(clientOrderId, request.instId(), request.direction(), request.type(), request.volume(), request.price());
    }
    private static void decimal(BigDecimal value, BigDecimal max, String field) {
        if (value == null || value.signum() <= 0 || value.compareTo(max) > 0 || value.scale() > 8)
            throw badRequest(field + " 必须是正数，最多 8 位小数，且不能超过 " + max.toPlainString() + "。");
    }
    static String uuid(String raw, String field) {
        try {
            String canonical = UUID.fromString(raw).toString();
            if (!canonical.equalsIgnoreCase(raw)) throw new IllegalArgumentException();
            return canonical;
        } catch (RuntimeException exception) {
            throw badRequest(field + " 必须是 UUID。");
        }
    }
    private static Order sameRequest(Order order, OrderRequest request) {
        if (!order.instId().equals(request.instId()) || order.direction() != request.direction()
                || order.type() != request.type() || order.volume().compareTo(request.volume()) != 0
                || (order.type() == OrderType.LIMIT && order.price().compareTo(request.price()) != 0))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "clientOrderId 已用于另一笔订单，请使用新的 UUID。");
        return order;
    }
    private <T> T inTransaction(Supplier<T> work) {
        return Objects.requireNonNull(transaction.execute(status -> work.get()));
    }
    private static ResponseStatusException badRequest(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }
}
