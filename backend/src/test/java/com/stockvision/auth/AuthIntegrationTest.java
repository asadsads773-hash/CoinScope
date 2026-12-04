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
import com.stockvision.quant.BtcMonthlyReviewController;
import com.stockvision.quant.AiConnectionsController;
import com.sun.net.httpserver.HttpServer;
import com.stockvision.quant.QuantLiveController;
import com.stockvision.quant.QuantLiveService;
import com.stockvision.quant.QuantIncomeController;
import com.stockvision.quant.QuantIncomeService;
import com.stockvision.quant.OkxRealAccountService;
import com.stockvision.quant.QuantRealAccountController;
import com.stockvision.quant.QuantRealExecutionController;
import com.stockvision.quant.QuantDemoWatchlistController;
import com.stockvision.crypto.WatchlistRegistry;
import com.stockvision.quant.QuantTradingController;
import com.stockvision.quant.QuantTradingService;
import com.stockvision.quant.QuantRobustnessController;
import com.stockvision.quant.QuantRobustnessService;
import com.stockvision.quant.QuantFactorScanController;
import com.stockvision.quant.QuantFactorScanService;
import com.stockvision.quant.QuantResearchController;
import com.stockvision.quant.QuantResearchService;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import java.net.InetSocketAddress;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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
        "coinscope.auth.bootstrap-username=admin", "coinscope.auth.bootstrap-password=test-password-12345",
        "coinscope.auth.guest-password=test-password-12345"
})
@AutoConfigureMockMvc
class AuthIntegrationTest {
    @SpringBootConfiguration @EnableAutoConfiguration
    @Import({AuthDataConfiguration.class, AuthSecurityConfiguration.class, AuthStore.class, AuthController.class,
            TradingAuthorization.class, ApiExceptionHandler.class, AccountEndpoint.class, PaperTradingController.class,
            QuantLiveController.class, QuantIncomeController.class, QuantTradingController.class,
            QuantRobustnessController.class, QuantResearchController.class, QuantRealAccountController.class,
            QuantRealExecutionController.class, QuantDemoWatchlistController.class, BtcMonthlyReviewController.class,
            AiConnectionsController.class, QuantFactorScanController.class})
    static class TestApplication {
        @Bean PaperTradingService paper() { return mock(PaperTradingService.class); }
        @Bean @Primary QuantLiveService live() { return mock(QuantLiveService.class); }
        @Bean QuantLiveService quantRealLiveService() { return mock(QuantLiveService.class); }
        @Bean QuantIncomeService quantIncomeService() { return mock(QuantIncomeService.class); }
        @Bean QuantIncomeService quantRealIncomeService() { return mock(QuantIncomeService.class); }
        @Bean OkxRealAccountService realAccount() { return mock(OkxRealAccountService.class); }
        @Bean QuantTradingService backtests() { return mock(QuantTradingService.class); }
        @Bean QuantRobustnessService robustness() { return mock(QuantRobustnessService.class); }
        @Bean QuantFactorScanService factorScan() { return mock(QuantFactorScanService.class); }
        @Bean QuantResearchService research() { return mock(QuantResearchService.class); }
        @Bean WatchlistRegistry watchlist() { return mock(WatchlistRegistry.class); }
    }

    @RestController static class AccountEndpoint {
        @GetMapping("/api/crypto/tickers")
        public List<String> tickers() { return List.of("BTC-USDT"); }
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
    @Autowired @Qualifier("quantRealLiveService") QuantLiveService realExecution;
    @Autowired @Qualifier("quantIncomeService") QuantIncomeService income;
    @Autowired @Qualifier("quantRealIncomeService") QuantIncomeService realIncome;
    @Autowired OkxRealAccountService realAccount;
    @Autowired QuantTradingService backtests;
    @Autowired QuantRobustnessService robustness;
    @Autowired QuantFactorScanService factorScan;
    @Autowired QuantResearchService research;
    @Autowired WatchlistRegistry watchlist;
    private static HttpServer monthlyWorker;

    @DynamicPropertySource
    static void monthlyWorkerAddress(DynamicPropertyRegistry registry) throws IOException {
        monthlyWorker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        monthlyWorker.start();
        registry.add("BTC_MONTHLY_REVIEW_URL", () -> "http://127.0.0.1:" + monthlyWorker.getAddress().getPort());
    }

