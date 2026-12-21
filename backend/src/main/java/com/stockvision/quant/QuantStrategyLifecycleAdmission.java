package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;

/** Narrow execution-side port; lifecycle code never depends on a trading gateway. */
interface QuantStrategyLifecycleAdmission {
    record BindingInfo(String versionId, String bindingStatus, String managementClass,
                       String bindingDigest, Long effectiveRevision, boolean newRiskAllowed,
                       String message) { }

    void requireSimulationStart(String versionId, OkxTradingEnvironment environment, String templateId,
                                String instId, String bar, JsonNode parameters);

    void bindSession(String versionId, OkxTradingEnvironment environment, String accountId,
                     String sessionId, String actor);

    boolean newRiskAllowed(OkxTradingEnvironment environment, String sessionId);

    BindingInfo bindingInfo(OkxTradingEnvironment environment, String sessionId);
}
