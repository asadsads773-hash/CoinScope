package com.stockvision.quant;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.common.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class QuantTradingControllerTest {
    private QuantTradingService service;
    private MockMvc mvc;
    @BeforeEach void setUp() {
        service = mock(QuantTradingService.class);
        mvc = MockMvcBuilders.standaloneSetup(new QuantTradingController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test void templateMetadataEndpointDelegatesToService() throws Exception {
        when(service.templates()).thenReturn(new ObjectMapper().readTree("{\"templates\":[]}"));
        mvc.perform(get("/api/quant/templates")).andExpect(status().isOk()).andExpect(jsonPath("$.templates").isArray());
        verify(service).templates();
    }

    @Test void malformedRequestReturnsChinese400WithoutRunningService() throws Exception {
        mvc.perform(post("/api/quant/backtests").contentType("application/json").content("{ broken json"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("回测请求 JSON 格式无效。"));
        verifyNoInteractions(service);
    }

    @Test void unavailableRuntimeIs503ProblemDetail() throws Exception {
        when(service.templates()).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "量化服务暂不可用。"));
        mvc.perform(get("/api/quant/templates")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value("量化服务暂不可用。"));
    }
}
