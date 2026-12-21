package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.*;

@RestController
public class QuantSafetyController {
    private final QuantSafetyService demoSafety;
    private final QuantSafetyService realSafety;
    private final QuantEmergencyService demoEmergency;
    private final QuantEmergencyService realEmergency;
    private final QuantLiveService demoLive;
    private final QuantLiveService realLive;

    public QuantSafetyController(
            @Qualifier("quantDemoSafetyService") QuantSafetyService demoSafety,
            @Qualifier("quantRealSafetyService") QuantSafetyService realSafety,
            @Qualifier("quantDemoEmergencyService") QuantEmergencyService demoEmergency,
            @Qualifier("quantRealEmergencyService") QuantEmergencyService realEmergency,
            QuantLiveService demoLive,
            @Qualifier("quantRealLiveService") QuantLiveService realLive) {
        this.demoSafety = demoSafety;
        this.realSafety = realSafety;
        this.demoEmergency = demoEmergency;
        this.realEmergency = realEmergency;
        this.demoLive = demoLive;
        this.realLive = realLive;
    }

    @GetMapping("/api/quant/live/risk")
    public ResponseEntity<ObjectNode> demoRisk(@RequestHeader("X-Paper-Account") String account) {
        return noStore(demoSafety.risk(account));
    }

    @GetMapping("/api/quant/real/risk")
    public ResponseEntity<ObjectNode> realRisk(@RequestHeader("X-Paper-Account") String account) {
        return noStore(realSafety.risk(account));
    }

    @GetMapping("/api/quant/live/alerts")
    public ResponseEntity<ObjectNode> demoAlerts(@RequestHeader("X-Paper-Account") String account,
            @RequestParam(required = false) String status, @RequestParam(required = false) String severity,
            @RequestParam(defaultValue = "50") int limit) {
        return noStore(demoSafety.alerts(account, status, severity, limit));
    }

    @GetMapping("/api/quant/real/alerts")
    public ResponseEntity<ObjectNode> realAlerts(@RequestHeader("X-Paper-Account") String account,
            @RequestParam(required = false) String status, @RequestParam(required = false) String severity,
            @RequestParam(defaultValue = "50") int limit) {
        return noStore(realSafety.alerts(account, status, severity, limit));
    }

    @PostMapping("/api/quant/live/alerts/{id}/acknowledge")
    public ResponseEntity<ObjectNode> acknowledgeDemoAlert(@RequestHeader("X-Paper-Account") String account,
            @PathVariable long id, Authentication authentication) {
        return noStore(demoSafety.acknowledge(account, id, actor(authentication)));
    }

    @PostMapping("/api/quant/real/alerts/{id}/acknowledge")
    public ResponseEntity<ObjectNode> acknowledgeRealAlert(@RequestHeader("X-Paper-Account") String account,
            @PathVariable long id, Authentication authentication) {
        return noStore(realSafety.acknowledge(account, id, actor(authentication)));
    }

    @GetMapping("/api/quant/live/protection")
    public ResponseEntity<ObjectNode> demoProtection(@RequestHeader("X-Paper-Account") String account) {
        return noStore(demoEmergency.status(account));
    }

    @GetMapping("/api/quant/real/protection")
    public ResponseEntity<ObjectNode> realProtection(@RequestHeader("X-Paper-Account") String account) {
        return noStore(realEmergency.status(account));
    }

    @PostMapping("/api/quant/live/protection/preview")
    public ResponseEntity<ObjectNode> previewDemoProtection(@RequestHeader("X-Paper-Account") String account,
            @RequestBody JsonNode input) {
        return noStore(demoEmergency.preview(account, input));
    }

    @PostMapping("/api/quant/real/protection/preview")
    public ResponseEntity<ObjectNode> previewRealProtection(@RequestHeader("X-Paper-Account") String account,
            @RequestBody JsonNode input) {
        return noStore(realEmergency.preview(account, input));
    }

    @PostMapping("/api/quant/live/protection/confirm")
    public ResponseEntity<ObjectNode> confirmDemoProtection(@RequestHeader("X-Paper-Account") String account,
            @RequestBody JsonNode input, Authentication authentication) {
        return noStore(demoEmergency.confirm(account, input, actor(authentication)));
    }

    @PostMapping("/api/quant/real/protection/confirm")
    public ResponseEntity<ObjectNode> confirmRealProtection(@RequestHeader("X-Paper-Account") String account,
            @RequestBody JsonNode input, Authentication authentication) {
        return noStore(realEmergency.confirm(account, input, actor(authentication)));
    }

    @PostMapping("/api/quant/live/protection/resume")
    public ResponseEntity<ObjectNode> resumeDemoProtection(@RequestHeader("X-Paper-Account") String account,
            @RequestBody JsonNode input, Authentication authentication) {
        return noStore(demoEmergency.resume(account, input, actor(authentication)));
    }

    @PostMapping("/api/quant/real/protection/resume")
    public ResponseEntity<ObjectNode> resumeRealProtection(@RequestHeader("X-Paper-Account") String account,
            @RequestBody JsonNode input, Authentication authentication) {
        return noStore(realEmergency.resume(account, input, actor(authentication)));
    }

    @GetMapping("/api/quant/live/orders")
    public ResponseEntity<ObjectNode> demoOrders(@RequestHeader("X-Paper-Account") String account,
            @RequestParam(required = false) String instId, @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "100") int limit) {
        return noStore(demoSafety.orders(account, instId, status, limit));
    }

    @GetMapping("/api/quant/real/orders")
    public ResponseEntity<ObjectNode> realOrders(@RequestHeader("X-Paper-Account") String account,
            @RequestParam(required = false) String instId, @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "100") int limit) {
        return noStore(realSafety.orders(account, instId, status, limit));
    }

    @GetMapping("/api/quant/live/sessions/{sessionId}/evidence")
    public ResponseEntity<ObjectNode> demoEvidence(@RequestHeader("X-Paper-Account") String account,
            @PathVariable String sessionId) {
        return noStore(demoSafety.evidence(account, sessionId));
    }

    @GetMapping("/api/quant/real/sessions/{sessionId}/evidence")
    public ResponseEntity<ObjectNode> realEvidence(@RequestHeader("X-Paper-Account") String account,
            @PathVariable String sessionId) {
        return noStore(realSafety.evidence(account, sessionId));
    }

    @PostMapping("/api/quant/live/sessions/close-batch/preview")
    public ResponseEntity<ObjectNode> previewDemoClose(@RequestHeader("X-Paper-Account") String account,
            @RequestBody JsonNode input) {
        return noStore(demoLive.previewCloseBatch(account, input));
    }

    @PostMapping("/api/quant/real/sessions/close-batch/preview")
    public ResponseEntity<ObjectNode> previewRealClose(@RequestHeader("X-Paper-Account") String account,
            @RequestBody JsonNode input) {
        return noStore(realLive.previewCloseBatch(account, input));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ProblemDetail missingAccount() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "缺少 X-Paper-Account 模拟账户 UUID。");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformed() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "实时安全请求 JSON 格式无效。");
    }

    private static ResponseEntity<ObjectNode> noStore(ObjectNode body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static String actor(Authentication authentication) {
        return authentication == null || authentication.getName() == null ? "unknown" : authentication.getName();
    }
}
