package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import org.junit.jupiter.api.Test;

class QuantResearchDigestTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void pythonFloatFormattingMatchesReferenceValues() {
        assertEquals("0.0", QuantResearchDigest.pythonFloat(0.0));
        assertEquals("-0.0", QuantResearchDigest.pythonFloat(-0.0));
        assertEquals("100000.0", QuantResearchDigest.pythonFloat(100000.0));
        assertEquals("0.001", QuantResearchDigest.pythonFloat(0.001));
        assertEquals("1e-06", QuantResearchDigest.pythonFloat(0.000001));
        assertEquals("1e-05", QuantResearchDigest.pythonFloat(0.00001));
        assertEquals("0.0001", QuantResearchDigest.pythonFloat(0.0001));
        assertEquals("1e+16", QuantResearchDigest.pythonFloat(1e16));
        assertEquals("1.2345678901234567e+20", QuantResearchDigest.pythonFloat(1.2345678901234567e20));
    }

    @Test
    void digestMatchesPythonJsonDumpsReference() throws Exception {
        ObjectNode frozen = (ObjectNode) mapper.readTree("""
                {
                  "templateId":"double-ma",
                  "strategyVersion":"1.0.0",
                  "strategyCodeDigest":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                  "instId":"BTC-USDT-SWAP",
                  "bar":"4H",
                  "bars":2,
                  "capital":200.0,
                  "rate":0.001,
                  "slippage":0.0,
                  "size":0.01,
                  "priceTick":0.1,
                  "minSize":0.01,
                  "lotSize":0.01,
                  "seed":7,
                  "matchingRule":"next-bar-open-ohlc-no-intrabar-ordering-v1",
                  "includeFunding":true,
                  "fundingEvents":[{"datetime":"2025-01-01T04:00:00+00:00","rate":0.0001}],
                  "parameters":{"fast_window":10,"slow_window":20},
                  "candles":[
                    {"datetime":"2025-01-01T00:00:00Z","open":100.0,"high":101.0,"low":99.0,"close":100.5,"volume":1.25},
                    {"datetime":"2025-01-01T04:00:00Z","open":100.5,"high":102.0,"low":100.0,"close":101.5,"volume":2.0}
                  ]
                }
                """);
        String codeDigest = "a".repeat(64);
        Map<String, String> types = Map.of("fast_window", "integer", "slow_window", "integer");
        assertEquals("7ccb807aa3165bc09f18b18e1d6c7beaa7167f2ad98818ba124c37e5434e2b9d",
                QuantResearchDigest.requestDigest(frozen, codeDigest, types));
        assertEquals("4c28b74821501b052ad04bad53167d97b96e07ae1cd6c5ef07fba46f123be5ad",
                QuantResearchDigest.inputDigest(frozen, codeDigest, types));

        frozen.put("executionMode", "executable")
                .put("leverage", 5).put("liquidityPolicy", "bar_volume_participation")
                .put("maxVolumeParticipationRate", 0.02);
        String executableRequest = QuantResearchDigest.requestDigest(frozen, codeDigest, types);
        String executableInput = QuantResearchDigest.inputDigest(frozen, codeDigest, types);
        assertEquals("e0526fbe9dc5ee2029543fe04fb5c6301f8af57fa07cc8d301852d0a5ff211fe",
                executableRequest);
        assertEquals("ee6435ff5c0f2253812222270d5adf52c3b2ed99d7ff94dba5874d8b2a414b96",
                executableInput);

        frozen.put("leverage", 6).put("maxVolumeParticipationRate", 0.03);
        assertNotEquals(executableRequest, QuantResearchDigest.requestDigest(frozen, codeDigest, types));
        assertNotEquals(executableInput, QuantResearchDigest.inputDigest(frozen, codeDigest, types));
    }

    @Test
    void timestampCanonicalizationRejectsNanosInsteadOfTruncating() {
        assertEquals("2025-01-01T00:00:00.123456+00:00",
                QuantResearchDigest.pythonTimestamp("2025-01-01T00:00:00.123456Z"));
        assertThrows(IllegalArgumentException.class,
                () -> QuantResearchDigest.pythonTimestamp("2025-01-01T00:00:00.123456789Z"));
    }
}
