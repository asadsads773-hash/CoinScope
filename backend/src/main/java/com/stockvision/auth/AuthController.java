package com.stockvision.auth;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthStore store;
    private final AuthenticationManager manager;
    private final SecurityContextRepository contexts;
    private final CsrfTokenRepository csrf;
    private final TradingAuthorization trading;
    private final ConcurrentHashMap<String, Attempt> attempts = new ConcurrentHashMap<>();
    private record Attempt(int count, long expires) {}

    public AuthController(AuthStore store, AuthenticationManager manager, SecurityContextRepository contexts,
            CsrfTokenRepository csrf, TradingAuthorization trading) {
        this.store = store; this.manager = manager; this.contexts = contexts; this.csrf = csrf; this.trading = trading;
    }

    @GetMapping("/session")
    public SessionState session(Authentication authentication, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        var token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        return new SessionState(principal(authentication), token.getToken(), store.configured());
    }

    @PostMapping("/login")
    public SessionState login(@RequestBody JsonNode input, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (input == null || !input.isObject() || input.size() != 2 || !input.path("username").isTextual()
                || !input.path("password").isTextual() || input.path("username").asText().length() > 64
                || input.path("password").asText().length() > 256) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供文本格式的账号和密码。");
        }
        String key = request.getRemoteAddr();
        long now = Instant.now().getEpochSecond();
        synchronized (attempts) {
            attempts.entrySet().removeIf(entry -> entry.getValue().expires() <= now);
            Attempt attempt = attempts.get(key);
            if (attempt != null && attempt.count() >= 5) {
                response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(attempt.expires() - now));
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "登录失败次数过多，请稍后重试。");
            }
            if (attempts.size() >= 4096 && attempt == null)
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "登录请求较多，请稍后重试。");
            // Reserve before the expensive password check so simultaneous attempts share the same bound.
            attempts.put(key, new Attempt(attempt == null ? 1 : attempt.count() + 1, attempt == null ? now + 900 : attempt.expires()));
        }
        Authentication authentication;
        try {
            authentication = manager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(
                    input.path("username").asText(), input.path("password").asText()));
        } catch (BadCredentialsException exception) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "账号或密码错误。");
        }
        attempts.remove(key);
        request.getSession(); request.changeSessionId();
        var context = SecurityContextHolder.createEmptyContext(); context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context); contexts.saveContext(context, request, response);
        CsrfToken token = csrf.generateToken(request); csrf.saveToken(token, request, response);
        return new SessionState(principal(authentication), token.getToken(), true);
    }

    @PostMapping("/logout") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(Authentication authentication, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        new SecurityContextLogoutHandler().logout(request, response, authentication);
    }

    private UserState principal(Authentication authentication) {
        return authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal
                ? new UserState(principal.username(), principal.accountId(), trading.canTrade(authentication)) : null;
    }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformedLogin() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "登录请求 JSON 格式无效。");
    }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SessionState(UserState user, String csrfToken, boolean configured) {}
    public record UserState(String username, String accountId, boolean canTrade) {}
}
