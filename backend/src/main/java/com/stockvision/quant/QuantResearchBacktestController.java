package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.auth.TradingAuthorization;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/quant/research/backtests")
class QuantResearchBacktestController {
    private final QuantResearchJobService service;
    private final TradingAuthorization authorization;

    QuantResearchBacktestController(QuantResearchJobService service, TradingAuthorization authorization) {
        this.service = service;
        this.authorization = authorization;
    }

    @PostMapping
    ResponseEntity<JsonNode> submit(@RequestBody JsonNode body, Authentication authentication) {
        operator(authentication);
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore())
                .body(service.submit(principal(authentication), body));
    }

    @GetMapping
    ResponseEntity<JsonNode> list(Authentication authentication,
            @RequestParam(required = false) String taskType,
            @RequestParam(required = false) String jobType,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit) {
        operator(authentication);
        String type = taskType == null || taskType.isBlank() ? jobType : taskType;
        return ok(service.list(principal(authentication), type, status, limit));
    }

    @GetMapping("/types")
    ResponseEntity<JsonNode> types(Authentication authentication) {
        operator(authentication);
        return ok(service.types());
    }

    @GetMapping("/instruments/{instId}")
    ResponseEntity<JsonNode> instrument(Authentication authentication, @PathVariable String instId) {
        operator(authentication);
        return ok(service.instrument(instId));
    }

    @PostMapping("/types/{taskType}/{action}")
    ResponseEntity<JsonNode> toggleType(Authentication authentication, @PathVariable String taskType,
            @PathVariable String action) {
        operator(authentication);
        if (!"enable".equals(action) && !"disable".equals(action)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "action 仅支持 enable 或 disable。");
        }
        return ok(service.setTypeEnabled(principal(authentication), taskType, "enable".equals(action)));
    }

    @GetMapping("/{jobId}")
    ResponseEntity<JsonNode> detail(Authentication authentication, @PathVariable String jobId) {
        operator(authentication);
        return ok(service.detail(principal(authentication), jobId));
    }

    @GetMapping(value = "/{jobId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<String> events(Authentication authentication, @PathVariable String jobId,
            @RequestParam(defaultValue = "0") int after, HttpServletResponse response) {
        operator(authentication);
        response.setHeader("X-Accel-Buffering", "no");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(new MediaType("text", "event-stream", StandardCharsets.UTF_8))
                .body(service.sseEventStream(principal(authentication), jobId, after));
    }

    @PostMapping("/{jobId}/cancel")
    ResponseEntity<JsonNode> cancel(Authentication authentication, @PathVariable String jobId) {
        operator(authentication);
        return ok(service.cancel(principal(authentication), jobId));
    }

    @GetMapping("/{jobId}/export")
    ResponseEntity<byte[]> export(Authentication authentication, @PathVariable String jobId,
            @RequestParam(defaultValue = "json") String format) {
        operator(authentication);
        QuantResearchJobService.ExportFile file = service.export(principal(authentication), jobId, format);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(file.filename(), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType(file.contentType()))
                .body(file.content());
    }

    private void operator(Authentication authentication) {
        if (!authorization.canTrade(authentication)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅操作员可以访问历史回测任务。");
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
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).cacheControl(CacheControl.noStore())
                .body(new com.fasterxml.jackson.databind.node.ObjectNode(
                        com.fasterxml.jackson.databind.node.JsonNodeFactory.instance).put("detail", "研究任务请求 JSON 格式无效。"));
    }
}
