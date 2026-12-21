package com.stockvision.research;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(classes = ResearchJobAuthorizationTest.TestApplication.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:research-auth;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.datasource.hikari.connection-init-sql=SELECT 1",
        "coinscope.auth.datasource.url=jdbc:h2:mem:research-auth-shared;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "coinscope.auth.datasource.username=sa", "coinscope.auth.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=none",
        "coinscope.auth.bootstrap-username=admin", "coinscope.auth.bootstrap-password=test-password-12345",
        "coinscope.auth.guest-password=test-password-12345"
})
@AutoConfigureMockMvc
class ResearchJobAuthorizationTest {
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({AuthDataConfiguration.class, AuthSecurityConfiguration.class, AuthStore.class, AuthController.class,
            TradingAuthorization.class, ApiExceptionHandler.class, ResearchJobController.class})
    static class TestApplication {
        @Bean ResearchJobService researchJobService() { return mock(ResearchJobService.class); }
        @Bean ResearchJobEventStreamer researchJobEventStreamer() { return mock(ResearchJobEventStreamer.class); }
        @Bean ResearchScheduleState researchScheduleState() { return new ResearchScheduleState(); }
        @Bean ResearchProperties researchProperties() {
            var properties = new ResearchProperties();
            properties.setJobsEnabled(true);
            properties.setApiUrl("http://127.0.0.1:18130");
            return properties;
        }
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired ResearchJobService jobs;
    @Autowired ResearchJobEventStreamer streams;

    @BeforeEach
    void resetServices() {
        reset(jobs, streams);
        when(jobs.serviceStatus()).thenAnswer(invocation -> mapper.createObjectNode()
                .put("enabled", true).put("jobsEnabled", true).put("scheduleEnabled", false).put("configured", true));
        when(jobs.list(any(), any(), anyInt(), any(), any(), any(), any())).thenReturn(
                mapper.createObjectNode().put("count", 0).set("jobs", mapper.createArrayNode()));
        when(jobs.submit(any(), any(), any())).thenAnswer(invocation -> mapper.createObjectNode()
                .put("jobId", "job-1").put("status", "QUEUED").put("reused", false));
        when(jobs.detail(any(), any())).thenReturn(mapper.createObjectNode()
                .put("jobId", "job-1").put("status", "QUEUED"));
    }

    @Test
    void guestsAndAnonymousCallersCannotReachResearchJobsOrStatus() throws Exception {
        var anonymous = session();
        var guest = login(anonymous, "guest");
        mvc.perform(get("/api/quant/research/jobs")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/quant/research/status")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/quant/research/jobs").cookie(anonymous.cookie()).header("X-CSRF-TOKEN", anonymous.csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/quant/research/jobs").cookie(guest.cookie())).andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/research/status").cookie(guest.cookie())).andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/research/jobs/job-1").cookie(guest.cookie())).andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/research/jobs").cookie(guest.cookie()).header("X-CSRF-TOKEN", guest.csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(jobs, streams);
    }

    @Test
    void operatorCanSubmitListReadAndCancelAndWritesRequireCsrf() throws Exception {
        var operator = login("admin");
        String body = mapper.writeValueAsString(Map.of("instId", "BTC-USDT-SWAP", "bar", "4H",
                "idempotencyKey", "web-key-12345678"));

        mvc.perform(post("/api/quant/research/jobs").cookie(operator.cookie())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/research/jobs").cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf())
                        .header("Idempotency-Key", "web-key-12345678")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.jobId").value("job-1"));
        verify(jobs).submit(any(), any(), any());

        mvc.perform(get("/api/quant/research/jobs").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.count").value(0));
        mvc.perform(get("/api/quant/research/jobs/job-1").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.jobId").value("job-1"));
        mvc.perform(get("/api/quant/research/status").cookie(operator.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.schedule.instId").value("BTC-USDT-SWAP"));
    }

    @Test
    void reusedSubmissionReturnsOkAndForeignJobIsForbidden() throws Exception {
        var operator = login("admin");
        when(jobs.submit(any(), any(), any())).thenAnswer(invocation -> mapper.createObjectNode()
                .put("jobId", "job-1").put("reused", true));
        when(jobs.detail(any(), any())).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问该研究任务。"));
        mvc.perform(post("/api/quant/research/jobs").cookie(operator.cookie()).header("X-CSRF-TOKEN", operator.csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"instId\":\"BTC-USDT-SWAP\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.reused").value(true));
        mvc.perform(get("/api/quant/research/jobs/job-other").cookie(operator.cookie()))
                .andExpect(status().isForbidden());
    }

    @Test
    void forgedSessionAccountHeaderIsRejected() throws Exception {
        var operator = login("admin");
        mvc.perform(get("/api/quant/research/jobs").cookie(operator.cookie())
                        .header("X-Session-Account", "00000000-0000-0000-0000-000000000000"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(jobs);
    }

    private record Session(Cookie cookie, String csrf) { }

    private Session session() throws Exception {
        var anonymous = mvc.perform(get("/api/auth/session")).andExpect(status().isOk()).andReturn();
        Cookie cookie = anonymous.getResponse().getCookie("COINSCOPE_SESSION");
        String csrf = mapper.readTree(anonymous.getResponse().getContentAsString()).path("csrfToken").asText();
        return new Session(cookie, csrf);
    }

    private Session login(String username) throws Exception {
        return login(session(), username);
    }

    private Session login(Session anonymous, String username) throws Exception {
        var result = mvc.perform(post("/api/auth/login").cookie(anonymous.cookie()).header("X-CSRF-TOKEN", anonymous.csrf())
                        .contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of(
                                "username", username, "password", "test-password-12345"))))
                .andExpect(status().isOk()).andReturn();
        String loggedInCsrf = mapper.readTree(result.getResponse().getContentAsString()).path("csrfToken").asText();
        return new Session(result.getResponse().getCookie("COINSCOPE_SESSION"), loggedInCsrf);
    }
}
