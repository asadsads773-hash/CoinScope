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

class QuantResearchControllerTest {
    private QuantResearchService service;
    private MockMvc mvc;
    @BeforeEach void setUp() {
        service = mock(QuantResearchService.class);
        mvc = MockMvcBuilders.standaloneSetup(new QuantResearchController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }
    @Test void defaultGetReadsBitcoinFifteenMinuteResearchWithoutAccountHeader() throws Exception {
        when(service.research("BTC-USDT-SWAP", "15m")).thenReturn(new ObjectMapper().createObjectNode().put("executionMode", "research"));
        mvc.perform(get("/api/quant/research")).andExpect(status().isOk()).andExpect(jsonPath("$.executionMode").value("research"));
        verify(service).research("BTC-USDT-SWAP", "15m");
    }
    @Test void selectedInstrumentAndPeriodAreForwardedAndDataErrorsRemainExplicit() throws Exception {
        when(service.research("ETH-USDT-SWAP", "1H")).thenThrow(new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "已收盘行情不足。"));
        mvc.perform(get("/api/quant/research").param("instId", "ETH-USDT-SWAP").param("bar", "1H"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.detail").value("已收盘行情不足。"));
    }
    @Test void researchDoesNotExposePostEndpointForExecution() throws Exception {
        mvc.perform(post("/api/quant/research").contentType("application/json").content("{}"))
                .andExpect(status().isMethodNotAllowed());
        verifyNoInteractions(service);
    }
}
