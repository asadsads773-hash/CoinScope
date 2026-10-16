package com.stockvision.crypto;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/crypto")
public class TechnicalOutlookController {
    private final TechnicalOutlookService service;
    public TechnicalOutlookController(TechnicalOutlookService service) { this.service = service; }
    @GetMapping("/{instId}/technical-outlook")
    public TechnicalOutlook outlook(@PathVariable String instId) { return service.getOutlook(instId); }
}
