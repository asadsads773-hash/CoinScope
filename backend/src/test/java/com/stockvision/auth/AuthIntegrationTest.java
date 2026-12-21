package com.stockvision.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.common.ApiExceptionHandler;
import com.stockvision.crypto.WorkbenchOpportunityController;
import com.stockvision.crypto.WorkbenchOpportunityService;
import com.stockvision.paper.PaperTradingController;
import com.stockvision.paper.PaperTradingService;
import com.stockvision.quant.BtcMonthlyReviewController;
import com.stockvision.quant.AiConnectionsController;
import com.stockvision.quant.AiGatewayConfiguration;
import com.sun.net.httpserver.HttpServer;
import com.stockvision.quant.QuantLiveController;
import com.stockvision.quant.QuantLiveService;
import com.stockvision.quant.QuantIncomeController;
import com.stockvision.quant.QuantIncomeAttributionService;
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
import com.stockvision.quant.QuantFactorTaskController;
import com.stockvision.quant.QuantFactorTaskService;
import com.stockvision.quant.QuantFusionExperimentController;
import com.stockvision.quant.QuantFusionExperimentService;
import com.stockvision.quant.QuantResearchController;
import com.stockvision.quant.QuantResearchService;
import com.stockvision.quant.QuantEmergencyService;
import com.stockvision.quant.QuantSafetyController;
import com.stockvision.quant.QuantSafetyService;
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
        "coinscope.auth.guest-password=test-password-12345", "AUTH_COOKIE_SECURE=false"
})
@AutoConfigureMockMvc
class AuthIntegrationTest {
    @SpringBootConfiguration @EnableAutoConfiguration
    @Import({AuthDataConfiguration.class, AuthSecurityConfiguration.class, AuthStore.class, AuthController.class,
            TradingAuthorization.class, ApiExceptionHandler.class, AccountEndpoint.class, PaperTradingController.class,
            QuantLiveController.class, QuantIncomeController.class, QuantTradingController.class,
            QuantRobustnessController.class, QuantResearchController.class, QuantRealAccountController.class,
            QuantRealExecutionController.class, QuantDemoWatchlistController.class, BtcMonthlyReviewController.class,
            AiGatewayConfiguration.class, AiConnectionsController.class, QuantFactorScanController.class,
            QuantFactorTaskController.class, QuantFusionExperimentController.class, WorkbenchOpportunityController.class,
            QuantSafetyController.class})
    static class TestApplication {
        @Bean PaperTradingService paper() { return mock(PaperTradingService.class); }
        @Bean @Primary QuantLiveService live() { return mock(QuantLiveService.class); }
        @Bean QuantLiveService quantRealLiveService() { return mock(QuantLiveService.class); }
        @Bean QuantIncomeService quantIncomeService() { return mock(QuantIncomeService.class); }
        @Bean QuantIncomeService quantRealIncomeService() { return mock(QuantIncomeService.class); }
        @Bean QuantIncomeAttributionService quantIncomeAttributionService() {
            return mock(QuantIncomeAttributionService.class);
        }
        @Bean QuantIncomeAttributionService quantRealIncomeAttributionService() {
            return mock(QuantIncomeAttributionService.class);
        }
        @Bean OkxRealAccountService realAccount() { return mock(OkxRealAccountService.class); }
        @Bean QuantTradingService backtests() { return mock(QuantTradingService.class); }
        @Bean QuantRobustnessService robustness() { return mock(QuantRobustnessService.class); }
        @Bean QuantFactorScanService factorScan() { return mock(QuantFactorScanService.class); }
        @Bean QuantFactorTaskService factorTasks() { return mock(QuantFactorTaskService.class); }
        @Bean QuantFusionExperimentService fusionExperiment() { return mock(QuantFusionExperimentService.class); }
        @Bean QuantResearchService research() { return mock(QuantResearchService.class); }
        @Bean WatchlistRegistry watchlist() { return mock(WatchlistRegistry.class); }
        @Bean WorkbenchOpportunityService opportunities() { return mock(WorkbenchOpportunityService.class); }
        @Bean QuantEmergencyService quantDemoEmergencyService() { return mock(QuantEmergencyService.class); }
        @Bean QuantEmergencyService quantRealEmergencyService() { return mock(QuantEmergencyService.class); }
        @Bean QuantSafetyService quantDemoSafetyService() { return mock(QuantSafetyService.class); }
        @Bean QuantSafetyService quantRealSafetyService() { return mock(QuantSafetyService.class); }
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
    @Autowired @Qualifier("quantIncomeAttributionService") QuantIncomeAttributionService attribution;
    @Autowired @Qualifier("quantRealIncomeAttributionService") QuantIncomeAttributionService realAttribution;
    @Autowired OkxRealAccountService realAccount;
    @Autowired QuantTradingService backtests;
    @Autowired QuantRobustnessService robustness;
    @Autowired QuantFactorScanService factorScan;
    @Autowired QuantFactorTaskService factorTasks;
    @Autowired QuantFusionExperimentService fusionExperiment;
    @Autowired QuantResearchService research;
    @Autowired WatchlistRegistry watchlist;
    @Autowired WorkbenchOpportunityService opportunities;
    @Autowired @Qualifier("quantDemoEmergencyService") QuantEmergencyService demoEmergency;
    @Autowired @Qualifier("quantRealEmergencyService") QuantEmergencyService realEmergency;
    @Autowired @Qualifier("quantDemoSafetyService") QuantSafetyService demoSafety;
    @Autowired @Qualifier("quantRealSafetyService") QuantSafetyService realSafety;
    private static HttpServer monthlyWorker;

