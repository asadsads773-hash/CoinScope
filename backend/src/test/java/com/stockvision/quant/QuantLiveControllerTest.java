package com.stockvision.quant;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.stockvision.common.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class QuantLiveControllerTest {
    private QuantLiveService service;
    private MockMvc mvc;
    @BeforeEach void setUp() { service = mock(QuantLiveService.class); mvc = MockMvcBuilders.standaloneSetup(new QuantLiveController(service)).setControllerAdvice(new ApiExceptionHandler()).build(); }
    @Test void summariesUseTheExistingOwnerAndDoNotRequestAnExchangeSnapshot() throws Exception {
        String owner = java.util.UUID.randomUUID().toString();
        var real = new QuantRealExecutionController(service, new com.fasterxml.jackson.databind.ObjectMapper());
        var endpoints = MockMvcBuilders.standaloneSetup(new QuantLiveController(service), real).build();
        when(service.summaries(owner)).thenReturn(java.util.List.of(
                new QuantLiveModels.SessionSummary("demo", "SMA", "BTC-USDT-SWAP", "4H", "RUNNING", java.time.Instant.EPOCH)));
        for (String path : java.util.List.of("/api/quant/live/state", "/api/quant/real/state")) {
            endpoints.perform(get(path).param("view", "summary")).andExpect(status().isBadRequest());
            endpoints.perform(get(path).param("view", "summary").header("X-Paper-Account", owner))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[0].sessionId").value("demo"))
                    .andExpect(jsonPath("$[0].parameters").doesNotExist());
        }
        verify(service, times(2)).summaries(owner);
        verifyNoMoreInteractions(service);
    }
    @Test void allLiveEndpointsRequireTheOwnerHeader() throws Exception {
        mvc.perform(get("/api/quant/live/state")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("缺少 X-Paper-Account 模拟账户 UUID。"));
        mvc.perform(get("/api/quant/live/leverage/BTC-USDT-SWAP")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/quant/live/sessions").contentType("application/json").content("{}" )).andExpect(status().isBadRequest());
        mvc.perform(post("/api/quant/live/sessions/00000000-0000-0000-0000-000000000000/stop")).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
    @Test void publicInstrumentMetadataNeedsNoOwnerHeaderOrExecutionRequest() throws Exception {
        when(service.instrument("QQQ-USDT-SWAP")).thenReturn(new com.fasterxml.jackson.databind.ObjectMapper()
                .createObjectNode().put("instId", "QQQ-USDT-SWAP").put("tickSz", "0.01"));
        mvc.perform(get("/api/quant/live/instruments/QQQ-USDT-SWAP")).andExpect(status().isOk())
                .andExpect(jsonPath("$.instId").value("QQQ-USDT-SWAP"));
        verify(service).instrument("QQQ-USDT-SWAP"); verify(service, never()).start(anyString(), any());
    }
    @Test void malformedRequestNeverStartsAnExchangeStrategy() throws Exception {
        mvc.perform(post("/api/quant/live/sessions").header("X-Paper-Account", "00000000-0000-0000-0000-000000000000").contentType("application/json").content("{ broken"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("实时策略请求 JSON 格式无效。")); verifyNoInteractions(service);
    }
    @Test void unavailableCredentialsPropagateAReadable503() throws Exception {
        when(service.start(anyString(), any())).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请先配置 OKX 模拟盘 API 凭据。"));
        mvc.perform(post("/api/quant/live/sessions").header("X-Paper-Account", "00000000-0000-0000-0000-000000000000").contentType("application/json").content("{}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.detail").value("请先配置 OKX 模拟盘 API 凭据。"));
    }
    @Test void anotherOwnerCannotStopTheStrategy() throws Exception {
        when(service.stop(anyString(), anyString())).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前用户没有此策略实例。"));
        mvc.perform(post("/api/quant/live/sessions/00000000-0000-0000-0000-000000000000/stop").header("X-Paper-Account", "ffffffff-ffff-ffff-ffff-ffffffffffff"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value("当前用户没有此策略实例。"));
    }

    @Test void legacyStopAndCloseRequiresOwnerAndJsonConfirmationForBothEnvironments() throws Exception {
        String owner = java.util.UUID.randomUUID().toString();
        String session = java.util.UUID.randomUUID().toString();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var response = mapper.createObjectNode().put("previewId", java.util.UUID.randomUUID().toString());
        when(service.stopAndClose(eq(owner), eq(session), any())).thenReturn(response);
        var endpoints = MockMvcBuilders.standaloneSetup(new QuantLiveController(service),
                new QuantRealExecutionController(service, mapper)).setControllerAdvice(new ApiExceptionHandler()).build();
        for (String prefix : java.util.List.of("/api/quant/live", "/api/quant/real")) {
            String path = prefix + "/sessions/" + session + "/stop-and-close";
            endpoints.perform(post(path).contentType("application/json").content("{}"))
                    .andExpect(status().isBadRequest());
            endpoints.perform(post(path).header("X-Paper-Account", owner)
                            .contentType("application/json").content("{\"confirmClose\":true,\"confirmReal\":true}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.previewId").exists());
        }
        verify(service, times(2)).stopAndClose(eq(owner), eq(session), any());
    }
}
