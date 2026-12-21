package com.stockvision.quant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.auth.AuthController;
import com.stockvision.auth.AuthDataConfiguration;
import com.stockvision.auth.AuthSecurityConfiguration;
import com.stockvision.auth.AuthStore;
import com.stockvision.auth.TradingAuthorization;
import com.stockvision.common.ApiExceptionHandler;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(classes = QuantStrategyLifecycleAuthorizationTest.TestApplication.class,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:lifecycle-auth;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "spring.datasource.username=sa", "spring.datasource.password=",
            "spring.datasource.hikari.connection-init-sql=SELECT 1",
            "coinscope.auth.datasource.url=jdbc:h2:mem:lifecycle-auth-shared;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "coinscope.auth.datasource.username=sa", "coinscope.auth.datasource.password=",
            "spring.jpa.hibernate.ddl-auto=none",
            "coinscope.auth.bootstrap-username=admin",
            "coinscope.auth.bootstrap-password=test-password-12345",
            "coinscope.auth.guest-password=test-password-12345"
        })
@AutoConfigureMockMvc
class QuantStrategyLifecycleAuthorizationTest {
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({AuthDataConfiguration.class, AuthSecurityConfiguration.class, AuthStore.class,
            AuthController.class, TradingAuthorization.class, ApiExceptionHandler.class,
            QuantStrategyLifecycleController.class})
    static class TestApplication {
        @Bean
        QuantStrategyLifecycleService quantStrategyLifecycleService() {
            return mock(QuantStrategyLifecycleService.class);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired QuantStrategyLifecycleService service;

    @BeforeEach
    void resetService() {
        reset(service);
        JsonNode snapshot = mapper.createObjectNode().put("schemaVersion",
                QuantStrategyLifecycle.SCHEMA_VERSION).put("task", 28);
        when(service.list(nullable(String.class), anyInt())).thenReturn(snapshot);
        when(service.detail(any())).thenReturn(snapshot);
        when(service.createVersion(any(), any())).thenReturn(snapshot);
        when(service.previewTransition(any(), any(), any())).thenReturn(snapshot);
        when(service.confirmTransition(any(), any(), any())).thenReturn(snapshot);
        when(service.renewBudget(any(), any(), any())).thenReturn(snapshot);
    }

    @Test
    void lifecycleIsOperatorOnlyAndGuestsCannotReadOrWrite() throws Exception {
        var guest = login("guest");
        var operator = login("admin");

        mvc.perform(get("/api/quant/research/lifecycle")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/quant/research/lifecycle").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/research/lifecycle").cookie(operator.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schemaVersion").value(QuantStrategyLifecycle.SCHEMA_VERSION));

        String create = """
                {"requestId":"create-http-001","strategyKey":"http-key","displayName":"HTTP 策略",
                 "templateId":"double-ma","instId":"BTC-USDT-SWAP","bar":"4H",
                 "parameters":{"fast_window":10,"slow_window":20},
                 "admissionCriteria":{"requireResearch":true,"requireOutsideSample":true,
                   "requireCostStress":true,"requireRiskPolicy":true,
                   "requireCandidateReview":true,"requireDemoRisk":true,
                   "requireObservationMinimum":true,"requireReconciliation":true,
                   "livePromotionProhibited":true},
                 "evidenceTaskId":"task-28-http"}
                """;
        mvc.perform(post("/api/quant/research/lifecycle/versions").cookie(guest.cookie())
                        .contentType("application/json").content(create))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/research/lifecycle/versions").cookie(operator.cookie())
                        .contentType("application/json").content(create))
                .andExpect(status().isForbidden());

        var session = mvc.perform(get("/api/auth/session").cookie(operator.cookie()))
                .andReturn();
        String csrf = mapper.readTree(session.getResponse().getContentAsString())
                .path("csrfToken").asText();
        mvc.perform(post("/api/quant/research/lifecycle/versions").cookie(operator.cookie())
                        .header("X-CSRF-TOKEN", csrf)
                        .contentType("application/json").content(create))
                .andExpect(status().isOk());

        verify(service).createVersion(any(), eq("admin"));
    }

    @Test
    void frozenVersionCannotBeModifiedThroughHttp() throws Exception {
        var operator = login("admin");
        String body = "{\"contentDigest\":\"forged\"}";
        when(service.detail(any())).thenReturn(mapper.createObjectNode().put("versionId", "v"));
        var session = mvc.perform(get("/api/auth/session").cookie(operator.cookie()))
                .andReturn();
        String csrf = mapper.readTree(session.getResponse().getContentAsString())
                .path("csrfToken").asText();
        doThrowFrozenMutation();
        mvc.perform(put("/api/quant/research/lifecycle/versions/v").cookie(operator.cookie())
                        .header("X-CSRF-TOKEN", csrf)
                        .contentType("application/json").content(body))
                .andExpect(status().isConflict());
    }

    private void doThrowFrozenMutation() {
        org.mockito.Mockito.doThrow(new ResponseStatusException(HttpStatus.CONFLICT,
                        "冻结版本不可修改。"))
                .when(service).rejectVersionMutation("v");
    }

    private record Session(Cookie cookie) { }

    private Session login(String username) throws Exception {
        var anonymous = mvc.perform(get("/api/auth/session")).andExpect(status().isOk()).andReturn();
        Cookie cookie = anonymous.getResponse().getCookie("COINSCOPE_SESSION");
        String csrf = mapper.readTree(anonymous.getResponse().getContentAsString())
                .path("csrfToken").asText();
        var result = mvc.perform(post("/api/auth/login").cookie(cookie)
                        .header("X-CSRF-TOKEN", csrf)
                        .contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of(
                                "username", username, "password", "test-password-12345"))))
                .andExpect(status().isOk()).andReturn();
        return new Session(result.getResponse().getCookie("COINSCOPE_SESSION"));
    }
}
