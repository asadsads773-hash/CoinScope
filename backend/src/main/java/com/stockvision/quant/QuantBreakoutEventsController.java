package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QuantBreakoutEventsController {
    private final QuantBreakoutEventsService service;

    public QuantBreakoutEventsController(QuantBreakoutEventsService service) { this.service = service; }

    @org.springframework.beans.factory.annotation.Autowired(required=false) private BtcEventAutomation automation;

    @GetMapping("/api/quant/breakout-events/btc-4h")
    public JsonNode btcEvents(@RequestParam(defaultValue = "1200") int bars) {
        var result = service.evaluate(bars);
        if (automation == null) return result;
        var copy = (com.fasterxml.jackson.databind.node.ObjectNode) result.deepCopy();
        copy.set("automation",automation.status());
        return copy;
    }
}
