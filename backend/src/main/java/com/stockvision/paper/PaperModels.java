package com.stockvision.paper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Adapted from vn.py trading objects (MIT); see integrations/vnpy/upstream/LICENSE. */
public final class PaperModels {
    private PaperModels() { }
    public enum Direction { LONG, SHORT }
    public enum OrderType { MARKET, LIMIT }
    public enum Status { NOTTRADED, ALLTRADED, CANCELLED, REJECTED }

    public record OrderRequest(String clientOrderId, String instId, Direction direction,
                               OrderType type, BigDecimal volume, BigDecimal price) { }
    public record OrderData(String orderId, String clientOrderId, String instId, Direction direction,
                            OrderType type, BigDecimal price, BigDecimal volume, BigDecimal traded,
                            Status status, Instant createdAt, Instant updatedAt, String offset,
                            String gatewayName) { }
    public record TradeData(String tradeId, String orderId, String instId, Direction direction,
                            BigDecimal price, BigDecimal volume, BigDecimal notional, BigDecimal fee,
                            Instant datetime, String gatewayName) { }
    public record AccountData(String accountId, String currency, BigDecimal initialBalance,
                              BigDecimal balance, BigDecimal frozen, BigDecimal available,
                              BigDecimal equity, BigDecimal realizedPnl, BigDecimal unrealizedPnl,
                              BigDecimal fees, boolean valuationComplete) { }
    public record PositionData(String instId, BigDecimal volume, BigDecimal frozen,
                               BigDecimal available, BigDecimal averagePrice, BigDecimal lastPrice,
                               BigDecimal marketValue, BigDecimal unrealizedPnl, Instant quoteTime) { }
    public record State(AccountData account, List<PositionData> positions, List<OrderData> orders,
                        List<TradeData> trades, List<String> symbols, BigDecimal feeRate,
                        String gatewayName, long orderCount, long tradeCount) { }

    record Account(String accountId, BigDecimal balance, BigDecimal frozen,
                   BigDecimal realizedPnl, BigDecimal fees) { }
    record Position(String instId, BigDecimal volume, BigDecimal frozen, BigDecimal cost) { }
    record Order(String orderId, String accountId, String clientOrderId, String instId,
                 Direction direction, OrderType type, BigDecimal price, BigDecimal volume,
                 BigDecimal traded, Status status, BigDecimal reservedCash,
                 BigDecimal reservedVolume, Instant createdAt, Instant updatedAt) {
        OrderData data() {
            return new OrderData(orderId, clientOrderId, instId, direction, type, price, volume,
                    traded, status, createdAt, updatedAt, "NONE", "PAPER");
        }
        Order transition(Status next, Instant now) {
            return new Order(orderId, accountId, clientOrderId, instId, direction, type, price,
                    volume, next == Status.ALLTRADED ? volume : traded, next,
                    BigDecimal.ZERO, BigDecimal.ZERO, createdAt, now);
        }
    }
    record Quote(String instId, BigDecimal price, Instant time) { }
}
