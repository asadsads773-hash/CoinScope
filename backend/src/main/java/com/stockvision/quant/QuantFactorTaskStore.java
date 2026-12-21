package com.stockvision.quant;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Repository;

/** JDBC persistence for factor-search tasks, hypotheses, evaluations and events. */
@Repository
class QuantFactorTaskStore {
    static final String OWNER_SYSTEM = "SYSTEM";
    static final String SETTING_SCHEDULE = "FACTOR_SCAN_SCHEDULE";

    record TaskRow(String id, String ownerId, String triggerType, boolean enabled, String scheduleKey,
                   String idempotencyKey, String requestSha256, String inputSha256, String planSha256,
                   int methodVersion, int searchVersion, String codeRevision, Long closedThrough, String status,
                   int progressCompleted, int progressTotal, int eventSeq, String leaseOwner, Long leaseUntilMs,
                   int attempt, int maxAttempts, boolean cancelRequested, String requestJson, String snapshotJson,
                   String unavailableJson, String resultJson, String leakageCheckJson, String failureCode,
                   String failureReason, long createdAtMs, long updatedAtMs, Long startedAtMs, Long finishedAtMs) { }

    record TrialRow(long id, String taskId, int trialOrder, String evaluationKey, String hypothesisKey,
                    String formulaId, int formulaVersion, String formulaExpression, int lookbackBars,
                    int direction, double costBps,
                    String instId, String source, String applicableMarket, String predictionTarget, String status,
                    String stage, String reason, Double score, String costContributionJson,
                    String duplicateRelationship, String invalidationCondition, String resultJson, boolean budgeted,
                    long createdAtMs, long updatedAtMs, Long finishedAtMs) { }

    record EvaluationRow(String evaluationKey, String taskId, String ownerToken, long leaseUntilMs, String status,
                         String resultJson, String failureCode, String failureReason, long createdAtMs,
                         long updatedAtMs) { }

    record SettingRow(String key, boolean enabled, String updatedBy, long updatedAtMs) { }

    record EventRow(long id, String taskId, int sequenceNo, String kind, String message, String payloadJson,
                    long atMs) { }

    record NewTask(String id, String ownerId, String triggerType, boolean enabled, String scheduleKey,
                   String idempotencyKey, String requestSha256, String inputSha256, int methodVersion,
                   int searchVersion, String codeRevision, Long closedThrough, String status, int progressTotal,
                   int maxAttempts, String requestJson, long createdAtMs) { }

    record NewTrial(int order, String evaluationKey, String hypothesisKey, String formulaId, int formulaVersion,
                    String formulaExpression, int lookbackBars, int direction, double costBps, String instId,
                    String source, String applicableMarket, String predictionTarget,
                    String invalidationCondition, String status, String reason, boolean budgeted,
                    long createdAtMs) { }

    private static final RowMapper<TaskRow> TASK_MAPPER = (row, index) -> new TaskRow(
            row.getString("id"), row.getString("owner_id"), row.getString("trigger_type"),
            row.getBoolean("enabled"), row.getString("schedule_key"), row.getString("idempotency_key"),
            row.getString("request_sha256"), row.getString("input_sha256"), row.getString("plan_sha256"),
            row.getInt("method_version"), row.getInt("search_version"), row.getString("code_revision"),
            nullableLong(row, "closed_through"), row.getString("status"), row.getInt("progress_completed"),
            row.getInt("progress_total"), row.getInt("event_seq"), row.getString("lease_owner"),
            nullableLong(row, "lease_until_ms"), row.getInt("attempt"), row.getInt("max_attempts"),
            row.getBoolean("cancel_requested"), row.getString("request_json"), row.getString("snapshot_json"),
            row.getString("unavailable_json"), row.getString("result_json"), row.getString("leakage_check_json"),
            row.getString("failure_code"), row.getString("failure_reason"), row.getLong("created_at_ms"),
            row.getLong("updated_at_ms"), nullableLong(row, "started_at_ms"), nullableLong(row, "finished_at_ms"));

