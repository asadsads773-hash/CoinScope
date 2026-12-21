package com.stockvision.quant;

import static com.stockvision.quant.AutonomousResearchModels.CALL_FAILED;
import static com.stockvision.quant.AutonomousResearchModels.CALL_RESERVED;
import static com.stockvision.quant.AutonomousResearchModels.CALL_UNKNOWN;
import static com.stockvision.quant.AutonomousResearchModels.RUN_CALLING_AI;
import static com.stockvision.quant.AutonomousResearchModels.RUN_QUEUED;
import static com.stockvision.quant.AutonomousResearchModels.TASK_BLOCKED;
import static com.stockvision.quant.AutonomousResearchModels.TASK_PENDING;
import static com.stockvision.quant.AutonomousResearchModels.TASK_RUNNING;
import static com.stockvision.quant.AutonomousResearchModels.TASK_STOPPED;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class AutonomousResearchStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;
    private final ThreadLocal<String> activeLeaseOwner = new ThreadLocal<>();

    static final class LeaseLostException extends RuntimeException {
        LeaseLostException() {
            super("research run lease is no longer owned by this worker");
        }
    }

    AutonomousResearchStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        var dataSource = jdbc.getDataSource();
        this.transactions = dataSource == null ? null
                : new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    void bindLeaseOwner(String owner) {
        activeLeaseOwner.set(owner);
    }

    void clearLeaseOwner() {
        activeLeaseOwner.remove();
    }

    private void guardRun(String runId) {
        String owner = activeLeaseOwner.get();
        if (owner == null || !ownsRun(runId, owner)) throw new LeaseLostException();
    }

    private void guardTask(String taskId) {
        String runId = jdbc.queryForObject(
                "SELECT run_id FROM quant_ai_research_task WHERE task_id=?", String.class, taskId);
        guardRun(runId);
    }

    private boolean ownsRun(String runId, String owner) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_ai_research_run
                WHERE run_id=? AND lease_owner=?
                """, Long.class, runId, owner);
        return count != null && count > 0;
    }

    private static final RowMapper<AutonomousResearchModels.Run> RUN_MAPPER = (row, index) ->
            new AutonomousResearchModels.Run(
                    row.getString("run_id"),
                    row.getString("trigger_key"),
                    row.getString("trigger_type"),
                    row.getString("requested_by"),
                    row.getString("status"),
                    row.getString("proposal_id"),
                    row.getString("proposal_hash"),
                    row.getString("proposal_json"),
                    row.getString("raw_proposal_json"),
                    row.getString("validation_json"),
                    row.getString("context_json"),
                    row.getString("context_digest"),
                    row.getString("conclusion"),
                    row.getString("reason"),
                    row.getBigDecimal("model_cost_usd"),
                    row.getBigDecimal("task_resource_units"),
                    row.getString("lease_owner"),
                    instant(row.getTimestamp("lease_until")),
                    instant(row.getTimestamp("started_at")),
                    instant(row.getTimestamp("finished_at")),
                    instant(row.getTimestamp("created_at")),
                    instant(row.getTimestamp("updated_at")));

    private static final RowMapper<AutonomousResearchModels.Task> TASK_MAPPER = (row, index) ->
            new AutonomousResearchModels.Task(
                    row.getString("task_id"),
                    row.getString("run_id"),
                    row.getString("parent_task_id"),
                    row.getString("root_task_id"),
                    row.getInt("stage_order"),
                    row.getInt("task_type"),
                    row.getString("task_name"),
                    row.getString("task_key"),
                    row.getString("idempotency_key"),
                    row.getString("status"),
                    row.getString("depends_on_json"),
                    row.getString("parameters_json"),
                    row.getString("input_digest"),
                    row.getString("external_job_id"),
                    row.getInt("attempt"),
                    row.getInt("max_attempts"),
                    row.getBigDecimal("resource_units"),
                    row.getBigDecimal("estimated_cost_usd"),
                    row.getString("failure_code"),
                    row.getString("failure_message"),
                    row.getBoolean("failure_retryable"),
                    row.getString("conclusion"),
                    row.getString("admission"),
                    row.getString("outcome_json"),
                    instant(row.getTimestamp("next_poll_at")),
                    instant(row.getTimestamp("deadline_at")),
                    instant(row.getTimestamp("started_at")),
                    instant(row.getTimestamp("finished_at")),
                    instant(row.getTimestamp("created_at")),
                    instant(row.getTimestamp("updated_at")));

    private static final RowMapper<AutonomousResearchModels.Event> EVENT_MAPPER = (row, index) ->
            new AutonomousResearchModels.Event(
                    row.getLong("event_id"),
                    row.getString("run_id"),
                    row.getString("task_id"),
                    row.getLong("sequence_no"),
                    row.getString("event_type"),
                    row.getString("payload_json"),
                    instant(row.getTimestamp("created_at")));

    private static final RowMapper<AutonomousResearchModels.ModelCall> CALL_MAPPER = (row, index) ->
            new AutonomousResearchModels.ModelCall(
                    row.getString("call_id"),
                    row.getString("run_id"),
                    row.getString("idempotency_key"),
                    row.getDate("budget_day").toLocalDate(),
                    row.getString("gateway_request_id"),
                    row.getString("provider"),
                    row.getString("model"),
                    row.getString("request_digest"),
                    row.getString("status"),
                    row.getBigDecimal("reserved_cost_usd"),
                    row.getBigDecimal("actual_cost_usd"),
                    row.getString("usage_json"),
                    row.getString("failure_code"),
                    row.getString("failure_message"),
                    instant(row.getTimestamp("started_at")),
                    instant(row.getTimestamp("finished_at")));

    Optional<AutonomousResearchModels.Run> run(String runId) {
        return jdbc.query("SELECT * FROM quant_ai_research_run WHERE run_id=?", RUN_MAPPER, runId)
                .stream().findFirst();
    }

    Optional<AutonomousResearchModels.Run> runByTrigger(String triggerKey) {
        return jdbc.query("SELECT * FROM quant_ai_research_run WHERE trigger_key=?", RUN_MAPPER, triggerKey)
                .stream().findFirst();
    }

    List<AutonomousResearchModels.Run> runs(int limit) {
        int bounded = Math.max(1, Math.min(limit, 100));
        return jdbc.query("""
                SELECT * FROM quant_ai_research_run ORDER BY created_at DESC, run_id DESC LIMIT ?
                """, RUN_MAPPER, bounded);
    }

    List<AutonomousResearchModels.Run> activeRuns(int limit) {
        int bounded = Math.max(1, Math.min(limit, 100));
        return jdbc.query("""
                SELECT * FROM quant_ai_research_run
                WHERE status IN ('QUEUED','CALLING_AI','VALIDATING','RUNNING')
                ORDER BY created_at ASC, run_id ASC LIMIT ?
                """, RUN_MAPPER, bounded);
    }

    AutonomousResearchModels.Run createRun(String runId, String triggerKey, String triggerType,
                                           String requestedBy, Instant now) {
        Optional<AutonomousResearchModels.Run> existing = runByTrigger(triggerKey);
        if (existing.isPresent()) return existing.get();
        try {
            jdbc.update("""
                    INSERT INTO quant_ai_research_run(
                        run_id,trigger_key,trigger_type,requested_by,status,created_at,updated_at
                    ) VALUES (?,?,?,?,?,?,?)
                    """, runId, triggerKey, triggerType, requestedBy, RUN_QUEUED, time(now), time(now));
        } catch (DuplicateKeyException duplicate) {
            return runByTrigger(triggerKey).orElseThrow(() -> duplicate);
        }
        return run(runId).orElseThrow();
    }

    boolean claimRun(String runId, String owner, Instant now, Instant leaseUntil) {
        int changed = jdbc.update("""
                UPDATE quant_ai_research_run
                SET lease_owner=?,lease_until=?,updated_at=?
                WHERE run_id=?
                  AND status IN ('QUEUED','CALLING_AI','VALIDATING','RUNNING')
                  AND (lease_until IS NULL OR lease_until < ? OR lease_owner=?)
                """, owner, time(leaseUntil), time(now), runId, time(now), owner);
        return changed == 1;
    }

    void releaseRunLease(String runId, String owner, Instant now) {
        jdbc.update("""
                UPDATE quant_ai_research_run SET lease_owner=NULL,lease_until=NULL,updated_at=?
                WHERE run_id=? AND lease_owner=?
                """, time(now), runId, owner);
    }

    boolean renewRunLease(String runId, String owner, Instant now, Instant leaseUntil) {
        return jdbc.update("""
                UPDATE quant_ai_research_run
                SET lease_until=?,updated_at=?
                WHERE run_id=? AND lease_owner=? AND lease_until>=?
                """, time(leaseUntil), time(now), runId, owner, time(now)) == 1;
    }

    void setRunStatus(String runId, String status, String reason, Instant now) {
        guardRun(runId);
        jdbc.update("""
                UPDATE quant_ai_research_run
                SET status=?,reason=?,started_at=COALESCE(started_at,?),updated_at=?
                WHERE run_id=?
                """, status, reason, time(now), time(now), runId);
    }

    void saveContext(String runId, String contextJson, String digest, Instant now) {
        guardRun(runId);
        jdbc.update("""
                UPDATE quant_ai_research_run SET context_json=?,context_digest=?,updated_at=?
                WHERE run_id=?
                """, contextJson, digest, time(now), runId);
    }

    void saveProposal(String runId, String proposalJson, String proposalId, String proposalHash,
                      Instant now) {
        guardRun(runId);
        jdbc.update("""
                UPDATE quant_ai_research_run
                SET proposal_json=?,proposal_id=?,proposal_hash=?,updated_at=?
                WHERE run_id=?
                """, proposalJson, proposalId, proposalHash, time(now), runId);
    }

    void saveRawProposal(String runId, String rawProposalJson, Instant now) {
        guardRun(runId);
        jdbc.update("""
                UPDATE quant_ai_research_run SET raw_proposal_json=?,updated_at=?
                WHERE run_id=? AND raw_proposal_json IS NULL
                """, rawProposalJson, time(now), runId);
    }

    void saveValidation(String runId, String validationJson, Instant now) {
        guardRun(runId);
        jdbc.update("""
                UPDATE quant_ai_research_run SET validation_json=?,updated_at=? WHERE run_id=?
                """, validationJson, time(now), runId);
    }

    void finishRun(String runId, String status, String conclusion, String reason, Instant now) {
        guardRun(runId);
        BigDecimal modelCost = jdbc.queryForObject("""
                SELECT COALESCE(SUM(actual_cost_usd),0) FROM quant_ai_research_model_call
                WHERE run_id=? AND actual_cost_usd IS NOT NULL
                """, BigDecimal.class, runId);
        BigDecimal resources = jdbc.queryForObject("""
                SELECT COALESCE(SUM(resource_units),0) FROM quant_ai_research_task
                WHERE run_id=? AND resource_units IS NOT NULL
                """, BigDecimal.class, runId);
        jdbc.update("""
                UPDATE quant_ai_research_run
                SET status=?,conclusion=?,reason=?,model_cost_usd=?,task_resource_units=?,
                    lease_owner=NULL,lease_until=NULL,started_at=COALESCE(started_at,?),
                    finished_at=?,updated_at=?
                WHERE run_id=?
                """, status, conclusion, truncate(reason, 500), modelCost, resources,
                time(now), time(now), time(now), runId);
    }

    AutonomousResearchModels.BudgetSnapshot budget(LocalDate day, BigDecimal dailyLimit,
                                                    BigDecimal reservation, Instant now) {
        long unknown = jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_ai_research_model_call
                WHERE budget_day=? AND actual_cost_usd IS NULL
                  AND status IN ('UNKNOWN','FAILED')
                """, Long.class, day);
        if (unknown > 0) {
            return new AutonomousResearchModels.BudgetSnapshot(dailyLimit, null, null, true,
                    "当日存在费用未知或未结算的 AI 调用，后续调用已阻断。");
        }
        BigDecimal spent = jdbc.queryForObject("""
                SELECT COALESCE(SUM(actual_cost_usd),0) FROM quant_ai_research_model_call
                WHERE budget_day=? AND actual_cost_usd IS NOT NULL
                """, BigDecimal.class, day);
        if (spent == null) spent = BigDecimal.ZERO;
        BigDecimal activeReserved = jdbc.queryForObject("""
                SELECT COALESCE(SUM(reserved_cost_usd),0) FROM quant_ai_research_model_call
                WHERE budget_day=? AND actual_cost_usd IS NULL AND status='RESERVED'
                """, BigDecimal.class, day);
        if (activeReserved == null) activeReserved = BigDecimal.ZERO;
        long violations = jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_ai_research_model_call
                WHERE budget_day=? AND status='BUDGET_VIOLATION'
                """, Long.class, day);
        if (dailyLimit == null || dailyLimit.signum() <= 0 || reservation == null || reservation.signum() <= 0) {
            BigDecimal remaining = dailyLimit == null ? BigDecimal.ZERO
                    : dailyLimit.subtract(spent).subtract(activeReserved).max(BigDecimal.ZERO);
            return new AutonomousResearchModels.BudgetSnapshot(dailyLimit, spent,
                    remaining, true, "AI 日预算或单轮最坏费用未配置，已阻断调用。");
        }
        BigDecimal remaining = dailyLimit.subtract(spent).subtract(activeReserved);
        boolean blocked = violations > 0 || remaining.compareTo(reservation) < 0;
        String reason = violations > 0 ? "当日模型调用曾超出预留或预算，后续调用已阻断。"
                : blocked ? "当日剩余 AI 预算不足以覆盖本轮最坏费用。" : null;
        return new AutonomousResearchModels.BudgetSnapshot(dailyLimit, spent, remaining.max(BigDecimal.ZERO),
                blocked, reason);
    }

    AutonomousResearchModels.BudgetSnapshot reserveCall(
            AutonomousResearchModels.ModelCall call, BigDecimal dailyLimit) {
        guardRun(call.runId());
        if (transactions == null) return reserveCallInTransaction(call, dailyLimit);
        return transactions.execute(status -> reserveCallInTransaction(call, dailyLimit));
    }

    private AutonomousResearchModels.BudgetSnapshot reserveCallInTransaction(
            AutonomousResearchModels.ModelCall call, BigDecimal dailyLimit) {
        try {
            jdbc.update("""
                    INSERT INTO quant_ai_research_budget(
                        budget_day,daily_limit_usd,reserved_usd,spent_usd,updated_at
                    ) VALUES (?,?,0,0,?)
                    """, call.budgetDay(), dailyLimit, time(call.startedAt()));
        } catch (DuplicateKeyException existingDay) {
            // The row is locked below; configured daily limit is refreshed after lock.
        }
        jdbc.queryForObject("""
                SELECT daily_limit_usd FROM quant_ai_research_budget
                WHERE budget_day=? FOR UPDATE
                """, BigDecimal.class, call.budgetDay());
        jdbc.update("""
                UPDATE quant_ai_research_budget SET daily_limit_usd=?,updated_at=?
                WHERE budget_day=?
                """, dailyLimit, time(call.startedAt()), call.budgetDay());
        AutonomousResearchModels.BudgetSnapshot snapshot = budget(
                call.budgetDay(), dailyLimit, call.reservedCostUsd(), call.startedAt());
        if (snapshot.blocked()) return snapshot;
        try {
            jdbc.update("""
                    INSERT INTO quant_ai_research_model_call(
                        call_id,run_id,idempotency_key,budget_day,request_digest,status,
                        reserved_cost_usd,started_at
                    ) VALUES (?,?,?,?,?,?,?,?)
                    """, call.callId(), call.runId(), call.idempotencyKey(), call.budgetDay(),
                    call.requestDigest(), CALL_RESERVED, call.reservedCostUsd(), time(call.startedAt()));
        } catch (DuplicateKeyException duplicate) {
            Optional<AutonomousResearchModels.ModelCall> existing =
                    activeReservedCall(call.runId());
            if (existing.isPresent() && existing.get().idempotencyKey().equals(call.idempotencyKey())) {
                return budget(call.budgetDay(), dailyLimit, call.reservedCostUsd(), call.startedAt());
            }
            throw duplicate;
        }
        jdbc.update("""
                UPDATE quant_ai_research_budget
                SET reserved_usd=reserved_usd+?,updated_at=?
                WHERE budget_day=?
                """, call.reservedCostUsd(), time(call.startedAt()), call.budgetDay());
        return new AutonomousResearchModels.BudgetSnapshot(
                snapshot.dailyLimitUsd(),
                snapshot.spentTodayUsd(),
                snapshot.remainingUsd().subtract(call.reservedCostUsd()).max(BigDecimal.ZERO),
                false,
                null);
    }

    Optional<AutonomousResearchModels.ModelCall> activeReservedCall(String runId) {
        return jdbc.query("""
                SELECT * FROM quant_ai_research_model_call
                WHERE run_id=? AND status='RESERVED' AND finished_at IS NULL
                ORDER BY started_at ASC
                """, CALL_MAPPER, runId).stream().findFirst();
    }

    void settleCall(String callId, String status, String provider, String model,
                    BigDecimal actualCostUsd, String usageJson, String failureCode, String gatewayRequestId,
                    String failureMessage, Instant now) {
        if (transactions == null) {
            settleCallInTransaction(callId, status, provider, model, actualCostUsd, usageJson,
                    failureCode, gatewayRequestId, failureMessage, now);
            return;
        }
        transactions.executeWithoutResult(transaction -> settleCallInTransaction(
                callId, status, provider, model, actualCostUsd, usageJson,
                failureCode, gatewayRequestId, failureMessage, now));
    }

    private void settleCallInTransaction(
            String callId, String status, String provider, String model,
            BigDecimal actualCostUsd, String usageJson, String failureCode, String gatewayRequestId,
            String failureMessage, Instant now) {
        var rows = jdbc.queryForList("""
                SELECT status,reserved_cost_usd,actual_cost_usd,budget_day
                FROM quant_ai_research_model_call WHERE call_id=? FOR UPDATE
                """, callId);
        if (rows.isEmpty()) return;
        var existing = rows.getFirst();
        String previousStatus = existing.get("status") == null ? "" : existing.get("status").toString();
        BigDecimal previousReserved = existing.get("reserved_cost_usd") instanceof BigDecimal value
                ? value : BigDecimal.ZERO;
        BigDecimal previousActual = existing.get("actual_cost_usd") instanceof BigDecimal value
                ? value : BigDecimal.ZERO;
        jdbc.update("""
                UPDATE quant_ai_research_model_call
                SET status=?,provider=?,model=?,actual_cost_usd=?,usage_json=?,
                    gateway_request_id=?,failure_code=?,failure_message=?,finished_at=?
                WHERE call_id=?
                """, status, truncate(provider, 80), truncate(model, 160), actualCostUsd, usageJson,
                truncate(gatewayRequestId, 64), truncate(failureCode, 80), truncate(failureMessage, 500),
                time(now), callId);
        BigDecimal releaseReserved = CALL_RESERVED.equals(previousStatus) ? previousReserved : BigDecimal.ZERO;
        BigDecimal spentDelta = actualCostUsd == null ? BigDecimal.ZERO
                : actualCostUsd.subtract(previousActual);
        jdbc.update("""
                UPDATE quant_ai_research_budget
                SET reserved_usd=GREATEST(reserved_usd-?,0),
                    spent_usd=spent_usd+?,updated_at=?
                WHERE budget_day=?
                """, releaseReserved, spentDelta, time(now), existing.get("budget_day"));
    }

    List<AutonomousResearchModels.ModelCall> calls(String runId) {
        return jdbc.query("""
                SELECT * FROM quant_ai_research_model_call WHERE run_id=? ORDER BY started_at ASC
                """, CALL_MAPPER, runId);
    }

    List<AutonomousResearchModels.Task> ensurePlan(
            String runId, List<AutonomousResearchModels.PlanTask> plan, String proposalHash,
            int maxAttempts, Instant now) {
        guardRun(runId);
        if (plan.isEmpty() || plan.size() > 5) throw new IllegalArgumentException("invalid research task plan");
        Runnable work = () -> {
            String rootTaskId = taskId(runId, plan.getFirst().taskKey());
            String previousId = null;
            int order = 1;
            for (AutonomousResearchModels.PlanTask item : plan) {
                String taskId = taskId(runId, item.taskKey());
                String dependsOn = previousId == null ? "[]" : json(List.of(previousId));
                String idempotency = "v12-ai-" + proposalHash.substring(0, 16) + "-" + item.taskType()
                        + "-" + taskId;
                try {
                    jdbc.update("""
                            INSERT INTO quant_ai_research_task(
                                task_id,run_id,parent_task_id,root_task_id,stage_order,task_type,
                                task_name,task_key,idempotency_key,status,depends_on_json,parameters_json,
                                input_digest,attempt,max_attempts,created_at,updated_at
                            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                            """, taskId, runId, previousId, rootTaskId, order, item.taskType(),
                            item.taskName(), item.taskKey(), idempotency,
                            order == 1 ? TASK_PENDING : TASK_BLOCKED, dependsOn, item.parametersJson(),
                            item.inputDigest(), 0, maxAttempts, time(now), time(now));
                } catch (DuplicateKeyException duplicate) {
                    Optional<AutonomousResearchModels.Task> existing = task(taskId);
                    if (existing.isEmpty() || !existing.get().runId().equals(runId)
                            || !existing.get().inputDigest().equals(item.inputDigest())) {
                        throw duplicate;
                    }
                }
                previousId = taskId;
                order++;
            }
        };
        if (transactions == null) work.run(); else transactions.executeWithoutResult(status -> work.run());
        return tasks(runId);
    }

    List<AutonomousResearchModels.Task> tasks(String runId) {
        return jdbc.query("""
                SELECT * FROM quant_ai_research_task WHERE run_id=? ORDER BY stage_order ASC
                """, TASK_MAPPER, runId);
    }

    Optional<AutonomousResearchModels.Task> task(String taskId) {
        return jdbc.query("SELECT * FROM quant_ai_research_task WHERE task_id=?", TASK_MAPPER, taskId)
                .stream().findFirst();
    }

    void markTaskPending(String taskId, Instant now) {
        guardTask(taskId);
        jdbc.update("""
                UPDATE quant_ai_research_task SET status=?,updated_at=?
                WHERE task_id=? AND status='BLOCKED'
                """, TASK_PENDING, time(now), taskId);
    }

    void beginTaskAttempt(String taskId, Instant deadlineAt, Instant now) {
        guardTask(taskId);
        jdbc.update("""
                UPDATE quant_ai_research_task
                SET status=?,external_job_id=NULL,attempt=attempt+1,started_at=COALESCE(started_at,?),
                    deadline_at=COALESCE(deadline_at,?),next_poll_at=?,
                    failure_code=NULL,failure_message=NULL,failure_retryable=FALSE,updated_at=?
                WHERE task_id=? AND status IN ('PENDING','RUNNING')
                """, TASK_RUNNING, time(now), time(deadlineAt), time(now), time(now), taskId);
    }

    void attachExternalJob(String taskId, String externalJobId, String inputDigest,
                           Instant nextPollAt, Instant now) {
        guardTask(taskId);
        jdbc.update("""
                UPDATE quant_ai_research_task
                SET external_job_id=?,input_digest=?,next_poll_at=?,updated_at=?
                WHERE task_id=? AND status='RUNNING'
                """, externalJobId, inputDigest, time(nextPollAt), time(now), taskId);
    }

    void saveTaskParameters(String taskId, String parametersJson, Instant now) {
        guardTask(taskId);
        jdbc.update("""
                UPDATE quant_ai_research_task SET parameters_json=?,updated_at=?
                WHERE task_id=?
                """, parametersJson, time(now), taskId);
    }

    void retryTask(String taskId, String code, String message, Instant now) {
        guardTask(taskId);
        jdbc.update("""
                UPDATE quant_ai_research_task
                SET status=?,failure_code=?,failure_message=?,failure_retryable=TRUE,
                    next_poll_at=NULL,deadline_at=NULL,finished_at=NULL,updated_at=?
                WHERE task_id=? AND status='RUNNING'
                """, TASK_PENDING, truncate(code, 80), truncate(message, 500), time(now), taskId);
    }

    void noteTaskRetry(String taskId, String code, String message, Instant now) {
        guardTask(taskId);
        jdbc.update("""
                UPDATE quant_ai_research_task
                SET attempt=attempt+1,failure_code=?,failure_message=?,failure_retryable=TRUE,updated_at=?
                WHERE task_id=? AND status='RUNNING'
                """, truncate(code, 80), truncate(message, 500), time(now), taskId);
    }

    void finishTask(String taskId, String status, String admission, String conclusion,
                    String outcomeJson, BigDecimal resourceUnits, BigDecimal estimatedCostUsd,
                    String failureCode, String failureMessage, boolean retryable, Instant now) {
        guardTask(taskId);
        jdbc.update("""
                UPDATE quant_ai_research_task
                SET status=?,admission=?,conclusion=?,outcome_json=?,resource_units=?,
                    estimated_cost_usd=?,failure_code=?,failure_message=?,failure_retryable=?,
                    next_poll_at=NULL,finished_at=?,updated_at=?
                WHERE task_id=?
                """, status, truncate(admission, 24), truncate(conclusion, 32), outcomeJson,
                resourceUnits, estimatedCostUsd, truncate(failureCode, 80),
                truncate(failureMessage, 500), retryable, time(now), time(now), taskId);
    }

    void scheduleTaskPoll(String taskId, Instant nextPollAt, int backoffSeconds, String code,
                          String message, Instant now) {
        guardTask(taskId);
        jdbc.update("""
                UPDATE quant_ai_research_task
                SET next_poll_at=?,failure_code=?,failure_message=?,updated_at=?
                WHERE task_id=? AND status='RUNNING'
                """, time(nextPollAt), truncate(code, 80), truncate(message, 500),
                time(now), taskId);
    }

    void stopFollowingTasks(String runId, int afterOrder, Instant now) {
        guardRun(runId);
        jdbc.update("""
                UPDATE quant_ai_research_task SET status=?,updated_at=?
                WHERE run_id=? AND stage_order>? AND status IN ('BLOCKED','PENDING')
                """, TASK_STOPPED, time(now), runId, afterOrder);
    }

    void appendEvent(String runId, String taskId, String eventType, JsonNode payload, Instant now) {
        Runnable work = () -> {
            Long next = jdbc.queryForObject("""
                    SELECT COALESCE(MAX(sequence_no),0)+1 FROM quant_ai_research_event WHERE run_id=?
                    """, Long.class, runId);
            jdbc.update("""
                    INSERT INTO quant_ai_research_event(
                        run_id,task_id,sequence_no,event_type,payload_json,created_at
                    ) VALUES (?,?,?,?,?,?)
                    """, runId, taskId, next, eventType, json(payload == null ? mapper.createObjectNode() : payload),
                    time(now));
        };
        if (transactions == null) work.run(); else transactions.executeWithoutResult(status -> work.run());
    }

    List<AutonomousResearchModels.Event> events(String runId) {
        return jdbc.query("""
                SELECT * FROM quant_ai_research_event WHERE run_id=? ORDER BY sequence_no ASC
                """, EVENT_MAPPER, runId);
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("cannot serialize autonomous research state", error);
        }
    }

    private static String taskId(String runId, String taskKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((runId + ":" + taskKey).getBytes(StandardCharsets.UTF_8));
            ByteBuffer bytes = ByteBuffer.wrap(digest);
            long high = bytes.getLong();
            long low = bytes.getLong();
            high = (high & 0xffffffffffff0fffL) | 0x0000000000005000L;
            low = (low & 0x3fffffffffffffffL) | 0x8000000000000000L;
            return new UUID(high, low).toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Timestamp time(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static String truncate(String value, int maximum) {
        if (value == null) return null;
        return value.length() <= maximum ? value : value.substring(0, maximum);
    }
}
