package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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

@SpringBootTest(classes = QuantOutOfSampleAuthorizationTest.TestApplication.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:oos-auth;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.datasource.hikari.connection-init-sql=SELECT 1",
        "coinscope.auth.datasource.url=jdbc:h2:mem:oos-auth-shared;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "coinscope.auth.datasource.username=sa", "coinscope.auth.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=none",
        "coinscope.auth.bootstrap-username=admin",
        "coinscope.auth.bootstrap-password=test-password-12345",
        "coinscope.auth.guest-password=test-password-12345"
})
@AutoConfigureMockMvc
class QuantOutOfSampleAuthorizationTest {
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({AuthDataConfiguration.class, AuthSecurityConfiguration.class, AuthStore.class,
            AuthController.class, TradingAuthorization.class, ApiExceptionHandler.class,
            QuantOutOfSampleController.class})
    static class TestApplication {
        @Bean QuantOutOfSampleService outOfSample() { return mock(QuantOutOfSampleService.class); }
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired QuantOutOfSampleService service;

    @BeforeEach
    void resetService() {
        reset(service);
        JsonNode sample = mapper.createObjectNode().put("taskId", "task-1")
                .put("status", "REGISTERED").put("taskEnabled", true);
        when(service.list(anyString())).thenReturn(sample);
        when(service.get(anyString(), anyString())).thenReturn(sample);
        when(service.create(anyString(), anyString(), any())).thenReturn(sample);
        when(service.disable(anyString(), anyString(), anyString())).thenReturn(sample);
    }

    @Test
    void unauthenticatedAndGuestRequestsNeverReachTheService() throws Exception {
        mvc.perform(get("/api/quant/out-of-sample/tasks")).andExpect(status().isUnauthorized());
        Session anonymous = anonymous();
        mvc.perform(post("/api/quant/out-of-sample/tasks").cookie(anonymous.cookie())
                        .header("X-CSRF-TOKEN", anonymous.csrf())
                        .contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());

        Session guest = login("guest");
        mvc.perform(get("/api/quant/out-of-sample/tasks").cookie(guest.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/out-of-sample/tasks").cookie(guest.cookie())
                        .header("X-CSRF-TOKEN", guest.csrf()).contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void operatorIdentityComesFromSessionAndWritesRequireCsrf() throws Exception {
        Session operator = login("admin");
        var listed = mvc.perform(get("/api/quant/out-of-sample/tasks").cookie(operator.cookie()))
                .andExpect(status().isOk()).andReturn();
        assertEquals("task-1", mapper.readTree(listed.getResponse().getContentAsString())
                .path("taskId").asText());
        verify(service).list(operator.accountId());

        mvc.perform(post("/api/quant/out-of-sample/tasks").cookie(operator.cookie())
                        .contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/out-of-sample/tasks").cookie(operator.cookie())
                        .header("X-CSRF-TOKEN", operator.csrf())
                        .contentType("application/json").content("{}"))
                .andExpect(status().isOk());
        verify(service).create(eq(operator.accountId()), eq("admin"), any());

        mvc.perform(post("/api/quant/out-of-sample/tasks/task-1/disable")
                        .cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf()))
                .andExpect(status().isOk());
        verify(service).disable(operator.accountId(), "admin", "task-1");

        mvc.perform(post("/api/quant/out-of-sample/tasks").cookie(operator.cookie())
                        .header("X-CSRF-TOKEN", operator.csrf())
                        .contentType("application/json").content("{ broken"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void forgedSessionAccountHeaderIsRejectedBeforeService() throws Exception {
        Session operator = login("admin");
        mvc.perform(get("/api/quant/out-of-sample/tasks").cookie(operator.cookie())
                        .header("X-Session-Account", "other-account"))
                .andExpect(status().isUnauthorized());
        verify(service, never()).list(anyString());
    }

    private record Session(Cookie cookie, String csrf, String accountId) { }

    private Session anonymous() throws Exception {
        var anonymous = mvc.perform(get("/api/auth/session")).andExpect(status().isOk()).andReturn();
        Cookie cookie = anonymous.getResponse().getCookie("COINSCOPE_SESSION");
        String csrf = mapper.readTree(anonymous.getResponse().getContentAsString())
                .path("csrfToken").asText();
        return new Session(cookie, csrf, "");
    }

    private Session login(String username) throws Exception {
        Session anonymous = anonymous();
        Cookie cookie = anonymous.cookie();
        String csrf = anonymous.csrf();
        var result = mvc.perform(post("/api/auth/login").cookie(cookie)
                        .header("X-CSRF-TOKEN", csrf).contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of(
                                "username", username, "password", "test-password-12345"))))
                .andExpect(status().isOk()).andReturn();
        JsonNode body = mapper.readTree(result.getResponse().getContentAsString());
        return new Session(result.getResponse().getCookie("COINSCOPE_SESSION"),
                body.path("csrfToken").asText(), body.path("user").path("accountId").asText());
    }
}
