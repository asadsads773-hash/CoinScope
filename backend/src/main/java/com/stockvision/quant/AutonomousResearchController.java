package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockvision.auth.AuthPrincipal;
import java.util.Iterator;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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

@RestController
@RequestMapping("/api/quant/autonomous-research")
class AutonomousResearchController {
    private final AutonomousResearchService service;

    AutonomousResearchController(AutonomousResearchService service) {
        this.service = service;
    }

    @GetMapping("/status")
    ResponseEntity<JsonNode> status() {
        return ok(service.status());
    }

    @GetMapping("/runs")
    ResponseEntity<JsonNode> runs(@RequestParam(defaultValue = "20") int limit) {
        return ok(service.listRuns(Math.max(1, Math.min(limit, 100))));
    }

    @GetMapping("/runs/{runId}")
    ResponseEntity<JsonNode> run(@PathVariable String runId) {
        return ok(service.run(runId));
    }

    @PostMapping(value = "/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<JsonNode> enqueue(@RequestBody JsonNode payload, Authentication authentication) {
        if (payload == null || !payload.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体必须是 JSON 对象。");
        }
        Iterator<String> fields = payload.fieldNames();
        while (fields.hasNext()) {
            if (!"requestId".equals(fields.next())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅允许提交 requestId。");
            }
        }
        JsonNode requestId = payload.get("requestId");
        if (requestId == null || !requestId.isTextual()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少 requestId。");
        }
        String actor = authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal
                ? principal.username() : "UNKNOWN";
        String runId = service.enqueue(requestId.textValue(), actor);
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore())
                .body(service.run(runId));
    }

    private static ResponseEntity<JsonNode> ok(JsonNode body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
