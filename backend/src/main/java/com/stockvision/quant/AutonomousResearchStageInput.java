package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

final class AutonomousResearchStageInput {
    private AutonomousResearchStageInput() {
    }

    static ObjectNode build(AutonomousResearchPorts.JobSubmission submission) {
        return build(submission.taskId(), submission.runId(), submission.taskType(),
                submission.taskKey(), submission.idempotencyKey(),
                submission.parentExternalJobId(), submission.parameters());
    }

    static ObjectNode build(String taskId, String runId, int item, String taskKey,
                            String idempotencyKey, String parentJobId, JsonNode parameters) {
        ObjectNode input = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        input.put("schemaVersion", "v12.ai-research.stage-input.v1");
        input.put("item", item);
        input.put("taskId", taskId);
        input.put("runId", runId);
        input.put("taskKey", taskKey);
        input.put("idempotencyKey", idempotencyKey);
        if (parentJobId == null) input.putNull("parentJobId");
        else input.put("parentJobId", parentJobId);
        input.set("proposal", parameters.path("proposal").deepCopy());
        input.set("normalizedProposal", parameters.path("normalizedProposal").deepCopy());
        input.put("proposalHash", parameters.path("proposalHash").asText(""));
        if (parameters.has("verifiedParent")) {
            input.set("verifiedParent", parameters.get("verifiedParent").deepCopy());
        } else {
            input.putNull("verifiedParent");
        }
        input.set("stageConstraints", parameters.path("stageConstraints").deepCopy());
        input.put("researchOnly", true);
        return input;
    }
}