    private static final RowMapper<TrialRow> TRIAL_MAPPER = (row, index) -> new TrialRow(
            row.getLong("id"), row.getString("task_id"), row.getInt("trial_order"),
            row.getString("evaluation_key"), row.getString("hypothesis_key"), row.getString("formula_id"),
            row.getInt("formula_version"), row.getString("formula_expression"),
            row.getInt("lookback_bars"), row.getInt("direction"),
            row.getDouble("cost_bps"), row.getString("inst_id"), row.getString("source"),
            row.getString("applicable_market"), row.getString("prediction_target"), row.getString("status"),
            row.getString("stage"), row.getString("reason"), nullableDouble(row, "score"),
            row.getString("cost_contribution_json"), row.getString("duplicate_relationship"),
            row.getString("invalidation_condition"), row.getString("result_json"), row.getBoolean("budgeted"),
            row.getLong("created_at_ms"), row.getLong("updated_at_ms"), nullableLong(row, "finished_at_ms"));

    private static final RowMapper<EvaluationRow> EVALUATION_MAPPER = (row, index) -> new EvaluationRow(
            row.getString("evaluation_key"), row.getString("task_id"), row.getString("owner_token"),
            row.getLong("lease_until_ms"), row.getString("status"), row.getString("result_json"),
            row.getString("failure_code"), row.getString("failure_reason"), row.getLong("created_at_ms"),
            row.getLong("updated_at_ms"));

    private static final RowMapper<EventRow> EVENT_MAPPER = (row, index) -> new EventRow(
            row.getLong("id"), row.getString("task_id"), row.getInt("sequence_no"), row.getString("kind"),
            row.getString("message"), row.getString("payload_json"), row.getLong("at_ms"));

    private static final RowMapper<SettingRow> SETTING_MAPPER = (row, index) -> new SettingRow(
            row.getString("setting_key"), row.getBoolean("enabled"), row.getString("updated_by"),
            row.getLong("updated_at_ms"));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    QuantFactorTaskStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    Optional<TaskRow> findTask(String id) {
        return jdbc.query("SELECT * FROM quant_factor_task WHERE id=?", TASK_MAPPER, id).stream().findFirst();
    }

    Optional<TaskRow> findTaskByScheduleKey(String scheduleKey) {
        return jdbc.query("SELECT * FROM quant_factor_task WHERE schedule_key=?", TASK_MAPPER, scheduleKey)
                .stream().findFirst();
    }

    Optional<TaskRow> findTaskByIdempotency(String ownerId, String idempotencyKey) {
        return jdbc.query("SELECT * FROM quant_factor_task WHERE owner_id=? AND idempotency_key=?",
                TASK_MAPPER, ownerId, idempotencyKey).stream().findFirst();
    }

    List<TaskRow> listTasks(String ownerId) {
        return jdbc.query("""
                SELECT * FROM quant_factor_task
                WHERE owner_id=? OR owner_id=?
                ORDER BY created_at_ms DESC, id DESC LIMIT 100
                """, TASK_MAPPER, ownerId, OWNER_SYSTEM);
    }