    @AfterAll
    static void stopMonthlyWorker() {
        if (monthlyWorker != null) monthlyWorker.stop(0);
    }

    @Test void aiConnectionsRequireOperatorAndReturnWorkerDetails() throws Exception {
        var observed = new AtomicReference<JsonNode>();
        monthlyWorker.createContext("/llm", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                boolean modelTest = path.endsWith("/test");
                if (!exchange.getRequestMethod().equals("GET")) observed.set(mapper.readTree(exchange.getRequestBody()));
                String data = modelTest ? "{\"detail\": \"供应商拒绝了认证。\"}" : path.endsWith("/models")
                        ? "{\"models\": [\"vendor/model\"], \"truncated\": false}" : "{\"profiles\": [], \"defaultProfileId\": null}";
                var bytes = data.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(modelTest ? 502 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        String path = "/api/system/llm";
        var guest = login(session(), "guest");
        var operator = login(session());
        mvc.perform(get(path).cookie(guest.cookie())).andExpect(status().isForbidden());
        mvc.perform(post(path + "/test").cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf())
                .contentType("application/json").content("{}")).andExpect(status().isForbidden());
        mvc.perform(post(path + "/models").cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf())
                .contentType("application/json").content("{}")).andExpect(status().isForbidden());
        assertNull(observed.get());
        mvc.perform(get(path).cookie(operator.cookie())).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(post(path + "/models").cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf())
                .contentType("application/json").content("{\"format\":\"chat\"}")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.models[0]").value("vendor/model"));
        assertEquals("chat", observed.get().path("format").asText());
        mvc.perform(post(path + "/test").cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf())
                .contentType("application/json").content("{\"id\":\"fixture\"}")).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.detail").value("供应商拒绝了认证。"));
        assertEquals("fixture", observed.get().path("id").asText());
    }

