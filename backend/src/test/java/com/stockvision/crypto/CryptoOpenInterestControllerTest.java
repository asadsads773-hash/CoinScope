package com.stockvision.crypto;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.stockvision.common.ApiExceptionHandler;
import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class CryptoOpenInterestControllerTest {
    private CryptoOpenInterestService service;
    private MockMvc mvc;
    @BeforeEach void setUp() { service = mock(CryptoOpenInterestService.class); mvc = MockMvcBuilders.standaloneSetup(new CryptoOpenInterestController(service)).setControllerAdvice(new ApiExceptionHandler()).build(); }
    @Test void publicEndpointNeedsNoAccountHeaderAndPreservesMissingUnits() throws Exception {
        when(service.getOpenInterest("BTC-USDT-SWAP")).thenReturn(new CryptoOpenInterest("BTC-USDT-SWAP", BigDecimal.ZERO, null, "BTC", null, "2026-10-10T15:00:00Z", "OKX"));
        mvc.perform(get("/api/crypto/BTC-USDT-SWAP/open-interest")).andExpect(status().isOk()).andExpect(jsonPath("$.contracts").value(0))
                .andExpect(jsonPath("$.coinVolume").value(org.hamcrest.Matchers.nullValue())).andExpect(jsonPath("$.usdValue").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.coinSymbol").value("BTC")).andExpect(jsonPath("$.updatedAt").value("2026-10-10T15:00:00Z")).andExpect(jsonPath("$.source").value("OKX"));
        verify(service).getOpenInterest("BTC-USDT-SWAP");
    }
    @Test void unsupportedSpotSymbolIsAReadable400() throws Exception {
        when(service.getOpenInterest("BTC-USDT")).thenThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "未平仓合约量仅支持永续合约。"));
        mvc.perform(get("/api/crypto/BTC-USDT/open-interest")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("未平仓合约量仅支持永续合约。"));
    }
    @Test void marketDataFailureIsAnIndependent502ProblemDetail() throws Exception {
        when(service.getOpenInterest("ETH-USDT-SWAP")).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OKX 未平仓合约量暂不可用，请稍后重试。"));
        mvc.perform(get("/api/crypto/ETH-USDT-SWAP/open-interest")).andExpect(status().isBadGateway()).andExpect(jsonPath("$.detail").value("OKX 未平仓合约量暂不可用，请稍后重试。"));
    }
}