    TaskRow insertTask(NewTask task) {
        try {
            jdbc.update("""
                    INSERT INTO quant_factor_task(
                        id,owner_id,trigger_type,enabled,schedule_key,idempotency_key,request_sha256,input_sha256,
                        plan_sha256,method_version,search_version,code_revision,closed_through,status,
                        progress_completed,progress_total,event_seq,lease_owner,lease_until_ms,attempt,max_attempts,
                        cancel_requested,request_json,snapshot_json,unavailable_json,result_json,leakage_check_json,
                        failure_code,failure_reason,created_at_ms,updated_at_ms,started_at_ms,finished_at_ms
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, task.id(), task.ownerId(), task.triggerType(), task.enabled(), task.scheduleKey(),
                    task.idempotencyKey(), task.requestSha256(), task.inputSha256(), null, task.methodVersion(),
                    task.searchVersion(), task.codeRevision(), task.closedThrough(), task.status(), 0,
                    task.progressTotal(), 0, null, null, 0, task.maxAttempts(), false, task.requestJson(), null,
                    null, null, null, null, null, task.createdAtMs(), task.createdAtMs(), null, null);
        } catch (DuplicateKeyException duplicate) {
            throw duplicate;
        }
        return findTask(task.id()).orElseThrow();
    }

    int setSnapshot(String id, String leaseOwner, int attempt, String inputSha256, Long closedThrough,
                    String snapshotJson, String unavailableJson, long now) {
        return jdbc.update("""
                UPDATE quant_factor_task SET input_sha256=?,closed_through=?,snapshot_json=?,unavailable_json=?,
                    updated_at_ms=?
                WHERE id=? AND lease_owner=? AND attempt=? AND status='RUNNING'
                """, inputSha256, closedThrough, snapshotJson, unavailableJson, now, id, leaseOwner, attempt);
    }

    int recordResearchEvidence(String id, String leaseOwner, int attempt, String planSha256, String leakageJson,
                               long now) {
        return jdbc.update("""
                UPDATE quant_factor_task SET
                    plan_sha256=COALESCE(plan_sha256,?),
                    leakage_check_json=COALESCE(leakage_check_json,?),
                    updated_at_ms=?
                WHERE id=? AND lease_owner=? AND attempt=? AND status='RUNNING'
                """, planSha256, leakageJson, now, id, leaseOwner, attempt);
    }

    int setTaskPlan(String id, String leaseOwner, int attempt, String planSha256, long now) {
        return jdbc.update("""
                UPDATE quant_factor_task SET plan_sha256=?,updated_at_ms=?
                WHERE id=? AND lease_owner=? AND attempt=? AND status='RUNNING'
                    AND (plan_sha256 IS NULL OR plan_sha256=?)
                """, planSha256, now, id, leaseOwner, attempt, planSha256);
    }

    List<TaskRow> claimable(long now, int maxAttempts) {
        return jdbc.query("""
                SELECT * FROM quant_factor_task
                WHERE enabled=1 AND cancel_requested=0
                    AND attempt < max_attempts
                    AND (status='QUEUED' OR (status='RUNNING' AND (lease_until_ms IS NULL OR lease_until_ms < ?)))
                ORDER BY created_at_ms ASC, id ASC LIMIT 5
                """, TASK_MAPPER, now);
    }

    List<TaskRow> exhaustedLeases(long now) {
        return jdbc.query("""
                SELECT * FROM quant_factor_task
                WHERE status='RUNNING' AND attempt >= max_attempts
                    AND (lease_until_ms IS NULL OR lease_until_ms < ?)
                ORDER BY created_at_ms ASC, id ASC LIMIT 5
                """, TASK_MAPPER, now);
    }

    List<TaskRow> cancelledWithExpiredLease(long now) {
        return jdbc.query("""
                SELECT * FROM quant_factor_task
                WHERE status='RUNNING' AND cancel_requested=1
                    AND (lease_until_ms IS NULL OR lease_until_ms < ?)
                ORDER BY created_at_ms ASC, id ASC LIMIT 5
                """, TASK_MAPPER, now);
    }

    int claimTask(String id, String leaseOwner, long now, long leaseUntil) {
        return jdbc.update("""
                UPDATE quant_factor_task SET status='RUNNING',lease_owner=?,lease_until_ms=?,attempt=attempt+1,
                    started_at_ms=COALESCE(started_at_ms,?),updated_at_ms=?
                WHERE id=? AND enabled=1 AND cancel_requested=0 AND attempt < max_attempts
                    AND (status='QUEUED' OR (status='RUNNING' AND (lease_until_ms IS NULL OR lease_until_ms < ?)))
                """, leaseOwner, leaseUntil, now, now, id, now);
    }

    int heartbeat(String id, String leaseOwner, int attempt, long leaseUntil, long now) {
        return jdbc.update("""
                UPDATE quant_factor_task SET lease_until_ms=?,updated_at_ms=?
                WHERE id=? AND lease_owner=? AND attempt=? AND status='RUNNING'
                """, leaseUntil, now, id, leaseOwner, attempt);
    }

    int updateProgress(String id, String leaseOwner, int attempt, int completed, int total, long now) {
        return jdbc.update("""
                UPDATE quant_factor_task SET progress_completed=?,progress_total=?,updated_at_ms=?
                WHERE id=? AND lease_owner=? AND attempt=? AND status='RUNNING'
                """, completed, total, now, id, leaseOwner, attempt);
    }

    int finishTask(String id, String leaseOwner, int attempt, String status, String resultJson,
                   String leakageCheckJson, String failureCode, String failureReason, int completed, int total,
                   long now) {
        return jdbc.update("""
                UPDATE quant_factor_task SET status=?,result_json=COALESCE(?,result_json),
                    leakage_check_json=COALESCE(?,leakage_check_json),failure_code=?,failure_reason=?,
                    progress_completed=?,progress_total=?,finished_at_ms=?,lease_until_ms=NULL,updated_at_ms=?
                WHERE id=? AND lease_owner=? AND attempt=? AND status='RUNNING'
                """, status, resultJson, leakageCheckJson, failureCode, failureReason, completed, total, now, now,
                id, leaseOwner, attempt);
    }

    int requeueForRetry(String id, String leaseOwner, int attempt, String failureCode, String failureReason,
                        long now) {
        return jdbc.update("""
                UPDATE quant_factor_task SET status='QUEUED',lease_owner=NULL,lease_until_ms=NULL,
                    failure_code=?,failure_reason=?,updated_at_ms=?
                WHERE id=? AND lease_owner=? AND attempt=? AND status='RUNNING'
                """, failureCode, failureReason, now, id, leaseOwner, attempt);
    }

    int requestCancel(String id, String ownerId, long now) {
        return jdbc.update("""
                UPDATE quant_factor_task SET
                    finished_at_ms=CASE WHEN status IN ('QUEUED','DISABLED') THEN ? ELSE finished_at_ms END,
                    enabled=CASE WHEN status IN ('QUEUED','DISABLED') THEN 0 ELSE enabled END,
                    status=CASE WHEN status IN ('QUEUED','DISABLED') THEN 'CANCELLED' ELSE status END,
                    cancel_requested=1,
                    updated_at_ms=?
                WHERE id=? AND owner_id=? AND status IN ('QUEUED','RUNNING','DISABLED')
                """, now, now, id, ownerId);
    }

    int disableQueued(String id, String ownerId, long now) {
        return jdbc.update("""
                UPDATE quant_factor_task SET enabled=0,status='DISABLED',updated_at_ms=?
                WHERE id=? AND owner_id=? AND status='QUEUED'
                """, now, id, ownerId);
    }

    int enableDisabled(String id, String ownerId, long now) {
        return jdbc.update("""
                UPDATE quant_factor_task SET enabled=1,status='QUEUED',updated_at_ms=?
                WHERE id=? AND owner_id=? AND status='DISABLED' AND cancel_requested=0
                """, now, id, ownerId);
    }

    List<TrialRow> trials(String taskId) {
        return jdbc.query("SELECT * FROM quant_factor_trial WHERE task_id=? ORDER BY trial_order",
                TRIAL_MAPPER, taskId);
    }

    List<TrialRow> priorIndependentCandidates(String hypothesisKey, String taskId) {
        return jdbc.query("""
                SELECT t.* FROM quant_factor_trial t
                JOIN quant_factor_task q ON q.id=t.task_id
                WHERE t.hypothesis_key=? AND t.task_id<>? AND t.status='CANDIDATE'
                ORDER BY t.created_at_ms ASC, t.trial_order ASC
                """, TRIAL_MAPPER, hypothesisKey, taskId);
    }

    void insertTrials(String taskId, List<NewTrial> trials) {
        if (trials.isEmpty() || !this.trials(taskId).isEmpty()) return;
        Runnable insert = () -> {
            for (NewTrial trial : trials) {
                jdbc.update("""
                        INSERT INTO quant_factor_trial(
                            task_id,trial_order,evaluation_key,hypothesis_key,formula_id,formula_version,
                            formula_expression,lookback_bars,direction,cost_bps,inst_id,source,applicable_market,
                            prediction_target,
                            status,stage,reason,score,cost_contribution_json,duplicate_relationship,
                            invalidation_condition,result_json,budgeted,created_at_ms,updated_at_ms,finished_at_ms
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, taskId, trial.order(), trial.evaluationKey(), trial.hypothesisKey(), trial.formulaId(),
                        trial.formulaVersion(), trial.formulaExpression(), trial.lookbackBars(), trial.direction(),
                        trial.costBps(), trial.instId(), trial.source(), trial.applicableMarket(),
                        trial.predictionTarget(), trial.status(), null, trial.reason(), null, null, null,
                        trial.invalidationCondition(), null, trial.budgeted(), trial.createdAtMs(),
                        trial.createdAtMs(), Set.of("BUDGET_EXHAUSTED", "FAILED").contains(trial.status())
                                ? trial.createdAtMs() : null);
            }
        };
        if (transactions == null) insert.run(); else transactions.executeWithoutResult(status -> insert.run());
    }

