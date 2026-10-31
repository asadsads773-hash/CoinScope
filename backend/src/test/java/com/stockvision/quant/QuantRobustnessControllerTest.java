package com.stockvision.quant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.common.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class QuantRobustnessControllerTest {
    private QuantRobustnessService service;
    private MockMvc mvc;

    @BeforeEach void setUp() {
        service = mock(QuantRobustnessService.class);
        mvc = MockMvcBuilders.standaloneSetup(new QuantRobustnessController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test void publicReadOnlyPostNeedsNoTradingOwnerHeader() throws Exception {
        when(service.evaluate(any())).thenReturn(new ObjectMapper().createObjectNode().put("executionMode", "research"));
        mvc.perform(post("/api/quant/robustness").contentType("application/json")
                        .content("{\"templateId\":\"tsmom\",\"instId\":\"BTC-USDT-SWAP\",\"bar\":\"4H\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.executionMode").value("research"));
        verify(service).evaluate(any());
    }

    @Test void malformedJsonReturnsChinese400BeforeService() throws Exception {
        mvc.perform(post("/api/quant/robustness").contentType("application/json").content("{ broken"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("稳健性验证请求 JSON 格式无效。"));
        verifyNoInteractions(service);
    }
}
