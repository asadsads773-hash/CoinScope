package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;

@FunctionalInterface
interface QuantRiskGate {
    void requireNewRisk(String accountId, JsonNode snapshot, QuantRiskProposal proposal);
}
