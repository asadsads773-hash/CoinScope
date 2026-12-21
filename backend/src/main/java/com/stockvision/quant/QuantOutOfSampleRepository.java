package com.stockvision.quant;

import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
class QuantOutOfSampleRepository {
    record Task(String taskId, String ownerAccountId, String createdBy, String idempotencyKey,
                String requestDigest, String planDigest, String holdoutKey, String templateId,
                String instId, String bar, String planJson, String status, boolean enabled,
                Integer latestVersion, String failureReason, long createdAtMs, long updatedAtMs,
                Long disabledAtMs) { }

    record Version(String taskId, int versionNumber, String versionKey, String status,
                   String candidateDigest, String parameterDigest, String inputDigest,
                   String parametersJson, String resultJson, String resultDigest,
                   String executionLockDigest, String failureReason,
                   long createdAtMs, long updatedAtMs) { }

    record Claim(String holdoutKey, String dataset, String instId, String bar, long intervalMs,
                 String observationType, long windowStartMs, long windowEndMs,
                 String executionLockDigest, String taskId, int versionNumber, String claimToken,
                 String status, String inputDigest, String resultJson, String resultDigest,
                 String failureReason, long claimedAtMs, Long completedAtMs, String fingerprint,
                 String openedAtMs, String leaseExpiresAtMs, String attemptToken,
                 String lastDisposition) { }

    record ClaimRequest(String holdoutKey, String fingerprint, String taskId, int versionNumber,
                        String claimToken, String executionLockDigest, long claimedAtMs,
                        long leaseExpiresAtMs) { }

    record ClaimDecision(boolean reserved, Claim claim, Claim overlap) { }

    record Event(long id, String taskId, String eventType, String actor,
                 Integer versionNumber, long occurredAtMs, String detailJson) { }

    private static final RowMapper<Task> TASK = (row, index) -> new Task(
            row.getString("task_id"), row.getString("owner_account_id"), row.getString("created_by"),
            row.getString("idempotency_key"), row.getString("request_digest"),
            row.getString("plan_digest"), row.getString("holdout_key"),
            row.getString("template_id"), row.getString("inst_id"), row.getString("bar"),
            row.getString("plan_json"), row.getString("status"), row.getBoolean("enabled"),
            nullableInteger(row.getObject("latest_version")), row.getString("failure_reason"),
            row.getLong("created_at_ms"), row.getLong("updated_at_ms"),
            nullableLong(row.getObject("disabled_at_ms")));

    private static final RowMapper<Version> VERSION = (row, index) -> new Version(
            row.getString("task_id"), row.getInt("version_number"), row.getString("version_key"),
            row.getString("status"), row.getString("candidate_digest"),
            row.getString("parameter_digest"), row.getString("input_digest"),
            row.getString("parameters_json"), row.getString("result_json"),
            row.getString("result_digest"), row.getString("execution_lock_digest"),
            row.getString("failure_reason"),
            row.getLong("created_at_ms"), row.getLong("updated_at_ms"));

    private static final RowMapper<Claim> CLAIM = (row, index) -> new Claim(
            row.getString("holdout_key"), row.getString("dataset"), row.getString("inst_id"),
            row.getString("bar"), row.getLong("interval_ms"), row.getString("observation_type"),
            row.getLong("window_start_ms"), row.getLong("window_end_ms"),
            row.getString("execution_lock_digest"), row.getString("task_id"),
            row.getInt("version_number"),
            row.getString("claim_token"), row.getString("status"), row.getString("input_digest"),
            row.getString("result_json"), row.getString("result_digest"),
            row.getString("failure_reason"), row.getLong("claimed_at_ms"),
            nullableLong(row.getObject("completed_at_ms")), row.getString("fingerprint"),
            row.getString("opened_at_ms"), row.getString("lease_expires_at_ms"),
            row.getString("attempt_token"), row.getString("last_disposition"));