    @Test void monthlySettingsAndRefreshRequireOperatorAndForwardToWorker() throws Exception {
        var saved = new AtomicReference<JsonNode>();
        monthlyWorker.createContext("/settings", exchange -> {
            try (exchange) {
                if (exchange.getRequestMethod().equals("PUT")) saved.set(mapper.readTree(exchange.getRequestBody()));
                var bytes = "{\"enabled\":true,\"model\":\"test-model\",\"hasKey\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        monthlyWorker.createContext("/run", exchange -> {
            try (exchange) {
                var bytes = "{\"phase\": \"RUNNING\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(202, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        String base = "/api/quant/btc-monthly-review";
        String settings = base + "/settings";
        String body = "{\"enabled\":true,\"model\":\"test-model\",\"apiKey\":\"test-only-key\"}";
        var guest = login(session(), "guest");
        var operator = login(session());
        mvc.perform(get(settings)).andExpect(status().isUnauthorized());
        mvc.perform(get(settings).cookie(guest.cookie())).andExpect(status().isForbidden());
        mvc.perform(put(settings).cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf())
                .contentType("application/json").content(body)).andExpect(status().isForbidden());
        mvc.perform(post(base + "/run").cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(put(settings).cookie(operator.cookie()).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        assertNull(saved.get());
        mvc.perform(put(settings).cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf())
                .contentType("application/json").content(body)).andExpect(status().isOk())
                .andExpect(jsonPath("$.hasKey").value(true)).andExpect(jsonPath("$.apiKey").doesNotExist());
        assertEquals(mapper.readTree(body), saved.get());
        mvc.perform(get(settings).cookie(operator.cookie())).andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("test-model")).andExpect(jsonPath("$.apiKey").doesNotExist());
        mvc.perform(post(base + "/run").cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.phase").value("RUNNING"))
                .andExpect(header().doesNotExist("Content-Length"));
    }

    @BeforeEach void clearTradingMocks() { reset(paper, live, income, realIncome, realAccount, realExecution, backtests, robustness, factorScan, research, watchlist); }
    private record Session(Cookie cookie, String csrf, JsonNode state) {}
    private record Route(String method, String path) {}
    private static final String RESOURCE = "00000000-0000-0000-0000-000000000001";
    private static final List<Route> ROUTES = List.of(
            new Route("GET", "/api/paper-trading/state"), new Route("POST", "/api/paper-trading/orders"),
            new Route("POST", "/api/paper-trading/orders/" + RESOURCE + "/cancel"),
            new Route("GET", "/api/quant/live/state"), new Route("GET", "/api/quant/live/leverage/BTC-USDT-SWAP"),
            new Route("POST", "/api/quant/live/sessions"),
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
    @Test void factorScanRequiresSessionAndCsrfAndSupportsResearchGuests() throws Exception {
        var route = new Route("POST", "/api/quant/factors/scan");
        var anonymous = session();
        mvc.perform(call(route).cookie(anonymous.cookie()).header("X-CSRF-TOKEN", anonymous.csrf()))
                .andExpect(status().isUnauthorized());
        var guest = login(anonymous, "guest");
        mvc.perform(call(route).cookie(guest.cookie())).andExpect(status().isForbidden());
        verifyNoInteractions(factorScan);
        when(factorScan.scan(any())).thenReturn(mapper.createObjectNode().put("methodVersion", 1));
        mvc.perform(call(route).cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.methodVersion").value(1));
        verify(factorScan).scan(any());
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
        var bootstrap = new AuthStore(jdbc, encoder, authTransactions, "rotate-admin", "first-password-12345", ""); bootstrap.initialize();
        String account = bootstrap.authenticate("rotate-admin", "first-password-12345").orElseThrow().accountId(); bootstrap.initialize();
        assertEquals(account, bootstrap.authenticate("rotate-admin", "first-password-12345").orElseThrow().accountId());
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO SPRING_SESSION(PRIMARY_ID,SESSION_ID,CREATION_TIME,LAST_ACCESS_TIME,MAX_INACTIVE_INTERVAL,EXPIRY_TIME,PRINCIPAL_NAME) VALUES (?,?,0,0,1800,9999999999999,?)", id, id, "rotate-admin");
        var rotated = new AuthStore(jdbc, encoder, authTransactions, "rotate-admin", "second-password-12345", ""); rotated.initialize();
        assertEquals(account, rotated.authenticate("rotate-admin", "second-password-12345").orElseThrow().accountId());
        assertTrue(rotated.authenticate("rotate-admin", "first-password-12345").isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME='rotate-admin'", Integer.class));
        assertNotEquals("second-password-12345", jdbc.queryForObject("SELECT password_hash FROM coinscope_auth_user WHERE username='rotate-admin'", String.class));
    }
    @Test void emptyBootstrapPasswordDoesNotCreateDefaultCredentials() {
        new AuthStore(jdbc, encoder, authTransactions, "unconfigured-admin", "", "").initialize(); assertTrue(store.authenticate("unconfigured-admin", "").isEmpty());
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
        var original = new AuthStore(jdbc, encoder, authTransactions, "rollback-admin", "original-password-12345", ""); original.initialize();
        var failingJdbc = spy(jdbc);
        doThrow(new DataAccessResourceFailureException("simulated revocation failure"))
                .when(failingJdbc).update("DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME=?", "rollback-admin");
        var replacement = new AuthStore(failingJdbc, encoder, authTransactions, "rollback-admin", "replacement-password-12345", "");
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
        new AuthStore(jdbc, encoder, authTransactions, "research-viewer", "test-password-12345", "").initialize();
        var viewer = login(session(), "research-viewer");
        assertFalse(viewer.state().path("user").path("canTrade").asBoolean());
        mvc.perform(get("/api/auth/session").cookie(viewer.cookie())).andExpect(status().isOk())
                .andExpect(jsonPath("$.user.canTrade").value(false)).andExpect(jsonPath("$.user.readOnly").value(false));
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

    @Test void guestCanOperateSharedDemoWithoutTakingOverOtherOperatorData() throws Exception {
        var operator = login(session());
        String operatorId = operator.state().path("user").path("accountId").asText();
        var guest = login(session(), "guest");
        String guestId = guest.state().path("user").path("accountId").asText();
        mvc.perform(get("/api/auth/session").cookie(guest.cookie())).andExpect(status().isOk())
                .andExpect(jsonPath("$.user.readOnly").value(true)).andExpect(jsonPath("$.user.canTrade").value(false))
                .andExpect(jsonPath("$.user.canTradeDemo").value(true));
        mvc.perform(get("/api/crypto/tickers").cookie(guest.cookie())).andExpect(status().isOk())
                .andExpect(jsonPath("$[0]").value("BTC-USDT"));
        for (var route : ROUTES) {
            boolean allowed = route.path().startsWith("/api/quant/");
            mvc.perform(call(route).cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf())
                    .header("X-Session-Account", guestId).header("X-Paper-Account", UUID.randomUUID()))
                    .andExpect(allowed ? status().isOk() : status().isForbidden());
        }
        mvc.perform(get("/api/quant/live/income").cookie(guest.cookie())).andExpect(status().isOk());
        when(watchlist.instrumentIds(operatorId)).thenReturn(List.of("XAU-USDT-SWAP"));
        mvc.perform(get("/api/quant/live/watchlist").cookie(guest.cookie()).header("X-Paper-Account", guestId))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0]").value("XAU-USDT-SWAP"));
        mvc.perform(post("/api/quant/live/reconciliation/BTC-USDT-SWAP/confirm-flat").cookie(guest.cookie())
                .header("X-CSRF-TOKEN", guest.csrf())).andExpect(status().isOk());
        mvc.perform(post("/api/quant/live/sessions").cookie(guest.cookie()).contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/live/state").cookie(guest.cookie()).header("X-Session-Account", operatorId))
                .andExpect(status().isUnauthorized());
        for (var route : List.of(new Route("GET", "/api/crypto/watchlist"), new Route("POST", "/api/crypto/watchlist/migrate"),
                new Route("DELETE", "/api/crypto/watchlist/BTC-USDT"), new Route("POST", "/api/crypto/history/import"),
                new Route("POST", "/api/crypto/stream/archive"), new Route("GET", "/api/prediction/state"),
                new Route("POST", "/api/crypto/tickers"), new Route("GET", "/api/test/account"),
                new Route("POST", "/api/quant/live/unlisted"))) {
            mvc.perform(call(route).cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf()))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail").value("访客仅有模拟盘量化操作权限。"));
        }
        verify(backtests).templates();
        verify(backtests).backtest(any());
        verify(robustness).evaluate(any());
        verify(research).research("BTC-USDT-SWAP", "15m");
        verify(live).state(operatorId);
        verify(live).start(eq(operatorId), any());
        verify(live).stop(operatorId, RESOURCE);
        verify(live).confirmFlat(operatorId, "BTC-USDT-SWAP");
        verify(live).leverage(guestId, "BTC-USDT-SWAP");
        verify(live).instrument("BTC-USDT-SWAP");
        verify(income).income();
        verify(watchlist).instrumentIds(operatorId);
        verifyNoMoreInteractions(paper, live, realAccount, realExecution, income, backtests, robustness, research, watchlist);
        mvc.perform(post("/api/auth/logout").cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf()))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/crypto/tickers").cookie(guest.cookie())).andExpect(status().isUnauthorized());
    }

    @Test void guestPasswordCanBeDisabledAndGuestUsernameCannotBecomeOperator() {
        var disabled = new AuthStore(jdbc, encoder, authTransactions, "admin", "", "");
        disabled.initialize();
        assertTrue(disabled.authenticate("guest", "test-password-12345").isEmpty());
        assertThrows(IllegalStateException.class,
                () -> new AuthStore(jdbc, encoder, authTransactions, "guest", "test-password-12345", "").initialize());
    }

    @Test void onlyOperatorCanReadRealDataAndConfirmAnExactPreset() throws Exception {
        var operator = login(session());
        var guest = login(session(), "guest");
        when(realAccount.snapshot()).thenReturn(new OkxRealAccountService.Snapshot(
                "REAL", true, true, "", Instant.EPOCH, null, List.of(), 0));
        mvc.perform(get("/api/quant/real/account")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/quant/real/state")).andExpect(status().isUnauthorized());
        String owner = operator.state().path("user").path("accountId").asText();
        mvc.perform(get("/api/quant/real/account").cookie(operator.cookie())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.environment").value("REAL"));
        mvc.perform(get("/api/quant/real/state").cookie(operator.cookie()).header("X-Paper-Account", UUID.randomUUID()))
                .andExpect(status().isOk());
        for (String readPath : List.of("/api/quant/real/account", "/api/quant/real/state")) {
            mvc.perform(get(readPath).cookie(guest.cookie()).header("X-Paper-Account", owner)).andExpect(status().isForbidden());
        }
        mvc.perform(post("/api/quant/real/account").cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf()))
                .andExpect(status().isForbidden());
        String path = "/api/quant/real/sessions";
        String start = "{\"presetId\":\"btc-4h-sma\",\"unitNotionalUsdt\":100,\"leverage\":3,\"confirmReal\":true}";
        mvc.perform(post(path).cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf()).contentType("application/json").content(start))
                .andExpect(status().isForbidden());
        mvc.perform(post(path + "/" + RESOURCE + "/stop").cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/real/reconciliation/BTC-USDT-SWAP/confirm-flat").cookie(guest.cookie())
                .header("X-CSRF-TOKEN", guest.csrf())).andExpect(status().isForbidden());
        for (String rejected : List.of(start.replace("true", "false"), start.replace("btc-4h-sma", "test-strategy"),
                start.replace("\"leverage\":3", "\"leverage\":3,\"templateId\":\"test-strategy\""))) {
            mvc.perform(post(path).cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf()).contentType("application/json").content(rejected))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(path).cookie(operator.cookie()).contentType("application/json").content(start)).andExpect(status().isForbidden());
        when(realExecution.instrument("BTC-USDT-SWAP")).thenReturn(mapper.createObjectNode().put("tickSz", 0.1));
        mvc.perform(post(path).cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf()).contentType("application/json").content(start))
                .andExpect(status().isOk());
        String custom = """
                {"templateId":"ema-cross","instId":"ETH-USDT-SWAP","bar":"4H","parameters":{"fast_window":8,"slow_window":25},
                "priceTick":0.1,"unitNotionalUsdt":50,"leverage":2,"confirmReal":true}
                """;
        mvc.perform(post(path).cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf()).contentType("application/json").content(custom))
                .andExpect(status().isForbidden());
        mvc.perform(post(path).cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf()).contentType("application/json").content(custom))
                .andExpect(status().isOk());
        var payload = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
        verify(realExecution).state(owner);
        verify(realExecution).instrument("BTC-USDT-SWAP");
        verify(realExecution, times(2)).start(eq(owner), payload.capture());
        JsonNode preset = payload.getAllValues().get(0);
        assertEquals("double-ma", preset.path("templateId").asText());
        assertEquals("4H", preset.path("bar").asText());
        assertEquals(99, preset.path("parameters").path("slow_window").asInt());
        assertEquals(3, preset.path("leverage").asInt());
        JsonNode manual = payload.getAllValues().get(1);
        assertEquals("ema-cross", manual.path("templateId").asText());
        assertEquals("ETH-USDT-SWAP", manual.path("instId").asText());
        assertEquals(8, manual.path("parameters").path("fast_window").asInt());
        assertFalse(manual.has("confirmReal"));
        verify(realAccount).snapshot();
        verifyNoMoreInteractions(realExecution, realAccount, paper, live, income, backtests, robustness, research);
    }

    @Test void onlyOperatorCanReadRealIncomeAndNoRouteUsesTheDemoLedger() throws Exception {
        var operator = login(session());
        var guest = login(session(), "guest");
        when(realIncome.income()).thenReturn(mapper.createObjectNode().put("environment", "REAL"));
        when(realIncome.strategyIncome()).thenReturn(mapper.createObjectNode().put("scope", "REAL_STRATEGIES_7D"));
        for (String route : List.of("/api/quant/real/income", "/api/quant/real/strategy-income")) {
            mvc.perform(get(route)).andExpect(status().isUnauthorized());
            mvc.perform(get(route).cookie(guest.cookie())).andExpect(status().isForbidden());
            mvc.perform(get(route).cookie(operator.cookie())).andExpect(status().isOk());
            mvc.perform(post(route).cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf())).andExpect(status().isForbidden());
        }
        verify(realIncome).income();
        verify(realIncome).strategyIncome();
        verifyNoMoreInteractions(realIncome);
        verifyNoInteractions(income, live, realExecution);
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
        verify(live).leverage(owner, "BTC-USDT-SWAP");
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
            if (!username.equals("admin")) new AuthStore(jdbc, encoder, authTransactions, username, "test-password-12345", "").initialize();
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
