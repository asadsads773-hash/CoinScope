package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class QuantCapitalEfficiencyController {
    private final QuantCapitalEfficiencyService demo;
    private final QuantCapitalEfficiencyService real;

    QuantCapitalEfficiencyController(
            @Qualifier("quantDemoCapitalEfficiencyService") QuantCapitalEfficiencyService demo,
            @Qualifier("quantRealCapitalEfficiencyService") QuantCapitalEfficiencyService real) {
        this.demo = demo;
        this.real = real;
    }

    @GetMapping("/api/quant/live/capital-efficiency")
    JsonNode demo(@RequestParam(required = false) String from,
                  @RequestParam(required = false) String to) {
        return demo.report(from, to);
    }

    @GetMapping("/api/quant/real/capital-efficiency")
    JsonNode real(@RequestParam(required = false) String from,
                  @RequestParam(required = false) String to) {
        return real.report(from, to);
    }
}
