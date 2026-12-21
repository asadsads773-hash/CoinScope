package com.stockvision.quant;

import static com.stockvision.quant.QuantLiveModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
class QuantLiveRepository {
    record OrderEvent(long id, String sessionId, String clientOrderId, String exchangeOrderId, String instId,
                      String status, String source, String message, Instant occurredAt, JsonNode payload) { }
    record AlertRecord(long id, String fingerprint, String code, String severity, String status,
                       Instant triggeredAt, Instant lastSeenAt, int occurrenceCount, Instant acknowledgedAt,
                       String acknowledgedBy, Instant resolvedAt, String message, JsonNode scope,
                       String verification) { }
    record ProtectionState(boolean active, String reason, JsonNode scope, String previewId, String stateDigest,
                           Instant triggeredAt, String triggeredBy, Instant resumedAt, String resumedBy,
                           boolean pendingReconcile, JsonNode lastResult, Instant updatedAt) {
        static ProtectionState inactive(Instant at) {
            return new ProtectionState(false, "", mapperEmpty(), null, null, null, null, null, null,
                    false, null, at);
        }
        private static JsonNode mapperEmpty() {
            return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        }
    }
    record ActionPreview(String previewId, String kind, String accountId, Instant createdAt, Instant expiresAt,
                         String stateDigest, JsonNode payload, Instant consumedAt, JsonNode result) { }
    record AccountOwned(String sessionId, String instId, String clientOrderId, JsonNode order,
                        Instant lastAttemptAt, JsonNode intent) { }
    private record BindingSnapshot(String versionId, String strategyDigest, String contentDigest,
                                   long boundAtMs) { }
    private record SessionIdentity(String accountId, String sessionId, String status) { }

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
    @Transactional
    public void insert(Session session) {
        jdbc.update(environment.tableSql("""
            INSERT INTO quant_live_session(session_id,account_id,template_id,strategy_name,inst_id,bar,parameters_json,
              unit_volume,price_tick,status,terminal_status,active_key,created_at,updated_at,last_bar_time,last_tick_time,message,runtime_json)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """), session.sessionId(), session.accountId(), session.templateId(), session.strategyName(), session.instId(),
                session.bar(), json(session.parameters()), session.unitVolume(), session.priceTick(), session.status(),
                session.terminalStatus(), activeKey(session),
                time(session.createdAt()), time(session.updatedAt()),
                time(session.lastBarTime()), time(session.lastTickTime()), session.message(), json(session.runtime()));
        recordSessionEvent(session.accountId(), session.sessionId(), "STARTING", session.createdAt(),
                session.message(), "SESSION_CREATED", "STRATEGY");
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
    List<SessionSummary> summaries(String accountId) {
        return jdbc.query(environment.tableSql("""
                SELECT session_id, strategy_name, inst_id, bar, status, updated_at
                FROM quant_live_session WHERE account_id=? ORDER BY created_at DESC
                """), (row, index) -> new SessionSummary(row.getString("session_id"), row.getString("strategy_name"),
                row.getString("inst_id"), row.getString("bar"), row.getString("status"), instant(row, "updated_at")), accountId);
    }
    List<Session> sessions(String accountId) {
        return jdbc.query(environment.tableSql("SELECT * FROM quant_live_session WHERE account_id=? ORDER BY created_at DESC"), sessions, accountId);
    }
    List<Session> incomeSessions() {
        return jdbc.query(environment.tableSql("SELECT * FROM quant_live_session ORDER BY created_at DESC"), sessions);
    }
    List<Session> incomeSessions(String accountId) {
        return jdbc.query(environment.tableSql(
                "SELECT * FROM quant_live_session WHERE account_id=? ORDER BY created_at DESC"), sessions, accountId);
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
    @Transactional
    public void update(String sessionId, String status, String terminalStatus, Instant now, String message,
                JsonNode runtime, Instant lastBar, Instant lastTick) {
        SessionIdentity before;
        try {
            List<java.util.Map<String, Object>> rows = jdbc.queryForList(environment.tableSql(
                    "SELECT account_id,session_id,status FROM quant_live_session WHERE session_id=?"),
                    sessionId);
            before = rows.isEmpty() ? null : new SessionIdentity(
                    java.util.Objects.toString(rows.getFirst().get("account_id"), null),
                    java.util.Objects.toString(rows.getFirst().get("session_id"), null),
                    java.util.Objects.toString(rows.getFirst().get("status"), null));
        } catch (DataAccessException missingColumns) {
            before = null;
        }
        jdbc.update(environment.tableSql("""
            UPDATE quant_live_session SET status=?,terminal_status=?,updated_at=?,message=?,runtime_json=?,
               last_bar_time=?,last_tick_time=?,active_key=CASE WHEN ? IN ('STOPPED','ERROR') THEN NULL ELSE active_key END
            WHERE session_id=?
            """), status, terminalStatus, time(now), trim(message), json(runtime), time(lastBar), time(lastTick), status, sessionId);
        if (before != null && !status.equals(before.status())) {
            recordSessionEvent(before.accountId(), sessionId, status, now, message,
                    "STATUS_CHANGED", "STRATEGY");
        }
    }
    @Transactional
    public void recover(Instant now) {
        List<SessionIdentity> active;
        try {
            active = jdbc.queryForList(environment.tableSql("""
                    SELECT account_id,session_id,status FROM quant_live_session WHERE active_key IS NOT NULL
                      AND status IN ('RUNNING','RECOVERING','STARTING')
                    """)).stream().map(row -> new SessionIdentity(
                    java.util.Objects.toString(row.get("account_id"), null),
                    java.util.Objects.toString(row.get("session_id"), null),
                    java.util.Objects.toString(row.get("status"), null))).toList();
        } catch (DataAccessException missingColumns) {
            active = List.of();
        }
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
        for (SessionIdentity session : active) {
            if ("STARTING".equals(session.status())) {
                recordSessionEvent(session.accountId(), session.sessionId(), "STOPPING", now,
                        "启动阶段重启，停止并核对", "STARTUP_FAILURE", "SYSTEM");
            } else {
                recordSessionEvent(session.accountId(), session.sessionId(), "RECOVERING", now,
                        "交易服务重启恢复", "RESTART_RECOVERY", "SYSTEM");
            }
        }
    }
    public void own(Session session, String clientId, Instant now) {
        BindingSnapshot binding = bindingSnapshot(session, clientId);
        jdbc.update(environment.tableSql("""
            INSERT INTO quant_live_order(
                session_id,account_id,client_order_id,lifecycle_version_id,
                lifecycle_strategy_digest,lifecycle_content_digest,lifecycle_bound_at_ms,
                created_at,last_attempt_at
            ) VALUES (?,?,?,?,?,?,?,?,?)
            ON DUPLICATE KEY UPDATE last_attempt_at=VALUES(last_attempt_at)
            """), session.sessionId(), session.accountId(), clientId,
                binding == null ? null : binding.versionId(),
                binding == null ? null : binding.strategyDigest(),
                binding == null ? null : binding.contentDigest(),
                binding == null ? null : binding.boundAtMs(),
                time(now), time(now));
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
        String client = order.path("clientOrderId").asText();
        String previous = jdbc.query(environment.tableSql(
                        "SELECT order_json FROM quant_live_order WHERE session_id=? AND account_id=? AND client_order_id=?"),
                result -> result.next() ? result.getString(1) : null,
                session.sessionId(), session.accountId(), client);
        jdbc.update(environment.tableSql("UPDATE quant_live_order SET exchange_order_id=?,order_json=? WHERE session_id=? AND account_id=? AND client_order_id=?"),
                order.path("orderId").asText(), json(order), session.sessionId(), session.accountId(), client);
        if (!orderSignature(previous).equals(orderSignature(json(order)))) {
            recordOrderEvent(session.accountId(), session.sessionId(), client, order,
                    order.path("status").asText("UNKNOWN"), "EXCHANGE", "", eventTime(order), null);
        }
    }
    void saveIntent(Session session, String clientId, JsonNode intent) {
        jdbc.update(environment.tableSql("UPDATE quant_live_order SET intent_json=COALESCE(intent_json,?) WHERE session_id=? AND account_id=? AND client_order_id=?"),
                json(intent), session.sessionId(), session.accountId(), clientId);
    }
    private BindingSnapshot bindingSnapshot(Session session, String ignoredClientId) {
        try {
            return jdbc.query("""
                    SELECT b.version_id,v.strategy_digest,v.content_digest,b.bound_at_ms
                    FROM quant_strategy_lifecycle_session b
                    JOIN quant_strategy_version v ON v.version_id=b.version_id
                    WHERE b.environment=? AND b.session_id=? AND b.account_id=?
                    """, (row, index) -> new BindingSnapshot(row.getString("version_id"),
                    row.getString("strategy_digest"), row.getString("content_digest"),
                    row.getLong("bound_at_ms")), environment.name(), session.sessionId(),
                    session.accountId()).stream().findFirst().orElse(null);
        } catch (DataAccessException missingOrUnavailable) {
            return null;
        }
    }
    private void recordSessionEvent(String accountId, String sessionId, String status, Instant at,
                                    String reason, String eventType, String source) {
        String boundary = String.join("\u001f", environment.name(), accountId, sessionId,
                text(status), at == null ? "" : at.toString(), text(eventType), text(source));
        String eventId = sha256("V12-FORWARD-EVENT-1\u001f" + boundary);
        String digest = sha256("V12-FORWARD-EVENT-1\u001f" + boundary + "\u001f" + text(reason));
        String versionId = null;
        try {
            versionId = jdbc.query("""
                    SELECT version_id FROM quant_strategy_lifecycle_session
                    WHERE environment=? AND session_id=? AND account_id=?
                    """, (row, index) -> row.getString(1), environment.name(), sessionId, accountId)
                    .stream().findFirst().orElse(null);
        } catch (DataAccessException ignored) {
            // Missing authority mapping is represented by a null version, never inferred later.
        }
        try {
            jdbc.update("""
                    INSERT INTO quant_forward_session_event(
                        event_id,environment,account_id,session_id,lifecycle_version_id,
                        event_type,session_status,occurred_at,reason,source,event_digest)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """, eventId, environment.name(), accountId, sessionId, versionId,
                    eventType, status, time(at), trim(reason), source, digest);
        } catch (DuplicateKeyException duplicate) {
            // The same persisted transition is append-once.
        }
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
    List<AccountOwned> accountOwned(String accountId) {
        return jdbc.query(environment.tableSql("""
                SELECT s.session_id,s.inst_id,o.client_order_id,o.order_json,o.intent_json,
                       COALESCE(o.last_attempt_at,o.created_at) AS last_attempt_at
                FROM quant_live_order o JOIN quant_live_session s ON s.session_id=o.session_id
                WHERE o.account_id=? ORDER BY o.created_at DESC
                """), (row, index) -> new AccountOwned(row.getString("session_id"), row.getString("inst_id"),
                row.getString("client_order_id"), parseNullable(row.getString("order_json")),
                instant(row, "last_attempt_at"), parseNullable(row.getString("intent_json"))), accountId);
    }
    void recordRejected(Session session, JsonNode intent, String message) {
        String client = intent.path("clientOrderId").asText("");
        if (client.isBlank()) return;
        recordOrderEvent(session.accountId(), session.sessionId(), client, null, "REJECTED", "POLICY",
                message, Instant.now(), intent);
    }
    void recordTimeout(Session session, String clientOrderId, Instant observedAt) {
        AccountOwned owned = accountOwned(session.accountId()).stream()
                .filter(item -> item.sessionId().equals(session.sessionId())
                        && item.clientOrderId().equals(clientOrderId)).findFirst().orElse(null);
        ObjectNode payload = mapper.createObjectNode().put("clientOrderId", clientOrderId)
                .put("sessionId", session.sessionId());
        if (owned != null) {
            payload.put("instId", owned.instId());
            if (owned.intent() != null) payload.set("intent", owned.intent());
        }
        recordOrderEvent(session.accountId(), session.sessionId(), clientOrderId, null, "TIMEOUT", "RECONCILE",
                "OKX 在确认窗口内未返回委托结果，等待人工或后续对账。", observedAt, payload);
    }

    void recordLifecycleReconcile(Session session, String clientOrderId, String status,
                                  String message, JsonNode intent, Instant observedAt) {
        ObjectNode payload = mapper.createObjectNode().put("clientOrderId", clientOrderId)
                .put("sessionId", session.sessionId());
        if (!session.instId().isBlank()) payload.put("instId", session.instId());
        if (intent != null) payload.set("intent", intent);
        recordOrderEvent(session.accountId(), session.sessionId(), clientOrderId, null, status,
                "LIFECYCLE", message, observedAt, payload);
    }

    boolean lifecycleAllowsLegacyWhenAdmissionUnavailable(
            OkxTradingEnvironment environment, String sessionId, Instant createdAt) {
        try {
            Integer bindings = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM quant_strategy_lifecycle_session
                    WHERE environment=? AND session_id=?
                    """, Integer.class, environment.name(), sessionId);
            if (bindings != null && bindings > 0) return false;
            Long cutoff = jdbc.query("SELECT cutoff_at_ms FROM quant_strategy_legacy_scope WHERE scope_id=1",
                    result -> result.next() ? result.getLong(1) : null);
            return cutoff != null && createdAt != null
                    && createdAt.toEpochMilli() <= cutoff;
        } catch (DataAccessException unavailableOrLegacySchema) {
            return true;
        }
    }
    private void recordOrderEvent(String accountId, String sessionId, String clientOrderId, JsonNode order,
            String status, String source, String message, Instant occurredAt, JsonNode payload) {
        String exchangeId = order == null ? null : order.path("orderId").asText(null);
        String instId = order == null ? payload == null ? null : payload.path("instId").asText(null)
                : order.path("instId").asText(null);
        String traded = order == null ? "" : order.path("traded").asText("");
        String updated = order == null ? "" : order.path("updatedAt").asText("");
        String key = sha256(String.join("|", accountId, sessionId == null ? "" : sessionId, clientOrderId,
                exchangeId == null ? "" : exchangeId, status, traded, updated, source, message));
        try {
            jdbc.update(environment.tableSql("""
                    INSERT INTO quant_live_order_event
                    (account_id,session_id,client_order_id,exchange_order_id,inst_id,status,source,message,
                     occurred_at,event_key,payload) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """), accountId, sessionId, clientOrderId, exchangeId, instId, status, source,
                    trim(message), time(occurredAt), key, payload == null ? null : json(payload));
        } catch (DuplicateKeyException duplicate) {
            // The same reconciliation event is append-once.
        }
    }
    List<OrderEvent> orderEvents(String accountId) {
        return jdbc.query(environment.tableSql("""
                SELECT id,session_id,client_order_id,exchange_order_id,inst_id,status,source,message,occurred_at,payload
                FROM quant_live_order_event WHERE account_id=? ORDER BY occurred_at,id
                """), (row, index) -> new OrderEvent(row.getLong("id"), row.getString("session_id"),
                row.getString("client_order_id"), row.getString("exchange_order_id"), row.getString("inst_id"),
                row.getString("status"), row.getString("source"), row.getString("message"),
                instant(row, "occurred_at"), parseNullable(row.getString("payload"))), accountId);
    }
    List<AlertRecord> alerts(String accountId, String status, List<String> severities, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT id,fingerprint,code,severity,status,triggered_at,last_seen_at,occurrence_count,
                       acknowledged_at,acknowledged_by,resolved_at,message,scope_json,verification
                FROM quant_live_alert WHERE account_id=?""");
        List<Object> args = new ArrayList<>();
        args.add(accountId);
        appendAlertFilters(sql, args, status, severities);
        sql.append(" ORDER BY last_seen_at DESC,id DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(environment.tableSql(sql.toString()),
                (row, index) -> alert(row), args.toArray());
    }
    long countAlerts(String accountId, String status, List<String> severities) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM quant_live_alert WHERE account_id=?");
        List<Object> args = new ArrayList<>();
        args.add(accountId);
        appendAlertFilters(sql, args, status, severities);
        Long total = jdbc.queryForObject(environment.tableSql(sql.toString()), Long.class, args.toArray());
        return total == null ? 0L : total;
    }
    private static void appendAlertFilters(StringBuilder sql, List<Object> args, String status,
                                           List<String> severities) {
        if (status != null && !status.isBlank()) {
            sql.append(" AND status=?");
            args.add(status);
        }
        if (severities != null && !severities.isEmpty()) {
            sql.append(" AND severity IN (");
            for (int index = 0; index < severities.size(); index++) {
                sql.append(index == 0 ? "?" : ",?");
                args.add(severities.get(index));
            }
            sql.append(")");
        }
    }
    List<String> configuredAccounts() {
        return jdbc.queryForList(environment.tableSql("""
                SELECT DISTINCT account_id FROM quant_live_session
                UNION SELECT DISTINCT account_id FROM quant_live_alert WHERE active_key IS NOT NULL
                UNION SELECT DISTINCT account_id FROM quant_live_control WHERE active=TRUE
                """), String.class);
    }
    Optional<AlertRecord> alert(String accountId, long id) {
        return jdbc.query(environment.tableSql("""
                        SELECT id,fingerprint,code,severity,status,triggered_at,last_seen_at,occurrence_count,
                               acknowledged_at,acknowledged_by,resolved_at,message,scope_json,verification
                        FROM quant_live_alert WHERE account_id=? AND id=?
                        """), (row, index) -> alert(row), accountId, id).stream().findFirst();
    }
    Optional<AlertRecord> activeAlert(String accountId, String fingerprint) {
        return jdbc.query(environment.tableSql("""
                        SELECT id,fingerprint,code,severity,status,triggered_at,last_seen_at,occurrence_count,
                               acknowledged_at,acknowledged_by,resolved_at,message,scope_json,verification
                        FROM quant_live_alert WHERE active_key=?
                        """), (row, index) -> alert(row), accountId + "|" + fingerprint).stream().findFirst();
    }
    List<AlertRecord> unresolvedAlerts(String accountId) {
        return jdbc.query(environment.tableSql("""
                SELECT id,fingerprint,code,severity,status,triggered_at,last_seen_at,occurrence_count,
                       acknowledged_at,acknowledged_by,resolved_at,message,scope_json,verification
                FROM quant_live_alert WHERE account_id=? AND active_key IS NOT NULL
                """), (row, index) -> alert(row), accountId);
    }
    OptionalLong lastResolvedAlert(String accountId, String fingerprint) {
        Long id = jdbc.query(environment.tableSql("""
                SELECT MAX(id) FROM quant_live_alert
                WHERE account_id=? AND fingerprint=? AND status='RESOLVED'
                """), result -> result.next() ? result.getObject(1, Long.class) : null, accountId, fingerprint);
        return id == null ? OptionalLong.empty() : OptionalLong.of(id);
    }
    long insertAlert(String accountId, String fingerprint, String code, String severity, String message,
                     JsonNode scope, Instant at, Long recoveryOf) {
        String activeKey = accountId + "|" + fingerprint;
        try {
            var keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.update(connection -> {
                var statement = connection.prepareStatement(environment.tableSql("""
                        INSERT INTO quant_live_alert
                        (account_id,fingerprint,code,severity,status,active_key,triggered_at,last_seen_at,
                         occurrence_count,message,scope_json,resolved_at,verification)
                        VALUES (?,?,?,?,'ACTIVE',?,?,?,1,?,?,NULL,'CONFIRMED')
                        """), java.sql.Statement.RETURN_GENERATED_KEYS);
                statement.setString(1, accountId);
                statement.setString(2, fingerprint);
                statement.setString(3, code);
                statement.setString(4, severity);
                statement.setString(5, activeKey);
                statement.setTimestamp(6, time(at));
                statement.setTimestamp(7, time(at));
                statement.setString(8, trim(message));
                statement.setString(9, json(scope == null ? mapper.createObjectNode() : scope));
                return statement;
            }, keys);
            Number key = keys.getKey();
            return key == null ? activeAlert(accountId, fingerprint).orElseThrow().id() : key.longValue();
        } catch (DuplicateKeyException duplicate) {
            return activeAlert(accountId, fingerprint).orElseThrow().id();
        }
    }
    void touchAlert(long id, Instant at) {
        jdbc.update(environment.tableSql("""
                UPDATE quant_live_alert SET last_seen_at=?,occurrence_count=occurrence_count+1,verification='CONFIRMED'
                WHERE id=? AND active_key IS NOT NULL
                """), time(at), id);
    }
    void markAlertPending(long id) {
        jdbc.update(environment.tableSql("""
                UPDATE quant_live_alert SET verification='PENDING'
                WHERE id=? AND active_key IS NOT NULL
                """), id);
    }
    void resolveAlert(long id, Instant at) {
        jdbc.update(environment.tableSql("""
                UPDATE quant_live_alert SET status='RESOLVED',active_key=NULL,resolved_at=?
                WHERE id=? AND active_key IS NOT NULL
                """), time(at), id);
    }
    boolean acknowledgeAlert(String accountId, long id, String actor, Instant at) {
        return jdbc.update(environment.tableSql("""
                UPDATE quant_live_alert SET status='ACKNOWLEDGED',
                       acknowledged_at=COALESCE(acknowledged_at,?),acknowledged_by=COALESCE(acknowledged_by,?)
                WHERE account_id=? AND id=? AND active_key IS NOT NULL
                """), time(at), actor == null ? "unknown" : actor, accountId, id) == 1;
    }
    ProtectionState protection(String accountId) {
        return jdbc.query(environment.tableSql("""
                        SELECT active,reason,scope_json,preview_id,state_digest,triggered_at,triggered_by,
                               resumed_at,resumed_by,pending_reconcile,last_result_json,updated_at
                        FROM quant_live_control WHERE account_id=?
                        """), (row, index) -> new ProtectionState(row.getBoolean("active"), row.getString("reason"),
                        parse(row.getString("scope_json")), row.getString("preview_id"), row.getString("state_digest"),
                        instant(row, "triggered_at"), row.getString("triggered_by"), instant(row, "resumed_at"),
                        row.getString("resumed_by"), row.getBoolean("pending_reconcile"),
                        parseNullable(row.getString("last_result_json")), instant(row, "updated_at")), accountId)
                .stream().findFirst().orElseGet(() -> ProtectionState.inactive(Instant.EPOCH));
    }
    boolean protectionActive(String accountId) {
        return protection(accountId).active();
    }
    void activateProtection(String accountId, String reason, JsonNode scope, String previewId, String digest,
                            String actor, boolean pending, JsonNode result, Instant at) {
        int changed = jdbc.update(environment.tableSql("""
                UPDATE quant_live_control SET active=TRUE,reason=?,scope_json=?,preview_id=?,state_digest=?,
                       triggered_at=COALESCE(triggered_at,?),triggered_by=COALESCE(triggered_by,?),
                       pending_reconcile=?,last_result_json=?,updated_at=?
                WHERE account_id=?
                """), reason, json(scope == null ? mapper.createObjectNode() : scope), previewId, digest,
                time(at), actor, pending, result == null ? null : json(result), time(at), accountId);
        if (changed == 0) {
            jdbc.update(environment.tableSql("""
                    INSERT INTO quant_live_control
                    (account_id,active,reason,scope_json,preview_id,state_digest,triggered_at,triggered_by,
                     resumed_at,resumed_by,pending_reconcile,last_result_json,updated_at)
                    VALUES (?,TRUE,?,?,?,?,?,?,NULL,NULL,?,?,?)
                    """), accountId, reason, json(scope == null ? mapper.createObjectNode() : scope), previewId,
                    digest, time(at), actor, pending, result == null ? null : json(result), time(at));
        }
    }
    void resumeProtection(String accountId, String actor, JsonNode result, Instant at) {
        jdbc.update(environment.tableSql("""
                UPDATE quant_live_control SET active=FALSE,resumed_at=?,resumed_by=?,pending_reconcile=FALSE,
                       last_result_json=?,updated_at=? WHERE account_id=?
                """), time(at), actor, result == null ? null : json(result), time(at), accountId);
    }
    void saveActionPreview(ActionPreview preview) {
        jdbc.update(environment.tableSql("""
                INSERT INTO quant_live_action_preview
                (preview_id,kind,account_id,created_at,expires_at,state_digest,payload,consumed_at,result_json)
                VALUES (?,?,?,?,?,?,?,NULL,NULL)
                """), preview.previewId(), preview.kind(), preview.accountId(), time(preview.createdAt()),
                time(preview.expiresAt()), preview.stateDigest(), json(preview.payload()));
    }
    Optional<ActionPreview> actionPreview(String accountId, String previewId, String kind) {
        return jdbc.query(environment.tableSql("""
                        SELECT preview_id,kind,account_id,created_at,expires_at,state_digest,payload,consumed_at,result_json
                        FROM quant_live_action_preview WHERE preview_id=? AND account_id=? AND kind=?
                        """), (row, index) -> new ActionPreview(row.getString("preview_id"), row.getString("kind"),
                        row.getString("account_id"), instant(row, "created_at"), instant(row, "expires_at"),
                        row.getString("state_digest"), parse(row.getString("payload")), instant(row, "consumed_at"),
                        parseNullable(row.getString("result_json"))), previewId, accountId, kind)
                .stream().findFirst();
    }
    boolean completeActionPreview(String accountId, String previewId, String kind, JsonNode result, Instant at) {
        return jdbc.update(environment.tableSql("""
                UPDATE quant_live_action_preview SET consumed_at=?,result_json=?
                WHERE preview_id=? AND account_id=? AND kind=? AND consumed_at IS NULL
                """), time(at), json(result), previewId, accountId, kind) == 1;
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
    private static String text(String value) { return value == null ? "" : value; }
    private JsonNode parseNullable(String value) {
        return value == null ? null : parse(value);
    }
    private AlertRecord alert(ResultSet row) throws SQLException {
        return new AlertRecord(row.getLong("id"), row.getString("fingerprint"), row.getString("code"),
                row.getString("severity"), row.getString("status"), instant(row, "triggered_at"),
                instant(row, "last_seen_at"), row.getInt("occurrence_count"), instant(row, "acknowledged_at"),
                row.getString("acknowledged_by"), instant(row, "resolved_at"), row.getString("message"),
                parse(row.getString("scope_json")), row.getString("verification"));
    }
    private static String orderSignature(String value) { return value == null ? "" : value; }
    private static Instant eventTime(JsonNode order) {
        for (String field : List.of("updatedAt", "createdAt")) {
            try {
                if (order != null && order.hasNonNull(field)) return Instant.parse(order.path(field).asText());
            } catch (RuntimeException ignored) { }
        }
        return Instant.now();
    }
    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
