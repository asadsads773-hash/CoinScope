package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/quant")
public class QuantResearchController {
    private final QuantResearchService service;
    public QuantResearchController(QuantResearchService service) { this.service = service; }

    @GetMapping("/research")
    public JsonNode research(@RequestParam(defaultValue = "BTC-USDT-SWAP") String instId,
                            @RequestParam(defaultValue = "15m") String bar) {
        return service.research(instId, bar);
    }
}
