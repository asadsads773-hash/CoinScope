package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockvision.auth.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/crypto/watchlist")
public class WatchlistController {
    private final WatchlistRegistry registry;

    public WatchlistController(WatchlistRegistry registry) { this.registry = registry; }

    @GetMapping
    public WatchlistRegistry.Snapshot snapshot(HttpServletRequest request, HttpServletResponse response) {
        return registry.snapshot(account(request, response));
    }

    @PostMapping("/migrate")
    public WatchlistRegistry.Snapshot migrate(@RequestBody(required = false) JsonNode input,
            HttpServletRequest request, HttpServletResponse response) {
        return registry.migrate(account(request, response), migration(input));
    }

    @PostMapping("/{instId}")
    public WatchlistRegistry.Snapshot add(@PathVariable String instId, HttpServletRequest request, HttpServletResponse response) {
        return registry.add(account(request, response), instId);
    }

    @DeleteMapping("/{instId}")
    public WatchlistRegistry.Snapshot remove(@PathVariable String instId, HttpServletRequest request, HttpServletResponse response) {
        return registry.remove(account(request, response), instId);
    }

    private static List<String> migration(JsonNode input) {
        if (input == null || !input.isObject() || input.size() != 1 || !input.path("instIds").isArray()
                || input.path("instIds").size() > 32)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自选迁移请求需要 instIds 品种列表，最多 32 项。");
        List<String> result = new ArrayList<>();
        for (JsonNode id : input.path("instIds")) {
            if (!id.isTextual()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自选品种必须是文本。");
            result.add(id.asText());
        }
        return result;
    }

    private static String account(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (request.getUserPrincipal() instanceof Authentication authentication
                && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return principal.accountId();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录。");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformed() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "自选请求 JSON 格式无效。");
    }
}
