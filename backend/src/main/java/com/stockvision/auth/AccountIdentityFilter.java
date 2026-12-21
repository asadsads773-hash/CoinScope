package com.stockvision.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Existing account-scoped services keep their UUID API; the browser never chooses that UUID. */
final class AccountIdentityFilter extends OncePerRequestFilter {
    private final AuthStore store;

    AccountIdentityFilter(AuthStore store) {
        this.store = store;
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            String expectedAccount = request.getHeader("X-Session-Account");
            if (expectedAccount != null && !principal.accountId().equals(expectedAccount)) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType("application/problem+json;charset=UTF-8");
                response.getWriter().write("{\"status\":401,\"detail\":\"登录账号已变化，请刷新页面后重新登录。\"}");
                return;
            }
            String path = request.getRequestURI().substring(request.getContextPath().length());
            boolean sharedDemo = TradingAuthorization.isGuest(principal)
                    && (path.equals(TradingAuthorization.LIVE_STATE_PATH) || path.equals(TradingAuthorization.LIVE_WATCHLIST_PATH)
                        || "GET".equals(request.getMethod()) && (path.equals("/api/quant/live/risk")
                            || path.equals("/api/quant/live/alerts") || path.equals("/api/quant/live/protection")
                            || path.equals("/api/quant/live/orders")
                            || path.equals("/api/quant/live/income-attribution")
                            || path.startsWith("/api/quant/live/sessions/") && path.endsWith("/evidence"))
                        || "POST".equals(request.getMethod()) && path.startsWith("/api/quant/live/"));
            String owner = sharedDemo ? store.operatorAccountId().orElse(null) : principal.accountId();
            if (owner == null) {
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                response.setContentType("application/problem+json;charset=UTF-8");
                response.getWriter().write("{\"status\":503,\"detail\":\"交易主账号暂未配置。\"}");
                return;
            }
            chain.doFilter(new HttpServletRequestWrapper(request) {
                @Override public String getHeader(String name) {
                    return "X-Paper-Account".equalsIgnoreCase(name) ? owner : super.getHeader(name);
                }
                @Override public Enumeration<String> getHeaders(String name) {
                    return "X-Paper-Account".equalsIgnoreCase(name)
                            ? Collections.enumeration(Collections.singleton(owner)) : super.getHeaders(name);
                }
                @Override public Enumeration<String> getHeaderNames() {
                    var names = new LinkedHashSet<>(Collections.list(super.getHeaderNames()));
                    names.removeIf(name -> "X-Paper-Account".equalsIgnoreCase(name));
                    names.add("X-Paper-Account");
                    return Collections.enumeration(names);
                }
            }, response);
        } else chain.doFilter(request, response);
    }
}
