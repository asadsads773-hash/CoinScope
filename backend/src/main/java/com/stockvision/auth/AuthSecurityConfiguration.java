package com.stockvision.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import java.util.List;

@Configuration(proxyBeanMethods = false)
public class AuthSecurityConfiguration {
    // Guests may read the market and published strategy data. New APIs need an explicit opt-in.
    private static final String[] GUEST_READS = {
        "/api/crypto/tickers", "/api/crypto/instrument-availability",
        "/api/crypto/opportunities", "/api/crypto/decisions",
        "/api/crypto/*/ticker", "/api/crypto/*/history", "/api/crypto/*/history/page",
        "/api/crypto/*/funding-rate", "/api/crypto/*/turnover", "/api/crypto/*/long-short-ratio",
        "/api/crypto/*/basis", "/api/crypto/*/order-book-imbalance", "/api/crypto/*/volume",
        "/api/crypto/*/candle-outlook", "/api/crypto/*/advanced-metrics", "/api/crypto/*/open-interest",
        "/api/crypto/*/order-flow", "/api/crypto/*/options-metrics", "/api/crypto/*/technical-outlook",
        "/api/quant/templates", "/api/quant/research", "/api/quant/breakout-events/btc-4h",
        "/api/quant/research/price-behavior/status", "/api/quant/research/price-behavior/summary",
        "/api/quant/research/price-behavior/observations",
        "/api/quant/research/price-behavior/observations/*",
        "/api/jin10/news", "/api/jin10/news/stream"
    };

