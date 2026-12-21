package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class QuantResearchBacktestRequestTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void acceptsIndependentResearchBudgetAndFrozenContractSettings() {
        ObjectNode input = base("BTC-USDT-SWAP").put("bar", "4H").put("bars", 300)
                .put("capital", 200).put("seed", 42).put("includeFunding", true)
                .put("minSize", 0.01).put("lotSize", 0.01).put("priceTick", 0.1)
                .put("strategyVersion", "1.0.0")
                .put("matchingRule", QuantResearchBacktestRequest.MATCHING_RULE);
        QuantResearchBacktestRequest request = QuantResearchBacktestRequest.parse(input, mapper);
        assertEquals("BTC-USDT-SWAP", request.instId());
        assertEquals("SWAP", request.marketType());
        assertEquals(200, request.payload().path("capital").decimalValue().intValue());
        assertEquals(42, request.payload().path("seed").asInt());
        assertTrue(request.payload().path("includeFunding").asBoolean());
        assertEquals("research", request.executionMode());
        assertEquals(0, request.leverage().compareTo(java.math.BigDecimal.ONE));
        assertEquals("none", request.payload().path("liquidityPolicy").asText());
        assertEquals(0, request.maxVolumeParticipationRate().signum());
        assertEquals("BTC-USDT-SWAP", request.payload().path("instId").asText());
        assertEquals("1.0.0", request.payload().path("strategyVersion").asText());
    }

    @Test
    void parsesExecutableConstraintsAndFreezesResearchModeToNeutralValues() {
        QuantResearchBacktestRequest executableDefaults =
                QuantResearchBacktestRequest.parse(base("BTC-USDT-SWAP")
                        .put("executionMode", "executable"), mapper);
        assertEquals(0, executableDefaults.leverage().compareTo(java.math.BigDecimal.ONE));
        assertEquals(0, executableDefaults.maxVolumeParticipationRate()
                .compareTo(new java.math.BigDecimal("0.01")));

        ObjectNode executable = base("BTC-USDT-SWAP")
                .put("executionMode", "executable").put("leverage", 5)
                .put("maxVolumeParticipationRate", 0.02);
        QuantResearchBacktestRequest parsedExecutable =
                QuantResearchBacktestRequest.parse(executable, mapper);
        assertEquals("executable", parsedExecutable.executionMode());
        assertEquals(0, parsedExecutable.leverage().compareTo(new java.math.BigDecimal("5")));
        assertEquals("bar_volume_participation",
                parsedExecutable.payload().path("liquidityPolicy").asText());
        assertEquals(0, parsedExecutable.maxVolumeParticipationRate()
                .compareTo(new java.math.BigDecimal("0.02")));

        ObjectNode research = base("BTC-USDT-SWAP")
                .put("executionMode", "research").put("leverage", 25)
                .put("maxVolumeParticipationRate", 0.5);
        QuantResearchBacktestRequest parsedResearch =
                QuantResearchBacktestRequest.parse(research, mapper);
        assertEquals("research", parsedResearch.executionMode());
        assertEquals(0, parsedResearch.leverage().compareTo(java.math.BigDecimal.ONE));
        assertEquals("none", parsedResearch.payload().path("liquidityPolicy").asText());
        assertEquals(0, parsedResearch.maxVolumeParticipationRate().signum());
    }

    @Test
    void rejectsInvalidExecutionModeLeverageAndParticipation() {
        for (String json : java.util.List.of(
                "{\"executionMode\":\"capital\"}",
                "{\"executionMode\":\"\"}",
                "{\"executionMode\":null}",
                "{\"executionMode\":\"executable\",\"leverage\":0}",
                "{\"executionMode\":\"executable\",\"leverage\":-1}",
                "{\"executionMode\":\"executable\",\"maxVolumeParticipationRate\":0}",
                "{\"executionMode\":\"executable\",\"maxVolumeParticipationRate\":1.01}",
                "{\"executionMode\":\"executable\",\"maxVolumeParticipationRate\":-0.01}")) {
            ObjectNode input = base("BTC-USDT-SWAP");
            com.fasterxml.jackson.databind.JsonNode extra;
            try {
                extra = mapper.readTree(json);
            } catch (Exception exception) {
                throw new AssertionError(exception);
            }
            input.setAll((ObjectNode) extra);
            assertThrows(ResponseStatusException.class,
                    () -> QuantResearchBacktestRequest.parse(input, mapper), json);
        }
    }

    @Test
    void inclusiveRangeDeterminesAlignedBarCount() {
        Instant start = Instant.parse("2025-01-01T00:00:00Z");
        Instant end = start.plusSeconds(14_400L * 299);
        ObjectNode input = base("BTC-USDT").put("bar", "4H")
                .put("startAt", start.toString()).put("endAt", end.toString()).put("capital", 250);
        QuantResearchBacktestRequest request = QuantResearchBacktestRequest.parse(input, mapper);
        assertEquals(300, request.bars());
        assertEquals(start.toString(), request.startAt());
        assertEquals(end.toString(), request.endAt());

        input.put("bars", 299);
        assertThrows(ResponseStatusException.class,
                () -> QuantResearchBacktestRequest.parse(input, mapper));
        input.remove("bars");
        input.put("endAt", end.plusSeconds(900).toString());
        assertThrows(ResponseStatusException.class,
                () -> QuantResearchBacktestRequest.parse(input, mapper));
    }

    @Test
    void rejectsSubMillisecondRangeInsteadOfTruncatingToAlignedBar() {
        Instant start = Instant.parse("2025-01-01T00:00:00.000000001Z");
        Instant end = start.plusSeconds(14_400L * 299);
        ObjectNode input = base("BTC-USDT").put("bar", "4H")
                .put("startAt", start.toString()).put("endAt", end.toString()).put("capital", 250);
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> QuantResearchBacktestRequest.parse(input, mapper));
        assertTrue(error.getReason().contains("亚毫秒"));
    }

    @Test
    void rejectsUnsupportedWhitelistFieldsAndUnsafeFundingInjection() {
        for (String json : java.util.List.of(
                "{\"templateId\":\"double-ma\",\"instId\":\"SOL-USDT-SWAP\",\"bar\":\"4H\",\"bars\":300}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"bar\":\"4H\",\"bars\":300,\"capital\":9.99}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"bar\":\"4H\",\"bars\":300,\"seed\":-1}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"bar\":\"4H\",\"bars\":300,\"matchingRule\":\"same-bar-close\"}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"bar\":\"4H\",\"bars\":300,\"fundingEvents\":[]}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"bar\":\"4H\",\"bars\":300,\"code\":\"import os\"}")) {
            assertThrows(ResponseStatusException.class,
                    () -> QuantResearchBacktestRequest.parse(mapper.readTree(json), mapper), json);
        }
    }

    private ObjectNode base(String instId) {
        return mapper.createObjectNode().put("templateId", "double-ma").put("instId", instId)
                .put("bar", "4H").put("bars", 300).put("capital", 200);
    }
}
