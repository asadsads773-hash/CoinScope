package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Immutable forward-validation observations, baselines, fills and sealed results. */
final class QuantForwardValidationStore {
    private static final Instant NULL_CURSOR = Instant.parse("1970-01-01T00:00:00Z");

    record OrderRow(String sessionId, String accountId, String clientOrderId,
                    String exchangeOrderId, String lifecycleVersionId, String strategyDigest,
                    String contentDigest, Long lifecycleBoundAtMs, String instId,
                    String posSide, boolean reduceOnly, String offset, BigDecimal volume,
                    BigDecimal traded, Instant createdAt) {
        QuantForwardValidation.OrderLink link() {
            return new QuantForwardValidation.OrderLink(sessionId, lifecycleVersionId,
                    strategyDigest, instId, exchangeOrderId, clientOrderId, posSide, reduceOnly,
                    offset, volume, traded, createdAt);
        }
    }

    record DueObservation(QuantForwardValidation.Observation observation, Instant cursorTime,
                          Instant lastSampledAt) { }

    record SealedResult(String resultId, String observationId, Instant cutoffAt,
                        Instant requiredEndAt, String modelVersion, String criteriaDigest,
                        String sourceDigest, String baselineDigest, String eventDigest,
                        String orderDigest, String fillDigest, String billDigest,
                        String conclusion, BigDecimal netProfitUsdt, BigDecimal feesUsdt,
                        BigDecimal fundingUsdt, int closedTradeCount, String evidenceJson,
                        Instant sealedAt, String sealedBy) { }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final OkxTradingEnvironment environment;
    private final TransactionTemplate transactions;