    int updateTrial(String taskId, int trialOrder, String leaseOwner, int attempt, String status, String stage,
                    String reason, Double score, String costContributionJson, String duplicateRelationship,
                    String invalidationCondition, String resultJson, String duplicateKey, long now) {
        return jdbc.update("""
                UPDATE quant_factor_trial SET status=?,stage=?,reason=?,score=?,
                    cost_contribution_json=COALESCE(?,cost_contribution_json),
                    duplicate_relationship=COALESCE(?,duplicate_relationship),
                    invalidation_condition=COALESCE(?,invalidation_condition),
                    result_json=COALESCE(?,result_json),updated_at_ms=?,finished_at_ms=?
                WHERE task_id=? AND trial_order=?
                    AND EXISTS (SELECT 1 FROM quant_factor_task q
                        WHERE q.id=quant_factor_trial.task_id AND q.lease_owner=? AND q.attempt=?
                            AND q.status='RUNNING')
                """, status, stage, reason, score, costContributionJson, duplicateRelationship, invalidationCondition,
                resultJson, now, now, taskId, trialOrder, leaseOwner, attempt);
    }

    int markRemainingTrials(String taskId, String leaseOwner, int attempt, String status, String reason, long now) {
        return jdbc.update("""
                UPDATE quant_factor_trial SET status=?,stage='TASK_BUDGET',reason=?,updated_at_ms=?,finished_at_ms=?
                WHERE task_id=? AND status='PENDING'
                    AND EXISTS (SELECT 1 FROM quant_factor_task q
                        WHERE q.id=quant_factor_trial.task_id AND q.lease_owner=? AND q.attempt=?
                            AND q.status='RUNNING')
                """, status, reason, now, now, taskId, leaseOwner, attempt);
    }

