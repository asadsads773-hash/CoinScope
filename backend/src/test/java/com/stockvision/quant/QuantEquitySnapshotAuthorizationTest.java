package com.stockvision.quant;

import static org.mockito.Mockito.*;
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
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(classes = QuantEquitySnapshotAuthorizationTest.TestApplication.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:equity-auth;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.datasource.hikari.connection-init-sql=SELECT 1",
        "coinscope.auth.datasource.url=jdbc:h2:mem:equity-auth-shared;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "coinscope.auth.datasource.username=sa", "coinscope.auth.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=none",
        "coinscope.auth.bootstrap-username=admin", "coinscope.auth.bootstrap-password=test-password-12345",
        "coinscope.auth.guest-password=test-password-12345"
})
@AutoConfigureMockMvc
class QuantEquitySnapshotAuthorizationTest {
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({AuthDataConfiguration.class, AuthSecurityConfiguration.class, AuthStore.class, AuthController.class,
            TradingAuthorization.class, ApiExceptionHandler.class, QuantEquitySnapshotController.class})
    static class TestApplication {
        @Bean QuantEquitySnapshotService quantDemoEquitySnapshotService() {
            return mock(QuantEquitySnapshotService.class);
        }
        @Bean QuantEquitySnapshotService quantRealEquitySnapshotService() {
            return mock(QuantEquitySnapshotService.class);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("quantDemoEquitySnapshotService")
    QuantEquitySnapshotService demo;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("quantRealEquitySnapshotService")
    QuantEquitySnapshotService real;

    @BeforeEach
    void resetServices() {
        reset(demo, real);
        JsonNode demoResponse = mapper.createObjectNode().put("environment", "DEMO").put("enabled", false);
        JsonNode realResponse = mapper.createObjectNode().put("environment", "REAL").put("enabled", false);
        when(demo.history(any(), any())).thenReturn(demoResponse);
        when(real.history(any(), any())).thenReturn(realResponse);
    }

    @Test
    void demoHistoryIsAvailableToGuestsButRealHistoryRequiresOperatorAuthorization() throws Exception {
        var guest = login("guest");
        var operator = login("admin");

        mvc.perform(get("/api/quant/live/equity-history")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/quant/real/equity-history")).andExpect(status().isUnauthorized());

        mvc.perform(get("/api/quant/live/equity-history").cookie(guest.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.environment").value("DEMO"));
        mvc.perform(get("/api/quant/real/equity-history").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/real/equity-history").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.environment").value("REAL"));
        mvc.perform(get("/api/quant/live/equity-history").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.environment").value("DEMO"));

        verify(demo, times(2)).history(any(), any());
        verify(real, times(1)).history(any(), any());
    }

    @Test
    void equityHistoryIsReadOnlyAndRejectsSessionAccountTricks() throws Exception {
        var guest = login("guest");
        mvc.perform(post("/api/quant/live/equity-history").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/real/equity-history").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/live/equity-history").cookie(guest.cookie())
                        .header("X-Session-Account", "00000000-0000-0000-0000-000000000000"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(demo, real);
    }

    private record Session(Cookie cookie) { }

    private Session login(String username) throws Exception {
        var anonymous = mvc.perform(get("/api/auth/session")).andExpect(status().isOk()).andReturn();
        Cookie cookie = anonymous.getResponse().getCookie("COINSCOPE_SESSION");
        String csrf = mapper.readTree(anonymous.getResponse().getContentAsString()).path("csrfToken").asText();
        var result = mvc.perform(post("/api/auth/login").cookie(cookie).header("X-CSRF-TOKEN", csrf)
                        .contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of(
                                "username", username, "password", "test-password-12345"))))
                .andExpect(status().isOk()).andReturn();
        return new Session(result.getResponse().getCookie("COINSCOPE_SESSION"));
    }
}