    QuantForwardValidationStore(JdbcTemplate jdbc, ObjectMapper mapper,
                                OkxTradingEnvironment environment) {
        if (environment != OkxTradingEnvironment.DEMO) {
            throw new IllegalArgumentException("Forward validation is limited to OKX demo.");
        }
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.environment = environment;
        var dataSource = jdbc.getDataSource();
        this.transactions = dataSource == null ? null
                : new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    QuantForwardValidationStore(JdbcTemplate jdbc, ObjectMapper mapper,
                                OkxTradingEnvironment environment,
                                PlatformTransactionManager transactionManager) {
        if (environment != OkxTradingEnvironment.DEMO) {
            throw new IllegalArgumentException("Forward validation is limited to OKX demo.");
        }
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.environment = environment;
        this.transactions = transactionManager == null ? null
                : new TransactionTemplate(transactionManager);
    }

    QuantForwardValidation.Observation insertObservation(
            QuantForwardValidation.Observation observation, String criteriaJson) {
        List<QuantForwardValidation.Observation> existing = jdbc.query("""
                SELECT * FROM quant_forward_observation
                WHERE environment=? AND account_id=? AND session_id=?
                  AND strategy_version_id=? AND start_at=?
                """, (row, index) -> observation(row), environment.name(),
                observation.accountId(), observation.sessionId(),
                observation.lifecycleVersionId(), timestamp(observation.startAt()));
        if (!existing.isEmpty()) {
            QuantForwardValidation.Observation previous = existing.getFirst();
            if (previous.criteria().equals(observation.criteria())
                    && previous.criteriaDigest().equals(observation.criteriaDigest())
                    && previous.strategyDigest().equals(observation.strategyDigest())
                    && previous.contentDigest().equals(observation.contentDigest())
                    && previous.parametersDigest().equals(observation.parametersDigest())
                    && previous.frozenBy().equals(observation.frozenBy())) {
                return previous;
            }
            throw conflict("相同策略版本与起点已冻结不同标准或不同内容，不能覆盖原观察。");
        }
        String zeroDigest = "0".repeat(64);
        try {
            jdbc.update("""
                    INSERT INTO quant_forward_observation(
                        observation_id,environment,account_id,session_id,strategy_version_id,
                        strategy_digest,content_digest,lifecycle_bound_at_ms,template_id,
                        strategy_name,inst_id,bar,parameters_digest,start_at,frozen_at,frozen_by,
                        min_duration_days,min_closed_trades,min_net_profit_usdt,max_trading_cost_usdt,
                        max_realized_drawdown_usdt,max_evidence_gap_seconds,criteria_json,
                        criteria_digest,baseline_order_count,baseline_order_digest,
                        evidence_model_version,last_sampled_at,last_sampling_key,sampling_attempts,
                        created_at
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, observation.observationId(), observation.environment(),
                    observation.accountId(), observation.sessionId(),
                    observation.lifecycleVersionId(), observation.strategyDigest(),
                    observation.contentDigest(), observation.lifecycleBoundAtMs(),
                    observation.templateId(), observation.strategyName(), observation.instId(),
                    observation.bar(), observation.parametersDigest(),
                    timestamp(observation.startAt()), timestamp(observation.frozenAt()),
                    observation.frozenBy(), observation.criteria().minDurationDays(),
                    observation.criteria().minClosedTrades(),
                    observation.criteria().minNetProfitUsdt(),
                    observation.criteria().maxTradingCostUsdt(),
                    observation.criteria().maxRealizedDrawdownUsdt(),
                    observation.criteria().maxEvidenceGapSeconds(), criteriaJson,
                    observation.criteriaDigest(), 0, zeroDigest,
                    observation.evidenceModelVersion(), null, null, 0,
                    timestamp(observation.frozenAt()));
        } catch (DuplicateKeyException duplicate) {
            return insertObservation(observation, criteriaJson);
        }
        return observation;
    }

    List<QuantForwardValidation.Observation> observations(String accountId, int limit) {
        return jdbc.query("""
                SELECT * FROM quant_forward_observation
                WHERE environment=? AND account_id=?
                ORDER BY frozen_at DESC,observation_id DESC LIMIT ?
                """, (row, index) -> observation(row), environment.name(), accountId, limit);
    }

    Optional<QuantForwardValidation.Observation> findObservation(String accountId,
                                                                 String observationId) {
        return jdbc.query("""
                SELECT * FROM quant_forward_observation
                WHERE environment=? AND account_id=? AND observation_id=?
                """, (row, index) -> observation(row), environment.name(), accountId, observationId)
                .stream().findFirst();
    }

    List<DueObservation> dueObservations(String accountId, Instant cutoff, Instant dueBefore,
                                         Instant afterCursor, String afterAccount,
                                         String afterObservation, int limit) {
        String account = accountId == null || accountId.isBlank() ? null : accountId;
        String afterAcc = afterAccount == null ? "" : afterAccount;
        String afterObs = afterObservation == null ? "" : afterObservation;
        if (afterObservation == null || afterObservation.isBlank()) {
            return jdbc.query("""
                    SELECT o.*,COALESCE(o.last_sampled_at,TIMESTAMP '1970-01-01 00:00:00') AS cursor_time
                    FROM quant_forward_observation o
                    LEFT JOIN quant_forward_sealed_result r ON r.observation_id=o.observation_id
                    WHERE o.environment=? AND r.observation_id IS NULL
                      AND (? IS NULL OR o.account_id=?)
                      AND o.start_at<=?
                      AND (o.last_sampled_at IS NULL OR o.last_sampled_at<=?)
                    ORDER BY cursor_time,o.account_id,o.observation_id
                    LIMIT ?
                    """, (row, index) -> new DueObservation(observation(row),
                    instant(row.getTimestamp("cursor_time")),
                    instant(row.getTimestamp("last_sampled_at"))), environment.name(), account,
                    account, timestamp(cutoff), timestamp(dueBefore), limit);
        }
        Instant cursor = afterCursor == null ? NULL_CURSOR : afterCursor;
        return jdbc.query("""
                SELECT o.*,COALESCE(o.last_sampled_at,TIMESTAMP '1970-01-01 00:00:00') AS cursor_time
                FROM quant_forward_observation o
                LEFT JOIN quant_forward_sealed_result r ON r.observation_id=o.observation_id
                WHERE o.environment=? AND r.observation_id IS NULL
                  AND (? IS NULL OR o.account_id=?)
                  AND o.start_at<=?
                  AND (o.last_sampled_at IS NULL OR o.last_sampled_at<=?)
                  AND (
                      COALESCE(o.last_sampled_at,TIMESTAMP '1970-01-01 00:00:00')>?
                      OR (
                          COALESCE(o.last_sampled_at,TIMESTAMP '1970-01-01 00:00:00')=?
                          AND (o.account_id>? OR (o.account_id=? AND o.observation_id>?))
                      )
                  )
                ORDER BY cursor_time,o.account_id,o.observation_id
                LIMIT ?
                """, (row, index) -> new DueObservation(observation(row),
                instant(row.getTimestamp("cursor_time")),
                instant(row.getTimestamp("last_sampled_at"))), environment.name(), account,
                account, timestamp(cutoff), timestamp(dueBefore), timestamp(cursor),
                timestamp(cursor), afterAcc, afterAcc, afterObs, limit);
    }

    QuantForwardValidation.Baseline insertBaseline(String observationId,
                                                   QuantForwardValidation.Baseline baseline) {
        return baseline(observationId).map(existing -> {
            if (!existing.equals(baseline)) {
                throw conflict("观察起点基线已经固化，不能用稍后的仓位、订单或账单状态覆盖。");
            }
            return existing;
        }).orElseGet(() -> {
            try {
                jdbc.update("""
                        INSERT INTO quant_forward_baseline(
                            observation_id,frozen_at,position_count,position_qty,position_digest,
                            position_json,order_count,order_digest,pending_order_count,
                            pending_order_digest,pending_order_json,ledger_status,ledger_covered_from,
                            ledger_covered_to,ledger_digest,source_digest
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, observationId, timestamp(baseline.frozenAt()),
                        baseline.positions().size(), positionQuantity(baseline),
                        baseline.positionDigest(), baseline.positionJson(), baseline.orderCount(),
                        baseline.orderDigest(), baseline.pendingOrderCount(),
                        baseline.pendingOrderDigest(), baseline.pendingOrderJson(),
                        baseline.ledgerStatus(), timestamp(baseline.ledgerCoveredFrom()),
                        timestamp(baseline.ledgerCoveredTo()), baseline.ledgerDigest(),
                        baseline.sourceDigest());
                return baseline;
            } catch (DuplicateKeyException duplicate) {
                QuantForwardValidation.Baseline raced = baseline(observationId).orElseThrow(
                        () -> conflict("基线写入冲突，无法验证原基线。"));
                if (!raced.equals(baseline)) throw conflict("观察起点基线并发冲突。");
                return raced;
            }
        });
    }

