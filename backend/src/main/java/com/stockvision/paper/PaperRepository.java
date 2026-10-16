package com.stockvision.paper;

import static com.stockvision.paper.PaperModels.*;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
class PaperRepository {
    private final JdbcTemplate jdbc;
    PaperRepository(JdbcTemplate jdbc, PaperSchema schema) { this.jdbc = jdbc; }
    Account lockAccount(String accountId) {
        // A no-op duplicate UPDATE takes an exclusive lock, avoiding shared-to-exclusive upgrades.
        jdbc.update("""
                INSERT INTO paper_account(account_id,balance,frozen,realized_pnl,fees) VALUES (?,?,0,0,0)
                ON DUPLICATE KEY UPDATE account_id=VALUES(account_id)
                """,
                accountId, PaperLedger.INITIAL_BALANCE);
        return jdbc.queryForObject("SELECT * FROM paper_account WHERE account_id=? FOR UPDATE", ACCOUNT, accountId);
    }
    Position position(String accountId, String instId) {
        return jdbc.query("SELECT * FROM paper_position WHERE account_id=? AND inst_id=?", POSITION, accountId, instId)
                .stream().findFirst().orElse(new Position(instId, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO));
    }
    List<Position> positions(String accountId) {
        return jdbc.query("SELECT * FROM paper_position WHERE account_id=? AND (volume>0 OR frozen>0) ORDER BY inst_id", POSITION, accountId);
    }
    void save(String accountId, PaperLedger.Posting posting) {
        Account account = posting.account(); Position position = posting.position();
        jdbc.update("UPDATE paper_account SET balance=?,frozen=?,realized_pnl=?,fees=? WHERE account_id=?",
                account.balance(), account.frozen(), account.realizedPnl(), account.fees(), accountId);
        jdbc.update("""
                INSERT INTO paper_position(account_id,inst_id,volume,frozen,cost) VALUES (?,?,?,?,?)
                ON DUPLICATE KEY UPDATE volume=VALUES(volume),frozen=VALUES(frozen),cost=VALUES(cost)
                """, accountId, position.instId(), position.volume(), position.frozen(), position.cost());
    }
    Optional<Order> clientOrder(String accountId, String clientOrderId) {
        return jdbc.query("SELECT * FROM paper_order WHERE account_id=? AND client_order_id=?", ORDER,
                accountId, clientOrderId).stream().findFirst();
    }
    Optional<Order> order(String accountId, String orderId) {
        return jdbc.query("SELECT * FROM paper_order WHERE account_id=? AND order_id=?", ORDER, accountId, orderId).stream().findFirst();
    }
    void insert(Order order) {
        jdbc.update("""
                INSERT INTO paper_order(order_id,account_id,client_order_id,inst_id,direction,order_type,price,
                    volume,traded,status,reserved_cash,reserved_volume,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, order.orderId(), order.accountId(), order.clientOrderId(), order.instId(), order.direction().name(),
                order.type().name(), order.price(), order.volume(), order.traded(), order.status().name(),
                order.reservedCash(), order.reservedVolume(), Timestamp.from(order.createdAt()), Timestamp.from(order.updatedAt()));
    }
    void update(Order order) {
        jdbc.update("UPDATE paper_order SET traded=?,status=?,reserved_cash=?,reserved_volume=?,updated_at=? WHERE account_id=? AND order_id=?",
                order.traded(), order.status().name(), order.reservedCash(), order.reservedVolume(),
                Timestamp.from(order.updatedAt()), order.accountId(), order.orderId());
    }
    void trade(String accountId, TradeData trade) {
        jdbc.update("""
                INSERT INTO paper_trade(trade_id,account_id,order_id,inst_id,direction,price,volume,notional,fee,trade_time)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, trade.tradeId(), accountId, trade.orderId(), trade.instId(), trade.direction().name(), trade.price(),
                trade.volume(), trade.notional(), trade.fee(), Timestamp.from(trade.datetime()));
    }
    List<Order> orders(String accountId) {
        // Always include every open order, even after more than 200 newer completed orders.
        return jdbc.query("""
                SELECT * FROM paper_order WHERE account_id=?
                ORDER BY (status='NOTTRADED') DESC, created_at DESC, order_id DESC LIMIT 200
                """, ORDER, accountId);
    }
    List<Order> openOrders(String accountId) {
        return jdbc.query("SELECT * FROM paper_order WHERE account_id=? AND status='NOTTRADED' ORDER BY created_at,order_id", ORDER, accountId);
    }
    long orderCount(String accountId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM paper_order WHERE account_id=?", Long.class, accountId);
    }
    long openOrderCount(String accountId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM paper_order WHERE account_id=? AND status='NOTTRADED'", Long.class, accountId);
    }
    long tradeCount(String accountId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM paper_trade WHERE account_id=?", Long.class, accountId);
    }
    List<TradeData> trades(String accountId) {
        return jdbc.query("SELECT * FROM paper_trade WHERE account_id=? ORDER BY trade_time DESC,trade_id DESC LIMIT 200",
                (rs, row) -> new TradeData(rs.getString("trade_id"), rs.getString("order_id"), rs.getString("inst_id"),
                        Direction.valueOf(rs.getString("direction")), rs.getBigDecimal("price"), rs.getBigDecimal("volume"),
                        rs.getBigDecimal("notional"), rs.getBigDecimal("fee"), instant(rs, "trade_time"), "PAPER"), accountId);
    }
    List<String> openAccounts() {
        return jdbc.queryForList("SELECT DISTINCT account_id FROM paper_order WHERE status='NOTTRADED'", String.class);
    }
    List<Quote> quotes() {
        return jdbc.query("SELECT inst_id,`last`,ticker_time FROM crypto_ticker_latest WHERE inst_id IN ('BTC-USDT','ETH-USDT','XAUT-USDT')",
                (rs, row) -> new Quote(rs.getString("inst_id"), rs.getBigDecimal("last"), instant(rs, "ticker_time")));
    }
    private static Instant instant(ResultSet rs, String field) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(field);
        return timestamp == null ? null : timestamp.toInstant();
    }
    private static final RowMapper<Account> ACCOUNT = (rs, row) -> new Account(rs.getString("account_id"),
            rs.getBigDecimal("balance"), rs.getBigDecimal("frozen"), rs.getBigDecimal("realized_pnl"), rs.getBigDecimal("fees"));
    private static final RowMapper<Position> POSITION = (rs, row) -> new Position(rs.getString("inst_id"),
            rs.getBigDecimal("volume"), rs.getBigDecimal("frozen"), rs.getBigDecimal("cost"));
    private static final RowMapper<Order> ORDER = (rs, row) -> new Order(rs.getString("order_id"), rs.getString("account_id"),
            rs.getString("client_order_id"), rs.getString("inst_id"), Direction.valueOf(rs.getString("direction")),
            OrderType.valueOf(rs.getString("order_type")), rs.getBigDecimal("price"), rs.getBigDecimal("volume"),
            rs.getBigDecimal("traded"), Status.valueOf(rs.getString("status")), rs.getBigDecimal("reserved_cash"),
            rs.getBigDecimal("reserved_volume"), instant(rs, "created_at"), instant(rs, "updated_at"));
}
