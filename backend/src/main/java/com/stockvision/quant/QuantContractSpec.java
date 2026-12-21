package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;

final class QuantContractSpec {
    private QuantContractSpec() { }

    static BigDecimal contractValue(JsonNode specification) {
        if (specification == null) return null;
        BigDecimal value = decimal(specification.path("ctVal"));
        JsonNode multiplierNode = specification.path("ctMult");
        BigDecimal multiplier = multiplierNode.isMissingNode() || multiplierNode.isNull()
                ? BigDecimal.ONE : decimal(multiplierNode);
        if (value == null || value.signum() <= 0 || multiplier == null || multiplier.signum() <= 0) return null;
        return value.multiply(multiplier);
    }

    private static BigDecimal decimal(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode() || node.isObject() || node.isArray()) return null;
        String value = node.asText("");
        if (value.isBlank()) return null;
        try {
            return new BigDecimal(value);
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
