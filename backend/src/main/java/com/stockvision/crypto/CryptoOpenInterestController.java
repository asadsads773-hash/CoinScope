package com.stockvision.crypto;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/crypto")
public class CryptoOpenInterestController {
    private final CryptoOpenInterestService service;
    public CryptoOpenInterestController(CryptoOpenInterestService service) { this.service = service; }
    @GetMapping("/{instId}/open-interest")
    public CryptoOpenInterest openInterest(@PathVariable String instId) { return service.getOpenInterest(instId); }
}
