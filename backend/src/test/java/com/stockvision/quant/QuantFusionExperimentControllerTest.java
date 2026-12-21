package com.stockvision.quant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.auth.AuthPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class QuantFusionExperimentControllerTest {
    private static final AuthPrincipal PRINCIPAL = new AuthPrincipal("alice", "account-a");
    private final ObjectMapper mapper = new ObjectMapper();
    private QuantFusionExperimentService service;
    private org.springframework.test.web.servlet.MockMvc mvc;
    private UsernamePasswordAuthenticationToken authentication;

    @BeforeEach
    void setUp() {
        service = mock(QuantFusionExperimentService.class);
        authentication = UsernamePasswordAuthenticationToken.authenticated(PRINCIPAL, null, java.util.List.of());
        mvc = MockMvcBuilders.standaloneSetup(new QuantFusionExperimentController(service)).build();
    }

    @Test
    void createRoutesToServiceWithPrincipalAndReturnsNoStoreCreated() throws Exception {
        when(service.create(eq(PRINCIPAL), eq("fusion-key-0001"), any())).thenAnswer(call ->
                mapper.readTree("""
                        {"taskId":"11111111-1111-4111-8111-111111111111","status":"SUCCEEDED","progress":100}
                        """));
        mvc.perform(post("/api/quant/research/fusion/experiments")
                        .principal(authentication)
                        .header("Idempotency-Key", "fusion-key-0001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"instIds\":[\"BTC-USDT-SWAP\",\"ETH-USDT-SWAP\"],\"bar\":\"4H\",\"bars\":300,\"horizon\":6}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Location",
                        "/api/quant/research/fusion/experiments/11111111-1111-4111-8111-111111111111"))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        verify(service).create(eq(PRINCIPAL), eq("fusion-key-0001"), any());
    }

    @Test
    void failedCalculationIsStillReturnedForReopen() throws Exception {
        when(service.create(any(), any(), any())).thenReturn(mapper.readTree("""
                {"taskId":"11111111-1111-4111-8111-111111111111","status":"FAILED","failureReason":"数据不足"}
                """));
        mvc.perform(post("/api/quant/research/fusion/experiments")
                        .principal(authentication)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"instIds\":[\"BTC-USDT-SWAP\",\"ETH-USDT-SWAP\"],\"bar\":\"4H\",\"bars\":300,\"horizon\":6}"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(jsonPath("$.failureReason").value("数据不足"));
    }

    @Test
    void listDetailAndSettingsUseSamePrincipalAndDisableCaching() throws Exception {
        when(service.list(PRINCIPAL, 25)).thenReturn(mapper.readTree("{\"tasks\":[],\"settings\":{\"enabled\":true}}"));
        when(service.detail(PRINCIPAL, "task-1")).thenReturn(mapper.readTree("""
                {"taskId":"task-1","status":"SUCCEEDED"}
                """));
        when(service.setEnabled(eq(PRINCIPAL), any())).thenReturn(mapper.readTree("""
                {"configuredEnabled":true,"operatorEnabled":false,"enabled":false}
                """));
        mvc.perform(get("/api/quant/research/fusion/experiments").principal(authentication).param("limit", "25"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.settings.enabled").value(true));
        mvc.perform(get("/api/quant/research/fusion/experiments/task-1").principal(authentication))
                .andExpect(status().isOk()).andExpect(jsonPath("$.taskId").value("task-1"));
        mvc.perform(put("/api/quant/research/fusion/settings").principal(authentication)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
    }

    @Test
    void missingAuthenticationIsRejectedBeforeService() throws Exception {
        mvc.perform(get("/api/quant/research/fusion/experiments"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/quant/research/fusion/settings")).andExpect(status().isUnauthorized());
    }
}
