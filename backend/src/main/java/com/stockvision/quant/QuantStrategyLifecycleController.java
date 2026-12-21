package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.TradingAuthorization;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/quant/research/lifecycle")
class QuantStrategyLifecycleController {
    private final QuantStrategyLifecycleService service;
    private final TradingAuthorization authorization;

    QuantStrategyLifecycleController(QuantStrategyLifecycleService service,
                                     TradingAuthorization authorization) {
        this.service = service;
        this.authorization = authorization;
    }

    @GetMapping
    ResponseEntity<JsonNode> list(Authentication authentication,
                                  @RequestParam(required = false) String strategyKey,
                                  @RequestParam(defaultValue = "200") int limit) {
        operator(authentication);
        return ok(service.list(strategyKey, limit));
    }

    @GetMapping("/{versionId}")
    ResponseEntity<JsonNode> detail(Authentication authentication,
                                    @PathVariable String versionId) {
        operator(authentication);
        return ok(service.detail(versionId));
    }

    @PostMapping("/versions")
    ResponseEntity<JsonNode> create(Authentication authentication,
                                    @RequestBody JsonNode body) {
        operator(authentication);
        return ok(service.createVersion(body, actor(authentication)));
    }

    @PostMapping("/versions/{versionId}/transitions/preview")
    ResponseEntity<JsonNode> preview(Authentication authentication,
                                     @PathVariable String versionId,
                                     @RequestBody JsonNode body) {
        operator(authentication);
        return ok(service.previewTransition(versionId, body, actor(authentication)));
    }

    @PostMapping("/versions/{versionId}/evidence")
    ResponseEntity<JsonNode> bindEvidence(Authentication authentication,
                                          @PathVariable String versionId,
                                          @RequestBody JsonNode body) {
        operator(authentication);
        return ok(service.bindEvidence(versionId, body, actor(authentication)));
    }

    @PostMapping("/versions/{versionId}/transitions")
    ResponseEntity<JsonNode> confirm(Authentication authentication,
                                     @PathVariable String versionId,
                                     @RequestBody JsonNode body) {
        operator(authentication);
        return ok(service.confirmTransition(versionId, body, actor(authentication)));
    }

    @PostMapping("/versions/{versionId}/budget-renewals")
    ResponseEntity<JsonNode> renewBudget(Authentication authentication,
                                         @PathVariable String versionId,
                                         @RequestBody JsonNode body) {
        operator(authentication);
        return ok(service.renewBudget(versionId, body, actor(authentication)));
    }

    @PutMapping("/versions/{versionId}")
    ResponseEntity<JsonNode> rejectPut(Authentication authentication,
                                       @PathVariable String versionId) {
        operator(authentication);
        service.rejectVersionMutation(versionId);
        throw new IllegalStateException("unreachable");
    }

    @PatchMapping("/versions/{versionId}")
    ResponseEntity<JsonNode> rejectPatch(Authentication authentication,
                                         @PathVariable String versionId) {
        operator(authentication);
        service.rejectVersionMutation(versionId);
        throw new IllegalStateException("unreachable");
    }

    private void operator(Authentication authentication) {
        if (!authorization.canTrade(authentication)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "仅操作员可以管理策略生命周期与准入。");
        }
    }

    private static String actor(Authentication authentication) {
        if (authentication == null || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录。");
        }
        return authentication.getName();
    }

    private static ResponseEntity<JsonNode> ok(JsonNode body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<JsonNode> malformed() {
        ObjectNode body = JsonNodeFactory.instance.objectNode()
                .put("detail", "策略生命周期请求 JSON 格式无效。");
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .cacheControl(CacheControl.noStore()).body(body);
    }
}
