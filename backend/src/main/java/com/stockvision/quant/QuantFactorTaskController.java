package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.auth.TradingAuthorization;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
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
@RequestMapping("/api/quant/research/factor-scan")
public class QuantFactorTaskController {
    private final QuantFactorTaskService service;
    private final TradingAuthorization trading;

    public QuantFactorTaskController(QuantFactorTaskService service, TradingAuthorization trading) {
        this.service = service;
        this.trading = trading;
    }

    @PostMapping("/jobs")
    public ResponseEntity<JsonNode> submit(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody JsonNode body, Authentication authentication) {
        var task = service.submit(owner(authentication), idempotencyKey, body);
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(task);
    }

    @GetMapping("/jobs")
    public ResponseEntity<JsonNode> list(@RequestParam(value = "type", required = false) String type,
                                         Authentication authentication) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.list(owner(authentication), type));
    }

    @GetMapping("/jobs/{id}")
    public ResponseEntity<JsonNode> detail(@PathVariable String id, Authentication authentication) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.detail(owner(authentication), id));
    }

    @PostMapping("/jobs/{id}/cancel")
    public ResponseEntity<JsonNode> cancel(@PathVariable String id, Authentication authentication) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.cancel(owner(authentication), id));
    }

    @PostMapping("/jobs/{id}/disable")
    public ResponseEntity<JsonNode> disable(@PathVariable String id, Authentication authentication) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.disable(owner(authentication), id));
    }

    @PostMapping("/jobs/{id}/enable")
    public ResponseEntity<JsonNode> enable(@PathVariable String id, Authentication authentication) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.enable(owner(authentication), id));
    }

    @PostMapping("/schedule")
    public ResponseEntity<JsonNode> schedule(@RequestBody JsonNode body, Authentication authentication) {
        if (!trading.canTrade(authentication)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只有操作员可以切换因子自动挖掘定时开关。");
        }
        if (body == null || !body.isObject() || body.size() != 1 || !body.path("enabled").isBoolean()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "定时开关请求必须仅包含布尔字段 enabled。");
        }
        var updatedBy = owner(authentication);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.setSchedule(body.path("enabled").asBoolean(), updatedBy));
    }

    private static String owner(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录。");
        }
        return principal.accountId();
    }
}
