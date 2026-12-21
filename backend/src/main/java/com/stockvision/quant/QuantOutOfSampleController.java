package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockvision.auth.AuthPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/quant/out-of-sample")
public class QuantOutOfSampleController {
    private final QuantOutOfSampleService service;

    public QuantOutOfSampleController(QuantOutOfSampleService service) {
        this.service = service;
    }

    @GetMapping("/tasks")
    public JsonNode list(Authentication authentication) {
        return service.list(principal(authentication).accountId());
    }

    @PostMapping("/tasks")
    public JsonNode create(Authentication authentication, @RequestBody JsonNode input) {
        AuthPrincipal owner = principal(authentication);
        return service.create(owner.accountId(), owner.username(), input);
    }

    @GetMapping("/tasks/{taskId}")
    public JsonNode get(Authentication authentication, @PathVariable String taskId) {
        return service.get(principal(authentication).accountId(), taskId);
    }

    @GetMapping("/tasks/{taskId}/events")
    public JsonNode events(Authentication authentication, @PathVariable String taskId) {
        return service.events(principal(authentication).accountId(), taskId);
    }

    @PostMapping("/tasks/{taskId}/runs")
    public JsonNode run(Authentication authentication, @PathVariable String taskId,
            @RequestBody JsonNode input) {
        AuthPrincipal owner = principal(authentication);
        return service.run(owner.accountId(), owner.username(), taskId, input);
    }

    @PostMapping("/tasks/{taskId}/holdout")
    public JsonNode holdout(Authentication authentication, @PathVariable String taskId,
            @RequestBody(required = false) JsonNode input) {
        AuthPrincipal owner = principal(authentication);
        return service.holdout(owner.accountId(), owner.username(), taskId, input);
    }

    @PostMapping("/tasks/{taskId}/disable")
    public JsonNode disable(Authentication authentication, @PathVariable String taskId) {
        AuthPrincipal owner = principal(authentication);
        return service.disable(owner.accountId(), owner.username(), taskId);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformedRequest(HttpMessageNotReadableException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "样本外验证请求 JSON 格式无效。");
    }

    private static AuthPrincipal principal(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前会话缺少可用的操作员身份。");
        }
        return principal;
    }
}
