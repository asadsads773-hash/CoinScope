package com.stockvision.quant;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QuantRealAccountController {
    private final OkxRealAccountService service;

    public QuantRealAccountController(OkxRealAccountService service) {
        this.service = service;
    }

    @GetMapping("/api/quant/real/account")
    public OkxRealAccountService.Snapshot account() {
        return service.snapshot();
    }
}
