package com.stockvision.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.auth.TradingAuthorization;
import java.io.IOException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/quant/research")
public class ResearchJobController {
    private final ResearchJobService jobs;
    private final ResearchJobEventStreamer streams;
    private final ResearchScheduleState schedule;
    private final ResearchProperties properties;
    private final TradingAuthorization authorization;
    private final ObjectMapper mapper;

    public ResearchJobController(ResearchJobService jobs, ResearchJobEventStreamer streams,
            ResearchScheduleState schedule, ResearchProperties properties,
            TradingAuthorization authorization, ObjectMapper mapper) {
        this.jobs = jobs;
        this.streams = streams;
        this.schedule = schedule;
        this.properties = properties;
        this.authorization = authorization;
        this.mapper = mapper;
    }

    @PostMapping("/jobs")
    public ResponseEntity<?> submit(@RequestBody(required = false) JsonNode body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        ResearchPrincipal actor = actor(authentication);
        if (body != null) {
            try {
                if (mapper.writeValueAsBytes(body).length > properties.getMaxRequestBytes()) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "研究任务请求超过大小上限。");
                }
            } catch (IOException exception) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "研究任务请求无法解析。");
            }
        }
        try {
            JsonNode result = jobs.submit(actor, body, idempotencyKey);
            return ResponseEntity.status(result.path("reused").asBoolean(false) ? HttpStatus.OK : HttpStatus.ACCEPTED)
                    .cacheControl(CacheControl.noStore()).body(result);
        } catch (ResearchSubmissionUnknownException exception) {
            ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.GATEWAY_TIMEOUT, exception.getMessage());
            problem.setTitle("Gateway Timeout");
            problem.setProperty("idempotencyKey", exception.idempotencyKey());
            problem.setProperty("recoverable", true);
            return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).cacheControl(CacheControl.noStore()).body(problem);
        }
    }

    @GetMapping("/jobs")
    public ResponseEntity<JsonNode> list(@RequestParam(required = false) String idempotencyKey,
            @RequestParam(required = false) String market,
            @RequestParam(required = false) String instId,
            @RequestParam(required = false) String timeframe,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "20") int limit, Authentication authentication) {
        ResearchPrincipal actor = actor(authentication);
        String chosenMarket = market == null || market.isBlank() ? instId : market;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(jobs.list(actor, idempotencyKey, limit, chosenMarket, timeframe, from, to));
    }

    @GetMapping("/jobs/{jobId}")
    public ResponseEntity<JsonNode> detail(@PathVariable String jobId, Authentication authentication) {
        ResearchPrincipal actor = actor(authentication);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(jobs.detail(actor, jobId));
    }

    @GetMapping(path = "/jobs/{jobId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> events(@PathVariable String jobId,
            @RequestParam(name = "after", required = false) Long after,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId,
            Authentication authentication) {
        ResearchPrincipal actor = actor(authentication);
        long cursor = after == null ? parseCursor(lastEventId) : after;
        SseEmitter emitter = streams.open(actor, jobId, cursor);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Accel-Buffering", "no").body(emitter);
    }

    @PostMapping("/jobs/{jobId}/cancel")
    public ResponseEntity<JsonNode> cancel(@PathVariable String jobId,
            @RequestBody(required = false) JsonNode body, Authentication authentication) {
        ResearchPrincipal actor = actor(authentication);
        String reason = "web-user";
        if (body != null) {
            if (!body.isObject()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "取消请求必须是 JSON 对象。");
            var fields = body.fieldNames();
            while (fields.hasNext()) {
                if (!"reason".equals(fields.next())) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "取消请求包含不支持的字段。");
                }
            }
            if (body.path("reason").isTextual()) reason = body.path("reason").asText();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(jobs.cancel(actor, jobId, reason));
    }

    @GetMapping("/status")
    public ResponseEntity<ObjectNode> status(Authentication authentication) {
        actor(authentication);
        ObjectNode result = jobs.serviceStatus();
        result.set("schedule", schedule.snapshot(mapper, jobs.enabledMarkets(),
                properties.getScheduleMaxCatchUpBuckets()));
        result.set("settings", jobs.settings());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @GetMapping("/market-state/settings")
    public ResponseEntity<JsonNode> marketStateSettings(Authentication authentication) {
        actor(authentication);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(jobs.settings());
    }

    @PostMapping("/market-state/settings/{market}/{action}")
    public ResponseEntity<JsonNode> toggleMarketState(@PathVariable String market, @PathVariable String action,
            Authentication authentication) {
        ResearchPrincipal actor = actor(authentication);
        if (!"enable".equals(action) && !"disable".equals(action)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "action 仅支持 enable 或 disable。");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(jobs.setMarketEnabled(actor, market, "enable".equals(action)));
    }

    private ResearchPrincipal actor(Authentication authentication) {
        AuthPrincipal principal = principal(authentication);
        if (!authorization.canTrade(authentication)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "研究任务仅向操作员开放。");
        }
        return new ResearchPrincipal(principal.username(), principal.accountId());
    }

    private static AuthPrincipal principal(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录。");
        }
        return principal;
    }

    private static long parseCursor(String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) return 0;
        try {
            return Math.max(0, Long.parseLong(lastEventId.trim()));
        } catch (NumberFormatException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Last-Event-ID 必须是事件序号。");
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<JsonNode> malformed() {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).cacheControl(CacheControl.noStore())
                .body(mapper.createObjectNode().put("detail", "研究任务请求 JSON 格式无效。"));
    }
}
