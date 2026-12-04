package com.stockvision.quant;

import static com.stockvision.quant.QuantLiveModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
class QuantLiveRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final OkxTradingEnvironment environment;
    @Autowired
    QuantLiveRepository(JdbcTemplate jdbc, ObjectMapper mapper, QuantLiveSchema schema) {
        this(jdbc, mapper, schema, OkxTradingEnvironment.DEMO);
    }
    QuantLiveRepository(JdbcTemplate jdbc, ObjectMapper mapper, QuantLiveSchema schema, OkxTradingEnvironment environment) {
        this.jdbc = jdbc; this.mapper = mapper; this.environment = environment;
    }
    void insert(Session session) {
        jdbc.update(environment.tableSql("""
            INSERT INTO quant_live_session(session_id,account_id,template_id,strategy_name,inst_id,bar,parameters_json,
              unit_volume,price_tick,status,terminal_status,active_key,created_at,updated_at,last_bar_time,last_tick_time,message,runtime_json)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """), session.sessionId(), session.accountId(), session.templateId(), session.strategyName(), session.instId(),
                session.bar(), json(session.parameters()), session.unitVolume(), session.priceTick(), session.status(),
                session.terminalStatus(), activeKey(session),
                time(session.createdAt()), time(session.updatedAt()),
                time(session.lastBarTime()), time(session.lastTickTime()), session.message(), json(session.runtime()));
    }
    @Transactional
    public void recordEventChild(Session s, JsonNode child, Instant now) {
        String id = child.path("clientOrderId").asText();
        own(s, id, now);
        saveOrder(s, child);
    }
    void eventUnit(Session s, java.math.BigDecimal quantity) {
        jdbc.update("UPDATE quant_live_session SET unit_volume=? WHERE session_id=? AND template_id=?",quantity,s.sessionId(),BtcEventExecution.TEMPLATE);
    }
    private String activeKey(Session session) {
        if (BtcEventExecution.TEMPLATE.equals(session.templateId())) return session.sessionId();
        return environment == OkxTradingEnvironment.REAL ? session.instId()
                : session.instId() + "|" + session.bar() + "|" + session.templateId();
    }
    List<Session> sessions(String accountId) {
        return jdbc.query(environment.tableSql("SELECT * FROM quant_live_session WHERE account_id=? ORDER BY created_at DESC"), sessions, accountId);
    }
    List<Session> incomeSessions() {
        return jdbc.query(environment.tableSql("SELECT * FROM quant_live_session ORDER BY created_at DESC"), sessions);
    }
    /** The exchange account is shared: include stopped sessions whose fills still contribute to its net position. */
    List<Session> instrumentSessions(String instId) {
        return jdbc.query(environment.tableSql("SELECT * FROM quant_live_session WHERE inst_id=? ORDER BY created_at"), sessions, instId);
    }
    @Transactional
    public void confirmFlat(String accountId, String instId, List<String> sessionIds, Instant confirmedAt) {
        if (sessionIds.isEmpty()) return;
        String placeholders = String.join(",", Collections.nCopies(sessionIds.size(), "?"));
        var args = new ArrayList<Object>(List.of(time(confirmedAt), instId, accountId, instId));
        args.addAll(sessionIds);
        int changed = jdbc.update(environment.tableSql("""
            UPDATE quant_live_session SET flat_reconciled_at=?
            WHERE inst_id=? AND account_id=? AND flat_reconciled_at IS NULL
              AND active_key IS NULL AND status IN ('STOPPED','ERROR')
              AND (SELECT active_count FROM (
                  SELECT COUNT(*) AS active_count FROM quant_live_session
                  WHERE inst_id=? AND (active_key IS NOT NULL OR status NOT IN ('STOPPED','ERROR'))
              ) AS instrument_activity)=0
              AND session_id IN (%s)
            """.formatted(placeholders)), args.toArray());
        if (changed != sessionIds.size()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "策略账本已变化，请刷新后重新核对。");
        }
    }
    List<Session> active() {
        return jdbc.query(environment.tableSql("SELECT * FROM quant_live_session WHERE active_key IS NOT NULL ORDER BY created_at"), sessions);
    }
    Optional<Session> find(String accountId, String sessionId) {
        return jdbc.query(environment.tableSql("SELECT * FROM quant_live_session WHERE account_id=? AND session_id=?"), sessions, accountId, sessionId).stream().findFirst();
    }
    boolean reopenForClose(Session session, Instant now) {
        return jdbc.update(environment.tableSql("""
            UPDATE quant_live_session SET active_key=?,status='FLATTENING',terminal_status='STOPPED',updated_at=?,message=?
            WHERE account_id=? AND session_id=? AND active_key IS NULL AND flat_reconciled_at IS NULL
              AND status IN ('STOPPED','ERROR')
            """), activeKey(session),
                time(now), "正在核对并平掉旧实例的留仓。",
                session.accountId(), session.sessionId()) == 1;
    }
    void update(String sessionId, String status, String terminalStatus, Instant now, String message,
                JsonNode runtime, Instant lastBar, Instant lastTick) {
        jdbc.update(environment.tableSql("""
            UPDATE quant_live_session SET status=?,terminal_status=?,updated_at=?,message=?,runtime_json=?,
               last_bar_time=?,last_tick_time=?,active_key=CASE WHEN ? IN ('STOPPED','ERROR') THEN NULL ELSE active_key END
            WHERE session_id=?
            """), status, terminalStatus, time(now), trim(message), json(runtime), time(lastBar), time(lastTick), status, sessionId);
    }
    void recover(Instant now) {
        jdbc.update(environment.tableSql("""
            UPDATE quant_live_session SET status='RECOVERING',updated_at=?,
              message='交易服务已重启，正在核对策略上下文、持仓和委托。'
            WHERE active_key IS NOT NULL AND status IN ('RUNNING','RECOVERING')
            """), time(now));
        jdbc.update(environment.tableSql("""
            UPDATE quant_live_session SET status='STOPPING',terminal_status='ERROR',updated_at=?,
              message='交易服务在启动阶段重启，正在核对并撤销此实例挂单。'
            WHERE active_key IS NOT NULL AND status='STARTING'
            """), time(now));
    }
    void own(Session session, String clientId, Instant now) {
        jdbc.update(environment.tableSql("""
            INSERT INTO quant_live_order(session_id,account_id,client_order_id,created_at,last_attempt_at) VALUES (?,?,?,?,?)
            ON DUPLICATE KEY UPDATE last_attempt_at=VALUES(last_attempt_at)
            """), session.sessionId(), session.accountId(), clientId, time(now), time(now));
        if (!owns(session, clientId)) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.CONFLICT, "此 clientOrderId 已由其他策略使用。");
    }
    void uncertainAttempt(Session session, String clientId, Instant observedAt) {
        jdbc.update(environment.tableSql("UPDATE quant_live_order SET last_attempt_at=? WHERE session_id=? AND account_id=? AND client_order_id=?"),
                time(observedAt), session.sessionId(), session.accountId(), clientId);
    }
    boolean owns(Session session, String clientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(environment.tableSql("SELECT EXISTS(SELECT 1 FROM quant_live_order WHERE session_id=? AND account_id=? AND client_order_id=?)"),
                Boolean.class, session.sessionId(), session.accountId(), clientId));
    }
    void saveOrder(Session session, JsonNode order) {
        jdbc.update(environment.tableSql("UPDATE quant_live_order SET exchange_order_id=?,order_json=? WHERE session_id=? AND account_id=? AND client_order_id=?"),
                order.path("orderId").asText(), json(order), session.sessionId(), session.accountId(), order.path("clientOrderId").asText());
    }
    void saveIntent(Session session, String clientId, JsonNode intent) {
        jdbc.update(environment.tableSql("UPDATE quant_live_order SET intent_json=COALESCE(intent_json,?) WHERE session_id=? AND account_id=? AND client_order_id=?"),
                json(intent), session.sessionId(), session.accountId(), clientId);
    }
    record Owned(String clientOrderId, JsonNode order, Instant lastAttemptAt, JsonNode intent) {
        Owned(String clientOrderId, JsonNode order, Instant lastAttemptAt) { this(clientOrderId, order, lastAttemptAt, null); }
    }
    List<Owned> links(Session session) {
        return jdbc.query(environment.tableSql("SELECT client_order_id,order_json,intent_json,COALESCE(last_attempt_at,created_at) AS last_attempt_at FROM quant_live_order WHERE session_id=? AND account_id=? ORDER BY created_at DESC"),
                (row, index) -> new Owned(row.getString("client_order_id"), row.getString("order_json") == null ? null : parse(row.getString("order_json")), instant(row, "last_attempt_at"), row.getString("intent_json") == null ? null : parse(row.getString("intent_json"))),
                session.sessionId(), session.accountId());
    }
    List<JsonNode> orders(Session session) {
        return links(session).stream().filter(link -> link.order() != null).limit(100).map(Owned::order).toList();
    }
    private final RowMapper<Session> sessions = (row, number) -> new Session(row.getString("session_id"), row.getString("account_id"),
            row.getString("template_id"), row.getString("strategy_name"), row.getString("inst_id"), row.getString("bar"),
            parse(row.getString("parameters_json")), row.getBigDecimal("unit_volume"), row.getBigDecimal("price_tick"),
            row.getString("status"), row.getString("terminal_status"), instant(row, "created_at"), instant(row, "updated_at"),
            instant(row, "last_bar_time"), instant(row, "last_tick_time"), row.getString("message"), parse(row.getString("runtime_json")),
            instant(row, "flat_reconciled_at"));
    private String json(JsonNode node) { return node == null ? "{}" : node.toString(); }
    private JsonNode parse(String value) { try { return mapper.readTree(value); } catch (Exception exception) { throw new IllegalStateException("Invalid saved strategy JSON", exception); } }
    private static Timestamp time(Instant instant) { return instant == null ? null : Timestamp.from(instant); }
    private static Instant instant(ResultSet row, String column) throws SQLException { Timestamp time = row.getTimestamp(column); return time == null ? null : time.toInstant(); }
    private static String trim(String message) { return message == null ? "" : message.substring(0, Math.min(message.length(), 1200)); }
}
