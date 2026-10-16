package com.stockvision.crypto;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/crypto")
public class AdvancedMarketMetricsController {
    private final AdvancedMarketMetricsService service;
    public AdvancedMarketMetricsController(AdvancedMarketMetricsService service) { this.service = service; }
    @GetMapping("/{instId}/advanced-metrics")
    public AdvancedMarketMetrics metrics(@PathVariable String instId) { return service.getMetrics(instId); }
}