    private static final RowMapper<Event> EVENT = (row, index) -> new Event(
            row.getLong("id"), row.getString("task_id"), row.getString("event_type"),
            row.getString("actor"), nullableInteger(row.getObject("version_number")),
            row.getLong("occurred_at_ms"), row.getString("detail_json"));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    QuantOutOfSampleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.transaction = jdbc.getDataSource() == null ? null : new TransactionTemplate(
                new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    Optional<Task> findByIdempotency(String ownerAccountId, String idempotencyKey) {
        return jdbc.query("""
                SELECT * FROM quant_oos_task WHERE owner_account_id=? AND idempotency_key=?
                """, TASK, ownerAccountId, idempotencyKey).stream().findFirst();
    }

    Optional<Task> findTask(String taskId) {
        return jdbc.query("SELECT * FROM quant_oos_task WHERE task_id=?", TASK, taskId)
                .stream().findFirst();
    }

    List<Task> listTasks(String ownerAccountId) {
        return jdbc.query("""
                SELECT * FROM quant_oos_task WHERE owner_account_id=?
                ORDER BY created_at_ms DESC, task_id DESC
                """, TASK, ownerAccountId);
    }

    Task insertTask(Task task) {
        try {
            jdbc.update("""
                    INSERT INTO quant_oos_task(
                        task_id,owner_account_id,created_by,idempotency_key,request_digest,
                        plan_digest,holdout_key,template_id,inst_id,bar,plan_json,status,enabled,
                        latest_version,failure_reason,created_at_ms,updated_at_ms,disabled_at_ms
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, task.taskId(), task.ownerAccountId(), task.createdBy(), task.idempotencyKey(),
                    task.requestDigest(), task.planDigest(), task.holdoutKey(), task.templateId(),
                    task.instId(), task.bar(), task.planJson(), task.status(), task.enabled(),
                    task.latestVersion(), task.failureReason(), task.createdAtMs(), task.updatedAtMs(),
                    task.disabledAtMs());
            return task;
        } catch (DuplicateKeyException duplicate) {
            return findByIdempotency(task.ownerAccountId(), task.idempotencyKey()).orElseThrow(() -> duplicate);
        }
    }

    boolean claimRun(String taskId, String ownerAccountId, long now) {
        return jdbc.update("""
                UPDATE quant_oos_task SET status='RUNNING', failure_reason=NULL, updated_at_ms=?
                WHERE task_id=? AND owner_account_id=? AND enabled=TRUE AND status<>'RUNNING'
                """, now, taskId, ownerAccountId) == 1;
    }

    int nextVersion(String taskId) {
        Integer latest = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version_number),0) FROM quant_oos_version WHERE task_id=?",
                Integer.class, taskId);
        return (latest == null ? 0 : latest) + 1;
    }

    void insertVersion(Version version) {
        jdbc.update("""
                INSERT INTO quant_oos_version(
                    task_id,version_number,version_key,status,candidate_digest,parameter_digest,
                    input_digest,parameters_json,result_json,result_digest,execution_lock_digest,failure_reason,
                    created_at_ms,updated_at_ms
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, version.taskId(), version.versionNumber(), version.versionKey(), version.status(),
                version.candidateDigest(), version.parameterDigest(), version.inputDigest(),
                version.parametersJson(), version.resultJson(), version.resultDigest(),
                version.executionLockDigest(), version.failureReason(),
                version.createdAtMs(), version.updatedAtMs());
    }

    void completeVersion(String taskId, int versionNumber, String versionKey, String status,
            String parameterDigest, String inputDigest, String parametersJson,
            String resultJson, String resultDigest, long now) {
        jdbc.update("""
                UPDATE quant_oos_version SET version_key=?,status=?,parameter_digest=?,input_digest=?,
                    parameters_json=?,result_json=?,result_digest=?,failure_reason=NULL,updated_at_ms=?
                WHERE task_id=? AND version_number=?
                """, versionKey, status, parameterDigest, inputDigest, parametersJson,
                resultJson, resultDigest, now, taskId, versionNumber);
    }

    void failVersion(String taskId, int versionNumber, String status, String failureReason, long now) {
        jdbc.update("""
                UPDATE quant_oos_version SET status=?,failure_reason=?,updated_at_ms=?
                WHERE task_id=? AND version_number=?
                """, status, failureReason, now, taskId, versionNumber);
    }

    void setTaskStatus(String taskId, String status, Integer latestVersion,
            String failureReason, long now) {
        jdbc.update("""
                UPDATE quant_oos_task SET status=?,latest_version=?,failure_reason=?,updated_at_ms=?
                WHERE task_id=?
                """, status, latestVersion, failureReason, now, taskId);
    }

    boolean disableTask(String taskId, String ownerAccountId, long now) {
        return jdbc.update("""
                UPDATE quant_oos_task SET enabled=FALSE,status='DISABLED',
                    disabled_at_ms=COALESCE(disabled_at_ms,?),updated_at_ms=?
                WHERE task_id=? AND owner_account_id=?
                """, now, now, taskId, ownerAccountId) == 1;
    }

    List<Version> listVersions(String taskId) {
        return jdbc.query("""
                SELECT * FROM quant_oos_version WHERE task_id=? ORDER BY version_number
                """, VERSION, taskId);
    }

    Optional<Version> findVersion(String taskId, int versionNumber) {
        return jdbc.query("""
                SELECT * FROM quant_oos_version WHERE task_id=? AND version_number=?
                """, VERSION, taskId, versionNumber).stream().findFirst();
    }

    ClaimDecision reserveHoldout(ClaimRequest request, String dataset, String instId, String bar,
            long intervalMs, String observationType, long windowStartMs, long windowEndMs,
            String executionLockDigest, String claimToken, long now, long leaseExpiresAtMs) {
        return transaction.execute(status -> {
            ensureScopeLock(request.fingerprint(), now);
            Claim overlap = overlap(request.fingerprint(), windowStartMs, windowEndMs);
            if (overlap != null) return new ClaimDecision(false, null, overlap);
            Optional<Claim> exact = findClaim(request.holdoutKey());
            if (exact.isPresent()) {
                Claim current = exact.get();
                if ("WAITING_FOR_DATA".equals(current.status())
                        && current.taskId().equals(request.taskId())
                        && current.versionNumber() == request.versionNumber()) {
                    int updated = jdbc.update("""
                            UPDATE quant_oos_holdout_claim SET status='CLAIMED',claim_token=?,
                                execution_lock_digest=?,claimed_at_ms=?,completed_at_ms=NULL,
                                opened_at_ms=NULL,lease_expires_at_ms=?,attempt_token=?,
                                failure_reason=NULL,last_disposition=NULL
                            WHERE holdout_key=? AND status='WAITING_FOR_DATA'
                            """, claimToken, executionLockDigest, now, leaseExpiresAtMs, claimToken,
                            request.holdoutKey());
                    if (updated == 1) {
                        return new ClaimDecision(true, findClaim(request.holdoutKey()).orElseThrow(), null);
                    }
                }
                return new ClaimDecision(false, null, current);
            }
            insertClaim(request.holdoutKey(), dataset, instId, bar, intervalMs, observationType,
                    windowStartMs, windowEndMs, request.taskId(), request.versionNumber(),
                    executionLockDigest, claimToken, "CLAIMED", request.claimToken(), now, now,
                    leaseExpiresAtMs, request.fingerprint());
            return new ClaimDecision(true, findClaim(request.holdoutKey()).orElseThrow(), null);
        });
    }

    ClaimDecision waitForHoldout(ClaimRequest request, String dataset, String instId, String bar,
            long intervalMs, String observationType, long windowStartMs, long windowEndMs,
            String failureReason) {
        return transaction.execute(status -> {
            ensureScopeLock(request.fingerprint(), request.claimedAtMs());
            Optional<Claim> exact = findClaim(request.holdoutKey());
            if (exact.isPresent()) {
                Claim current = exact.get();
                if ("WAITING_FOR_DATA".equals(current.status())
                        && current.taskId().equals(request.taskId())
                        && current.versionNumber() == request.versionNumber()) {
                    jdbc.update("""
                            UPDATE quant_oos_holdout_claim SET failure_reason=?,
                                last_disposition='WAITING_FOR_DATA'
                            WHERE holdout_key=? AND status='WAITING_FOR_DATA'
                            """, failureReason, request.holdoutKey());
                    return new ClaimDecision(false, findClaim(request.holdoutKey()).orElseThrow(), null);
                }
                return new ClaimDecision(false, null, current);
            }
            long now = request.claimedAtMs();
            insertClaim(request.holdoutKey(), dataset, instId, bar, intervalMs, observationType,
                    windowStartMs, windowEndMs, request.taskId(), request.versionNumber(),
                    request.executionLockDigest(), request.claimToken(), "WAITING_FOR_DATA",
                    request.claimToken(), now, now, null, request.fingerprint());
            jdbc.update("""
                    UPDATE quant_oos_holdout_claim SET failure_reason=?,
                        last_disposition='WAITING_FOR_DATA'
                    WHERE holdout_key=? AND status='WAITING_FOR_DATA'
                    """, failureReason, request.holdoutKey());
            return new ClaimDecision(false, findClaim(request.holdoutKey()).orElseThrow(), null);
        });
    }

    private void ensureScopeLock(String fingerprint, long now) {
        try {
            jdbc.update("INSERT INTO quant_oos_holdout_scope(scope_key,created_at_ms) VALUES (?,?)",
                    fingerprint, now);
        } catch (DuplicateKeyException ignored) {
            // The persistent scope row is the mutex for all tasks sharing this data range.
        }
        jdbc.queryForObject("SELECT scope_key FROM quant_oos_holdout_scope WHERE scope_key=? FOR UPDATE",
                String.class, fingerprint);
    }

    private Claim overlap(String fingerprint, long startMs, long endMs) {
        return jdbc.query("""
                SELECT * FROM quant_oos_holdout_claim
                WHERE fingerprint=? AND status IN ('CLAIMED','OPENED','COMPLETED','FAILED_CONSUMED','INTERRUPTED')
                    AND window_start_ms<? AND window_end_ms>?
                ORDER BY claimed_at_ms DESC LIMIT 1
                """, CLAIM, fingerprint, endMs, startMs).stream().findFirst().orElse(null);
    }

    private void insertClaim(String holdoutKey, String dataset, String instId, String bar,
            long intervalMs, String observationType, long windowStartMs, long windowEndMs,
            String taskId, int versionNumber, String executionLockDigest, String claimToken,
            String status, String attemptToken, long claimedAtMs, long updatedAtMs,
            Long leaseExpiresAtMs, String fingerprint) {
        jdbc.update("""
                INSERT INTO quant_oos_holdout_claim(
                    holdout_key,dataset,inst_id,bar,interval_ms,observation_type,
                    window_start_ms,window_end_ms,task_id,version_number,execution_lock_digest,
                    claim_token,status,claimed_at_ms,updated_at_ms,
                    lease_expires_at_ms,attempt_token,fingerprint
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, holdoutKey, dataset, instId, bar, intervalMs, observationType, windowStartMs,
                windowEndMs, taskId, versionNumber, executionLockDigest, claimToken, status,
                claimedAtMs, updatedAtMs, leaseExpiresAtMs, attemptToken, fingerprint);
    }

    Optional<Claim> findClaim(String holdoutKey) {
        return jdbc.query("SELECT * FROM quant_oos_holdout_claim WHERE holdout_key=?",
                CLAIM, holdoutKey).stream().findFirst();
    }

    List<Claim> findClaimsByFingerprint(String fingerprint) {
        return jdbc.query("SELECT * FROM quant_oos_holdout_claim WHERE fingerprint=?",
                CLAIM, fingerprint);
    }

    boolean markClaimOpened(String holdoutKey, String attemptToken, long openedAtMs,
            long leaseExpiresAtMs) {
        return jdbc.update("""
                UPDATE quant_oos_holdout_claim SET status='OPENED',opened_at_ms=?,
                    lease_expires_at_ms=?,attempt_token=?,last_disposition='SAMPLE_OPENED'
                WHERE holdout_key=? AND status='CLAIMED' AND attempt_token=?
                """, openedAtMs, leaseExpiresAtMs, attemptToken, holdoutKey, attemptToken) == 1;
    }

    boolean markExecutionLockChanged(String holdoutKey, String attemptToken, String reason) {
        return jdbc.update("""
                UPDATE quant_oos_holdout_claim SET failure_reason=?,
                    last_disposition='NEEDS_PLAN_REBUILD_CONSUMED'
                WHERE holdout_key=? AND status='CLAIMED' AND attempt_token=?
                    AND opened_at_ms IS NULL AND last_disposition IS NULL
                """, reason, holdoutKey, attemptToken) == 1;
    }

    boolean markOverlapBlocked(String holdoutKey, String reason, long now) {
        return jdbc.update("""
                UPDATE quant_oos_holdout_claim SET status='OVERLAP_BLOCKED',failure_reason=?,
                    completed_at_ms=?,last_disposition='OVERLAP_BLOCKED'
                WHERE holdout_key=? AND status='WAITING_FOR_DATA'
                """, reason, now, holdoutKey) == 1;
    }

    boolean recoverExpired(long now) {
        Boolean changed = transaction.execute(status -> {
            List<Claim> expired = jdbc.query("""
                    SELECT * FROM quant_oos_holdout_claim
                    WHERE status IN ('CLAIMED','OPENED')
                        AND COALESCE(lease_expires_at_ms,claimed_at_ms)<?
                    """, CLAIM, now);
            if (expired.isEmpty()) return false;
            for (Claim claim : expired) {
                int updated = jdbc.update("""
                        UPDATE quant_oos_holdout_claim SET status='INTERRUPTED',completed_at_ms=?,
                            last_disposition='INTERRUPTED',failure_reason=?
                        WHERE holdout_key=? AND status IN ('CLAIMED','OPENED')
                        """, now, "样本外保留期查看进程中断，无法证明未打开数据；窗口按已消耗处理。",
                        claim.holdoutKey());
                if (updated == 0) continue;
                jdbc.update("""
                        UPDATE quant_oos_task SET status='INTERRUPTED',failure_reason=?,updated_at_ms=?
                        WHERE task_id=? AND status<>'DISABLED'
                        """, "样本外保留期查看进程中断，窗口不可重新标记为独立。", now, claim.taskId());
                jdbc.update("""
                        INSERT INTO quant_oos_view_log(
                            task_id,event_type,actor,version_number,occurred_at_ms,detail_json
                        ) VALUES (?,?,?,?,?,?)
                        """, claim.taskId(), "HOLDOUT_VIEW_INTERRUPTED", "system:lease-expiry",
                        claim.versionNumber(), now,
                        "{\"consumed\":true,\"retryableSameVersion\":false,"
                                + "\"reason\":\"进程中断后无法证明未打开或未计算保留期数据\"}");
            }
            return true;
        });
        return Boolean.TRUE.equals(changed);
    }

    boolean isDatabaseAvailable() {
        try {
            return jdbc.queryForObject("SELECT 1", Integer.class) == 1;
        } catch (DataAccessException failure) {
            return false;
        }
    }

    void completeClaim(String holdoutKey, String inputDigest, String resultJson,
            String resultDigest, long now) {
        jdbc.update("""
                UPDATE quant_oos_holdout_claim SET status='COMPLETED',input_digest=?,result_json=?,
                    result_digest=?,failure_reason=NULL,completed_at_ms=?,
                    last_disposition='FINAL_CONCLUSION'
                WHERE holdout_key=? AND status IN ('CLAIMED','OPENED')
                """, inputDigest, resultJson, resultDigest, now, holdoutKey);
    }

    void failClaim(String holdoutKey, String failureReason, long now) {
        jdbc.update("""
                UPDATE quant_oos_holdout_claim SET status='FAILED_CONSUMED',failure_reason=?,
                    completed_at_ms=?,last_disposition='VIEW_FAILED_CONSUMED'
                WHERE holdout_key=? AND status IN ('CLAIMED','OPENED')
                """, failureReason, now, holdoutKey);
    }

    void appendEvent(String taskId, String eventType, String actor,
            Integer versionNumber, long now, String detailJson) {
        jdbc.update("""
                INSERT INTO quant_oos_view_log(
                    task_id,event_type,actor,version_number,occurred_at_ms,detail_json
                ) VALUES (?,?,?,?,?,?)
                """, taskId, eventType, actor, versionNumber, now, detailJson);
    }

    List<Event> listEvents(String taskId) {
        return jdbc.query("""
                SELECT * FROM quant_oos_view_log WHERE task_id=? ORDER BY id
                """, EVENT, taskId);
    }

    private static Integer nullableInteger(Object value) {
        return value == null ? null : ((Number) value).intValue();
    }

    private static Long nullableLong(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }
}
