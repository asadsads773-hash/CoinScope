package com.stockvision.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.common.ApiExceptionHandler;
import com.stockvision.paper.PaperTradingController;
import com.stockvision.paper.PaperTradingService;
import com.stockvision.quant.QuantLiveController;
import com.stockvision.quant.QuantLiveService;
import com.stockvision.quant.QuantTradingController;
import com.stockvision.quant.QuantTradingService;
import com.stockvision.quant.QuantRobustnessController;
import com.stockvision.quant.QuantRobustnessService;
import com.stockvision.quant.QuantResearchController;
import com.stockvision.quant.QuantResearchService;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.util.SerializationUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@SpringBootTest(classes = AuthIntegrationTest.TestApplication.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:auth-integration;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.datasource.hikari.connection-init-sql=SELECT 1",
        "coinscope.auth.datasource.url=jdbc:h2:mem:auth-shared;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "coinscope.auth.datasource.username=sa", "coinscope.auth.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=none",
        "coinscope.auth.bootstrap-username=admin", "coinscope.auth.bootstrap-password=test-password-12345"
})
@AutoConfigureMockMvc
class AuthIntegrationTest {
    @SpringBootConfiguration @EnableAutoConfiguration
    @Import({AuthDataConfiguration.class, AuthSecurityConfiguration.class, AuthStore.class, AuthController.class,
            TradingAuthorization.class, ApiExceptionHandler.class, AccountEndpoint.class, PaperTradingController.class,
            QuantLiveController.class, QuantTradingController.class, QuantRobustnessController.class, QuantResearchController.class})
    static class TestApplication {
        @Bean PaperTradingService paper() { return mock(PaperTradingService.class); }
        @Bean QuantLiveService live() { return mock(QuantLiveService.class); }
        @Bean QuantTradingService backtests() { return mock(QuantTradingService.class); }
        @Bean QuantRobustnessService robustness() { return mock(QuantRobustnessService.class); }
        @Bean QuantResearchService research() { return mock(QuantResearchService.class); }
    }

    @RestController static class AccountEndpoint {
        @GetMapping("/api/test/account")
        public Map<String, String> read(@RequestHeader("X-Paper-Account") String account) { return Map.of("accountId", account); }
        @PostMapping("/api/test/account")
        public Map<String, String> write(@RequestHeader("X-Paper-Account") String account) { return Map.of("accountId", account); }
    }
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired @Qualifier("authJdbcTemplate") JdbcTemplate jdbc;
    @Autowired @Qualifier("jdbcTemplate") JdbcTemplate businessJdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired @Qualifier("authTransactionManager") PlatformTransactionManager authTransactions;
    @Autowired AuthStore store;
    @Autowired PaperTradingService paper;
    @Autowired QuantLiveService live;
    @Autowired QuantTradingService backtests;
    @Autowired QuantRobustnessService robustness;
    @Autowired QuantResearchService research;
    @BeforeEach void clearTradingMocks() { reset(paper, live, backtests, robustness, research); }
    private record Session(Cookie cookie, String csrf, JsonNode state) {}
    private record Route(String method, String path) {}
    private static final String RESOURCE = "00000000-0000-0000-0000-000000000001";
    private static final List<Route> ROUTES = List.of(
            new Route("GET", "/api/paper-trading/state"), new Route("POST", "/api/paper-trading/orders"),
            new Route("POST", "/api/paper-trading/orders/" + RESOURCE + "/cancel"),
            new Route("GET", "/api/quant/live/state"), new Route("POST", "/api/quant/live/sessions"),
            new Route("POST", "/api/quant/live/sessions/" + RESOURCE + "/stop"),
            new Route("GET", "/api/quant/live/instruments/BTC-USDT-SWAP"),
            new Route("GET", "/api/quant/templates"), new Route("POST", "/api/quant/backtests"),
            new Route("POST", "/api/quant/robustness"), new Route("GET", "/api/quant/research"));
    private static MockHttpServletRequestBuilder call(Route route) {
        var builder = request(HttpMethod.valueOf(route.method()), route.path());
        return route.method().equals("POST") ? builder.contentType("application/json").content("{}") : builder;
    }

