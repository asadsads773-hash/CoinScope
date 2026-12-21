package com.stockvision.quant;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class QuantResearchJobRepository {
    static final String QUEUED = "QUEUED";
    static final String RUNNING = "RUNNING";
    static final String SUCCEEDED = "SUCCEEDED";
    static final String FAILED = "FAILED";
    static final String CANCELLED = "CANCELLED";

    private static final RowMapper<JobRow> JOB = (rows, number) -> new JobRow(
            rows.getString("id"),
            rows.getString("task_type"),
            rows.getString("owner_username"),
            rows.getString("owner_account_id"),
            rows.getString("idempotency_key"),
            rows.getString("submission_digest"),
            rows.getString("request_digest"),
            rows.getString("input_digest"),
            rows.getString("strategy_template_id"),
            rows.getString("strategy_version"),
            rows.getString("algorithm_version"),
            rows.getBigDecimal("starting_budget_usdt"),
            rows.getString("input_json"),
            rows.getString("result_json"),
            rows.getString("status"),
            rows.getInt("progress"),
            rows.getString("message"),
            rows.getString("error"),
            rows.getBoolean("cancel_requested"),
            rows.getInt("attempt"),
            rows.getString("lease_owner"),
            rows.getObject("lease_expires_at_ms", Long.class),
            rows.getLong("created_at_ms"),
            rows.getObject("started_at_ms", Long.class),
            rows.getObject("finished_at_ms", Long.class),
            rows.getLong("updated_at_ms"));
    private static final RowMapper<EventRow> EVENT = (rows, number) -> new EventRow(
            rows.getString("job_id"),
            rows.getInt("sequence"),
            rows.getString("event_type"),
            rows.getString("payload_json"),
            rows.getLong("created_at_ms"));
    private static final RowMapper<TypeSetting> TYPE_SETTING = (rows, number) -> new TypeSetting(
            rows.getString("task_type"), rows.getBoolean("enabled"),
            rows.getString("updated_by"), rows.getLong("updated_at_ms"));

    private final JdbcTemplate jdbc;
    private final Object eventLock = new Object();

    QuantResearchJobRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<JobRow> findById(String id) {
        return jdbc.query("SELECT * FROM quant_research_job WHERE id=?", JOB, id).stream().findFirst();
    }

    Optional<JobRow> findIdempotent(String ownerAccountId, String taskType, String idempotencyKey) {
        return jdbc.query("""
                SELECT * FROM quant_research_job
                WHERE owner_account_id=? AND task_type=? AND idempotency_key=?
                """, JOB, ownerAccountId, taskType, idempotencyKey).stream().findFirst();
    }

    @Transactional
    JobRow insert(NewJob job) {
        jdbc.update("""
                INSERT INTO quant_research_job (
                    id, task_type, owner_username, owner_account_id, idempotency_key,
                    submission_digest, request_digest, input_digest, strategy_template_id, strategy_version,
                    algorithm_version, starting_budget_usdt, input_json, result_json,
                    status, progress, message, error, cancel_requested, attempt,
                    lease_owner, lease_expires_at_ms, created_at_ms, started_at_ms,
                    finished_at_ms, updated_at_ms
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, 0, ?, NULL, FALSE, 0,
                    NULL, NULL, ?, NULL, NULL, ?)
                """, job.id(), job.taskType(), job.ownerUsername(), job.ownerAccountId(),
                job.idempotencyKey(), job.submissionDigest(), job.requestDigest(), job.inputDigest(),
                job.strategyTemplateId(), job.strategyVersion(), job.algorithmVersion(),
                job.startingBudgetUsdt(), job.inputJson(), QUEUED, "等待研究 Worker", job.createdAtMs(),
                job.createdAtMs());
        insertEventInTransaction(job.id(), "queued", queuedEvent(job), job.createdAtMs());
        return findById(job.id()).orElseThrow();
    }

    List<JobRow> list(String ownerAccountId, String taskType, String status, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT * FROM quant_research_job WHERE owner_account_id=?");
        java.util.ArrayList<Object> arguments = new java.util.ArrayList<>();
        arguments.add(ownerAccountId);
        if (taskType != null) {
            sql.append(" AND task_type=?");
            arguments.add(taskType);
        }
        if (status != null) {
            sql.append(" AND status=?");
            arguments.add(status);
        }
        sql.append(" ORDER BY created_at_ms DESC LIMIT ?");
        arguments.add(limit);
        return jdbc.query(sql.toString(), JOB, arguments.toArray());
    }

    List<EventRow> events(String jobId, int after) {
        return jdbc.query("""
                SELECT * FROM quant_research_job_event
                WHERE job_id=? AND sequence>? ORDER BY sequence ASC
                """, EVENT, jobId, after);
    }

    @Transactional
    synchronized EventRow appendEvent(String jobId, String type, String payloadJson, long now) {
        return insertEventInTransaction(jobId, type, payloadJson, now);
    }

    @Transactional
    JobRow claimNext(String taskType, String workerId, long now, long leaseMs, int maxAttempts) {
        List<JobRow> exhausted = jdbc.query("""
                SELECT * FROM quant_research_job
                WHERE task_type=? AND status=? AND lease_expires_at_ms<? AND attempt>=?
                """, JOB, taskType, RUNNING, now, maxAttempts);
        for (JobRow stale : exhausted) {
            int updated = jdbc.update("""
                    UPDATE quant_research_job
                    SET status=?, error=?, message=?, lease_owner=NULL, lease_expires_at_ms=NULL,
                        finished_at_ms=?, updated_at_ms=?
                    WHERE id=? AND status=? AND lease_owner=?
                    """, FAILED, "研究 Worker 租约超时且重试次数已用尽。", "执行失败：租约超时。",
                    now, now, stale.id(), RUNNING, stale.leaseOwner());
            if (updated == 1) {
                JobRow failed = findById(stale.id()).orElseThrow();
                appendEvent(failed.id(), "failed", eventData(failed), now);
            }
        }
        List<JobRow> candidates = jdbc.query("""
                SELECT * FROM quant_research_job
                WHERE task_type=? AND (
                    status=? OR (status=? AND lease_expires_at_ms<? AND attempt<?)
                )
                ORDER BY created_at_ms ASC LIMIT 20
                """, JOB, taskType, QUEUED, RUNNING, now, maxAttempts);
        for (JobRow candidate : candidates) {
            int updated = jdbc.update("""
                    UPDATE quant_research_job
                    SET status=?, progress=1, message=?, error=NULL, attempt=attempt+1,
                        lease_owner=?, lease_expires_at_ms=?, started_at_ms=COALESCE(started_at_ms, ?),
                        updated_at_ms=?
                    WHERE id=? AND (
                        status=? OR (status=? AND lease_expires_at_ms<? AND attempt<?)
                    )
                    """, RUNNING, "研究 Worker 已领取任务", workerId, now + leaseMs, now, now,
                    candidate.id(), QUEUED, RUNNING, now, maxAttempts);
            if (updated == 1) {
                JobRow claimed = findById(candidate.id()).orElseThrow();
                appendEvent(claimed.id(), "running", eventData(claimed), now);
                return claimed;
            }
        }
        return null;
    }

    @Transactional
    boolean complete(String jobId, String leaseOwner, String resultJson, long now) {
        int updated = jdbc.update("""
                UPDATE quant_research_job
                SET status=?, progress=100, message=?, error=NULL, result_json=?,
                    lease_owner=NULL, lease_expires_at_ms=NULL, finished_at_ms=?, updated_at_ms=?
                WHERE id=? AND status=? AND lease_owner=? AND cancel_requested=FALSE
                """, SUCCEEDED, "研究回测完成", resultJson, now, now, jobId, RUNNING, leaseOwner);
        if (updated != 1) return false;
        JobRow job = findById(jobId).orElseThrow();
        appendEvent(jobId, "completed", eventData(job), now);
        return true;
    }

    @Transactional
    boolean fail(String jobId, String leaseOwner, String error, long now) {
        int updated = jdbc.update("""
                UPDATE quant_research_job
                SET status=?, message=?, error=?, lease_owner=NULL, lease_expires_at_ms=NULL,
                    finished_at_ms=?, updated_at_ms=?
                WHERE id=? AND status=? AND lease_owner=? AND cancel_requested=FALSE
                """, FAILED, "研究回测失败", truncate(error, 2000), now, now,
                jobId, RUNNING, leaseOwner);
        if (updated != 1) return false;
        JobRow job = findById(jobId).orElseThrow();
        appendEvent(jobId, "failed", eventData(job), now);
        return true;
    }

    @Transactional
    Optional<JobRow> cancel(String jobId, String ownerAccountId, long now) {
        int updated = jdbc.update("""
                UPDATE quant_research_job
                SET status=?, message=?, cancel_requested=TRUE, lease_owner=NULL,
                    lease_expires_at_ms=NULL, finished_at_ms=?, updated_at_ms=?
                WHERE id=? AND owner_account_id=? AND status IN (?, ?)
                """, CANCELLED, "任务已取消", now, now, jobId, ownerAccountId, QUEUED, RUNNING);
        if (updated == 1) {
            JobRow job = findById(jobId).orElseThrow();
            appendEvent(jobId, "cancelled", eventData(job), now);
            return Optional.of(job);
        }
        return findById(jobId)
                .filter(row -> ownerAccountId.equals(row.ownerAccountId()))
                .filter(row -> CANCELLED.equals(row.status()));
    }

    @Transactional
    Optional<JobRow> claimOwned(String jobId, String ownerAccountId, String workerId, long now, long leaseMs) {
        int updated = jdbc.update("""
                UPDATE quant_research_job
                SET status=?, progress=1, message=?, error=NULL, lease_owner=?,
                    lease_expires_at_ms=?, started_at_ms=COALESCE(started_at_ms, ?),
                    attempt=attempt+1, updated_at_ms=?
                WHERE id=? AND owner_account_id=? AND cancel_requested=FALSE
                    AND (status=? OR (status=? AND (
                        lease_owner IS NULL OR lease_expires_at_ms IS NULL OR lease_expires_at_ms<?)))
                """, RUNNING, "研究 Worker 已领取任务", workerId, now + leaseMs, now, now,
                jobId, ownerAccountId, QUEUED, RUNNING, now);
        if (updated != 1) return Optional.empty();
        JobRow claimed = findById(jobId).orElseThrow();
        appendEvent(claimed.id(), "running", eventData(claimed), now);
        return Optional.of(claimed);
    }

    @Transactional
    void markRecovered(String jobId, String workerId, String note, long now) {
        jdbc.update("""
                UPDATE quant_research_job
                SET message=?, lease_owner=?, lease_expires_at_ms=?, updated_at_ms=?
                WHERE id=? AND status=? AND lease_owner=?
                """, note, workerId, now + 60_000, now, jobId, RUNNING, workerId);
        appendEvent(jobId, "recovered", "{\"message\":\"" + json(note) + "\"}", now);
    }

    Optional<TypeSetting> findTypeSetting(String taskType) {
        return jdbc.query("SELECT * FROM quant_research_type_setting WHERE task_type=?",
                TYPE_SETTING, taskType).stream().findFirst();
    }

    @Transactional
    TypeSetting saveTypeSetting(String taskType, boolean enabled, String actor, long now) {
        int updated = jdbc.update("""
                UPDATE quant_research_type_setting
                SET enabled=?, updated_by=?, updated_at_ms=? WHERE task_type=?
                """, enabled, actor, now, taskType);
        if (updated == 0) {
            try {
                jdbc.update("""
                        INSERT INTO quant_research_type_setting (task_type, enabled, updated_by, updated_at_ms)
                        VALUES (?, ?, ?, ?)
                        """, taskType, enabled, actor, now);
            } catch (DuplicateKeyException exception) {
                jdbc.update("""
                        UPDATE quant_research_type_setting
                        SET enabled=?, updated_by=?, updated_at_ms=? WHERE task_type=?
                        """, enabled, actor, now, taskType);
            }
        }
        return findTypeSetting(taskType).orElseThrow();
    }

    private EventRow insertEventInTransaction(String jobId, String type, String payloadJson, long now) {
        Integer next = jdbc.queryForObject("""
                SELECT COALESCE(MAX(sequence), 0) + 1 FROM quant_research_job_event WHERE job_id=?
                """, Integer.class, jobId);
        jdbc.update("""
                INSERT INTO quant_research_job_event (job_id, sequence, event_type, payload_json, created_at_ms)
                VALUES (?, ?, ?, ?, ?)
                """, jobId, next, type, payloadJson, now);
        return new EventRow(jobId, next, type, payloadJson, now);
    }

    private static String queuedEvent(NewJob job) {
        return "{\"status\":\"QUEUED\",\"statusLabel\":\"排队中\",\"progress\":0,"
                + "\"message\":\"等待研究 Worker\",\"terminal\":false}";
    }

    private static String eventData(JobRow job) {
        return "{\"status\":\"" + json(job.status()) + "\",\"progress\":" + job.progress()
                + ",\"message\":\"" + json(job.message()) + "\",\"terminal\":"
                + (isTerminal(job.status()) ? "true" : "false") + "}";
    }

    static boolean isTerminal(String status) {
        return SUCCEEDED.equals(status) || FAILED.equals(status) || CANCELLED.equals(status);
    }

    private static String json(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "\\r").replace("\n", "\\n");
    }

    private static String truncate(String value, int max) {
        if (value == null) return "研究回测失败。";
        return value.length() <= max ? value : value.substring(0, max);
    }

    record JobRow(
            String id,
            String taskType,
            String ownerUsername,
            String ownerAccountId,
            String idempotencyKey,
            String submissionDigest,
            String requestDigest,
            String inputDigest,
            String strategyTemplateId,
            String strategyVersion,
            String algorithmVersion,
            BigDecimal startingBudgetUsdt,
            String inputJson,
            String resultJson,
            String status,
            int progress,
            String message,
            String error,
            boolean cancelRequested,
            int attempt,
            String leaseOwner,
            Long leaseExpiresAtMs,
            long createdAtMs,
            Long startedAtMs,
            Long finishedAtMs,
            long updatedAtMs) {
    }

    record EventRow(String jobId, int sequence, String type, String payloadJson, long createdAtMs) {
    }

    record TypeSetting(String taskType, boolean enabled, String updatedBy, long updatedAtMs) {
    }

    record NewJob(
            String id,
            String taskType,
            String ownerUsername,
            String ownerAccountId,
            String idempotencyKey,
            String submissionDigest,
            String requestDigest,
            String inputDigest,
            String strategyTemplateId,
            String strategyVersion,
            String algorithmVersion,
            BigDecimal startingBudgetUsdt,
            String inputJson,
            long createdAtMs) {
    }
}
