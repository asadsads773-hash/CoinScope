package com.stockvision.quant;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class AiCallLedger {
    private static final BigDecimal MILLION = new BigDecimal("1000000");
    private static final String COLUMNS = """
            request_id, idempotency_key, call_action, actor, profile_id, model, provider_format,
            input_digest, input_preview, redaction_count, input_bytes, max_tokens, cache_key,
            cacheable, status, cache_hit, degraded, error_code, reserved_usd, committed_usd,
            cost_usd, cost_status, input_price_usd_per_million, output_price_usd_per_million,
            input_tokens, output_tokens, total_tokens, provider_request_id, result_preview,
            result_json, source_request_id, budget_month, created_at_ms, started_at_ms,
            finished_at_ms, cache_expires_at_ms, profile_revision, config_digest, estimated_usd,
            recovery_state, cost_reason
            """;
    private static final RowMapper<CallRecord> CALL_MAPPER = (rows, number) -> callRecord(rows);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AiGatewayProperties properties;
    private final Clock clock;

    AiCallLedger(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                 AiGatewayProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.properties = properties;
        this.clock = clock;
    }

    Reservation reserve(ReserveCommand command) {
        return transactions.execute(status -> reserveInTransaction(command));
    }

    Reservation rejectOrReplay(ReserveCommand command, String errorCode) {
        return transactions.execute(status -> {
            long now = clock.millis();
            BudgetRow budget = lockBudget(currentMonth(clock), now);
            Optional<CallRecord> repeated = idempotent(command.idempotencyKey());
            if (repeated.isPresent()) {
                CallRecord existing = repeated.get();
                if (!existing.callAction().equals(command.callAction())
                        || !existing.profileId().equals(command.profileId())
                        || !existing.inputDigest().equals(command.inputDigest())) {
                    return new Reservation(ReservationStatus.CONFLICT, existing, null);
                }
                if ("RESERVED".equals(existing.status()) || "DISPATCHED".equals(existing.status())) {
                    return new Reservation(ReservationStatus.IN_PROGRESS, existing, null);
                }
                return new Reservation(ReservationStatus.REPLAY, existing, null);
            }
            Optional<CallRecord> cached = cached(command.cacheKey());
            if (command.cacheable() && cached.isPresent()
                    && cached.get().cacheExpiresAtMs() != null && cached.get().cacheExpiresAtMs() > now) {
                CallRecord cacheHit = insertCacheHit(command, cached.get(), budget, now);
                return new Reservation(ReservationStatus.CACHE_HIT, cacheHit, cached.get());
            }
            return new Reservation(ReservationStatus.BUDGET_REJECTED,
                    insertRejected(command, budget, now, errorCode), null);
        });
    }

    CallRecord markDispatched(String requestId) {
        jdbc.update("""
                UPDATE quant_ai_call_audit
                   SET status='DISPATCHED', recovery_state='DISPATCHED_OUTCOME_UNKNOWN', started_at_ms=?
                 WHERE request_id=? AND status='RESERVED'
                """, clock.millis(), requestId);
        return findByRequestId(requestId).orElseThrow();
    }

    CallRecord succeed(String requestId, String resultJson, String resultPreview,
                       UsageTokens usage, String providerRequestId) {
        return transactions.execute(status -> completeInTransaction(
                requestId, resultJson, resultPreview, usage, providerRequestId,
                false, null, false, null, null));
    }

    CallRecord overLimit(String requestId, String callStatus, String errorCode,
                         UsageTokens usage, String providerRequestId) {
        return transactions.execute(status -> completeInTransaction(
                requestId, null, null, usage, providerRequestId, false, errorCode, false, null,
                callStatus));
    }

    CallRecord fail(String requestId, String callStatus, String errorCode, boolean ambiguousOutcome) {
        return transactions.execute(status ->
                failureInTransaction(requestId, callStatus, errorCode, ambiguousOutcome));
    }

    CallRecord degrade(String requestId, CallRecord staleCache, String errorCode,
                       boolean ambiguousOutcome) {
        return transactions.execute(status -> completeInTransaction(
                requestId, staleCache.resultJson(), staleCache.resultPreview(), new UsageTokens(null, null, null),
                staleCache.providerRequestId(), true, errorCode, ambiguousOutcome, staleCache.requestId(), null));
    }

    void openCircuit(String reason) {
        transactions.executeWithoutResult(status ->
                openCircuit(currentMonth(clock), truncate(reason, 64), clock.millis()));
    }

    List<CallRecord> recoverable(int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM quant_ai_call_audit "
                        + "WHERE status IN ('RESERVED','DISPATCHED') AND finished_at_ms IS NULL "
                        + "ORDER BY created_at_ms ASC LIMIT ?", CALL_MAPPER, Math.max(1, Math.min(limit, 200)));
    }

    CallRecord markUnknown(String requestId, String reason) {
        return transactions.execute(status -> {
            long now = clock.millis();
            CallRecord record = findByRequestId(requestId).orElseThrow();
            if (!active(record)) return record;
            boolean dispatched = "DISPATCHED".equals(record.status());
            BudgetRow budget = lockExistingBudget(record.budgetMonth(), now);
            BigDecimal charge = dispatched ? record.reservedUsd() : BigDecimal.ZERO;
            settleBudget(budget, record.reservedUsd(), charge, now);
            jdbc.update("""
                    UPDATE quant_ai_call_audit
                       SET status=?, error_code=?, recovery_state=?, cost_status=?, cost_usd=?,
                           committed_usd=?, cost_reason=?, finished_at_ms=?
                     WHERE request_id=? AND status IN ('RESERVED','DISPATCHED') AND finished_at_ms IS NULL
                    """, dispatched ? "AI_OUTCOME_UNKNOWN" : "AI_NOT_DISPATCHED",
                    dispatched ? "AI_RESTART_OUTCOME_UNKNOWN" : "AI_RESTART_NOT_DISPATCHED",
                    dispatched ? "OUTCOME_UNKNOWN" : "NOT_DISPATCHED",
                    dispatched ? "UNKNOWN" : "ZERO",
                    dispatched ? null : BigDecimal.ZERO, charge, truncate(reason, 128), now, requestId);
            return findByRequestId(requestId).orElseThrow();
        });
    }

    Optional<CallRecord> findByRequestId(String requestId) {
        return queryOne("SELECT " + COLUMNS + " FROM quant_ai_call_audit WHERE request_id = ?", requestId);
    }

    List<CallRecord> list(String requestId, int requestedLimit) {
        int limit = Math.max(1, Math.min(requestedLimit, properties.getMaxAuditRows()));
        if (requestId != null && !requestId.isBlank()) {
            return queryOne("SELECT " + COLUMNS + " FROM quant_ai_call_audit WHERE request_id = ?",
                    requestId).map(List::of).orElseGet(List::of);
        }
        return jdbc.query("SELECT " + COLUMNS
                        + " FROM quant_ai_call_audit ORDER BY created_at_ms DESC LIMIT ?",
                CALL_MAPPER, limit);
    }

    BudgetSnapshot budget() {
        return budget(currentMonth(clock));
    }

    static String currentMonth(Clock clock) {
        return YearMonth.now(clock.withZone(ZoneOffset.UTC)).toString();
    }

    static BigDecimal knownCost(UsageTokens usage, BigDecimal inputPrice, BigDecimal outputPrice) {
        if (usage == null || usage.inputTokens() == null || usage.outputTokens() == null
                || inputPrice == null || outputPrice == null) {
            return null;
        }
        BigDecimal input = new BigDecimal(usage.inputTokens()).multiply(inputPrice);
        BigDecimal output = new BigDecimal(usage.outputTokens()).multiply(outputPrice);
        return input.add(output).divide(MILLION, 8, RoundingMode.HALF_UP);
    }

    private Reservation reserveInTransaction(ReserveCommand command) {
        long now = clock.millis();
        String month = currentMonth(clock);
        BudgetRow locked = lockBudget(month, now);
        Optional<CallRecord> repeated = idempotent(command.idempotencyKey());
        if (repeated.isPresent()) {
            CallRecord existing = repeated.get();
            if (!existing.callAction().equals(command.callAction())
                    || !existing.profileId().equals(command.profileId())
                    || !existing.inputDigest().equals(command.inputDigest())) {
                return new Reservation(ReservationStatus.CONFLICT, existing, null);
            }
            if (active(existing)) {
                return new Reservation(ReservationStatus.IN_PROGRESS, existing, null);
            }
            return new Reservation(ReservationStatus.REPLAY, existing, null);
        }

        Optional<CallRecord> cached = cached(command.cacheKey());
        if (command.cacheable() && cached.isPresent()
                && cached.get().cacheExpiresAtMs() != null && cached.get().cacheExpiresAtMs() > now) {
            CallRecord cacheHit = insertCacheHit(command, cached.get(), locked, now);
            return new Reservation(ReservationStatus.CACHE_HIT, cacheHit, cached.get());
        }

        if (locked.circuitOpen()) return circuitRejected(command, locked, now, cached.orElse(null));
        boolean direct=properties.direct(command.profileRevision(),command.callAction());
        if (!direct && locked.limitUsd().signum() <= 0) {
            CallRecord rejected = insertRejected(command, locked, now, "PAID_BUDGET_DISABLED");
            return new Reservation(ReservationStatus.BUDGET_REJECTED, rejected, cached.orElse(null));
        }
        BigDecimal afterReservation = locked.committedUsd().add(locked.reservedUsd()).add(command.reservedUsd());
        if (!direct && afterReservation.compareTo(locked.limitUsd()) > 0) {
            CallRecord rejected = insertRejected(command, locked, now, "BUDGET_EXHAUSTED");
            return new Reservation(ReservationStatus.BUDGET_REJECTED, rejected, cached.orElse(null));
        }
        BigDecimal dailyLimit = dailyLimit(locked.limitUsd());
        if (!direct && dailyUsage(month, now).add(command.reservedUsd()).compareTo(dailyLimit) > 0) {
            CallRecord rejected = insertRejected(command, locked, now, "DAILY_BUDGET_EXHAUSTED");
            return new Reservation(ReservationStatus.BUDGET_REJECTED, rejected, cached.orElse(null));
        }

        jdbc.update("""
                UPDATE quant_ai_budget
                   SET reserved_usd=?, updated_at_ms=?
                 WHERE budget_month=?
                """, locked.reservedUsd().add(command.reservedUsd()), now, month);
        insertCall(command, now, "RESERVED", command.reservedUsd(), BigDecimal.ZERO,
                "UNKNOWN", locked, null, null, null, command.reservedUsd());
        CallRecord reserved = findByRequestId(command.requestId()).orElseThrow();
        return new Reservation(ReservationStatus.RESERVED, reserved, cached.orElse(null));
    }

    private CallRecord insertCacheHit(ReserveCommand command, CallRecord source, BudgetRow budget, long now) {
        long expiry = source.cacheExpiresAtMs() == null
                ? now + properties.getCacheTtlSeconds() * 1000L
                : source.cacheExpiresAtMs();
        insertCall(command, now, "CACHE_HIT", BigDecimal.ZERO, BigDecimal.ZERO, "KNOWN",
                budget, null, source.requestId(), source, BigDecimal.ZERO);
        jdbc.update("""
                UPDATE quant_ai_call_audit
                   SET cache_hit=TRUE, input_tokens=0, output_tokens=0, total_tokens=0,
                       cost_usd=0, source_request_id=?, result_preview=?, result_json=?,
                       cache_expires_at_ms=?, finished_at_ms=?
                 WHERE request_id=?
                """, source.requestId(), source.resultPreview(), source.resultJson(), expiry, now,
                command.requestId());
        return findByRequestId(command.requestId()).orElseThrow();
    }

    private CallRecord insertRejected(ReserveCommand command, BudgetRow budget, long now, String errorCode) {
        insertCall(command, now, "BUDGET_REJECTED", BigDecimal.ZERO, BigDecimal.ZERO, "REJECTED",
                budget, errorCode, null, null, command.reservedUsd());
        return findByRequestId(command.requestId()).orElseThrow();
    }

    private Reservation circuitRejected(ReserveCommand command, BudgetRow budget, long now,
                                        CallRecord staleCache) {
        String code = budget.circuitReason() == null ? "AI_OVERAGE_CIRCUIT_OPEN" : budget.circuitReason();
        insertCall(command, now, "BUDGET_REJECTED", BigDecimal.ZERO, BigDecimal.ZERO, "REJECTED",
                budget, code, null, null, command.reservedUsd());
        CallRecord record = findByRequestId(command.requestId()).orElseThrow();
        jdbc.update("""
                UPDATE quant_ai_call_audit SET cost_reason=? WHERE request_id=?
                """, truncate("后续付费调用已关闭：" + code, 128), command.requestId());
        return new Reservation(ReservationStatus.BUDGET_REJECTED, record, staleCache);
    }

    private void insertCall(ReserveCommand command, long now, String status, BigDecimal reserved,
                            BigDecimal committed, String costStatus, BudgetRow budget, String errorCode,
                            String sourceRequestId, CallRecord cached, BigDecimal estimate) {
        jdbc.update("""
                INSERT INTO quant_ai_call_audit (
                    request_id, idempotency_key, call_action, actor, profile_id, model, provider_format,
                    input_digest, input_preview, redaction_count, input_bytes, max_tokens, cache_key,
                    cacheable, status, cache_hit, degraded, error_code, reserved_usd, committed_usd,
                    cost_usd, cost_status, input_price_usd_per_million, output_price_usd_per_million,
                    input_tokens, output_tokens, total_tokens, provider_request_id, result_preview,
                    result_json, source_request_id, profile_revision, config_digest, estimated_usd,
                    recovery_state, cost_reason, budget_month, created_at_ms, started_at_ms,
                    finished_at_ms, cache_expires_at_ms
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, command.requestId(), command.idempotencyKey(), command.callAction(), command.actor(),
                command.profileId(), command.model(), command.providerFormat(), command.inputDigest(),
                command.inputPreview(), command.redactionCount(), command.inputBytes(), command.maxTokens(),
                command.cacheKey(), command.cacheable(), status, cached != null, false, errorCode, reserved,
                committed, cached == null ? null : BigDecimal.ZERO, costStatus,
                command.pricing().inputUsdPerMillion(), command.pricing().outputUsdPerMillion(),
                null, null, null, null, cached == null ? null : cached.resultPreview(),
                cached == null ? null : cached.resultJson(), sourceRequestId,
                command.profileRevision(), command.configDigest(), estimate,
                "RESERVED".equals(status) ? "NOT_DISPATCHED" : "DEFINITE_FAILED", null,
                budget.month(), now,
                null, null, null);
    }

    private CallRecord completeInTransaction(String requestId, String resultJson, String resultPreview,
                                             UsageTokens usage, String providerRequestId,
                                             boolean degraded, String errorCode,
                                             boolean ambiguousOutcome, String staleSourceRequestId,
                                             String overLimitStatus) {
        long now = clock.millis();
        CallRecord record = findByRequestId(requestId).orElseThrow();
        if (!"DISPATCHED".equals(record.status())) return record;
        BudgetRow budget = lockExistingBudget(record.budgetMonth(), now);
        BigDecimal cost = knownCost(usage, record.inputPriceUsdPerMillion(), record.outputPriceUsdPerMillion());
        boolean known = cost != null;
        BigDecimal charge = degraded
                ? (ambiguousOutcome ? record.reservedUsd() : BigDecimal.ZERO)
                : (known ? cost : record.reservedUsd());
        boolean exceeded = known && charge.compareTo(record.reservedUsd()) > 0
                && !properties.direct(record.profileRevision(),record.callAction());
        boolean abnormal = usageAbnormal(usage);
        boolean overLimit = overLimitStatus != null;
        boolean over = overLimit || exceeded || abnormal;
        settleBudget(budget, record.reservedUsd(), charge, now);
        Long total = usage == null ? null : usage.totalTokens();
        if (total == null && usage != null && usage.inputTokens() != null && usage.outputTokens() != null) {
            total = usage.inputTokens() + usage.outputTokens();
        }
        Long inputTokens = degraded ? Long.valueOf(0) : nullable(usage == null ? null : usage.inputTokens());
        Long outputTokens = degraded ? Long.valueOf(0) : nullable(usage == null ? null : usage.outputTokens());
        String status = over ? (overLimit ? overLimitStatus : "AI_OVER_RESERVATION")
                : degraded ? "DEGRADED_CACHE" : "SUCCEEDED";
        String costStatus = degraded && !ambiguousOutcome ? "ZERO" : known ? "KNOWN" : "UNKNOWN";
        BigDecimal persistedCost = "KNOWN".equals(costStatus) ? cost
                : "ZERO".equals(costStatus) ? BigDecimal.ZERO : null;
        String reason = "AI_QUOTA_EXHAUSTED".equals(overLimitStatus) ? "供应商报告日/月额度限制"
                : "AI_USAGE_INVALID".equals(overLimitStatus) ? "供应商 usage 字段异常，费用账目按未知保留"
                : "AI_MODEL_MISMATCH".equals(overLimitStatus) ? "模型与冻结配置不一致，费用账目按未知保留"
                : abnormal ? "供应商 usage 字段异常，费用按实际账目占用"
                : exceeded ? "实际费用超过预留：" + charge + " > " + record.reservedUsd() : null;
        if (reason == null && !known) {
            reason = degraded ? "供应商调用结果未知，费用按预留保守占用"
                    : "供应商未返回可用 usage，费用按预留保守占用";
        }
        long expiry = properties.getCacheTtlSeconds() > 0
                ? now + properties.getCacheTtlSeconds() * 1000L
                : now;
        String recoveryState = over ? "OVER_LIMIT"
                : "SUCCEEDED".equals(status) || "DEGRADED_CACHE".equals(status)
                ? "COMPLETED" : "DEFINITE_FAILED";
        jdbc.update("""
                UPDATE quant_ai_call_audit
                   SET status=?, cache_hit=?, degraded=?, error_code=?, committed_usd=?, cost_usd=?,
                       cost_status=?, input_tokens=?, output_tokens=?, total_tokens=?,
                       provider_request_id=?, result_preview=?, result_json=?, source_request_id=?,
                       recovery_state=?, cost_reason=?, finished_at_ms=?, cache_expires_at_ms=?,
                       cacheable=cacheable
                 WHERE request_id=?
                """, status, degraded, degraded, over ? "AI_OVERAGE_CIRCUIT_OPEN" : errorCode,
                charge, persistedCost, costStatus,
                inputTokens, outputTokens, degraded ? Long.valueOf(0) : total,
                providerRequestId, resultPreview, resultJson,
                degraded ? staleSourceRequestId : null,
                recoveryState, reason, now, expiry, requestId);
        if (over) openCircuit(record.budgetMonth(), "AI_OVERAGE_CIRCUIT_OPEN", now);
        return findByRequestId(requestId).orElseThrow();
    }

    private CallRecord failureInTransaction(String requestId, String callStatus, String errorCode,
                                            boolean ambiguousOutcome) {
        long now = clock.millis();
        CallRecord record = findByRequestId(requestId).orElseThrow();
        if (!"DISPATCHED".equals(record.status())) return record;
        BudgetRow budget = lockExistingBudget(record.budgetMonth(), now);
        BigDecimal charge = ambiguousOutcome ? record.reservedUsd() : BigDecimal.ZERO;
        settleBudget(budget, record.reservedUsd(), charge, now);
        boolean quota = "PROVIDER_QUOTA_EXHAUSTED".equals(errorCode);
        if (quota) openCircuit(record.budgetMonth(), errorCode, now);
        jdbc.update("""
                UPDATE quant_ai_call_audit
                   SET status=?, error_code=?, committed_usd=?, cost_usd=?, cost_status=?,
                       cost_reason=?, recovery_state=?, finished_at_ms=?
                 WHERE request_id=?
                """, quota ? "AI_QUOTA_EXHAUSTED" : callStatus, quota ? "AI_OVERAGE_CIRCUIT_OPEN" : errorCode, charge,
                ambiguousOutcome ? null : BigDecimal.ZERO,
                ambiguousOutcome ? "UNKNOWN" : "ZERO",
                quota ? "供应商报告日/月额度限制，后续付费调用已关闭"
                        : ambiguousOutcome ? "调用结果未知，按预留保守占用" : "确定失败，未产生费用",
                quota ? "OVER_LIMIT" : ambiguousOutcome ? "OUTCOME_UNKNOWN" : "DEFINITE_FAILED",
                now, requestId);
        return findByRequestId(requestId).orElseThrow();
    }

    private boolean active(CallRecord record) {
        return "RESERVED".equals(record.status()) || "DISPATCHED".equals(record.status());
    }

    private static boolean usageAbnormal(UsageTokens usage) {
        if (usage == null || usage.inputTokens() == null || usage.outputTokens() == null) return false;
        return usage.totalTokens() != null && usage.totalTokens() != usage.inputTokens() + usage.outputTokens();
    }

    private void openCircuit(String month, String reason, long now) {
        jdbc.update("""
                UPDATE quant_ai_budget SET circuit_open=TRUE, circuit_reason=?, updated_at_ms=?
                 WHERE budget_month=?
                """, truncate(reason, 64), now, month);
    }

    private static String truncate(String value, int maximum) {
        if (value == null) return null;
        return value.length() <= maximum ? value : value.substring(0, maximum);
    }

    private void settleBudget(BudgetRow budget, BigDecimal reserved, BigDecimal charge, long now) {
        BigDecimal nextReserved = budget.reservedUsd().subtract(reserved).max(BigDecimal.ZERO);
        BigDecimal nextCommitted = budget.committedUsd().add(charge);
        jdbc.update("""
                UPDATE quant_ai_budget
                   SET reserved_usd=?, committed_usd=?, updated_at_ms=?
                 WHERE budget_month=?
                """, nextReserved, nextCommitted, now, budget.month());
    }

    private BudgetRow lockBudget(String month, long now) {
        try {
            jdbc.update("""
                    INSERT INTO quant_ai_budget (
                        budget_month, limit_usd, committed_usd, reserved_usd, circuit_open, updated_at_ms
                    ) VALUES (?,?,?,?,FALSE,?)
                    """, month, properties.getMonthlyBudgetUsd(), BigDecimal.ZERO, BigDecimal.ZERO, now);
        } catch (DuplicateKeyException ignored) {
            // The row already exists and is locked below.
        }
        jdbc.update("""
                UPDATE quant_ai_budget SET limit_usd=?, updated_at_ms=? WHERE budget_month=?
                """, properties.getMonthlyBudgetUsd(), now, month);
        return lockExistingBudget(month, now);
    }

    private BudgetRow lockExistingBudget(String month, long now) {
        List<BudgetRow> rows = jdbc.query("""
                SELECT budget_month, limit_usd, committed_usd, reserved_usd, circuit_open, circuit_reason
                  FROM quant_ai_budget
                 WHERE budget_month=?
                 FOR UPDATE
                """, (result, number) -> new BudgetRow(
                result.getString("budget_month"), result.getBigDecimal("limit_usd"),
                result.getBigDecimal("committed_usd"), result.getBigDecimal("reserved_usd"),
                result.getBoolean("circuit_open"), result.getString("circuit_reason")), month);
        if (rows.isEmpty()) {
            try {
                jdbc.update("""
                        INSERT INTO quant_ai_budget (
                            budget_month, limit_usd, committed_usd, reserved_usd, circuit_open, updated_at_ms
                        ) VALUES (?,?,?,?,FALSE,?)
                        """, month, properties.getMonthlyBudgetUsd(), BigDecimal.ZERO, BigDecimal.ZERO, now);
            } catch (DuplicateKeyException ignored) {
                return lockExistingBudget(month, now);
            }
            return new BudgetRow(month, properties.getMonthlyBudgetUsd(), BigDecimal.ZERO, BigDecimal.ZERO,
                    false, null);
        }
        return rows.get(0);
    }

    private Optional<CallRecord> idempotent(String key) {
        return queryOne("SELECT " + COLUMNS
                + " FROM quant_ai_call_audit WHERE idempotency_key = ? FOR UPDATE", key);
    }

    private Optional<CallRecord> cached(String cacheKey) {
        if (cacheKey == null) return Optional.empty();
        List<CallRecord> rows = jdbc.query("SELECT " + COLUMNS + """
                  FROM quant_ai_call_audit
                 WHERE cache_key=? AND cacheable=TRUE
                   AND status IN ('SUCCEEDED','CACHE_HIT','DEGRADED_CACHE')
                   AND result_json IS NOT NULL
                 ORDER BY created_at_ms DESC
                 LIMIT 1
                """, CALL_MAPPER, cacheKey);
        return rows.stream().findFirst();
    }

    private Optional<CallRecord> queryOne(String sql, Object... parameters) {
        List<CallRecord> rows = jdbc.query(sql, CALL_MAPPER, parameters);
        return rows.stream().findFirst();
    }

    private BudgetSnapshot budget(String month) {
        List<BudgetRow> rows = jdbc.query("""
                SELECT budget_month, limit_usd, committed_usd, reserved_usd, circuit_open, circuit_reason
                  FROM quant_ai_budget WHERE budget_month=?
                """, (result, number) -> new BudgetRow(
                result.getString("budget_month"), result.getBigDecimal("limit_usd"),
                result.getBigDecimal("committed_usd"), result.getBigDecimal("reserved_usd"),
                result.getBoolean("circuit_open"), result.getString("circuit_reason")), month);
        BudgetRow row = rows.isEmpty()
                ? new BudgetRow(month, properties.getMonthlyBudgetUsd(), BigDecimal.ZERO, BigDecimal.ZERO,
                        false, null)
                : rows.get(0);
        BigDecimal limit = properties.getMonthlyBudgetUsd();
        BigDecimal available = limit.subtract(row.committedUsd()).subtract(row.reservedUsd());
        BigDecimal dailyLimit = dailyLimit(limit);
        BigDecimal dailyUsed = dailyUsage(month, clock.millis());
        return new BudgetSnapshot(month, "USD", limit, row.committedUsd(), row.reservedUsd(),
                available, properties.getMaxCallCostUsd(), limit.signum() <= 0,
                available.signum() < 0, row.circuitOpen(), row.circuitReason(), dailyLimit,
                dailyUsed, properties.getMaxCallerCostUsd());
    }

    private BigDecimal dailyLimit(BigDecimal monthlyLimit) {
        return properties.getDailyBudgetUsd().signum() > 0
                ? properties.getDailyBudgetUsd() : monthlyLimit;
    }

    private BigDecimal dailyUsage(String month, long now) {
        Instant current = Instant.ofEpochMilli(now);
        long start = LocalDate.ofInstant(current, ZoneOffset.UTC)
                .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        long end = start + 86_400_000L;
        BigDecimal value = jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE WHEN status IN ('RESERVED','DISPATCHED')
                                         THEN reserved_usd ELSE committed_usd END),0)
                  FROM quant_ai_call_audit
                 WHERE budget_month=? AND created_at_ms>=? AND created_at_ms<?
                """, BigDecimal.class, month, start, end);
        return value == null ? BigDecimal.ZERO : value;
    }

    private static CallRecord callRecord(ResultSet rows) throws SQLException {
        return new CallRecord(
                rows.getString("request_id"), rows.getString("idempotency_key"),
                rows.getString("call_action"), rows.getString("actor"),
                rows.getString("profile_id"), rows.getString("model"),
                rows.getString("provider_format"), rows.getString("input_digest"),
                rows.getString("input_preview"), rows.getInt("redaction_count"),
                rows.getInt("input_bytes"), rows.getInt("max_tokens"),
                rows.getString("cache_key"), rows.getBoolean("cacheable"),
                rows.getString("status"), rows.getBoolean("cache_hit"),
                rows.getBoolean("degraded"), rows.getString("error_code"),
                rows.getBigDecimal("reserved_usd"), rows.getBigDecimal("committed_usd"),
                rows.getBigDecimal("cost_usd"), rows.getString("cost_status"),
                rows.getBigDecimal("input_price_usd_per_million"),
                rows.getBigDecimal("output_price_usd_per_million"),
                nullableLong(rows, "input_tokens"), nullableLong(rows, "output_tokens"),
                nullableLong(rows, "total_tokens"), rows.getString("provider_request_id"),
                rows.getString("result_preview"), rows.getString("result_json"),
                rows.getString("source_request_id"), rows.getString("budget_month"),
                rows.getLong("created_at_ms"), nullableLong(rows, "started_at_ms"),
                nullableLong(rows, "finished_at_ms"), nullableLong(rows, "cache_expires_at_ms"),
                rows.getString("profile_revision"), rows.getString("config_digest"),
                rows.getBigDecimal("estimated_usd"), rows.getString("recovery_state"),
                rows.getString("cost_reason"));
    }

    private static Long nullableLong(ResultSet rows, String column) throws SQLException {
        long value = rows.getLong(column);
        return rows.wasNull() ? null : value;
    }

    private static Long nullable(Long value) {
        return value;
    }

    enum ReservationStatus {
        RESERVED, CACHE_HIT, REPLAY, IN_PROGRESS, CONFLICT, BUDGET_REJECTED
    }

    record Pricing(BigDecimal inputUsdPerMillion, BigDecimal outputUsdPerMillion) {
    }

    record UsageTokens(Long inputTokens, Long outputTokens, Long totalTokens) {
    }

    record ReserveCommand(
            String requestId, String idempotencyKey, String callAction, String actor,
            String profileId, String model, String providerFormat, String inputDigest,
            String inputPreview, int redactionCount, int inputBytes, int maxTokens,
            String cacheKey, boolean cacheable, BigDecimal reservedUsd, Pricing pricing,
            String profileRevision, String configDigest) {
    }

    record Reservation(ReservationStatus status, CallRecord record, CallRecord staleCache) {
    }

    record CallRecord(
            String requestId, String idempotencyKey, String callAction, String actor,
            String profileId, String model, String providerFormat, String inputDigest,
            String inputPreview, int redactionCount, int inputBytes, int maxTokens,
            String cacheKey, boolean cacheable, String status, boolean cacheHit,
            boolean degraded, String errorCode, BigDecimal reservedUsd,
            BigDecimal committedUsd, BigDecimal costUsd, String costStatus,
            BigDecimal inputPriceUsdPerMillion, BigDecimal outputPriceUsdPerMillion,
            Long inputTokens, Long outputTokens, Long totalTokens, String providerRequestId,
            String resultPreview, String resultJson, String sourceRequestId,
            String budgetMonth, long createdAtMs, Long startedAtMs, Long finishedAtMs,
            Long cacheExpiresAtMs, String profileRevision, String configDigest, BigDecimal estimatedUsd,
            String recoveryState, String costReason) {
    }

    record BudgetSnapshot(
            String month, String currency, BigDecimal limitUsd, BigDecimal committedUsd,
            BigDecimal reservedUsd, BigDecimal availableUsd, BigDecimal maxCallCostUsd,
            boolean paidCallsDisabled, boolean overBudget, boolean circuitOpen, String circuitReason,
            BigDecimal dailyLimitUsd, BigDecimal dailyCommittedUsd, BigDecimal maxCallerCostUsd) {
    }

    private record BudgetRow(
            String month, BigDecimal limitUsd, BigDecimal committedUsd, BigDecimal reservedUsd,
            boolean circuitOpen, String circuitReason) {
    }
}