    private Session session() throws Exception {
        var result = mvc.perform(get("/api/auth/session")).andExpect(status().isOk())
                .andExpect(jsonPath("$.user").isEmpty()).andExpect(jsonPath("$.configured").value(true)).andReturn();
        var json = mapper.readTree(result.getResponse().getContentAsString());
        var cookie = result.getResponse().getCookie("COINSCOPE_SESSION");
        assertNotNull(cookie);
        return new Session(cookie, json.path("csrfToken").asText(), json);
    }
    private Session login(Session anonymous) throws Exception {
        return login(anonymous, "admin");
    }
    private Session login(Session anonymous, String username) throws Exception {
        var result = mvc.perform(post("/api/auth/login").cookie(anonymous.cookie()).header("X-CSRF-TOKEN", anonymous.csrf())
                .contentType("application/json").content(mapper.writeValueAsString(Map.of("username", username, "password", "test-password-12345"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.username").value(username)).andReturn();
        var json = mapper.readTree(result.getResponse().getContentAsString());
        var cookie = result.getResponse().getCookie("COINSCOPE_SESSION");
        assertNotNull(cookie);
        return new Session(cookie, json.path("csrfToken").asText(), json);
    }
    @Test void sessionCookieIsHttpOnlyLaxAndEndsWithBrowserSession() throws Exception {
        var session = session();
        assertTrue(session.cookie().isHttpOnly()); assertEquals("Lax", session.cookie().getAttribute("SameSite"));
        assertEquals("/", session.cookie().getPath()); assertEquals(-1, session.cookie().getMaxAge());
        assertFalse(session.cookie().getSecure()); assertFalse(session.csrf().isBlank());
    }
    @Test void authTablesUseSharedAuthDatabaseAndLeaveBusinessDatabaseSeparate() {
        assertEquals(0, businessJdbc.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME IN ('SPRING_SESSION','COINSCOPE_AUTH_USER')", Integer.class));
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM coinscope_auth_user", Integer.class) > 0);
    }
    @Test void authenticationPersistsInJdbcAndSessionIdChanges() throws Exception {
        var anonymous = session(); var authenticated = login(anonymous);
        assertNotEquals(anonymous.cookie().getValue(), authenticated.cookie().getValue());
        assertNotEquals(anonymous.csrf(), authenticated.csrf());
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME='admin'", Integer.class) > 0);
        mvc.perform(get("/api/auth/session").cookie(authenticated.cookie())).andExpect(status().isOk())
                .andExpect(jsonPath("$.user.username").value("admin")).andExpect(jsonPath("$.csrfToken").value(authenticated.csrf()));
        mvc.perform(get("/api/test/account").cookie(anonymous.cookie())).andExpect(status().isUnauthorized());
    }
    @Test void forgedAccountHeaderIsIgnoredForReadsAndWrites() throws Exception {
        var authenticated = login(session()); String owner = authenticated.state().path("user").path("accountId").asText();
        assertDoesNotThrow(() -> UUID.fromString(owner));
        mvc.perform(get("/api/test/account").cookie(authenticated.cookie()).header("X-Paper-Account", UUID.randomUUID()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountId").value(owner));
        mvc.perform(post("/api/test/account").cookie(authenticated.cookie()).header("X-CSRF-TOKEN", authenticated.csrf())
                .header("X-Paper-Account", UUID.randomUUID())).andExpect(status().isOk()).andExpect(jsonPath("$.accountId").value(owner));
    }
    @Test void protectedApisAndCsrfEnforceAuthenticationBoundary() throws Exception {
        mvc.perform(get("/api/test/account")).andExpect(status().isUnauthorized()); var anonymous = session();
        mvc.perform(post("/api/auth/login").cookie(anonymous.cookie()).contentType("application/json")
                .content("{\"username\":\"admin\",\"password\":\"test-password-12345\"}")).andExpect(status().isForbidden());
        var authenticated = login(anonymous);
        mvc.perform(post("/api/test/account").cookie(authenticated.cookie())).andExpect(status().isForbidden());
        mvc.perform(post("/api/auth/logout").cookie(authenticated.cookie())).andExpect(status().isForbidden());
        mvc.perform(post("/api/test/account").cookie(authenticated.cookie()).header("X-CSRF-TOKEN", anonymous.csrf()))
                .andExpect(status().isForbidden());
    }
    @Test void longUsernameHasAFieldSpecificProblem() throws Exception {
        var anonymous = session();
        mvc.perform(post("/api/auth/login").cookie(anonymous.cookie()).header("X-CSRF-TOKEN", anonymous.csrf())
                        .contentType("application/json").content("{\"username\":\"" + "a".repeat(200) + "\",\"password\":\"fixture\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.detail").value("账号长度不得超过 64 个字符。"));
    }
    @Test void authenticatedUnknownApiReturnsProblemJson() throws Exception {
        var authenticated = login(session());
        mvc.perform(get("/api/markets").cookie(authenticated.cookie()))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.detail").value("请求的接口或资源不存在。"));
    }
    @Test void wrongPasswordIsRejectedAndFailuresAreBounded() throws Exception {
        var anonymous = session();
        for (int i = 0; i < 5; i++) {
            var failure = mvc.perform(post("/api/auth/login").cookie(anonymous.cookie()).header("X-CSRF-TOKEN", anonymous.csrf())
                    .with(request -> { request.setRemoteAddr("198.51.100.3"); return request; }).contentType("application/json")
                    .content("{\"username\":\"admin\",\"password\":\"wrong-password\"}")).andExpect(status().isUnauthorized());
            if (i == 4) failure.andExpect(header().exists("Retry-After"));
            else failure.andExpect(header().doesNotExist("Retry-After"));
        }
        mvc.perform(post("/api/auth/login").cookie(anonymous.cookie()).header("X-CSRF-TOKEN", anonymous.csrf())
                .with(request -> { request.setRemoteAddr("198.51.100.3"); return request; }).contentType("application/json")
                .content("{\"username\":\"admin\",\"password\":\"test-password-12345\"}"))
                .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
        var locked = mvc.perform(get("/api/auth/session").cookie(anonymous.cookie())
                .with(request -> { request.setRemoteAddr("198.51.100.3"); return request; }))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
        var lockState = mapper.readTree(locked.getResponse().getContentAsString());
        long wait = lockState.path("loginRetryAfterSeconds").asLong();
        assertTrue(wait > 0 && wait <= 900);
        assertTrue(Instant.parse(lockState.path("loginUnlockAt").asText()).isAfter(Instant.now()));
        mvc.perform(get("/api/auth/session").cookie(anonymous.cookie())
                .with(request -> { request.setRemoteAddr("198.51.100.4"); return request; }))
                .andExpect(status().isOk()).andExpect(jsonPath("$.loginRetryAfterSeconds").value(0))
                .andExpect(jsonPath("$.loginUnlockAt").isEmpty());
        mvc.perform(get("/api/test/account").cookie(anonymous.cookie())).andExpect(status().isUnauthorized());
    }
    @Test void logoutDeletesSessionAndCookie() throws Exception {
        var authenticated = login(session());
        var result = mvc.perform(post("/api/auth/logout").cookie(authenticated.cookie())
                .header("X-CSRF-TOKEN", authenticated.csrf())).andExpect(status().isNoContent()).andReturn();
        var cleared = result.getResponse().getCookie("COINSCOPE_SESSION"); assertNotNull(cleared); assertEquals(0, cleared.getMaxAge());
        mvc.perform(get("/api/test/account").cookie(authenticated.cookie())).andExpect(status().isUnauthorized());
    }
    @Test void bootstrapKeepsIdentityAndPasswordRotationRevokesExistingSessions() {
        var bootstrap = new AuthStore(jdbc, encoder, authTransactions, "rotate-admin", "first-password-12345"); bootstrap.initialize();
        String account = bootstrap.authenticate("rotate-admin", "first-password-12345").orElseThrow().accountId(); bootstrap.initialize();
        assertEquals(account, bootstrap.authenticate("rotate-admin", "first-password-12345").orElseThrow().accountId());
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO SPRING_SESSION(PRIMARY_ID,SESSION_ID,CREATION_TIME,LAST_ACCESS_TIME,MAX_INACTIVE_INTERVAL,EXPIRY_TIME,PRINCIPAL_NAME) VALUES (?,?,0,0,1800,9999999999999,?)", id, id, "rotate-admin");
        var rotated = new AuthStore(jdbc, encoder, authTransactions, "rotate-admin", "second-password-12345"); rotated.initialize();
        assertEquals(account, rotated.authenticate("rotate-admin", "second-password-12345").orElseThrow().accountId());
        assertTrue(rotated.authenticate("rotate-admin", "first-password-12345").isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME='rotate-admin'", Integer.class));
        assertNotEquals("second-password-12345", jdbc.queryForObject("SELECT password_hash FROM coinscope_auth_user WHERE username='rotate-admin'", String.class));
    }
    @Test void emptyBootstrapPasswordDoesNotCreateDefaultCredentials() {
        new AuthStore(jdbc, encoder, authTransactions, "unconfigured-admin", "").initialize(); assertTrue(store.authenticate("unconfigured-admin", "").isEmpty());
    }
    @Test void staleWindowCannotReadDataForAnotherCookieIdentity() throws Exception {
        var authenticated = login(session());
        mvc.perform(get("/api/test/account").cookie(authenticated.cookie()).header("X-Session-Account", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/test/account").cookie(authenticated.cookie())
                .header("X-Session-Account", authenticated.state().path("user").path("accountId").asText()))
                .andExpect(status().isOk());
    }
    @Test void malformedLoginJsonDoesNotProduceServerErrors() throws Exception {
        var anonymous = session();
        for (String body : new String[] {"null", "[]", "{}", "{\"username\":123,\"password\":\"password\"}", "{ broken"})
            mvc.perform(post("/api/auth/login").cookie(anonymous.cookie()).header("X-CSRF-TOKEN", anonymous.csrf())
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
    }
    @Test void passwordRotationRollsBackWhenSessionRevocationFails() {
        var original = new AuthStore(jdbc, encoder, authTransactions, "rollback-admin", "original-password-12345"); original.initialize();
        var failingJdbc = spy(jdbc);
        doThrow(new DataAccessResourceFailureException("simulated revocation failure"))
                .when(failingJdbc).update("DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME=?", "rollback-admin");
        var replacement = new AuthStore(failingJdbc, encoder, authTransactions, "rollback-admin", "replacement-password-12345");
        assertThrows(DataAccessResourceFailureException.class, replacement::initialize);
        assertTrue(original.authenticate("rollback-admin", "original-password-12345").isPresent());
        assertTrue(original.authenticate("rollback-admin", "replacement-password-12345").isEmpty());
    }

    @Test void everyTradingAndResearchRouteRejectsAnonymousEvenWithForgedOwnerAndValidCsrf() throws Exception {
        var anonymous = session();
        for (var route : ROUTES) mvc.perform(call(route).cookie(anonymous.cookie())
                .header("X-CSRF-TOKEN", anonymous.csrf()).header("X-Paper-Account", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(paper, live, backtests, robustness, research);
    }

    @Test void everyTradingWriteRejectsMissingAndPreLoginCsrfBeforeCallingServices() throws Exception {
        var anonymous = session(); var authenticated = login(anonymous);
        for (var route : ROUTES) if (route.method().equals("POST")) {
            mvc.perform(call(route).cookie(authenticated.cookie())).andExpect(status().isForbidden());
            mvc.perform(call(route).cookie(authenticated.cookie()).header("X-CSRF-TOKEN", anonymous.csrf()))
                    .andExpect(status().isForbidden());
        }
        verifyNoInteractions(paper, live, backtests, robustness, research);
    }

    @Test void existingNonOperatorCanUseOwnPaperAccountAndResearchButNotSharedExchangeCredentials() throws Exception {
        new AuthStore(jdbc, encoder, authTransactions, "research-viewer", "test-password-12345").initialize();
        var viewer = login(session(), "research-viewer");
        assertFalse(viewer.state().path("user").path("canTrade").asBoolean());
        mvc.perform(get("/api/auth/session").cookie(viewer.cookie())).andExpect(status().isOk())
                .andExpect(jsonPath("$.user.canTrade").value(false));
        for (var route : ROUTES) {
            boolean privateExchange = route.path().startsWith("/api/quant/live/") && !route.path().contains("/instruments/");
            mvc.perform(call(route).cookie(viewer.cookie()).header("X-CSRF-TOKEN", viewer.csrf())
                    .header("X-Paper-Account", "00000000-0000-0000-0000-000000000000"))
                    .andExpect(privateExchange ? status().isForbidden() : status().isOk());
        }
        String owner = viewer.state().path("user").path("accountId").asText();
        verify(paper).state(owner); verify(paper).place(eq(owner), any()); verify(paper).cancel(owner, RESOURCE);
        verify(live).instrument("BTC-USDT-SWAP");
        verifyNoMoreInteractions(live);
    }

    @Test void operatorRoutesUseSessionIdentityForEveryReadStartStopAndPaperMutation() throws Exception {
        var operator = login(session());
        assertTrue(operator.state().path("user").path("canTrade").asBoolean());
        for (var route : ROUTES) mvc.perform(call(route).cookie(operator.cookie())
                .header("X-CSRF-TOKEN", operator.csrf()).header("X-Paper-Account", UUID.randomUUID()))
                .andExpect(status().isOk());
        String owner = operator.state().path("user").path("accountId").asText();
        verify(paper).state(owner); verify(paper).place(eq(owner), any()); verify(paper).cancel(owner, RESOURCE);
        verify(live).state(owner); verify(live).start(eq(owner), any()); verify(live).stop(owner, RESOURCE);
    }

    @Test void staleWindowIdentityCannotReachAnyTradingRouteOrMutation() throws Exception {
        var operator = login(session());
        for (var route : ROUTES) mvc.perform(call(route).cookie(operator.cookie())
                .header("X-CSRF-TOKEN", operator.csrf()).header("X-Session-Account", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(paper, live, backtests, robustness, research);
    }

    @Test void oldUserOnlyRoleSessionsAreAuthorizedByCurrentOperatorIdentityAndNotStaleRoleNames() throws Exception {
        for (String username : List.of("admin", "previous-admin")) {
            if (!username.equals("admin")) new AuthStore(jdbc, encoder, authTransactions, username, "test-password-12345").initialize();
            var legacy = login(session(), username);
            var identity = new AuthPrincipal(username, legacy.state().path("user").path("accountId").asText());
            var authentication = UsernamePasswordAuthenticationToken.authenticated(identity, null,
                    List.of(new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("ROLE_TRADE")));
            if (username.equals("admin")) authentication = UsernamePasswordAuthenticationToken.authenticated(identity, null,
                    List.of(new SimpleGrantedAuthority("ROLE_USER")));
            String sessionId = new String(Base64.getDecoder().decode(legacy.cookie().getValue()), StandardCharsets.UTF_8);
            assertEquals(1, jdbc.update("UPDATE SPRING_SESSION_ATTRIBUTES SET ATTRIBUTE_BYTES=? WHERE ATTRIBUTE_NAME=? AND SESSION_PRIMARY_ID=(SELECT PRIMARY_ID FROM SPRING_SESSION WHERE SESSION_ID=?)",
                    SerializationUtils.serialize(new SecurityContextImpl(authentication)),
                    HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, sessionId));
            mvc.perform(get("/api/auth/session").cookie(legacy.cookie())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.user.canTrade").value(username.equals("admin")));
            mvc.perform(get("/api/quant/live/state").cookie(legacy.cookie()))
                    .andExpect(username.equals("admin") ? status().isOk() : status().isForbidden());
        }
        verify(live, times(1)).state(anyString());
    }
}
