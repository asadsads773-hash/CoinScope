package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Reuses the 20C persistent research-job table for item 25 without starting a second worker. */
@Repository
class QuantFusionExperimentRepository {
    static final String TASK_TYPE = "FUSION_EXPERIMENT";
    static final String STRATEGY_ID = "FACTOR_FUSION";
    static final String ALGORITHM_VERSION = "multi-factor-fusion-v2";

    private final QuantResearchJobRepository jobs;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    QuantFusionExperimentRepository(QuantResearchJobRepository jobs, JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    Optional<QuantResearchJobRepository.JobRow> findIdempotent(String ownerAccountId, String idempotencyKey) {
        return jobs.findIdempotent(ownerAccountId, TASK_TYPE, idempotencyKey);
    }

    Optional<QuantResearchJobRepository.JobRow> findOwned(String id, String ownerAccountId) {
        return jobs.findById(id)
                .filter(row -> TASK_TYPE.equals(row.taskType()))
                .filter(row -> ownerAccountId.equals(row.ownerAccountId()));
    }

    List<QuantResearchJobRepository.JobRow> list(String ownerAccountId, int limit) {
        return jobs.list(ownerAccountId, TASK_TYPE, null, limit);
    }

    List<QuantResearchJobRepository.EventRow> events(String id, int after) {
        return jobs.events(id, after);
    }

    QuantResearchJobRepository.JobRow insert(String id, String ownerUsername, String ownerAccountId,
                                             String idempotencyKey, String requestDigest, String requestJson,
                                             long createdAtMs) {
        QuantResearchJobRepository.JobRow row = jobs.insert(new QuantResearchJobRepository.NewJob(
                id, TASK_TYPE, ownerUsername, ownerAccountId, idempotencyKey,
                requestDigest, requestDigest, requestDigest, STRATEGY_ID, ALGORITHM_VERSION,
                ALGORITHM_VERSION, BigDecimal.ZERO, requestJson, createdAtMs));
        jdbc.update("""
                UPDATE quant_research_job_event SET payload_json=?
                WHERE job_id=? AND sequence=1
                """, eventJson(QuantResearchJobRepository.QUEUED, 0, "融合实验已登记", false).toString(), id);
        return row;
    }

    @Transactional
    void markRunning(String id, String workerId, String inputDigest, long now, long leaseUntilMs) {
        int updated = jdbc.update("""
                UPDATE quant_research_job
                SET status=?, progress=25, message=?, input_digest=?, lease_owner=?,
                    lease_expires_at_ms=?, started_at_ms=COALESCE(started_at_ms, ?), updated_at_ms=?
                WHERE id=? AND task_type=? AND status=?
                """, QuantResearchJobRepository.RUNNING, "已冻结融合输入，正在计算单因子、融合与逐一移除结果",
                inputDigest, workerId, leaseUntilMs, now, now, id, TASK_TYPE, QuantResearchJobRepository.QUEUED);
        if (updated != 1) throw conflict("融合实验任务状态已变化，无法开始计算。");
        jobs.appendEvent(id, "running", eventJson(QuantResearchJobRepository.RUNNING, 25,
                "融合实验已开始", false).toString(), now);
    }

    @Transactional
    void complete(String id, String inputDigest, String registryDigest, String algorithmVersion,
                  String resultJson, long now) {
        int updated = jdbc.update("""
                UPDATE quant_research_job
                SET status=?, progress=100, message=?, error=NULL, result_json=?, input_digest=?,
                    algorithm_version=?, lease_owner=NULL, lease_expires_at_ms=NULL,
                    finished_at_ms=?, updated_at_ms=?
                WHERE id=? AND task_type=? AND status=?
                """, QuantResearchJobRepository.SUCCEEDED, "多因子融合实验完成", resultJson, inputDigest,
                algorithmVersion, now, now, id, TASK_TYPE, QuantResearchJobRepository.RUNNING);
        if (updated != 1) throw conflict("融合实验任务状态已变化，结果未写入。");
        ObjectNode payload = eventObject(QuantResearchJobRepository.SUCCEEDED, 100, "融合实验完成", true);
        payload.put("registryDigest", registryDigest);
        payload.set("failureCode", mapper.nullNode());
        payload.set("failureReason", mapper.nullNode());
        jobs.appendEvent(id, "completed", payload.toString(), now);
    }

    @Transactional
    void fail(String id, String inputDigest, String failureCode, String failureReason, long now) {
        String safeCode = failureCode == null ? "FUSION_FAILED" : failureCode;
        String safeReason = failureReason == null || failureReason.isBlank()
                ? "融合实验失败。" : truncate(failureReason, 1800);
        int updated = jdbc.update("""
                UPDATE quant_research_job
                SET status=?, message=?, error=?, input_digest=COALESCE(?,input_digest),
                    lease_owner=NULL, lease_expires_at_ms=NULL, finished_at_ms=?, updated_at_ms=?
                WHERE id=? AND task_type=? AND status IN (?,?)
                """, QuantResearchJobRepository.FAILED, "多因子融合实验失败", safeCode + ": " + safeReason,
                inputDigest, now, now, id, TASK_TYPE, QuantResearchJobRepository.QUEUED,
                QuantResearchJobRepository.RUNNING);
        if (updated != 1) return;
        ObjectNode payload = eventObject(QuantResearchJobRepository.FAILED, 100, "融合实验失败", true);
        payload.put("failureCode", safeCode);
        payload.put("failureReason", safeReason);
        jobs.appendEvent(id, "failed", payload.toString(), now);
    }

    void recoverExpired(long now) {
        List<String> expired = jdbc.queryForList("""
                SELECT id FROM quant_research_job
                WHERE task_type=? AND status=? AND lease_expires_at_ms IS NOT NULL AND lease_expires_at_ms<?
                ORDER BY created_at_ms
                """, String.class, TASK_TYPE, QuantResearchJobRepository.RUNNING, now);
        for (String id : expired) {
            fail(id, null, "TASK_INTERRUPTED",
                    "服务重启或任务租约超时，本次实验未完成；请使用新的幂等键重新运行。", now);
        }
    }

    QuantResearchJobRepository.TypeSetting setting() {
        return jobs.findTypeSetting(TASK_TYPE).orElse(null);
    }

    QuantResearchJobRepository.TypeSetting saveSetting(boolean enabled, String actor, long now) {
        return jobs.saveTypeSetting(TASK_TYPE, enabled, actor, now);
    }

    private ObjectNode eventJson(String status, int progress, String message, boolean terminal) {
        return eventObject(status, progress, message, terminal);
    }

    private ObjectNode eventObject(String status, int progress, String message, boolean terminal) {
        return mapper.createObjectNode()
                .put("status", status)
                .put("progress", progress).put("message", message).put("terminal", terminal);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }
}
