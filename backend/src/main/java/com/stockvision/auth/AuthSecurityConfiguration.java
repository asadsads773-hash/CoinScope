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
import org.springframework.security.core.authority.SimpleGrantedAuthority;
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
    @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(12); }
    @Bean CsrfTokenRepository csrfTokenRepository() { return new HttpSessionCsrfTokenRepository(); }
    @Bean SecurityContextRepository securityContextRepository() { return new HttpSessionSecurityContextRepository(); }

    @Bean AuthenticationManager authenticationManager(AuthStore store, TradingAuthorization trading) {
        return input -> {
            var principal = store.authenticate(input.getName(), (String) input.getCredentials())
                    .orElseThrow(() -> new BadCredentialsException("账号或密码错误。"));
            var authorities = trading.canTrade(principal)
                    ? List.of(new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("ROLE_TRADE"))
                    : List.of(new SimpleGrantedAuthority("ROLE_USER"));
            return UsernamePasswordAuthenticationToken.authenticated(principal, null, authorities);
        };
    }

    @Bean SecurityFilterChain securityFilterChain(HttpSecurity http, CsrfTokenRepository csrf,
            SecurityContextRepository contexts, ObjectMapper mapper, TradingAuthorization trading) throws Exception {
        return http
                .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives("default-src 'none'; frame-ancestors 'none'")))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/session", "/api/auth/login", "/actuator/health", "/error").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/quant/live/instruments/*").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/jin10/news", "/api/jin10/news/stream").authenticated()
                        // Evaluate current configuration even for JDBC sessions created before trading roles existed.
                        .requestMatchers("/api/quant/live/**").access((authentication, context) ->
                                new AuthorizationDecision(trading.canTrade(authentication.get())))
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().denyAll())
                .csrf(config -> config.csrfTokenRepository(csrf).csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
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
                            mapper.writeValue(response.getOutputStream(), ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, "请求校验失败，请刷新页面后重试。"));
                        }))
                .addFilterAfter(new AccountIdentityFilter(), AuthorizationFilter.class)
                .build();
    }
}