    Optional<EvaluationRow> findEvaluation(String evaluationKey) {
        return jdbc.query("SELECT * FROM quant_factor_evaluation WHERE evaluation_key=?",
                EVALUATION_MAPPER, evaluationKey).stream().findFirst();
    }

    record EvaluationClaim(EvaluationRow existing, String ownerToken, boolean owned) { }

    EvaluationClaim claimEvaluation(String evaluationKey, String taskId, String ownerToken, long leaseUntil,
                                    long now) {
        if (transactions != null) {
            return transactions.execute(status -> claimEvaluationInTransaction(
                    evaluationKey, taskId, ownerToken, leaseUntil, now));
        }
        return claimEvaluationInTransaction(evaluationKey, taskId, ownerToken, leaseUntil, now);
    }

    private EvaluationClaim claimEvaluationInTransaction(String evaluationKey, String taskId, String ownerToken,
                                                         long leaseUntil, long now) {
        List<EvaluationRow> rows = jdbc.query(
                "SELECT * FROM quant_factor_evaluation WHERE evaluation_key=? FOR UPDATE",
                EVALUATION_MAPPER, evaluationKey);
        if (rows.isEmpty()) {
            try {
                jdbc.update("""
                        INSERT INTO quant_factor_evaluation(
                            evaluation_key,task_id,owner_token,lease_until_ms,status,result_json,failure_code,
                            failure_reason,created_at_ms,updated_at_ms
                        ) VALUES (?,?,?,?,?,?,?,?,?,?)
                        """, evaluationKey, taskId, ownerToken, leaseUntil, "RUNNING", null, null, null, now, now);
                return new EvaluationClaim(null, ownerToken, true);
            } catch (DuplicateKeyException raced) {
                rows = jdbc.query("SELECT * FROM quant_factor_evaluation WHERE evaluation_key=? FOR UPDATE",
                        EVALUATION_MAPPER, evaluationKey);
            }
        }
        EvaluationRow existing = rows.getFirst();
        if ("RUNNING".equals(existing.status()) && existing.taskId().equals(taskId)
                && !existing.ownerToken().equals(ownerToken)) {
            jdbc.update("""
                    UPDATE quant_factor_evaluation SET owner_token=?,lease_until_ms=?,updated_at_ms=?
                    WHERE evaluation_key=? AND task_id=? AND status='RUNNING'
                    """, ownerToken, leaseUntil, now, evaluationKey, taskId);
            return new EvaluationClaim(existing, ownerToken, true);
        }
        if ("COMPLETE".equals(existing.status())
                || ("RUNNING".equals(existing.status()) && existing.leaseUntilMs() >= now)) {
            return new EvaluationClaim(existing, existing.ownerToken(), false);
        }
        jdbc.update("""
                UPDATE quant_factor_evaluation SET task_id=?,owner_token=?,lease_until_ms=?,status='RUNNING',
                    result_json=NULL,failure_code=NULL,failure_reason=NULL,updated_at_ms=?
                WHERE evaluation_key=?
                """, taskId, ownerToken, leaseUntil, now, evaluationKey);
        return new EvaluationClaim(existing, ownerToken, true);
    }

