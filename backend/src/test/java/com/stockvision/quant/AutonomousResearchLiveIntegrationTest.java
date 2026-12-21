package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "V12_31_LIVE_RESEARCH_URL", matches = ".+")
class AutonomousResearchLiveIntegrationTest {
    @Test
    void javaResearchClientSubmitsAndReadsDurablePythonWorkerResult() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode request = mapper.readTree(Files.readString(
                Path.of(System.getenv("V12_31_LIVE_INPUT_FILE"))));
        AutonomousResearchProperties properties = new AutonomousResearchProperties();
        properties.setResearchJobsUrl(System.getenv("V12_31_LIVE_RESEARCH_URL"));
        properties.setResearchJobsToken(System.getenv("V12_31_LIVE_RESEARCH_TOKEN"));
        properties.setRequestTimeoutMs(5_000);
        properties.setMaxResponseBytes(262_144);
        AutonomousResearchHttpClients clients =
                new AutonomousResearchHttpClients(properties, mapper);
        AutonomousResearchPorts.JobSubmission submission = new AutonomousResearchPorts.JobSubmission(
                request.path("taskId").asText(),
                request.path("runId").asText(),
                request.path("taskType").asInt(),
                request.path("taskName").asText(),
                request.path("taskKey").asText(),
                request.path("idempotencyKey").asText(),
                request.path("parentExternalJobId").isNull()
                        ? null : request.path("parentExternalJobId").asText(),
                request.path("inputDigest").asText(),
                request.path("parameters"));

        AutonomousResearchPorts.JobSnapshot submitted = clients.submit(submission);
        assertTrue(submitted.jobId().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"));
        AutonomousResearchPorts.JobSnapshot snapshot = submitted;
        Instant deadline = Instant.now().plus(Duration.ofSeconds(45));
        while (!snapshot.terminal() && Instant.now().isBefore(deadline)) {
            Thread.sleep(500);
            snapshot = clients.status(submitted.jobId(), submission.idempotencyKey());
        }
        assertTrue(snapshot.terminal(), "durable Python worker did not finish before timeout");
        assertTrue(snapshot.succeeded(), "failed: " + snapshot.failureCode());
        assertNotNull(snapshot.result());
        assertEquals("CANDIDATE", snapshot.result().path("conclusion").asText());
        assertTrue(snapshot.result().path("admitted").asBoolean());
        assertTrue(snapshot.result().path("outputDigest").asText().matches("[0-9a-f]{64}"));
        assertTrue(snapshot.result().path("evidence").path("normalizedProposal").isObject());
    }
}
