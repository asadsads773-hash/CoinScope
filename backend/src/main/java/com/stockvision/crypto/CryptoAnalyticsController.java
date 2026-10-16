package com.stockvision.crypto;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/crypto")
public class CryptoAnalyticsController {
    private final CryptoAnalyticsService service;
    public CryptoAnalyticsController(CryptoAnalyticsService service) { this.service = service; }
    @GetMapping("/{instId}/long-short-ratio")
    public CryptoAnalyticsService.LongShortRatio longShortRatio(@PathVariable String instId) { return service.getLongShortRatio(instId); }
    @GetMapping("/{instId}/basis")
    public CryptoAnalyticsService.Basis basis(@PathVariable String instId) { return service.getBasis(instId); }
    @GetMapping("/{instId}/order-book-imbalance")
    public CryptoAnalyticsService.OrderBookImbalance orderBookImbalance(@PathVariable String instId) { return service.getOrderBookImbalance(instId); }
    @GetMapping("/{instId}/volume")
    public CryptoAnalyticsService.Volume volume(@PathVariable String instId) { return service.getVolume(instId); }
}
