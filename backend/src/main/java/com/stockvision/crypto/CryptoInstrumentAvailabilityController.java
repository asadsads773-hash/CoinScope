package com.stockvision.crypto;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/crypto")
public class CryptoInstrumentAvailabilityController {
    private final CryptoInstrumentAvailabilityService availability;

    public CryptoInstrumentAvailabilityController(CryptoInstrumentAvailabilityService availability) {
        this.availability = availability;
    }

    @GetMapping("/instrument-availability")
    public Map<String, String> instruments(@RequestParam String instIds) {
        return availability.getAvailability(instIds);
    }
}
