package com.stockvision.crypto;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/crypto")
public class CryptoOptionsController {
    private final CryptoOptionsService service;
    public CryptoOptionsController(CryptoOptionsService service) { this.service = service; }
    @GetMapping("/{instId}/options-metrics")
    public CryptoOptionsMetrics optionsMetrics(@PathVariable String instId) { return service.getMetrics(instId); }
}
