package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;

record QuantRiskProposal(String instId, String direction, BigDecimal volume, BigDecimal price, JsonNode instrument) {
}
