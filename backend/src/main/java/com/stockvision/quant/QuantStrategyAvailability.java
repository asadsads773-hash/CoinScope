package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Scope retirement to selection and new sessions. Saved sessions and replays use the original templates. */
final class QuantStrategyAvailability {
    private static final String CONTRACT = "BTC-USDT-SWAP";
    private static final String BAR = "4H";
    private static final Set<String> RETIRED = Set.of("zscore-reversion", "adx-regime", "dual-thrust");

    private QuantStrategyAvailability() { }

    static JsonNode annotateCatalog(JsonNode catalog) {
        if (catalog == null || !catalog.path("templates").isArray()) return catalog;
        JsonNode result = catalog.deepCopy();
        for (JsonNode template : result.path("templates")) {
            if (template instanceof ObjectNode item && RETIRED.contains(item.path("id").asText())) {
                item.putArray("retiredFor").addObject().put("instId", CONTRACT).put("bar", BAR);
            }
        }
        return result;
    }

    static void requireSelectable(QuantBacktestRequest request) {
        if (CONTRACT.equals(request.instId()) && BAR.equals(request.bar()) && RETIRED.contains(request.templateId())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "该策略已从 BTC 永续 4 小时候选和新建列表下架，请选择其他策略或周期。");
        }
    }
}