    @DynamicPropertySource
    static void monthlyWorkerAddress(DynamicPropertyRegistry registry) throws IOException {
        monthlyWorker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        monthlyWorker.start();
        registry.add("BTC_MONTHLY_REVIEW_URL", () -> "http://127.0.0.1:" + monthlyWorker.getAddress().getPort());
        registry.add("coinscope.ai.monthly-budget-usd", () -> "1.00");
        registry.add("coinscope.ai.max-call-cost-usd", () -> "0.25");
        registry.add("coinscope.ai.gateway-token", () -> "fixture-gateway-token");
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
                boolean modelTest = path.endsWith("/complete");
                if (!exchange.getRequestMethod().equals("GET")) observed.set(mapper.readTree(exchange.getRequestBody()));
                String data = modelTest
                        ? "{\"detail\": \"供应商拒绝了认证。\", \"errorCode\": \"PROVIDER_AUTH\"}"
                        : path.endsWith("/models")
                        ? "{\"models\": [\"vendor/model\"], \"truncated\": false}"
                        : "{\"profiles\": [{\"id\":\"fixture\",\"name\":\"Fixture\",\"format\":\"chat\","
                        + "\"baseUrl\":\"https://provider.example.com/v1\",\"model\":\"fixture-model\","
                        + "\"maxTokensField\":\"max_tokens\",\"hasKey\":true,\"revision\":\"fixture-revision\"}],"
                        + "\"defaultProfileId\":\"fixture\",\"formats\":[]}";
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

    @BeforeEach void clearTradingMocks() { reset(paper, live, income, realIncome, attribution, realAttribution, realAccount, realExecution, backtests, robustness, factorScan, factorTasks, research, watchlist, opportunities, demoEmergency, realEmergency, demoSafety, realSafety, fusionExperiment); }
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
    private static final List<Route> PHASE3_READ_ROUTES = List.of(
            new Route("GET", "/api/quant/live/risk"), new Route("GET", "/api/quant/live/alerts"),
            new Route("GET", "/api/quant/live/protection"), new Route("GET", "/api/quant/live/orders"),
            new Route("GET", "/api/quant/live/sessions/" + RESOURCE + "/evidence"),
            new Route("GET", "/api/quant/real/risk"), new Route("GET", "/api/quant/real/alerts"),
            new Route("GET", "/api/quant/real/protection"), new Route("GET", "/api/quant/real/orders"),
            new Route("GET", "/api/quant/real/sessions/" + RESOURCE + "/evidence"));
    private static final List<Route> PHASE3_WRITE_ROUTES = List.of(
            new Route("POST", "/api/quant/live/alerts/1/acknowledge"),
            new Route("POST", "/api/quant/live/protection/preview"),
            new Route("POST", "/api/quant/live/protection/confirm"),
            new Route("POST", "/api/quant/live/protection/resume"),
            new Route("POST", "/api/quant/live/sessions/close-batch/preview"),
            new Route("POST", "/api/quant/live/sessions/close-batch"),
            new Route("POST", "/api/quant/real/alerts/1/acknowledge"),
            new Route("POST", "/api/quant/real/protection/preview"),
            new Route("POST", "/api/quant/real/protection/confirm"),
            new Route("POST", "/api/quant/real/protection/resume"),
            new Route("POST", "/api/quant/real/sessions/close-batch/preview"),
            new Route("POST", "/api/quant/real/sessions/close-batch"));
    private static final List<Route> PHASE3_ROUTES = java.util.stream.Stream.concat(
            PHASE3_READ_ROUTES.stream(), PHASE3_WRITE_ROUTES.stream()).toList();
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
    @Test void fusionRequiresRegularAccountCsrfAndUsesSessionOwner() throws Exception {
        var anonymous = session();
        var guest = login(anonymous, "guest");
        var operator = login(session());
        var accountId = operator.state().path("user").path("accountId").asText();
        mvc.perform(get("/api/quant/research/fusion/experiments"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/quant/research/fusion/experiments").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        when(fusionExperiment.list(org.mockito.ArgumentMatchers.eq(new AuthPrincipal("admin", accountId)),
                org.mockito.ArgumentMatchers.eq(50))).thenReturn(
                mapper.createObjectNode().set("tasks", mapper.createArrayNode()));
        mvc.perform(get("/api/quant/research/fusion/experiments").cookie(operator.cookie()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));

        var route = "/api/quant/research/fusion/experiments";
        var body = """
                {"instIds":["BTC-USDT-SWAP","ETH-USDT-SWAP"],"bar":"4H","bars":300,"horizon":6}
                """;
        mvc.perform(post(route).cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf())
                        .contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post(route).cookie(operator.cookie()).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        when(fusionExperiment.create(org.mockito.ArgumentMatchers.eq(new AuthPrincipal("admin", accountId)),
                org.mockito.ArgumentMatchers.eq("fusion-key-auth"),
                any(JsonNode.class))).thenReturn(mapper.createObjectNode()
                .put("taskId", "11111111-1111-4111-8111-111111111111")
                .put("status", "SUCCEEDED"));
        mvc.perform(post(route).cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf())
                        .header("Idempotency-Key", "fusion-key-auth")
                        .contentType("application/json").content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));

