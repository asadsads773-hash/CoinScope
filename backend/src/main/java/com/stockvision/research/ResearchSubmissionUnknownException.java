package com.stockvision.research;

/** Submission outcome is unknown after a timeout and idempotency lookup found no job. */
public class ResearchSubmissionUnknownException extends RuntimeException {
    private final String idempotencyKey;

    public ResearchSubmissionUnknownException(String idempotencyKey) {
        super("研究任务提交结果未知，请按幂等键查询，系统不会自动重发。");
        this.idempotencyKey = idempotencyKey;
    }

    public String idempotencyKey() { return idempotencyKey; }
}
