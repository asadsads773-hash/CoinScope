package com.stockvision.crypto;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/crypto")
public class CryptoOrderFlowController {
    private final CryptoOrderFlowService service;
    public CryptoOrderFlowController(CryptoOrderFlowService service) { this.service = service; }

    @GetMapping("/{instId}/order-flow")
    public CryptoOrderFlowService.OrderFlow orderFlow(@PathVariable String instId) { return service.getOrderFlow(instId); }
}
