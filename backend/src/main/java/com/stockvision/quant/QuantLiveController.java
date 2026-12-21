package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/quant/live")
public class QuantLiveController {
    private final QuantLiveService service;
    public QuantLiveController(QuantLiveService service) { this.service = service; }
    @GetMapping(value = "/state", params = "view=summary")
    public java.util.List<QuantLiveModels.SessionSummary> summaries(@RequestHeader("X-Paper-Account") String accountId) {
        return service.summaries(accountId);
    }

    @GetMapping("/state")
    public QuantLiveModels.State state(@RequestHeader("X-Paper-Account") String accountId) { return service.state(accountId); }
    @GetMapping("/instruments/{instId}")
    public JsonNode instrument(@PathVariable String instId) { return service.instrument(instId); }
    @GetMapping("/leverage/{instId}")
    public JsonNode leverage(@RequestHeader("X-Paper-Account") String accountId, @PathVariable String instId) { return service.leverage(accountId, instId); }
    @PostMapping("/sessions")
    public QuantLiveModels.SessionData start(@RequestHeader("X-Paper-Account") String accountId,
                                             @RequestBody JsonNode input) {
        return service.start(accountId, input);
    }
    @PostMapping("/sessions/{sessionId}/stop")
    public QuantLiveModels.SessionData stop(@RequestHeader("X-Paper-Account") String accountId, @PathVariable String sessionId) { return service.stop(accountId, sessionId); }
    @PostMapping("/sessions/close-batch")
    public JsonNode closeBatch(@RequestHeader("X-Paper-Account") String accountId, @RequestBody JsonNode input) {
        return service.closeBatch(accountId, input);
    }

    @PostMapping("/sessions/{sessionId}/stop-and-close")
    public JsonNode stopAndClose(@RequestHeader("X-Paper-Account") String accountId, @PathVariable String sessionId,
                                 @RequestBody JsonNode input) {
        return service.stopAndClose(accountId, sessionId, input);
    }
    @PostMapping("/reconciliation/{instId}/confirm-flat")
    public QuantLiveModels.ReconciliationData confirmFlat(@RequestHeader("X-Paper-Account") String accountId, @PathVariable String instId) {
        return service.confirmFlat(accountId, instId);
    }
    @ExceptionHandler(MissingRequestHeaderException.class)
    ProblemDetail accountHeader() { return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "缺少 X-Paper-Account 模拟账户 UUID。"); }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformed() { return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "实时策略请求 JSON 格式无效。"); }
}
