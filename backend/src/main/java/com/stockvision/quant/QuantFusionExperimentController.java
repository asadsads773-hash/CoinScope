package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockvision.auth.AuthPrincipal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/quant/research/fusion")
public class QuantFusionExperimentController {
    private final QuantFusionExperimentService service;

    public QuantFusionExperimentController(QuantFusionExperimentService service) {
        this.service = service;
    }

    @GetMapping("/settings")
    public ResponseEntity<JsonNode> settings(Authentication authentication) {
        principal(authentication);
        return response(HttpStatus.OK, service.settings());
    }

    @PutMapping("/settings")
    public ResponseEntity<JsonNode> updateSettings(Authentication authentication, @RequestBody JsonNode body) {
        return response(HttpStatus.OK, service.setEnabled(principal(authentication), body));
    }

    @PostMapping("/experiments")
    public ResponseEntity<JsonNode> create(Authentication authentication,
                                           @RequestHeader(value = "Idempotency-Key", required = false)
                                           String idempotencyKey,
                                           @RequestBody JsonNode body) {
        JsonNode result = service.create(principal(authentication), idempotencyKey, body);
        HttpStatus status = "FAILED".equals(result.path("status").asText())
                ? HttpStatus.OK : HttpStatus.CREATED;
        var response = ResponseEntity.status(status).cacheControl(CacheControl.noStore());
        if (status == HttpStatus.CREATED) {
            response.header("Location", "/api/quant/research/fusion/experiments/" + result.path("taskId").asText());
        }
        return response.body(result);
    }

    @GetMapping("/experiments")
    public ResponseEntity<JsonNode> list(Authentication authentication,
                                         @RequestParam(defaultValue = "50") int limit) {
        return response(HttpStatus.OK, service.list(principal(authentication), limit));
    }

    @GetMapping("/experiments/{taskId}")
    public ResponseEntity<JsonNode> detail(Authentication authentication, @PathVariable String taskId) {
        return response(HttpStatus.OK, service.detail(principal(authentication), taskId));
    }

    private static ResponseEntity<JsonNode> response(HttpStatus status, JsonNode body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }

    private static AuthPrincipal principal(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录。");
        }
        return principal;
    }
}
