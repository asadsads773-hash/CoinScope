package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

final class QuantLiveModels {
    private QuantLiveModels() { }
    record Session(String sessionId, String accountId, String templateId, String strategyName, String instId,
                   String bar, JsonNode parameters, BigDecimal unitVolume, BigDecimal priceTick, String status,
                   String terminalStatus, Instant createdAt, Instant updatedAt, Instant lastBarTime,
                   Instant lastTickTime, String message, JsonNode runtime) { }
    public record SessionData(String sessionId, String templateId, String strategyName, String instId,
                  String bar, JsonNode parameters, BigDecimal unitVolume, BigDecimal priceTick, String status,
                  Instant createdAt, Instant updatedAt, Instant lastBarTime, Instant lastTickTime, String message,
                  JsonNode variables, JsonNode positionUnits, JsonNode logs, List<JsonNode> orders, JsonNode stops) { }
    public record State(List<SessionData> sessions, JsonNode broker, JsonNode exchange, JsonNode connection, List<JsonNode> instruments, int pollSeconds) { }
}
