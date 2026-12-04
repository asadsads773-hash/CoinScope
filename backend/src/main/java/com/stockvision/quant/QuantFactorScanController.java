package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QuantFactorScanController {
    private final QuantFactorScanService service;

    public QuantFactorScanController(QuantFactorScanService service) {
        this.service = service;
    }

    @PostMapping("/api/quant/factors/scan")
    public JsonNode scan(@RequestBody JsonNode input) {
        return service.scan(input);
    }
}
