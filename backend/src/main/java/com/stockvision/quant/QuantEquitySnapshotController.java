package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class QuantEquitySnapshotController {
    private final QuantEquitySnapshotService demo;
    private final QuantEquitySnapshotService real;

    QuantEquitySnapshotController(
            @Qualifier("quantDemoEquitySnapshotService") QuantEquitySnapshotService demo,
            @Qualifier("quantRealEquitySnapshotService") QuantEquitySnapshotService real) {
        this.demo = demo;
        this.real = real;
    }

    @GetMapping("/api/quant/live/equity-history")
    JsonNode demoHistory(@RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        return demo.history(from, to);
    }

    @GetMapping("/api/quant/real/equity-history")
    JsonNode realHistory(@RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        return real.history(from, to);
    }
}
