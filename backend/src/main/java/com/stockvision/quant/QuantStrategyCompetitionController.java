package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.auth.TradingAuthorization;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/quant/research/competitions")
class QuantStrategyCompetitionController {
    private final QuantStrategyCompetitionService service;
    private final TradingAuthorization authorization;

    QuantStrategyCompetitionController(QuantStrategyCompetitionService service,
                                       TradingAuthorization authorization) {
        this.service = service;
        this.authorization = authorization;
    }

    @PostMapping
    ResponseEntity<JsonNode> submit(Authentication authentication,
                                    @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                    @RequestBody JsonNode body) {
        operator(authentication);
        return ok(service.submit(principal(authentication), key, body));
    }

    @GetMapping
    ResponseEntity<JsonNode> list(Authentication authentication,
                                  @RequestParam(required = false) String status,
                                  @RequestParam(defaultValue = "50") int limit) {
        operator(authentication);
        return ok(service.list(principal(authentication), status, limit));
    }

    @GetMapping("/types")
    ResponseEntity<JsonNode> types(Authentication authentication) {
        operator(authentication);
        return ok(service.types());
    }

    @PostMapping("/types/{action}")
    ResponseEntity<JsonNode> toggleType(Authentication authentication, @PathVariable String action) {
        operator(authentication);
        if (!"enable".equals(action) && !"disable".equals(action)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "action 仅支持 enable 或 disable。");
        }
        return ok(service.setTypeEnabled(principal(authentication), "enable".equals(action)));
    }

    @GetMapping("/{jobId}")
    ResponseEntity<JsonNode> detail(Authentication authentication, @PathVariable String jobId) {
        operator(authentication);
        return ok(service.detail(principal(authentication), jobId));
    }

    @PostMapping("/{jobId}/resume")
    ResponseEntity<JsonNode> resume(Authentication authentication, @PathVariable String jobId) {
        operator(authentication);
        return ok(service.resume(principal(authentication), jobId));
    }

    private void operator(Authentication authentication) {
        if (!authorization.canTrade(authentication)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅操作员可以访问策略竞争任务。");
        }
    }

    private AuthPrincipal principal(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录。");
        }
        return principal;
    }

    private static ResponseEntity<JsonNode> ok(JsonNode body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<JsonNode> malformed() {
        ObjectNode body = JsonNodeFactory.instance.objectNode().put("detail", "策略竞争请求 JSON 格式无效。");
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).cacheControl(CacheControl.noStore()).body(body);
    }
}
