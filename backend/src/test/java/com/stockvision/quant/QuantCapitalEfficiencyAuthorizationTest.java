package com.stockvision.quant;

import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(classes = QuantCapitalEfficiencyAuthorizationTest.TestApplication.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:capital-efficiency-auth;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.datasource.hikari.connection-init-sql=SELECT 1",
        "coinscope.auth.datasource.url=jdbc:h2:mem:capital-efficiency-auth-shared;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "coinscope.auth.datasource.username=sa", "coinscope.auth.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=none",
        "coinscope.auth.bootstrap-username=admin", "coinscope.auth.bootstrap-password=test-password-12345",
        "coinscope.auth.guest-password=test-password-12345"
})
@AutoConfigureMockMvc
class QuantCapitalEfficiencyAuthorizationTest {
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({AuthDataConfiguration.class, AuthSecurityConfiguration.class, AuthStore.class, AuthController.class,
            TradingAuthorization.class, ApiExceptionHandler.class, QuantCapitalEfficiencyController.class})
    static class TestApplication {
        @Bean
        QuantCapitalEfficiencyService quantDemoCapitalEfficiencyService() {
            return mock(QuantCapitalEfficiencyService.class);
        }

        @Bean
        QuantCapitalEfficiencyService quantRealCapitalEfficiencyService() {
            return mock(QuantCapitalEfficiencyService.class);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired @Qualifier("quantDemoCapitalEfficiencyService")
    QuantCapitalEfficiencyService demo;
    @Autowired @Qualifier("quantRealCapitalEfficiencyService")
    QuantCapitalEfficiencyService real;

    @BeforeEach
    void resetServices() {
        reset(demo, real);
        JsonNode demoResponse = mapper.createObjectNode().put("environment", "DEMO").put("enabled", false);
        JsonNode realResponse = mapper.createObjectNode().put("environment", "REAL").put("enabled", false);
        when(demo.report(nullable(String.class), nullable(String.class))).thenReturn(demoResponse);
        when(real.report(nullable(String.class), nullable(String.class))).thenReturn(realResponse);
    }

    @Test
    void demoEfficiencyIsAvailableToGuestsButRealEfficiencyRequiresOperatorAuthorization() throws Exception {
        var guest = login("guest");
        var operator = login("admin");

        mvc.perform(get("/api/quant/live/capital-efficiency")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/quant/real/capital-efficiency")).andExpect(status().isUnauthorized());

        mvc.perform(get("/api/quant/live/capital-efficiency").cookie(guest.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.environment").value("DEMO"));
        mvc.perform(get("/api/quant/real/capital-efficiency").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/real/capital-efficiency").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.environment").value("REAL"));
        mvc.perform(get("/api/quant/live/capital-efficiency").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.environment").value("DEMO"));

        verify(demo, times(2)).report(nullable(String.class), nullable(String.class));
        verify(real, times(1)).report(nullable(String.class), nullable(String.class));
    }

    @Test
    void capitalEfficiencyIsReadOnlyAndRejectsSessionAccountTricks() throws Exception {
        var guest = login("guest");
        mvc.perform(post("/api/quant/live/capital-efficiency").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/real/capital-efficiency").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/live/capital-efficiency").cookie(guest.cookie())
                        .header("X-Session-Account", "00000000-0000-0000-0000-000000000000"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(demo, real);
    }

    private record Session(Cookie cookie) { }

    private Session login(String username) throws Exception {
        var anonymous = mvc.perform(get("/api/auth/session")).andExpect(status().isOk()).andReturn();
        Cookie cookie = anonymous.getResponse().getCookie("COINSCOPE_SESSION");
        String csrf = mapper.readTree(anonymous.getResponse().getContentAsString())
                .path("csrfToken").asText();
        var result = mvc.perform(post("/api/auth/login").cookie(cookie).header("X-CSRF-TOKEN", csrf)
                        .contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of(
                                "username", username, "password", "test-password-12345"))))
                .andExpect(status().isOk()).andReturn();
        return new Session(result.getResponse().getCookie("COINSCOPE_SESSION"));
    }
}
