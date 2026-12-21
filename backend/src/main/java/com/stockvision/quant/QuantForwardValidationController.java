package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class QuantForwardValidationController {
    private final QuantForwardValidationService service;

    QuantForwardValidationController(QuantForwardValidationService service) {
        this.service = service;
    }

    @GetMapping("/api/quant/live/forward-observations")
    JsonNode overview() {
        return service.overview();
    }

    @GetMapping("/api/quant/live/forward-observations/{observationId}")
    JsonNode report(@PathVariable String observationId) {
        return service.report(observationId);
    }

    @GetMapping("/api/quant/live/forward-sealed-results/{resultId}")
    JsonNode sealedResult(@PathVariable String resultId) {
        return service.sealedResult(resultId);
    }

    @PostMapping("/api/quant/live/forward-observations")
    JsonNode freeze(@RequestBody JsonNode input, Authentication authentication) {
        return service.freeze(input, authentication == null ? null : authentication.getName());
    }

    @PostMapping("/api/quant/live/forward-observations/{observationId}/sample")
    JsonNode sample(@PathVariable String observationId) {
        return service.sample(observationId);
    }
}
