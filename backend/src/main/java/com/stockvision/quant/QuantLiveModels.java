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
                   Instant lastTickTime, String message, JsonNode runtime, Instant flatReconciledAt) {
        Session(String sessionId, String accountId, String templateId, String strategyName, String instId,
                String bar, JsonNode parameters, BigDecimal unitVolume, BigDecimal priceTick, String status,
                String terminalStatus, Instant createdAt, Instant updatedAt, Instant lastBarTime,
                Instant lastTickTime, String message, JsonNode runtime) {
            this(sessionId, accountId, templateId, strategyName, instId, bar, parameters, unitVolume, priceTick,
                    status, terminalStatus, createdAt, updatedAt, lastBarTime, lastTickTime, message, runtime, null);
        }
    }
    public record SessionSummary(String sessionId, String strategyName, String instId, String bar,
                                 String status, Instant updatedAt) { }
    public record SessionData(String sessionId, String templateId, String strategyName, String instId,
                  String bar, JsonNode parameters, BigDecimal unitVolume, BigDecimal priceTick, String status,
                  Instant createdAt, Instant updatedAt, Instant lastBarTime, Instant lastTickTime, String message,
                  JsonNode variables, JsonNode positionUnits, JsonNode logs, List<JsonNode> orders, JsonNode stops,
                  ReconciliationData reconciliation, String lifecycleVersionId,
                  String lifecycleBindingStatus, String lifecycleManagementClass,
                  String lifecycleBindingDigest, Long lifecycleEffectiveRevision,
                  String lifecycleGateMessage) {
        SessionData(String sessionId, String templateId, String strategyName, String instId,
                    String bar, JsonNode parameters, BigDecimal unitVolume, BigDecimal priceTick,
                    String status, Instant createdAt, Instant updatedAt, Instant lastBarTime,
                    Instant lastTickTime, String message, JsonNode variables, JsonNode positionUnits,
                    JsonNode logs, List<JsonNode> orders, JsonNode stops,
                    ReconciliationData reconciliation) {
            this(sessionId, templateId, strategyName, instId, bar, parameters, unitVolume,
                    priceTick, status, createdAt, updatedAt, lastBarTime, lastTickTime, message,
                    variables, positionUnits, logs, orders, stops, reconciliation, null,
                    "LEGACY_UNMANAGED", "LEGACY_COMPATIBLE", null, null,
                    "调用方未提供生命周期绑定视图。");
        }
    }
    public record ReconciliationData(String status, BigDecimal actualNetContracts, BigDecimal managedNetContracts,
                  BigDecimal differenceContracts, String message, Instant checkedAt, boolean canConfirmFlat,
                  String scope, BigDecimal sessionManagedNetContracts, Boolean exchangeFlat) {
        ReconciliationData(String status, BigDecimal actualNetContracts, BigDecimal managedNetContracts,
                           BigDecimal differenceContracts, String message, Instant checkedAt, boolean canConfirmFlat) {
            this(status, actualNetContracts, managedNetContracts, differenceContracts, message, checkedAt,
                    canConfirmFlat, "ACCOUNT_INSTRUMENT", null, null);
        }
        ReconciliationData(String status, BigDecimal actualNetContracts, BigDecimal managedNetContracts,
                           BigDecimal differenceContracts, String message, Instant checkedAt) {
            this(status, actualNetContracts, managedNetContracts, differenceContracts, message, checkedAt, false);
        }
        ReconciliationData forSession(BigDecimal contracts) {
            return new ReconciliationData(status, actualNetContracts, managedNetContracts, differenceContracts,
                    message, checkedAt, canConfirmFlat, scope, contracts, exchangeFlat);
        }
    }
    public record State(List<SessionData> sessions, JsonNode broker, JsonNode exchange, JsonNode connection,
                        List<JsonNode> instruments, int pollSeconds, Instant at) { }
}
