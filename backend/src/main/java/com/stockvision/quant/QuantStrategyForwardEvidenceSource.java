package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;

/** Item-28B read-only adapter for item-29 forward acceptance evidence. */
interface QuantStrategyForwardEvidenceSource {
    JsonNode report(String observationId);
}
