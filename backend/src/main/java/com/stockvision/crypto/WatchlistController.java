package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseCookie;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.CookieValue;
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
    static final String COOKIE_NAME = "coinscope.watchlist.account";
    private static final String COOKIE_PATH = "/api/crypto/watchlist";
    private final WatchlistRegistry registry;

    public WatchlistController(WatchlistRegistry registry) { this.registry = registry; }

    @GetMapping
    public WatchlistRegistry.Snapshot snapshot(@CookieValue(name = COOKIE_NAME, required = false) String cookie,
            HttpServletRequest request, HttpServletResponse response) {
        return registry.snapshot(account(cookie, request, response));
    }

    @PostMapping("/migrate")
    public WatchlistRegistry.Snapshot migrate(@CookieValue(name = COOKIE_NAME, required = false) String cookie,
            @RequestBody(required = false) JsonNode input, HttpServletRequest request, HttpServletResponse response) {
        return registry.migrate(account(cookie, request, response), migration(input));
    }

    @PostMapping("/{instId}")
    public WatchlistRegistry.Snapshot add(@CookieValue(name = COOKIE_NAME, required = false) String cookie,
            @PathVariable String instId, HttpServletRequest request, HttpServletResponse response) {
        return registry.add(account(cookie, request, response), instId);
    }

    @DeleteMapping("/{instId}")
    public WatchlistRegistry.Snapshot remove(@CookieValue(name = COOKIE_NAME, required = false) String cookie,
            @PathVariable String instId, HttpServletRequest request, HttpServletResponse response) {
        return registry.remove(account(cookie, request, response), instId);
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

    private static String account(String cookie, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (cookie != null) {
            try {
                String canonical = UUID.fromString(cookie).toString();
                if (canonical.equalsIgnoreCase(cookie)) return canonical;
            } catch (IllegalArgumentException ignored) { /* Replace malformed browser identifiers. */ }
        }
        String owner = UUID.randomUUID().toString();
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(COOKIE_NAME, owner)
                .httpOnly(true).secure(request.isSecure()).sameSite("Lax").path(COOKIE_PATH)
                .maxAge(Duration.ofDays(365)).build().toString());
        return owner;
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformed() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "自选请求 JSON 格式无效。");
    }
}