    int completeEvaluation(String evaluationKey, String ownerToken, String resultJson, long now) {
        return jdbc.update("""
                UPDATE quant_factor_evaluation SET status='COMPLETE',result_json=?,failure_code=NULL,
                    failure_reason=NULL,updated_at_ms=?
                WHERE evaluation_key=? AND owner_token=? AND status='RUNNING'
                """, resultJson, now, evaluationKey, ownerToken);
    }

    int failEvaluation(String evaluationKey, String ownerToken, String failureCode, String failureReason, long now) {
        return jdbc.update("""
                UPDATE quant_factor_evaluation SET status='FAILED',failure_code=?,failure_reason=?,updated_at_ms=?
                WHERE evaluation_key=? AND owner_token=? AND status='RUNNING'
                """, failureCode, failureReason, now, evaluationKey, ownerToken);
    }

    List<EventRow> events(String taskId) {
        return jdbc.query("SELECT * FROM quant_factor_event WHERE task_id=? ORDER BY sequence_no",
                EVENT_MAPPER, taskId);
    }

    void addEvent(String taskId, String kind, String message, String payloadJson, long now) {
        Runnable insert = () -> {
            jdbc.queryForObject("SELECT id FROM quant_factor_task WHERE id=? FOR UPDATE", String.class, taskId);
            int sequence = jdbc.queryForObject("""
                    SELECT COALESCE(MAX(sequence_no),0)+1 FROM quant_factor_event WHERE task_id=?
                    """, Integer.class, taskId);
            jdbc.update("""
                    INSERT INTO quant_factor_event(task_id,sequence_no,kind,message,payload_json,at_ms)
                    VALUES (?,?,?,?,?,?)
                    """, taskId, sequence, kind, message, payloadJson, now);
        };
        if (transactions == null) insert.run(); else transactions.executeWithoutResult(status -> insert.run());
    }

    SettingRow setting(String key) {
        return jdbc.query("SELECT * FROM quant_factor_setting WHERE setting_key=?", SETTING_MAPPER, key)
                .stream().findFirst().orElse(null);
    }

    SettingRow setSetting(String key, boolean enabled, String updatedBy, long now) {
        if (transactions != null) {
            transactions.executeWithoutResult(status -> setSettingInTransaction(key, enabled, updatedBy, now));
        } else {
            setSettingInTransaction(key, enabled, updatedBy, now);
        }
        return setting(key);
    }

    private void setSettingInTransaction(String key, boolean enabled, String updatedBy, long now) {
        int updated = jdbc.update("""
                UPDATE quant_factor_setting SET enabled=?,updated_by=?,updated_at_ms=? WHERE setting_key=?
                """, enabled, updatedBy, now, key);
        if (updated == 0) {
            try {
                jdbc.update("""
                        INSERT INTO quant_factor_setting(setting_key,enabled,updated_by,updated_at_ms)
                        VALUES (?,?,?,?)
                        """, key, enabled, updatedBy, now);
            } catch (DuplicateKeyException raced) {
                jdbc.update("""
                        UPDATE quant_factor_setting SET enabled=?,updated_by=?,updated_at_ms=? WHERE setting_key=?
                        """, enabled, updatedBy, now, key);
            }
        }
    }

    private static Long nullableLong(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    private static Double nullableDouble(ResultSet row, String column) throws SQLException {
        double value = row.getDouble(column);
        return row.wasNull() ? null : value;
    }
}