    @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(12); }
    @Bean CsrfTokenRepository csrfTokenRepository() { return new HttpSessionCsrfTokenRepository(); }
    @Bean SecurityContextRepository securityContextRepository() { return new HttpSessionSecurityContextRepository(); }

    @Bean AuthenticationManager authenticationManager(AuthStore store, TradingAuthorization trading) {
        return input -> {
            var principal = store.authenticate(input.getName(), (String) input.getCredentials())
                    .orElseThrow(() -> new BadCredentialsException("账号或密码错误。"));
            List<SimpleGrantedAuthority> authorities;
            if (TradingAuthorization.isGuest(principal)) authorities = List.of(new SimpleGrantedAuthority("ROLE_GUEST"));
            else if (trading.canTrade(principal)) authorities = List.of(new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("ROLE_TRADE"));
            else authorities = List.of(new SimpleGrantedAuthority("ROLE_USER"));
            return UsernamePasswordAuthenticationToken.authenticated(principal, null, authorities);
        };
    }

    @Bean SecurityFilterChain securityFilterChain(HttpSecurity http, CsrfTokenRepository csrf,
            SecurityContextRepository contexts, ObjectMapper mapper, TradingAuthorization trading, AuthStore store) throws Exception {
        return http
                .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives("default-src 'none'; frame-ancestors 'none'")))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/auth/session").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                        .requestMatchers("/error").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/logout").authenticated()
                        .requestMatchers("/api/system/llm/internal/**").permitAll()
                        .requestMatchers(HttpMethod.GET, GUEST_READS).authenticated()
                        .requestMatchers("/api/quant/btc-monthly-review/settings", "/api/quant/btc-monthly-review/run",
                                "/api/system/llm", "/api/system/llm/**", "/api/system/okx", "/api/system/okx/**")
                                .access((authentication, context) -> new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers("/api/quant/autonomous-research/**")
                                .access((authentication, context) -> new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers("/api/quant/research/jobs", "/api/quant/research/jobs/**",
                                "/api/quant/research/status")
                                .access((authentication, context) -> new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers("/api/quant/research/backtests", "/api/quant/research/backtests/**")
                                .access((authentication, context) -> new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers("/api/quant/research/factor-scan/jobs",
                                "/api/quant/research/factor-scan/jobs/**", "/api/quant/research/factor-scan/schedule")
                                .access((authentication, context) -> new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers("/api/quant/research/competitions", "/api/quant/research/competitions/**")
                                .access((authentication, context) -> new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers("/api/quant/research/lifecycle",
                                "/api/quant/research/lifecycle/**")
                                .access((authentication, context) -> new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers(HttpMethod.GET, "/api/quant/live/instruments/*").authenticated()
                        .requestMatchers(HttpMethod.GET, TradingAuthorization.LIVE_STATE_PATH, TradingAuthorization.LIVE_WATCHLIST_PATH,
                                "/api/quant/live/overview", "/api/quant/live/income", "/api/quant/live/strategy-income",
                                "/api/quant/live/trade-costs", "/api/quant/live/income-attribution",
                                "/api/quant/live/equity-history",
                                "/api/quant/live/capital-efficiency",
                                "/api/quant/live/forward-observations",
                                "/api/quant/live/forward-observations/*",
                                "/api/quant/live/forward-sealed-results/*",
                                "/api/quant/live/income-calendar", "/api/quant/live/income-calendar/day",
                                "/api/quant/live/income-calendar/range",
                                "/api/quant/live/leverage/*", "/api/quant/live/risk", "/api/quant/live/alerts",
                                "/api/quant/live/protection", "/api/quant/live/orders",
                                "/api/quant/live/sessions/*/evidence")
                                .access((authentication, context) ->
                                new AuthorizationDecision(trading.canTradeDemo(authentication.get())))
                        .requestMatchers(HttpMethod.POST, "/api/quant/live/sessions", "/api/quant/live/sessions/*/stop",
                                "/api/quant/live/sessions/*/stop-and-close", "/api/quant/live/sessions/close-batch",
                                "/api/quant/live/sessions/close-batch/preview",
                                "/api/quant/live/alerts/*/acknowledge", "/api/quant/live/protection/preview",
                                "/api/quant/live/protection/confirm", "/api/quant/live/protection/resume",
                                "/api/quant/live/reconciliation/*/confirm-flat",
                                "/api/quant/live/income-calendar/sync",
                                "/api/quant/live/forward-observations",
                                "/api/quant/live/forward-observations/*/sample").access((authentication, context) ->
                                new AuthorizationDecision(trading.canTradeDemo(authentication.get())))
                        .requestMatchers(HttpMethod.POST, "/api/quant/backtests", "/api/quant/robustness",
                                "/api/quant/candidates/run", "/api/quant/factors/scan").access((authentication, context) ->
                                new AuthorizationDecision(regularAccount(authentication.get()).isGranted()
                                        || trading.canTradeDemo(authentication.get())))
                        .requestMatchers("/api/quant/out-of-sample/**").access((authentication, context) ->
                                new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers(HttpMethod.GET, "/api/quant/real/account", TradingAuthorization.REAL_STATE_PATH,
                                "/api/quant/real/overview", "/api/quant/real/income", "/api/quant/real/strategy-income",
                                "/api/quant/real/trade-costs", "/api/quant/real/income-attribution",
                                "/api/quant/real/equity-history",
                                "/api/quant/real/capital-efficiency",
                                "/api/quant/real/income-calendar", "/api/quant/real/income-calendar/day",
                                "/api/quant/real/income-calendar/range",
                                "/api/quant/real/risk", "/api/quant/real/alerts", "/api/quant/real/protection",
                                "/api/quant/real/orders", "/api/quant/real/sessions/*/evidence")
                                .access((authentication, context) -> new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers(HttpMethod.POST, "/api/quant/real/sessions", "/api/quant/real/sessions/*/stop",
                                "/api/quant/real/sessions/*/stop-and-close", "/api/quant/real/sessions/close-batch",
                                "/api/quant/real/sessions/close-batch/preview",
                                "/api/quant/real/alerts/*/acknowledge", "/api/quant/real/protection/preview",
                                "/api/quant/real/protection/confirm", "/api/quant/real/protection/resume",
                                "/api/quant/real/reconciliation/*/confirm-flat",
                                "/api/quant/real/income-calendar/sync").access((authentication, context) ->
                                new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers("/api/quant/real/**").denyAll()
                        // Evaluate current configuration even for JDBC sessions created before trading roles existed.
                        .requestMatchers("/api/quant/live/**").access((authentication, context) ->
                                new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers("/api/**").access((authentication, context) -> regularAccount(authentication.get()))
                        .anyRequest().denyAll())
                .csrf(config -> config.csrfTokenRepository(csrf)
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                        .ignoringRequestMatchers("/api/system/llm/internal/**"))
                .securityContext(config -> config.securityContextRepository(contexts))
                .requestCache(config -> config.disable())
                .formLogin(config -> config.disable()).httpBasic(config -> config.disable()).logout(config -> config.disable())
                .exceptionHandling(config -> config
                        .authenticationEntryPoint((request, response, error) -> {
                            response.setStatus(401); response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                            mapper.writeValue(response.getOutputStream(), ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, "请先登录。"));
                        })
                        .accessDeniedHandler((request, response, error) -> {
                            response.setStatus(403); response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                            var authentication = SecurityContextHolder.getContext().getAuthentication();
                            String detail = authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal
                                    && TradingAuthorization.isGuest(principal)
                                    ? "访客仅有模拟盘量化操作权限。" : "请求校验失败，请刷新页面后重试。";
                            mapper.writeValue(response.getOutputStream(), ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, detail));
                        }))
                .addFilterAfter(new AccountIdentityFilter(store), AuthorizationFilter.class)
                .build();
    }

    private static AuthorizationDecision regularAccount(Authentication authentication) {
        return new AuthorizationDecision(authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof AuthPrincipal principal && !TradingAuthorization.isGuest(principal));
    }
}