        when(fusionExperiment.setEnabled(org.mockito.ArgumentMatchers.eq(new AuthPrincipal("admin", accountId)),
                any(JsonNode.class))).thenReturn(mapper.createObjectNode()
                .put("configuredEnabled", true).put("operatorEnabled", false).put("enabled", false));
        mvc.perform(put("/api/quant/research/fusion/settings").cookie(operator.cookie())
                        .header("X-CSRF-TOKEN", operator.csrf())
                        .contentType("application/json").content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
    }
    @Test void factorTasksRequireOperatorCsrfAndUseSessionOwner() throws Exception {
        new AuthStore(jdbc, encoder, authTransactions, "factor-viewer", "test-password-12345", "").initialize();
        var viewer = login(session(), "factor-viewer");
        var anonymous = session();
        var guest = login(anonymous, "guest");
        var operator = login(session());
        String accountId = operator.state().path("user").path("accountId").asText();
        String jobs = "/api/quant/research/factor-scan/jobs";
        String schedule = "/api/quant/research/factor-scan/schedule";

        mvc.perform(get(jobs).param("type", "FACTOR_SCAN")).andExpect(status().isUnauthorized());
        mvc.perform(get(jobs).param("type", "FACTOR_SCAN").cookie(guest.cookie())).andExpect(status().isForbidden());
        mvc.perform(get(jobs).param("type", "FACTOR_SCAN").cookie(viewer.cookie())).andExpect(status().isForbidden());
        ObjectNode listed = mapper.createObjectNode();
        listed.set("tasks", mapper.createArrayNode());
        listed.set("schedule", mapper.createObjectNode().put("enabled", false).put("workerEnabled", true));
        when(factorTasks.list(accountId, "FACTOR_SCAN")).thenReturn(listed);
        mvc.perform(get(jobs).param("type", "FACTOR_SCAN").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.schedule.workerEnabled").value(true));

        String body = """
                {"instIds":["BTC-USDT-SWAP","ETH-USDT-SWAP"],"bar":"4H","bars":300,"horizon":6}
                """;
        mvc.perform(post(jobs).cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf())
                        .header("Idempotency-Key", "factor-key-auth")
                        .contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post(jobs).cookie(viewer.cookie()).header("X-CSRF-TOKEN", viewer.csrf())
                        .header("Idempotency-Key", "factor-key-auth")
                        .contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post(jobs).cookie(operator.cookie()).header("Idempotency-Key", "factor-key-auth")
                        .contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        verify(factorTasks, never()).submit(anyString(), anyString(), any(JsonNode.class));
        when(factorTasks.submit(org.mockito.ArgumentMatchers.eq(accountId),
                org.mockito.ArgumentMatchers.eq("factor-key-auth"), any(JsonNode.class)))
                .thenReturn(mapper.createObjectNode().put("id", "task-auth-1").put("status", "QUEUED"));
        mvc.perform(post(jobs).cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf())
                        .header("Idempotency-Key", "factor-key-auth")
                        .contentType("application/json").content(body))
                .andExpect(status().isAccepted()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.id").value("task-auth-1"));
        verify(factorTasks).submit(org.mockito.ArgumentMatchers.eq(accountId),
                org.mockito.ArgumentMatchers.eq("factor-key-auth"), any(JsonNode.class));

        when(factorTasks.setSchedule(true, accountId)).thenReturn(mapper.createObjectNode()
                .put("enabled", true).put("updatedBy", accountId).put("updatedAt", "2026-12-18T08:00:00Z"));
        mvc.perform(post(schedule).cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf())
                        .contentType("application/json").content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(schedule).cookie(viewer.cookie()).header("X-CSRF-TOKEN", viewer.csrf())
                        .contentType("application/json").content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(schedule).cookie(operator.cookie()).contentType("application/json")
                        .content("{\"enabled\":true}")).andExpect(status().isForbidden());
        mvc.perform(post(schedule).cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf())
                        .contentType("application/json").content("{\"enabled\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
        verify(factorTasks).setSchedule(true, accountId);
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
        var verifyCredentials = new Route("POST", "/api/system/okx/demo/verify");
        mvc.perform(call(verifyCredentials).cookie(authenticated.cookie())).andExpect(status().isForbidden());
        mvc.perform(call(verifyCredentials).cookie(authenticated.cookie())
                        .header("X-CSRF-TOKEN", anonymous.csrf()))
                .andExpect(status().isForbidden());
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
        mvc.perform(get("/api/quant/live/trade-costs").cookie(guest.cookie())).andExpect(status().isOk());
        mvc.perform(get("/api/quant/live/income-attribution").cookie(guest.cookie())).andExpect(status().isOk());
        mvc.perform(get("/api/quant/live/overview").cookie(guest.cookie())).andExpect(status().isOk());
        mvc.perform(get("/api/quant/real/overview").cookie(guest.cookie())).andExpect(status().isForbidden());
        mvc.perform(get("/api/system/health").cookie(guest.cookie())).andExpect(status().isForbidden());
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
                new Route("POST", "/api/crypto/stream/archive"), new Route("GET", "/api/system/llm"),
                new Route("GET", "/api/system/okx"), new Route("POST", "/api/system/okx/demo/verify"),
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
        verify(income).costAnalysis();
        verify(income).overview();
        verify(attribution).attribution(operatorId);
        verify(watchlist).instrumentIds(operatorId);
        verifyNoMoreInteractions(paper, live, realAccount, realExecution, income, attribution, backtests, robustness, research, watchlist);
        mvc.perform(post("/api/auth/logout").cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf()))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/crypto/tickers").cookie(guest.cookie())).andExpect(status().isUnauthorized());
    }

