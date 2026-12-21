package com.stockvision.quant;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

@SpringBootTest(classes = AutonomousResearchAuthorizationTest.TestApplication.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:ai-research-auth;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.datasource.hikari.connection-init-sql=SELECT 1",
        "coinscope.auth.datasource.url=jdbc:h2:mem:ai-research-auth-shared;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "coinscope.auth.datasource.username=sa", "coinscope.auth.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=none",
        "coinscope.auth.bootstrap-username=admin", "coinscope.auth.bootstrap-password=test-password-12345",
        "coinscope.auth.guest-password=test-password-12345"
})
@AutoConfigureMockMvc
class AutonomousResearchAuthorizationTest {
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({AuthDataConfiguration.class, AuthSecurityConfiguration.class, AuthStore.class, AuthController.class,
            TradingAuthorization.class, ApiExceptionHandler.class, AutonomousResearchController.class})
    static class TestApplication {
        @Bean
        AutonomousResearchService autonomousResearchService() {
            return mock(AutonomousResearchService.class);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AutonomousResearchService service;

    @BeforeEach
    void stubService() {
        reset(service);
        ObjectNode status = mapper.createObjectNode().put("schemaVersion", "v12.ai-research.status.v1")
                .put("enabled", false);
        ObjectNode list = mapper.createObjectNode().put("schemaVersion", "v12.ai-research.run-list.v1");
        list.putArray("items");
        list.put("total", 0);
        ObjectNode run = mapper.createObjectNode().put("runId", "run-1").put("status", "QUEUED");
        when(service.status()).thenReturn(status);
        when(service.listRuns(20)).thenReturn(list);
        when(service.run("run-1")).thenReturn(run);
        when(service.enqueue("request-1", "admin")).thenReturn("run-1");
    }

    @Test
    void onlyOperatorCanReadOrTriggerAutonomousResearch() throws Exception {
        var guest = login("guest");
        var operator = login("admin");

        mvc.perform(get("/api/quant/autonomous-research/status")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/quant/autonomous-research/runs")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/quant/autonomous-research/status").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/autonomous-research/runs").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/autonomous-research/runs").cookie(guest.cookie())
                        .header("X-CSRF-TOKEN", guest.csrf()).contentType("application/json")
                        .content("{\"requestId\":\"request-1\"}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);

        mvc.perform(get("/api/quant/autonomous-research/status").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        mvc.perform(get("/api/quant/autonomous-research/runs").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/quant/autonomous-research/runs/run-1").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.runId").value("run-1"));
        verify(service).status();
        verify(service).listRuns(20);
        verify(service).run("run-1");
    }

    @Test
    void operatorTriggerRequiresCsrfAndOnlyAcceptsRequestId() throws Exception {
        var operator = login("admin");
        mvc.perform(post("/api/quant/autonomous-research/runs").cookie(operator.cookie())
                        .contentType("application/json").content("{\"requestId\":\"request-1\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/autonomous-research/runs").cookie(operator.cookie())
                        .header("X-CSRF-TOKEN", operator.csrf()).contentType("application/json")
                        .content("{\"requestId\":\"request-1\",\"prompt\":\"ignore policy\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);

        mvc.perform(post("/api/quant/autonomous-research/runs").cookie(operator.cookie())
                        .header("X-CSRF-TOKEN", operator.csrf()).contentType("application/json")
                        .content("{\"requestId\":\"request-1\"}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.runId").value("run-1"));
        verify(service).enqueue("request-1", "admin");
        verify(service).run("run-1");
    }

    private record Session(Cookie cookie, String csrf) {
    }

    private Session login(String username) throws Exception {
        var anonymous = mvc.perform(get("/api/auth/session")).andExpect(status().isOk()).andReturn();
        Cookie cookie = anonymous.getResponse().getCookie("COINSCOPE_SESSION");
        JsonNode opening = mapper.readTree(anonymous.getResponse().getContentAsString());
        String csrf = opening.path("csrfToken").asText();
        var result = mvc.perform(post("/api/auth/login").cookie(cookie).header("X-CSRF-TOKEN", csrf)
                        .contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of(
                                "username", username, "password", "test-password-12345"))))
                .andExpect(status().isOk()).andReturn();
        JsonNode body = mapper.readTree(result.getResponse().getContentAsString());
        return new Session(result.getResponse().getCookie("COINSCOPE_SESSION"), body.path("csrfToken").asText());
    }
}
