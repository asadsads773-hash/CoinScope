package com.stockvision.crypto;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/crypto")
public class CandleOutlookController {
    private final CandleOutlookService service;
    public CandleOutlookController(CandleOutlookService service) { this.service = service; }
    @GetMapping("/{instId}/candle-outlook")
    public CandleOutlook outlook(@PathVariable String instId, @RequestParam(defaultValue = "1D") String bar,
                                @RequestParam(required = false) String asOf) {
        return service.getOutlook(instId, bar, asOf);
    }
}
