package com.stockvision.quant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.auth.TradingAuthorization;
import com.stockvision.common.ApiExceptionHandler;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class QuantStrategyCompetitionControllerTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final AuthPrincipal operator = new AuthPrincipal("operator", "account-1");
    private QuantStrategyCompetitionService service;
    private TradingAuthorization authorization;
    private MockMvc mvc;
    private Authentication authentication;

    @BeforeEach
    void setUp() {
        service = mock(QuantStrategyCompetitionService.class);
        authorization = mock(TradingAuthorization.class);
        authentication = UsernamePasswordAuthenticationToken.authenticated(operator, null, List.of());
        when(authorization.canTrade(authentication)).thenReturn(true);
        mvc = MockMvcBuilders.standaloneSetup(new QuantStrategyCompetitionController(service, authorization))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test
    void submitPassesOperatorAndIdempotencyKeyAndReturnsStoredTask() throws Exception {
        when(service.submit(eq(operator), eq("key-1"), any())).thenReturn(mapper.readTree("""
                {"jobId":"job-27","taskType":"STRATEGY_COMPETITION","status":"SUCCEEDED",
                 "inputDigest":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                 "algorithmVersion":"v12-strategy-competition-2",
                 "result":{"champion":null,"allEliminated":true}}
                """));
        mvc.perform(post("/api/quant/research/competitions").principal(authentication)
                        .header("Idempotency-Key", "key-1")
                        .contentType("application/json")
                        .content("{\"instId\":\"BTC-USDT-SWAP\",\"bar\":\"4H\",\"cases\":[],\"baselineId\":\"double-ma\",\"includeFunding\":false}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.jobId").value("job-27"))
                .andExpect(jsonPath("$.taskType").value("STRATEGY_COMPETITION"))
                .andExpect(jsonPath("$.result.allEliminated").value(true));
    }

    @Test
    void guestCannotSubmitListReopenOrToggleType() throws Exception {
        when(authorization.canTrade((Authentication) null)).thenReturn(false);
        mvc.perform(post("/api/quant/research/competitions").contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/research/competitions")).andExpect(status().isForbidden());
        mvc.perform(get("/api/quant/research/competitions/job-1")).andExpect(status().isForbidden());
        mvc.perform(post("/api/quant/research/competitions/types/disable")).andExpect(status().isForbidden());
    }

    @Test
    void reopenListAndTypeToggleUseCurrentOperator() throws Exception {
        when(service.detail(operator, "job-1")).thenReturn(mapper.readTree("{\"jobId\":\"job-1\"}"));
        when(service.list(operator, "FAILED", 10)).thenReturn(mapper.readTree("{\"jobs\":[]}"));
        when(service.setTypeEnabled(operator, false)).thenReturn(mapper.readTree("""
                {"types":[{"taskType":"STRATEGY_COMPETITION","enabled":false}]}
                """));
        mvc.perform(get("/api/quant/research/competitions/job-1").principal(authentication))
                .andExpect(status().isOk()).andExpect(jsonPath("$.jobId").value("job-1"));
        mvc.perform(get("/api/quant/research/competitions").principal(authentication)
                        .param("status", "FAILED").param("limit", "10"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.jobs").isArray());
        mvc.perform(post("/api/quant/research/competitions/types/disable").principal(authentication))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.types[0].enabled").value(false));
    }

    @Test
    void resumeUsesCurrentOperatorAndReturnsPersistedTask() throws Exception {
        when(service.resume(operator, "job-queued")).thenReturn(mapper.readTree("""
                {"jobId":"job-queued","status":"SUCCEEDED","terminal":true}
                """));
        mvc.perform(post("/api/quant/research/competitions/job-queued/resume").principal(authentication))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
    }

    @Test
    void malformedJsonIsRejectedBeforeService() throws Exception {
        mvc.perform(post("/api/quant/research/competitions").principal(authentication)
                        .contentType("application/json").content("{broken"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("策略竞争请求 JSON 格式无效。"));
    }
}