    @Test void opportunityObservationsRequireSessionAndAllowGuests() throws Exception {
        var response = mapper.createObjectNode().put("role", "OBSERVATION_ONLY")
                .put("timeframe", "4H").put("algorithmVersion", "zones-v1");
        response.putArray("items");
        when(opportunities.latest(org.mockito.ArgumentMatchers.isNull(), eq("4H"), eq(8)))
                .thenReturn(response);

        mvc.perform(get("/api/crypto/opportunities")).andExpect(status().isUnauthorized());
        verifyNoInteractions(opportunities);
        var guest = login(session(), "guest");
        mvc.perform(get("/api/crypto/opportunities").cookie(guest.cookie()))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.role").value("OBSERVATION_ONLY"))
                .andExpect(jsonPath("$.items").isArray());
        verify(opportunities).latest(null, "4H", 8);
    }

    @Test void guestSafetyControlsUseSharedDemoOwnerAndNeverReachRealAccount() throws Exception {
        var operator = login(session());
        String owner = operator.state().path("user").path("accountId").asText();
        var response = mapper.createObjectNode().put("environment", "DEMO").put("accountId", owner)
                .put("active", false);
        when(demoSafety.risk(owner)).thenReturn(response);
        when(demoSafety.alerts(eq(owner), isNull(), isNull(), eq(50))).thenReturn(response);
        when(demoSafety.orders(eq(owner), isNull(), isNull(), eq(100))).thenReturn(response);
        when(demoSafety.evidence(owner, RESOURCE)).thenReturn(response);
        when(demoSafety.acknowledge(eq(owner), eq(1L), anyString())).thenReturn(response);
        when(demoEmergency.status(owner)).thenReturn(response);
        when(demoEmergency.preview(eq(owner), any())).thenReturn(response);
        when(demoEmergency.confirm(eq(owner), any(), anyString())).thenReturn(response);
        when(demoEmergency.resume(eq(owner), any(), anyString())).thenReturn(response);
        when(live.previewCloseBatch(eq(owner), any())).thenReturn(response);
        when(live.closeBatch(eq(owner), any())).thenReturn(response);

        mvc.perform(get("/api/quant/live/risk")).andExpect(status().isUnauthorized());
        var guest = login(session(), "guest");
        mvc.perform(get("/api/quant/live/risk").cookie(guest.cookie()))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.accountId").value(owner));
        mvc.perform(get("/api/quant/live/alerts").cookie(guest.cookie())).andExpect(status().isOk());
        mvc.perform(get("/api/quant/live/orders").cookie(guest.cookie())).andExpect(status().isOk());
        mvc.perform(get("/api/quant/live/protection").cookie(guest.cookie())).andExpect(status().isOk());
        mvc.perform(get("/api/quant/live/sessions/" + RESOURCE + "/evidence").cookie(guest.cookie()))
                .andExpect(status().isOk());
        mvc.perform(post("/api/quant/live/protection/preview").cookie(guest.cookie())
                        .header("X-CSRF-TOKEN", guest.csrf()).contentType("application/json")
                        .content("{\"reason\":\"受控测试\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/quant/live/protection/confirm").cookie(guest.cookie())
                        .header("X-CSRF-TOKEN", guest.csrf()).contentType("application/json")
                        .content("{\"previewId\":\"" + RESOURCE + "\",\"reason\":\"受控测试\",\"confirm\":true}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/quant/live/protection/resume").cookie(guest.cookie())
                        .header("X-CSRF-TOKEN", guest.csrf()).contentType("application/json")
                        .content("{\"confirmResume\":true}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/quant/live/alerts/1/acknowledge").cookie(guest.cookie())
                        .header("X-CSRF-TOKEN", guest.csrf()).contentType("application/json").content("{}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/quant/live/sessions/close-batch/preview").cookie(guest.cookie())
                        .header("X-CSRF-TOKEN", guest.csrf()).contentType("application/json").content("{}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/quant/live/sessions/close-batch").cookie(guest.cookie())
                        .header("X-CSRF-TOKEN", guest.csrf()).contentType("application/json").content("{}"))
                .andExpect(status().isOk());
        for (var route : PHASE3_READ_ROUTES) if (route.path().startsWith("/api/quant/real/")) {
            mvc.perform(call(route).cookie(guest.cookie())).andExpect(status().isForbidden());
        }
        for (var route : PHASE3_WRITE_ROUTES) if (route.path().startsWith("/api/quant/real/")) {
            mvc.perform(call(route).cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf()))
                    .andExpect(status().isForbidden());
        }
        verify(demoSafety).risk(owner);
        verify(demoSafety).alerts(owner, null, null, 50);
        verify(demoSafety).orders(owner, null, null, 100);
        verify(demoSafety).evidence(owner, RESOURCE);
        verify(demoSafety).acknowledge(eq(owner), eq(1L), anyString());
        verify(demoEmergency).status(owner);
        verify(demoEmergency).preview(eq(owner), any());
        verify(demoEmergency).confirm(eq(owner), any(), anyString());
        verify(demoEmergency).resume(eq(owner), any(), anyString());
        verify(live).previewCloseBatch(eq(owner), any());
        verify(live).closeBatch(eq(owner), any());
        verifyNoInteractions(realSafety, realEmergency, realExecution);
    }

