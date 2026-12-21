package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

final class AutonomousResearchPorts {
    record ProposalRequest(
            String runId,
            String callId,
            Instant createdAt,
            String contextDigest,
            JsonNode context,
            BigDecimal maxCostUsd,
            List<Integer> allowedTaskTypes) {
    }

    record ProposalResponse(
            JsonNode proposal,
            String provider,
            String model,
            BigDecimal estimatedCostUsd,
            JsonNode usage,
            String gatewayRequestId,
            String gatewayStatus,
            String costStatus) {
        ProposalResponse(JsonNode proposal, String provider, String model,
                         BigDecimal estimatedCostUsd, JsonNode usage) {
            this(proposal, provider, model, estimatedCostUsd, usage, null, null, null);
        }
    }

    record ValidationResponse(
            boolean accepted,
            JsonNode normalizedProposal,
            String proposalHash,
            JsonNode ruleCheck,
            JsonNode validation,
            JsonNode instructionCheck,
            List<String> issues) {
    }

    record ContextResponse(JsonNode context, String digest) {
    }

    record JobSubmission(
            String taskId,
            String runId,
            int taskType,
            String taskName,
            String taskKey,
            String idempotencyKey,
            String parentExternalJobId,
            String inputDigest,
            JsonNode parameters) {
    }

    record JobSnapshot(
            String jobId,
            String state,
            JsonNode result,
            String failureCode,
            String failureMessage,
            boolean retryable) {
        boolean succeeded() {
            return "succeeded".equals(state);
        }

        boolean failed() {
            return "failed".equals(state) || "cancelled".equals(state);
        }

        boolean terminal() {
            return succeeded() || failed();
        }
    }

    interface ProposalPort {
        ProposalResponse propose(ProposalRequest request);
    }

    interface ValidatorPort {
        ValidationResponse validate(JsonNode proposal);
    }

    interface ContextPort {
        ContextResponse read(int limit);
    }

    interface ResearchJobPort {
        JobSnapshot submit(JobSubmission submission);

        JobSnapshot status(String jobId, String idempotencyKey);
    }

    static final class PortUnavailableException extends RuntimeException {
        PortUnavailableException(String message) {
            super(message);
        }

        PortUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static final class PortProtocolException extends RuntimeException {
        PortProtocolException(String message) {
            super(message);
        }

        PortProtocolException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static final class PortBudgetException extends RuntimeException {
        PortBudgetException(String message) {
            super(message);
        }

        PortBudgetException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private AutonomousResearchPorts() {
    }
}
