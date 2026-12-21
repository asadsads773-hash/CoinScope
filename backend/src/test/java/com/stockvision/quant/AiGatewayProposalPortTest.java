package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

class AiGatewayProposalPortTest {
    private ObjectMapper mapper;
    private AiGatewayService gateway;
    private AiGatewayProposalPort port;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        gateway = mock(AiGatewayService.class);
        port = new AiGatewayProposalPort(gateway, mapper);
        when(gateway.settings()).thenReturn(mapper.createObjectNode().put("defaultProfileId", "profile-1"));
    }

    @Test
    void usesThirtyAuditGatewayAndReturnsStructuredProposalUsageAndCost() {
        ObjectNode response = mapper.createObjectNode();
        response.put("model", "model-x");
        response.put("text", "{\"schemaVersion\":\"v12.round3.proposal.v1\",\"proposalId\":\"prop-1\"}");
        response.putObject("usage").put("inputTokens", 120).put("outputTokens", 80).put("totalTokens", 200);
        response.putObject("cost").put("amountUsd", new BigDecimal("0.0123"));
        when(gateway.analyze(any(JsonNode.class), eq("SYSTEM:AI_RESEARCH"), eq("call-id-12345678")))
                .thenReturn(response);

        var result = port.propose(request());

        assertEquals("ai-gateway", result.provider());
        assertEquals("model-x", result.model());
        assertEquals(new BigDecimal("0.0123"), result.estimatedCostUsd());
        assertEquals("prop-1", result.proposal().path("proposalId").asText());
        assertEquals(200, result.usage().path("totalTokens").asInt());

        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(gateway).analyze(payload.capture(), eq("SYSTEM:AI_RESEARCH"), eq("call-id-12345678"));
        assertTrue(payload.getValue().path("question").asText().contains("只返回一个 JSON 对象"));
        JsonNode policy = payload.getValue().path("context").path("modules").path("proposalPolicy");
        assertFalse(policy.path("codeExecution").asBoolean());
        assertFalse(policy.path("tradePermissions").asBoolean());
        assertFalse(policy.path("riskChanges").asBoolean());
        assertEquals("[23,24,25,26,27]", policy.path("allowedTaskTypes").toString());
        assertEquals("v12.round3.proposal.v1", policy.path("schemaVersion").asText());
    }

    @Test
    void mapsGatewayBudgetRejectionToBudgetBlockWithoutProtocolAmbiguity() {
        when(gateway.analyze(any(JsonNode.class), eq("SYSTEM:AI_RESEARCH"), eq("call-id-12345678")))
                .thenThrow(new AiGatewayException(HttpStatus.TOO_MANY_REQUESTS, "BUDGET_REJECTED",
                        "月度预算已用尽。", "gateway-request", "BUDGET_REJECTED", true));
        assertThrows(AutonomousResearchPorts.PortBudgetException.class, () -> port.propose(request()));
    }

    @Test
    void rejectsNonJsonAndUnknownProviderOutcomesWithoutFallingBack() {
        ObjectNode invalid = mapper.createObjectNode().put("model", "model-x").put("text", "```json\n{}\n```");
        invalid.putObject("cost").put("amountUsd", new BigDecimal("0.01"));
        when(gateway.analyze(any(JsonNode.class), eq("SYSTEM:AI_RESEARCH"), eq("call-id-12345678")))
                .thenReturn(invalid);
        assertThrows(AutonomousResearchPorts.PortProtocolException.class, () -> port.propose(request()));
    }

    private AutonomousResearchPorts.ProposalRequest request() {
        ObjectNode context = mapper.createObjectNode().put("schemaVersion", "v12.ai-research.redacted-context.v1");
        context.putArray("items");
        return new AutonomousResearchPorts.ProposalRequest("run-1", "call-id-12345678", Instant.parse("2026-12-18T08:00:00Z"),
                "a".repeat(64), context, new BigDecimal("0.10"), List.of(23, 24, 25, 26, 27));
    }
}