    @Test void phaseThreeSafetyRoutesRequireLoginAndFreshCsrf() throws Exception {
        var anonymous = session();
        for (var route : PHASE3_ROUTES) {
            mvc.perform(call(route).cookie(anonymous.cookie()).header("X-CSRF-TOKEN", anonymous.csrf())
                            .header("X-Paper-Account", UUID.randomUUID()))
                    .andExpect(status().isUnauthorized());
        }
        var operator = login(anonymous);
        for (var route : PHASE3_WRITE_ROUTES) {
            mvc.perform(call(route).cookie(operator.cookie())).andExpect(status().isForbidden());
            mvc.perform(call(route).cookie(operator.cookie()).header("X-CSRF-TOKEN", anonymous.csrf()))
                    .andExpect(status().isForbidden());
        }
        verifyNoInteractions(demoSafety, realSafety, demoEmergency, realEmergency, live, realExecution);
    }

    @Test void phaseThreeSafetyRoutesSeparateDemoAndRealPermissionsWithNoStoreReads() throws Exception {
        var operator = login(session());
        String owner = operator.state().path("user").path("accountId").asText();
        new AuthStore(jdbc, encoder, authTransactions, "phase-three-viewer", "test-password-12345", "").initialize();
        var viewer = login(session(), "phase-three-viewer");
        var demoResponse = mapper.createObjectNode().put("environment", "DEMO").put("accountId", owner);
        var realResponse = mapper.createObjectNode().put("environment", "REAL").put("accountId", owner);

        when(demoSafety.risk(anyString())).thenReturn(demoResponse);
        when(demoSafety.alerts(anyString(), nullable(String.class), nullable(String.class), anyInt())).thenReturn(demoResponse);
        when(demoSafety.orders(anyString(), nullable(String.class), nullable(String.class), anyInt())).thenReturn(demoResponse);
        when(demoSafety.evidence(anyString(), anyString())).thenReturn(demoResponse);
        when(demoSafety.acknowledge(anyString(), anyLong(), nullable(String.class))).thenReturn(demoResponse);
        when(demoEmergency.status(anyString())).thenReturn(demoResponse);
        when(demoEmergency.preview(anyString(), any())).thenReturn(demoResponse);
        when(demoEmergency.confirm(anyString(), any(), nullable(String.class))).thenReturn(demoResponse);
        when(demoEmergency.resume(anyString(), any(), nullable(String.class))).thenReturn(demoResponse);
        when(live.previewCloseBatch(anyString(), any())).thenReturn(demoResponse);
        when(live.closeBatch(anyString(), any())).thenReturn(demoResponse);

        when(realSafety.risk(anyString())).thenReturn(realResponse);
        when(realSafety.alerts(anyString(), nullable(String.class), nullable(String.class), anyInt())).thenReturn(realResponse);
        when(realSafety.orders(anyString(), nullable(String.class), nullable(String.class), anyInt())).thenReturn(realResponse);
        when(realSafety.evidence(anyString(), anyString())).thenReturn(realResponse);
        when(realSafety.acknowledge(anyString(), anyLong(), nullable(String.class))).thenReturn(realResponse);
        when(realEmergency.status(anyString())).thenReturn(realResponse);
        when(realEmergency.preview(anyString(), any())).thenReturn(realResponse);
        when(realEmergency.confirm(anyString(), any(), nullable(String.class))).thenReturn(realResponse);
        when(realEmergency.resume(anyString(), any(), nullable(String.class))).thenReturn(realResponse);
        when(realExecution.previewCloseBatch(anyString(), any())).thenReturn(realResponse);
        when(realExecution.closeBatch(anyString(), any())).thenReturn(realResponse);

        for (var route : PHASE3_READ_ROUTES) {
            mvc.perform(call(route).cookie(operator.cookie()))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
            mvc.perform(call(route).cookie(viewer.cookie()).header("X-CSRF-TOKEN", viewer.csrf()))
                    .andExpect(status().isForbidden());
        }
        for (var route : PHASE3_WRITE_ROUTES) {
            mvc.perform(call(route).cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf()))
                    .andExpect(status().isOk());
            mvc.perform(call(route).cookie(viewer.cookie()).header("X-CSRF-TOKEN", viewer.csrf()))
                    .andExpect(status().isForbidden());
        }
        verify(demoSafety, atLeastOnce()).risk(owner);
        verify(realSafety, atLeastOnce()).risk(owner);
        verify(realExecution, atLeastOnce()).closeBatch(eq(owner), any());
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
        when(realIncome.costAnalysis()).thenReturn(mapper.createObjectNode().put("environment", "REAL"));
        when(realAttribution.attribution(anyString())).thenReturn(mapper.createObjectNode().put("environment", "REAL"));
        for (String route : List.of("/api/quant/real/income", "/api/quant/real/strategy-income",
                "/api/quant/real/trade-costs", "/api/quant/real/income-attribution")) {
            mvc.perform(get(route)).andExpect(status().isUnauthorized());
            mvc.perform(get(route).cookie(guest.cookie())).andExpect(status().isForbidden());
            mvc.perform(get(route).cookie(operator.cookie())).andExpect(status().isOk());
            mvc.perform(post(route).cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf())).andExpect(status().isForbidden());
        }
        verify(realIncome).income();
        verify(realIncome).strategyIncome();
        verify(realIncome).costAnalysis();
        verify(realAttribution).attribution(anyString());
        verifyNoMoreInteractions(realIncome);
        verifyNoInteractions(income, attribution, live, realExecution);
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
