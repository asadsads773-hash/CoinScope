package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.auth.TradingAuthorization;
import java.time.Instant;
import java.time.OffsetDateTime;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Research-only endpoints for price behavior observations and tasks. */
@RestController
@RequestMapping("/api/quant/research/price-behavior")
public class PriceBehaviorResearchController {
    private final PriceBehaviorResearchService service;
    private final TradingAuthorization authorization;

    public PriceBehaviorResearchController(PriceBehaviorResearchService service,
            TradingAuthorization authorization) {
        this.service = service;
        this.authorization = authorization;
    }

    @GetMapping("/status")
    public ResponseEntity<JsonNode> status() {
        return ok(service.status());
    }

    @GetMapping("/types")
    public ResponseEntity<JsonNode> types() {
        return ok(service.types());
    }

    @GetMapping("/summary")
    public ResponseEntity<JsonNode> summary(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) Integer horizonBars) {
        return ok(service.summary(instant(from), instant(to), horizonBars));
    }

    @GetMapping("/observations")
    public ResponseEntity<JsonNode> observations(@RequestParam(required = false) String instId,
            @RequestParam(required = false) String direction, @RequestParam(required = false) String outcome,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) Integer horizonBars, @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        return ok(service.observations(instId, direction, outcome, instant(from), instant(to), horizonBars,
                limit, offset));
    }

    @GetMapping("/observations/{id}")
    public ResponseEntity<JsonNode> observation(@PathVariable long id) {
        return ok(service.observation(id));
    }

    @GetMapping("/tasks")
    public ResponseEntity<JsonNode> tasks(Authentication authentication,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) String idempotencyKey) {
        return ok(service.listTasks(principal(authentication), limit, idempotencyKey));
    }

    @GetMapping("/tasks/{taskId}")
    public ResponseEntity<JsonNode> task(Authentication authentication, @PathVariable String taskId) {
        return ok(service.getTask(principal(authentication), taskId));
    }

    @GetMapping("/tasks/{taskId}/events")
    public ResponseEntity<JsonNode> taskEvents(Authentication authentication, @PathVariable String taskId,
            @RequestParam(defaultValue = "0") int after) {
        return ok(service.taskEvents(principal(authentication), taskId, after));
    }

    @PostMapping("/tasks")
    public ResponseEntity<JsonNode> submit(Authentication authentication, @RequestBody JsonNode body) {
        operator(authentication);
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore())
                .body(service.submit(principal(authentication), body));
    }

    @PostMapping("/types/{taskType}/{action}")
    public ResponseEntity<JsonNode> toggleType(Authentication authentication, @PathVariable String taskType,
            @PathVariable String action) {
        operator(authentication);
        if (!PriceBehaviorResearchService.TASK_TYPE.equals(taskType)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未知的价格行为研究任务类型。");
        }
        if (!"enable".equals(action) && !"disable".equals(action)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "action 仅支持 enable 或 disable。");
        }
        return ok(service.setTypeEnabled(principal(authentication), "enable".equals(action)));
    }

    private void operator(Authentication authentication) {
        if (!authorization.canTrade(authentication)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅操作员可以提交或停用研究任务。");
        }
    }

    private AuthPrincipal principal(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        return principal;
    }

    private static ResponseEntity<JsonNode> ok(JsonNode body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static Instant instant(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return OffsetDateTime.parse(value.trim()).toInstant();
        } catch (RuntimeException first) {
            try {
                return Instant.parse(value.trim());
            } catch (RuntimeException second) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "时间必须带时区，例如 2026-12-18T00:00:00Z。");
            }
        }
    }
}
