package com.stockvision.quant;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
class QuantEquitySnapshotRepository {
    record Row(String environment, String accountId, int bucketSeconds, long bucketStartMs, long sampledAtMs,
               String currency, BigDecimal equityUsdt, BigDecimal marginUsedUsdt, String marginSource,
               Long flowFromMs, Long flowToMs, BigDecimal externalFlowInUsdt, BigDecimal externalFlowOutUsdt,
               BigDecimal externalFlowNetUsdt, Integer flowBillCount, String flowDigest, boolean flowComplete,
               boolean valuationComplete, boolean marginComplete, boolean complete, String reasonCode,
               String flowReasonCode, long createdAtMs) { }

    private static final RowMapper<Row> ROW_MAPPER = (row, index) -> new Row(
            row.getString("environment"),
            row.getString("account_id"),
            row.getInt("bucket_seconds"),
            row.getLong("bucket_start_ms"),
            row.getLong("sampled_at_ms"),
            row.getString("currency"),
            row.getBigDecimal("equity_usdt"),
            row.getBigDecimal("margin_used_usdt"),
            row.getString("margin_source"),
            nullableLong(row.getObject("flow_from_ms")),
            nullableLong(row.getObject("flow_to_ms")),
            row.getBigDecimal("external_flow_in_usdt"),
            row.getBigDecimal("external_flow_out_usdt"),
            row.getBigDecimal("external_flow_net_usdt"),
            row.getObject("flow_bill_count") == null ? null : row.getInt("flow_bill_count"),
            row.getString("flow_digest"),
            row.getBoolean("flow_complete"),
            row.getBoolean("valuation_complete"),
            row.getBoolean("margin_complete"),
            row.getBoolean("complete"),
            row.getString("reason_code"),
            row.getString("flow_reason_code"),
            row.getLong("created_at_ms"));

    private final JdbcTemplate jdbc;

    QuantEquitySnapshotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Row> findBucket(OkxTradingEnvironment environment, String accountId, long bucketStartMs) {
        List<Row> rows = jdbc.query("""
                SELECT * FROM quant_equity_snapshot
                WHERE environment=? AND account_id=? AND bucket_start_ms=?
                """, ROW_MAPPER, environment.name(), accountId, bucketStartMs);
        return rows.stream().findFirst();
    }

    Optional<Row> latestBeforeBucket(OkxTradingEnvironment environment, String accountId, long bucketStartMs) {
        List<Row> rows = jdbc.query("""
                SELECT * FROM quant_equity_snapshot
                WHERE environment=? AND account_id=? AND bucket_start_ms<?
                ORDER BY bucket_start_ms DESC LIMIT 1
                """, ROW_MAPPER, environment.name(), accountId, bucketStartMs);
        return rows.stream().findFirst();
    }

    Optional<Row> latestSampleBefore(OkxTradingEnvironment environment, String accountId, long sampledAtMs) {
        List<Row> rows = jdbc.query("""
                SELECT * FROM quant_equity_snapshot
                WHERE environment=? AND account_id=? AND sampled_at_ms<?
                ORDER BY sampled_at_ms DESC LIMIT 1
                """, ROW_MAPPER, environment.name(), accountId, sampledAtMs);
        return rows.stream().findFirst();
    }

    Row insertIfAbsent(Row row) {
        try {
            jdbc.update("""
                    INSERT INTO quant_equity_snapshot(
                        environment,account_id,bucket_seconds,bucket_start_ms,sampled_at_ms,currency,
                        equity_usdt,margin_used_usdt,margin_source,flow_from_ms,flow_to_ms,
                        external_flow_in_usdt,external_flow_out_usdt,external_flow_net_usdt,
                        flow_bill_count,flow_digest,flow_complete,valuation_complete,margin_complete,
                        complete,reason_code,flow_reason_code,created_at_ms
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,
                    row.environment(), row.accountId(), row.bucketSeconds(), row.bucketStartMs(), row.sampledAtMs(),
                    row.currency(), row.equityUsdt(), row.marginUsedUsdt(), row.marginSource(), row.flowFromMs(),
                    row.flowToMs(), row.externalFlowInUsdt(), row.externalFlowOutUsdt(), row.externalFlowNetUsdt(),
                    row.flowBillCount(), row.flowDigest(), row.flowComplete(), row.valuationComplete(),
                    row.marginComplete(), row.complete(), row.reasonCode(), row.flowReasonCode(), row.createdAtMs());
            return row;
        } catch (DuplicateKeyException duplicate) {
            return findBucket(OkxTradingEnvironment.valueOf(row.environment()), row.accountId(), row.bucketStartMs())
                    .orElseThrow(() -> duplicate);
        }
    }

    List<Row> range(OkxTradingEnvironment environment, String accountId, long fromBucketMs, long toBucketMs) {
        return jdbc.query("""
                SELECT * FROM quant_equity_snapshot
                WHERE environment=? AND account_id=? AND bucket_start_ms>=? AND bucket_start_ms<=?
                ORDER BY bucket_start_ms
                """, ROW_MAPPER, environment.name(), accountId, fromBucketMs, toBucketMs);
    }

    List<String> accountIds(OkxTradingEnvironment environment) {
        return jdbc.queryForList("""
                SELECT DISTINCT account_id FROM quant_equity_snapshot
                WHERE environment=? ORDER BY account_id
                """, String.class, environment.name());
    }

    private static Long nullableLong(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }
}
