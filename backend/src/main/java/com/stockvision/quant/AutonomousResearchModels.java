package com.stockvision.quant;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

final class AutonomousResearchModels {
    static final String RUN_QUEUED = "QUEUED";
    static final String RUN_CALLING_AI = "CALLING_AI";
    static final String RUN_VALIDATING = "VALIDATING";
    static final String RUN_RUNNING = "RUNNING";
    static final String RUN_CANDIDATE = "CANDIDATE";
    static final String RUN_ELIMINATED = "ELIMINATED";
    static final String RUN_REJECTED = "REJECTED";
    static final String RUN_BUDGET_BLOCKED = "BUDGET_BLOCKED";
    static final String RUN_FAILED = "FAILED";
    static final String RUN_STOPPED = "STOPPED";

    static final String TASK_BLOCKED = "BLOCKED";
    static final String TASK_PENDING = "PENDING";
    static final String TASK_RUNNING = "RUNNING";
    static final String TASK_SUCCEEDED = "SUCCEEDED";
    static final String TASK_NOT_APPLICABLE = "NOT_APPLICABLE";
    static final String TASK_ELIMINATED = "ELIMINATED";
    static final String TASK_FAILED = "FAILED";
    static final String TASK_STOPPED = "STOPPED";

    static final String CALL_RESERVED = "RESERVED";
    static final String CALL_SUCCEEDED = "SUCCEEDED";
    static final String CALL_REJECTED = "REJECTED";
    static final String CALL_BUDGET_VIOLATION = "BUDGET_VIOLATION";
    static final String CALL_UNKNOWN = "UNKNOWN";
    static final String CALL_FAILED = "FAILED";

    static boolean terminalRun(String status) {
        return switch (status) {
            case RUN_CANDIDATE, RUN_ELIMINATED, RUN_REJECTED, RUN_BUDGET_BLOCKED,
                    RUN_FAILED, RUN_STOPPED -> true;
            default -> false;
        };
    }

    static boolean terminalTask(String status) {
        return switch (status) {
            case TASK_SUCCEEDED, TASK_NOT_APPLICABLE, TASK_ELIMINATED, TASK_FAILED,
                    TASK_STOPPED -> true;
            default -> false;
        };
    }

    record Run(
            String runId,
            String triggerKey,
            String triggerType,
            String requestedBy,
            String status,
            String proposalId,
            String proposalHash,
            String proposalJson,
            String rawProposalJson,
            String validationJson,
            String contextJson,
            String contextDigest,
            String conclusion,
            String reason,
            BigDecimal modelCostUsd,
            BigDecimal taskResourceUnits,
            String leaseOwner,
            Instant leaseUntil,
            Instant startedAt,
            Instant finishedAt,
            Instant createdAt,
            Instant updatedAt) {
    }

    record Task(
            String taskId,
            String runId,
            String parentTaskId,
            String rootTaskId,
            int stageOrder,
            int taskType,
            String taskName,
            String taskKey,
            String idempotencyKey,
            String status,
            String dependsOnJson,
            String parametersJson,
            String inputDigest,
            String externalJobId,
            int attempt,
            int maxAttempts,
            BigDecimal resourceUnits,
            BigDecimal estimatedCostUsd,
            String failureCode,
            String failureMessage,
            boolean failureRetryable,
            String conclusion,
            String admission,
            String outcomeJson,
            Instant nextPollAt,
            Instant deadlineAt,
            Instant startedAt,
            Instant finishedAt,
            Instant createdAt,
            Instant updatedAt) {
        boolean terminal() {
            return terminalTask(status);
        }
    }

    record Event(long eventId, String runId, String taskId, long sequence, String eventType,
                 String payloadJson, Instant createdAt) {
    }

    record ModelCall(
            String callId,
            String runId,
            String idempotencyKey,
            LocalDate budgetDay,
            String gatewayRequestId,
            String provider,
            String model,
            String requestDigest,
            String status,
            BigDecimal reservedCostUsd,
            BigDecimal actualCostUsd,
            String usageJson,
            String failureCode,
            String failureMessage,
            Instant startedAt,
            Instant finishedAt) {
    }

    record DueTask(String taskId, String runId, Instant nextPollAt, Instant deadlineAt) {
    }

    record PlanTask(
            String taskKey,
            int taskType,
            String taskName,
            String parametersJson,
            String inputDigest) {
    }

    record BudgetSnapshot(BigDecimal dailyLimitUsd, BigDecimal spentTodayUsd,
                          BigDecimal remainingUsd, boolean blocked, String reason) {
    }

    private AutonomousResearchModels() {
    }
}