    Optional<QuantForwardValidation.Baseline> baseline(String observationId) {
        return jdbc.query("""
                SELECT * FROM quant_forward_baseline WHERE observation_id=?
                """, (row, index) -> new QuantForwardValidation.Baseline(
                instant(row.getTimestamp("frozen_at")),
                positions(row.getString("position_json")),
                row.getString("position_digest"), row.getString("position_json"),
                row.getInt("order_count"), row.getString("order_digest"),
                row.getInt("pending_order_count"), row.getString("pending_order_digest"),
                row.getString("pending_order_json"), row.getString("ledger_status"),
                instant(row.getTimestamp("ledger_covered_from")),
                instant(row.getTimestamp("ledger_covered_to")),
                row.getString("ledger_digest"), row.getString("source_digest")),
                observationId).stream().findFirst();
    }

    QuantForwardValidation.Sample commitSample(String observationId,
                                               QuantForwardValidation.Baseline baseline,
                                               List<QuantForwardValidation.Fill> fills,
                                               QuantForwardValidation.Sample sample) {
        return execute(() -> {
            if (baseline != null) insertBaseline(observationId, baseline);
            insertFillsLocked(observationId, fills, sample.sampledAt());
            Optional<QuantForwardValidation.Sample> byKey = jdbc.query("""
                    SELECT * FROM quant_forward_observation_sample
                    WHERE observation_id=? AND sampling_key=?
                    """, (row, index) -> sampleRow(row), observationId,
                    sample.samplingKey()).stream().findFirst();
            if (byKey.isPresent()) return byKey.get();
            Optional<QuantForwardValidation.Sample> byTime = jdbc.query("""
                    SELECT * FROM quant_forward_observation_sample
                    WHERE observation_id=? AND sampled_at=?
                    """, (row, index) -> sampleRow(row), observationId,
                    timestamp(sample.sampledAt())).stream().findFirst();
            if (byTime.isPresent()) {
                if (byTime.get().equals(sample)) return byTime.get();
                throw conflict("同一采样时刻存在冲突证据，观察保持失败关闭。");
            }
            try {
                jdbc.update("""
                        INSERT INTO quant_forward_observation_sample(
                            observation_id,sampling_key,sampled_at,session_status,
                            session_updated_at,ledger_status,ledger_covered_from,
                            ledger_covered_to,strategy_version_id,baseline_frozen_at,event_count,
                            event_digest,fill_count,fill_digest,bill_count,bill_digest,
                            fill_scan_complete,evidence_model_version,evidence_digest,created_at
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, observationId, sample.samplingKey(), timestamp(sample.sampledAt()),
                        sample.sessionStatus(), timestamp(sample.sessionUpdatedAt()),
                        sample.ledgerStatus(), timestamp(sample.ledgerCoveredFrom()),
                        timestamp(sample.ledgerCoveredTo()), sample.lifecycleVersionId(),
                        timestamp(sample.baselineFrozenAt()), sample.eventCount(),
                        sample.eventDigest(), sample.fillCount(), sample.fillDigest(),
                        sample.billCount(), sample.billDigest(), sample.fillScanComplete(),
                        sample.evidenceModelVersion(), sample.evidenceDigest(),
                        timestamp(sample.sampledAt()));
            } catch (DuplicateKeyException duplicate) {
                QuantForwardValidation.Sample raced = jdbc.query("""
                        SELECT * FROM quant_forward_observation_sample
                        WHERE observation_id=? AND sampling_key=?
                        """, (row, index) -> sampleRow(row), observationId,
                        sample.samplingKey()).stream().findFirst().orElse(null);
                if (raced != null) return raced;
                throw conflict("采样证据写入并发冲突。");
            }
            int updated = jdbc.update("""
                    UPDATE quant_forward_observation
                    SET last_sampled_at=?,last_sampling_key=?,
                        sampling_attempts=sampling_attempts+1
                    WHERE observation_id=?
                      AND (last_sampled_at IS NULL OR last_sampled_at<=?)
                    """, timestamp(sample.sampledAt()), sample.samplingKey(), observationId,
                    timestamp(sample.sampledAt()));
            if (updated != 1) throw conflict("观察采样游标已被并发推进，本次证据未计为有效。");
            return sample;
        });
    }

    List<QuantForwardValidation.Sample> samples(String observationId) {
        return jdbc.query("""
                SELECT * FROM quant_forward_observation_sample
                WHERE observation_id=? ORDER BY sampled_at
                """, (row, index) -> sampleRow(row), observationId);
    }

    Optional<QuantForwardValidation.Sample> latestSample(String observationId) {
        return samples(observationId).stream()
                .max(Comparator.comparing(QuantForwardValidation.Sample::sampledAt));
    }

    List<QuantForwardValidation.Fill> fills(String accountId, Instant from, Instant to) {
        return jdbc.query("""
                SELECT * FROM quant_forward_fill
                WHERE environment=? AND account_id=? AND fill_at>=? AND fill_at<=?
                ORDER BY fill_at,inst_id,exchange_trade_id
                """, (row, index) -> fill(row), environment.name(), accountId,
                timestamp(from), timestamp(to));
    }

    List<QuantForwardValidation.Event> events(String accountId, String sessionId,
                                              String observationId, Instant from, Instant to) {
        return jdbc.query("""
                SELECT * FROM quant_forward_session_event
                WHERE environment=? AND account_id=? AND occurred_at>=? AND occurred_at<=?
                  AND (
                    observation_id=?
                    OR (session_id=? AND observation_id IS NULL)
                  )
                ORDER BY occurred_at,event_id
                """, (row, index) -> new QuantForwardValidation.Event(
                instant(row.getTimestamp("occurred_at")), row.getString("event_type"),
                row.getString("session_status"), row.getString("session_id"),
                row.getString("observation_id"), row.getString("lifecycle_version_id"),
                row.getString("event_digest")), environment.name(), accountId,
                timestamp(from), timestamp(to), observationId, sessionId);
    }

    void insertSamplingFault(String accountId, String sessionId, String observationId,
                             String reason, Instant at) {
        String status = "SAMPLING_FAULT";
        String text = reason == null ? "" : reason.substring(0, Math.min(reason.length(), 500));
        String digest = QuantForwardValidation.sha256(String.join("\u001f",
                QuantForwardValidation.EVIDENCE_MODEL_VERSION, environment.name(), accountId,
                sessionId, observationId, "SAMPLING_FAULT", status, at.toString(), text));
        String eventId = QuantForwardValidation.sha256("SAMPLING_FAULT\u001f" + observationId
                + "\u001f" + at + "\u001f" + text);
        try {
            jdbc.update("""
                    INSERT INTO quant_forward_session_event(
                        event_id,environment,account_id,session_id,observation_id,
                        lifecycle_version_id,event_type,session_status,occurred_at,reason,source,
                        event_digest
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    """, eventId, environment.name(), accountId, sessionId, observationId, null,
                    "SAMPLING_FAULT", status, timestamp(at), text, "WORKER", digest);
        } catch (DuplicateKeyException duplicate) {
            // A retried failure at the same instant is idempotent.
        }
    }

    List<OrderRow> accountOrders(String accountId) {
        return jdbc.query("""
                SELECT o.session_id,o.account_id,o.client_order_id,o.exchange_order_id,
                       o.lifecycle_version_id,o.lifecycle_strategy_digest,
                       o.lifecycle_content_digest,o.lifecycle_bound_at_ms,o.order_json,
                       o.created_at,s.inst_id
                FROM quant_live_order o
                JOIN quant_live_session s ON s.session_id=o.session_id
                WHERE o.account_id=?
                ORDER BY o.created_at,o.client_order_id
                """, (row, index) -> orderRow(row), accountId);
    }

    static String baselineOrderDigest(List<OrderRow> rows, String sessionId, Instant startAt) {
        StringBuilder canonical = new StringBuilder("V12-FORWARD-BASELINE-ORDERS-2");
        rows.stream().filter(row -> sessionId.equals(row.sessionId())
                        && row.createdAt() != null
                        && !row.createdAt().isAfter(startAt))
                .sorted(Comparator.comparing(OrderRow::createdAt)
                        .thenComparing(row -> nullToEmpty(row.clientOrderId()))
                        .thenComparing(row -> nullToEmpty(row.exchangeOrderId())))
                .forEach(row -> canonical.append('\u001e')
                        .append(nullToEmpty(row.clientOrderId())).append('\u001f')
                        .append(nullToEmpty(row.exchangeOrderId())).append('\u001f')
                        .append(nullToEmpty(row.lifecycleVersionId())).append('\u001f')
                        .append(nullToEmpty(row.strategyDigest())).append('\u001f')
                        .append(row.createdAt()));
        return QuantForwardValidation.sha256(canonical.toString());
    }

    static long baselineOrderCount(List<OrderRow> rows, String sessionId, Instant startAt) {
        return rows.stream().filter(row -> sessionId.equals(row.sessionId())
                && row.createdAt() != null && !row.createdAt().isAfter(startAt)).count();
    }

    Optional<SealedResult> sealedResult(String observationId) {
        return jdbc.query("""
                SELECT * FROM quant_forward_sealed_result WHERE observation_id=?
                """, (row, index) -> sealed(row), observationId).stream().findFirst();
    }

    Optional<SealedResult> sealedResultById(String resultId) {
        return jdbc.query("""
                SELECT * FROM quant_forward_sealed_result WHERE result_id=?
                """, (row, index) -> sealed(row), resultId).stream().findFirst();
    }

    SealedResult insertSealedResult(SealedResult result) {
        return execute(() -> {
            Optional<SealedResult> existing = sealedResult(result.observationId());
            if (existing.isPresent()) {
                if (!existing.get().equals(result)) {
                    throw conflict("该观察已有不同封存结果，禁止覆盖历史验收凭证。");
                }
                return existing.get();
            }
            try {
                jdbc.update("""
                        INSERT INTO quant_forward_sealed_result(
                            result_id,observation_id,cutoff_at,required_end_at,model_version,
                            criteria_digest,source_digest,baseline_digest,event_digest,order_digest,
                            fill_digest,bill_digest,conclusion,net_profit_usdt,fees_usdt,
                            funding_usdt,closed_trade_count,evidence_json,sealed_at,sealed_by
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, result.resultId(), result.observationId(), timestamp(result.cutoffAt()),
                        timestamp(result.requiredEndAt()), result.modelVersion(),
                        result.criteriaDigest(), result.sourceDigest(), result.baselineDigest(),
                        result.eventDigest(), result.orderDigest(), result.fillDigest(),
                        result.billDigest(), result.conclusion(), result.netProfitUsdt(),
                        result.feesUsdt(), result.fundingUsdt(), result.closedTradeCount(),
                        result.evidenceJson(), timestamp(result.sealedAt()), result.sealedBy());
                return result;
            } catch (DuplicateKeyException duplicate) {
                SealedResult raced = sealedResult(result.observationId()).orElseThrow(
                        () -> conflict("封存结果并发冲突。"));
                if (!raced.equals(result)) throw conflict("封存结果并发冲突且内容不同。");
                return raced;
            }
        });
    }

    private void insertFillsLocked(String observationId, List<QuantForwardValidation.Fill> fills,
                                   Instant now) {
        for (QuantForwardValidation.Fill fill : fills) {
            String digest = QuantForwardValidation.fillSetDigest(List.of(fill), fill.fillAt());
            List<String> existing = jdbc.query("""
                    SELECT evidence_digest FROM quant_forward_fill
                    WHERE environment=? AND account_id=? AND inst_id=? AND exchange_trade_id=?
                    """, (row, index) -> row.getString(1), environment.name(), fill.accountId(),
                    fill.instId(), fill.exchangeTradeId());
            if (!existing.isEmpty()) {
                if (!existing.getFirst().equals(digest)) {
                    throw conflict("同一成交编号存在冲突的来源内容。");
                }
                continue;
            }
            try {
                ObjectNode raw = mapper.createObjectNode()
                        .put("environment", fill.environment())
                        .put("accountId", fill.accountId())
                        .put("exchangeTradeId", fill.exchangeTradeId())
                        .put("billId", fill.billId()).put("orderId", fill.orderId())
                        .put("clientOrderId", fill.clientOrderId())
                        .put("instId", fill.instId()).put("side", fill.side())
                        .put("posSide", fill.posSide()).put("size", fill.size())
                        .put("price", fill.price()).put("fee", fill.fee())
                        .put("feeCcy", fill.feeCurrency())
                        .put("realizedPnl", fill.realizedPnl())
                        .put("fillAt", fill.fillAt().toString());
                jdbc.update("""
                        INSERT INTO quant_forward_fill(
                            environment,account_id,inst_id,exchange_trade_id,bill_id,order_id,
                            client_order_id,side,pos_side,fill_size,fill_price,fee,fee_ccy,
                            realized_pnl,fill_at,raw_json,evidence_digest,created_at
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, environment.name(), fill.accountId(), fill.instId(),
                        fill.exchangeTradeId(), nullIfBlank(fill.billId()), fill.orderId(),
                        nullIfBlank(fill.clientOrderId()), fill.side(), fill.posSide(),
                        fill.size(), fill.price(), fill.fee(), fill.feeCurrency(),
                        fill.realizedPnl(), timestamp(fill.fillAt()), raw.toString(),
                        digest, timestamp(now));
            } catch (DuplicateKeyException duplicate) {
                String raced = jdbc.queryForObject("""
                        SELECT evidence_digest FROM quant_forward_fill
                        WHERE environment=? AND account_id=? AND inst_id=? AND exchange_trade_id=?
                        """, String.class, environment.name(), fill.accountId(), fill.instId(),
                        fill.exchangeTradeId());
                if (!digest.equals(raced)) throw conflict("成交证据并发写入冲突。");
            }
        }
    }

    private QuantForwardValidation.Observation observation(java.sql.ResultSet row)
            throws java.sql.SQLException {
        QuantForwardValidation.Criteria criteria = new QuantForwardValidation.Criteria(
                row.getInt("min_duration_days"), row.getInt("min_closed_trades"),
                row.getBigDecimal("min_net_profit_usdt"),
                row.getBigDecimal("max_trading_cost_usdt"),
                row.getBigDecimal("max_realized_drawdown_usdt"),
                row.getInt("max_evidence_gap_seconds"));
        String observationId = row.getString("observation_id");
        QuantForwardValidation.Baseline baseline = baseline(observationId).orElse(null);
        String strategyDigest = row.getString("strategy_digest");
        String contentDigest = row.getString("content_digest");
        long lifecycleBound = row.getLong("lifecycle_bound_at_ms");
        boolean legacy = strategyDigest == null || contentDigest == null
                || row.wasNull() || lifecycleBound <= 0;
        String evidenceModel = row.getString("evidence_model_version");
        if (evidenceModel == null || evidenceModel.isBlank()) {
            evidenceModel = "V12-FORWARD-LEGACY-1";
        }
        return new QuantForwardValidation.Observation(observationId,
                row.getString("environment"), row.getString("account_id"),
                row.getString("session_id"), row.getString("strategy_version_id"),
                legacy ? "0".repeat(64) : strategyDigest,
                legacy ? "0".repeat(64) : contentDigest,
                legacy ? 1L : lifecycleBound, row.getString("template_id"),
                row.getString("strategy_name"), row.getString("inst_id"), row.getString("bar"),
                row.getString("parameters_digest"), instant(row.getTimestamp("start_at")),
                instant(row.getTimestamp("frozen_at")), row.getString("frozen_by"), criteria,
                row.getString("criteria_digest"), evidenceModel, baseline);
    }

    private QuantForwardValidation.Sample sampleRow(java.sql.ResultSet row)
            throws java.sql.SQLException {
        Instant sampledAt = instant(row.getTimestamp("sampled_at"));
        String observationId = row.getString("observation_id");
        String key = row.getString("sampling_key");
        String eventDigest = row.getString("event_digest");
        String fillDigest = row.getString("fill_digest");
        String billDigest = row.getString("bill_digest");
        String model = row.getString("evidence_model_version");
        boolean legacy = key == null || model == null;
        return new QuantForwardValidation.Sample(sampledAt,
                legacy ? "legacy:" + sampledAt.toEpochMilli() : key,
                row.getString("session_status"), instant(row.getTimestamp("session_updated_at")),
                row.getString("ledger_status"), instant(row.getTimestamp("ledger_covered_from")),
                instant(row.getTimestamp("ledger_covered_to")), row.getString("strategy_version_id"),
                instant(row.getTimestamp("baseline_frozen_at")), row.getInt("event_count"),
                legacy ? "0".repeat(64) : eventDigest, row.getInt("fill_count"),
                legacy ? "0".repeat(64) : fillDigest, row.getInt("bill_count"),
                legacy ? "0".repeat(64) : billDigest, !legacy && row.getBoolean("fill_scan_complete"),
                legacy ? "V12-FORWARD-LEGACY-1" : model, row.getString("evidence_digest"));
    }

    private QuantForwardValidation.Fill fill(java.sql.ResultSet row) throws java.sql.SQLException {
        return new QuantForwardValidation.Fill(row.getString("environment"),
                row.getString("account_id"), row.getString("exchange_trade_id"),
                row.getString("bill_id"), row.getString("order_id"),
                row.getString("client_order_id"), row.getString("inst_id"), row.getString("side"),
                row.getString("pos_side"), row.getBigDecimal("fill_size"),
                row.getBigDecimal("fill_price"), row.getBigDecimal("fee"),
                row.getString("fee_ccy"), row.getBigDecimal("realized_pnl"),
                instant(row.getTimestamp("fill_at")));
    }

    private OrderRow orderRow(java.sql.ResultSet row) throws java.sql.SQLException {
        JsonNode order = parseNullable(row.getString("order_json"));
        String exchange = row.getString("exchange_order_id");
        if ((exchange == null || exchange.isBlank()) && order != null) {
            exchange = order.path("orderId").asText(null);
        }
        String client = row.getString("client_order_id");
        if ((client == null || client.isBlank()) && order != null) {
            client = order.path("clientOrderId").asText(null);
        }
        Long boundMs = row.getObject("lifecycle_bound_at_ms") == null ? null
                : row.getLong("lifecycle_bound_at_ms");
        return new OrderRow(row.getString("session_id"), row.getString("account_id"), client,
                exchange, row.getString("lifecycle_version_id"),
                row.getString("lifecycle_strategy_digest"),
                row.getString("lifecycle_content_digest"), boundMs, row.getString("inst_id"),
                order == null ? "" : order.path("posSide").asText(""),
                order != null && order.path("reduceOnly").asBoolean(false),
                order == null ? "" : order.path("offset").asText(""),
                decimal(order, "volume"), decimal(order, "traded"),
                instant(row.getTimestamp("created_at")));
    }

    private SealedResult sealed(java.sql.ResultSet row) throws java.sql.SQLException {
        return new SealedResult(row.getString("result_id"), row.getString("observation_id"),
                instant(row.getTimestamp("cutoff_at")),
                instant(row.getTimestamp("required_end_at")), row.getString("model_version"),
                row.getString("criteria_digest"), row.getString("source_digest"),
                row.getString("baseline_digest"), row.getString("event_digest"),
                row.getString("order_digest"), row.getString("fill_digest"),
                row.getString("bill_digest"), row.getString("conclusion"),
                row.getBigDecimal("net_profit_usdt"), row.getBigDecimal("fees_usdt"),
                row.getBigDecimal("funding_usdt"), row.getInt("closed_trade_count"),
                row.getString("evidence_json"), instant(row.getTimestamp("sealed_at")),
                row.getString("sealed_by"));
    }

    List<QuantForwardValidation.Position> positions(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonNode root = mapper.readTree(json);
            if (!root.isArray()) return List.of();
            List<QuantForwardValidation.Position> result = new ArrayList<>();
            for (JsonNode item : root) {
                result.add(new QuantForwardValidation.Position(
                        item.path("instId").asText(), item.path("posSide").asText(),
                        item.path("quantity").decimalValue(),
                        item.path("averagePrice").decimalValue()));
            }
            return List.copyOf(result);
        } catch (Exception exception) {
            throw conflict("基线持仓证据无法解析。");
        }
    }

    static BigDecimal positionQuantity(QuantForwardValidation.Baseline baseline) {
        return baseline.positions().stream().map(QuantForwardValidation.Position::quantity)
                .map(BigDecimal::abs).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    static String digestPositions(List<QuantForwardValidation.Position> positions) {
        StringBuilder canonical = new StringBuilder("V12-FORWARD-BASELINE-POSITIONS-2");
        positions.stream().sorted(Comparator.comparing(QuantForwardValidation.Position::instId)
                        .thenComparing(QuantForwardValidation.Position::posSide))
                .forEach(position -> canonical.append('\u001e')
                        .append(position.instId()).append('\u001f')
                        .append(position.posSide()).append('\u001f')
                        .append(position.quantity().stripTrailingZeros().toPlainString())
                        .append('\u001f')
                        .append(position.averagePrice().stripTrailingZeros().toPlainString()));
        return QuantForwardValidation.sha256(canonical.toString());
    }

    private <T> T execute(java.util.function.Supplier<T> action) {
        return transactions == null ? action.get() : transactions.execute(status -> action.get());
    }

    private JsonNode parseNullable(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return mapper.readTree(raw);
        } catch (Exception exception) {
            throw conflict("策略订单记录无法解析，不能用于前向归属。");
        }
    }

    private BigDecimal decimal(JsonNode node, String field) {
        if (node == null) return null;
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        try {
            return value.isNumber() ? value.decimalValue() : new BigDecimal(value.asText());
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String nullIfBlank(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
