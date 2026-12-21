package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.stockvision.quant.QuantLiveModels.Session;

/** Environment-scoped frozen strategy versions and per-bill attribution evidence. */
final class QuantIncomeAttributionStore {
    record Version(String versionId, String sessionId, String accountId, String templateId, String strategyName,
                   String instId, String bar, String parametersDigest, Instant frozenAt, String snapshotSource) { }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final OkxTradingEnvironment environment;
    private final TransactionTemplate transactions;

    QuantIncomeAttributionStore(JdbcTemplate jdbc, ObjectMapper mapper, OkxTradingEnvironment environment) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.environment = environment;
        var dataSource = jdbc.getDataSource();
        this.transactions = dataSource == null ? null
                : new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    Version freeze(Session session) {
        List<Version> existing = jdbc.query("""
                SELECT version_id,session_id,account_id,template_id,strategy_name,inst_id,bar,parameters_digest,
                       frozen_at,snapshot_source
                FROM quant_income_strategy_version WHERE environment=? AND session_id=?
                ORDER BY frozen_at,version_id
                """, (row, index) -> new Version(row.getString("version_id"), row.getString("session_id"),
                row.getString("account_id"), row.getString("template_id"), row.getString("strategy_name"),
                row.getString("inst_id"), row.getString("bar"), row.getString("parameters_digest"),
                instant(row.getTimestamp("frozen_at")), row.getString("snapshot_source")),
                environment.name(), session.sessionId());
        if (!existing.isEmpty()) return existing.getFirst();
        String parametersDigest = QuantIncomeAttribution.parametersDigest(session.parameters(), mapper);
        String versionId = QuantIncomeAttribution.versionId(session.templateId(), session.strategyName(),
                session.instId(), session.bar(), parametersDigest);
        Instant frozenAt = session.createdAt() == null ? Instant.now() : session.createdAt();
        jdbc.update("""
                INSERT INTO quant_income_strategy_version
                (environment,version_id,session_id,account_id,template_id,strategy_name,inst_id,bar,
                 parameters_json,parameters_digest,frozen_at,snapshot_source)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, environment.name(), versionId, session.sessionId(), session.accountId(), session.templateId(),
                session.strategyName(), session.instId(), session.bar(),
                mapper.valueToTree(session.parameters()).toString(), parametersDigest, timestamp(frozenAt),
                "SESSION_CREATED_AT");
        return new Version(versionId, session.sessionId(), session.accountId(), session.templateId(),
                session.strategyName(), session.instId(), session.bar(), parametersDigest, frozenAt,
                "SESSION_CREATED_AT");
    }

    void save(JsonNode report, String accountId, Instant windowFrom, Instant windowAsOf, Instant computedAt) {
        Runnable work = () -> saveRows(report, accountId, windowFrom, windowAsOf, computedAt);
        if (transactions == null) work.run();
        else transactions.executeWithoutResult(status -> work.run());
    }

    private void saveRows(JsonNode report, String accountId, Instant windowFrom, Instant windowAsOf,
                          Instant computedAt) {
        for (JsonNode item : report.path("items")) {
            String billId = item.path("billId").asText("");
            if (billId.isBlank()) throw invalid("归因结果缺少 billId。");
            int updated = jdbc.update("""
                    UPDATE quant_income_attribution SET bill_ts=?,inst_id=?,attribution_kind=?,reason=?,session_id=?,
                      strategy_version_id=?,strategy_name=?,template_id=?,bar=?,direction=?,order_id=?,
                      client_order_id=?,fill_id=?,pnl=?,fee=?,net=?,window_from=?,window_as_of=?,computed_at=?,
                      evidence_json=?
                    WHERE environment=? AND account_id=? AND bill_id=?
                    """, item.path("ts").asLong(), item.path("instId").asText(),
                    item.path("attributionKind").asText(), item.path("reason").asText(),
                    text(item, "sessionId"), text(item, "strategyVersionId"), text(item, "strategyName"),
                    text(item, "templateId"), text(item, "bar"), text(item, "direction"), text(item, "orderId"),
                    text(item, "clientOrderId"), text(item, "fillId"), decimal(item, "pnl"), decimal(item, "fee"),
                    decimal(item, "net"), timestamp(windowFrom), timestamp(windowAsOf), timestamp(computedAt),
                    item.toString(), environment.name(), accountId, billId);
            if (updated == 0) {
                jdbc.update("""
                        INSERT INTO quant_income_attribution
                        (environment,account_id,bill_id,bill_ts,inst_id,attribution_kind,reason,session_id,
                         strategy_version_id,strategy_name,template_id,bar,direction,order_id,client_order_id,fill_id,
                         pnl,fee,net,window_from,window_as_of,computed_at,evidence_json)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, environment.name(), accountId, billId, item.path("ts").asLong(),
                        item.path("instId").asText(), item.path("attributionKind").asText(),
                        item.path("reason").asText(), text(item, "sessionId"), text(item, "strategyVersionId"),
                        text(item, "strategyName"), text(item, "templateId"), text(item, "bar"),
                        text(item, "direction"), text(item, "orderId"), text(item, "clientOrderId"),
                        text(item, "fillId"), decimal(item, "pnl"), decimal(item, "fee"), decimal(item, "net"),
                        timestamp(windowFrom), timestamp(windowAsOf), timestamp(computedAt), item.toString());
            }
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.decimalValue();
    }

    private static Timestamp timestamp(Instant value) {
        return Timestamp.from(value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
